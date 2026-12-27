#include <algorithm>
#include <cerrno>
#include <cctype>
#include <chrono>
#include <climits>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <filesystem>
#include <iostream>
#include <map>
#include <optional>
#include <poll.h>
#include <set>
#include <sstream>
#include <string>
#include <time.h>
#include <sys/file.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/utsname.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>
#include <vector>
#include <arpa/inet.h>
#include <netinet/in.h>

#include "companion_game_data.hpp"
#include "companion_process_guard.hpp"
#include "companion_socket_guard.hpp"
#include "companion_start_budget.hpp"
#include "../../../src/server/shared/Networking/SupervisedListenerProtocol.h"

namespace fs = std::filesystem;

struct Failure {
    std::string code;
    std::string detail;
};

[[noreturn]] static void fail(const char* code)
{
    throw Failure{std::string(code), ""};
}

[[noreturn]] static void fail(const std::string& code)
{
    throw Failure{code, ""};
}

[[noreturn]] static void fail(const std::string& code,
                              const std::string& detail)
{
    throw Failure{code, detail};
}

static std::string trim(const std::string& value)
{
    size_t start = 0;
    size_t end = value.size();
    while (start < end && std::isspace(static_cast<unsigned char>(value[start])))
        ++start;
    while (end > start && std::isspace(static_cast<unsigned char>(value[end - 1])))
        --end;
    return value.substr(start, end - start);
}

static int parse_uint(const std::string& text, int minimum, int maximum)
{
    if (text.empty())
        fail("INVALID_ARGUMENT");
    long long value = 0;
    for (char c : text) {
        if (!std::isdigit(static_cast<unsigned char>(c)))
            fail("INVALID_ARGUMENT");
        value = value * 10 + (c - '0');
        if (value > maximum)
            fail("INVALID_ARGUMENT");
    }
    if (value < minimum || value > maximum)
        fail("INVALID_ARGUMENT");
    return static_cast<int>(value);
}

static std::string read_file_nofollow(const fs::path& path, size_t limit)
{
    int fd = ::open(path.c_str(),
                    O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0)
        fail("READ_FAILED");
    struct stat st {};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size < 0 ||
        static_cast<size_t>(st.st_size) > limit) {
        ::close(fd);
        fail("READ_FAILED");
    }
    std::string data;
    char buffer[4096];
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0) {
            ::close(fd);
            fail("READ_FAILED");
        }
        if (n == 0)
            break;
        data.append(buffer, static_cast<size_t>(n));
        if (data.size() > limit) {
            ::close(fd);
            fail("READ_FAILED");
        }
    }
    ::close(fd);
    return data;
}

static std::map<std::string, std::string> parse_key_values(const std::string& text)
{
    std::map<std::string, std::string> values;
    std::istringstream stream(text);
    std::string line;
    while (std::getline(stream, line)) {
        std::string item = trim(line);
        if (item.empty() || item[0] == '#')
            continue;
        size_t eq = item.find('=');
        if (eq == std::string::npos)
            fail("CONFIG_INVALID");
        std::string key = trim(item.substr(0, eq));
        std::string value = trim(item.substr(eq + 1));
        if (key.empty() || values.count(key))
            fail("CONFIG_INVALID");
        values[key] = value;
    }
    return values;
}

static fs::path require_abs_path(const std::string& text)
{
    if (text.empty() || text[0] != '/' ||
        text.find('\n') != std::string::npos ||
        text.find('\r') != std::string::npos ||
        text.find('\0') != std::string::npos)
        fail("CONFIG_INVALID");
    for (unsigned char c : text) {
        if (c < 0x20 || c == 0x7f)
            fail("CONFIG_INVALID");
    }
    fs::path normalized = fs::path(text).lexically_normal();
    std::string cleaned = normalized.string();
    while (cleaned.size() > 1 && cleaned.back() == '/')
        cleaned.pop_back();
    return fs::path(cleaned);
}

struct Config {
    fs::path runtime;
    fs::path config_dir;
    fs::path db_data_dir;
    fs::path run_dir;
    fs::path state_dir;
    fs::path log_dir;
    fs::path game_data_dir;
    fs::path game_manifest;
    fs::path socket_path;
    fs::path native_lib_dir;
    fs::path mariadbd;
    fs::path authserver;
    fs::path world_server;
    fs::path mariadb_cli;
    fs::path source_dir;
    fs::path playerbots_dir;
    fs::path power_state_file;
    fs::path activity_file;
    int auth_port = 3724;
    int world_port = 8085;
    int startup_timeout = 120;
    int shutdown_timeout = 30;
    int restart_attempts = 2;
    int restart_backoff = 2;
    int idle_timeout = 0;
    int battery_stop_percent = 0;
    int battery_start_min_percent = 0;
    std::string on_power_save = "ignore";
    int power_debounce = 30;
    int power_state_max_age = 120;
};

static const fs::path& role_binary(const Config& cfg, const std::string& role)
{
    if (role == "db")
        return cfg.mariadbd;
    if (role == "auth")
        return cfg.authserver;
    return cfg.world_server;
}

enum class RecoveryMode { AutomaticRecovery, ExplicitPreparation };

static bool explicit_preparation(RecoveryMode mode)
{
    return mode == RecoveryMode::ExplicitPreparation;
}

class RuntimeLockGuard {
public:
    RuntimeLockGuard() = default;
    RuntimeLockGuard(const RuntimeLockGuard&) = delete;
    RuntimeLockGuard& operator=(const RuntimeLockGuard&) = delete;
    ~RuntimeLockGuard() { release(); }

    void acquire(const Config& cfg)
    {
        if (fd >= 0)
            release();
        fs::path path = cfg.run_dir / ".runtime.lock";
        int opened = ::open(path.c_str(),
                            O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK,
                            0600);
        if (opened < 0) {
            if (errno == ELOOP)
                fail("RECOVERY_LOCK_UNSAFE");
            fail("RECOVERY_LOCK_UNAVAILABLE");
        }
        struct stat st {};
        if (::fstat(opened, &st) != 0 || !S_ISREG(st.st_mode) ||
            st.st_uid != ::geteuid()) {
            ::close(opened);
            fail("RECOVERY_LOCK_UNSAFE");
        }
        if (::flock(opened, LOCK_EX | LOCK_NB) != 0) {
            int saved = errno;
            ::close(opened);
            if (saved == EWOULDBLOCK)
                fail("RUNTIME_LOCKED");
            fail("RECOVERY_LOCK_UNAVAILABLE");
        }
        fd = opened;
    }

    void verify_held(const Config& cfg) const
    {
        if (fd < 0)
            fail("RECOVERY_LOCK_UNSAFE");
        fs::path path = cfg.run_dir / ".runtime.lock";
        struct stat held {};
        if (::fstat(fd, &held) != 0 || !S_ISREG(held.st_mode) ||
            held.st_uid != ::geteuid())
            fail("RECOVERY_LOCK_UNSAFE");
        struct stat current {};
        if (::lstat(path.c_str(), &current) != 0)
            fail("RECOVERY_LOCK_UNAVAILABLE");
        if (S_ISLNK(current.st_mode) || !S_ISREG(current.st_mode) ||
            current.st_uid != ::geteuid())
            fail("RECOVERY_LOCK_UNSAFE");
        if (current.st_dev != held.st_dev || current.st_ino != held.st_ino)
            fail("RECOVERY_LOCK_UNSAFE");
    }

    void release()
    {
        if (fd >= 0) {
            ::close(fd);
            fd = -1;
        }
    }

    int fd = -1;
};

static bool inside_dir(const fs::path& root, const fs::path& candidate)
{
    std::string root_text = root.lexically_normal().string();
    while (root_text.size() > 1 && root_text.back() == '/')
        root_text.pop_back();
    std::string candidate_text = candidate.lexically_normal().string();
    if (candidate_text.size() <= root_text.size() + 1)
        return false;
    if (candidate_text.compare(0, root_text.size(), root_text) != 0 ||
        candidate_text[root_text.size()] != '/')
        return false;
    if (candidate_text.find("/../", root_text.size()) != std::string::npos)
        return false;
    if (candidate_text.size() >= 3 &&
        candidate_text.compare(candidate_text.size() - 3, 3, "/..") == 0)
        return false;
    return true;
}

// Where both game ports listen, from the configuration.
static std::string listen_address = loa_listener::kLoopbackAddress;
static in_addr listen_in_addr {htonl(INADDR_LOOPBACK)};

static Config load_config()
{
    const char* env = std::getenv("COMPANION_BACKEND_CONFIG");
    if (!env || !*env)
        fail("CONFIG_UNSET");
    fs::path config_path = require_abs_path(env);
    struct stat st {};
    if (::lstat(config_path.c_str(), &st) != 0)
        fail("CONFIG_MISSING");
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
        fail("CONFIG_UNSAFE");
    if (st.st_uid != ::geteuid() || (st.st_mode & 077) != 0)
        fail("CONFIG_PERMISSIONS");
    fs::path config_dir = config_path.parent_path();
    struct stat dir_st {};
    if (config_dir.empty() ||
        ::lstat(config_dir.c_str(), &dir_st) != 0 ||
        S_ISLNK(dir_st.st_mode) || !S_ISDIR(dir_st.st_mode) ||
        dir_st.st_uid != ::geteuid() ||
        (dir_st.st_mode & 0022) != 0)
        fail("CONFIG_DIR_PERMISSIONS");
    auto values = parse_key_values(read_file_nofollow(config_path, 128 * 1024));
    if (!values.count("format") || values["format"] != "loa-backend-config/v1")
        fail("CONFIG_INVALID");
    values.erase("format");
    static const std::set<std::string> allowed = {
        "runtime", "config_dir", "db_data_dir", "run_dir", "state_dir", "log_dir",
        "game_data_dir", "game_manifest", "socket", "native_lib_dir", "mariadbd",
        "authserver", "worldserver", "mariadb_cli", "source_dir",
        "playerbots_dir", "auth_port", "world_port", "startup_timeout",
        "shutdown_timeout", "restart_attempts", "restart_backoff",
        "idle_timeout", "battery_stop_percent", "battery_start_min_percent",
        "on_power_save", "power_debounce", "power_state_max_age",
        "power_state_file", "activity_file", "bind_address"
    };
    for (const auto& kv : values) {
        if (!allowed.count(kv.first))
            fail("CONFIG_INVALID");
    }
    auto req_path = [&](const char* key) -> fs::path {
        auto it = values.find(key);
        if (it == values.end())
            fail("CONFIG_INVALID");
        return require_abs_path(it->second);
    };
    auto opt_path = [&](const char* key) -> fs::path {
        auto it = values.find(key);
        if (it == values.end())
            return {};
        return require_abs_path(it->second);
    };
    auto opt_int = [&](const char* key, int def, int minimum, int maximum) -> int {
        auto it = values.find(key);
        if (it == values.end())
            return def;
        return parse_uint(it->second, minimum, maximum);
    };
    Config cfg;
    cfg.runtime = req_path("runtime");
    cfg.config_dir = req_path("config_dir");
    cfg.db_data_dir = req_path("db_data_dir");
    cfg.run_dir = req_path("run_dir");
    if (values.count("state_dir"))
        cfg.state_dir = require_abs_path(values["state_dir"]);
    else
        cfg.state_dir = (cfg.run_dir.parent_path() / "state").lexically_normal();
    cfg.log_dir = req_path("log_dir");
    cfg.game_data_dir = req_path("game_data_dir");
    cfg.game_manifest = req_path("game_manifest");
    cfg.socket_path = req_path("socket");
    cfg.native_lib_dir = opt_path("native_lib_dir");
    cfg.mariadbd = req_path("mariadbd");
    cfg.authserver = req_path("authserver");
    cfg.world_server = req_path("worldserver");
    cfg.mariadb_cli = req_path("mariadb_cli");
    cfg.source_dir = req_path("source_dir");
    if (values.count("playerbots_dir"))
        cfg.playerbots_dir = require_abs_path(values["playerbots_dir"]);
    else
        cfg.playerbots_dir = (cfg.source_dir / "modules/mod_playerbots").lexically_normal();
    cfg.auth_port = opt_int("auth_port", 3724, 1, 65535);
    cfg.world_port = opt_int("world_port", 8085, 1, 65535);
    if (cfg.auth_port == cfg.world_port)
        fail("CONFIG_INVALID");
    if (values.count("bind_address")) {
        listen_address = values["bind_address"];
        if (!loa_listener::ParseListenerAddress(listen_address, listen_in_addr))
            fail("CONFIG_INVALID");
    }
    cfg.startup_timeout = opt_int("startup_timeout", 120, 1, 3600);
    cfg.shutdown_timeout = opt_int("shutdown_timeout", 30, 1, 600);
    cfg.restart_attempts = opt_int("restart_attempts", 2, 0, 20);
    cfg.restart_backoff = opt_int("restart_backoff", 2, 1, 60);
    cfg.idle_timeout = opt_int("idle_timeout", 0, 0, 86400);
    cfg.battery_stop_percent = opt_int("battery_stop_percent", 0, 0, 100);
    cfg.battery_start_min_percent =
        opt_int("battery_start_min_percent", 0, 0, 100);
    if (values.count("on_power_save")) {
        if (values["on_power_save"] != "ignore" &&
            values["on_power_save"] != "stop")
            fail("CONFIG_INVALID");
        cfg.on_power_save = values["on_power_save"];
    }
    cfg.power_debounce = opt_int("power_debounce", 30, 0, 600);
    cfg.power_state_max_age = opt_int("power_state_max_age", 120, 5, 3600);
    cfg.power_state_file = opt_path("power_state_file");
    cfg.activity_file = opt_path("activity_file");
    if (!cfg.power_state_file.empty() &&
        !inside_dir(cfg.run_dir, cfg.power_state_file))
        fail("CONFIG_INVALID");
    if (!cfg.activity_file.empty() &&
        !inside_dir(cfg.run_dir, cfg.activity_file))
        fail("CONFIG_INVALID");
    if (companion_start_budget::attempts_seconds(
            cfg.startup_timeout, cfg.restart_attempts, cfg.restart_backoff) >
        companion_start_budget::kLimitSeconds)
        fail("CONFIG_INVALID");
    return cfg;
}

static std::string json_escape(const std::string& text)
{
    std::string out = "\"";
    for (unsigned char c : text) {
        switch (c) {
        case '"': out += "\\\""; break;
        case '\\': out += "\\\\"; break;
        case '\b': out += "\\b"; break;
        case '\f': out += "\\f"; break;
        case '\n': out += "\\n"; break;
        case '\r': out += "\\r"; break;
        case '\t': out += "\\t"; break;
        default:
            if (c < 0x20) {
                static const char* hex = "0123456789abcdef";
                out += "\\u00";
                out += hex[(c >> 4) & 0xf];
                out += hex[c & 0xf];
            } else {
                out += static_cast<char>(c);
            }
        }
    }
    out += "\"";
    return out;
}

enum class ProcKind { Ok, Missing, Zombie, Unreadable, Malformed };

struct ProcInfo {
    ProcKind kind = ProcKind::Malformed;
    std::string start;
};

static ProcInfo proc_stat_info(pid_t pid)
{
    ProcInfo info;
    std::string path = "/proc/" + std::to_string(static_cast<long long>(pid)) + "/stat";
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        if (errno == ENOENT || errno == ESRCH)
            info.kind = ProcKind::Missing;
        else
            info.kind = ProcKind::Unreadable;
        return info;
    }
    std::string data;
    char buffer[4096];
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            break;
        data.append(buffer, static_cast<size_t>(n));
        if (data.size() > 65536)
            break;
    }
    ::close(fd);
    size_t end = data.rfind(')');
    if (end == std::string::npos || end + 2 >= data.size()) {
        info.kind = ProcKind::Malformed;
        return info;
    }
    std::istringstream stream(data.substr(end + 2));
    std::vector<std::string> fields;
    std::string token;
    while (stream >> token)
        fields.push_back(token);
    if (fields.empty() || fields.size() <= 19) {
        info.kind = ProcKind::Malformed;
        return info;
    }
    if (fields[0] == "Z" || fields[0] == "X") {
        info.kind = ProcKind::Zombie;
        return info;
    }
    bool digits = !fields[19].empty();
    for (char c : fields[19]) {
        if (!std::isdigit(static_cast<unsigned char>(c))) {
            digits = false;
            break;
        }
    }
    if (!digits) {
        info.kind = ProcKind::Malformed;
        return info;
    }
    info.kind = ProcKind::Ok;
    info.start = fields[19];
    return info;
}

static std::optional<std::string> proc_start_time(pid_t pid)
{
    ProcInfo info = proc_stat_info(pid);
    if (info.kind != ProcKind::Ok)
        return std::nullopt;
    return info.start;
}

static bool pid_matches(pid_t pid, const std::string& start_time)
{
    if (start_time.empty() || start_time == "0")
        return false;
    auto current = proc_start_time(pid);
    return current.has_value() && *current == start_time;
}

static bool live_matching_owned(pid_t pid, const std::string& start)
{
    ProcInfo info = proc_stat_info(pid);
    if (info.kind == ProcKind::Missing || info.kind == ProcKind::Zombie)
        return false;
    if (info.kind != ProcKind::Ok)
        fail("RECOVERY_ORPHAN_UNVERIFIED");
    if (info.start != start)
        return false;
    struct stat proc_st {};
    if (::lstat(("/proc/" + std::to_string(static_cast<long long>(pid))).c_str(),
                &proc_st) != 0) {
        if (errno == ENOENT || errno == ESRCH)
            return false;
        fail("RECOVERY_ORPHAN_UNVERIFIED");
    }
    if (!S_ISDIR(proc_st.st_mode) || proc_st.st_uid != ::geteuid())
        fail("RECOVERY_ORPHAN_UNVERIFIED");
    return true;
}

static bool kernel_supports_pidfd()
{
#if defined(__linux__) && !defined(__ANDROID__) && \
    defined(__NR_pidfd_open) && defined(__NR_pidfd_send_signal)
    static int cached = -1;
    if (cached >= 0)
        return cached == 1;
    cached = 0;
    struct utsname uts {};
    if (::uname(&uts) != 0)
        return false;
    int major = 0;
    int minor = 0;
    if (std::sscanf(uts.release, "%d.%d", &major, &minor) != 2 ||
        major < 5 || (major == 5 && minor < 3))
        return false;
    long fd = ::syscall(__NR_pidfd_open, ::getpid(), 0U);
    if (fd < 0)
        return false;
    long rc = ::syscall(__NR_pidfd_send_signal, static_cast<int>(fd), 0,
                        nullptr, 0U);
    int saved = errno;
    ::close(static_cast<int>(fd));
    if (rc == 0)
        cached = 1;
    else
        errno = saved;
    return cached == 1;
#else
    return false;
#endif
}

enum class SignalOutcome { Signalled, Gone };

static SignalOutcome signal_verified_process(pid_t pid, const std::string& start,
                                             int sig)
{
    if (pid <= 1 || pid == ::getpid() || pid == ::getppid())
        fail("RECOVERY_NOT_SAFE");
    if (kernel_supports_pidfd()) {
#if defined(__linux__) && !defined(__ANDROID__) && \
    defined(__NR_pidfd_open) && defined(__NR_pidfd_send_signal)
        long pfd = ::syscall(__NR_pidfd_open, pid, 0U);
        if (pfd < 0) {
            if (errno == ENOENT || errno == ESRCH)
                return SignalOutcome::Gone;
            fail("RECOVERY_ORPHAN_UNVERIFIED");
        }
        if (!live_matching_owned(pid, start)) {
            ::close(static_cast<int>(pfd));
            return SignalOutcome::Gone;
        }
        long rc = ::syscall(__NR_pidfd_send_signal, static_cast<int>(pfd),
                            sig, nullptr, 0U);
        int saved = errno;
        ::close(static_cast<int>(pfd));
        if (rc == 0)
            return SignalOutcome::Signalled;
        if (saved == ESRCH)
            return SignalOutcome::Gone;
        fail("RECOVERY_ORPHAN_UNVERIFIED");
#else
        fail("RECOVERY_ORPHAN_UNVERIFIED");
#endif
    }
    if (!live_matching_owned(pid, start))
        return SignalOutcome::Gone;
    if (::kill(pid, sig) == 0)
        return SignalOutcome::Signalled;
    if (errno == ESRCH)
        return SignalOutcome::Gone;
    fail("RECOVERY_ORPHAN_UNVERIFIED");
}

static long long monotonic_millis()
{
    struct timespec ts {};
    if (::clock_gettime(CLOCK_MONOTONIC, &ts) != 0)
        return -1;
    return static_cast<long long>(ts.tv_sec) * 1000LL +
           static_cast<long long>(ts.tv_nsec / 1000000LL);
}

static long long wall_millis()
{
    struct timespec ts {};
    if (::clock_gettime(CLOCK_REALTIME, &ts) != 0)
        return -1;
    return static_cast<long long>(ts.tv_sec) * 1000LL +
           static_cast<long long>(ts.tv_nsec / 1000000LL);
}

static bool parse_nonnegative_long_long(const std::string& text,
                                        long long& value)
{
    if (text.empty())
        return false;
    long long parsed = 0;
    for (char c : text) {
        if (!std::isdigit(static_cast<unsigned char>(c)))
            return false;
        if (parsed > (LLONG_MAX - (c - '0')) / 10)
            return false;
        parsed = parsed * 10 + (c - '0');
    }
    value = parsed;
    return true;
}

