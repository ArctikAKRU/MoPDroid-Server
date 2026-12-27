#include <algorithm>
#include <array>
#include <cctype>
#include <cerrno>
#include <chrono>
#include <climits>
#include <csignal>
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <filesystem>
#include <functional>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <map>
#include <optional>
#include <set>
#include <sstream>
#include <string>
#include <sys/file.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <unistd.h>
#include <vector>
#include <arpa/inet.h>
#include <netinet/in.h>
#include <poll.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <sys/syscall.h>

#include "companion_game_data.hpp"
#include "companion_lan.hpp"
#include "companion_listener_errors.hpp"
#include "companion_process_guard.hpp"
#include "companion_start_budget.hpp"
#include "companion_socket_guard.hpp"
#include "companion_db_lease.hpp"
#include "../../../src/server/shared/Networking/SupervisedListenerProtocol.h"

#ifndef F_OFD_SETLK
#define F_OFD_SETLK 37
#endif

namespace fs = std::filesystem;

struct Failure {
    std::string code;
    std::string detail;
};

[[noreturn]] static void fail(const char* code)
{
    throw Failure{code, ""};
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

static volatile sig_atomic_t g_stop = 0;

static void on_stop_signal(int)
{
    g_stop = 1;
}

struct Options {
    std::string command;
    fs::path config_dir;
    fs::path db_data_dir;
    fs::path run_dir;
    fs::path log_dir;
    fs::path game_data_dir;
    fs::path game_manifest;
    fs::path socket_path;
    fs::path native_lib_dir;
    fs::path mariadbd;
    fs::path authserver;
    fs::path world_server;
    int auth_port = 0;
    int world_port = 0;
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
    int world_load_extra =
        static_cast<int>(companion_start_budget::kWorldLoadSeconds);
    fs::path power_state_file;
    fs::path activity_file;
    fs::path state_dir;
    std::string expected_generation;
    bool allow_pending = false;
};

// Where both game ports listen. The database has no port at all.
static std::string listen_address = loa_listener::kLoopbackAddress;
static in_addr listen_in_addr {htonl(INADDR_LOOPBACK)};

static const fs::path& role_binary(const Options& opt, const std::string& role)
{
    if (role == "db")
        return opt.mariadbd;
    if (role == "auth")
        return opt.authserver;
    return opt.world_server;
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

static int parse_uint(const std::string& text, const char* name, int minimum,
                      int maximum)
{
    try {
        size_t used = 0;
        int value = std::stoi(text, &used);
        if (used != text.size() || value < minimum || value > maximum)
            fail("INVALID_ARGUMENT");
        (void)name;
        return value;
    } catch (const Failure&) {
        throw;
    } catch (...) {
        fail("INVALID_ARGUMENT");
    }
}

static fs::path require_abs_path(const std::string& text, const char* name)
{
    if (text.empty() || text[0] != '/' || text.find('\n') != std::string::npos ||
        text.find('\0') != std::string::npos) {
        (void)name;
        fail("INVALID_ARGUMENT");
    }
    fs::path normalized = fs::path(text).lexically_normal();
    std::string cleaned = normalized.string();
    while (cleaned.size() > 1 && cleaned.back() == '/')
        cleaned.pop_back();
    return fs::path(cleaned);
}

static Options parse_args(int argc, char** argv)
{
    if (argc < 2)
        fail("USAGE");
    Options opt;
    opt.command = argv[1];
    if (opt.command != "run" && opt.command != "stop" && opt.command != "status")
        fail("USAGE");

    std::map<std::string, std::string> values;
    for (int i = 2; i < argc; ++i) {
        std::string key = argv[i];
        if (key.rfind("--", 0) != 0 || i + 1 >= argc)
            fail("USAGE");
        std::string value = argv[++i];
        if (values.count(key))
            fail("DUPLICATE_ARGUMENT");
        values[key] = value;
    }
    static const std::vector<std::string> allowed = {
        "--config-dir", "--db-data-dir", "--run-dir", "--log-dir",
        "--game-data-dir", "--game-manifest", "--socket", "--native-lib-dir",
        "--mariadbd", "--authserver", "--worldserver", "--auth-port",
        "--world-port", "--startup-timeout", "--shutdown-timeout",
        "--restart-attempts", "--restart-backoff", "--idle-timeout",
        "--battery-stop-percent", "--battery-start-min-percent",
        "--on-power-save", "--power-debounce", "--power-state-max-age",
        "--power-state-file", "--activity-file", "--state-dir",
        "--expected-generation", "--allow-pending", "--world-load-extra",
        "--bind-address"
    };
    for (const auto& kv : values) {
        if (std::find(allowed.begin(), allowed.end(), kv.first) == allowed.end())
            fail("UNKNOWN_ARGUMENT");
    }
    auto path_value = [&](const char* key, bool required) -> fs::path {
        auto it = values.find(key);
        if (it == values.end()) {
            if (required)
                fail("MISSING_ARGUMENT");
            return {};
        }
        return require_abs_path(it->second, key);
    };
    if (values.count("--run-dir"))
        opt.run_dir = path_value("--run-dir", true);
    if (values.count("--config-dir"))
        opt.config_dir = path_value("--config-dir", true);
    if (values.count("--db-data-dir"))
        opt.db_data_dir = path_value("--db-data-dir", true);
    if (values.count("--log-dir"))
        opt.log_dir = path_value("--log-dir", true);
    if (values.count("--game-data-dir"))
        opt.game_data_dir = path_value("--game-data-dir", true);
    if (values.count("--game-manifest"))
        opt.game_manifest = path_value("--game-manifest", true);
    if (values.count("--socket"))
        opt.socket_path = path_value("--socket", true);
    if (values.count("--native-lib-dir"))
        opt.native_lib_dir = path_value("--native-lib-dir", true);
    if (values.count("--mariadbd"))
        opt.mariadbd = path_value("--mariadbd", true);
    if (values.count("--authserver"))
        opt.authserver = path_value("--authserver", true);
    if (values.count("--worldserver"))
        opt.world_server = path_value("--worldserver", true);
    if (values.count("--auth-port"))
        opt.auth_port = parse_uint(values["--auth-port"], "--auth-port", 1, 65535);
    if (values.count("--world-port"))
        opt.world_port = parse_uint(values["--world-port"], "--world-port", 1, 65535);
    if (values.count("--bind-address")) {
        listen_address = values["--bind-address"];
        if (!loa_listener::ParseListenerAddress(listen_address, listen_in_addr))
            fail("INVALID_ARGUMENT");
    }
    if (values.count("--startup-timeout"))
        opt.startup_timeout =
            parse_uint(values["--startup-timeout"], "--startup-timeout", 1, 3600);
    if (values.count("--shutdown-timeout"))
        opt.shutdown_timeout =
            parse_uint(values["--shutdown-timeout"], "--shutdown-timeout", 1, 600);
    if (values.count("--restart-attempts"))
        opt.restart_attempts =
            parse_uint(values["--restart-attempts"], "--restart-attempts", 0, 20);
    if (values.count("--restart-backoff"))
        opt.restart_backoff =
            parse_uint(values["--restart-backoff"], "--restart-backoff", 1, 60);
    if (values.count("--idle-timeout"))
        opt.idle_timeout =
            parse_uint(values["--idle-timeout"], "--idle-timeout", 0, 86400);
    if (values.count("--battery-stop-percent"))
        opt.battery_stop_percent = parse_uint(values["--battery-stop-percent"],
                                              "--battery-stop-percent", 0, 100);
    if (values.count("--battery-start-min-percent"))
        opt.battery_start_min_percent =
            parse_uint(values["--battery-start-min-percent"],
                       "--battery-start-min-percent", 0, 100);
    if (values.count("--on-power-save")) {
        opt.on_power_save = values["--on-power-save"];
        if (opt.on_power_save != "ignore" && opt.on_power_save != "stop")
            fail("INVALID_ARGUMENT");
    }
    if (values.count("--power-debounce"))
        opt.power_debounce = parse_uint(values["--power-debounce"],
                                        "--power-debounce", 0, 600);
    if (values.count("--power-state-max-age"))
        opt.power_state_max_age = parse_uint(values["--power-state-max-age"],
                                             "--power-state-max-age", 5, 3600);
    if (values.count("--world-load-extra"))
        opt.world_load_extra =
            parse_uint(values["--world-load-extra"], "--world-load-extra", 0,
                       static_cast<int>(companion_start_budget::kLimitSeconds));
    if (values.count("--power-state-file"))
        opt.power_state_file = path_value("--power-state-file", true);
    if (values.count("--activity-file"))
        opt.activity_file = path_value("--activity-file", true);
    if (values.count("--state-dir"))
        opt.state_dir = path_value("--state-dir", true);
    if (values.count("--expected-generation")) {
        opt.expected_generation = values["--expected-generation"];
        if (opt.expected_generation.size() > 8192 ||
            opt.expected_generation.find('\n') != std::string::npos ||
            opt.expected_generation.find('\r') != std::string::npos ||
            opt.expected_generation.find('\0') != std::string::npos)
            fail("INVALID_ARGUMENT");
    }
    if (values.count("--allow-pending")) {
        if (values["--allow-pending"] == "1")
            opt.allow_pending = true;
        else if (values["--allow-pending"] == "0")
            opt.allow_pending = false;
        else
            fail("INVALID_ARGUMENT");
    }

    if (opt.run_dir.empty())
        fail("MISSING_ARGUMENT");
    auto inside_run_dir = [&](const fs::path& path) {
        if (path.empty())
            return true;
        std::string root = opt.run_dir.lexically_normal().string();
        while (root.size() > 1 && root.back() == '/')
            root.pop_back();
        std::string candidate = path.lexically_normal().string();
        if (candidate.size() <= root.size() + 1 ||
            candidate.compare(0, root.size(), root) != 0 ||
            candidate[root.size()] != '/')
            return false;
        std::string suffix = candidate.substr(root.size() + 1);
        std::string prefix = root;
        size_t start = 0;
        while (start <= suffix.size()) {
            size_t slash = suffix.find('/', start);
            std::string part = suffix.substr(
                start, slash == std::string::npos ? std::string::npos : slash - start);
            if (!part.empty()) {
                prefix += "/" + part;
                struct stat st {};
                if (::lstat(prefix.c_str(), &st) == 0 && S_ISLNK(st.st_mode))
                    return false;
            }
            if (slash == std::string::npos)
                break;
            start = slash + 1;
        }
        struct stat root_st {};
        if (::lstat(root.c_str(), &root_st) == 0 && S_ISLNK(root_st.st_mode))
            return false;
        return true;
    };
    if (!inside_run_dir(opt.power_state_file) ||
        !inside_run_dir(opt.activity_file))
        fail("INVALID_ARGUMENT");
    if (opt.command == "run") {
        if (opt.config_dir.empty() || opt.db_data_dir.empty() || opt.log_dir.empty() ||
            opt.game_data_dir.empty() || opt.game_manifest.empty() ||
            opt.socket_path.empty() || opt.mariadbd.empty() || opt.authserver.empty() ||
            opt.world_server.empty() || opt.auth_port == 0 || opt.world_port == 0)
            fail("MISSING_ARGUMENT");
        if (opt.auth_port == opt.world_port)
            fail("INVALID_ARGUMENT");
    }
    return opt;
}

static void fsync_dir(const fs::path& dir)
{
    int fd = ::open(dir.c_str(), O_RDONLY | O_CLOEXEC | O_DIRECTORY);
    if (fd < 0)
        fail("FSYNC_FAILED");
    int rc = ::fsync(fd);
    ::close(fd);
    if (rc != 0)
        fail("FSYNC_FAILED");
}

static void require_regular_nofollow(const fs::path& path, bool executable = false)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0)
        fail("MISSING_FILE");
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
        fail("UNSAFE_PATH");
    if (executable && ::access(path.c_str(), X_OK) != 0)
        fail("NOT_EXECUTABLE");
}

static std::string read_file_nofollow(const fs::path& path, size_t limit = 8 * 1024 * 1024)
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
    std::string out;
    out.resize(static_cast<size_t>(st.st_size));
    size_t done = 0;
    while (done < out.size()) {
        ssize_t n = ::read(fd, out.data() + done, out.size() - done);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0) {
            ::close(fd);
            fail("READ_FAILED");
        }
        done += static_cast<size_t>(n);
    }
    ::close(fd);
    return out;
}

static void write_all(int fd, const std::string& data)
{
    size_t done = 0;
    while (done < data.size()) {
        ssize_t n = ::write(fd, data.data() + done, data.size() - done);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            fail("WRITE_FAILED");
        done += static_cast<size_t>(n);
    }
}

static void write_atomic_file(const fs::path& path, const std::string& data,
                              mode_t mode)
{
    struct stat existing {};
    if (::lstat(path.c_str(), &existing) == 0 && S_ISLNK(existing.st_mode))
        fail("UNSAFE_PATH");
    fs::path tmp = path;
    tmp += ".tmp." + std::to_string(::getpid());
    int fd = ::open(tmp.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW,
                    mode);
    if (fd < 0)
        fail("WRITE_FAILED");
    try {
        if (::fchmod(fd, mode) != 0)
            fail("WRITE_FAILED");
        write_all(fd, data);
        if (::fsync(fd) != 0)
            fail("FSYNC_FAILED");
        if (::close(fd) != 0) {
            fd = -1;
            fail("WRITE_FAILED");
        }
        fd = -1;
        if (::rename(tmp.c_str(), path.c_str()) != 0)
            fail("WRITE_FAILED");
        fsync_dir(path.parent_path());
    } catch (...) {
        if (fd >= 0)
            ::close(fd);
        ::unlink(tmp.c_str());
        throw;
    }
}


static void append_log(const fs::path& log_dir, const std::string& message)
{
    if (log_dir.empty() || message.find('\n') != std::string::npos)
        return;
    fs::path path = log_dir / "runtime.log";
    int fd = ::open(path.c_str(),
                    O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0)
        return;
    std::string line = message + "\n";
    ssize_t ignored = ::write(fd, line.data(), line.size());
    (void)ignored;
    ::close(fd);
}

enum class ProcIdentity { Matching, Gone, Reused, Unknown };