static std::optional<std::string> proc_read_text(pid_t pid, const char* name)
{
    std::string path = "/proc/" +
        std::to_string(static_cast<long long>(pid)) + "/" + name;
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0)
        return std::nullopt;
    std::string data;
    char buffer[4096];
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            break;
        data.append(buffer, static_cast<size_t>(n));
        if (data.size() > 256 * 1024) {
            ::close(fd);
            return std::nullopt;
        }
    }
    ::close(fd);
    if (data.empty())
        return std::nullopt;
    return data;
}

static std::optional<long long> parse_proc_kb(const std::string& data,
                                              const char* prefix)
{
    std::istringstream stream(data);
    std::string line;
    const size_t prefix_len = std::strlen(prefix);
    while (std::getline(stream, line)) {
        if (line.rfind(prefix, 0) != 0)
            continue;
        std::istringstream value(line.substr(prefix_len));
        long long kb = -1;
        if (!(value >> kb) || kb < 0)
            return std::nullopt;
        return kb;
    }
    return std::nullopt;
}

static std::optional<long long> proc_memory_kb(pid_t pid,
                                               const char* wanted)
{
    if (std::strcmp(wanted, "pss") == 0) {
        auto rollup = proc_read_text(pid, "smaps_rollup");
        if (!rollup)
            return std::nullopt;
        return parse_proc_kb(*rollup, "Pss:");
    }
    auto status = proc_read_text(pid, "status");
    if (!status)
        return std::nullopt;
    return parse_proc_kb(*status, "VmRSS:");
}

static std::optional<std::string> proc_read_path(const char* path)
{
    int fd = ::open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0)
        return std::nullopt;
    std::string data;
    char buffer[4096];
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            break;
        data.append(buffer, static_cast<size_t>(n));
        if (data.size() > 4096) {
            ::close(fd);
            return std::nullopt;
        }
    }
    ::close(fd);
    if (data.empty())
        return std::nullopt;
    return data;
}

static std::optional<double> proc_uptime_seconds()
{
    struct timespec ts {};
    if (::clock_gettime(CLOCK_BOOTTIME, &ts) == 0 &&
        ts.tv_sec >= 0 && ts.tv_nsec >= 0 &&
        ts.tv_nsec < 1000000000L) {
        return static_cast<double>(ts.tv_sec) +
               static_cast<double>(ts.tv_nsec) / 1000000000.0;
    }
    auto text = proc_read_path("/proc/uptime");
    if (!text)
        return std::nullopt;
    std::istringstream stream(*text);
    double seconds = 0.0;
    if (!(stream >> seconds) || seconds < 0.0)
        return std::nullopt;
    return seconds;
}

static std::map<std::string, std::string> load_state_file(const fs::path& path)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0) {
        if (errno == ENOENT)
            return {};
        fail("STATE_READ_FAILED");
    }
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
        fail("STATE_UNSAFE");
    auto values = parse_key_values(read_file_nofollow(path, 1024 * 1024));
    if (!values.count("format") || values["format"] != "loa-runtime-state/v1")
        fail("STATE_CORRUPT");
    return values;
}

static std::string state_value(const std::map<std::string, std::string>& values,
                               const std::string& key,
                               const std::string& fallback = "")
{
    auto it = values.find(key);
    if (it == values.end() || it->second.empty())
        return fallback;
    return it->second;
}

static pid_t parse_pid(const std::string& text)
{
    if (text.empty() || text.size() > 10)
        return 0;
    long long value = 0;
    for (char c : text) {
        if (!std::isdigit(static_cast<unsigned char>(c)))
            return 0;
        value = value * 10 + (c - '0');
        if (value > INT_MAX)
            return 0;
    }
    if (value <= 0)
        return 0;
    return static_cast<pid_t>(value);
}

static bool valid_start_token(const std::string& text)
{
    if (text.empty() || text.size() > 20)
        return false;
    unsigned long long value = 0;
    for (char c : text) {
        if (!std::isdigit(static_cast<unsigned char>(c)))
            return false;
        unsigned long long digit = static_cast<unsigned long long>(c - '0');
        if (value > (9223372036854775807ULL - digit) / 10ULL)
            return false;
        value = value * 10ULL + digit;
    }
    return value > 0;
}

struct LastGoodState {
    bool present = false;
    std::string state = "stopped";
    std::string db_state = "stopped";
    std::string auth_state = "stopped";
    std::string world_state = "stopped";
    bool auth_ready = false;
    bool world_ready = false;
    std::string last_error;
    long long observed_at_ms = 0;
    long long age_seconds = -1;
};

struct StackStatus {
    std::string state = "stopped";
    std::string db_state = "stopped";
    std::string auth_state = "stopped";
    std::string world_state = "stopped";
    bool auth_ready = false;
    bool world_ready = false;
    bool live = false;
    pid_t supervisor_pid = 0;
    std::string last_error;
    std::string world_step;
    // Also of a run that has ended: they show how far it came.
    std::string world_steps;
    std::string memory_mb;
    // What the supervisor recorded before it ended because of a failure.
    std::string recorded_error;
    std::string recorded_detail;
    std::string identity = "none";
    bool identity_verified = false;
    bool recovery_safe = false;
    std::string failure_class = "none";
    std::string telemetry_state = "unavailable";
    long long heartbeat_age_seconds = -1;
    std::string session_id;
    std::string generation;
    std::string persisted_state;
    LastGoodState last_good;
};

static bool map_db_state(const std::string& raw, std::string& mapped)
{
    if (raw == "ready" || raw == "running") {
        mapped = "running";
        return true;
    }
    if (raw == "starting" || raw == "spawning") {
        mapped = "starting";
        return true;
    }
    if (raw == "stopped" || raw.empty()) {
        mapped = "stopped";
        return true;
    }
    if (raw == "stopping") {
        mapped = "stopping";
        return true;
    }
    if (raw == "degraded") {
        mapped = "degraded";
        return true;
    }
    return false;
}

static bool map_service_state(const std::string& raw, std::string& mapped)
{
    if (raw == "ready" || raw == "running") {
        mapped = "running";
        return true;
    }
    if (raw == "starting" || raw == "spawning") {
        mapped = "starting";
        return true;
    }
    if (raw == "stopped" || raw.empty()) {
        mapped = "stopped";
        return true;
    }
    if (raw == "stopping") {
        mapped = "stopping";
        return true;
    }
    if (raw == "degraded") {
        mapped = "degraded";
        return true;
    }
    return false;
}

static bool is_known_stack_state(const std::string& raw)
{
    return raw == "starting" || raw == "running" ||
           raw == "stopping" || raw == "degraded";
}

static std::string runtime_generation_value(
    const std::map<std::string, std::string>& values)
{
    std::string out;
    for (const char* key : {"supervisor_pid", "supervisor_start", "db_pid",
                            "db_start", "auth_pid", "auth_start", "world_pid",
                            "world_start", "restart_count",
                            "listener_verify_token", "boot_id"}) {
        if (!out.empty())
            out += '|';
        out += state_value(values, key);
    }
    return out;
}

static constexpr long long TELEMETRY_STALE_MS = 15000;

static const char* identity_failure_code(const std::string& identity)
{
    if (identity == "missing")
        return "SUPERVISOR_IDENTITY_MISSING";
    if (identity == "malformed")
        return "SUPERVISOR_IDENTITY_MALFORMED";
    if (identity == "dead")
        return "SUPERVISOR_IDENTITY_DEAD";
    if (identity == "mismatch")
        return "SUPERVISOR_IDENTITY_MISMATCH";
    if (identity == "zombie")
        return "SUPERVISOR_IDENTITY_ZOMBIE";
    if (identity == "unreadable")
        return "SUPERVISOR_IDENTITY_UNREADABLE";
    return "RUNTIME_STATE_STALE";
}

static StackStatus reconcile_status(const Config& cfg)
{
    StackStatus result;
    auto values = load_state_file(cfg.run_dir / "runtime.state");
    if (values.empty())
        return result;
    std::string raw_state = state_value(values, "state", "unknown");
    long long now_wall = wall_millis();
    std::string raw_db = state_value(values, "db_state", "unknown");
    std::string raw_auth = state_value(values, "auth_state", "unknown");
    std::string raw_world = state_value(values, "world_state", "unknown");
    std::string mapped_db;
    std::string mapped_auth;
    std::string mapped_world;
    bool enums_valid = values.count("state") && values.count("db_state") &&
                       values.count("auth_state") &&
                       values.count("world_state") &&
                       map_db_state(raw_db, mapped_db) &&
                       map_service_state(raw_auth, mapped_auth) &&
                       map_service_state(raw_world, mapped_world);
    if (enums_valid && raw_state == "stopped" && mapped_db == "stopped" &&
        mapped_auth == "stopped" && mapped_world == "stopped") {
        result.state = "stopped";
        result.db_state = "stopped";
        result.auth_state = "stopped";
        result.world_state = "stopped";
        result.identity = "stopped";
        result.identity_verified = true;
        result.recovery_safe = false;
        result.telemetry_state = "stopped";
        result.persisted_state = raw_state;
        return result;
    }
    bool schema_valid = enums_valid && is_known_stack_state(raw_state);
    if (schema_valid) {
        result.persisted_state = raw_state;
        result.generation = runtime_generation_value(values);
        result.last_good.present = true;
        result.last_good.state = raw_state;
        result.last_good.db_state = mapped_db;
        result.last_good.auth_state = mapped_auth;
        result.last_good.world_state = mapped_world;
        result.last_good.auth_ready = mapped_auth == "running";
        result.last_good.world_ready = mapped_world == "running";
        result.last_good.last_error = state_value(values, "last_error");
        long long observed = 0;
        if (parse_nonnegative_long_long(
                state_value(values, "state_updated_ms"), observed) &&
                observed > 0 && now_wall > 0) {
            result.last_good.observed_at_ms = observed;
            long long age_ms = now_wall >= observed ? now_wall - observed : 0;
            result.last_good.age_seconds = age_ms / 1000;
        }
    }

    auto short_note = [&](const char* key) {
        std::string note = state_value(values, key);
        return note.size() <= 300 &&
                       note.find_first_not_of("abcdefghijklmnopqrstuvwxyz"
                                              "0123456789_@= ") ==
                           std::string::npos ? note : std::string();
    };
    result.world_steps = short_note("world_steps");
    result.memory_mb = short_note("memory_mb");
    std::string pid_text = state_value(values, "supervisor_pid");
    std::string sup_start = state_value(values, "supervisor_start");
    pid_t sup_pid = parse_pid(pid_text);
    result.supervisor_pid = sup_pid;
    result.session_id = sup_start;
    ProcInfo info;
    std::string identity;
    if (pid_text.empty()) {
        identity = "missing";
        info.kind = ProcKind::Missing;
    } else if (sup_pid <= 0 || sup_start.empty() || sup_start == "0") {
        identity = "malformed";
        info.kind = ProcKind::Malformed;
    } else {
        info = proc_stat_info(sup_pid);
        switch (info.kind) {
        case ProcKind::Ok:
            identity = info.start == sup_start ? "verified" : "mismatch";
            break;
        case ProcKind::Missing:
            identity = "dead";
            break;
        case ProcKind::Zombie:
            identity = "zombie";
            break;
        case ProcKind::Unreadable:
            identity = "unreadable";
            break;
        case ProcKind::Malformed:
            identity = "malformed";
            break;
        }
    }
    result.identity = identity;
    result.identity_verified = identity == "verified";
    result.live = result.identity_verified;

    if (!schema_valid) {
        result.state = "degraded";
        result.db_state = "unverified";
        result.auth_state = "unverified";
        result.world_state = "unverified";
        result.auth_ready = false;
        result.world_ready = false;
        result.recovery_safe = false;
        result.failure_class = "data_invalid";
        result.last_error = "RUNTIME_STATE_INVALID";
        return result;
    }

    bool confirmed_lost = identity == "dead" || identity == "mismatch" ||
                          identity == "zombie";
    if (confirmed_lost && raw_state == "degraded") {
        std::string code = state_value(values, "last_error");
        if (code.size() >= 3 && code.size() <= 61 &&
            code.find_first_not_of("ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_") ==
                std::string::npos) {
            result.recorded_error = code;
            result.recorded_detail = short_note("last_detail");
        }
    }
    if (!result.identity_verified) {
        result.state = "degraded";
        result.db_state = "unverified";
        result.auth_state = "unverified";
        result.world_state = "unverified";
        result.auth_ready = false;
        result.world_ready = false;
        result.recovery_safe = confirmed_lost;
        result.failure_class = confirmed_lost ? "identity_lost"
                                              : "identity_unverified";
        result.last_error = identity_failure_code(identity);
        return result;
    }

    long long heartbeat_ms = 0;
    std::string heartbeat_text = state_value(values, "heartbeat_ms");
    bool has_heartbeat = parse_nonnegative_long_long(
                             heartbeat_text, heartbeat_ms) &&
                         heartbeat_ms > 0;
    result.recovery_safe = false;
    if (!has_heartbeat) {
        result.state = "degraded";
        result.db_state = "unverified";
        result.auth_state = "unverified";
        result.world_state = "unverified";
        result.auth_ready = false;
        result.world_ready = false;
        result.telemetry_state = "unavailable";
        result.failure_class = "telemetry_unverified";
        result.last_error = heartbeat_text.empty()
                                ? "RUNTIME_TELEMETRY_UNAVAILABLE"
                                : "RUNTIME_TELEMETRY_INVALID";
        return result;
    }
    long long now_mono = monotonic_millis();
    if (now_mono <= 0) {
        result.state = "degraded";
        result.db_state = "unverified";
        result.auth_state = "unverified";
        result.world_state = "unverified";
        result.auth_ready = false;
        result.world_ready = false;
        result.telemetry_state = "unavailable";
        result.failure_class = "telemetry_unverified";
        result.last_error = "RUNTIME_TELEMETRY_UNAVAILABLE";
        return result;
    }
    if (now_mono < heartbeat_ms) {
        result.heartbeat_age_seconds = -1;
        result.telemetry_state = "stale";
    } else {
        long long age_ms = now_mono - heartbeat_ms;
        result.heartbeat_age_seconds = age_ms / 1000;
        result.telemetry_state =
            age_ms > TELEMETRY_STALE_MS ? "stale" : "fresh";
    }
    if (result.telemetry_state == "stale") {
        result.state = "degraded";
        result.db_state = "unverified";
        result.auth_state = "unverified";
        result.world_state = "unverified";
        result.auth_ready = false;
        result.world_ready = false;
        result.failure_class = "telemetry_stale";
        result.last_error = "RUNTIME_TELEMETRY_STALE";
        return result;
    }

    result.db_state = mapped_db;
    result.auth_state = mapped_auth;
    result.world_state = mapped_world;
    result.auth_ready = mapped_auth == "running";
    result.world_ready = mapped_world == "running";
    result.last_error = state_value(values, "last_error");
    std::string step = state_value(values, "world_step");
    if (raw_state == "starting" && step.size() <= 40 &&
        step.find_first_not_of("abcdefghijklmnopqrstuvwxyz0123456789_") ==
            std::string::npos)
        result.world_step = step;
    if (raw_state == "running") {
        if (mapped_db != "running" || mapped_auth != "running" ||
            mapped_world != "running") {
            result.state = "degraded";
            result.db_state = "unverified";
            result.auth_state = "unverified";
            result.world_state = "unverified";
            result.auth_ready = false;
            result.world_ready = false;
            result.failure_class = "data_invalid";
            result.last_error = "RUNTIME_STATE_INVALID";
            return result;
        }
        result.state = "running";
        result.failure_class = "none";
    } else if (raw_state == "degraded") {
        if (mapped_db == "running" && mapped_auth == "running" &&
            mapped_world == "running") {
            result.state = "degraded";
            result.db_state = "unverified";
            result.auth_state = "unverified";
            result.world_state = "unverified";
            result.auth_ready = false;
            result.world_ready = false;
            result.failure_class = "data_invalid";
            result.last_error = "RUNTIME_STATE_INVALID";
            return result;
        }
        result.state = "degraded";
        result.failure_class = "service";
        result.recovery_safe = true;
    } else {
        result.state = raw_state;
        result.failure_class = "none";
    }
    return result;
}

static bool confirmed_lost_identity(const std::string& identity)
{
    return identity == "dead" || identity == "mismatch" ||
           identity == "zombie";
}

static bool manual_stop_present(const Config& cfg)
{
    if (cfg.state_dir.empty())
        return false;
    struct stat dir_st {};
    if (::lstat(cfg.state_dir.c_str(), &dir_st) != 0) {
        if (errno == ENOENT)
            return false;
        fail("STATE_READ_FAILED");
    }
    if (S_ISLNK(dir_st.st_mode) || !S_ISDIR(dir_st.st_mode) ||
        dir_st.st_uid != ::geteuid() || (dir_st.st_mode & 077) != 0)
        fail("STATE_UNSAFE");
    fs::path path = cfg.state_dir / "manual-stop";
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0) {
        if (errno == ENOENT)
            return false;
        fail("STATE_READ_FAILED");
    }
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) ||
        st.st_uid != ::geteuid() || st.st_size < 0 || st.st_size > 256)
        fail("STATE_UNSAFE");
    std::string text;
    try {
        text = read_file_nofollow(path, 256);
    } catch (const Failure&) {
        fail("STATE_UNSAFE");
    }
    if (text.find("format=loa-manual-stop/v1") == std::string::npos ||
        text.find("stop=manual") == std::string::npos)
        fail("STATE_UNSAFE");
    return true;
}

static bool write_all_fd(int fd, const std::string& data);

static bool valid_boot_id(const std::string& text)
{
    if (text.size() < 8 || text.size() > 64)
        return false;
    for (unsigned char c : text) {
        if (!(std::isxdigit(c) || c == '-'))
            return false;
    }
    return true;
}

static bool current_boot_id(std::string& out)
{
    struct stat st {};
    if (::lstat("/proc/sys/kernel/random/boot_id", &st) != 0)
        return false;
    std::string text;
    try {
        text = read_file_nofollow("/proc/sys/kernel/random/boot_id", 128);
    } catch (const Failure&) {
        return false;
    }
    text = trim(text);
    if (!valid_boot_id(text))
        return false;
    out = text;
    return true;
}

static bool read_pending_boot_marker(const Config& cfg, std::string& boot_id,
                                     std::string& generation)
{
    fs::path marker = cfg.state_dir / "pending-boot";
    struct stat st {};
    if (::lstat(marker.c_str(), &st) != 0) {
        if (errno == ENOENT)
            return false;
        fail("STATE_READ_FAILED");
    }
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) ||
        st.st_uid != ::geteuid() || st.st_size < 0 || st.st_size > 512)
        fail("STATE_UNSAFE");
    std::string text;
    try {
        text = read_file_nofollow(marker, 512);
    } catch (const Failure&) {
        fail("STATE_UNSAFE");
    }
    auto values = parse_key_values(text);
    if (!values.count("format") ||
        values["format"] != "loa-pending-boot/v1" ||
        !values.count("boot_id") || !valid_boot_id(values["boot_id"]) ||
        !values.count("generation") || values["generation"].empty())
        fail("STATE_UNSAFE");
    boot_id = values["boot_id"];
    generation = values["generation"];
    return true;
}

static void write_state_marker(const Config& cfg, const std::string& name,
                               const std::string& payload)
{
    struct stat dir_st {};
    if (::lstat(cfg.state_dir.c_str(), &dir_st) != 0 ||
        S_ISLNK(dir_st.st_mode) || !S_ISDIR(dir_st.st_mode) ||
        dir_st.st_uid != ::geteuid() || (dir_st.st_mode & 077) != 0)
        fail("STATE_UNSAFE");
    fs::path marker = cfg.state_dir / name;
    struct stat existing {};
    if (::lstat(marker.c_str(), &existing) == 0 &&
        (S_ISLNK(existing.st_mode) || !S_ISREG(existing.st_mode) ||
         existing.st_uid != ::geteuid()))
        fail("STATE_UNSAFE");
    fs::path temp = cfg.state_dir /
        (name + ".tmp." + std::to_string(::getpid()));
    int fd = ::open(temp.c_str(),
                    O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0)
        fail("STATE_WRITE_FAILED");
    bool ok = write_all_fd(fd, payload) && ::fsync(fd) == 0 &&
              ::close(fd) == 0;
    fd = -1;
    if (!ok) {
        ::unlink(temp.c_str());
        fail("STATE_WRITE_FAILED");
    }
    if (::rename(temp.c_str(), marker.c_str()) != 0) {
        ::unlink(temp.c_str());
        fail("STATE_WRITE_FAILED");
    }
    int dir_fd = ::open(cfg.state_dir.c_str(),
                        O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (dir_fd >= 0) {
        ::fsync(dir_fd);
        ::close(dir_fd);
    }
}

static void write_pending_boot_marker(const Config& cfg,
                                      const std::string& boot_id,
                                      const std::string& generation)
{
    write_state_marker(cfg, "pending-boot",
                       "format=loa-pending-boot/v1\nboot_id=" + boot_id +
                       "\ngeneration=" + generation + "\n");
}

static bool path_present(const fs::path& path)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) == 0)
        return true;
    if (errno == ENOENT)
        return false;
    fail("STATE_READ_FAILED");
}