static ProcIdentity proc_identity(pid_t pid, const std::string& start_time)
{
    if (pid <= 0 || start_time.empty() || start_time == "0")
        return ProcIdentity::Reused;
    std::string path = "/proc/" + std::to_string(pid) + "/stat";
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) {
        if (errno == ENOENT || errno == ESRCH)
            return ProcIdentity::Gone;
        return ProcIdentity::Unknown;
    }
    std::string data;
    char buffer[4096];
    bool ok = true;
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0) {
            ok = false;
            break;
        }
        if (n == 0)
            break;
        if (data.size() + static_cast<size_t>(n) > 65536) {
            ok = false;
            break;
        }
        data.append(buffer, static_cast<size_t>(n));
    }
    ::close(fd);
    if (!ok)
        return ProcIdentity::Unknown;
    size_t end = data.rfind(')');
    if (end == std::string::npos || end + 2 >= data.size())
        return ProcIdentity::Unknown;
    std::istringstream stream(data.substr(end + 2));
    std::vector<std::string> fields;
    std::string token;
    while (stream >> token)
        fields.push_back(token);
    if (fields.empty() || fields.size() <= 19)
        return ProcIdentity::Unknown;
    if (fields[0] == "Z" || fields[0] == "X")
        return ProcIdentity::Gone;
    if (fields[19].empty())
        return ProcIdentity::Unknown;
    for (char c : fields[19]) {
        if (!std::isdigit(static_cast<unsigned char>(c)))
            return ProcIdentity::Unknown;
    }
    return fields[19] == start_time ? ProcIdentity::Matching
                                    : ProcIdentity::Reused;
}

static bool live_matching_owned(pid_t pid, const std::string& start)
{
    ProcIdentity identity = proc_identity(pid, start);
    if (identity == ProcIdentity::Gone || identity == ProcIdentity::Reused)
        return false;
    if (identity != ProcIdentity::Matching)
        fail("RECOVERY_ORPHAN_UNVERIFIED");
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

static std::optional<std::string> proc_start_time(pid_t pid)
{
    if (pid <= 0)
        return std::nullopt;
    std::string path = "/proc/" + std::to_string(pid) + "/stat";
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
        if (data.size() > 65536)
            break;
    }
    ::close(fd);
    size_t end = data.rfind(')');
    if (end == std::string::npos || end + 2 >= data.size())
        return std::nullopt;
    std::istringstream stream(data.substr(end + 2));
    std::vector<std::string> fields;
    std::string token;
    while (stream >> token)
        fields.push_back(token);
    if (fields.empty() || fields.size() <= 19)
        return std::nullopt;
    if (fields[0] == "Z")
        return std::nullopt;
    return fields[19];
}

static bool pid_matches(pid_t pid, const std::string& start_time)
{
    return proc_identity(pid, start_time) == ProcIdentity::Matching;
}

static bool wait_proc_gone(pid_t pid, const std::string& start_time, int timeout_seconds)
{
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(timeout_seconds);
    while (std::chrono::steady_clock::now() < deadline) {
        ProcIdentity state = proc_identity(pid, start_time);
        if (state == ProcIdentity::Gone || state == ProcIdentity::Reused)
            return true;
        usleep(100000);
    }
    ProcIdentity state = proc_identity(pid, start_time);
    return state == ProcIdentity::Gone || state == ProcIdentity::Reused;
}

static bool wait_child_exit(pid_t pid, int* status, int timeout_seconds)
{
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(timeout_seconds);
    for (;;) {
        int st = 0;
        pid_t rc = ::waitpid(pid, &st, WNOHANG);
        if (rc == pid) {
            if (status)
                *status = st;
            return true;
        }
        if (rc < 0 && errno != EINTR)
            return true;
        if (std::chrono::steady_clock::now() >= deadline)
            return false;
        usleep(100000);
    }
}

static bool wait_orphan_gone(pid_t pid, const std::string& start_time,
                             int timeout_seconds)
{
    auto deadline = std::chrono::steady_clock::now() +
                    std::chrono::seconds(timeout_seconds);
    while (std::chrono::steady_clock::now() < deadline) {
        ProcIdentity state = proc_identity(pid, start_time);
        if (state == ProcIdentity::Gone || state == ProcIdentity::Reused)
            return true;
        if (state == ProcIdentity::Unknown)
            fail("RECOVERY_ORPHAN_UNVERIFIED");
        usleep(100000);
    }
    ProcIdentity state = proc_identity(pid, start_time);
    if (state == ProcIdentity::Unknown)
        fail("RECOVERY_ORPHAN_UNVERIFIED");
    return state == ProcIdentity::Gone || state == ProcIdentity::Reused;
}

static void terminate_orphan(pid_t pid, const std::string& start_time,
                             int timeout_seconds, const std::string& role)
{
    SignalOutcome initial = signal_verified_process(pid, start_time, SIGTERM);
    if (initial == SignalOutcome::Gone)
        return;
    if (wait_orphan_gone(pid, start_time, timeout_seconds))
        return;
    if (role == "db")
        fail("RECOVERY_ORPHAN_ALIVE");
    SignalOutcome escalated = signal_verified_process(pid, start_time, SIGKILL);
    if (escalated == SignalOutcome::Gone)
        return;
    if (!wait_orphan_gone(pid, start_time, 5))
        fail("RECOVERY_ORPHAN_ALIVE");
}

static bool runtime_manual_stop_present(const fs::path& state_dir)
{
    if (state_dir.empty())
        return false;
    struct stat dir_st {};
    if (::lstat(state_dir.c_str(), &dir_st) != 0) {
        if (errno == ENOENT)
            return false;
        fail("STATE_READ_FAILED");
    }
    if (S_ISLNK(dir_st.st_mode) || !S_ISDIR(dir_st.st_mode) ||
        dir_st.st_uid != ::geteuid() || (dir_st.st_mode & 077) != 0)
        fail("STATE_UNSAFE");
    fs::path path = state_dir / "manual-stop";
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0) {
        if (errno == ENOENT)
            return false;
        fail("STATE_READ_FAILED");
    }
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) ||
        st.st_uid != ::geteuid() || st.st_size < 0 || st.st_size > 256)
        fail("STATE_UNSAFE");
    int fd = ::open(path.c_str(),
                    O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0)
        fail("STATE_UNSAFE");
    struct stat file_st {};
    if (::fstat(fd, &file_st) != 0 || !S_ISREG(file_st.st_mode) ||
        file_st.st_uid != ::geteuid() || file_st.st_size < 0 ||
        file_st.st_size > 256) {
        ::close(fd);
        fail("STATE_UNSAFE");
    }
    std::string text;
    char buffer[64];
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0) {
            ::close(fd);
            fail("STATE_UNSAFE");
        }
        if (n == 0)
            break;
        text.append(buffer, static_cast<size_t>(n));
        if (text.size() > 256) {
            ::close(fd);
            fail("STATE_UNSAFE");
        }
    }
    ::close(fd);
    if (text.find("format=loa-manual-stop/v1") == std::string::npos ||
        text.find("stop=manual") == std::string::npos)
        fail("STATE_UNSAFE");
    return true;
}

static void remove_runtime_file(const fs::path& path)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0) {
        if (errno == ENOENT)
            return;
        fail("CLEANUP_FAILED");
    }
    if (S_ISLNK(st.st_mode) || S_ISDIR(st.st_mode))
        fail("UNSAFE_PATH");
    if (::unlink(path.c_str()) != 0 && errno != ENOENT)
        fail("CLEANUP_FAILED");
}

static std::map<std::string, std::string> parse_key_values(const std::string& text)
{
    std::map<std::string, std::string> values;
    std::istringstream stream(text);
    std::string line;
    while (std::getline(stream, line)) {
        std::string item = trim(line);
        if (item.empty() || item[0] == '#' || item[0] == '[')
            continue;
        size_t eq = item.find('=');
        if (eq == std::string::npos) {
            values[item] = "";
            continue;
        }
        std::string key = trim(item.substr(0, eq));
        std::string value = trim(item.substr(eq + 1));
        if (value.size() >= 2 && value.front() == '"' && value.back() == '"')
            value = value.substr(1, value.size() - 2);
        values[key] = value;
    }
    return values;
}

static void verify_game_data(const Options& opt)
{
    try {
        companion_game_data::verify_game_data_dir(opt.game_manifest, opt.game_data_dir,
                                                  true, true, true);
    } catch (const companion_game_data::Error& error) {
        fail(error.code);
    }
}

static void load_configs(const Options& opt)
{
    require_regular_nofollow(opt.mariadbd, true);
    require_regular_nofollow(opt.authserver, true);
    require_regular_nofollow(opt.world_server, true);

    for (const char* name : {"mariadb.cnf", "authserver.conf", "worldserver.conf",
                             "playerbots.conf", "db-credentials"}) {
        fs::path path = opt.config_dir / name;
        require_regular_nofollow(path);
        struct stat st {};
        if (::stat(path.c_str(), &st) != 0 || (st.st_mode & 077) != 0)
            fail("CONFIG_PERMISSIONS");
    }

    auto mariadb = parse_key_values(read_file_nofollow(opt.config_dir / "mariadb.cnf"));
    if (!mariadb.count("skip-networking") || mariadb["bind-address"] != "127.0.0.1" ||
        mariadb["socket"] != opt.socket_path.string() ||
        mariadb["datadir"] != opt.db_data_dir.string())
        fail("CONFIG_INVALID");

    auto auth = parse_key_values(read_file_nofollow(opt.config_dir / "authserver.conf"));
    if (auth["BindIP"] != listen_address ||
        auth["RealmServerPort"] != std::to_string(opt.auth_port) ||
        auth["PidFile"] != (opt.run_dir / "authserver.pid").string() ||
        auth["LogsDir"] != opt.log_dir.string())
        fail("CONFIG_INVALID");

    auto world = parse_key_values(read_file_nofollow(opt.config_dir / "worldserver.conf"));
    if (world["BindIP"] != listen_address ||
        world["WorldServerPort"] != std::to_string(opt.world_port) ||
        world["PidFile"] != (opt.run_dir / "worldserver.pid").string() ||
        world["LogsDir"] != opt.log_dir.string() || world["Ra.Enable"] != "0" ||
        world["SOAP.Enabled"] != "0" || world["SOAP.IP"] != "127.0.0.1")
        fail("CONFIG_INVALID");

    fs::path marker_path = opt.db_data_dir / ".loa-init-complete";
    struct stat marker_stat {};
    if (::lstat(marker_path.c_str(), &marker_stat) != 0 ||
        !S_ISREG(marker_stat.st_mode))
        fail("DB_INIT_MARKER_INVALID");
    if (S_ISLNK(marker_stat.st_mode))
        fail("UNSAFE_PATH");
    std::string marker = read_file_nofollow(marker_path);
    if (marker.find("format=loa-db-init/v1") == std::string::npos ||
        marker.find("engine_version=11.8.10-MariaDB") == std::string::npos)
        fail("DB_INIT_MARKER_INVALID");
}

static bool unix_socket_ready(const fs::path& path)
{
    int fd = ::socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0)
        return false;
    sockaddr_un addr {};
    addr.sun_family = AF_UNIX;
    std::string text = path.string();
    if (text.size() + 1 > sizeof(addr.sun_path)) {
        ::close(fd);
        return false;
    }
    std::memcpy(addr.sun_path, text.c_str(), text.size() + 1);
    bool ok = ::connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0;
    ::close(fd);
    return ok;
}

static bool tcp_ready(int port)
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
        pollfd pfd {fd, POLLOUT, 0};
        if (::poll(&pfd, 1, 200) > 0) {
            int err = 0;
            socklen_t len = sizeof(err);
            if (::getsockopt(fd, SOL_SOCKET, SO_ERROR, &err, &len) == 0 && err == 0)
                ok = true;
        }
    }
    ::close(fd);
    return ok;
}

static bool tcp_port_free(int port)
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
    bool ok = ::bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0 ||
              errno == EADDRNOTAVAIL;
    ::close(fd);
    return ok;
}

static bool pid_file_matches(const fs::path& path, pid_t expected)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode) ||
        S_ISLNK(st.st_mode))
        return false;
    try {
        std::string text = trim(read_file_nofollow(path, 1024));
        if (text.empty())
            return false;
        size_t used = 0;
        long value = std::stol(text, &used);
        return used == text.size() && value == static_cast<long>(expected);
    } catch (...) {
        return false;
    }
}

struct Child {
    Child(std::string n, fs::path b, std::vector<std::string> a, fs::path d,
          fs::path l)
        : name(std::move(n)), binary(std::move(b)), args(std::move(a)),
          cwd(std::move(d)), log_path(std::move(l)) {}
    std::string name;
    fs::path binary;
    std::vector<std::string> args;
    fs::path cwd;
    fs::path log_path;
    pid_t pid = 0;
    std::string start_time;
    bool started = false;
    int exit_status = -1;
    int proof_fd = -1;
    uint32_t listener_role = static_cast<uint32_t>(loa_listener::RoleNone);
    uint16_t listener_port = 0;
    std::string listener_generation;
    bool listener_registered = false;
    loa_listener::SocketIdentity listener_identity;
};

static std::string upper_role(loa_listener::Role role)
{
    return role == loa_listener::RoleAuth ? "AUTH" : "WORLD";
}

static void close_child_proof_fd(Child& child)
{
    if (child.proof_fd >= 0) {
        ::close(child.proof_fd);
        child.proof_fd = -1;
    }
    child.listener_registered = false;
}

static int create_supervised_listener(uint16_t port, std::string& error)
{
    int fd = ::socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, IPPROTO_TCP);
    if (fd < 0) {
        error = "LISTENER_SOCKET_FAILED";
        return -1;
    }
    int one = 1;
    if (::setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one)) != 0) {
        ::close(fd);
        error = "LISTENER_OPTION_FAILED";
        return -1;
    }
    sockaddr_in addr {};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(port);
    addr.sin_addr = listen_in_addr;
    if (::bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
        error = errno == EADDRNOTAVAIL ? "LISTENER_ADDRESS_MISSING" :
                                         "LISTENER_BIND_FAILED";
        ::close(fd);
        return -1;
    }
    if (::listen(fd, 128) != 0) {
        ::close(fd);
        error = "LISTENER_LISTEN_FAILED";
        return -1;
    }
    if (!loa_listener::ValidateListenerFd(fd, listen_address, port, nullptr, error)) {
        ::close(fd);
        return -1;
    }
    return fd;
}

static bool listener_child_exited(Child& child, int wait_ms = 0)
{
    if (child.pid <= 0)
        return true;
    auto deadline = std::chrono::steady_clock::now() +
                    std::chrono::milliseconds(wait_ms);
    for (;;) {
        int status = 0;
        pid_t rc = ::waitpid(child.pid, &status, WNOHANG);
        if (rc == child.pid) {
            child.started = false;
            child.exit_status = status;
            return true;
        }
        if (rc < 0 && errno == ECHILD) {
            child.started = false;
            return true;
        }
        if (!pid_matches(child.pid, child.start_time)) {
            // Its first thread has ended. The status is ready only when the
            // last one has, which takes the world server a moment.
            status = -1;
            wait_child_exit(child.pid, &status, 5);
            child.exit_status = status;
            child.started = false;
            return true;
        }
        if (std::chrono::steady_clock::now() >= deadline)
            return false;
        usleep(10000);
    }
}

static void receive_initial_proof(Child& child, int channel_fd,
                                  loa_listener::Role role, uint16_t port,
                                  std::string const& generation,
                                  std::string const& challenge,
                                  loa_listener::SocketIdentity const& expected_identity)
{
    std::string error;
    loa_listener::Frame proof {};
    int received_fd = -1;
    loa_listener::PeerCred peer;
    bool received = loa_listener::RecvFrame(
        channel_fd, proof, received_fd, peer, true,
        loa_listener::kHandshakeTimeoutMs, error);
    if (!received) {
        if (listener_child_exited(child, 300))
            fail(child.name == "auth" ? "AUTH_EXITED" : "WORLD_EXITED");
        fail(upper_role(role) + "_LISTENER_INVALID");
    }
    auto close_received = [&]() {
        if (received_fd >= 0) {
            ::close(received_fd);
            received_fd = -1;
        }
    };
    if (listener_child_exited(child)) {
        close_received();
        fail(child.name == "auth" ? "AUTH_EXITED" : "WORLD_EXITED");
    }
    if (!loa_listener::ValidateFrameHeader(proof, error) ||
        proof.type != loa_listener::MsgProof ||
        proof.role != static_cast<uint32_t>(role) || proof.port != port ||
        loa_listener::FrameGeneration(proof) != generation ||
        loa_listener::FrameNonce(proof) != challenge ||
        !peer.valid || peer.pid != child.pid || peer.uid != ::getuid() ||
        peer.gid != ::getgid() || !pid_matches(child.pid, child.start_time)) {
        close_received();
        fail(upper_role(role) + "_LISTENER_INVALID");
    }
    loa_listener::SocketIdentity actual_identity;
    if (!loa_listener::ValidateListenerFd(received_fd, listen_address, port,
                                         &actual_identity, error) ||
        !loa_listener::SameIdentity(actual_identity, expected_identity)) {
        close_received();
        fail(upper_role(role) + "_LISTENER_INVALID");
    }
    close_received();
}

static bool install_child_listener_seccomp()
{
#if defined(__aarch64__)
    constexpr uint32_t native_arch = AUDIT_ARCH_AARCH64;
#elif defined(__x86_64__)
    constexpr uint32_t native_arch = AUDIT_ARCH_X86_64;
#else
#error "unsupported seccomp architecture"
#endif
    sock_filter filter[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 static_cast<uint32_t>(offsetof(seccomp_data, arch))),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, native_arch, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | (EPERM & SECCOMP_RET_DATA)),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 static_cast<uint32_t>(offsetof(seccomp_data, nr))),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_bind, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | (EPERM & SECCOMP_RET_DATA)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_listen, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | (EPERM & SECCOMP_RET_DATA)),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    sock_fprog program {};
    program.len = static_cast<unsigned short>(sizeof(filter) / sizeof(filter[0]));
    program.filter = filter;
    if (::prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0)
        return false;
    return ::prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &program, 0, 0) == 0;
}

static pid_t spawn_child(Child& child, loa_listener::Role role = loa_listener::RoleNone,
                         uint16_t role_port = 0,
                         const std::function<void()>& loading = {},
                         int lease_fd = -1)
{
    int supervisor_listener = -1;
    int channel[2] = {-1, -1};
    std::string generation;
    std::string challenge;
    loa_listener::SocketIdentity expected_identity;
    if (role != loa_listener::RoleNone) {
        std::string error;
        supervisor_listener = create_supervised_listener(role_port, error);
        if (supervisor_listener < 0)
            fail(loa_listener_errors::failure_code(upper_role(role), error));
        if (!loa_listener::ValidateListenerFd(supervisor_listener, listen_address,
                                             role_port, &expected_identity, error)) {
            ::close(supervisor_listener);
            fail(upper_role(role) + "_LISTENER_INVALID");
        }
        if (!loa_listener::RandomHex(generation) ||
            !loa_listener::RandomHex(challenge)) {
            ::close(supervisor_listener);
            fail("LISTENER_RANDOM_FAILED");
        }
        if (::socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, channel) != 0) {
            ::close(supervisor_listener);
            fail("LISTENER_CHANNEL_FAILED");
        }
        if (!loa_listener::EnablePassCred(channel[0]) ||
            !loa_listener::EnablePassCred(channel[1])) {
            ::close(channel[0]);
            ::close(channel[1]);
            ::close(supervisor_listener);
            fail("LISTENER_CHANNEL_FAILED");
        }
    }

    pid_t pid = ::fork();
    if (pid < 0) {
        if (channel[0] >= 0) ::close(channel[0]);
        if (channel[1] >= 0) ::close(channel[1]);
        if (supervisor_listener >= 0) ::close(supervisor_listener);
        fail("SPAWN_FAILED");
    }
    if (pid == 0) {
        if (channel[0] >= 0)
            ::close(channel[0]);
        if (supervisor_listener >= 0)
            ::close(supervisor_listener);
        if (role != loa_listener::RoleNone) {
            if (::fcntl(channel[1], F_SETFD, 0) != 0)
                ::_exit(126);
            std::string fd_text = std::to_string(channel[1]);
            std::string port_text = std::to_string(role_port);
            if (::setenv(loa_listener::kSupervisedEnv, "1", 1) != 0 ||
                ::setenv(loa_listener::kProofFdEnv, fd_text.c_str(), 1) != 0 ||
                ::setenv(loa_listener::kRoleEnv, loa_listener::RoleName(role), 1) != 0 ||
                ::setenv(loa_listener::kGenerationEnv, generation.c_str(), 1) != 0 ||
                ::setenv(loa_listener::kChallengeEnv, challenge.c_str(), 1) != 0 ||
                ::setenv(loa_listener::kPortEnv, port_text.c_str(), 1) != 0)
                ::_exit(126);
        }
        ::setsid();
        if (lease_fd >= 0 && ::fcntl(lease_fd, F_SETFD, 0) != 0)
            ::_exit(126);
        ::prctl(PR_SET_PDEATHSIG, SIGTERM);
        if (::getppid() == 1)
            ::_exit(127);
        ::umask(077);
        int in = ::open("/dev/null", O_RDONLY);
        int out = ::open(child.log_path.c_str(),
                        O_WRONLY | O_CREAT | O_APPEND | O_NOFOLLOW, 0600);
        if (in < 0 || out < 0)
            ::_exit(126);
        if (::dup2(in, STDIN_FILENO) < 0 || ::dup2(out, STDOUT_FILENO) < 0 ||
            ::dup2(out, STDERR_FILENO) < 0)
            ::_exit(126);
        ::close(in);
        ::close(out);
        if (::chdir(child.cwd.c_str()) != 0)
            ::_exit(126);
        if (role != loa_listener::RoleNone && !install_child_listener_seccomp())
            ::_exit(126);
        std::vector<char*> argv;
        argv.push_back(const_cast<char*>(child.binary.c_str()));
        for (const auto& arg : child.args)
            argv.push_back(const_cast<char*>(arg.c_str()));
        argv.push_back(nullptr);
        ::execv(child.binary.c_str(), argv.data());
        ::_exit(127);
    }
    child.pid = pid;
    child.exit_status = -1;
    auto start = proc_start_time(pid);
    if (!start) {
        if (channel[0] >= 0) ::close(channel[0]);
        if (supervisor_listener >= 0) ::close(supervisor_listener);
        fail("SPAWN_FAILED");
    }
    child.start_time = *start;
    child.started = true;

    if (role != loa_listener::RoleNone) {
        ::close(channel[1]);
        channel[1] = -1;
        std::string error;
        loa_listener::Frame adopt {};
        loa_listener::FillFrame(adopt, loa_listener::MsgAdopt, role, role_port,
                                generation, challenge);
        if (!loa_listener::SendFrame(channel[0], adopt, supervisor_listener,
                                     loa_listener::kHandshakeTimeoutMs, error)) {
            ::close(channel[0]);
            ::close(supervisor_listener);
            if (listener_child_exited(child, 300))
                fail(child.name == "auth" ? "AUTH_EXITED" : "WORLD_EXITED");
            fail(upper_role(role) + "_LISTENER_INVALID");
        }
        try {
            // World adopts only after loading its game data. Do not treat
            // that work as IPC time. Keep the original protocol timeout and
            // proof requirements. Remain responsive to STOP and child exit.
            // How long that may take is decided by loading(), which throws.
            if (role == loa_listener::RoleWorld && loading) {
                for (;;) {
                    if (g_stop) fail("STOP_REQUESTED");
                    if (listener_child_exited(child)) fail("WORLD_EXITED");
                    loading();
                    pollfd pfd{channel[0], POLLIN, 0};
                    int n = ::poll(&pfd, 1, 150);
                    if (n == 0 || (n < 0 && errno == EINTR)) continue;
                    if (n < 0) fail("WORLD_LISTENER_INVALID");
                    break;
                }
            }
            receive_initial_proof(child, channel[0], role, role_port, generation,
                                  challenge, expected_identity);
        } catch (...) {
            ::close(channel[0]);
            ::close(supervisor_listener);
            throw;
        }
        ::close(supervisor_listener);
        supervisor_listener = -1;
        child.proof_fd = channel[0];
        child.listener_role = static_cast<uint32_t>(role);
        child.listener_port = role_port;
        child.listener_generation = generation;
        child.listener_identity = expected_identity;
        child.listener_registered = true;
    }
    return pid;
}

static bool verify_child_listener(Child& child, bool report_error)
{
    (void)report_error;
    if (!child.listener_registered || child.proof_fd < 0 || child.pid <= 0 ||
        !child.started || !pid_matches(child.pid, child.start_time))
        return false;
    loa_listener::Role role = static_cast<loa_listener::Role>(child.listener_role);
    std::string nonce;
    if (!loa_listener::RandomHex(nonce))
        return false;
    std::string error;
    loa_listener::Frame request {};
    loa_listener::FillFrame(request, loa_listener::MsgVerify, role,
                            child.listener_port, child.listener_generation, nonce);
    if (!loa_listener::SendFrame(child.proof_fd, request, -1,
                                 loa_listener::kVerifyTimeoutMs, error))
        return false;
    loa_listener::Frame proof {};
    int received_fd = -1;
    loa_listener::PeerCred peer;
    bool received = loa_listener::RecvFrame(
        child.proof_fd, proof, received_fd, peer, true,
        loa_listener::kVerifyTimeoutMs, error);
    auto close_received = [&]() {
        if (received_fd >= 0) {
            ::close(received_fd);
            received_fd = -1;
        }
    };
    if (!received) {
        close_received();
        return false;
    }
    if (!pid_matches(child.pid, child.start_time) ||
        !loa_listener::ValidateFrameHeader(proof, error) ||
        proof.type != loa_listener::MsgProof ||
        proof.role != child.listener_role || proof.port != child.listener_port ||
        loa_listener::FrameGeneration(proof) != child.listener_generation ||
        loa_listener::FrameNonce(proof) != nonce ||
        !peer.valid || peer.pid != child.pid || peer.uid != ::getuid() ||
        peer.gid != ::getgid()) {
        close_received();
        return false;
    }
    loa_listener::SocketIdentity identity;
    if (!loa_listener::ValidateListenerFd(received_fd, listen_address,
                                          child.listener_port, &identity, error) ||
        !loa_listener::SameIdentity(identity, child.listener_identity)) {
        close_received();
        return false;
    }
    close_received();
    return true;
}

static bool secure_token_equal(std::string const& left, std::string const& right)
{
    if (left.size() != right.size())
        return false;
    unsigned char diff = 0;
    for (size_t i = 0; i < left.size(); ++i)
        diff |= static_cast<unsigned char>(left[i] ^ right[i]);
    return diff == 0;
}

static int create_verify_listener(const fs::path& path, std::string& error)
{
    std::string text = path.string();
    if (text.empty() || text.size() >= sizeof(sockaddr_un::sun_path)) {
        error = "VERIFY_SOCKET_PATH";
        return -1;
    }
    int fd = ::socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        error = "VERIFY_SOCKET_FAILED";
        return -1;
    }
    sockaddr_un addr {};
    addr.sun_family = AF_UNIX;
    std::memcpy(addr.sun_path, text.c_str(), text.size() + 1);
    if (::bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
        ::close(fd);
        error = "VERIFY_SOCKET_BIND";
        return -1;
    }
    if (::chmod(text.c_str(), 0600) != 0 || ::listen(fd, 4) != 0) {
        ::close(fd);
        error = "VERIFY_SOCKET_LISTEN";
        return -1;
    }
    return fd;
}

static bool poll_for_io(int fd, short events, int timeout_ms)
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

static void send_verify_response(int fd, std::string const& line)
{
    size_t sent = 0;
    while (sent < line.size()) {
        if (!poll_for_io(fd, POLLOUT, 1000))
            return;
        ssize_t n = ::send(fd, line.data() + sent, line.size() - sent, MSG_NOSIGNAL);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            return;
        sent += static_cast<size_t>(n);
    }
}

static int parse_verify_port(const std::string& text)
{
    if (text.empty() || text.size() > 5)
        return 0;
    int value = 0;
    for (char c : text) {
        if (c < '0' || c > '9')
            return 0;
        value = value * 10 + (c - '0');
    }
    if (value < 1 || value > 65535)
        return 0;
    return value;
}