// The runtime records this after its first runtime.state is on disk. It tells
// a fresh install apart from an install whose runtime.state has gone missing.
static bool read_runtime_started_marker(const Config& cfg,
                                        std::string& boot_id)
{
    boot_id.clear();
    fs::path marker = cfg.state_dir / "runtime-started";
    if (!path_present(marker))
        return false;
    struct stat st {};
    if (::lstat(marker.c_str(), &st) != 0 || !S_ISREG(st.st_mode) ||
        st.st_uid != ::geteuid() || st.st_size < 0 || st.st_size > 512)
        fail("STATE_UNSAFE");
    std::map<std::string, std::string> values;
    try {
        values = parse_key_values(read_file_nofollow(marker, 512));
    } catch (const Failure&) {
        fail("STATE_UNSAFE");
    }
    if (values["format"] != "loa-runtime-started/v1" ||
        (!values["boot_id"].empty() && !valid_boot_id(values["boot_id"])))
        fail("STATE_UNSAFE");
    boot_id = values["boot_id"];
    return true;
}

// Refuses when a server ran here before but its runtime.state is gone. Only a
// device restart since that run proves that none of its processes survived.
//
// The listener socket and companion_runtime.out are deliberately not evidence:
// both appear before the first runtime.state, so a first start killed in
// between would otherwise block every later start.
static void refuse_lost_runtime_state(const Config& cfg)
{
    std::string recorded_boot;
    bool marker = read_runtime_started_marker(cfg, recorded_boot);
    bool ran_before = marker;
    for (const fs::path& trace : {
             cfg.run_dir / "authserver.pid", cfg.run_dir / "worldserver.pid",
             cfg.log_dir / "runtime.log", cfg.log_dir / "authserver.out",
             cfg.log_dir / "worldserver.out", cfg.state_dir / "pending-boot"})
        ran_before = path_present(trace) || ran_before;
    if (!ran_before)
        return;
    std::string boot;
    if (!current_boot_id(boot))
        fail("RECOVERY_BOOT_UNVERIFIED");
    if (!recorded_boot.empty() && recorded_boot != boot)
        return;
    if (recorded_boot.empty())
        write_state_marker(cfg, "runtime-started",
                           "format=loa-runtime-started/v1\nboot_id=" + boot +
                           "\n");
    fail("RECOVERY_STATE_LOST");
}

enum class RecoveryBootRelation { Current, Previous, Legacy };

struct RecoveryBoot {
    RecoveryBootRelation relation = RecoveryBootRelation::Legacy;
};

static RecoveryBoot resolve_recovery_boot(const Config& cfg,
                                          const std::map<std::string, std::string>& values,
                                          bool pending,
                                          const StackStatus& status)
{
    std::string stored = state_value(values, "boot_id");
    if (stored.empty() && !pending)
        return RecoveryBoot{RecoveryBootRelation::Legacy};
    std::string boot;
    if (!current_boot_id(boot))
        fail("RECOVERY_BOOT_UNVERIFIED");
    if (!stored.empty()) {
        if (!valid_boot_id(stored))
            fail("RECOVERY_NOT_SAFE");
        return RecoveryBoot{stored == boot ? RecoveryBootRelation::Current
                                           : RecoveryBootRelation::Previous};
    }
    std::string marker_boot;
    std::string marker_generation;
    if (!read_pending_boot_marker(cfg, marker_boot, marker_generation)) {
        write_pending_boot_marker(cfg, boot, status.generation);
        fail("RECOVERY_PENDING_ACTION");
    }
    if (marker_generation != status.generation) {
        write_pending_boot_marker(cfg, boot, status.generation);
        fail("RECOVERY_PENDING_ACTION");
    }
    if (marker_boot == boot)
        fail("RECOVERY_PENDING_ACTION");
    return RecoveryBoot{RecoveryBootRelation::Previous};
}

static bool game_port_bindable(int port)
{
    int fd = ::socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0)
        return false;
    int one = 1;
    ::setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    sockaddr_in addr {};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<uint16_t>(port));
    addr.sin_addr = listen_in_addr;
    // An address this device no longer has is in nobody's use either.
    bool ok = ::bind(fd, reinterpret_cast<sockaddr*>(&addr),
                     sizeof(addr)) == 0 || errno == EADDRNOTAVAIL;
    ::close(fd);
    return ok;
}

static void verify_runtime_lock_free(const Config& cfg)
{
    fs::path path = cfg.run_dir / ".runtime.lock";
    int fd = ::open(path.c_str(),
                    O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK,
                    0600);
    if (fd < 0) {
        if (errno == ELOOP)
            fail("RECOVERY_LOCK_UNSAFE");
        fail("RECOVERY_LOCK_UNAVAILABLE");
    }
    struct stat st {};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) ||
        st.st_uid != ::geteuid()) {
        ::close(fd);
        fail("RECOVERY_LOCK_UNSAFE");
    }
    if (::flock(fd, LOCK_EX | LOCK_NB) != 0) {
        int saved = errno;
        ::close(fd);
        if (saved == EWOULDBLOCK)
            fail("RUNTIME_LOCKED");
        fail("RECOVERY_LOCK_UNAVAILABLE");
    }
    ::flock(fd, LOCK_UN);
    ::close(fd);
}

static void verify_recovery_db_dir(const Config& cfg)
{
    struct stat st {};
    if (::lstat(cfg.db_data_dir.c_str(), &st) != 0) {
        fail("RECOVERY_DB_UNAVAILABLE",
             loa_diag::stage_errno("db_data_dir_lstat", errno));
    }
    if (S_ISLNK(st.st_mode) || !S_ISDIR(st.st_mode)) {
        fail("RECOVERY_DB_UNAVAILABLE",
             loa_diag::stage_errno("db_data_dir_type", 0));
    }
    if (st.st_uid != ::geteuid()) {
        fail("RECOVERY_DB_UNAVAILABLE",
             loa_diag::stage_errno("db_data_dir_owner", 0));
    }
    fs::path marker = cfg.db_data_dir / ".loa-init-complete";
    struct stat marker_st {};
    if (::lstat(marker.c_str(), &marker_st) == 0) {
        if (S_ISLNK(marker_st.st_mode) || !S_ISREG(marker_st.st_mode) ||
            marker_st.st_uid != ::geteuid() || marker_st.st_size < 0 ||
            marker_st.st_size > 4096) {
            fail("RECOVERY_DB_UNAVAILABLE",
                 loa_diag::stage_errno("db_marker_type", 0));
        }
        std::string text;
        try {
            text = read_file_nofollow(marker, 4096);
        } catch (const Failure&) {
            fail("RECOVERY_DB_UNAVAILABLE",
                 loa_diag::stage_errno("db_marker_read", 0));
        }
        if (text.find("format=loa-db-init/v1") == std::string::npos) {
            fail("RECOVERY_DB_UNAVAILABLE",
                 loa_diag::stage_errno("db_marker_format", 0));
        }
    } else if (errno != ENOENT) {
        fail("RECOVERY_DB_UNAVAILABLE",
             loa_diag::stage_errno("db_marker_lstat", errno));
    }
}

static void verify_role_absent(const Config& cfg, const std::string& role)
{
    if (role != "db" && role != "auth" && role != "world")
        fail("RECOVERY_NOT_SAFE");
    std::string scan_detail;
    loa_process_guard::ScanState scan =
        loa_process_guard::scan_binary_processes(role_binary(cfg, role), 0,
                                                 cfg.native_lib_dir,
                                                 &scan_detail);
    if (role == "db") {
        if (scan == loa_process_guard::ScanState::Present)
            fail("RECOVERY_DB_IN_USE", scan_detail);
        if (scan == loa_process_guard::ScanState::Unverified)
            fail("SOCKET_STATE_AMBIGUOUS", scan_detail);
        std::string socket_detail;
        std::string code = loa_socket_guard::probe_stale_socket(
            cfg.socket_path, cfg.run_dir, -1,
            scan == loa_process_guard::ScanState::Absent, &socket_detail);
        if (!code.empty())
            fail(code, socket_detail);
        return;
    }
    if (role == "auth") {
        if (!game_port_bindable(cfg.auth_port))
            fail("AUTH_PORT_IN_USE");
        if (scan == loa_process_guard::ScanState::Present)
            fail("RECOVERY_ORPHAN_ALIVE", scan_detail);
        if (scan == loa_process_guard::ScanState::Unverified)
            fail("RECOVERY_ORPHAN_UNVERIFIED", scan_detail);
        return;
    }
    if (!game_port_bindable(cfg.world_port))
        fail("WORLD_PORT_IN_USE");
    if (scan == loa_process_guard::ScanState::Present)
        fail("RECOVERY_ORPHAN_ALIVE", scan_detail);
    if (scan == loa_process_guard::ScanState::Unverified)
        fail("RECOVERY_ORPHAN_UNVERIFIED", scan_detail);
}

// For a role that was about to be launched and has no PID on record. Without a
// device restart in between this is proof only after the runtime lock was free
// or taken by us: a forked child keeps that lock until it executes its binary,
// and from then on the process scan finds it.
static void verify_spawning_absence(const Config& cfg,
                                    const std::string& role,
                                    const RecoveryBoot& boot)
{
    if (boot.relation == RecoveryBootRelation::Legacy)
        fail("RECOVERY_NOT_SAFE");
    verify_role_absent(cfg, role);
}

static RecoveryBoot verify_recovery_ready(const Config& cfg,
                                          const StackStatus& status,
                                          RecoveryMode mode,
                                          const RuntimeLockGuard* held_lock = nullptr)
{
    bool allow_pending = explicit_preparation(mode);
    bool allow_manual_stop = explicit_preparation(mode);
    if (status.live || status.failure_class != "identity_lost" ||
        !status.recovery_safe || status.state != "degraded" ||
        !confirmed_lost_identity(status.identity) ||
        !status.last_good.present)
        fail("RECOVERY_NOT_SAFE");
    bool pending = status.last_good.state == "starting" ||
                   status.last_good.state == "stopping";
    if (pending && !allow_pending)
        fail("RECOVERY_PENDING_ACTION");
    if (!pending && status.last_good.state != "running" &&
        status.last_good.state != "degraded")
        fail("RECOVERY_NOT_SAFE");
    if (!allow_manual_stop && manual_stop_present(cfg))
        fail("RECOVERY_MANUAL_STOP");
    RecoveryBoot boot = resolve_recovery_boot(
        cfg, load_state_file(cfg.run_dir / "runtime.state"), pending, status);
    if (held_lock)
        held_lock->verify_held(cfg);
    else
        verify_runtime_lock_free(cfg);
    auto values = load_state_file(cfg.run_dir / "runtime.state");
    struct ChildCheck {
        const char* prefix;
        const std::string* role_state;
        bool exists = false;
        bool matching = false;
    };
    ChildCheck checks[3] = {
        {"db", &status.last_good.db_state},
        {"auth", &status.last_good.auth_state},
        {"world", &status.last_good.world_state}
    };
    std::set<pid_t> seen_pids;
    std::vector<std::pair<std::string, pid_t>> identity_checks;
    for (ChildCheck& item : checks) {
        std::string prefix(item.prefix);
        std::string pid_text = state_value(values, prefix + "_pid");
        std::string start = state_value(values, prefix + "_start");
        if (pid_text.empty() && start.empty()) {
            std::string raw_role = state_value(values, prefix + "_state");
            if (raw_role.empty() || raw_role == "stopped")
                continue;
            if (raw_role == "spawning" && allow_pending) {
                verify_spawning_absence(cfg, prefix, boot);
                continue;
            }
            fail("RECOVERY_NOT_SAFE");
        }
        if (pid_text.empty() || start.empty() ||
            !valid_start_token(start))
            fail("RECOVERY_NOT_SAFE");
        pid_t pid = parse_pid(pid_text);
        if (pid <= 0 || pid == ::getpid() || pid == ::getppid())
            fail("RECOVERY_NOT_SAFE");
        if (!seen_pids.insert(pid).second)
            fail("RECOVERY_NOT_SAFE");
        if (boot.relation == RecoveryBootRelation::Previous)
            continue;
        ProcInfo info = proc_stat_info(pid);
        if (info.kind == ProcKind::Ok) {
            if (boot.relation == RecoveryBootRelation::Legacy) {
                if (info.start == start)
                    fail("RECOVERY_BOOT_UNVERIFIED");
            } else if (info.start == start) {
                if (!live_matching_owned(pid, start))
                    continue;
                item.exists = true;
                item.matching = true;
                identity_checks.push_back({prefix, pid});
            }
        } else if (info.kind != ProcKind::Missing &&
                   info.kind != ProcKind::Zombie) {
            fail("RECOVERY_ORPHAN_UNVERIFIED");
        }
    }
    for (const auto& check : identity_checks) {
        bool unverified = false;
        std::string identity_detail;
        bool matches = loa_process_guard::pid_matches_binary(
            check.second, role_binary(cfg, check.first), unverified,
            cfg.native_lib_dir, &identity_detail);
        if (unverified || !matches) {
            if (identity_detail.empty())
                identity_detail = loa_diag::stage_errno(
                    "orphan_identity_mismatch", 0);
            fail("RECOVERY_ORPHAN_UNVERIFIED", identity_detail);
        }
    }
    bool auth_bindable = game_port_bindable(cfg.auth_port);
    if (!auth_bindable && !checks[1].matching)
        fail("AUTH_PORT_IN_USE");
    bool world_bindable = game_port_bindable(cfg.world_port);
    if (!world_bindable && !checks[2].matching)
        fail("WORLD_PORT_IN_USE");
    verify_recovery_db_dir(cfg);
    if (!allow_manual_stop && manual_stop_present(cfg))
        fail("RECOVERY_MANUAL_STOP");
    StackStatus fresh = reconcile_status(cfg);
    auto fresh_values = load_state_file(cfg.run_dir / "runtime.state");
    bool fresh_pending = fresh.last_good.state == "starting" ||
                         fresh.last_good.state == "stopping";
    RecoveryBoot fresh_boot = resolve_recovery_boot(
        cfg, fresh_values, fresh_pending, fresh);
    if (fresh.live || fresh.failure_class != "identity_lost" ||
        !fresh.recovery_safe ||
        !confirmed_lost_identity(fresh.identity) ||
        fresh.generation != status.generation ||
        fresh.last_good.state != status.last_good.state ||
        fresh.session_id != status.session_id ||
        fresh_values != values ||
        fresh_boot.relation != boot.relation)
        fail("RECOVERY_GENERATION_CHANGED");
    if (held_lock)
        held_lock->verify_held(cfg);
    else
        verify_runtime_lock_free(cfg);
    return boot;
}

static void emit_last_good(const LastGoodState& good)
{
    if (!good.present) {
        std::cout << "null";
        return;
    }
    std::cout << "{\"state\":" << json_escape(good.state)
              << ",\"database\":{\"state\":" << json_escape(good.db_state)
              << "},\"services\":["
              << "{\"name\":\"auth\",\"state\":" << json_escape(good.auth_state)
              << ",\"ready\":" << (good.auth_ready ? "true" : "false") << "},"
              << "{\"name\":\"world\",\"state\":" << json_escape(good.world_state)
              << ",\"ready\":" << (good.world_ready ? "true" : "false") << "}],"
              << "\"last_error\":";
    if (good.last_error.empty())
        std::cout << "null";
    else
        std::cout << json_escape(good.last_error);
    std::cout << ",\"observed_at_ms\":" << good.observed_at_ms
              << ",\"age_seconds\":" << good.age_seconds << "}";
}

static void emit_status(const Config& cfg)
{
    StackStatus status = reconcile_status(cfg);
    std::cout << "{\"state\":" << json_escape(status.state)
              << ",\"database\":{\"state\":" << json_escape(status.db_state)
              << "},\"services\":["
              << "{\"name\":\"auth\",\"state\":" << json_escape(status.auth_state)
              << ",\"ready\":" << (status.auth_ready ? "true" : "false") << "},"
              << "{\"name\":\"world\",\"state\":" << json_escape(status.world_state)
              << ",\"ready\":" << (status.world_ready ? "true" : "false");
    if (!status.world_step.empty())
        std::cout << ",\"loading\":" << json_escape(status.world_step);
    std::cout << "}],"
              << "\"last_error\":";
    if (status.last_error.empty())
        std::cout << "null";
    else
        std::cout << json_escape(status.last_error);
    std::cout << ",\"identity\":" << json_escape(status.identity)
              << ",\"identity_verified\":" << (status.identity_verified ? "true" : "false")
              << ",\"recovery_safe\":" << (status.recovery_safe ? "true" : "false")
              << ",\"failure_class\":" << json_escape(status.failure_class)
              << ",\"telemetry\":{\"state\":" << json_escape(status.telemetry_state)
              << ",\"heartbeat_age_seconds\":" << status.heartbeat_age_seconds << "}"
              << ",\"session_id\":";
    if (status.session_id.empty())
        std::cout << "null";
    else
        std::cout << json_escape(status.session_id);
    std::cout << ",\"runtime_generation\":";
    if (status.generation.empty())
        std::cout << "null";
    else
        std::cout << json_escape(status.generation);
    std::cout << ",\"persisted_state\":";
    if (status.persisted_state.empty())
        std::cout << "null";
    else
        std::cout << json_escape(status.persisted_state);
    std::cout << ",\"last_good\":";
    emit_last_good(status.last_good);
    if (!status.world_steps.empty())
        std::cout << ",\"loading_steps\":" << json_escape(status.world_steps);
    if (!status.memory_mb.empty())
        std::cout << ",\"memory_mb\":" << json_escape(status.memory_mb);
    if (!status.recorded_error.empty())
        std::cout << ",\"recorded_error\":"
                  << json_escape(status.recorded_error);
    if (!status.recorded_detail.empty())
        std::cout << ",\"recorded_detail\":"
                  << json_escape(status.recorded_detail);
    std::cout << ",\"shutdown_timeout_seconds\":" << cfg.shutdown_timeout
              << "}" << std::endl;
}

struct RunResult {
    bool ok = false;
    bool timed_out = false;
    int exit_code = -1;
    std::string out;
    std::string err;
};

static RunResult run_process(const std::vector<std::string>& args,
                             int timeout_seconds, int max_output = 1024 * 1024)
{
    RunResult result;
    if (args.empty() || args[0].empty() || args[0][0] != '/')
        fail("WORKER_UNAVAILABLE");
    struct stat st {};
    if (::lstat(args[0].c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
        !S_ISREG(st.st_mode) || ::access(args[0].c_str(), X_OK) != 0)
        fail("WORKER_UNAVAILABLE");
    int out_pipe[2] = {-1, -1};
    int err_pipe[2] = {-1, -1};
    if (::pipe(out_pipe) != 0 || ::pipe(err_pipe) != 0) {
        if (out_pipe[0] >= 0) { ::close(out_pipe[0]); ::close(out_pipe[1]); }
        if (err_pipe[0] >= 0) { ::close(err_pipe[0]); ::close(err_pipe[1]); }
        fail("PIPE_FAILED");
    }
    pid_t pid = ::fork();
    if (pid < 0) {
        ::close(out_pipe[0]); ::close(out_pipe[1]);
        ::close(err_pipe[0]); ::close(err_pipe[1]);
        fail("FORK_FAILED");
    }
    if (pid == 0) {
        ::setpgid(0, 0);
        ::prctl(PR_SET_PDEATHSIG, SIGTERM);
        ::close(out_pipe[0]);
        ::close(err_pipe[0]);
        int devnull = ::open("/dev/null", O_RDONLY);
        if (devnull >= 0) {
            ::dup2(devnull, STDIN_FILENO);
            ::close(devnull);
        }
        ::dup2(out_pipe[1], STDOUT_FILENO);
        ::dup2(err_pipe[1], STDERR_FILENO);
        ::close(out_pipe[1]);
        ::close(err_pipe[1]);
        std::vector<char*> argv;
        for (const auto& arg : args)
            argv.push_back(const_cast<char*>(arg.c_str()));
        argv.push_back(nullptr);
        ::execv(args[0].c_str(), argv.data());
        ::_exit(127);
    }
    ::close(out_pipe[1]);
    ::close(err_pipe[1]);
    struct pollfd fds[2];
    fds[0].fd = out_pipe[0];
    fds[0].events = POLLIN;
    fds[1].fd = err_pipe[0];
    fds[1].events = POLLIN;
    bool out_open = true;
    bool err_open = true;
    int status = 0;
    bool reaped = false;
    auto deadline = std::chrono::steady_clock::now() +
                    std::chrono::seconds(timeout_seconds);
    while (out_open || err_open || !reaped) {
        if (!reaped) {
            pid_t rc = ::waitpid(pid, &status, WNOHANG);
            if (rc == pid)
                reaped = true;
        }
        if (!out_open && !err_open && reaped)
            break;
        if (std::chrono::steady_clock::now() > deadline) {
            result.timed_out = true;
            ::kill(-pid, SIGKILL);
            ::kill(pid, SIGKILL);
            if (!reaped)
                ::waitpid(pid, &status, 0);
            break;
        }
        int count = 0;
        if (out_open)
            fds[count++] = fds[0];
        if (err_open)
            fds[count++] = fds[1];
        int prc = count > 0 ? ::poll(fds, static_cast<nfds_t>(count), 50) : 0;
        if (prc > 0) {
            char buffer[4096];
            if (out_open && (fds[0].revents & (POLLIN | POLLHUP | POLLERR))) {
                ssize_t n = ::read(out_pipe[0], buffer, sizeof(buffer));
                if (n > 0 && result.out.size() < static_cast<size_t>(max_output))
                    result.out.append(
                        buffer,
                        std::min(static_cast<size_t>(n),
                                 static_cast<size_t>(max_output) - result.out.size()));
                else if (n <= 0)
                    out_open = false;
            }
            if (err_open && (fds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
                ssize_t n = ::read(err_pipe[0], buffer, sizeof(buffer));
                if (n > 0 && result.err.size() < static_cast<size_t>(max_output))
                    result.err.append(
                        buffer,
                        std::min(static_cast<size_t>(n),
                                 static_cast<size_t>(max_output) - result.err.size()));
                else if (n <= 0)
                    err_open = false;
            }
        }
    }
    ::close(out_pipe[0]);
    ::close(err_pipe[0]);
    if (WIFEXITED(status)) {
        result.exit_code = WEXITSTATUS(status);
        result.ok = result.exit_code == 0 && !result.timed_out;
    } else if (WIFSIGNALED(status)) {
        result.exit_code = 128 + WTERMSIG(status);
    }
    return result;
}

struct DbCredentials {
    std::string user;
    std::string password;
};

static DbCredentials load_db_credentials(const Config& cfg)
{
    fs::path path = cfg.config_dir / "db-credentials";
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
        !S_ISREG(st.st_mode) || st.st_uid != ::geteuid() ||
        (st.st_mode & 077) != 0)
        fail("SQL_QUERY_FAILED");
    auto values = parse_key_values(read_file_nofollow(path, 8192));
    auto user = values.find("DB_USER");
    auto password = values.find("DB_PASSWORD");
    if (user == values.end() || password == values.end() ||
        user->second.empty() || password->second.empty())
        fail("SQL_QUERY_FAILED");
    DbCredentials creds{user->second, password->second};
    for (const std::string* value : {&creds.user, &creds.password}) {
        for (unsigned char c : *value) {
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                  (c >= '0' && c <= '9') || c == '_'))
                fail("SQL_QUERY_FAILED");
        }
    }
    return creds;
}