static void handle_verify_client(int client_fd, std::string const& token,
                                 Child& auth, Child& world,
                                 std::string& fatal_code)
{
    struct ucred peer {};
    socklen_t peer_len = sizeof(peer);
    if (::getsockopt(client_fd, SOL_SOCKET, SO_PEERCRED, &peer, &peer_len) != 0 ||
        peer_len != sizeof(peer) || peer.uid != ::getuid() ||
        peer.gid != ::getgid()) {
        send_verify_response(client_fd, "ERR UNAUTHORIZED\n");
        return;
    }
    std::string request;
    char buffer[128];
    bool complete = false;
    while (!complete && request.size() <= 256) {
        if (!poll_for_io(client_fd, POLLIN, 1000))
            break;
        ssize_t n = ::recv(client_fd, buffer, sizeof(buffer), 0);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            break;
        request.append(buffer, static_cast<size_t>(n));
        size_t newline = request.find('\n');
        if (newline != std::string::npos) {
            if (newline + 1 != request.size()) {
                send_verify_response(client_fd, "ERR BAD_REQUEST\n");
                return;
            }
            request.resize(newline);
            complete = true;
        }
    }
    if (!complete) {
        send_verify_response(client_fd, "ERR BAD_REQUEST\n");
        return;
    }
    std::istringstream parser(request);
    std::vector<std::string> fields;
    std::string field;
    while (parser >> field)
        fields.push_back(field);
    // Whoever asks names the address if it is not this device.
    std::string address = loa_listener::kLoopbackAddress;
    if (fields.size() == 7) {
        address = fields[6];
        fields.pop_back();
    }
    if (fields.size() != 6 || fields[0] != "VERIFY" ||
        !loa_listener::IsHex32Text(fields[1]) ||
        !loa_listener::IsHex32Text(fields[2]) ||
        !loa_listener::IsHex32Text(fields[3]) ||
        parse_verify_port(fields[4]) == 0 ||
        parse_verify_port(fields[5]) == 0) {
        send_verify_response(client_fd, "ERR BAD_REQUEST\n");
        return;
    }
    if (!secure_token_equal(fields[1], token)) {
        send_verify_response(client_fd, "ERR UNAUTHORIZED\n");
        return;
    }
    int requested_auth_port = parse_verify_port(fields[4]);
    int requested_world_port = parse_verify_port(fields[5]);
    auto revoke = [&](Child& child) {
        std::string code = child.name == "auth" ? "AUTH_LISTENER_REVOKED"
                                                 : "WORLD_LISTENER_REVOKED";
        close_child_proof_fd(child);
        fatal_code = code;
        send_verify_response(client_fd, "ERR " + code + "\n");
    };
    if (!auth.listener_registered || !world.listener_registered) {
        revoke(!auth.listener_registered ? auth : world);
        return;
    }
    if (fields[2] != auth.listener_generation ||
        fields[3] != world.listener_generation) {
        send_verify_response(client_fd, "ERR STALE_GENERATION\n");
        return;
    }
    if (auth.listener_role != static_cast<uint32_t>(loa_listener::RoleAuth) ||
        world.listener_role != static_cast<uint32_t>(loa_listener::RoleWorld) ||
        auth.listener_port != requested_auth_port ||
        world.listener_port != requested_world_port ||
        address != listen_address) {
        send_verify_response(client_fd, "ERR LISTENER_IDENTITY_MISMATCH\n");
        return;
    }
    if (!verify_child_listener(auth, false)) {
        revoke(auth);
        return;
    }
    if (!verify_child_listener(world, false)) {
        revoke(world);
        return;
    }
    send_verify_response(client_fd, "OK " + fields[2] + " " + fields[3] + " " +
                         std::to_string(auth.listener_port) + " " +
                         std::to_string(world.listener_port) +
                         (address == loa_listener::kLoopbackAddress ?
                              "" : " " + address) + "\n");
}

static bool valid_start_token(const std::string& text);

static void stop_child(Child& child, int timeout_seconds)
{
    if (!child.started || child.pid <= 0) {
        close_child_proof_fd(child);
        return;
    }
    if (!valid_start_token(child.start_time))
        fail("RECOVERY_NOT_SAFE");
    int status = 0;
    pid_t probe = ::waitpid(child.pid, &status, WNOHANG);
    if (probe == child.pid) {
        child.started = false;
        close_child_proof_fd(child);
        return;
    }
    if (live_matching_owned(child.pid, child.start_time)) {
        SignalOutcome sent = signal_verified_process(
            child.pid, child.start_time, SIGTERM);
        if (sent == SignalOutcome::Signalled &&
            !wait_child_exit(child.pid, &status, timeout_seconds)) {
            if (child.name == "db")
                fail("RECOVERY_ORPHAN_ALIVE");
            if (live_matching_owned(child.pid, child.start_time)) {
                SignalOutcome escalated = signal_verified_process(
                    child.pid, child.start_time, SIGKILL);
                if (escalated == SignalOutcome::Signalled &&
                    !wait_child_exit(child.pid, &status, 5) &&
                    live_matching_owned(child.pid, child.start_time))
                    fail("RECOVERY_ORPHAN_ALIVE");
            } else {
                wait_child_exit(child.pid, &status, 5);
            }
        } else if (sent == SignalOutcome::Gone) {
            wait_child_exit(child.pid, &status, 5);
        }
    } else {
        ::waitpid(child.pid, &status, WNOHANG);
    }
    child.started = false;
    close_child_proof_fd(child);
}

static bool unix_socket_ready(const fs::path& path);

static void cleanup_runtime_paths(const Options& opt, int held_lease_fd = -1)
{
    std::string scan_detail;
    loa_process_guard::ScanState scan =
        loa_process_guard::scan_binary_processes(opt.mariadbd, 0,
                                                 opt.native_lib_dir,
                                                 &scan_detail);
    if (scan == loa_process_guard::ScanState::Present)
        fail("RECOVERY_DB_IN_USE", scan_detail);
    if (scan == loa_process_guard::ScanState::Unverified)
        fail("SOCKET_STATE_AMBIGUOUS", scan_detail);
    if (!opt.socket_path.empty()) {
        std::string socket_detail;
        std::string code = loa_socket_guard::remove_stale_socket(
            opt.socket_path, opt.run_dir, nullptr, held_lease_fd,
            scan == loa_process_guard::ScanState::Absent, &socket_detail);
        if (!code.empty())
            fail(code, socket_detail);
    }
    remove_runtime_file(opt.run_dir / "mariadb.pid");
    remove_runtime_file(opt.run_dir / "authserver.pid");
    remove_runtime_file(opt.run_dir / "worldserver.pid");
}

static std::map<std::string, std::string> load_state(const fs::path& state_path)
{
    struct stat st {};
    if (::lstat(state_path.c_str(), &st) != 0) {
        if (errno == ENOENT)
            return {};
        fail("STATE_READ_FAILED");
    }
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
        fail("UNSAFE_PATH");
    auto values = parse_key_values(read_file_nofollow(state_path, 1024 * 1024));
    if (values["format"] != "loa-runtime-state/v1")
        fail("STATE_CORRUPT");
    return values;
}

static int64_t state_monotonic_ms()
{
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

static int64_t state_wall_ms()
{
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::system_clock::now().time_since_epoch()).count();
}

static void save_state(const Options& opt, const std::map<std::string, std::string>& values)
{
    std::ostringstream out;
    out << "format=loa-runtime-state/v1\n";
    for (const char* key : {"state", "supervisor_pid", "supervisor_start",
                            "db_pid", "db_start", "db_state",
                            "auth_pid", "auth_start", "auth_state",
                            "world_pid", "world_start", "world_state",
                            "last_error", "restart_count", "stop_reason",
                            "restart_blocked", "power_state", "plugged",
                            "battery_level", "power_save", "idle_ms",
                            "idle_timeout_ms", "policy_pending",
                            "policy_pending_ms", "auth_listener_state",
                            "world_listener_state", "auth_listener_generation",
                            "world_listener_generation", "listener_verify_token",
                            "boot_id", "world_step", "world_steps",
                            "memory_mb", "last_detail", "heartbeat_ms",
                            "state_updated_ms"}) {
        auto it = values.find(key);
        if (it != values.end())
            out << key << "=" << it->second << "\n";
    }
    if (!values.count("heartbeat_ms"))
        out << "heartbeat_ms=" << state_monotonic_ms() << "\n";
    if (!values.count("state_updated_ms"))
        out << "state_updated_ms=" << state_wall_ms() << "\n";
    write_atomic_file(opt.run_dir / "runtime.state", out.str(), 0600);
}

// Must follow the first save_state: a marker without a runtime.state means the
// state was lost, and companion_backend then refuses to start.
static void record_runtime_started(const Options& opt,
                                   const std::string& boot_id)
{
    struct stat st {};
    if (opt.state_dir.empty() ||
        ::lstat(opt.state_dir.c_str(), &st) != 0 || !S_ISDIR(st.st_mode))
        return;
    std::string text = "format=loa-runtime-started/v1\n";
    if (!boot_id.empty())
        text += "boot_id=" + boot_id + "\n";
    try {
        write_atomic_file(opt.state_dir / "runtime-started", text, 0600);
    } catch (const Failure& failure) {
        append_log(opt.log_dir, "start marker not saved " + failure.code);
    }
}

static std::string state_value(const std::map<std::string, std::string>& values,
                               const std::string& key, const std::string& fallback = "")
{
    auto it = values.find(key);
    return it == values.end() ? fallback : it->second;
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

enum class RecoveryBootRelation { Current, Previous, Legacy };

// Called with the runtime lock held. A child of an earlier supervisor keeps
// that lock until it executes its binary, so none can be in between, and one
// that did execute it is found by the scan.
static void verify_runtime_spawning_absence(const Options& opt,
                                            const std::string& role,
                                            RecoveryBootRelation boot)
{
    if (boot == RecoveryBootRelation::Legacy)
        fail("RECOVERY_NOT_SAFE");
    if (role != "db" && role != "auth" && role != "world")
        fail("RECOVERY_NOT_SAFE");
    std::string scan_detail;
    loa_process_guard::ScanState scan =
        loa_process_guard::scan_binary_processes(role_binary(opt, role), 0,
                                                 opt.native_lib_dir,
                                                 &scan_detail);
    if (role == "db") {
        if (scan == loa_process_guard::ScanState::Present)
            fail("RECOVERY_DB_IN_USE", scan_detail);
        if (scan == loa_process_guard::ScanState::Unverified)
            fail("SOCKET_STATE_AMBIGUOUS", scan_detail);
        std::string socket_detail;
        std::string code = loa_socket_guard::probe_stale_socket(
            opt.socket_path, opt.run_dir, -1,
            scan == loa_process_guard::ScanState::Absent, &socket_detail);
        if (!code.empty())
            fail(code, socket_detail);
        return;
    }
    if (role == "auth") {
        if (!tcp_port_free(opt.auth_port))
            fail("AUTH_PORT_IN_USE");
        if (scan == loa_process_guard::ScanState::Present)
            fail("RECOVERY_ORPHAN_ALIVE");
        if (scan == loa_process_guard::ScanState::Unverified)
            fail("RECOVERY_ORPHAN_UNVERIFIED");
        return;
    }
    if (!tcp_port_free(opt.world_port))
        fail("WORLD_PORT_IN_USE");
    if (scan == loa_process_guard::ScanState::Present)
        fail("RECOVERY_ORPHAN_ALIVE");
    if (scan == loa_process_guard::ScanState::Unverified)
        fail("RECOVERY_ORPHAN_UNVERIFIED");
}

static void recover_stale_state(const Options& opt,
                                const std::map<std::string, std::string>& state,
                                int timeout_seconds,
                                bool pending,
                                RecoveryBootRelation boot)
{
    struct Target {
        std::string role;
        pid_t pid = 0;
        std::string start;
    };
    std::vector<Target> targets;
    std::set<pid_t> seen_pids;
    for (const char* key : {"world", "auth", "db"}) {
        std::string role = key;
        std::string role_state = state_value(state, role + "_state", "stopped");
        std::string pid_text = state_value(state, role + "_pid");
        std::string start = state_value(state, role + "_start");
        if (pid_text.empty() && start.empty()) {
            if (role_state.empty() || role_state == "stopped")
                continue;
            if (role_state == "spawning" && pending) {
                verify_runtime_spawning_absence(opt, role, boot);
                continue;
            }
            fail("RECOVERY_ORPHAN_UNVERIFIED");
        }
        if (pid_text.empty() || start.empty() ||
            !valid_start_token(start))
            fail("RECOVERY_ORPHAN_UNVERIFIED");
        pid_t pid = parse_pid(pid_text);
        if (pid <= 0 || pid == ::getpid() || pid == ::getppid())
            fail("RECOVERY_NOT_SAFE");
        if (!seen_pids.insert(pid).second)
            fail("RECOVERY_NOT_SAFE");
        if (boot == RecoveryBootRelation::Previous)
            continue;
        bool matching = live_matching_owned(pid, start);
        if (!matching)
            continue;
        if (boot == RecoveryBootRelation::Legacy)
            fail("RECOVERY_BOOT_UNVERIFIED");
        bool unverified = false;
        bool executable_matches = loa_process_guard::pid_matches_binary(
            pid, role_binary(opt, role), unverified, opt.native_lib_dir);
        if (unverified || !executable_matches)
            fail("RECOVERY_ORPHAN_UNVERIFIED");
        targets.push_back(Target{role, pid, start});
    }
    for (const Target& target : targets) {
        append_log(opt.log_dir, "stopping stale " + target.role);
        terminate_orphan(target.pid, target.start, timeout_seconds,
                         target.role);
        ProcIdentity after = proc_identity(target.pid, target.start);
        if (after == ProcIdentity::Matching)
            fail("RECOVERY_ORPHAN_ALIVE");
        if (after == ProcIdentity::Unknown)
            fail("RECOVERY_ORPHAN_UNVERIFIED");
    }
}

struct LogCursor {
    fs::path path;
    uint64_t offset = 0;
    std::string buffer;
    struct stat start {};
};

static void init_log_cursor(LogCursor& cursor, const fs::path& path)
{
    cursor = LogCursor{};
    cursor.path = path;
    struct stat st {};
    if (::lstat(path.c_str(), &st) == 0) {
        if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
            fail("UNSAFE_PATH");
        cursor.offset = static_cast<uint64_t>(st.st_size);
        cursor.start = st;
    }
}

static bool scan_log_cursor(LogCursor& cursor, const std::string& ok_marker,
                            const std::string& bad_marker)
{
    struct stat st {};
    if (::lstat(cursor.path.c_str(), &st) != 0) {
        if (errno == ENOENT)
            return false;
        fail("LOG_READ_FAILED");
    }
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
        fail("UNSAFE_PATH");
    uint64_t size = static_cast<uint64_t>(st.st_size);
    if (size < cursor.offset)
        cursor.offset = 0;
    if (size == cursor.offset)
        return !ok_marker.empty() && cursor.buffer.find(ok_marker) != std::string::npos;
    int fd = ::open(cursor.path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0)
        fail("LOG_READ_FAILED");
    if (::lseek(fd, static_cast<off_t>(cursor.offset), SEEK_SET) < 0) {
        ::close(fd);
        fail("LOG_READ_FAILED");
    }
    char buffer[65536];
    uint64_t read_total = 0;
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            break;
        if (read_total > 64ULL * 1024 * 1024) {
            ::close(fd);
            fail("LOG_TOO_LARGE");
        }
        cursor.buffer.append(buffer, static_cast<size_t>(n));
        read_total += static_cast<uint64_t>(n);
    }
    ::close(fd);
    cursor.offset = size;
    if (!bad_marker.empty() && cursor.buffer.find(bad_marker) != std::string::npos)
        fail("PLAYERBOTS_CONFIG_FAILED");
    return !ok_marker.empty() && cursor.buffer.find(ok_marker) != std::string::npos;
}

// CPU time a process has used so far, all threads; -1 if it cannot be read.
static double process_cpu_seconds(pid_t pid)
{
    std::string text;
    if (pid <= 0)
        return -1;
    std::ifstream stat_file("/proc/" + std::to_string(pid) + "/stat");
    if (!std::getline(stat_file, text))
        return -1;
    size_t name_end = text.rfind(')');
    if (name_end == std::string::npos)
        return -1;
    std::istringstream fields(text.substr(name_end + 1));
    std::string skipped;
    for (int field = 3; field < 14; ++field)
        fields >> skipped;
    long long user = 0;
    long long system = 0;
    long ticks = ::sysconf(_SC_CLK_TCK);
    if (!(fields >> user >> system) || user < 0 || system < 0 || ticks <= 0)
        return -1;
    return static_cast<double>(user + system) / static_cast<double>(ticks);
}

// Memory in use by the three servers and what the phone has left, in MB. Kept
// in the state file: if Android ends everything, it is what remains.
static std::string memory_note(pid_t db, pid_t auth, pid_t world)
{
    std::string note;
    auto add = [&](const char* name, long long bytes) {
        note += (note.empty() ? "" : " ") + std::string(name) + "=" +
                std::to_string(bytes / (1024 * 1024));
    };
    const std::pair<const char*, pid_t> servers[] = {
        {"db", db}, {"auth", auth}, {"world", world}};
    for (const auto& server : servers) {
        long long size = 0;
        long long resident = -1;
        std::ifstream file(server.second > 0 ? "/proc/" +
            std::to_string(server.second) + "/statm" : "");
        if (file >> size >> resident && resident >= 0)
            add(server.first, resident * ::sysconf(_SC_PAGESIZE));
    }
    std::ifstream info("/proc/meminfo");
    std::string line;
    while (std::getline(info, line)) {
        long long kilobytes = 0;
        if (std::sscanf(line.c_str(), "MemAvailable: %lld kB", &kilobytes) == 1)
            add("free", kilobytes * 1024);
    }
    return note;
}

// The world server's log names each loading step ("Loading Trainers..."). Only
// a line of exactly that form is used, as letters, digits and underscores.
static std::string loading_step(const std::string& line)
{
    static const std::string head = "Loading ";
    static const std::string tail = "...";
    std::string text = trim(line);
    // On the first start this takes a while and logs little else.
    if (text == "Creating random bot characters...")
        return "random_bots";
    if (text.size() <= head.size() + tail.size() || text.size() > 60 ||
        text.compare(0, head.size(), head) != 0 ||
        text.compare(text.size() - tail.size(), tail.size(), tail) != 0)
        return "";
    std::string step;
    for (char c : text.substr(head.size(),
                              text.size() - head.size() - tail.size())) {
        if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'))
            step += c;
        else if (c >= 'A' && c <= 'Z')
            step += static_cast<char>(c - 'A' + 'a');
        else if (c == ' ' || c == '-')
            step += '_';
        else
            return "";
    }
    return step.size() <= 40 ? step : "";
}

// Decides how long the world server may load. On a phone that can take longer
// than startup_timeout, so it goes on while there is progress: new lines in
// its log, or enough work done by it or the database, which can be busy with
// one query for a while. An overall deadline ends a start that never finishes.
class WorldLoading {
public:
    using Clock = std::chrono::steady_clock;

    WorldLoading(const LogCursor& log, const Child& db, const Child& world,
                 int quiet_seconds, Clock::time_point deadline)
        : path_(log.path), start_(log.start), db_(db), world_(world),
          quiet_(quiet_seconds), deadline_(deadline), progress_(Clock::now()),
          next_look_(progress_), began_(progress_) {}

    const std::string& step() const { return step_; }

    // The last steps, each with the second it began in: "trainers@12 ...".
    std::string steps() const
    {
        std::string text;
        for (const std::string& step : steps_)
            text += (text.empty() ? "" : " ") + step;
        return text;
    }

    // Looks at most once a second. Throws when the time is up.
    void look()
    {
        auto now = Clock::now();
        if (now < next_look_)
            return;
        next_look_ = now + std::chrono::seconds(1);
        double cpu = std::max(0.0, process_cpu_seconds(db_.pid)) +
                     std::max(0.0, process_cpu_seconds(world_.pid));
        if (read_log() || cpu - cpu_at_progress_ >= kWorkSeconds) {
            progress_ = now;
            cpu_at_progress_ = cpu;
        }
        const char* why = now >= deadline_ ? "limit"
                          : now - progress_ >= quiet_ ? "quiet" : nullptr;
        if (why)
            fail("WORLD_LISTENER_START_TIMEOUT",
                 std::string("stage=world_loading_") + why +
                     (step_.empty() ? "" : "_after_" + step_));
    }

private:
    static constexpr size_t kSteps = 6;
    // Far more than idle processes use within the quiet time.
    static constexpr double kWorkSeconds = 5.0;

    bool read_log()
    {
        int fd = ::open(path_.c_str(),
                        O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
        if (fd < 0)
            return false;
        struct stat st {};
        bool grown = false;
        // An untouched file is still the one of an earlier run.
        if (::fstat(fd, &st) == 0 && S_ISREG(st.st_mode) &&
            !(st.st_ino == start_.st_ino && st.st_size == start_.st_size &&
              st.st_mtim.tv_sec == start_.st_mtim.tv_sec &&
              st.st_mtim.tv_nsec == start_.st_mtim.tv_nsec)) {
            if (st.st_size < offset_) {
                offset_ = 0;
                line_.clear();
            }
            char buffer[16384];
            ssize_t n;
            while ((n = ::pread(fd, buffer, sizeof(buffer), offset_)) > 0 ||
                   (n < 0 && errno == EINTR)) {
                if (n < 0)
                    continue;
                grown = true;
                offset_ += n;
                for (ssize_t i = 0; i < n; ++i) {
                    if (buffer[i] != '\n') {
                        if (line_.size() < 200)
                            line_ += buffer[i];
                        continue;
                    }
                    std::string step = loading_step(line_);
                    if (!step.empty() && step != step_) {
                        step_ = step;
                        steps_.push_back(step + "@" + std::to_string(
                            std::chrono::duration_cast<std::chrono::seconds>(
                                Clock::now() - began_).count()));
                        if (steps_.size() > kSteps)
                            steps_.erase(steps_.begin());
                    }
                    line_.clear();
                }
            }
        }
        ::close(fd);
        return grown;
    }

    fs::path path_;
    struct stat start_ {};
    const Child& db_;
    const Child& world_;
    std::chrono::seconds quiet_;
    Clock::time_point deadline_;
    Clock::time_point progress_;
    Clock::time_point next_look_;
    Clock::time_point began_;
    std::vector<std::string> steps_;
    double cpu_at_progress_ = 0.0;
    off_t offset_ = 0;
    std::string line_;
    std::string step_;
};

template <typename Predicate>
static void wait_ready(Child& child, int timeout_seconds, Predicate predicate,
                       const char* timeout_code)
{
    auto deadline = std::chrono::steady_clock::now() +
                    std::chrono::seconds(timeout_seconds);
    for (;;) {
        if (g_stop)
            fail("STOP_REQUESTED");
        int status = 0;
        pid_t rc = ::waitpid(child.pid, &status, WNOHANG);
        if (rc == child.pid) {
            child.started = false;
            child.exit_status = status;
            fail(child.name == "db" ? "DB_EXITED" :
                 child.name == "auth" ? "AUTH_EXITED" : "WORLD_EXITED");
        }
        if (predicate())
            return;
        if (std::chrono::steady_clock::now() >= deadline)
            fail(timeout_code);
        usleep(100000);
    }
}

// The end of a log, or nothing if the run that began with this cursor has not
// written to it.
static std::string log_tail(const LogCursor& log)
{
    int fd = ::open(log.path.c_str(),
                    O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0)
        return "";
    std::string tail;
    struct stat st {};
    // The server empties this log when it opens it; an untouched file is from
    // an earlier run and says nothing about this one.
    if (::fstat(fd, &st) == 0 && S_ISREG(st.st_mode) &&
        !(st.st_ino == log.start.st_ino && st.st_size == log.start.st_size &&
          st.st_mtim.tv_sec == log.start.st_mtim.tv_sec &&
          st.st_mtim.tv_nsec == log.start.st_mtim.tv_nsec)) {
        constexpr off_t limit = 64 * 1024;
        char buffer[4096];
        off_t offset = st.st_size > limit ? st.st_size - limit : 0;
        while (offset < st.st_size) {
            ssize_t n = ::pread(fd, buffer, sizeof(buffer), offset);
            if (n < 0 && errno == EINTR)
                continue;
            if (n <= 0)
                break;
            tail.append(buffer, static_cast<size_t>(n));
            offset += n;
        }
    }
    ::close(fd);
    return tail;
}

// Fixed phrases only: nothing from the logs themselves is ever passed on.
static std::string world_exit_reason(const LogCursor& log,
                                     const LogCursor& query_errors)
{
    std::string tail = log_tail(log);
    const std::pair<const char*, const char*> databases[] = {
        {"Login", "login"}, {"Character", "characters"}, {"World", "world"},
        {"Playerbots", "playerbots"}};
    const std::pair<const char*, const char*> steps[] = {
        {"Could not populate the ", "populate_"},
        {"Could not update the ", "update_"},
        {"Could not prepare statements of the ", "prepare_"}};
    for (const auto& step : steps)
        for (const auto& database : databases)
            if (tail.find(std::string(step.first) + database.first +
                          " database") != std::string::npos)
                return std::string("_") + step.second + database.second + "_db";
    if (tail.find("NOT opened. There were errors opening") !=
        std::string::npos)
        return "_open_db";
    if (tail.find("Correct *.map files not found") != std::string::npos)
        return "_start_maps_missing";
    // The server ends itself after either of these; they go to their own log.
    tail = log_tail(query_errors);
    if (tail.find("Your database structure is not up to date") !=
        std::string::npos)
        return "_db_table_or_column_missing";
    if (tail.find("Error while parsing SQL. Core fix required") !=
        std::string::npos)
        return "_db_query_invalid";
    return "";
}

static std::string child_exit_detail(const Child& child,
                                     const LogCursor& world_log,
                                     const LogCursor& query_errors)
{
    std::string reason = child.name == "world" ?
        world_exit_reason(world_log, query_errors) : "";
    if (child.exit_status < 0)
        return "stage=" + child.name + "_exit" + reason;
    bool signalled = WIFSIGNALED(child.exit_status);
    int value = signalled ? WTERMSIG(child.exit_status)
                          : WEXITSTATUS(child.exit_status);
    return "stage=" + child.name + (signalled ? "_signal" : "_exit") + reason +
           " numeric=" + std::to_string(value);
}

static void ensure_runtime_dirs(const Options& opt)
{
    for (const fs::path& dir : {opt.run_dir, opt.log_dir}) {
        struct stat st {};
        if (::lstat(dir.c_str(), &st) == 0) {
            if (S_ISLNK(st.st_mode) || !S_ISDIR(st.st_mode))
                fail("UNSAFE_PATH");
            continue;
        }
        if (::mkdir(dir.c_str(), 0700) != 0)
            fail("DIR_CREATE_FAILED");
    }
    fsync_dir(opt.run_dir);
    fsync_dir(opt.log_dir);
}


enum class PolicyReason { None, Idle, Battery, PowerSave };

static const char* policy_reason_name(PolicyReason reason)
{
    switch (reason) {
        case PolicyReason::Idle: return "idle";
        case PolicyReason::Battery: return "battery";
        case PolicyReason::PowerSave: return "power_save";
        default: return "none";
    }
}

struct PowerView {
    std::string state = "off";
    int plugged = -1;
    int level = -1;
    int power_save = -1;
    int64_t observed_ms = 0;
};

struct PolicyConfig {
    int idle_timeout_ms = 0;
    bool idle_enabled = false;
    int battery_stop_percent = 0;
    bool on_power_save_stop = false;
    int debounce_ms = 30000;
};

struct PolicyState {
    PolicyReason pending = PolicyReason::None;
    int64_t pending_since_ms = -1;
};

struct PolicyInput {
    int64_t now_ms = 0;
    bool world_ready = false;
    bool stopping = false;
    PowerView power;
    int64_t last_activity_ms = -1;
};

struct PolicyResult {
    bool stop = false;
    PolicyReason reason = PolicyReason::None;
    PolicyReason pending = PolicyReason::None;
    int64_t pending_ms = 0;
};

static PolicyResult evaluate_policy(const PolicyConfig& cfg, const PolicyInput& input,
                                    PolicyState& state)
{
    PolicyResult result;
    if (input.stopping) {
        state.pending = PolicyReason::None;
        state.pending_since_ms = -1;
        return result;
    }
    PolicyReason condition = PolicyReason::None;
    if (input.power.state == "ok") {
        if (!input.power.plugged && cfg.battery_stop_percent > 0 &&
            input.power.level <= cfg.battery_stop_percent)
            condition = PolicyReason::Battery;
        else if (input.power.power_save && cfg.on_power_save_stop)
            condition = PolicyReason::PowerSave;
    }
    if (condition != PolicyReason::None) {
        if (state.pending != condition) {
            state.pending = condition;
            state.pending_since_ms = input.now_ms;
        }
        result.pending = condition;
        result.pending_ms = input.now_ms - state.pending_since_ms;
        if (result.pending_ms >= cfg.debounce_ms) {
            result.stop = true;
            result.reason = condition;
            return result;
        }
    } else {
        state.pending = PolicyReason::None;
        state.pending_since_ms = -1;
    }
    if (cfg.idle_enabled && input.world_ready && input.last_activity_ms >= 0 &&
        cfg.idle_timeout_ms > 0 &&
        input.now_ms - input.last_activity_ms >= cfg.idle_timeout_ms) {
        result.stop = true;
        result.reason = PolicyReason::Idle;
    }
    return result;
}

struct PowerMonitor {
    bool have_seq = false;
    uint64_t last_seq = 0;
    int plugged = -1;
    int level = -1;
    int power_save = -1;
    int64_t observed_ms = 0;
    bool have_activity = false;
    uint64_t last_activity_token = 0;
    int64_t last_activity_ms = -1;
};

enum class SmallFile { Missing, Invalid, Ok };

static SmallFile read_small_file(const fs::path& path, size_t limit, std::string& out)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0)
        return errno == ENOENT ? SmallFile::Missing : SmallFile::Invalid;
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) || st.st_size < 0 ||
        static_cast<size_t>(st.st_size) > limit)
        return SmallFile::Invalid;
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0)
        return errno == ENOENT ? SmallFile::Missing : SmallFile::Invalid;
    struct stat read_st {};
    if (::fstat(fd, &read_st) != 0 || !S_ISREG(read_st.st_mode) ||
        read_st.st_size < 0 || static_cast<size_t>(read_st.st_size) > limit) {
        ::close(fd);
        return SmallFile::Invalid;
    }
    out.clear();
    char buffer[257];
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0) {
            ::close(fd);
            return SmallFile::Invalid;
        }
        if (n == 0)
            break;
        out.append(buffer, static_cast<size_t>(n));
        if (out.size() > limit) {
            ::close(fd);
            return SmallFile::Invalid;
        }
    }
    ::close(fd);
    return SmallFile::Ok;
}