struct QueryResult {
    bool ok = false;
    bool timed_out = false;
    std::string out;
};

static void sweep_stale_readiness_cnf(const fs::path& run_dir)
{
    const std::string prefix = ".readiness-cnf.";
    std::error_code ec;
    for (fs::directory_iterator iter(run_dir, ec), end; !ec && iter != end;
         iter.increment(ec)) {
        std::string name = iter->path().filename().string();
        if (name.rfind(prefix, 0) != 0)
            continue;
        size_t dot = name.find('.', prefix.size());
        if (dot == std::string::npos)
            continue;
        std::string pid_text = name.substr(prefix.size(), dot - prefix.size());
        long long pid = 0;
        bool digits = !pid_text.empty();
        for (char c : pid_text) {
            if (!std::isdigit(static_cast<unsigned char>(c))) {
                digits = false;
                break;
            }
            pid = pid * 10 + (c - '0');
            if (pid > INT_MAX) {
                digits = false;
                break;
            }
        }
        if (!digits || pid <= 0 || pid == ::getpid())
            continue;
        if (::kill(static_cast<pid_t>(pid), 0) == 0 || errno == EPERM)
            continue;
        struct stat st {};
        if (::lstat(iter->path().c_str(), &st) != 0 ||
            S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) ||
            st.st_uid != ::geteuid())
            continue;
        ::unlink(iter->path().c_str());
    }
}

static QueryResult query_database(const Config& cfg, const DbCredentials& creds,
                                  const std::string& sql,
                                  const std::string& database = "")
{
    QueryResult result;
    struct stat dir_st {};
    if (::lstat(cfg.run_dir.c_str(), &dir_st) != 0 ||
        S_ISLNK(dir_st.st_mode) || !S_ISDIR(dir_st.st_mode))
        fail("RUN_DIR_UNAVAILABLE");
    sweep_stale_readiness_cnf(cfg.run_dir);
    static unsigned long seq = 0;
    fs::path cnf = cfg.run_dir /
        (".readiness-cnf." + std::to_string(static_cast<long long>(::getpid())) +
         "." + std::to_string(++seq));
    std::string content = "[client]\n";
    content += "user=" + creds.user + "\n";
    content += "password=" + creds.password + "\n";
    content += "socket=\"" + cfg.socket_path.string() + "\"\n";
    content += "protocol=socket\nconnect-timeout=5\n";
    int fd = ::open(cnf.c_str(), O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC | O_NOFOLLOW,
                    0600);
    if (fd < 0)
        fail("SQL_QUERY_FAILED");
    bool write_ok = true;
    size_t done = 0;
    while (done < content.size()) {
        ssize_t n = ::write(fd, content.data() + done, content.size() - done);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0) {
            write_ok = false;
            break;
        }
        done += static_cast<size_t>(n);
    }
    if (::close(fd) != 0)
        write_ok = false;
    if (!write_ok) {
        ::unlink(cnf.c_str());
        fail("SQL_QUERY_FAILED");
    }
    std::vector<std::string> args = {
        cfg.mariadb_cli.string(), "--defaults-file=" + cnf.string(), "-N", "-B"
    };
    if (!database.empty())
        args.push_back(database);
    args.push_back("-e");
    args.push_back(sql);
    RunResult run;
    try {
        run = run_process(args, 15, 256 * 1024);
    } catch (...) {
        ::unlink(cnf.c_str());
        throw;
    }
    ::unlink(cnf.c_str());
    result.timed_out = run.timed_out;
    result.out = std::move(run.out);
    result.ok = run.ok;
    return result;
}

struct ServerMetrics {
    std::optional<long long> uptime_seconds;
    std::optional<long long> memory_kb;
    std::string memory_source = "unavailable";
    std::optional<long long> players_online;
    std::optional<long long> active_bots;
};

static ServerMetrics collect_metrics(const Config& cfg, const StackStatus& status,
                                     const std::map<std::string, std::string>& values)
{
    ServerMetrics metrics;
    if (status.live) {
        std::string start = state_value(values, "supervisor_start");
        long long ticks = 0;
        bool ticks_ok = !start.empty();
        for (char c : start) {
            if (!std::isdigit(static_cast<unsigned char>(c))) {
                ticks_ok = false;
                break;
            }
            ticks = ticks * 10 + (c - '0');
            if (ticks > LLONG_MAX / 2) {
                ticks_ok = false;
                break;
            }
        }
        long clk = ::sysconf(_SC_CLK_TCK);
        auto uptime = proc_uptime_seconds();
        if (ticks_ok && ticks >= 0 && clk > 0 && uptime) {
            double start_seconds = static_cast<double>(ticks) /
                                   static_cast<double>(clk);
            double elapsed = *uptime - start_seconds;
            if (elapsed >= 0.0)
                metrics.uptime_seconds = static_cast<long long>(elapsed);
        }
        std::map<pid_t, std::string> pids;
        auto add_pid = [&](const char* pid_key, const char* start_key) {
            pid_t pid = parse_pid(state_value(values, pid_key));
            std::string start = state_value(values, start_key);
            if (pid > 0 && pid_matches(pid, start))
                pids.emplace(pid, start);
        };
        add_pid("supervisor_pid", "supervisor_start");
        add_pid("db_pid", "db_start");
        add_pid("auth_pid", "auth_start");
        add_pid("world_pid", "world_start");
        if (!pids.empty()) {
            for (const char* wanted : {"pss", "rss"}) {
                long long total = 0;
                bool all_ok = true;
                for (const auto& entry : pids) {
                    if (!pid_matches(entry.first, entry.second)) {
                        all_ok = false;
                        break;
                    }
                    auto kb = proc_memory_kb(entry.first, wanted);
                    if (!kb || !pid_matches(entry.first, entry.second)) {
                        all_ok = false;
                        break;
                    }
                    total += *kb;
                }
                if (all_ok) {
                    metrics.memory_kb = total;
                    metrics.memory_source = wanted;
                    break;
                }
            }
        } else {
            metrics.memory_kb = 0;
            metrics.memory_source = "none";
        }
    } else if (status.state == "stopped") {
        metrics.memory_kb = 0;
        metrics.memory_source = "none";
    }
    if (status.db_state == "running") {
        try {
            DbCredentials creds = load_db_credentials(cfg);
            auto result = query_database(
                cfg, creds,
                "SELECT (SELECT COUNT(*) FROM `characters`.`characters` "
                "WHERE `online`=1), (SELECT COUNT(*) FROM "
                "`characters`.`characters` c INNER JOIN "
                "`playerbots`.`playerbots_account_type` p ON "
                "p.`account_id`=c.`account` WHERE c.`online`=1 AND "
                "p.`account_type` IN (1,2))");
            if (result.ok) {
                std::string out = trim(result.out);
                size_t tab = out.find('\t');
                if (tab != std::string::npos && out.find('\t', tab + 1) ==
                        std::string::npos) {
                    auto parse_count = [](const std::string& text,
                                          long long& value) {
                        if (text.empty())
                            return false;
                        value = 0;
                        for (char c : text) {
                            if (!std::isdigit(static_cast<unsigned char>(c)))
                                return false;
                            value = value * 10 + (c - '0');
                            if (value > 10000000)
                                return false;
                        }
                        return true;
                    };
                    long long total_online = 0;
                    long long bots = 0;
                    if (parse_count(out.substr(0, tab), total_online) &&
                        parse_count(out.substr(tab + 1), bots) &&
                        bots <= total_online) {
                        metrics.players_online = total_online - bots;
                        metrics.active_bots = bots;
                    }
                }
            }
        } catch (...) {
        }
    }
    return metrics;
}

static void emit_metrics(const Config& cfg)
{
    StackStatus status = reconcile_status(cfg);
    auto values = load_state_file(cfg.run_dir / "runtime.state");
    ServerMetrics metrics = collect_metrics(cfg, status, values);
    std::cout << "{\"state\":" << json_escape(status.state);
    std::cout << ",\"uptime_seconds\":";
    if (metrics.uptime_seconds)
        std::cout << *metrics.uptime_seconds;
    else
        std::cout << "null";
    std::cout << ",\"memory_kb\":";
    if (metrics.memory_kb)
        std::cout << *metrics.memory_kb;
    else
        std::cout << "null";
    std::cout << ",\"memory_source\":" << json_escape(metrics.memory_source);
    std::cout << ",\"players_online\":";
    if (metrics.players_online)
        std::cout << *metrics.players_online;
    else
        std::cout << "null";
    std::cout << ",\"active_bots\":";
    if (metrics.active_bots)
        std::cout << *metrics.active_bots;
    else
        std::cout << "null";
    std::cout << "}" << std::endl;
}

struct ReadinessItem {
    std::string id;
    std::string status;
    std::string code;
    std::string detail;
};

static std::vector<std::string> split_output_lines(const std::string& text)
{
    std::vector<std::string> lines;
    std::istringstream stream(text);
    std::string line;
    while (std::getline(stream, line)) {
        while (!line.empty() && (line.back() == '\r' || line.back() == '\n'))
            line.pop_back();
        lines.push_back(line);
    }
    return lines;
}

static bool prefix_within(const fs::path& root, const fs::path& candidate)
{
    std::string root_text = root.string();
    std::string candidate_text = candidate.string();
    while (root_text.size() > 1 && root_text.back() == '/')
        root_text.pop_back();
    if (candidate_text == root_text)
        return true;
    if (candidate_text.size() <= root_text.size())
        return false;
    return candidate_text.compare(0, root_text.size(), root_text) == 0 &&
           candidate_text[root_text.size()] == '/';
}

static bool resolve_within(const fs::path& root, const fs::path& candidate,
                           fs::path* resolved)
{
    std::error_code ec;
    fs::path root_canon = fs::weakly_canonical(root, ec);
    if (ec)
        return false;
    fs::path cand_canon = fs::weakly_canonical(candidate, ec);
    if (ec)
        return false;
    if (!prefix_within(root_canon, cand_canon))
        return false;
    *resolved = cand_canon;
    return true;
}

static void collect_update_files(const fs::path& directory, int depth,
                                 std::map<std::string, fs::path>& available,
                                 ReadinessItem& failure)
{
    if (depth > 10)
        return;
    std::error_code ec;
    if (!fs::is_directory(directory, ec) || ec)
        return;
    fs::directory_iterator it(directory, ec);
    if (ec)
        return;
    std::vector<fs::path> entries;
    for (const auto& entry : it)
        entries.push_back(entry.path());
    std::sort(entries.begin(), entries.end());
    for (const auto& path : entries) {
        struct stat st {};
        if (::lstat(path.c_str(), &st) != 0)
            continue;
        if (S_ISLNK(st.st_mode))
            continue;
        if (S_ISDIR(st.st_mode)) {
            collect_update_files(path, depth + 1, available, failure);
            if (!failure.code.empty())
                return;
        } else if (S_ISREG(st.st_mode)) {
            std::string name = path.filename().string();
            if (name.size() >= 4 &&
                name.compare(name.size() - 4, 4, ".sql") == 0) {
                if (available.count(name)) {
                    failure.status = "fail";
                    failure.code = "DUPLICATE_UPDATE_NAME";
                    failure.detail = "duplicate update name";
                    return;
                }
                available[name] = path;
            }
        }
    }
}

static std::optional<std::vector<int>> update_order(const std::string& name)
{
    size_t pos = 0;
    if (pos >= name.size() || !std::isdigit(static_cast<unsigned char>(name[pos])))
        return std::nullopt;
    std::vector<int> parts;
    for (;;) {
        size_t start = pos;
        long long value = 0;
        while (pos < name.size() &&
               std::isdigit(static_cast<unsigned char>(name[pos]))) {
            value = value * 10 + (name[pos] - '0');
            if (value > INT_MAX)
                value = INT_MAX;
            ++pos;
        }
        if (pos == start)
            break;
        parts.push_back(static_cast<int>(value));
        if (pos < name.size() && name[pos] == '_' &&
            pos + 1 < name.size() &&
            std::isdigit(static_cast<unsigned char>(name[pos + 1]))) {
            ++pos;
            continue;
        }
        break;
    }
    if (parts.empty())
        return std::nullopt;
    return parts;
}

static ReadinessItem check_schema_current(const Config& cfg,
                                          const DbCredentials& creds)
{
    ReadinessItem item{"schema_current", "fail", "SQL_QUERY_FAILED", ""};
    const std::vector<std::string> keys = {
        "auth", "characters", "world", "playerbots"
    };
    std::vector<std::string> summaries;
    for (const std::string& name : keys) {
        std::string exists_sql =
            "SELECT COUNT(*) FROM information_schema.SCHEMATA "
            "WHERE SCHEMA_NAME='" + name + "'";
        try {
            auto exists = query_database(cfg, creds, exists_sql);
            if (!exists.ok || trim(exists.out) != "1") {
                if (exists.ok) {
                    item.code = "MISSING_DATABASE";
                    item.detail = name + " database missing";
                } else {
                    item.code = exists.timed_out ? "SQL_EXEC_FAILED" : "SQL_QUERY_FAILED";
                    item.detail = name + " schema query failed";
                }
                return item;
            }
            std::string tables_sql =
                "SELECT TABLE_NAME FROM information_schema.TABLES "
                "WHERE TABLE_SCHEMA='" + name + "' AND TABLE_NAME IN "
                "('updates','updates_include')";
            auto tables = query_database(cfg, creds, tables_sql);
            if (!tables.ok) {
                item.code = tables.timed_out ? "SQL_EXEC_FAILED" : "SQL_QUERY_FAILED";
                item.detail = name + " update table query failed";
                return item;
            }
            std::set<std::string> table_set;
            for (const std::string& line : split_output_lines(tables.out)) {
                std::string trimmed = trim(line);
                if (!trimmed.empty())
                    table_set.insert(trimmed);
            }
            if (table_set != std::set<std::string>{"updates", "updates_include"}) {
                item.code = "MISSING_UPDATES_TABLE";
                item.detail = name + " database lacks update tracking tables";
                return item;
            }
            auto applied_res = query_database(cfg, creds,
                                              "SELECT `name` FROM `updates`", name);
            if (!applied_res.ok) {
                item.code = applied_res.timed_out ? "SQL_EXEC_FAILED" : "SQL_QUERY_FAILED";
                item.detail = name + " update state query failed";
                return item;
            }
            auto includes_res = query_database(
                cfg, creds, "SELECT `path`, `state` FROM `updates_include`", name);
            if (!includes_res.ok) {
                item.code = includes_res.timed_out ? "SQL_EXEC_FAILED" : "SQL_QUERY_FAILED";
                item.detail = name + " update state query failed";
                return item;
            }
            std::set<std::string> applied;
            for (const std::string& line : split_output_lines(applied_res.out)) {
                std::string trimmed = trim(line);
                if (!trimmed.empty())
                    applied.insert(trimmed);
            }
            fs::path root = name == "playerbots" ? cfg.playerbots_dir : cfg.source_dir;
            std::map<std::string, fs::path> available;
            for (const std::string& line : split_output_lines(includes_res.out)) {
                size_t tab = line.find('\t');
                std::string path_text = trim(tab == std::string::npos
                                                 ? line
                                                 : line.substr(0, tab));
                if (path_text.empty())
                    continue;
                fs::path directory;
                if (path_text[0] == '$') {
                    std::string rel = path_text.substr(1);
                    size_t first = rel.find_first_not_of('/');
                    rel = first == std::string::npos ? std::string() : rel.substr(first);
                    bool unsafe = false;
                    std::stringstream parts(rel);
                    std::string part;
                    while (std::getline(parts, part, '/')) {
                        if (part == "..") {
                            unsafe = true;
                            break;
                        }
                    }
                    if (unsafe) {
                        item.code = "UNSAFE_UPDATE_PATH";
                        item.detail = name + " updates_include escapes source root";
                        return item;
                    }
                    fs::path candidate = root / fs::path(rel);
                    if (!resolve_within(root, candidate, &directory)) {
                        item.code = "UNSAFE_UPDATE_PATH";
                        item.detail = name + " updates_include escapes source root";
                        return item;
                    }
                } else {
                    fs::path candidate(path_text);
                    if (!candidate.is_absolute())
                        candidate = root / candidate;
                    if (!resolve_within(root, candidate, &directory)) {
                        item.code = "UNSAFE_UPDATE_PATH";
                        item.detail = name + " updates_include outside source root";
                        return item;
                    }
                }
                ReadinessItem walk_failure;
                collect_update_files(directory, 0, available, walk_failure);
                if (!walk_failure.code.empty())
                    return walk_failure;
            }
            bool have_order = false;
            std::vector<int> latest;
            for (const auto& kv : available) {
                auto order = update_order(kv.first);
                if (order && (!have_order || latest < *order)) {
                    latest = *order;
                    have_order = true;
                }
            }
            if (have_order) {
                size_t newer = 0;
                for (const std::string& applied_name : applied) {
                    auto order = update_order(applied_name);
                    if (order && latest < *order)
                        ++newer;
                }
                if (newer > 0) {
                    item.code = "SCHEMA_NEWER_THAN_BINARY";
                    item.detail = name + " has " + std::to_string(newer) +
                                  " database update(s) newer than binary";
                    return item;
                }
            }
            size_t pending_count = 0;
            for (const auto& kv : available) {
                if (!applied.count(kv.first))
                    ++pending_count;
            }
            if (pending_count > 0) {
                item.code = "PENDING_UPDATES";
                item.detail = name + " has " + std::to_string(pending_count) +
                              " pending update(s)";
                return item;
            }
            summaries.push_back(name + "=current");
        } catch (const Failure& failure) {
            item.code = (failure.code == "RUN_DIR_UNAVAILABLE" ||
                         failure.code == "WORKER_UNAVAILABLE" ||
                         failure.code == "PIPE_FAILED" ||
                         failure.code == "FORK_FAILED")
                            ? "SQL_EXEC_FAILED" : "SQL_QUERY_FAILED";
            item.detail = name + " schema query failed";
            return item;
        }
    }
    item.status = "pass";
    item.code = "OK";
    std::string detail;
    for (size_t i = 0; i < summaries.size(); ++i) {
        if (i)
            detail += ",";
        detail += summaries[i];
    }
    item.detail = detail;
    return item;
}

static bool sha256_is_placeholder_map(const fs::path& path)
{
    companion_game_data::Sha256 hasher;
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0)
        return false;
    unsigned char buffer[256];
    size_t total = 0;
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            break;
        hasher.update(buffer, static_cast<size_t>(n));
        total += static_cast<size_t>(n);
        if (total > 256)
            break;
    }
    ::close(fd);
    if (total != 256)
        return false;
    return hasher.final_hex() == companion_game_data::placeholder_sha256();
}