static std::string runtime_generation_value(
    const std::map<std::string, std::string>& values);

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
    std::string text;
    if (read_small_file("/proc/sys/kernel/random/boot_id", 128, text) !=
        SmallFile::Ok)
        return false;
    text = trim(text);
    if (!valid_boot_id(text))
        return false;
    out = text;
    return true;
}

static RecoveryBootRelation pending_boot_relation(
    const Options& opt, const std::map<std::string, std::string>& previous)
{
    std::string boot;
    if (!current_boot_id(boot))
        fail("RECOVERY_BOOT_UNVERIFIED");
    std::string stored = state_value(previous, "boot_id");
    if (!stored.empty()) {
        if (!valid_boot_id(stored))
            fail("RECOVERY_NOT_SAFE");
        return stored == boot ? RecoveryBootRelation::Current
                              : RecoveryBootRelation::Previous;
    }
    if (opt.state_dir.empty())
        fail("RECOVERY_NOT_SAFE");
    struct stat dir_st {};
    if (::lstat(opt.state_dir.c_str(), &dir_st) != 0 ||
        S_ISLNK(dir_st.st_mode) || !S_ISDIR(dir_st.st_mode) ||
        dir_st.st_uid != ::geteuid() || (dir_st.st_mode & 077) != 0)
        fail("STATE_UNSAFE");
    std::string text;
    SmallFile result = read_small_file(opt.state_dir / "pending-boot", 512, text);
    if (result == SmallFile::Invalid)
        fail("STATE_UNSAFE");
    if (result == SmallFile::Missing)
        fail("RECOVERY_PENDING_ACTION");
    auto marker = parse_key_values(text);
    if (!marker.count("format") ||
        marker["format"] != "loa-pending-boot/v1" ||
        !marker.count("boot_id") || !valid_boot_id(marker["boot_id"]) ||
        !marker.count("generation") || marker["generation"].empty())
        fail("STATE_UNSAFE");
    if (marker["generation"] != runtime_generation_value(previous))
        fail("RECOVERY_PENDING_ACTION");
    if (marker["boot_id"] == boot)
        fail("RECOVERY_PENDING_ACTION");
    return RecoveryBootRelation::Previous;
}

static bool parse_decimal(const std::string& text, uint64_t minimum, uint64_t maximum,
                          uint64_t& value)
{
    if (text.empty() || text.size() > 20)
        return false;
    uint64_t result = 0;
    for (char ch : text) {
        if (ch < '0' || ch > '9')
            return false;
        result = result * 10 + static_cast<uint64_t>(ch - '0');
        if (result > maximum)
            return false;
    }
    if (result < minimum || result > maximum)
        return false;
    value = result;
    return true;
}

static bool update_power(const Options& opt, int64_t now_ms, PowerView& view)
{
    view = PowerView{};
    if (opt.power_state_file.empty())
        return true;
    std::string text;
    SmallFile file = read_small_file(opt.power_state_file, 256, text);
    if (file == SmallFile::Missing) {
        view.state = "unknown";
        return true;
    }
    if (file == SmallFile::Invalid) {
        view.state = "invalid";
        return true;
    }
    static PowerMonitor monitor;
    std::map<std::string, std::string> values;
    std::istringstream stream(text);
    std::string line;
    while (std::getline(stream, line)) {
        std::string item = trim(line);
        if (item.empty())
            continue;
        size_t eq = item.find('=');
        if (eq == std::string::npos)
            return false;
        std::string key = trim(item.substr(0, eq));
        std::string value = trim(item.substr(eq + 1));
        if (values.count(key))
            return false;
        values[key] = value;
    }
    static const std::set<std::string> keys = {
        "version", "seq", "plugged", "level", "power_save"};
    if (values.size() != keys.size())
        return false;
    for (const auto& kv : values)
        if (!keys.count(kv.first))
            return false;
    uint64_t version = 0, seq = 0, plugged = 0, level = 0, power_save = 0;
    if (!parse_decimal(values["version"], 1, 1, version) ||
        !parse_decimal(values["seq"], 0, 1844674407370955161ULL, seq) ||
        !parse_decimal(values["plugged"], 0, 1, plugged) ||
        !parse_decimal(values["level"], 0, 100, level) ||
        !parse_decimal(values["power_save"], 0, 1, power_save))
        return false;
    if (monitor.have_seq && seq < monitor.last_seq)
        return false;
    if (!monitor.have_seq || seq > monitor.last_seq) {
        monitor.have_seq = true;
        monitor.last_seq = seq;
        monitor.plugged = static_cast<int>(plugged);
        monitor.level = static_cast<int>(level);
        monitor.power_save = static_cast<int>(power_save);
        monitor.observed_ms = now_ms;
    }
    if (now_ms - monitor.observed_ms > static_cast<int64_t>(opt.power_state_max_age) * 1000) {
        view.state = "stale";
        return true;
    }
    view.state = "ok";
    view.plugged = monitor.plugged;
    view.level = monitor.level;
    view.power_save = monitor.power_save;
    view.observed_ms = monitor.observed_ms;
    return true;
}

static bool update_activity(const Options& opt, int64_t now_ms, int64_t& last_activity_ms)
{
    if (opt.activity_file.empty())
        return false;
    std::string text;
    if (read_small_file(opt.activity_file, 128, text) != SmallFile::Ok)
        return false;
    text = trim(text);
    if (text.empty())
        return false;
    if (text.rfind("seq=", 0) == 0)
        text = trim(text.substr(4));
    size_t end = text.find_first_of(" \t\r\n");
    if (end != std::string::npos)
        text = text.substr(0, end);
    uint64_t token = 0;
    if (!parse_decimal(text, 0, 1844674407370955161ULL, token))
        return false;
    static PowerMonitor monitor;
    if (!monitor.have_activity || token != monitor.last_activity_token) {
        monitor.have_activity = true;
        monitor.last_activity_token = token;
        monitor.last_activity_ms = now_ms;
        last_activity_ms = now_ms;
        return true;
    }
    return false;
}