static ReadinessItem check_placeholders(const Config& cfg)
{
    fs::path maps_dir = cfg.game_data_dir / "maps";
    struct stat st {};
    if (::lstat(maps_dir.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
        !S_ISDIR(st.st_mode))
        return {"no_placeholder_tiles", "fail", "MISSING_MAPS_DIR",
                "maps directory missing"};
    std::vector<fs::path> stack{maps_dir};
    unsigned long count = 0;
    while (!stack.empty()) {
        fs::path current = stack.back();
        stack.pop_back();
        std::error_code ec;
        fs::directory_iterator it(current, ec);
        if (ec)
            return {"no_placeholder_tiles", "fail", "MAP_SCAN_FAILED",
                    "maps directory unreadable"};
        std::vector<fs::path> entries;
        for (const auto& entry : it)
            entries.push_back(entry.path());
        std::sort(entries.begin(), entries.end());
        for (const auto& path : entries) {
            struct stat entry_st {};
            if (::lstat(path.c_str(), &entry_st) != 0)
                return {"no_placeholder_tiles", "fail", "MAP_STAT_FAILED",
                        "map tile unreadable"};
            std::string name = path.filename().string();
            bool is_map_name = name.size() >= 4 &&
                name.compare(name.size() - 4, 4, ".map") == 0;
            if (S_ISLNK(entry_st.st_mode)) {
                if (is_map_name)
                    return {"no_placeholder_tiles", "fail", "MAP_SYMLINK",
                            "symlink map tile rejected"};
                continue;
            }
            if (S_ISDIR(entry_st.st_mode)) {
                stack.push_back(path);
                continue;
            }
            if (!is_map_name)
                continue;
            if (!S_ISREG(entry_st.st_mode))
                return {"no_placeholder_tiles", "fail", "MAP_STAT_FAILED",
                        "map tile unreadable"};
            ++count;
            if (entry_st.st_size == 0)
                return {"no_placeholder_tiles", "fail", "ZERO_MAP",
                        "zero-byte map tile present"};
            if (entry_st.st_size == 256 && sha256_is_placeholder_map(path))
                return {"no_placeholder_tiles", "fail", "PLACEHOLDER_MAP",
                        "synthetic placeholder map tile present"};
        }
    }
    if (count == 0)
        return {"no_placeholder_tiles", "fail", "EMPTY_MAPS",
                "no map tiles present"};
    return {"no_placeholder_tiles", "pass", "OK",
            std::to_string(count) + " map tile(s)"};
}

struct TileId {
    int map = 0;
    int x = 0;
    int y = 0;
    bool operator<(const TileId& other) const
    {
        if (map != other.map) return map < other.map;
        if (x != other.x) return x < other.x;
        return y < other.y;
    }
};

static bool parse_digits(const std::string& text, int* value)
{
    if (text.empty() || text.size() > 9)
        return false;
    long long r = 0;
    for (char c : text) {
        if (!std::isdigit(static_cast<unsigned char>(c)))
            return false;
        r = r * 10 + (c - '0');
    }
    if (r > INT_MAX)
        return false;
    *value = static_cast<int>(r);
    return true;
}

static bool parse_tile_name(const std::string& name, const std::string& ext,
                            bool map_y_x, TileId* id)
{
    std::string suffix = "." + ext;
    if (name.size() <= suffix.size() ||
        name.compare(name.size() - suffix.size(), suffix.size(), suffix) != 0)
        return false;
    std::string stem = name.substr(0, name.size() - suffix.size());
    size_t first = stem.find('_');
    if (first == std::string::npos)
        return false;
    size_t second = stem.find('_', first + 1);
    if (second == std::string::npos)
        return false;
    if (stem.find('_', second + 1) != std::string::npos)
        return false;
    int map_id = 0;
    int first_value = 0;
    int second_value = 0;
    if (!parse_digits(stem.substr(0, first), &map_id) ||
        !parse_digits(stem.substr(first + 1, second - first - 1), &first_value) ||
        !parse_digits(stem.substr(second + 1), &second_value))
        return false;
    id->map = map_id;
    if (map_y_x) {
        id->y = first_value;
        id->x = second_value;
    } else {
        id->x = first_value;
        id->y = second_value;
    }
    return true;
}

static bool collect_tiles(const Config& cfg, const char* root,
                          const char* ext, const char* root_upper,
                          bool map_y_x, std::set<TileId>& tiles,
                          ReadinessItem& failure)
{
    fs::path base = cfg.game_data_dir / root;
    struct stat st {};
    if (::lstat(base.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
        !S_ISDIR(st.st_mode)) {
        failure.status = "fail";
        failure.code = std::string("MISSING_") + root_upper + "_DIR";
        failure.detail = std::string(root) + " directory missing";
        return false;
    }
    std::error_code ec;
    fs::directory_iterator it(base, ec);
    if (ec) {
        failure.status = "fail";
        failure.code = std::string("SCAN_FAILED_") + root_upper;
        failure.detail = std::string(root) + " directory unreadable";
        return false;
    }
    std::string suffix = std::string(".") + ext;
    for (const auto& entry : it) {
        fs::path path = entry.path();
        struct stat entry_st {};
        if (::lstat(path.c_str(), &entry_st) != 0)
            continue;
        if (S_ISLNK(entry_st.st_mode)) {
            failure.status = "fail";
            failure.code = std::string("SYMLINK_IN_") + root_upper;
            failure.detail = std::string("symlink in ") + root;
            return false;
        }
        std::string name = path.filename().string();
        if (name.size() <= suffix.size() ||
            name.compare(name.size() - suffix.size(), suffix.size(), suffix) != 0)
            continue;
        TileId id;
        if (!parse_tile_name(name, ext, map_y_x, &id)) {
            failure.status = "fail";
            failure.code = std::string("UNPARSED_") + root_upper + "_NAME";
            failure.detail = std::string("unparsed tile name in ") + root;
            return false;
        }
        if (!S_ISREG(entry_st.st_mode)) {
            failure.status = "fail";
            failure.code = std::string("NON_REGULAR_") + root_upper;
            failure.detail = std::string("non-regular tile in ") + root;
            return false;
        }
        if (entry_st.st_size == 0) {
            failure.status = "fail";
            failure.code = std::string("ZERO_SIZE_") + root_upper;
            failure.detail = std::string("zero-size tile in ") + root;
            return false;
        }
        tiles.insert(id);
    }
    return true;
}

static bool read_sidecar_text(const fs::path& path, bool& present,
                              std::string& out)
{
    present = false;
    out.clear();
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0) {
        if (errno == ENOENT)
            return true;
        return false;
    }
    present = true;
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) || st.st_size < 0 ||
        st.st_size > 8 * 1024 * 1024)
        return false;
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0)
        return false;
    char buffer[8192];
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0) {
            ::close(fd);
            return false;
        }
        if (n == 0)
            break;
        out.append(buffer, static_cast<size_t>(n));
        if (out.size() > 8 * 1024 * 1024) {
            ::close(fd);
            return false;
        }
    }
    ::close(fd);
    return true;
}

static bool load_mmap_sidecars(const Config& cfg, std::set<TileId>& skips,
                               std::set<int>& wmo_ids, std::string& detail,
                               std::string* skip_raw = nullptr,
                               std::string* wmo_raw = nullptr)
{
    fs::path dbc_dir = cfg.game_data_dir / "dbc";
    bool present = false;
    std::string text;
    if (!read_sidecar_text(dbc_dir / "mmap-generator-skips.txt", present, text)) {
        detail = "mmap skip sidecar unreadable";
        return false;
    }
    if (present) {
        if (skip_raw)
            *skip_raw = text;
        std::istringstream stream(text);
        std::string raw;
        while (std::getline(stream, raw)) {
            std::string line = trim(raw);
            if (line.empty())
                continue;
            size_t space = line.find(' ');
            if (space == std::string::npos ||
                line.find(' ', space + 1) != std::string::npos) {
                detail = "mmap skip sidecar malformed";
                return false;
            }
            std::string label = line.substr(0, space);
            std::string reason = line.substr(space + 1);
            if (reason != "no_data" && reason != "no_vertices" &&
                reason != "no_polygons" && reason != "no_detail_mesh") {
                detail = "mmap skip sidecar invalid reason";
                return false;
            }
            TileId id;
            if (!parse_tile_name(label + ".mmtile", "mmtile", true, &id)) {
                detail = "mmap skip sidecar malformed tile";
                return false;
            }
            char canonical[64] = {};
            std::snprintf(canonical, sizeof(canonical), "%04d_%02d_%02d",
                          id.map, id.y, id.x);
            if (label != canonical) {
                detail = "mmap skip sidecar noncanonical tile";
                return false;
            }
            if (!skips.insert(id).second) {
                detail = "mmap skip sidecar duplicate tile";
                return false;
            }
        }
    }
    text.clear();
    if (!read_sidecar_text(dbc_dir / "mmap-global-wmo-map-ids.txt",
                           present, text)) {
        detail = "mmap global-WMO sidecar unreadable";
        return false;
    }
    if (present) {
        if (wmo_raw)
            *wmo_raw = text;
        std::istringstream stream(text);
        std::string raw;
        while (std::getline(stream, raw)) {
            std::string line = trim(raw);
            if (line.empty())
                continue;
            int map_id = 0;
            if (!parse_digits(line, &map_id) || map_id <= 0) {
                detail = "mmap global-WMO sidecar malformed map id";
                return false;
            }
            char canonical[32] = {};
            std::snprintf(canonical, sizeof(canonical), "%04d", map_id);
            if (line != canonical || !wmo_ids.insert(map_id).second) {
                detail = "mmap global-WMO sidecar noncanonical or duplicate map id";
                return false;
            }
        }
    }
    return true;
}

static bool collect_vmtree_ids(const Config& cfg, std::set<int>& ids,
                               ReadinessItem& failure)
{
    fs::path base = cfg.game_data_dir / "vmaps";
    struct stat st {};
    if (::lstat(base.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
        !S_ISDIR(st.st_mode)) {
        failure = {"mmap_coverage", "fail", "MISSING_VMAPS_DIR",
                   "vmaps directory missing"};
        return false;
    }
    std::error_code ec;
    fs::directory_iterator it(base, ec);
    if (ec) {
        failure = {"mmap_coverage", "fail", "SCAN_FAILED_VMAPS",
                   "vmaps directory unreadable"};
        return false;
    }
    for (const auto& entry : it) {
        fs::path path = entry.path();
        struct stat entry_st {};
        if (::lstat(path.c_str(), &entry_st) != 0)
            continue;
        std::string name = path.filename().string();
        const std::string suffix = ".vmtree";
        if (name.size() <= suffix.size() ||
            name.compare(name.size() - suffix.size(), suffix.size(), suffix) != 0)
            continue;
        std::string stem = name.substr(0, name.size() - suffix.size());
        int map_id = 0;
        bool valid_stem = stem.size() == 4 && parse_digits(stem, &map_id);
        if (!valid_stem && stem.size() == 10 && stem[4] == '_' &&
            stem[5] != '_' && stem[8] != '_' &&
            parse_digits(stem.substr(0, 4), &map_id) &&
            parse_digits(stem.substr(5, 2), nullptr) &&
            parse_digits(stem.substr(8, 2), nullptr))
            valid_stem = true;
        if (!valid_stem) {
            failure = {"mmap_coverage", "fail", "MMAP_COVERAGE_SIDECAR_INVALID",
                       "invalid vmap tree name"};
            return false;
        }
        if (S_ISLNK(entry_st.st_mode) || !S_ISREG(entry_st.st_mode) ||
            entry_st.st_size <= 0) {
            failure = {"mmap_coverage", "fail", "MMAP_COVERAGE_SIDECAR_INVALID",
                       "unsafe vmap tree file"};
            return false;
        }
        ids.insert(map_id);
    }
    return true;
}

static bool json_hex_string(const companion_game_data::Json& obj,
                            const char* key)
{
    auto it = obj.object.find(key);
    if (it == obj.object.end() || it->second.type != companion_game_data::Json::Type::String)
        return false;
    return companion_game_data::valid_sha256(it->second.text);
}

static bool json_nonneg_int(const companion_game_data::Json& obj,
                            const char* key, int64_t* value)
{
    auto it = obj.object.find(key);
    if (it == obj.object.end() || it->second.type != companion_game_data::Json::Type::Int ||
        it->second.integer < 0)
        return false;
    *value = it->second.integer;
    return true;
}

static bool validate_coverage_receipt(
    const Config& cfg, size_t maps_count, size_t mmaps_count, size_t vmaps_count,
    size_t vmtree_count, size_t global_wmo_count, size_t skips_in_maps,
    size_t skips_outside_global, const std::set<TileId>& skips,
    const std::string& skip_raw, const std::string& wmo_raw,
    std::string& detail)
{
    using companion_game_data::Json;
    using companion_game_data::JsonParser;
    using companion_game_data::JsonParseError;
    fs::path receipt_path = cfg.game_data_dir / "dbc/mmap-coverage-receipt.json";
    struct stat st {};
    if (::lstat(receipt_path.c_str(), &st) != 0) {
        if (errno == ENOENT)
            return true;
        detail = "coverage receipt unreadable";
        return false;
    }
    std::string raw;
    try {
        raw = companion_game_data::read_safe_file(
            receipt_path, 4 * 1024 * 1024, "receipt");
    } catch (const companion_game_data::Error&) {
        detail = "coverage receipt unsafe";
        return false;
    }
    Json receipt;
    try {
        JsonParser parser(raw);
        receipt = parser.parse_document();
    } catch (const JsonParseError&) {
        detail = "coverage receipt malformed";
        return false;
    }
    if (!companion_game_data::has_exact_keys(receipt, {
            "schema", "build", "generator_sha256", "config_sha256",
            "skip_report_sha256", "wmo_ids_sha256", "replay_evidence_sha256",
            "proof_root", "counts"})) {
        detail = "coverage receipt keys invalid";
        return false;
    }
    auto schema_it = receipt.object.find("schema");
    auto build_it = receipt.object.find("build");
    if (schema_it->second.type != Json::Type::String ||
        schema_it->second.text != "loa-mmap-coverage-receipt/v1" ||
        build_it->second.type != Json::Type::Int ||
        build_it->second.integer != 18414) {
        detail = "coverage receipt schema/build invalid";
        return false;
    }
    for (const char* key : {"generator_sha256", "config_sha256",
                            "skip_report_sha256", "wmo_ids_sha256",
                            "replay_evidence_sha256", "proof_root"}) {
        if (!json_hex_string(receipt, key)) {
            detail = "coverage receipt hash invalid";
            return false;
        }
    }
    auto counts_it = receipt.object.find("counts");
    if (counts_it == receipt.object.end() ||
        counts_it->second.type != Json::Type::Object ||
        counts_it->second.object.size() != 13) {
        detail = "coverage receipt counts invalid";
        return false;
    }
    const Json& counts = counts_it->second;
    int64_t v_maps, v_mmaps, v_vmaps, v_trees, v_wmo, v_skips, v_in,
            v_out, v_no_geom, v_zero, v_recast, v_outside, v_replay;
    if (!json_nonneg_int(counts, "maps", &v_maps) ||
        !json_nonneg_int(counts, "mmaps", &v_mmaps) ||
        !json_nonneg_int(counts, "vmaps", &v_vmaps) ||
        !json_nonneg_int(counts, "vmtrees", &v_trees) ||
        !json_nonneg_int(counts, "global_wmo_ids", &v_wmo) ||
        !json_nonneg_int(counts, "skips", &v_skips) ||
        !json_nonneg_int(counts, "skips_in_maps", &v_in) ||
        !json_nonneg_int(counts, "skips_outside_global", &v_out) ||
        !json_nonneg_int(counts, "proof_no_geometry", &v_no_geom) ||
        !json_nonneg_int(counts, "proof_zero_geometry", &v_zero) ||
        !json_nonneg_int(counts, "proof_recast_filtered", &v_recast) ||
        !json_nonneg_int(counts, "proof_outside_global", &v_outside) ||
        !json_nonneg_int(counts, "replay_entries", &v_replay) ||
        counts.object.size() != 13) {
        detail = "coverage receipt counts malformed";
        return false;
    }
    if (static_cast<size_t>(v_maps) != maps_count ||
        static_cast<size_t>(v_mmaps) != mmaps_count ||
        static_cast<size_t>(v_vmaps) != vmaps_count ||
        static_cast<size_t>(v_trees) != vmtree_count ||
        static_cast<size_t>(v_wmo) != global_wmo_count ||
        static_cast<size_t>(v_skips) != skips.size() ||
        static_cast<size_t>(v_in) != skips_in_maps ||
        static_cast<size_t>(v_out) != skips_outside_global ||
        v_in + v_out != v_skips ||
        v_no_geom + v_zero + v_recast + v_outside != v_skips ||
        v_recast + v_outside != v_replay) {
        detail = "coverage receipt counts mismatch";
        return false;
    }
    auto sha_it = receipt.object.find("skip_report_sha256");
    if (sha_it->second.text != companion_game_data::sha256_bytes(skip_raw)) {
        detail = "coverage receipt skip hash mismatch";
        return false;
    }
    auto wmo_it = receipt.object.find("wmo_ids_sha256");
    if (wmo_it->second.text != companion_game_data::sha256_bytes(wmo_raw)) {
        detail = "coverage receipt wmo hash mismatch";
        return false;
    }
    fs::path replay_path = cfg.game_data_dir / "dbc/mmap-skip-replay.json";
    std::string replay_raw;
    try {
        replay_raw = companion_game_data::read_safe_file(
            replay_path, 16 * 1024 * 1024, "replay");
    } catch (const companion_game_data::Error&) {
        detail = "replay evidence missing or unsafe";
        return false;
    }
    auto replay_sha_it = receipt.object.find("replay_evidence_sha256");
    if (replay_sha_it->second.text !=
        companion_game_data::sha256_bytes(replay_raw)) {
        detail = "coverage receipt replay hash mismatch";
        return false;
    }
    Json replay;
    try {
        JsonParser parser(replay_raw);
        replay = parser.parse_document();
    } catch (const JsonParseError&) {
        detail = "replay evidence malformed";
        return false;
    }
    if (!companion_game_data::has_exact_keys(replay, {
            "schema", "build", "generator_sha256", "config_sha256", "entries"})) {
        detail = "replay evidence keys invalid";
        return false;
    }
    auto rschema = replay.object.find("schema");
    auto rbuild = replay.object.find("build");
    auto rgen = replay.object.find("generator_sha256");
    auto rcfg = replay.object.find("config_sha256");
    auto rentries = replay.object.find("entries");
    if (rschema->second.type != Json::Type::String ||
        rschema->second.text != "loa-mmap-skip-replay/v1" ||
        rbuild->second.type != Json::Type::Int ||
        rbuild->second.integer != 18414 ||
        rgen->second.type != Json::Type::String ||
        rgen->second.text != receipt.object.find("generator_sha256")->second.text ||
        rcfg->second.type != Json::Type::String ||
        rcfg->second.text != receipt.object.find("config_sha256")->second.text ||
        rentries->second.type != Json::Type::Array ||
        rentries->second.array.size() != static_cast<size_t>(v_replay)) {
        detail = "replay evidence binding invalid";
        return false;
    }
    std::string previous;
    for (const Json& entry : rentries->second.array) {
        if (!companion_game_data::has_exact_keys(entry, {
                "tile", "reason", "exit_code", "mmtiles", "skip_line"}))
            { detail = "replay entry keys invalid"; return false; }
        auto tile = entry.object.find("tile");
        auto reason = entry.object.find("reason");
        auto exit_code = entry.object.find("exit_code");
        auto mmtiles = entry.object.find("mmtiles");
        auto skip_line = entry.object.find("skip_line");
        if (tile->second.type != Json::Type::String ||
            reason->second.type != Json::Type::String ||
            exit_code->second.type != Json::Type::Int ||
            mmtiles->second.type != Json::Type::Int ||
            skip_line->second.type != Json::Type::String ||
            exit_code->second.integer != 0 || mmtiles->second.integer != 0)
            { detail = "replay entry malformed"; return false; }
        const std::string& label = tile->second.text;
        const std::string& why = reason->second.text;
        if (!previous.empty() && !(previous < label))
            { detail = "replay entries unordered"; return false; }
        previous = label;
        if (why != "no_data" && why != "no_vertices" &&
            why != "no_polygons" && why != "no_detail_mesh")
            { detail = "replay reason invalid"; return false; }
        if (skip_line->second.text != label + " " + why)
            { detail = "replay skip line invalid"; return false; }
        TileId id;
        if (!parse_tile_name(label + ".mmtile", "mmtile", true, &id)) {
            detail = "replay tile invalid";
            return false;
        }
        char canonical[64] = {};
        std::snprintf(canonical, sizeof(canonical), "%04d_%02d_%02d",
                      id.map, id.y, id.x);
        if (label != canonical) {
            detail = "replay tile noncanonical";
            return false;
        }
        auto skip_it = skips.find(id);
        if (skip_it == skips.end()) {
            detail = "replay tile not in skip sidecar";
            return false;
        }
        if (skip_raw.find(label + " " + why) == std::string::npos) {
            detail = "replay reason disagrees with skip sidecar";
            return false;
        }
    }
    return true;
}

/** Names the first tiles of a kind as map_y_x, for a report of any size. */
struct TileSample
{
    size_t count = 0;
    std::string names;

    void add(const TileId& tile)
    {
        if (++count > 5)
            return;
        char label[64] = {};
        std::snprintf(label, sizeof(label), "%s%04d_%02d_%02d",
                      names.empty() ? "" : ",", tile.map, tile.y, tile.x);
        names += label;
    }
};

static ReadinessItem check_tiles(const Config& cfg)
{
    ReadinessItem failure;
    std::set<TileId> maps, mmaps, vmaps;
    if (!collect_tiles(cfg, "maps", "map", "MAPS", true, maps, failure))
        return {"mmap_coverage", failure.status, failure.code, "map tile set invalid"};
    if (!collect_tiles(cfg, "mmaps", "mmtile", "MMAPS", true, mmaps, failure))
        return {"mmap_coverage", failure.status, failure.code, "mmap tile set invalid"};
    if (!collect_tiles(cfg, "vmaps", "vmtile", "VMAPS", false, vmaps, failure))
        return {"mmap_coverage", failure.status, failure.code, "vmap tile set invalid"};
    std::set<int> vmtree_ids;
    if (!collect_vmtree_ids(cfg, vmtree_ids, failure))
        return {"mmap_coverage", failure.status, failure.code,
                "vmap tree set invalid"};
    std::set<TileId> skips;
    std::set<int> wmo_ids;
    std::string sidecar_detail;
    std::string skip_raw, wmo_raw;
    if (!load_mmap_sidecars(cfg, skips, wmo_ids, sidecar_detail,
                            &skip_raw, &wmo_raw))
        return {"mmap_coverage", "fail", "MMAP_COVERAGE_SIDECAR_INVALID",
                sidecar_detail};
    std::set<int> map_ids, vmap_ids;
    for (const auto& tile : maps)
        map_ids.insert(tile.map);
    for (const auto& tile : vmaps)
        vmap_ids.insert(tile.map);
    std::set<int> derived_wmo;
    for (int id : vmtree_ids) {
        if (!map_ids.count(id))
            derived_wmo.insert(id);
    }
    std::set<int> other_derived;
    for (int id : vmtree_ids) {
        if (!vmap_ids.count(id))
            other_derived.insert(id);
    }
    bool wmo_overlap = false;
    for (int id : wmo_ids) {
        if (map_ids.count(id) || vmap_ids.count(id))
            wmo_overlap = true;
    }
    if (derived_wmo != other_derived || wmo_ids != derived_wmo || wmo_overlap)
        return {"mmap_coverage", "fail", "MMAP_COVERAGE_SIDECAR_INVALID",
                "global WMO id sidecar disagrees with vmap trees"};
    for (const auto& tile : skips) {
        if (!maps.count(tile) && !derived_wmo.count(tile.map))
            return {"mmap_coverage", "fail", "MMAP_COVERAGE_SIDECAR_INVALID",
                    "skip tile outside terrain and global WMO ids"};
    }
    TileSample missing_mm;
    size_t missing_vm = 0;
    TileSample extra_mm;
    TileSample extra_vm;
    TileSample conflicts;
    for (const auto& tile : maps) {
        if (!mmaps.count(tile) && !skips.count(tile))
            missing_mm.add(tile);
        if (!vmaps.count(tile))
            ++missing_vm;
    }
    for (const auto& tile : mmaps) {
        if (!maps.count(tile) && !wmo_ids.count(tile.map))
            extra_mm.add(tile);
    }
    for (const auto& tile : vmaps) {
        if (!maps.count(tile))
            extra_vm.add(tile);
    }
    size_t skips_in_maps = 0;
    size_t skips_outside = 0;
    for (const auto& tile : skips) {
        if (mmaps.count(tile))
            conflicts.add(tile);
        if (maps.count(tile))
            ++skips_in_maps;
        else
            ++skips_outside;
    }
    std::string receipt_detail;
    if (!validate_coverage_receipt(cfg, maps.size(), mmaps.size(), vmaps.size(),
                                   vmtree_ids.size(), derived_wmo.size(),
                                   skips_in_maps, skips_outside, skips,
                                   skip_raw, wmo_raw, receipt_detail))
        return {"mmap_coverage", "fail", "COVERAGE_RECEIPT_INVALID",
                receipt_detail};
    if (missing_mm.count || extra_mm.count || extra_vm.count ||
        conflicts.count) {
        std::ostringstream detail;
        detail << "maps=" << maps.size() << " mmaps=" << mmaps.size()
               << " vmaps=" << vmaps.size()
               << " missing_mmap=" << missing_mm.count
               << " missing_vmap=" << missing_vm
               << " extra_mmap=" << extra_mm.count
               << " extra_vmap=" << extra_vm.count
               << " skipped=" << skips.size()
               << " skip_conflicts=" << conflicts.count;
        const std::pair<const char*, const TileSample*> samples[] = {
            {"missing_mmap", &missing_mm}, {"extra_mmap", &extra_mm},
            {"extra_vmap", &extra_vm}, {"skip_conflict", &conflicts}};
        for (const auto& sample : samples) {
            if (sample.second->count)
                detail << " first_" << sample.first << "="
                       << sample.second->names;
        }
        return {"mmap_coverage", "fail", "INCOMPLETE_TILE_COVERAGE", detail.str()};
    }
    return {"mmap_coverage", "pass", "OK",
            "tiles=" + std::to_string(maps.size())};
}

#if !defined(__ANDROID__)
static bool parse_hex_u32(const std::string& text, unsigned long* value)
{
    if (text.empty() || text.size() > 8)
        return false;
    unsigned long r = 0;
    for (char c : text) {
        int digit = -1;
        if (c >= '0' && c <= '9') digit = c - '0';
        else if (c >= 'a' && c <= 'f') digit = c - 'a' + 10;
        else if (c >= 'A' && c <= 'F') digit = c - 'A' + 10;
        else return false;
        r = (r << 4) | static_cast<unsigned long>(digit);
    }
    *value = r;
    return true;
}

static bool proc_address_is_loopback(const std::string& addr_hex, bool v6)
{
    if (!v6) {
        unsigned long value = 0;
        if (!parse_hex_u32(addr_hex, &value))
            return true;
        unsigned char bytes[4] = {
            static_cast<unsigned char>(value & 0xff),
            static_cast<unsigned char>((value >> 8) & 0xff),
            static_cast<unsigned char>((value >> 16) & 0xff),
            static_cast<unsigned char>((value >> 24) & 0xff)
        };
        return bytes[0] == 127;
    }
    if (addr_hex.size() != 32)
        return true;
    unsigned char bytes[16] = {};
    for (int i = 0; i < 4; ++i) {
        unsigned long value = 0;
        if (!parse_hex_u32(addr_hex.substr(static_cast<size_t>(i) * 8, 8), &value))
            return true;
        bytes[i * 4] = static_cast<unsigned char>(value & 0xff);
        bytes[i * 4 + 1] = static_cast<unsigned char>((value >> 8) & 0xff);
        bytes[i * 4 + 2] = static_cast<unsigned char>((value >> 16) & 0xff);
        bytes[i * 4 + 3] = static_cast<unsigned char>((value >> 24) & 0xff);
    }
    bool v6_loopback = true;
    for (int i = 0; i < 15; ++i)
        if (bytes[i] != 0)
            v6_loopback = false;
    if (v6_loopback && bytes[15] == 1)
        return true;
    bool mapped = true;
    for (int i = 0; i < 10; ++i)
        if (bytes[i] != 0)
            mapped = false;
    return mapped && bytes[10] == 0xff && bytes[11] == 0xff && bytes[12] == 127;
}

static bool proc_address_allowed(const std::string& addr_hex, bool v6)
{
    if (listen_address == loa_listener::kLoopbackAddress)
        return proc_address_is_loopback(addr_hex, v6);
    unsigned long value = 0;
    return !v6 && addr_hex.size() == 8 && parse_hex_u32(addr_hex, &value) &&
           static_cast<in_addr_t>(value) == listen_in_addr.s_addr;
}

static int proc_loopback_scan(int port)
{
    const char* paths[2] = {"/proc/net/tcp", "/proc/net/tcp6"};
    for (int idx = 0; idx < 2; ++idx) {
        int fd = ::open(paths[idx], O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            if (idx == 1 && errno == ENOENT)
                continue;
            return -1;
        }
        std::string data;
        char buffer[4096];
        bool read_failed = false;
        for (;;) {
            ssize_t n = ::read(fd, buffer, sizeof(buffer));
            if (n < 0 && errno == EINTR)
                continue;
            if (n < 0) {
                read_failed = true;
                break;
            }
            if (n == 0)
                break;
            data.append(buffer, static_cast<size_t>(n));
            if (data.size() > 2 * 1024 * 1024) {
                read_failed = true;
                break;
            }
        }
        ::close(fd);
        if (read_failed)
            return -1;
        bool first_line = true;
        std::istringstream stream(data);
        std::string line;
        while (std::getline(stream, line)) {
            if (first_line) {
                first_line = false;
                continue;
            }
            std::istringstream ls(line);
            std::vector<std::string> parts;
            std::string token;
            while (ls >> token)
                parts.push_back(token);
            if (parts.size() < 4 || parts[3] != "0A")
                continue;
            size_t colon = parts[1].find(':');
            if (colon == std::string::npos)
                continue;
            unsigned long hex_port = 0;
            if (!parse_hex_u32(parts[1].substr(colon + 1), &hex_port) ||
                static_cast<int>(hex_port) != port)
                continue;
            if (!proc_address_allowed(parts[1].substr(0, colon), idx == 1))
                return 1;
        }
    }
    return 0;
}
static bool connect_game_port(int port)
{
    int fd = ::socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0)
        return false;
    sockaddr_in addr {};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<uint16_t>(port));
    addr.sin_addr = listen_in_addr;
    int rc = ::connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr));
    bool ok = false;
    if (rc == 0) {
        ok = true;
    } else if (errno == EINPROGRESS) {
        pollfd pfd{fd, POLLOUT, 0};
        if (::poll(&pfd, 1, 500) > 0) {
            int err = 0;
            socklen_t len = sizeof(err);
            if (::getsockopt(fd, SOL_SOCKET, SO_ERROR, &err, &len) == 0 && err == 0)
                ok = true;
        }
    }
    ::close(fd);
    return ok;
}