static int64_t monotonic_ms()
{
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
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

static int run_command(const Options& opt)
{
    load_configs(opt);
    struct stat journal_st {};
    if (::lstat((opt.run_dir / ".restore-journal").c_str(), &journal_st) == 0)
        fail("RESTORE_JOURNAL_PRESENT");
    verify_game_data(opt);
    ensure_runtime_dirs(opt);

    fs::path lock_path = opt.run_dir / ".runtime.lock";
    int lock_fd = ::open(lock_path.c_str(),
                         O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (lock_fd < 0)
        fail("LOCK_FAILED");
    struct LockGuard {
        int fd;
        ~LockGuard() {
            if (fd >= 0) {
                ::flock(fd, LOCK_UN);
                ::close(fd);
            }
        }
    } lock_guard{lock_fd};
    if (::flock(lock_fd, LOCK_EX | LOCK_NB) != 0)
        fail("RUNTIME_LOCKED");

    struct sigaction sa {};
    sa.sa_handler = on_stop_signal;
    sigemptyset(&sa.sa_mask);
    ::sigaction(SIGTERM, &sa, nullptr);
    ::sigaction(SIGINT, &sa, nullptr);
    ::sigaction(SIGHUP, &sa, nullptr);
    ::signal(SIGPIPE, SIG_IGN);
    ::prctl(PR_SET_PDEATHSIG, SIGTERM);
    if (::getppid() == 1)
        fail("ORPHANED");

    if (runtime_manual_stop_present(opt.state_dir))
        fail("RECOVERY_MANUAL_STOP");
    fs::path state_path = opt.run_dir / "runtime.state";
    auto previous = load_state(state_path);
    if (!previous.empty()) {
        std::string raw_state = state_value(previous, "state");
        bool normal = raw_state == "running" || raw_state == "degraded";
        bool state_pending = raw_state == "starting" || raw_state == "stopping";
        std::string stored_boot = state_value(previous, "boot_id");
        if (!stored_boot.empty() && !valid_boot_id(stored_boot))
            fail("RECOVERY_NOT_SAFE");
        RecoveryBootRelation recovery_boot = RecoveryBootRelation::Legacy;
        if (state_pending) {
            if (!opt.allow_pending)
                fail("RECOVERY_PENDING_ACTION");
            recovery_boot = pending_boot_relation(opt, previous);
        } else if (!stored_boot.empty()) {
            std::string boot;
            if (!current_boot_id(boot))
                fail("RECOVERY_BOOT_UNVERIFIED");
            recovery_boot = stored_boot == boot
                ? RecoveryBootRelation::Current
                : RecoveryBootRelation::Previous;
        }
        std::string sup_pid_text = state_value(previous, "supervisor_pid");
        std::string sup_start = state_value(previous, "supervisor_start");
        bool sup_has_pid = !sup_pid_text.empty();
        bool sup_has_start = !sup_start.empty();
        if (sup_has_pid != sup_has_start)
            fail("RECOVERY_NOT_SAFE");
        pid_t sup_pid = 0;
        if (sup_has_pid) {
            sup_pid = parse_pid(sup_pid_text);
            if (sup_pid <= 0 || !valid_start_token(sup_start))
                fail("RECOVERY_NOT_SAFE");
            if (recovery_boot != RecoveryBootRelation::Previous) {
                ProcIdentity sup_identity = proc_identity(sup_pid, sup_start);
                if (sup_identity == ProcIdentity::Unknown)
                    fail("RECOVERY_NOT_SAFE");
                if (sup_identity == ProcIdentity::Matching) {
                    if (recovery_boot == RecoveryBootRelation::Legacy)
                        fail("RECOVERY_BOOT_UNVERIFIED");
                    struct stat proc_st {};
                    if (::lstat(("/proc/" + std::to_string(sup_pid)).c_str(),
                                &proc_st) != 0 || !S_ISDIR(proc_st.st_mode) ||
                        proc_st.st_uid != ::geteuid())
                        fail("RECOVERY_NOT_SAFE");
                    fail("RUNTIME_ALREADY_RUNNING");
                }
            }
        }
        if (!opt.expected_generation.empty()) {
            if (!sup_has_pid || runtime_generation_value(previous) !=
                    opt.expected_generation)
                fail("RECOVERY_GENERATION_CHANGED");
            if (!state_pending && !normal)
                fail("RECOVERY_GENERATION_CHANGED");
        }
        recover_stale_state(opt, previous, opt.shutdown_timeout,
                            state_pending, recovery_boot);
    }
    if (runtime_manual_stop_present(opt.state_dir))
        fail("RECOVERY_MANUAL_STOP");
    loa_db_lease::Guard db_lease;
    bool legacy_lease_absent = false;
    std::string lease_detail;
    std::string lease_code = loa_db_lease::acquire_for_cleanup(
        opt.run_dir, db_lease, legacy_lease_absent, &lease_detail);
    if (!lease_code.empty())
        fail(lease_code, lease_detail);
    auto require_absent_process = [&]() {
        std::string scan_detail;
        loa_process_guard::ScanState scan =
            loa_process_guard::scan_binary_processes(opt.mariadbd, 0,
                                                     opt.native_lib_dir,
                                                     &scan_detail);
        if (scan == loa_process_guard::ScanState::Present)
            fail("RECOVERY_DB_IN_USE", scan_detail);
        if (scan == loa_process_guard::ScanState::Unverified)
            fail("SOCKET_STATE_AMBIGUOUS", scan_detail);
    };
    if (legacy_lease_absent) {
        require_absent_process();
        std::string create_detail;
        lease_code = loa_db_lease::create_for_launch(opt.run_dir, db_lease,
                                                     &create_detail);
        if (!lease_code.empty())
            fail(lease_code, create_detail);
    }
    require_absent_process();
    cleanup_runtime_paths(opt, db_lease.held() ? db_lease.fd : -1);
    fs::path verify_path = opt.run_dir / loa_listener::kVerifySocketName;
    remove_runtime_file(verify_path);
    std::string lan_error = companion_lan::check_address(listen_address);
    if (!lan_error.empty())
        fail(lan_error);
    if (!tcp_port_free(opt.auth_port))
        fail("AUTH_PORT_IN_USE");
    if (!tcp_port_free(opt.world_port))
        fail("WORLD_PORT_IN_USE");

    auto sup_start_opt = proc_start_time(::getpid());
    if (!sup_start_opt)
        fail("PROC_READ_FAILED");
    std::string verify_token;
    if (!loa_listener::RandomHex(verify_token))
        fail("LISTENER_RANDOM_FAILED");
    std::string verify_error;
    int verify_fd = create_verify_listener(verify_path, verify_error);
    if (verify_fd < 0)
        fail(verify_error);
    struct VerifySocketGuard {
        int fd = -1;
        fs::path path;
        ~VerifySocketGuard() {
            if (fd >= 0)
                ::close(fd);
            if (!path.empty())
                ::unlink(path.c_str());
        }
    } verify_guard{verify_fd, verify_path};

    std::map<std::string, std::string> state;
    state["state"] = "starting";
    state["supervisor_pid"] = std::to_string(::getpid());
    state["supervisor_start"] = *sup_start_opt;
    state["last_error"] = "";
    state["db_state"] = state["auth_state"] = state["world_state"] = "stopped";
    state["db_pid"] = state["auth_pid"] = state["world_pid"] = "";
    state["db_start"] = state["auth_start"] = state["world_start"] = "";
    state["auth_listener_state"] = state["world_listener_state"] = "revoked";
    state["auth_listener_generation"] = "";
    state["world_listener_generation"] = "";
    state["listener_verify_token"] = verify_token;
    std::string start_boot;
    if (current_boot_id(start_boot))
        state["boot_id"] = start_boot;
    save_state(opt, state);
    record_runtime_started(opt, start_boot);
    if (g_stop || runtime_manual_stop_present(opt.state_dir)) {
        state["state"] = "stopped";
        state["last_error"] = "";
        state["db_state"] = state["auth_state"] = state["world_state"] = "stopped";
        state["db_pid"] = state["auth_pid"] = state["world_pid"] = "";
        state["db_start"] = state["auth_start"] = state["world_start"] = "";
        save_state(opt, state);
        append_log(opt.log_dir, "stopped before spawn");
        std::cout << "COMPANION_RUNTIME_STOPPED" << std::endl;
        return 0;
    }

    Child db{"db", opt.mariadbd, {"--defaults-file=" + (opt.config_dir / "mariadb.cnf").string()},
             opt.config_dir, opt.log_dir / "mariadb.out"};
    Child auth{"auth", opt.authserver, {"-c", (opt.config_dir / "authserver.conf").string()},
               opt.config_dir, opt.log_dir / "authserver.out"};
    Child world{"world", opt.world_server, {"-c", (opt.config_dir / "worldserver.conf").string()},
                opt.config_dir, opt.log_dir / "worldserver.out"};
    LogCursor world_log;
    LogCursor query_errors;

    auto stop_started = [&]() {
        stop_child(world, opt.shutdown_timeout);
        stop_child(auth, opt.shutdown_timeout);
        stop_child(db, opt.shutdown_timeout);
        try {
            cleanup_runtime_paths(opt, db_lease.held() ? db_lease.fd : -1);
        } catch (...) {
        }
    };
    auto clear_child_fields = [&]() {
        state["db_state"] = state["auth_state"] = state["world_state"] = "stopped";
        state["db_pid"] = state["auth_pid"] = state["world_pid"] = "";
        state["db_start"] = state["auth_start"] = state["world_start"] = "";
        state["auth_listener_state"] = state["world_listener_state"] = "revoked";
        state["auth_listener_generation"] = state["world_listener_generation"] = "";
        state["world_step"] = "";
    };
    auto wait_restart_delay = [&]() -> bool {
        auto deadline = std::chrono::steady_clock::now() +
                        std::chrono::seconds(opt.restart_backoff);
        while (std::chrono::steady_clock::now() < deadline) {
            if (g_stop || runtime_manual_stop_present(opt.state_dir))
                return false;
            usleep(100000);
        }
        return !g_stop &&
               !runtime_manual_stop_present(opt.state_dir);
    };
    auto finish_clean_stop = [&]() {
        state["state"] = "stopped";
        state["last_error"] = "";
        clear_child_fields();
        save_state(opt, state);
        append_log(opt.log_dir, "runtime stopped");
        std::cout << "COMPANION_RUNTIME_STOPPED" << std::endl;
        return 0;
    };
    auto ensure_no_stop = [&]() {
        if (g_stop || runtime_manual_stop_present(opt.state_dir))
            fail("STOP_REQUESTED");
    };

    state["restart_count"] = "0";
    int restarts_used = 0;
    const auto start_limit = std::chrono::seconds(
        companion_start_budget::start_seconds(
            opt.startup_timeout, opt.restart_attempts, opt.restart_backoff,
            opt.world_load_extra));
    auto start_deadline = std::chrono::steady_clock::now() + start_limit;
    // Saving the state is the heartbeat: without it a slow start looks like a
    // supervisor that hangs.
    auto next_beat = std::chrono::steady_clock::now();
    auto beat = [&]() {
        auto now = std::chrono::steady_clock::now();
        if (now < next_beat)
            return;
        next_beat = now + std::chrono::seconds(1);
        state["memory_mb"] = memory_note(db.pid, auth.pid, world.pid);
        save_state(opt, state);
    };
    std::string failure_code;
    std::string failure_detail;
    std::string stop_reason;
    PolicyConfig policy_cfg;
    policy_cfg.idle_timeout_ms = opt.idle_timeout * 1000;
    policy_cfg.idle_enabled = opt.idle_timeout > 0 && !opt.activity_file.empty();
    policy_cfg.battery_stop_percent = opt.battery_stop_percent;
    policy_cfg.on_power_save_stop = opt.on_power_save == "stop";
    policy_cfg.debounce_ms = opt.power_debounce * 1000;
    if (opt.idle_timeout > 0 && opt.activity_file.empty())
        append_log(opt.log_dir, "idle shutdown disabled: no activity file");
    bool ever_started = false;
    for (;;) {
        init_log_cursor(world_log, opt.log_dir / "Server.log");
        init_log_cursor(query_errors, opt.log_dir / "DBErrors.log");
        state["state"] = "starting";
        state["last_error"] = "";
        state["last_detail"] = "";
        // Left from a run that ended; save_state fills in the present time.
        state.erase("heartbeat_ms");
        state.erase("state_updated_ms");
        clear_child_fields();
        save_state(opt, state);
        failure_code.clear();
        failure_detail.clear();
        {
            int64_t now = monotonic_ms();
            PowerView start_power;
            if (!update_power(opt, now, start_power))
                start_power.state = "invalid";
            bool blocked = opt.battery_start_min_percent > 0 &&
                           start_power.state == "ok" && !start_power.plugged &&
                           start_power.level < opt.battery_start_min_percent;
            if (blocked) {
                state["stop_reason"] = "battery";
                state["restart_blocked"] = "power";
                state["power_state"] = start_power.state;
                state["plugged"] = std::to_string(start_power.plugged);
                state["battery_level"] = std::to_string(start_power.level);
                state["power_save"] = std::to_string(start_power.power_save);
                clear_child_fields();
                if (ever_started) {
                    state["state"] = "stopped";
                    state["last_error"] = "";
                    save_state(opt, state);
                    append_log(opt.log_dir, "battery policy blocked restart");
                    std::cout << "COMPANION_RUNTIME_STOPPED" << std::endl;
                    return 0;
                }
                state["state"] = "degraded";
                state["last_error"] = "BATTERY_START_REFUSED";
                save_state(opt, state);
                append_log(opt.log_dir, "battery policy refused start");
                std::cerr << "code=BATTERY_START_REFUSED" << std::endl;
                return 1;
            }
        }

        try {
            ever_started = true;
            ensure_no_stop();
            state["db_state"] = "spawning";
            state["db_pid"] = "";
            state["db_start"] = "";
            save_state(opt, state);
            spawn_child(db, loa_listener::RoleNone, 0, {}, db_lease.fd);
            state["db_pid"] = std::to_string(db.pid);
            state["db_start"] = db.start_time;
            state["db_state"] = "starting";
            save_state(opt, state);
            wait_ready(db, opt.startup_timeout, [&]() {
                beat();
                return unix_socket_ready(opt.socket_path);
            }, "DB_READY_TIMEOUT");
            state["db_state"] = "ready";
            save_state(opt, state);

            ensure_no_stop();
            state["auth_state"] = "spawning";
            state["auth_pid"] = "";
            state["auth_start"] = "";
            state["auth_listener_state"] = "unverified";
            state["auth_listener_generation"] = "";
            save_state(opt, state);
            spawn_child(auth, loa_listener::RoleAuth, opt.auth_port);
            state["auth_pid"] = std::to_string(auth.pid);
            state["auth_start"] = auth.start_time;
            state["auth_state"] = "starting";
            state["auth_listener_state"] = "unverified";
            state["auth_listener_generation"] = auth.listener_generation;
            save_state(opt, state);
            wait_ready(auth, opt.startup_timeout, [&]() {
                beat();
                return tcp_ready(opt.auth_port) &&
                       pid_file_matches(opt.run_dir / "authserver.pid", auth.pid);
            }, "AUTH_READY_TIMEOUT");
            if (!verify_child_listener(auth, false)) {
                close_child_proof_fd(auth);
                state["auth_listener_state"] = "revoked";
                fail("AUTH_LISTENER_REVOKED");
            }
            state["auth_state"] = "ready";
            state["auth_listener_state"] = "verified";
            save_state(opt, state);

            ensure_no_stop();
            state["world_state"] = "spawning";
            state["world_pid"] = "";
            state["world_start"] = "";
            state["world_listener_state"] = "unverified";
            state["world_listener_generation"] = "";
            save_state(opt, state);
            WorldLoading loading(world_log, db, world, opt.startup_timeout,
                                 start_deadline);
            auto watch_loading = [&]() {
                loading.look();
                // Loading takes minutes. If the supervisor is lost meanwhile,
                // a world server that outlives it can be verified and ended.
                state["world_pid"] = std::to_string(world.pid);
                state["world_start"] = world.start_time;
                state["world_step"] = loading.step();
                state["world_steps"] = loading.steps();
                beat();
            };
            spawn_child(world, loa_listener::RoleWorld, opt.world_port,
                        watch_loading);
            state["world_step"] = "";
            state["world_pid"] = std::to_string(world.pid);
            state["world_start"] = world.start_time;
            state["world_state"] = "starting";
            state["world_listener_state"] = "unverified";
            state["world_listener_generation"] = world.listener_generation;
            save_state(opt, state);
            wait_ready(world, opt.startup_timeout, [&]() {
                beat();
                bool marker = scan_log_cursor(world_log, "World initialized in",
                                              "Load playerbots failed");
                return tcp_ready(opt.world_port) &&
                       pid_file_matches(opt.run_dir / "worldserver.pid", world.pid) &&
                       marker;
            }, "WORLD_READY_TIMEOUT");
            if (!verify_child_listener(world, false)) {
                close_child_proof_fd(world);
                state["world_listener_state"] = "revoked";
                fail("WORLD_LISTENER_REVOKED");
            }
            {
                int status = 0;
                pid_t db_rc = ::waitpid(db.pid, &status, WNOHANG);
                if (db_rc == db.pid) {
                    db.started = false;
                    db.exit_status = status;
                    fail("DB_EXITED");
                }
                if (!db.started || !pid_matches(db.pid, db.start_time) ||
                    !unix_socket_ready(opt.socket_path))
                    fail("DB_UNAVAILABLE");
                pid_t auth_rc = ::waitpid(auth.pid, &status, WNOHANG);
                if (auth_rc == auth.pid) {
                    auth.started = false;
                    auth.exit_status = status;
                    close_child_proof_fd(auth);
                    state["auth_listener_state"] = "revoked";
                    fail("AUTH_EXITED");
                }
                if (!auth.started || !pid_matches(auth.pid, auth.start_time) ||
                    !verify_child_listener(auth, false)) {
                    close_child_proof_fd(auth);
                    state["auth_listener_state"] = "revoked";
                    fail("AUTH_LISTENER_REVOKED");
                }
            }
            state["world_state"] = "ready";
            state["world_listener_state"] = "verified";
            ensure_no_stop();
            state["state"] = "running";
            save_state(opt, state);
            append_log(opt.log_dir, "runtime ready");
            std::cout << "COMPANION_RUNTIME_READY" << std::endl;
        } catch (const Failure& failure) {
            std::string detail = failure.detail;
            if (detail.empty() && failure.code == "DB_EXITED")
                detail = child_exit_detail(db, world_log, query_errors);
            else if (detail.empty() && failure.code == "AUTH_EXITED")
                detail = child_exit_detail(auth, world_log, query_errors);
            else if (detail.empty() && failure.code == "WORLD_EXITED")
                detail = child_exit_detail(world, world_log, query_errors);
            std::string stop_error;
            try {
                stop_started();
            } catch (const Failure& stop_failure) {
                stop_error = stop_failure.code;
            }
            if (!stop_error.empty()) {
                state["last_error"] = stop_error;
                try {
                    save_state(opt, state);
                } catch (...) {
                }
                fail(stop_error);
            }
            std::string code = failure.code;
            if (code == "STOP_REQUESTED") {
                state["state"] = "stopped";
                state["last_error"] = "";
                clear_child_fields();
                save_state(opt, state);
                try {
                    cleanup_runtime_paths(opt, db_lease.held() ? db_lease.fd : -1);
                } catch (...) {
                }
                append_log(opt.log_dir, "stopped during startup");
                std::cout << "COMPANION_RUNTIME_STOPPED" << std::endl;
                return 0;
            }
            // No further attempt if it could not get its normal time.
            bool time_left = std::chrono::steady_clock::now() +
                    std::chrono::seconds(opt.startup_timeout +
                                         opt.restart_backoff) <= start_deadline;
            if (restarts_used >= opt.restart_attempts || !time_left) {
                state["state"] = "degraded";
                state["last_error"] = code;
                state["last_detail"] = detail;
                clear_child_fields();
                save_state(opt, state);
                append_log(opt.log_dir, "startup failed " + code +
                                            (detail.empty() ? "" : " " + detail));
                std::cerr << "code=" << code << std::endl;
                if (!detail.empty())
                    std::cerr << "detail=" << detail << std::endl;
                return 1;
            }
            ++restarts_used;
            state["restart_count"] = std::to_string(restarts_used);
            state["state"] = "starting";
            state["last_error"] = code;
            clear_child_fields();
            save_state(opt, state);
            append_log(opt.log_dir, "restart after startup failure " + code +
                                        (detail.empty() ? "" : " " + detail));
            if (!wait_restart_delay()) {
                state["state"] = "stopped";
                state["last_error"] = "";
                clear_child_fields();
                save_state(opt, state);
                append_log(opt.log_dir, "stopped during restart");
                std::cout << "COMPANION_RUNTIME_STOPPED" << std::endl;
                return 0;
            }
            continue;
        }

        int64_t last_activity_ms = monotonic_ms();
        int64_t last_heartbeat_ms = 0;
        PolicyState policy_state;
        while (!g_stop) {
            auto check_child = [&](Child& child) -> bool {
                int status = 0;
                pid_t rc = ::waitpid(child.pid, &status, WNOHANG);
                if (rc == child.pid) {
                    child.started = false;
                    child.exit_status = status;
                    failure_code = child.name == "db" ? "DB_EXITED" :
                                   child.name == "auth" ? "AUTH_EXITED" : "WORLD_EXITED";
                    failure_detail = child_exit_detail(child, world_log,
                                                       query_errors);
                    return true;
                }
                return false;
            };
            if (check_child(db) || check_child(auth) || check_child(world))
                break;
            auto check_listener = [&](Child& child) -> bool {
                if (!child.listener_registered || child.proof_fd < 0) {
                    failure_code = child.name == "auth" ? "AUTH_LISTENER_REVOKED"
                                                        : "WORLD_LISTENER_REVOKED";
                    state[child.name == "auth" ? "auth_listener_state"
                                               : "world_listener_state"] = "revoked";
                    return true;
                }
                pollfd pfd {};
                pfd.fd = child.proof_fd;
                pfd.events = POLLIN | POLLHUP | POLLERR;
                int rc = ::poll(&pfd, 1, 0);
                if (rc > 0 && (pfd.revents & (POLLIN | POLLHUP | POLLERR | POLLNVAL))) {
                    close_child_proof_fd(child);
                    failure_code = child.name == "auth" ? "AUTH_LISTENER_REVOKED"
                                                        : "WORLD_LISTENER_REVOKED";
                    state[child.name == "auth" ? "auth_listener_state"
                                               : "world_listener_state"] = "revoked";
                    return true;
                }
                if (rc < 0 && errno != EINTR) {
                    close_child_proof_fd(child);
                    failure_code = child.name == "auth" ? "AUTH_LISTENER_REVOKED"
                                                        : "WORLD_LISTENER_REVOKED";
                    state[child.name == "auth" ? "auth_listener_state"
                                               : "world_listener_state"] = "revoked";
                    return true;
                }
                return false;
            };
            if (check_listener(auth) || check_listener(world)) {
                // The channel of a server that dies closes a moment before
                // its exit can be collected. Then the exit is the cause.
                Child& child = failure_code == "AUTH_LISTENER_REVOKED" ? auth
                                                                       : world;
                if (listener_child_exited(child, 300)) {
                    failure_code = child.name == "auth" ? "AUTH_EXITED"
                                                        : "WORLD_EXITED";
                    failure_detail = child_exit_detail(child, world_log,
                                                       query_errors);
                }
                save_state(opt, state);
                break;
            }
            pollfd verify_poll {};
            verify_poll.fd = verify_fd;
            verify_poll.events = POLLIN;
            int verify_rc = ::poll(&verify_poll, 1, 0);
            if (verify_rc > 0 && (verify_poll.revents & POLLIN)) {
                int client_fd = ::accept(verify_fd, nullptr, nullptr);
                if (client_fd >= 0) {
                    ::fcntl(client_fd, F_SETFD, FD_CLOEXEC);
                    handle_verify_client(client_fd, verify_token, auth, world,
                                         failure_code);
                    ::close(client_fd);
                    if (!failure_code.empty()) {
                        if (failure_code == "AUTH_LISTENER_REVOKED")
                            state["auth_listener_state"] = "revoked";
                        else if (failure_code == "WORLD_LISTENER_REVOKED")
                            state["world_listener_state"] = "revoked";
                        save_state(opt, state);
                        break;
                    }
                }
            }
            int64_t now = monotonic_ms();
            update_activity(opt, now, last_activity_ms);
            PowerView power;
            if (!update_power(opt, now, power))
                power.state = "invalid";
            PolicyInput input;
            input.now_ms = now;
            input.world_ready = true;
            input.stopping = g_stop != 0;
            input.power = power;
            input.last_activity_ms =
                policy_cfg.idle_enabled ? last_activity_ms : -1;
            PolicyResult policy = evaluate_policy(policy_cfg, input, policy_state);
            bool changed = false;
            auto set_field = [&](const char* key, const std::string& value) {
                auto it = state.find(key);
                if (it == state.end() || it->second != value) {
                    state[key] = value;
                    changed = true;
                }
            };
            set_field("power_state", power.state);
            set_field("plugged", power.plugged >= 0 ? std::to_string(power.plugged) : "");
            set_field("battery_level", power.level >= 0 ? std::to_string(power.level) : "");
            set_field("power_save", power.power_save >= 0 ? std::to_string(power.power_save) : "");
            set_field("idle_timeout_ms",
                      std::to_string(policy_cfg.idle_enabled ? policy_cfg.idle_timeout_ms : 0));
            int64_t idle_ms = policy_cfg.idle_enabled
                                  ? std::max<int64_t>(0, now - last_activity_ms)
                                  : 0;
            set_field("idle_ms", std::to_string(idle_ms));
            set_field("policy_pending", policy_reason_name(policy.pending));
            set_field("policy_pending_ms", std::to_string(policy.pending_ms));
            if (now - last_heartbeat_ms >= 1000) {
                state["heartbeat_ms"] = std::to_string(now);
                state["memory_mb"] = memory_note(db.pid, auth.pid, world.pid);
                changed = true;
                last_heartbeat_ms = now;
            }
            if (changed)
                save_state(opt, state);
            if (policy.stop) {
                stop_reason = policy_reason_name(policy.reason);
                append_log(opt.log_dir, "policy stop " + stop_reason);
                break;
            }
            usleep(200000);
        }

        if (failure_code.empty())
            break;
        {
            std::string stop_error;
            try {
                stop_started();
            } catch (const Failure& stop_failure) {
                stop_error = stop_failure.code;
            }
            if (!stop_error.empty()) {
                state["last_error"] = stop_error;
                try {
                    save_state(opt, state);
                } catch (...) {
                }
                fail(stop_error);
            }
        }
        if (restarts_used >= opt.restart_attempts) {
            state["state"] = "degraded";
            state["last_error"] = failure_code;
            state["last_detail"] = failure_detail;
            clear_child_fields();
            save_state(opt, state);
            append_log(opt.log_dir, "service exited " + failure_code +
                                        (failure_detail.empty() ? "" : " " +
                                         failure_detail));
            std::cerr << "code=" << failure_code << std::endl;
            return 1;
        }
        ++restarts_used;
        start_deadline = std::chrono::steady_clock::now() + start_limit;
        state["restart_count"] = std::to_string(restarts_used);
        state["state"] = "starting";
        state["last_error"] = failure_code;
        clear_child_fields();
        save_state(opt, state);
        append_log(opt.log_dir, "restart after service exit " + failure_code +
                                    (failure_detail.empty() ? "" : " " +
                                     failure_detail));
        if (!wait_restart_delay()) {
            state["state"] = "stopped";
            state["last_error"] = "";
            clear_child_fields();
            save_state(opt, state);
            append_log(opt.log_dir, "stopped during restart");
            std::cout << "COMPANION_RUNTIME_STOPPED" << std::endl;
            return 0;
        }
    }

    if (stop_reason.empty())
        stop_reason = "signal";
    state["state"] = "stopping";
    state["stop_reason"] = stop_reason;
    state["restart_blocked"] = "0";
    save_state(opt, state);
    try {
        stop_child(world, opt.shutdown_timeout);
        stop_child(auth, opt.shutdown_timeout);
        stop_child(db, opt.shutdown_timeout);
    } catch (const Failure& stop_failure) {
        state["last_error"] = stop_failure.code;
        try {
            save_state(opt, state);
        } catch (...) {
        }
        throw;
    }
    try {
        cleanup_runtime_paths(opt, db_lease.held() ? db_lease.fd : -1);
    } catch (...) {
    }
    return finish_clean_stop();
}

static int status_command(const Options& opt)
{
    auto values = load_state(opt.run_dir / "runtime.state");
    if (values.empty()) {
        std::cout << "COMPANION_RUNTIME_STATUS state=stopped" << std::endl;
        return 0;
    }
    pid_t sup_pid = parse_pid(state_value(values, "supervisor_pid"));
    std::string sup_start = state_value(values, "supervisor_start");
    std::string state = state_value(values, "state", "unknown");
    if (state != "stopped" && state != "degraded" &&
        !pid_matches(sup_pid, sup_start))
        state = "stale";
    std::cout << "COMPANION_RUNTIME_STATUS state=" << state
              << " db=" << state_value(values, "db_state", "unknown")
              << " auth=" << state_value(values, "auth_state", "unknown")
              << " world=" << state_value(values, "world_state", "unknown");
    std::string reason = state_value(values, "stop_reason");
    if (!reason.empty() && reason != "none")
        std::cout << " stop_reason=" << reason;
    std::string blocked = state_value(values, "restart_blocked");
    if (!blocked.empty() && blocked != "0")
        std::cout << " restart_blocked=" << blocked;
    std::string power = state_value(values, "power_state");
    if (!power.empty() && power != "off")
        std::cout << " power_state=" << power;
    std::string error = state_value(values, "last_error");
    if (!error.empty())
        std::cout << " error=" << error;
    std::cout << std::endl;
    return 0;
}

static bool runtime_lock_held(const fs::path& run_dir)
{
    fs::path lock_path = run_dir / ".runtime.lock";
    int fd = ::open(lock_path.c_str(),
                    O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0)
        return true;
    struct stat st {};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) ||
        st.st_uid != ::geteuid()) {
        ::close(fd);
        return true;
    }
    if (::flock(fd, LOCK_EX | LOCK_NB) == 0) {
        ::flock(fd, LOCK_UN);
        ::close(fd);
        return false;
    }
    int saved = errno;
    ::close(fd);
    return saved == EWOULDBLOCK;
}