static bool bind_game_port(int port)
{
    int fd = ::socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0)
        return false;
    int one = 1;
    ::setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    sockaddr_in addr {};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<uint16_t>(port));
    addr.sin_addr = listen_in_addr;
    bool ok = ::bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0;
    ::close(fd);
    return ok;
}
#endif

struct SupervisedProofResult {
    bool verified = false;
    std::string code;
    std::string detail;
};

static bool backend_poll_io(int fd, short events, int timeout_ms)
{
    auto deadline = std::chrono::steady_clock::now() +
                    std::chrono::milliseconds(timeout_ms);
    for (;;) {
        auto remaining = std::chrono::duration_cast<std::chrono::milliseconds>(
            deadline - std::chrono::steady_clock::now());
        int wait_ms = remaining.count() < 0 ? 0 : static_cast<int>(remaining.count());
        pollfd pfd {};
        pfd.fd = fd;
        pfd.events = events;
        int rc = ::poll(&pfd, 1, wait_ms);
        if (rc < 0) {
            if (errno == EINTR)
                continue;
            return false;
        }
        if (rc == 0)
            return false;
        if (pfd.revents & POLLNVAL)
            return false;
        if (pfd.revents & events)
            return true;
        if (pfd.revents & (POLLERR | POLLHUP))
            return false;
    }
}

static bool backend_send_all(int fd, const std::string& data, int timeout_ms)
{
    size_t sent = 0;
    while (sent < data.size()) {
        if (!backend_poll_io(fd, POLLOUT, timeout_ms))
            return false;
        ssize_t n = ::send(fd, data.data() + sent, data.size() - sent, MSG_NOSIGNAL);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

static std::string validate_supervisor_state(
    const std::map<std::string, std::string>& values,
    pid_t& supervisor_pid, std::string& supervisor_start,
    std::string& token, std::string& auth_generation,
    std::string& world_generation)
{
    if (values.empty())
        return "runtime state missing";
    if (state_value(values, "state") != "running")
        return "runtime is not running";
    supervisor_pid = parse_pid(state_value(values, "supervisor_pid"));
    supervisor_start = state_value(values, "supervisor_start");
    if (supervisor_pid <= 0 ||
        !pid_matches(supervisor_pid, supervisor_start))
        return "supervisor is not live";
    token = state_value(values, "listener_verify_token");
    auth_generation = state_value(values, "auth_listener_generation");
    world_generation = state_value(values, "world_listener_generation");
    if (!loa_listener::IsHex32Text(token) ||
        !loa_listener::IsHex32Text(auth_generation) ||
        !loa_listener::IsHex32Text(world_generation))
        return "listener proof state incomplete";
    if (state_value(values, "auth_listener_state") != "verified" ||
        state_value(values, "world_listener_state") != "verified")
        return "listener state not verified";
    for (const char* role : {"auth", "world"}) {
        std::string prefix = role;
        pid_t pid = parse_pid(state_value(values, prefix + "_pid"));
        std::string start = state_value(values, prefix + "_start");
        if (state_value(values, prefix + "_state") != "ready" ||
            pid <= 0 || pid == supervisor_pid || !pid_matches(pid, start))
            return std::string(role) + " child is not live";
    }
    return "";
}

static SupervisedProofResult verify_supervised_listeners(const Config& cfg)
{
    if (cfg.auth_port < 1 || cfg.auth_port > 65535 ||
        cfg.world_port < 1 || cfg.world_port > 65535)
        return {false, "LISTENER_UNVERIFIED", "configured port out of range"};
    std::map<std::string, std::string> values;
    try {
        values = load_state_file(cfg.run_dir / "runtime.state");
    } catch (const Failure&) {
        return {false, "LISTENER_UNVERIFIED", "runtime state unavailable"};
    }
    pid_t supervisor_pid = 0;
    std::string supervisor_start;
    std::string token;
    std::string auth_generation;
    std::string world_generation;
    std::string invalid = validate_supervisor_state(
        values, supervisor_pid, supervisor_start, token, auth_generation,
        world_generation);
    if (!invalid.empty())
        return {false, "LISTENER_UNVERIFIED", invalid};
    fs::path socket_path = cfg.run_dir / loa_listener::kVerifySocketName;
    std::string socket_text = socket_path.string();
    if (socket_text.empty() || socket_text.size() >= sizeof(sockaddr_un::sun_path))
        return {false, "LISTENER_PROOF_UNAVAILABLE", "verify socket path invalid"};
    struct stat st {};
    if (::lstat(socket_text.c_str(), &st) != 0 || !S_ISSOCK(st.st_mode) ||
        S_ISLNK(st.st_mode) || st.st_uid != ::geteuid() || (st.st_mode & 077) != 0)
        return {false, "LISTENER_PROOF_UNAVAILABLE", "verify socket missing or unsafe"};
    int fd = ::socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0)
        return {false, "LISTENER_PROOF_UNAVAILABLE", "verify socket failed"};
    struct ScopedClose {
        int fd;
        ~ScopedClose() {
            if (fd >= 0)
                ::close(fd);
        }
    } guard{fd};
    sockaddr_un addr {};
    addr.sun_family = AF_UNIX;
    std::memcpy(addr.sun_path, socket_text.c_str(), socket_text.size() + 1);
    if (::connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0)
        return {false, "LISTENER_PROOF_UNAVAILABLE", "verify connect failed"};
    struct ucred peer {};
    socklen_t peer_len = sizeof(peer);
    if (::getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &peer_len) != 0 ||
        peer_len != sizeof(peer) || peer.uid != ::getuid() ||
        peer.gid != ::getgid() || peer.pid != supervisor_pid ||
        !pid_matches(supervisor_pid, supervisor_start))
        return {false, "LISTENER_PROOF_REJECTED",
                "verify peer is not the live supervisor"};
    // Named only if it is not this device, so both sides have to agree on it.
    std::string address = listen_address == loa_listener::kLoopbackAddress ?
                              "" : " " + listen_address;
    std::string request = "VERIFY " + token + " " + auth_generation + " " +
                          world_generation + " " +
                          std::to_string(cfg.auth_port) + " " +
                          std::to_string(cfg.world_port) + address + "\n";
    if (!backend_send_all(fd, request, 1000))
        return {false, "LISTENER_PROOF_UNAVAILABLE", "verify request failed"};
    std::string response;
    char buffer[128];
    bool complete = false;
    while (!complete && response.size() <= 256) {
        if (!backend_poll_io(fd, POLLIN, 5000))
            break;
        ssize_t n = ::recv(fd, buffer, sizeof(buffer), 0);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            break;
        response.append(buffer, static_cast<size_t>(n));
        size_t newline = response.find('\n');
        if (newline != std::string::npos) {
            if (newline + 1 != response.size())
                return {false, "LISTENER_PROOF_INVALID", "extra verify response data"};
            response.resize(newline);
            complete = true;
        }
    }
    if (!complete)
        return {false, "LISTENER_PROOF_UNAVAILABLE", "verify response unavailable"};
    std::string expected_ok = "OK " + auth_generation + " " + world_generation +
                              " " + std::to_string(cfg.auth_port) + " " +
                              std::to_string(cfg.world_port) + address;
    std::map<std::string, std::string> after;
    try {
        after = load_state_file(cfg.run_dir / "runtime.state");
    } catch (const Failure&) {
        return {false, "LISTENER_UNVERIFIED", "runtime state unavailable"};
    }
    pid_t after_pid = 0;
    std::string after_start;
    std::string after_token;
    std::string after_auth_generation;
    std::string after_world_generation;
    std::string after_invalid = validate_supervisor_state(
        after, after_pid, after_start, after_token, after_auth_generation,
        after_world_generation);
    if (!after_invalid.empty())
        return {false, "LISTENER_UNVERIFIED",
                "stale verification: " + after_invalid};
    if (after_pid != supervisor_pid || after_start != supervisor_start ||
        after_token != token || after_auth_generation != auth_generation ||
        after_world_generation != world_generation ||
        !pid_matches(supervisor_pid, supervisor_start))
        return {false, "LISTENER_UNVERIFIED",
                "state changed during verification"};
    if (response == expected_ok) {
        SupervisedProofResult result;
        result.verified = true;
        result.code = "OK";
        result.detail = "auth=verified,world=verified,ports=attested";
        return result;
    }
    if (response.rfind("ERR ", 0) == 0)
        return {false, "LISTENER_PROOF_REJECTED", response};
    return {false, "LISTENER_PROOF_INVALID", "unexpected verify response"};
}

// The name of the item is part of the control contract. With an address of the
// local network it means: on this one address only, and nowhere else.
static std::string port_scope()
{
    return listen_address == loa_listener::kLoopbackAddress ? "" :
                                                             ",scope=local_network";
}

static ReadinessItem check_ports(const Config& cfg)
{
    struct Entry {
        const char* name;
        int port;
    };
    Entry entries[2] = {{"auth", cfg.auth_port}, {"world", cfg.world_port}};
    for (const auto& entry : entries) {
        if (entry.port < 1 || entry.port > 65535)
            return {"loopback_only_ports", "fail", "INVALID_PORT",
                    std::string(entry.name) + " port out of range"};
    }
#if defined(__ANDROID__)
    SupervisedProofResult proof = verify_supervised_listeners(cfg);
    if (!proof.verified)
        return {"loopback_only_ports", "fail", proof.code, proof.detail};
    return {"loopback_only_ports", "pass", "OK",
            "auth=listening,world=listening,proof=verified" + port_scope()};
#else
    std::string details;
    for (const auto& entry : entries) {
        int proc_scan = proc_loopback_scan(entry.port);
        if (proc_scan < 0)
            return {"loopback_only_ports", "fail", "SOCKET_TABLE_UNREADABLE",
                    std::string(entry.name) + " socket table unreadable"};
        if (proc_scan > 0)
            return {"loopback_only_ports", "fail", "NON_LOOPBACK_LISTENER",
                    std::string(entry.name) + " also listens on non-loopback address"};
        bool listening = connect_game_port(entry.port);
        if (listening) {
            if (!connect_game_port(entry.port))
                return {"loopback_only_ports", "fail", "PORT_NOT_LISTENING",
                        std::string(entry.name) + " loopback port not accepting connections"};
            details += std::string(details.empty() ? "" : ",") +
                       entry.name + "=listening";
        } else {
            if (!bind_game_port(entry.port))
                return {"loopback_only_ports", "fail", "PORT_IN_USE",
                        std::string(entry.name) + " loopback port not bindable"};
            details += std::string(details.empty() ? "" : ",") +
                       entry.name + "=bindable";
        }
    }
    bool supervised_running = false;
    try {
        auto values = load_state_file(cfg.run_dir / "runtime.state");
        supervised_running = state_value(values, "state") == "running";
    } catch (const Failure&) {
    }
    if (supervised_running) {
        SupervisedProofResult proof = verify_supervised_listeners(cfg);
        if (!proof.verified)
            return {"loopback_only_ports", "fail", proof.code, proof.detail};
        details += ",proof=verified";
    }
    return {"loopback_only_ports", "pass", "OK", details + port_scope()};
#endif
}

static ReadinessItem check_manifest(const Config& cfg)
{
    try {
        companion_game_data::verify_game_data_dir(cfg.game_manifest,
                                                  cfg.game_data_dir,
                                                  true, true, true);
        return {"manifest_complete", "pass", "OK", ""};
    } catch (const companion_game_data::Error& error) {
        return {"manifest_complete", "fail", error.code,
                "game data manifest verification failed"};
    } catch (...) {
        return {"manifest_complete", "fail", "MANIFEST_VERIFY_FAILED",
                "game data manifest verification failed"};
    }
}

static ReadinessItem check_database(const Config& cfg)
{
    try {
        DbCredentials creds = load_db_credentials(cfg);
        auto result = query_database(cfg, creds, "SELECT 1");
        if (!result.ok)
            return {"database_reachable", "fail",
                    result.timed_out ? "SQL_EXEC_FAILED" : "SQL_QUERY_FAILED",
                    "database connection failed"};
        if (trim(result.out) != "1")
            return {"database_reachable", "fail", "DB_PROBE_BAD_RESULT",
                    "unexpected SELECT 1 result"};
        return {"database_reachable", "pass", "OK", ""};
    } catch (const Failure& failure) {
        bool exec_failure = failure.code == "RUN_DIR_UNAVAILABLE" ||
                            failure.code == "WORKER_UNAVAILABLE" ||
                            failure.code == "PIPE_FAILED" ||
                            failure.code == "FORK_FAILED";
        return {"database_reachable", "fail",
                exec_failure ? "SQL_EXEC_FAILED" : "SQL_QUERY_FAILED",
                "database connection failed"};
    }
}

static ReadinessItem check_engine(const Config& cfg)
{
    try {
        DbCredentials creds = load_db_credentials(cfg);
        auto result = query_database(cfg, creds, "SELECT VERSION()");
        if (!result.ok)
            return {"database_engine", "fail", "ENGINE_PROBE_FAILED",
                    "version query failed"};
        std::string version = trim(result.out);
        if (version.empty() ||
            (version.find("MariaDB") == std::string::npos &&
             version.find("mariadb") == std::string::npos))
            return {"database_engine", "fail", "DB_ENGINE_UNSUPPORTED",
                    "engine is not MariaDB"};
        int major = 0, minor = 0, patch = 0;
        char tail = 0;
        if (std::sscanf(version.c_str(), "%d.%d.%d%c", &major, &minor, &patch,
                        &tail) < 3)
            return {"database_engine", "fail", "DB_ENGINE_UNSUPPORTED",
                    "engine version unparsable"};
        if (major == 11 && minor == 8)
            return {"database_engine", "pass", "SUPPORTED_ENGINE",
                    "MariaDB 11.8 target"};
        if (major > 10 || (major == 10 && minor >= 4))
            return {"database_engine", "warn", "SUBSTITUTE_ENGINE",
                    "non-target MariaDB version"};
        return {"database_engine", "fail", "DB_ENGINE_UNSUPPORTED",
                "engine version too old"};
    } catch (const Failure&) {
        return {"database_engine", "fail", "ENGINE_PROBE_FAILED",
                "version query failed"};
    }
}

static void emit_readiness(const Config& cfg)
{
    std::vector<ReadinessItem> items;
    items.push_back(check_database(cfg));
    items.push_back(check_engine(cfg));
    try {
        DbCredentials creds = load_db_credentials(cfg);
        items.push_back(check_schema_current(cfg, creds));
    } catch (const Failure&) {
        items.push_back({"schema_current", "fail", "SQL_QUERY_FAILED",
                         "database credentials unavailable"});
    }
    items.push_back(check_manifest(cfg));
    items.push_back(check_placeholders(cfg));
    items.push_back(check_tiles(cfg));
    items.push_back(check_ports(cfg));
    std::cout << "{\"items\":[";
    for (size_t i = 0; i < items.size(); ++i) {
        if (i)
            std::cout << ",";
        std::cout << "{\"id\":" << json_escape(items[i].id)
                  << ",\"status\":" << json_escape(items[i].status)
                  << ",\"code\":" << json_escape(items[i].code);
        if (!items[i].detail.empty())
            std::cout << ",\"detail\":" << json_escape(items[i].detail);
        std::cout << "}";
    }
    std::cout << "]}" << std::endl;
}

static bool write_all_fd(int fd, const std::string& data)
{
    if (fd < 0)
        return false;
    size_t done = 0;
    while (done < data.size()) {
        ssize_t n = ::write(fd, data.data() + done, data.size() - done);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

static std::vector<std::string> runtime_run_args(const Config& cfg, bool allow_pending)
{
    std::vector<std::string> args = {cfg.runtime.string(), "run"};
    auto add = [&](const std::string& key, const std::string& value) {
        args.push_back(key);
        args.push_back(value);
    };
    add("--config-dir", cfg.config_dir.string());
    add("--db-data-dir", cfg.db_data_dir.string());
    add("--run-dir", cfg.run_dir.string());
    add("--log-dir", cfg.log_dir.string());
    add("--game-data-dir", cfg.game_data_dir.string());
    add("--game-manifest", cfg.game_manifest.string());
    add("--socket", cfg.socket_path.string());
    if (!cfg.native_lib_dir.empty())
        add("--native-lib-dir", cfg.native_lib_dir.string());
    add("--mariadbd", cfg.mariadbd.string());
    add("--authserver", cfg.authserver.string());
    add("--worldserver", cfg.world_server.string());
    add("--auth-port", std::to_string(cfg.auth_port));
    add("--world-port", std::to_string(cfg.world_port));
    if (listen_address != loa_listener::kLoopbackAddress)
        add("--bind-address", listen_address);
    add("--startup-timeout", std::to_string(cfg.startup_timeout));
    add("--shutdown-timeout", std::to_string(cfg.shutdown_timeout));
    add("--restart-attempts", std::to_string(cfg.restart_attempts));
    add("--restart-backoff", std::to_string(cfg.restart_backoff));
    add("--idle-timeout", std::to_string(cfg.idle_timeout));
    add("--battery-stop-percent", std::to_string(cfg.battery_stop_percent));
    add("--battery-start-min-percent",
        std::to_string(cfg.battery_start_min_percent));
    add("--on-power-save", cfg.on_power_save);
    add("--power-debounce", std::to_string(cfg.power_debounce));
    add("--power-state-max-age", std::to_string(cfg.power_state_max_age));
    if (!cfg.power_state_file.empty())
        add("--power-state-file", cfg.power_state_file.string());
    if (!cfg.activity_file.empty())
        add("--activity-file", cfg.activity_file.string());
    if (!cfg.state_dir.empty())
        add("--state-dir", cfg.state_dir.string());
    if (allow_pending)
        add("--allow-pending", "1");
    return args;
}

static volatile sig_atomic_t g_keeper_term = 0;

static void on_keeper_term(int)
{
    g_keeper_term = 1;
}

static void keeper_handle_line(const std::string& raw, bool ready_sent,
                               bool& ready_requested, std::string& last_code,
                               std::string& last_detail)
{
    std::string line = trim(raw);
    if (!ready_sent &&
        line.find("COMPANION_RUNTIME_READY") != std::string::npos)
        ready_requested = true;
    if (line.rfind("code=", 0) == 0 && line.size() > 5) {
        last_code = line.substr(5);
        last_detail.clear();
    } else if (line.rfind("detail=stage=", 0) == 0 && line.size() <= 160) {
        last_detail = line.substr(7);
    }
}

constexpr off_t KEEPER_LOG_MAX_BYTES = 1024 * 1024;

static int open_keeper_log(const fs::path& log_dir)
{
    fs::path log_path = log_dir / "companion_runtime.out";
    struct stat st {};
    if (::lstat(log_path.c_str(), &st) == 0) {
        if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) ||
            st.st_uid != ::geteuid())
            return -1;
        if (st.st_size >= KEEPER_LOG_MAX_BYTES) {
            fs::path previous = log_dir / "companion_runtime.out.1";
            ::unlink(previous.c_str());
            if (::rename(log_path.c_str(), previous.c_str()) != 0)
                return -1;
        }
    } else if (errno != ENOENT) {
        return -1;
    }
    int fd = ::open(log_path.c_str(),
                   O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0)
        return -1;
    struct stat fst {};
    if (::fstat(fd, &fst) != 0 || !S_ISREG(fst.st_mode) ||
        fst.st_uid != ::geteuid()) {
        ::close(fd);
        return -1;
    }
    return fd;
}

static void run_keeper(const Config& cfg, int result_fd, int lock_fd,
                       const std::string& expected_generation,
                       bool allow_pending)
{
    ::prctl(PR_SET_PDEATHSIG, 0);
    ::signal(SIGPIPE, SIG_IGN);
    struct sigaction sa {};
    sa.sa_handler = on_keeper_term;
    sigemptyset(&sa.sa_mask);
    ::sigaction(SIGTERM, &sa, nullptr);
    ::sigaction(SIGINT, &sa, nullptr);
    ::sigaction(SIGHUP, &sa, nullptr);
    int log_fd = open_keeper_log(cfg.log_dir);
    if (log_fd < 0) {
        write_all_fd(result_fd, "FAIL:LOG_OPEN_FAILED\n");
        ::close(result_fd);
        return;
    }
    int out_pipe[2] = {-1, -1};
    if (::pipe2(out_pipe, O_CLOEXEC) != 0) {
        write_all_fd(result_fd, "FAIL:PIPE_FAILED\n");
        ::close(result_fd);
        ::close(log_fd);
        return;
    }
    std::vector<std::string> args = runtime_run_args(cfg, allow_pending);
    if (!expected_generation.empty()) {
        args.push_back("--expected-generation");
        args.push_back(expected_generation);
    }
    pid_t runtime_pid = ::fork();
    if (runtime_pid < 0) {
        ::close(out_pipe[0]);
        ::close(out_pipe[1]);
        write_all_fd(result_fd, "FAIL:SPAWN_FAILED\n");
        ::close(result_fd);
        ::close(log_fd);
        return;
    }
    if (runtime_pid == 0) {
        ::signal(SIGPIPE, SIG_DFL);
        ::signal(SIGTERM, SIG_DFL);
        ::signal(SIGINT, SIG_DFL);
        ::signal(SIGHUP, SIG_DFL);
        ::prctl(PR_SET_PDEATHSIG, SIGTERM);
        if (::getppid() == 1)
            ::_exit(127);
        ::close(result_fd);
        ::close(lock_fd);
        ::close(log_fd);
        ::close(out_pipe[0]);
        if (::dup2(out_pipe[1], STDOUT_FILENO) < 0 ||
            ::dup2(out_pipe[1], STDERR_FILENO) < 0)
            ::_exit(126);
        ::close(out_pipe[1]);
        if (::chdir(cfg.run_dir.c_str()) != 0)
            ::_exit(126);
        std::vector<char*> argv;
        for (const auto& arg : args)
            argv.push_back(const_cast<char*>(arg.c_str()));
        argv.push_back(nullptr);
        ::execv(args[0].c_str(), argv.data());
        ::_exit(127);
    }
    ::close(out_pipe[1]);
    bool ready_sent = false;
    bool ready_requested = false;
    std::string pending;
    std::string last_code;
    std::string last_detail;
    auto emit_ready = [&]() {
        if (ready_sent || !ready_requested)
            return;
        ready_requested = false;
        if (::setsid() < 0) {
            if (result_fd >= 0) {
                write_all_fd(result_fd, "FAIL:INTERNAL_ERROR\n");
                ::close(result_fd);
                result_fd = -1;
            }
            if (runtime_pid > 0)
                ::kill(runtime_pid, SIGTERM);
            g_keeper_term = 1;
            return;
        }
        if (result_fd >= 0) {
            write_all_fd(result_fd, "READY\n");
            ::close(result_fd);
            result_fd = -1;
        }
        ready_sent = true;
    };
    if (!write_all_fd(result_fd, "PID " + std::to_string(runtime_pid) + "\n"))
        g_keeper_term = 1;
    bool term_forwarded = false;
    int out_fd = out_pipe[0];
    struct stat log_st {};
    off_t log_written = 0;
    if (::fstat(log_fd, &log_st) == 0)
        log_written = log_st.st_size;
    for (;;) {
        if (g_keeper_term && !term_forwarded) {
            term_forwarded = true;
            if (runtime_pid > 0)
                ::kill(runtime_pid, SIGTERM);
        }
        struct pollfd pfd { out_fd, POLLIN, 0 };
        int prc = ::poll(&pfd, 1, 200);
        if (prc < 0) {
            if (errno == EINTR)
                continue;
            break;
        }
        if (prc == 0)
            continue;
        char buffer[4096];
        ssize_t n;
        do {
            n = ::read(out_fd, buffer, sizeof(buffer));
        } while (n < 0 && errno == EINTR);
        if (n > 0) {
            if (log_written < KEEPER_LOG_MAX_BYTES) {
                size_t remaining = static_cast<size_t>(
                    KEEPER_LOG_MAX_BYTES - log_written);
                size_t take = static_cast<size_t>(n) < remaining
                    ? static_cast<size_t>(n) : remaining;
                if (write_all_fd(log_fd, std::string(buffer, take)))
                    log_written += static_cast<off_t>(take);
            }
            pending.append(buffer, static_cast<size_t>(n));
            size_t pos;
            while ((pos = pending.find('\n')) != std::string::npos) {
                std::string line = pending.substr(0, pos);
                pending.erase(0, pos + 1);
                keeper_handle_line(line, ready_sent, ready_requested,
                                   last_code, last_detail);
            }
            emit_ready();
            if (pending.size() > 256 * 1024)
                pending.erase(0, pending.size() - 4096);
        } else if (n == 0) {
            break;
        } else if (errno != EINTR) {
            break;
        }
    }
    if (!pending.empty())
        keeper_handle_line(pending, ready_sent, ready_requested, last_code,
                           last_detail);
    emit_ready();
    ::close(out_pipe[0]);
    int status = 0;
    pid_t waited;
    do {
        waited = ::waitpid(runtime_pid, &status, 0);
    } while (waited < 0 && errno == EINTR);
    if (!ready_sent && result_fd >= 0) {
        std::string code = last_code;
        if (code.empty()) {
            if (waited == runtime_pid && WIFEXITED(status) &&
                WEXITSTATUS(status) == 127)
                code = "RUNTIME_EXEC_FAILED";
            else if (waited == runtime_pid && WIFSIGNALED(status)) {
                // It handles SIGTERM itself; this came from the system.
                code = "RUNTIME_KILLED";
                last_detail = "stage=supervisor_signal numeric=" +
                              std::to_string(WTERMSIG(status));
            } else
                code = "RUNTIME_FAILED";
        }
        write_all_fd(result_fd, "FAIL:" + code +
                     (last_detail.empty() ? "" : ";" + last_detail) + "\n");
        ::close(result_fd);
    } else if (result_fd >= 0) {
        ::close(result_fd);
    }
    ::close(log_fd);
}

static void reap_keeper_bounded(pid_t pid, int wait_ms)
{
    if (pid <= 0)
        return;
    int status = 0;
    auto deadline = std::chrono::steady_clock::now() +
                    std::chrono::milliseconds(wait_ms);
    for (;;) {
        pid_t rc = ::waitpid(pid, &status, WNOHANG);
        if (rc == pid || rc < 0)
            return;
        if (std::chrono::steady_clock::now() >= deadline)
            break;
        ::usleep(50000);
    }
    ::kill(-pid, SIGKILL);
    ::kill(pid, SIGKILL);
    do {
        pid_t rc = ::waitpid(pid, &status, 0);
        if (rc == pid)
            break;
        if (rc < 0 && errno != EINTR)
            break;
    } while (true);
}

struct ScopedFd {
    int fd = -1;
    ~ScopedFd()
    {
        if (fd >= 0)
            ::close(fd);
    }
    void close_now()
    {
        if (fd >= 0) {
            ::close(fd);
            fd = -1;
        }
    }
};

static void terminate_keeper(pid_t keeper, pid_t runtime_pid,
                             int shutdown_timeout)
{
    if (keeper <= 0)
        return;
    ::kill(-keeper, SIGTERM);
    ::kill(keeper, SIGTERM);
    if (runtime_pid > 0)
        ::kill(runtime_pid, SIGTERM);
    int wait_ms = (shutdown_timeout * 3 + 5) * 1000;
    auto deadline = std::chrono::steady_clock::now() +
                    std::chrono::milliseconds(wait_ms);
    bool exited = false;
    int status = 0;
    while (std::chrono::steady_clock::now() < deadline) {
        pid_t rc = ::waitpid(keeper, &status, WNOHANG);
        if (rc == keeper || rc < 0) {
            exited = true;
            break;
        }
        ::usleep(50000);
    }
    if (exited)
        return;
    ::kill(-keeper, SIGKILL);
    ::kill(keeper, SIGKILL);
    if (runtime_pid > 0)
        ::kill(runtime_pid, SIGKILL);
    do {
        pid_t rc = ::waitpid(keeper, &status, 0);
        if (rc == keeper)
            break;
        if (rc < 0 && errno != EINTR)
            break;
    } while (true);
}

struct OrphanTarget {
    std::string role;
    pid_t pid = 0;
    std::string start;
};

static std::vector<OrphanTarget> validate_prepare_orphans(
    const Config& cfg,
    const std::map<std::string, std::string>& values,
    bool allow_pending,
    const RecoveryBoot& boot)
{
    std::vector<OrphanTarget> targets;
    std::set<pid_t> seen_pids;
    for (const char* key : {"world", "auth", "db"}) {
        std::string role = key;
        std::string role_state = state_value(values, role + "_state", "stopped");
        std::string pid_text = state_value(values, role + "_pid");
        std::string start = state_value(values, role + "_start");
        if (pid_text.empty() && start.empty()) {
            if (role_state.empty() || role_state == "stopped")
                continue;
            if (role_state == "spawning" && allow_pending) {
                verify_spawning_absence(cfg, role, boot);
                continue;
            }
            fail("RECOVERY_NOT_SAFE");
        }
        if (pid_text.empty() || start.empty() ||
            !valid_start_token(start))
            fail("RECOVERY_NOT_SAFE");
        pid_t pid = parse_pid(pid_text);
        if (pid <= 0 || pid == ::getpid() || pid == ::getppid())
            fail("RECOVERY_NOT_SAFE");
        if (!seen_pids.insert(pid).second)
            fail("RECOVERY_NOT_SAFE");
        if (boot.relation == RecoveryBootRelation::Previous)
            continue;
        if (!live_matching_owned(pid, start))
            continue;
        if (boot.relation == RecoveryBootRelation::Legacy)
            fail("RECOVERY_BOOT_UNVERIFIED");
        targets.push_back(OrphanTarget{role, pid, start});
    }
    for (const OrphanTarget& target : targets) {
        bool unverified = false;
        bool matches = loa_process_guard::pid_matches_binary(
            target.pid, role_binary(cfg, target.role), unverified,
            cfg.native_lib_dir);
        if (unverified || !matches)
            fail("RECOVERY_ORPHAN_UNVERIFIED");
    }
    return targets;
}

static void terminate_prepare_orphans(const Config& cfg,
                                      const std::vector<OrphanTarget>& targets)
{
    int shutdown_timeout = cfg.shutdown_timeout;
    for (const OrphanTarget& target : targets) {
        SignalOutcome initial = signal_verified_process(
            target.pid, target.start, SIGTERM);
        if (initial == SignalOutcome::Gone)
            continue;
        auto deadline = std::chrono::steady_clock::now() +
                        std::chrono::seconds(shutdown_timeout);
        bool gone = false;
        while (std::chrono::steady_clock::now() < deadline) {
            if (!live_matching_owned(target.pid, target.start)) {
                gone = true;
                break;
            }
            ::usleep(100000);
        }
        if (!gone)
            gone = !live_matching_owned(target.pid, target.start);
        if (gone)
            continue;
        if (target.role == "db")
            fail("RECOVERY_ORPHAN_ALIVE");
        SignalOutcome escalated = signal_verified_process(
            target.pid, target.start, SIGKILL);
        if (escalated == SignalOutcome::Gone)
            continue;
        auto kill_deadline = std::chrono::steady_clock::now() +
                             std::chrono::seconds(5);
        while (std::chrono::steady_clock::now() < kill_deadline) {
            if (!live_matching_owned(target.pid, target.start)) {
                gone = true;
                break;
            }
            ::usleep(100000);
        }
        if (!gone)
            gone = !live_matching_owned(target.pid, target.start);
        if (!gone)
            fail("RECOVERY_ORPHAN_ALIVE");
    }
}

static void verify_socket_cleanup(const Config& cfg)
{
    std::string scan_detail;
    loa_process_guard::ScanState scan =
        loa_process_guard::scan_binary_processes(cfg.mariadbd, 0,
                                                 cfg.native_lib_dir,
                                                 &scan_detail);
    if (scan == loa_process_guard::ScanState::Present)
        fail("RECOVERY_DB_IN_USE", scan_detail);
    if (scan == loa_process_guard::ScanState::Unverified)
        fail("SOCKET_STATE_AMBIGUOUS", scan_detail);
    std::string socket_detail;
    std::string code = loa_socket_guard::remove_stale_socket(
        cfg.socket_path, cfg.run_dir, nullptr, -1,
        scan == loa_process_guard::ScanState::Absent, &socket_detail);
    if (!code.empty())
        fail(code, socket_detail);
}

static void verify_stopped_ready(const Config& cfg,
                                 const StackStatus& status,
                                 RecoveryMode mode)
{
    if (status.live || status.state != "stopped" ||
        status.failure_class != "none" || !status.identity_verified ||
        status.identity != "stopped")
        fail("RECOVERY_NOT_SAFE");
    if (!explicit_preparation(mode) && manual_stop_present(cfg))
        fail("RECOVERY_MANUAL_STOP");
    auto values = load_state_file(cfg.run_dir / "runtime.state");
    RecoveryBoot boot = resolve_recovery_boot(cfg, values, false, status);
    validate_prepare_orphans(cfg, values, false, boot);
    StackStatus fresh = reconcile_status(cfg);
    auto fresh_values = load_state_file(cfg.run_dir / "runtime.state");
    if (fresh.live || fresh.state != "stopped" ||
        fresh.failure_class != "none" || !fresh.identity_verified ||
        fresh.identity != "stopped" || fresh_values != values)
        fail("RECOVERY_GENERATION_CHANGED");
}

// First start of a fresh install: there is no runtime.state to verify, so the
// absence of every server process, listener and database user is proven
// directly while both locks are held. No state is written and no identity is
// reported as verified.
static void verify_first_start_absence(const Config& cfg,
                                       const RuntimeLockGuard& held_lock)
{
    held_lock.verify_held(cfg);
    if (path_present(cfg.run_dir / "runtime.state"))
        fail("RECOVERY_GENERATION_CHANGED");
    refuse_lost_runtime_state(cfg);
    {
        loa_db_lease::Guard lease;
        bool lease_absent = false;
        std::string lease_detail;
        std::string code = loa_db_lease::acquire_for_cleanup(
            cfg.run_dir, lease, lease_absent, &lease_detail);
        if (!code.empty())
            fail(code, lease_detail);
    }
    for (const char* role : {"db", "auth", "world"})
        verify_role_absent(cfg, role);
    if (path_present(cfg.run_dir / "runtime.state"))
        fail("RECOVERY_GENERATION_CHANGED");
    held_lock.verify_held(cfg);
}