static int stop_command(const Options& opt)
{
    auto values = load_state(opt.run_dir / "runtime.state");
    pid_t sup_pid = parse_pid(state_value(values, "supervisor_pid"));
    std::string sup_start = state_value(values, "supervisor_start");
    if (values.empty() || sup_pid <= 0 || !pid_matches(sup_pid, sup_start)) {
        if (runtime_lock_held(opt.run_dir))
            fail("RUNTIME_STOP_PENDING");
        std::cout << "COMPANION_RUNTIME_NOT_RUNNING" << std::endl;
        return 0;
    }
    ::kill(sup_pid, SIGTERM);
    if (!wait_proc_gone(sup_pid, sup_start, opt.shutdown_timeout + 15))
        fail("STOP_TIMEOUT");
    auto after = load_state(opt.run_dir / "runtime.state");
    std::string final_state = state_value(after, "state");
    if (after.empty() || final_state != "stopped") {
        std::string error = state_value(after, "last_error");
        if (!error.empty())
            fail(error);
        fail("STOP_UNVERIFIED");
    }
    std::cout << "COMPANION_RUNTIME_STOPPED" << std::endl;
    return 0;
}

static void require_exec_path(const std::string& path, const char* code)
{
    if (path.empty() || path[0] != '/')
        fail(code);
    for (unsigned char c : path) {
        if (c == 0 || c < 0x20 || c == 0x7f)
            fail(code);
    }
}

static int exec_locked_command(int argc, char** argv)
{
    if (argc < 4)
        fail("USAGE");
    const std::string lock_path = argv[2];
    const std::string tool = argv[3];
    require_exec_path(lock_path, "EXEC_LOCK_PATH");
    require_exec_path(tool, "EXEC_TOOL_PATH");
    int fd = open(lock_path.c_str(),
                  O_WRONLY | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0)
        fail("EXEC_LOCK_OPEN");
    struct stat locked {};
    if (fstat(fd, &locked) != 0 || !S_ISREG(locked.st_mode)) {
        close(fd);
        fail("EXEC_LOCK_UNSAFE");
    }
    if (locked.st_uid != geteuid()) {
        close(fd);
        fail("EXEC_LOCK_OWNER");
    }
    struct flock request {};
    request.l_type = F_WRLCK;
    request.l_whence = SEEK_SET;
    request.l_start = 0;
    request.l_len = 0;
    request.l_pid = 0;
    if (fcntl(fd, F_OFD_SETLK, &request) != 0) {
        int saved = errno;
        close(fd);
        if (saved == EACCES || saved == EAGAIN)
            fail("EXEC_LOCK_BUSY");
        fail("EXEC_LOCK_FAILED");
    }
    struct stat current {};
    if (lstat(lock_path.c_str(), &current) != 0 ||
        !S_ISREG(current.st_mode) ||
        current.st_dev != locked.st_dev ||
        current.st_ino != locked.st_ino) {
        close(fd);
        fail("EXEC_LOCK_REPLACED");
    }
    int desc_flags = fcntl(fd, F_GETFD);
    if (desc_flags < 0 ||
        fcntl(fd, F_SETFD, desc_flags & ~FD_CLOEXEC) != 0) {
        close(fd);
        fail("EXEC_LOCK_FLAGS");
    }
    execv(tool.c_str(), &argv[3]);
    int saved = errno;
    close(fd);
    fail("EXEC_FAILED", std::strerror(saved));
    return 1;
}

int main(int argc, char** argv)
{
    try {
        if (argc >= 2 && std::string(argv[1]) == "exec-locked")
            return exec_locked_command(argc, argv);
        Options opt = parse_args(argc, argv);
        if (opt.command == "run")
            return run_command(opt);
        if (opt.command == "status")
            return status_command(opt);
        return stop_command(opt);
    } catch (const Failure& failure) {
        std::cerr << "code=" << failure.code << std::endl;
        if (!failure.detail.empty())
            std::cerr << "detail=" << failure.detail << std::endl;
        return 1;
    } catch (...) {
        std::cerr << "code=INTERNAL_ERROR" << std::endl;
        return 1;
    }
}