// The lock every start and every change of a stopped server goes through.
static int open_backend_lock(const Config& cfg, const std::string& stage)
{
    struct stat dir_st {};
    if (::lstat(cfg.run_dir.c_str(), &dir_st) != 0) {
        int saved = errno;
        fail(saved == ENOENT ? "RUN_DIR_UNAVAILABLE" : "RUN_DIR_UNSAFE",
             loa_diag::stage_errno((stage + "_run_dir_lstat").c_str(), saved));
    }
    if (S_ISLNK(dir_st.st_mode) || !S_ISDIR(dir_st.st_mode)) {
        fail("RUN_DIR_UNSAFE",
             loa_diag::stage_errno((stage + "_run_dir_type").c_str(), 0));
    }
    if (dir_st.st_uid != ::geteuid() || (dir_st.st_mode & 0077) != 0) {
        fail("RUN_DIR_UNSAFE",
             loa_diag::stage_errno((stage + "_run_dir_mode").c_str(), 0));
    }
    fs::path lock_path = cfg.run_dir / ".backend.lock";
    int lock_fd = ::open(lock_path.c_str(),
                         O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (lock_fd < 0) {
        int saved = errno;
        if (saved == ELOOP)
            fail("RUN_DIR_UNSAFE",
                 loa_diag::stage_errno((stage + "_lock_open").c_str(), saved));
        fail("RECOVERY_BUSY",
             loa_diag::stage_errno((stage + "_lock_open").c_str(), saved));
    }
    ScopedFd lock_guard{lock_fd};
    struct stat lock_st {};
    if (::fstat(lock_guard.fd, &lock_st) != 0 ||
        !S_ISREG(lock_st.st_mode) || lock_st.st_uid != ::geteuid()) {
        fail("RUN_DIR_UNSAFE",
             loa_diag::stage_errno((stage + "_lock_fstat").c_str(), errno));
    }
    if (::flock(lock_guard.fd, LOCK_EX | LOCK_NB) != 0) {
        int saved = errno;
        if (saved == EWOULDBLOCK)
            fail("RECOVERY_BUSY",
                 loa_diag::stage_errno((stage + "_lock_flock").c_str(), saved));
        fail("RECOVERY_LOCK_UNAVAILABLE",
             loa_diag::stage_errno((stage + "_lock_flock").c_str(), saved));
    }
    int held = lock_guard.fd;
    lock_guard.fd = -1;
    return held;
}

static void prepare_command(bool explicit_pending)
{
    Config cfg = load_config();
    ScopedFd lock_guard{open_backend_lock(cfg, "prepare")};
    auto verify_running = [&]() {
        SupervisedProofResult proof = verify_supervised_listeners(cfg);
        if (!proof.verified)
            fail(proof.code);
        if (check_database(cfg).status != "pass" ||
            check_engine(cfg).status != "pass")
            fail("RUNTIME_DEGRADED");
    };
    StackStatus status = reconcile_status(cfg);
    if (status.live && status.telemetry_state != "fresh")
        fail(status.last_error.empty()
                 ? "RUNTIME_TELEMETRY_UNAVAILABLE" : status.last_error);
    if (!status.live && status.failure_class != "none" &&
        status.failure_class != "identity_lost")
        fail(status.last_error.empty()
                 ? "RUNTIME_STATE_STALE" : status.last_error);
    if (status.live) {
        if (status.state == "running") {
            verify_running();
            std::cout << "COMPANION_PREPARE_RUNNING" << std::endl;
            return;
        }
        if (status.state == "stopping")
            fail("RUNTIME_STOPPING");
        if (status.state == "starting")
            fail("RUNTIME_STARTING");
        fail(status.last_error.empty()
                 ? "RUNTIME_DEGRADED" : status.last_error);
    }

    RuntimeLockGuard runtime_guard;
    runtime_guard.acquire(cfg);
    RecoveryMode mode = explicit_pending ? RecoveryMode::ExplicitPreparation
                                         : RecoveryMode::AutomaticRecovery;

    if (!status.live && status.failure_class == "identity_lost") {
        bool pending = status.last_good.present &&
                       (status.last_good.state == "starting" ||
                        status.last_good.state == "stopping");
        bool allow_pending = explicit_pending && pending;
        RecoveryBoot boot = verify_recovery_ready(cfg, status, mode,
                                                  &runtime_guard);
        auto values = load_state_file(cfg.run_dir / "runtime.state");
        auto targets = validate_prepare_orphans(cfg, values,
                                                allow_pending, boot);
        terminate_prepare_orphans(cfg, targets);
        verify_socket_cleanup(cfg);
        verify_recovery_ready(cfg, status, mode, &runtime_guard);
        verify_socket_cleanup(cfg);
        if (!explicit_preparation(mode) && manual_stop_present(cfg))
            fail("RECOVERY_MANUAL_STOP");
        std::cout << "COMPANION_PREPARE_STOPPED" << std::endl;
        return;
    }

    if (explicit_preparation(mode) &&
        !path_present(cfg.run_dir / "runtime.state")) {
        if (status.live || status.state != "stopped" ||
            status.failure_class != "none" || status.identity != "none" ||
            status.identity_verified)
            fail("RECOVERY_GENERATION_CHANGED");
        verify_first_start_absence(cfg, runtime_guard);
        verify_socket_cleanup(cfg);
        verify_first_start_absence(cfg, runtime_guard);
        std::cout << "COMPANION_PREPARE_STOPPED" << std::endl;
        return;
    }

    verify_stopped_ready(cfg, status, mode);
    auto values = load_state_file(cfg.run_dir / "runtime.state");
    RecoveryBoot boot = resolve_recovery_boot(cfg, values, false, status);
    auto targets = validate_prepare_orphans(cfg, values, false, boot);
    terminate_prepare_orphans(cfg, targets);
    verify_socket_cleanup(cfg);
    verify_stopped_ready(cfg, status, mode);
    verify_socket_cleanup(cfg);
    if (!explicit_preparation(mode) && manual_stop_present(cfg))
        fail("RECOVERY_MANUAL_STOP");
    std::cout << "COMPANION_PREPARE_STOPPED" << std::endl;
}

// Keeps a verified stopped server stopped while the app changes its files or
// its realm entry. Both locks are held until the caller closes the input or is
// gone; a start meanwhile is refused as busy. Ends nothing and writes nothing.
static void hold_command()
{
    constexpr int kLimitMs = 10 * 60 * 1000;
    Config cfg = load_config();
    ScopedFd lock_guard{open_backend_lock(cfg, "hold")};
    StackStatus status = reconcile_status(cfg);
    if (status.live || status.state != "stopped" ||
        status.failure_class != "none")
        fail("RUNTIME_NOT_STOPPED");
    RuntimeLockGuard runtime_guard;
    runtime_guard.acquire(cfg);
    if (path_present(cfg.run_dir / "runtime.state"))
        verify_stopped_ready(cfg, status, RecoveryMode::ExplicitPreparation);
    else
        refuse_lost_runtime_state(cfg);
    // The ports may belong to another server; that is no obstacle here.
    for (const fs::path* binary : {&cfg.mariadbd, &cfg.authserver,
                                   &cfg.world_server}) {
        std::string detail;
        loa_process_guard::ScanState scan =
            loa_process_guard::scan_binary_processes(*binary, 0,
                                                     cfg.native_lib_dir,
                                                     &detail);
        if (scan == loa_process_guard::ScanState::Present)
            fail("RUNTIME_NOT_STOPPED", detail);
        if (scan == loa_process_guard::ScanState::Unverified)
            fail("RECOVERY_ORPHAN_UNVERIFIED", detail);
    }
    runtime_guard.verify_held(cfg);
    std::cout << "COMPANION_STOPPED_HELD" << std::endl;
    auto deadline = std::chrono::steady_clock::now() +
                    std::chrono::milliseconds(kLimitMs);
    for (;;) {
        auto left = std::chrono::duration_cast<std::chrono::milliseconds>(
            deadline - std::chrono::steady_clock::now()).count();
        if (left <= 0)
            fail("HOLD_TIMEOUT");
        pollfd pfd{STDIN_FILENO, POLLIN, 0};
        int rc = ::poll(&pfd, 1, static_cast<int>(left));
        if (rc < 0 && errno != EINTR)
            fail("HOLD_INPUT_FAILED");
        if (rc <= 0)
            continue;
        char byte = 0;
        ssize_t n = ::read(STDIN_FILENO, &byte, 1);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            return;
    }
}

static void start_command(bool explicit_pending)
{
    Config cfg = load_config();
    struct stat dir_st {};
    if (::lstat(cfg.run_dir.c_str(), &dir_st) != 0) {
        fail("RUN_DIR_UNAVAILABLE",
             loa_diag::stage_errno("start_run_dir_lstat", errno));
    }
    if (S_ISLNK(dir_st.st_mode) || !S_ISDIR(dir_st.st_mode)) {
        fail("RUN_DIR_UNAVAILABLE",
             loa_diag::stage_errno("start_run_dir_type", 0));
    }
    fs::path lock_path = cfg.run_dir / ".backend.lock";
    int lock_fd = ::open(lock_path.c_str(),
                         O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (lock_fd < 0) {
        int saved = errno;
        if (saved == ELOOP)
            fail("RUN_DIR_UNSAFE",
                 loa_diag::stage_errno("start_lock_open", saved));
        fail("START_FAILED",
             loa_diag::stage_errno("start_lock_open", saved));
    }
    ScopedFd lock_guard{lock_fd};
    struct stat lock_st {};
    if (::fstat(lock_guard.fd, &lock_st) != 0 || !S_ISREG(lock_st.st_mode)) {
        fail("RUN_DIR_UNSAFE",
             loa_diag::stage_errno("start_lock_fstat", errno));
    }
    if (::flock(lock_guard.fd, LOCK_EX | LOCK_NB) != 0) {
        int saved = errno;
        if (saved == EWOULDBLOCK)
            fail("START_BUSY",
                 loa_diag::stage_errno("start_lock_flock", saved));
        fail("START_FAILED",
             loa_diag::stage_errno("start_lock_flock", saved));
    }
    auto verify_running = [&]() {
        SupervisedProofResult proof = verify_supervised_listeners(cfg);
        if (!proof.verified)
            fail(proof.code);
        if (check_database(cfg).status != "pass" ||
            check_engine(cfg).status != "pass")
            fail("RUNTIME_DEGRADED");
    };
    StackStatus status = reconcile_status(cfg);
    if (status.live && status.telemetry_state != "fresh")
        fail(status.last_error.empty()
                 ? "RUNTIME_TELEMETRY_UNAVAILABLE" : status.last_error);
    if (!status.live && status.failure_class != "none" &&
        status.failure_class != "identity_lost")
        fail(status.last_error.empty()
                 ? "RUNTIME_STATE_STALE" : status.last_error);
    if (status.live) {
        if (status.state == "running") {
            verify_running();
            return;
        }
        if (status.state == "stopping")
            fail("RUNTIME_STOPPING");
        if (status.state == "starting") {
            long long wait_seconds = companion_start_budget::wait_seconds(
                cfg.startup_timeout, cfg.restart_attempts, cfg.restart_backoff,
                cfg.shutdown_timeout);
            auto deadline = std::chrono::steady_clock::now() +
                            std::chrono::seconds(wait_seconds);
            for (;;) {
                StackStatus current = reconcile_status(cfg);
                if (current.live && current.state == "running") {
                    verify_running();
                    return;
                }
                if (current.live && current.telemetry_state != "fresh")
                    fail(current.last_error.empty()
                             ? "RUNTIME_TELEMETRY_UNAVAILABLE"
                             : current.last_error);
                if (!current.live) {
                    if (current.failure_class != "none" &&
                        current.failure_class != "identity_lost")
                        fail(current.last_error.empty()
                                 ? identity_failure_code(current.identity)
                                 : current.last_error);
                    break;
                }
                if (current.state == "degraded")
                    fail(current.last_error.empty()
                             ? "RUNTIME_DEGRADED" : current.last_error);
                if (std::chrono::steady_clock::now() >= deadline)
                    fail("START_TIMEOUT");
                ::usleep(200000);
            }
        } else {
            fail(status.last_error.empty()
                     ? "RUNTIME_DEGRADED" : status.last_error);
        }
    }

    std::string recovery_generation;
    bool allow_pending_recovery = false;
    if (!status.live && status.failure_class == "identity_lost") {
        bool pending = status.last_good.present &&
                       (status.last_good.state == "starting" ||
                        status.last_good.state == "stopping");
        RecoveryMode mode = explicit_pending && pending
            ? RecoveryMode::ExplicitPreparation
            : RecoveryMode::AutomaticRecovery;
        verify_recovery_ready(cfg, status, mode);
        recovery_generation = status.generation;
        allow_pending_recovery = pending && explicit_pending;
    }
    int result_pipe[2] = {-1, -1};
    if (::pipe2(result_pipe, O_CLOEXEC) != 0)
        fail("PIPE_FAILED");
    pid_t keeper = ::fork();
    if (keeper < 0) {
        ::close(result_pipe[0]);
        ::close(result_pipe[1]);
        fail("FORK_FAILED");
    }
    if (keeper == 0) {
        ::close(result_pipe[0]);
        lock_guard.close_now();
        int devnull = ::open("/dev/null", O_RDWR);
        if (devnull >= 0) {
            ::dup2(devnull, STDIN_FILENO);
            ::dup2(devnull, STDOUT_FILENO);
            ::dup2(devnull, STDERR_FILENO);
            if (devnull > STDERR_FILENO)
                ::close(devnull);
        }
        try {
            run_keeper(cfg, result_pipe[1], -1, recovery_generation, allow_pending_recovery);
        } catch (...) {
            write_all_fd(result_pipe[1], "FAIL:INTERNAL_ERROR\n");
            ::close(result_pipe[1]);
        }
        ::_exit(0);
    }
    ::close(result_pipe[1]);
    ScopedFd result_guard{result_pipe[0]};
    long long budget_seconds = companion_start_budget::wait_seconds(
        cfg.startup_timeout, cfg.restart_attempts, cfg.restart_backoff,
        cfg.shutdown_timeout);
    auto deadline = std::chrono::steady_clock::now() +
                    std::chrono::seconds(budget_seconds);
    std::string buffer;
    std::string fail_code;
    pid_t runtime_pid = 0;
    bool ready = false;
    bool eof = false;
    bool timed_out = false;
    while (!ready && fail_code.empty() && !eof) {
        if (std::chrono::steady_clock::now() >= deadline) {
            timed_out = true;
            break;
        }
        struct pollfd pfd { result_guard.fd, POLLIN, 0 };
        int prc = ::poll(&pfd, 1, 200);
        if (prc < 0) {
            if (errno == EINTR)
                continue;
            eof = true;
            break;
        }
        if (prc == 0)
            continue;
        char chunk[512];
        ssize_t n;
        do {
            n = ::read(result_guard.fd, chunk, sizeof(chunk));
        } while (n < 0 && errno == EINTR);
        if (n > 0) {
            buffer.append(chunk, static_cast<size_t>(n));
            size_t pos;
            while ((pos = buffer.find('\n')) != std::string::npos) {
                std::string line = trim(buffer.substr(0, pos));
                buffer.erase(0, pos + 1);
                if (line == "READY") {
                    ready = true;
                } else if (line.rfind("FAIL:", 0) == 0 && line.size() > 5) {
                    fail_code = line.substr(5);
                } else if (line.rfind("PID ", 0) == 0) {
                    pid_t parsed = parse_pid(trim(line.substr(4)));
                    if (parsed > 0)
                        runtime_pid = parsed;
                }
                if (ready || !fail_code.empty())
                    break;
            }
        } else if (n == 0) {
            eof = true;
        } else {
            eof = true;
        }
    }
    if (!ready && fail_code.empty() && !eof && !buffer.empty()) {
        std::string line = trim(buffer);
        if (line == "READY")
            ready = true;
        else if (line.rfind("FAIL:", 0) == 0 && line.size() > 5)
            fail_code = line.substr(5);
    }
    result_guard.close_now();
    if (ready) {
        bool verified = false;
        auto verify_deadline = std::chrono::steady_clock::now() +
                               std::chrono::seconds(2);
        for (;;) {
            try {
                StackStatus current = reconcile_status(cfg);
                if (current.live && current.state == "running" &&
                    current.auth_ready && current.world_ready) {
                    verified = true;
                    break;
                }
            } catch (const Failure&) {
            }
            if (std::chrono::steady_clock::now() >= verify_deadline)
                break;
            ::usleep(100000);
        }
        if (!verified) {
            terminate_keeper(keeper, runtime_pid, cfg.shutdown_timeout);
            fail("RUNTIME_DEGRADED");
        }
        SupervisedProofResult proof = verify_supervised_listeners(cfg);
        if (!proof.verified) {
            terminate_keeper(keeper, runtime_pid, cfg.shutdown_timeout);
            fail(proof.code);
        }
        if (check_database(cfg).status != "pass" ||
            check_engine(cfg).status != "pass") {
            terminate_keeper(keeper, runtime_pid, cfg.shutdown_timeout);
            fail("RUNTIME_DEGRADED");
        }
        return;
    }
    if (!fail_code.empty()) {
        reap_keeper_bounded(keeper, 5000);
        size_t split = fail_code.find(';');
        if (split == std::string::npos)
            fail(fail_code);
        fail(fail_code.substr(0, split), fail_code.substr(split + 1));
    }
    if (timed_out) {
        terminate_keeper(keeper, runtime_pid, cfg.shutdown_timeout);
        fail("START_TIMEOUT");
    }
    reap_keeper_bounded(keeper, 5000);
    fail("RUNTIME_FAILED");
}

static void stop_command(int argc, char** argv)
{
    Config cfg = load_config();
    StackStatus before_stop = reconcile_status(cfg);
    if (!before_stop.live && before_stop.failure_class == "identity_unverified")
        fail(before_stop.last_error.empty()
                 ? identity_failure_code(before_stop.identity)
                 : before_stop.last_error);
    int timeout = cfg.shutdown_timeout;
    if (argc == 3) {
        std::string value = argv[2];
        if (value != "default")
            timeout = parse_uint(value, 1, 120);
    } else if (argc > 3) {
        fail("INVALID_ARGUMENT");
    }
    std::vector<std::string> args = {
        cfg.runtime.string(), "stop", "--run-dir", cfg.run_dir.string(),
        "--shutdown-timeout", std::to_string(timeout)
    };
    RunResult result = run_process(args, timeout + 30, 256 * 1024);
    if (result.ok)
        return;
    if (result.timed_out)
        fail("STOP_TIMEOUT");
    std::string code;
    for (const std::string& raw : split_output_lines(result.err)) {
        std::string line = trim(raw);
        if (line.rfind("code=", 0) == 0 && line.size() > 5) {
            code = line.substr(5);
            break;
        }
    }
    if (code.empty()) {
        for (const std::string& raw : split_output_lines(result.out)) {
            std::string line = trim(raw);
            if (line.rfind("code=", 0) == 0 && line.size() > 5) {
                code = line.substr(5);
                break;
            }
        }
    }
    if (code.empty())
        code = "STOP_FAILED";
    fail(code);
}

int main(int argc, char** argv)
{
    try {
        if (argc < 2)
            fail("INVALID_ARGUMENT");
        std::string command = argv[1];
        if (command == "status") {
            if (argc != 2)
                fail("INVALID_ARGUMENT");
            Config cfg = load_config();
            emit_status(cfg);
            return 0;
        }
        if (command == "metrics") {
            if (argc != 2)
                fail("INVALID_ARGUMENT");
            Config cfg = load_config();
            emit_metrics(cfg);
            return 0;
        }
        if (command == "readiness") {
            if (argc != 2)
                fail("INVALID_ARGUMENT");
            Config cfg = load_config();
            emit_readiness(cfg);
            return 0;
        }
        if (command == "prepare") {
            bool explicit_pending = false;
            if (argc == 3 && std::string(argv[2]) == "explicit") {
                explicit_pending = true;
            } else if (argc != 2) {
                fail("INVALID_ARGUMENT");
            }
            prepare_command(explicit_pending);
            return 0;
        }
        if (command == "hold") {
            if (argc != 2)
                fail("INVALID_ARGUMENT");
            hold_command();
            return 0;
        }
        if (command == "start") {
            bool explicit_pending = false;
            if (argc == 3 && std::string(argv[2]) == "explicit") {
                explicit_pending = true;
            } else if (argc != 2) {
                fail("INVALID_ARGUMENT");
            }
            start_command(explicit_pending);
            return 0;
        }
        if (command == "stop") {
            stop_command(argc, argv);
            return 0;
        }
        fail("INVALID_ARGUMENT");
    } catch (const Failure& failure) {
        std::cerr << "CODE=" << failure.code << std::endl;
        if (!failure.detail.empty())
            std::cerr << "DETAIL=" << failure.detail << std::endl;
        return 1;
    } catch (...) {
        std::cerr << "CODE=INTERNAL_ERROR" << std::endl;
        return 1;
    }
}
