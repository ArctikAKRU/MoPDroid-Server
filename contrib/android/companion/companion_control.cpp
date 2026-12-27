#include <algorithm>
#include <atomic>
#include <cctype>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <fcntl.h>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <map>
#include <mutex>
#include <optional>
#include <poll.h>
#include <set>
#include <sstream>
#include <string>
#include <sys/file.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <thread>
#include <unistd.h>
#include <vector>
#include <netinet/in.h>
#include <arpa/inet.h>
#if defined(__linux__)
#include <sys/random.h>
#endif

#include "companion_game_data.hpp"

namespace fs = std::filesystem;
using companion_game_data::Json;
using companion_game_data::JsonParser;
using companion_game_data::JsonParseError;
using companion_game_data::emit_canonical_json;
using companion_game_data::sha256_bytes;

namespace {

constexpr int CONTRACT_VERSION = 1;
constexpr const char* SERVER_VERSION = "0.1.0";
constexpr const char* PAIRINGS_SCHEMA = "loa-control-pairings/v1";
constexpr const char* CLIENTS_SCHEMA = "loa-control-clients/v1";
constexpr const char* ENDPOINT_SCHEMA = "loa-control-endpoint/v1";
constexpr const char* PAIR_FAILURES_SCHEMA = "loa-control-pair-failures/v1";
constexpr const char* PAIR_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
constexpr size_t MAX_BODY = 4096;
constexpr int IDEMPOTENCY_TTL = 600;
constexpr int PAIR_RATE_LIMIT = 5;
constexpr int PAIR_RATE_WINDOW = 60;
constexpr double CONTROL_LOCK_TIMEOUT = 2.0;

struct Failure {
    std::string code;
};

[[noreturn]] void fail(const std::string& code)
{
    throw Failure{code};
}

struct ControlError {
    int status;
    std::string code;
    std::string message;
    bool retryable = false;
    std::map<std::string, std::string> headers;
};

[[noreturn]] void raise(int status, const char* code, const char* message,
                        bool retryable = false,
                        std::map<std::string, std::string> headers = {})
{
    throw ControlError{status, code, message, retryable, std::move(headers)};
}

volatile sig_atomic_t g_stop_signal = 0;

void on_stop(int)
{
    g_stop_signal = 1;
}

Json jstr(const std::string& value)
{
    Json j;
    j.type = Json::Type::String;
    j.text = value;
    return j;
}

Json jint(int64_t value)
{
    Json j;
    j.type = Json::Type::Int;
    j.integer = value;
    return j;
}

Json jbool(bool value)
{
    Json j;
    j.type = Json::Type::Bool;
    j.boolean = value;
    return j;
}

Json jnull()
{
    return Json{};
}

Json jobject()
{
    Json j;
    j.type = Json::Type::Object;
    return j;
}

Json jarray()
{
    Json j;
    j.type = Json::Type::Array;
    return j;
}

void put(Json& obj, const std::string& key, Json value)
{
    obj.object[key] = std::move(value);
}

std::string dump_json(const Json& value)
{
    std::string out;
    emit_canonical_json(value, out);
    return out;
}

std::optional<Json> parse_json(const std::string& text)
{
    try {
        JsonParser parser(text);
        return parser.parse_document();
    } catch (const JsonParseError&) {
        return std::nullopt;
    } catch (const companion_game_data::Error&) {
        return std::nullopt;
    }
}

std::string trim(const std::string& value)
{
    size_t start = 0;
    size_t end = value.size();
    while (start < end && std::isspace(static_cast<unsigned char>(value[start])))
        ++start;
    while (end > start && std::isspace(static_cast<unsigned char>(value[end - 1])))
        --end;
    return value.substr(start, end - start);
}

bool allowed_state_name(const std::string& value)
{
    return value == "stopped" || value == "starting" || value == "running" ||
           value == "stopping" || value == "degraded" ||
           value == "unverified" || value == "unknown";
}

bool allowed_readiness_status(const std::string& value)
{
    return value == "pass" || value == "warn" || value == "fail";
}

bool valid_item_id(const std::string& value)
{
    if (value.empty() || value.size() > 64)
        return false;
    for (unsigned char c : value) {
        if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_'))
            return false;
    }
    return true;
}

bool valid_error_code(const std::string& value)
{
    if (value.empty() || value.size() > 64)
        return false;
    for (unsigned char c : value) {
        if (!((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_'))
            return false;
    }
    return true;
}

void random_bytes(uint8_t* out, size_t length)
{
    size_t done = 0;
#if defined(__linux__)
    while (done < length) {
        ssize_t n = ::getrandom(out + done, length - done, 0);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            break;
        done += static_cast<size_t>(n);
    }
#endif
    if (done < length) {
        int fd = ::open("/dev/urandom", O_RDONLY | O_CLOEXEC);
        if (fd < 0)
            fail("RANDOM_FAILED");
        while (done < length) {
            ssize_t n = ::read(fd, out + done, length - done);
            if (n < 0 && errno == EINTR)
                continue;
            if (n <= 0) {
                ::close(fd);
                fail("RANDOM_FAILED");
            }
            done += static_cast<size_t>(n);
        }
        ::close(fd);
    }
}

std::string random_hex(size_t bytes)
{
    std::vector<uint8_t> data(bytes);
    random_bytes(data.data(), data.size());
    static const char* hex = "0123456789abcdef";
    std::string out;
    out.reserve(bytes * 2);
    for (uint8_t byte : data) {
        out.push_back(hex[byte >> 4]);
        out.push_back(hex[byte & 0xf]);
    }
    return out;
}

std::string random_token(size_t bytes)
{
    std::vector<uint8_t> data(bytes);
    random_bytes(data.data(), data.size());
    static const char* alphabet =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    std::string out;
    out.reserve((bytes * 4 + 2) / 3);
    size_t i = 0;
    while (i + 3 <= bytes) {
        uint32_t value = (static_cast<uint32_t>(data[i]) << 16) |
                         (static_cast<uint32_t>(data[i + 1]) << 8) |
                         static_cast<uint32_t>(data[i + 2]);
        out.push_back(alphabet[(value >> 18) & 63]);
        out.push_back(alphabet[(value >> 12) & 63]);
        out.push_back(alphabet[(value >> 6) & 63]);
        out.push_back(alphabet[value & 63]);
        i += 3;
    }
    size_t rem = bytes - i;
    if (rem == 1) {
        uint32_t value = static_cast<uint32_t>(data[i]) << 16;
        out.push_back(alphabet[(value >> 18) & 63]);
        out.push_back(alphabet[(value >> 12) & 63]);
    } else if (rem == 2) {
        uint32_t value = (static_cast<uint32_t>(data[i]) << 16) |
                         (static_cast<uint32_t>(data[i + 1]) << 8);
        out.push_back(alphabet[(value >> 18) & 63]);
        out.push_back(alphabet[(value >> 12) & 63]);
        out.push_back(alphabet[(value >> 6) & 63]);
    }
    return out;
}

std::string random_pair_code()
{
    uint8_t random[8];
    random_bytes(random, sizeof(random));
    std::string out;
    const size_t alphabet_size = std::strlen(PAIR_ALPHABET);
    for (size_t i = 0; i < 8; ++i)
        out.push_back(PAIR_ALPHABET[random[i] % alphabet_size]);
    return out;
}

bool constant_time_equal(const std::string& a, const std::string& b)
{
    if (a.size() != b.size())
        return false;
    unsigned char diff = 0;
    for (size_t i = 0; i < a.size(); ++i)
        diff |= static_cast<unsigned char>(a[i] ^ b[i]);
    return diff == 0;
}

int64_t now_epoch()
{
    return static_cast<int64_t>(::time(nullptr));
}

double monotonic_seconds()
{
    using namespace std::chrono;
    return duration<double>(steady_clock::now().time_since_epoch()).count();
}

std::string iso_utc_now()
{
    time_t t = ::time(nullptr);
    struct tm tm {};
    ::gmtime_r(&t, &tm);
    char buffer[32];
    std::strftime(buffer, sizeof(buffer), "%Y-%m-%dT%H:%M:%SZ", &tm);
    return buffer;
}

bool valid_label(const std::string& label)
{
    if (label.empty() || label.size() > 64)
        return false;
    for (unsigned char c : label) {
        if (!(std::isalnum(c) || c == '.' || c == '_' || c == '-' || c == ' '))
            return false;
    }
    return true;
}

bool valid_idempotency_key(const std::string& key)
{
    if (key.empty() || key.size() > 128)
        return false;
    for (unsigned char c : key) {
        if (!(std::isalnum(c) || c == '.' || c == '_' || c == ':' || c == '-'))
            return false;
    }
    return true;
}

void fsync_dir(const fs::path& dir)
{
    int fd = ::open(dir.c_str(), O_RDONLY | O_CLOEXEC | O_DIRECTORY);
    if (fd < 0)
        fail("FSYNC_FAILED");
    int rc = ::fsync(fd);
    ::close(fd);
    if (rc != 0)
        fail("FSYNC_FAILED");
}

fs::path ensure_control_dir(const fs::path& control_dir)
{
    struct stat st {};
    if (::lstat(control_dir.c_str(), &st) != 0) {
        std::error_code ec;
        fs::create_directories(control_dir, ec);
        if (ec || ::lstat(control_dir.c_str(), &st) != 0)
            raise(500, "CONTROL_DIR_INVALID", "control directory unavailable");
    }
    if (S_ISLNK(st.st_mode) || !S_ISDIR(st.st_mode))
        raise(500, "CONTROL_DIR_INVALID", "control directory must be a real directory");
    int fd = ::open(control_dir.c_str(), O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0)
        raise(500, "CONTROL_DIR_INVALID", "control directory cannot be opened safely");
    struct stat fst {};
    if (::fstat(fd, &fst) != 0 || !S_ISDIR(fst.st_mode) ||
        fst.st_uid != ::geteuid()) {
        ::close(fd);
        raise(500, "CONTROL_DIR_INVALID", "control directory ownership invalid");
    }
    if ((fst.st_mode & 0777) & 0077)
        ::fchmod(fd, 0700);
    ::close(fd);
    std::error_code ec;
    fs::path canonical = fs::weakly_canonical(control_dir, ec);
    if (ec)
        canonical = control_dir;
    return canonical;
}

void write_atomic(const fs::path& path, const std::string& data, mode_t mode = 0600)
{
    ensure_control_dir(path.parent_path());
    fs::path tmp = path;
    tmp += ".tmp." + std::to_string(::getpid()) + "." + random_hex(4);
    int fd = ::open(tmp.c_str(),
                    O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, mode);
    if (fd < 0)
        fail("WRITE_FAILED");
    try {
        if (::fchmod(fd, mode) != 0)
            fail("WRITE_FAILED");
        size_t done = 0;
        while (done < data.size()) {
            ssize_t n = ::write(fd, data.data() + done, data.size() - done);
            if (n < 0 && errno == EINTR)
                continue;
            if (n <= 0)
                fail("WRITE_FAILED");
            done += static_cast<size_t>(n);
        }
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

std::optional<Json> load_json_optional(const fs::path& path, const char* corrupt_code)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0)
        return std::nullopt;
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
        raise(500, corrupt_code, "control state unreadable");
    std::string raw;
    try {
        raw = companion_game_data::read_safe_file(path, 8 * 1024 * 1024, corrupt_code);
    } catch (const companion_game_data::Error&) {
        raise(500, corrupt_code, "control state unreadable");
    }
    auto parsed = parse_json(raw);
    if (!parsed || parsed->type != Json::Type::Object)
        raise(500, corrupt_code, "control state unreadable");
    return parsed;
}

struct ControlLock {
    fs::path dir;
    int fd = -1;

    explicit ControlLock(const fs::path& control_dir) : dir(control_dir) {}

    void lock()
    {
        ensure_control_dir(dir);
        fs::path lock_path = dir / ".control.lock";
        fd = ::open(lock_path.c_str(),
                    O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0600);
        if (fd < 0)
            raise(500, "LOCK_FAILED", "control lock unavailable");
        struct stat st {};
        if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
            ::close(fd);
            fd = -1;
            raise(500, "LOCK_FAILED", "control lock is not a regular file");
        }
        double deadline = monotonic_seconds() + CONTROL_LOCK_TIMEOUT;
        for (;;) {
            if (::flock(fd, LOCK_EX | LOCK_NB) == 0)
                break;
            if (errno != EACCES && errno != EAGAIN) {
                ::close(fd);
                fd = -1;
                raise(500, "LOCK_FAILED", "control lock failed");
            }
            if (monotonic_seconds() >= deadline) {
                ::close(fd);
                fd = -1;
                raise(503, "CONTROL_BUSY", "control state busy", true,
                      {{"Retry-After", "1"}});
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(20));
        }
    }

    ~ControlLock()
    {
        if (fd >= 0) {
            ::flock(fd, LOCK_UN);
            ::close(fd);
        }
    }
};

struct Pairing {
    std::string id;
    std::string code_hash;
    std::string label;
    std::vector<std::string> scopes;
    int64_t expires_at = 0;
    int64_t created_at = 0;
};

struct Client {
    std::string client_id;
    std::string token_hash;
    std::string label;
    std::vector<std::string> scopes;
    int64_t created_at = 0;
};

std::vector<std::string> parse_scopes(const Json& value)
{
    std::vector<std::string> out;
    if (value.type != Json::Type::Array)
        return out;
    for (const auto& item : value.array) {
        if (item.type == Json::Type::String &&
            (item.text == "read" || item.text == "control"))
            out.push_back(item.text);
    }
    return out;
}

Json scopes_json_value(const std::vector<std::string>& scopes)
{
    Json array = jarray();
    for (const auto& scope : scopes)
        array.array.push_back(jstr(scope));
    return array;
}

Json load_pairings_json(const fs::path& dir)
{
    auto parsed = load_json_optional(dir / "pairings.json", "STATE_CORRUPT");
    if (!parsed)
        return jobject();
    std::string schema;
    auto it = parsed->object.find("schema");
    if (it != parsed->object.end() && it->second.type == Json::Type::String)
        schema = it->second.text;
    if (schema != PAIRINGS_SCHEMA)
        return jobject();
    return *parsed;
}

Json load_clients_json(const fs::path& dir)
{
    auto parsed = load_json_optional(dir / "clients.json", "STATE_CORRUPT");
    if (!parsed)
        return jobject();
    return *parsed;
}

Json load_pair_failures_json(const fs::path& dir)
{
    auto parsed = load_json_optional(dir / "pair-failures.json", "STATE_CORRUPT");
    if (!parsed)
        return jobject();
    return *parsed;
}

std::vector<int64_t> active_pair_attempts(const Json& data, int64_t now)
{
    std::vector<int64_t> out;
    auto it = data.object.find("attempts");
    if (it == data.object.end() || it->second.type != Json::Type::Array)
        return out;
    for (const auto& item : it->second.array) {
        if (item.type == Json::Type::Int && item.integer > now - PAIR_RATE_WINDOW)
            out.push_back(item.integer);
    }
    return out;
}

void save_pair_attempts(const fs::path& dir, const std::vector<int64_t>& attempts)
{
    Json root = jobject();
    put(root, "schema", jstr(PAIR_FAILURES_SCHEMA));
    Json array = jarray();
    for (int64_t value : attempts)
        array.array.push_back(jint(value));
    put(root, "attempts", std::move(array));
    try {
        write_atomic(dir / "pair-failures.json", dump_json(root) + "\n");
    } catch (const Failure&) {
    }
}

std::pair<std::string, int64_t> create_pairing(const fs::path& control_dir,
                                               const std::string& scope,
                                               const std::string& label,
                                               int ttl)
{
    std::vector<std::string> scopes;
    if (scope == "read")
        scopes = {"read"};
    else if (scope == "control")
        scopes = {"read", "control"};
    else
        raise(400, "INVALID_SCOPE", "scope must be read or control");
    std::string actual_label = label;
    if (actual_label.empty())
        actual_label = "client";
    else if (!valid_label(actual_label))
        raise(400, "INVALID_LABEL", "invalid client label");
    if (ttl < 10 || ttl > 600)
        raise(400, "INVALID_TTL", "ttl must be 10..600 seconds");
    std::string code = random_pair_code();
    int64_t now = now_epoch();
    fs::path dir = ensure_control_dir(control_dir);
    ControlLock lock(dir);
    lock.lock();
    Json data = load_pairings_json(dir);
    Json active = jarray();
    auto it = data.object.find("pairings");
    if (it != data.object.end() && it->second.type == Json::Type::Array) {
        for (const auto& entry : it->second.array) {
            if (entry.type != Json::Type::Object)
                continue;
            auto expires = entry.object.find("expires_at");
            if (expires != entry.object.end() &&
                expires->second.type == Json::Type::Int &&
                expires->second.integer > now)
                active.array.push_back(entry);
        }
    }
    Json entry = jobject();
    put(entry, "id", jstr(random_hex(8)));
    put(entry, "code_hash", jstr(sha256_bytes(code)));
    put(entry, "label", jstr(actual_label));
    put(entry, "scopes", scopes_json_value(scopes));
    put(entry, "expires_at", jint(now + ttl));
    put(entry, "created_at", jint(now));
    active.array.push_back(entry);
    Json root = jobject();
    put(root, "schema", jstr(PAIRINGS_SCHEMA));
    put(root, "pairings", std::move(active));
    write_atomic(dir / "pairings.json", dump_json(root) + "\n");
    ::chmod(dir.c_str(), 0700);
    return {code, now + ttl};
}

bool revoke_client(const fs::path& control_dir, const std::string& client_id)
{
    fs::path dir = ensure_control_dir(control_dir);
    ControlLock lock(dir);
    lock.lock();
    Json data = load_clients_json(dir);
    Json kept = jarray();
    bool removed = false;
    auto it = data.object.find("clients");
    if (it != data.object.end() && it->second.type == Json::Type::Array) {
        for (const auto& client : it->second.array) {
            if (client.type != Json::Type::Object)
                continue;
            auto id = client.object.find("client_id");
            if (id != client.object.end() && id->second.type == Json::Type::String &&
                id->second.text == client_id) {
                removed = true;
                continue;
            }
            kept.array.push_back(client);
        }
    }
    if (!removed)
        return false;
    Json root = jobject();
    put(root, "schema", jstr(CLIENTS_SCHEMA));
    put(root, "clients", std::move(kept));
    write_atomic(dir / "clients.json", dump_json(root) + "\n");
    return true;
}

struct ServiceStatus {
    std::string name;
    std::string state;
    bool ready = false;
};

struct StackStatus {
    std::string state = "unknown";
    std::string database_state = "unknown";
    std::string last_error;
    std::vector<ServiceStatus> services;
    int64_t shutdown_timeout_seconds = 15;
};

struct BackendResult {
    bool ok = false;
    int exit_code = -1;
    bool overflow = false;
    std::string out;
    std::string err;
};

BackendResult run_backend_helper(const fs::path& helper,
                                 const std::vector<std::string>& args,
                                 int timeout_ms,
                                 std::atomic<pid_t>* active_pid)
{
    BackendResult result;
    if (helper.empty() || helper.string().empty() || helper.string()[0] != '/') {
        result.err = "BACKEND_UNCONFIGURED";
        return result;
    }
    struct stat st {};
    if (::lstat(helper.c_str(), &st) != 0 || !S_ISREG(st.st_mode) ||
        ::access(helper.c_str(), X_OK) != 0) {
        result.err = "BACKEND_UNAVAILABLE";
        return result;
    }
    int out_pipe[2] = {-1, -1};
    int err_pipe[2] = {-1, -1};
    if (::pipe(out_pipe) != 0 || ::pipe(err_pipe) != 0) {
        if (out_pipe[0] >= 0) { ::close(out_pipe[0]); ::close(out_pipe[1]); }
        if (err_pipe[0] >= 0) { ::close(err_pipe[0]); ::close(err_pipe[1]); }
        result.err = "PIPE_FAILED";
        return result;
    }
    pid_t pid = ::fork();
    if (pid < 0) {
        ::close(out_pipe[0]); ::close(out_pipe[1]);
        ::close(err_pipe[0]); ::close(err_pipe[1]);
        result.err = "FORK_FAILED";
        return result;
    }
    if (pid == 0) {
        ::prctl(PR_SET_PDEATHSIG, SIGTERM);
        ::setpgid(0, 0);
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
        argv.push_back(const_cast<char*>(helper.c_str()));
        for (const auto& arg : args)
            argv.push_back(const_cast<char*>(arg.c_str()));
        argv.push_back(nullptr);
        ::execv(helper.c_str(), argv.data());
        _exit(127);
    }
    if (active_pid)
        active_pid->store(pid);
    ::close(out_pipe[1]);
    ::close(err_pipe[1]);
    struct pollfd fds[2];
    fds[0].fd = out_pipe[0];
    fds[0].events = POLLIN;
    fds[1].fd = err_pipe[0];
    fds[1].events = POLLIN;
    bool out_open = true;
    bool err_open = true;
    double deadline = monotonic_seconds() + timeout_ms / 1000.0;
    int status = 0;
    bool reaped = false;
    bool timed_out = false;
    while (out_open || err_open || !reaped) {
        if (!reaped) {
            pid_t rc = ::waitpid(pid, &status, WNOHANG);
            if (rc == pid)
                reaped = true;
        }
        if (!out_open && !err_open && reaped)
            break;
        if (monotonic_seconds() > deadline) {
            timed_out = true;
            ::kill(-pid, SIGKILL);
            ::kill(pid, SIGKILL);
            if (!reaped)
                ::waitpid(pid, &status, 0);
            break;
        }
        int fds_left = 0;
        if (out_open)
            fds[fds_left++] = fds[0];
        if (err_open)
            fds[fds_left++] = fds[1];
        int prc = fds_left > 0 ? ::poll(fds, static_cast<nfds_t>(fds_left), 50) : 0;
        if (prc > 0) {
            constexpr size_t MAX_OUT = 1024 * 1024;
            constexpr size_t MAX_ERR = 256 * 1024;
            char buffer[4096];
            if (out_open && (fds[0].revents & (POLLIN | POLLHUP | POLLERR))) {
                ssize_t n = ::read(out_pipe[0], buffer, sizeof(buffer));
                if (n > 0) {
                    if (result.out.size() < MAX_OUT) {
                        size_t take = std::min(static_cast<size_t>(n),
                                               MAX_OUT - result.out.size());
                        result.out.append(buffer, take);
                        if (take < static_cast<size_t>(n))
                            result.overflow = true;
                    } else {
                        result.overflow = true;
                    }
                } else if (n == 0)
                    out_open = false;
            }
            if (err_open && (fds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
                ssize_t n = ::read(err_pipe[0], buffer, sizeof(buffer));
                if (n > 0) {
                    if (result.err.size() < MAX_ERR) {
                        size_t take = std::min(static_cast<size_t>(n),
                                               MAX_ERR - result.err.size());
                        result.err.append(buffer, take);
                    }
                } else if (n == 0)
                    err_open = false;
            }
        }
    }
    ::close(out_pipe[0]);
    ::close(err_pipe[0]);
    if (active_pid)
        active_pid->store(0);
    if (timed_out)
        result.err += "BACKEND_TIMEOUT";
    if (WIFEXITED(status))
        result.exit_code = WEXITSTATUS(status);
    else if (WIFSIGNALED(status))
        result.exit_code = 128 + WTERMSIG(status);
    else
        result.exit_code = -1;
    result.ok = result.exit_code == 0 && !timed_out;
    return result;
}

class AppState : public std::enable_shared_from_this<AppState> {
public:
    AppState(fs::path control_dir, fs::path backend_helper, int readiness_cache_seconds,
             int idle_timeout_seconds, int shutdown_timeout_seconds)
        : control_dir_(ensure_control_dir(control_dir)),
          backend_helper_(std::move(backend_helper)),
          readiness_cache_seconds_(readiness_cache_seconds),
          idle_timeout_seconds_(idle_timeout_seconds),
          shutdown_timeout_seconds_(shutdown_timeout_seconds)
    {
        last_activity_.store(monotonic_seconds());
        idle_thread_ = std::thread([this]() { idle_loop(); });
    }

    ~AppState()
    {
        stop_event_ = true;
        if (idle_thread_.joinable())
            idle_thread_.join();
        pid_t pid = active_pid_.load();
        if (pid > 0) {
            ::kill(-pid, SIGTERM);
            ::kill(pid, SIGTERM);
        }
    }

    void shutdown()
    {
        stop_event_ = true;
        if (idle_thread_.joinable())
            idle_thread_.join();
        {
            std::lock_guard<std::mutex> guard(lifecycle_lock_);
            shutting_down_ = true;
        }
        pid_t pid = active_pid_.load();
        if (pid > 0) {
            ::kill(-pid, SIGTERM);
            ::kill(pid, SIGTERM);
        }
        std::unique_lock<std::mutex> guard(lifecycle_lock_);
        if (!lifecycle_cv_.wait_for(guard, std::chrono::seconds(2),
                                    [&]() { return active_ops_ == 0; })) {
            pid = active_pid_.load();
            if (pid > 0) {
                ::kill(-pid, SIGKILL);
                ::kill(pid, SIGKILL);
            }
            lifecycle_cv_.wait_for(guard, std::chrono::seconds(2),
                                   [&]() { return active_ops_ == 0; });
        }
        lifecycle_cv_.wait_for(guard, std::chrono::seconds(2),
                               [&]() { return active_clients_ == 0; });
    }

    void client_started()
    {
        std::lock_guard<std::mutex> guard(lifecycle_lock_);
        ++active_clients_;
    }

    void client_finished()
    {
        {
            std::lock_guard<std::mutex> guard(lifecycle_lock_);
            --active_clients_;
        }
        lifecycle_cv_.notify_all();
    }

    const fs::path& control_dir() const { return control_dir_; }
    int idle_timeout_seconds() const { return idle_timeout_seconds_; }

    void log(const std::string& line)
    {
        std::lock_guard<std::mutex> guard(log_lock_);
        int fd = ::open((control_dir_ / "control.log").c_str(),
                        O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC | O_NOFOLLOW, 0600);
        if (fd < 0)
            return;
        std::string entry = iso_utc_now() + " " + line + "\n";
        size_t done = 0;
        while (done < entry.size()) {
            ssize_t n = ::write(fd, entry.data() + done, entry.size() - done);
            if (n > 0)
                done += static_cast<size_t>(n);
            else
                break;
        }
        ::close(fd);
    }

    void touch()
    {
        last_activity_.store(monotonic_seconds());
    }

    StackStatus stack_status()
    {
        BackendResult res = run_backend_helper(
            backend_helper_, {"status"}, 10000, nullptr);
        StackStatus status;
        status.shutdown_timeout_seconds = shutdown_timeout_seconds_;
        auto invalid = [&]() {
            StackStatus bad;
            bad.shutdown_timeout_seconds = shutdown_timeout_seconds_;
            bad.state = "degraded";
            bad.database_state = "degraded";
            bad.last_error = "BACKEND_STATUS_INVALID";
            return bad;
        };
        if (!res.ok || res.overflow) {
            StackStatus bad;
            bad.shutdown_timeout_seconds = shutdown_timeout_seconds_;
            bad.state = "degraded";
            bad.database_state = "degraded";
            bad.last_error = "BACKEND_STATUS_FAILED";
            return bad;
        }
        auto parsed = parse_json(res.out);
        if (!parsed || parsed->type != Json::Type::Object)
            return invalid();
        auto state = parsed->object.find("state");
        if (state == parsed->object.end() ||
            state->second.type != Json::Type::String ||
            !allowed_state_name(state->second.text))
            return invalid();
        status.state = state->second.text;
        auto database = parsed->object.find("database");
        if (database == parsed->object.end() ||
            database->second.type != Json::Type::Object)
            return invalid();
        auto dbstate = database->second.object.find("state");
        if (dbstate == database->second.object.end() ||
            dbstate->second.type != Json::Type::String ||
            !allowed_state_name(dbstate->second.text))
            return invalid();
        status.database_state = dbstate->second.text;
        auto services = parsed->object.find("services");
        if (services == parsed->object.end() ||
            services->second.type != Json::Type::Array)
            return invalid();
        std::set<std::string> seen;
        for (const auto& svc : services->second.array) {
            if (svc.type != Json::Type::Object)
                return invalid();
            auto name = svc.object.find("name");
            auto svc_state = svc.object.find("state");
            auto ready = svc.object.find("ready");
            if (name == svc.object.end() ||
                name->second.type != Json::Type::String ||
                (name->second.text != "auth" && name->second.text != "world") ||
                seen.count(name->second.text))
                return invalid();
            if (svc_state == svc.object.end() ||
                svc_state->second.type != Json::Type::String ||
                !allowed_state_name(svc_state->second.text))
                return invalid();
            if (ready == svc.object.end() ||
                ready->second.type != Json::Type::Bool)
                return invalid();
            seen.insert(name->second.text);
            ServiceStatus item;
            item.name = name->second.text;
            item.state = svc_state->second.text;
            item.ready = ready->second.boolean;
            status.services.push_back(item);
        }
        if (seen.size() != 2 || !seen.count("auth") || !seen.count("world"))
            return invalid();
        auto last_error = parsed->object.find("last_error");
        if (last_error != parsed->object.end()) {
            if (last_error->second.type == Json::Type::String)
                status.last_error = last_error->second.text;
            else if (last_error->second.type != Json::Type::Null)
                return invalid();
        }
        auto shutdown = parsed->object.find("shutdown_timeout_seconds");
        if (shutdown != parsed->object.end()) {
            if (shutdown->second.type != Json::Type::Int ||
                shutdown->second.integer < 1 ||
                shutdown->second.integer > 3600)
                return invalid();
            status.shutdown_timeout_seconds = shutdown->second.integer;
        }
        return status;
    }

    Json readiness()
    {
        StackStatus status = stack_status();
        std::string state_key = status.state + "|" + status.last_error;
        double now = monotonic_seconds();
        {
            std::lock_guard<std::mutex> guard(readiness_lock_);
            if (readiness_cache_valid_ && readiness_cache_seconds_ > 0 &&
                now - readiness_cache_time_ <= readiness_cache_seconds_ &&
                readiness_cache_state_ == state_key)
                return readiness_cache_;
        }
        BackendResult res = run_backend_helper(
            backend_helper_, {"readiness"}, 30000, nullptr);
        Json result = jobject();
        put(result, "schema", jstr("loa-readiness/v1"));
        Json items = jarray();
        auto add_item = [&](const std::string& id, const std::string& item_status,
                            const std::string& code,
                            const std::string& detail = std::string()) {
            Json item = jobject();
            put(item, "id", jstr(id));
            put(item, "status", jstr(item_status));
            put(item, "code", jstr(code));
            if (!detail.empty())
                put(item, "detail", jstr(detail));
            items.array.push_back(item);
        };
        if (!res.ok || res.overflow) {
            add_item("configuration", "fail", "BACKEND_READINESS_FAILED");
        } else {
            auto parsed = parse_json(res.out);
            bool valid = parsed && parsed->type == Json::Type::Object &&
                         parsed->object.find("items") != parsed->object.end() &&
                         parsed->object.at("items").type == Json::Type::Array;
            std::vector<Json> clean_items;
            if (valid) {
                std::set<std::string> ids;
                for (const auto& entry :
                     parsed->object.at("items").array) {
                    if (entry.type != Json::Type::Object) {
                        valid = false;
                        break;
                    }
                    auto id = entry.object.find("id");
                    auto item_status = entry.object.find("status");
                    auto code = entry.object.find("code");
                    auto detail = entry.object.find("detail");
                    if (id == entry.object.end() ||
                        id->second.type != Json::Type::String ||
                        !valid_item_id(id->second.text) ||
                        id->second.text == "auth_service" ||
                        id->second.text == "world_service" ||
                        ids.count(id->second.text)) {
                        valid = false;
                        break;
                    }
                    if (item_status == entry.object.end() ||
                        item_status->second.type != Json::Type::String ||
                        !allowed_readiness_status(item_status->second.text)) {
                        valid = false;
                        break;
                    }
                    if (code == entry.object.end() ||
                        code->second.type != Json::Type::String ||
                        !valid_error_code(code->second.text)) {
                        valid = false;
                        break;
                    }
                    if (detail != entry.object.end() &&
                        detail->second.type != Json::Type::String) {
                        valid = false;
                        break;
                    }
                    ids.insert(id->second.text);
                    Json item = jobject();
                    put(item, "id", id->second);
                    put(item, "status", item_status->second);
                    put(item, "code", code->second);
                    if (detail != entry.object.end())
                        put(item, "detail", detail->second);
                    clean_items.push_back(std::move(item));
                }
            }
            if (!valid) {
                add_item("configuration", "fail", "BACKEND_READINESS_INVALID");
            } else {
                for (const auto& item : clean_items)
                    items.array.push_back(item);
            }
        }
        if (status.last_error == "BACKEND_STATUS_FAILED" ||
            status.last_error == "BACKEND_STATUS_INVALID")
            add_item("backend_status", "fail", status.last_error);
        for (const auto& svc : status.services) {
            Json item = jobject();
            put(item, "id", jstr(svc.name + "_service"));
            bool running = svc.state == "running";
            if (running && svc.ready) {
                put(item, "status", jstr("pass"));
                put(item, "code", jstr("OK"));
            } else {
                put(item, "status", jstr("fail"));
                put(item, "code", jstr(running ? "SERVICE_NOT_READY"
                                               : "SERVICE_NOT_RUNNING"));
            }
            items.array.push_back(item);
        }
        put(result, "items", items);
        int pass = 0;
        int warn = 0;
        int failed = 0;
        for (const auto& item : items.array) {
            if (item.type != Json::Type::Object)
                continue;
            auto st = item.object.find("status");
            if (st == item.object.end() || st->second.type != Json::Type::String)
                continue;
            if (st->second.text == "pass")
                ++pass;
            else if (st->second.text == "warn")
                ++warn;
            else if (st->second.text == "fail")
                ++failed;
        }
        Json counts = jobject();
        put(counts, "pass", jint(pass));
        put(counts, "warn", jint(warn));
        put(counts, "fail", jint(failed));
        put(result, "counts", counts);
        put(result, "ready", jbool(failed == 0));
        put(result, "checked_at", jstr(iso_utc_now()));
        {
            std::lock_guard<std::mutex> guard(readiness_lock_);
            readiness_cache_ = result;
            readiness_cache_time_ = now;
            readiness_cache_state_ = state_key;
            readiness_cache_valid_ = true;
        }
        return result;
    }

    Json last_readiness_summary()
    {
        std::lock_guard<std::mutex> guard(readiness_lock_);
        if (!readiness_cache_valid_)
            return jnull();
        Json out = jobject();
        auto ready = readiness_cache_.object.find("ready");
        put(out, "ready", ready != readiness_cache_.object.end() &&
                                  ready->second.type == Json::Type::Bool
                              ? jbool(ready->second.boolean)
                              : jbool(false));
        auto checked = readiness_cache_.object.find("checked_at");
        put(out, "checked_at", checked != readiness_cache_.object.end() &&
                                       checked->second.type == Json::Type::String
                                   ? jstr(checked->second.text)
                                   : jnull());
        return out;
    }

    Json operation_summary()
    {
        std::lock_guard<std::mutex> guard(op_lock_);
        const Operation* op = active_ ? &active_op_ : (has_last_ ? &last_op_ : nullptr);
        if (!op)
            return jnull();
        Json out = jobject();
        put(out, "id", jstr(op->id));
        put(out, "action", jstr(op->action));
        put(out, "status", jstr(op->status));
        put(out, "error", op->error_code.empty() ? jnull() : make_op_error(*op));
        if (!op->reason.empty())
            put(out, "reason", jstr(op->reason));
        return out;
    }

    std::mutex& op_mutex() { return op_lock_; }
    bool has_active_locked() const { return active_; }

    Json begin_operation_locked(const std::string& action,
                                std::optional<int> timeout_seconds,
                                const std::string& reason,
                                const std::string& request_id)
    {
        Operation op;
        op.id = random_hex(8);
        op.action = action;
        op.status = "in_progress";
        op.started_at = now_epoch();
        op.reason = reason;
        op.request_id = request_id;
        active_ = true;
        active_op_ = op;
        last_op_ = op;
        has_last_ = true;
        auto self = shared_from_this();
        {
            std::lock_guard<std::mutex> guard(lifecycle_lock_);
            ++active_ops_;
        }
        std::thread([self, op, timeout_seconds]() mutable {
            try {
                self->run_operation(op, timeout_seconds);
            } catch (...) {
                std::lock_guard<std::mutex> guard(self->op_lock_);
                self->active_ = false;
                self->last_op_ = op;
                self->last_op_.status = "failed";
                self->last_op_.error_code = "INTERNAL_ERROR";
                self->has_last_ = true;
            }
            {
                std::lock_guard<std::mutex> guard(self->lifecycle_lock_);
                --self->active_ops_;
            }
            self->lifecycle_cv_.notify_all();
        }).detach();
        Json response = jobject();
        put(response, "contract_version", jint(CONTRACT_VERSION));
        put(response, "accepted", jbool(true));
        put(response, "state", jstr(action == "start" ? "starting" : "stopping"));
        put(response, "operation_id", jstr(op.id));
        return response;
    }

    std::optional<std::tuple<int, Json, std::string>> idempotent_get(
        const std::string& client_id, const std::string& path,
        const std::string& key, const std::string& fingerprint)
    {
        double now = monotonic_seconds();
        std::lock_guard<std::mutex> guard(idempotency_lock_);
        for (auto it = idempotency_.begin(); it != idempotency_.end();) {
            if (now - it->second.when > IDEMPOTENCY_TTL)
                it = idempotency_.erase(it);
            else
                ++it;
        }
        auto it = idempotency_.find({client_id, path, key});
        if (it == idempotency_.end())
            return std::nullopt;
        if (it->second.fingerprint != fingerprint)
            raise(409, "IDEMPOTENCY_CONFLICT",
                  "idempotency key reused with a different request");
        return std::make_tuple(it->second.status, it->second.body,
                               it->second.fingerprint);
    }

    void idempotent_put(const std::string& client_id, const std::string& path,
                        const std::string& key, int status, const Json& body,
                        const std::string& fingerprint)
    {
        IdempotencyEntry entry;
        entry.when = monotonic_seconds();
        entry.status = status;
        entry.body = body;
        entry.fingerprint = fingerprint;
        std::lock_guard<std::mutex> guard(idempotency_lock_);
        idempotency_[{client_id, path, key}] = std::move(entry);
    }

private:
    struct Operation {
        std::string id;
        std::string action;
        std::string status;
        int64_t started_at = 0;
        int64_t finished_at = 0;
        std::string error_code;
        bool error_retryable = true;
        std::string reason;
        std::string request_id;
    };
    struct IdempotencyEntry {
        double when = 0;
        int status = 0;
        Json body;
        std::string fingerprint;
    };

    static Json make_op_error(const Operation& op)
    {
        Json err = jobject();
        put(err, "code", jstr(op.error_code));
        put(err, "message", jstr("lifecycle operation failed"));
        put(err, "retryable", jbool(op.error_retryable));
        return err;
    }

    void run_operation(Operation op, std::optional<int> timeout_seconds)
    {
        BackendResult res;
        if (op.action == "start") {
            res = run_backend_helper(backend_helper_, {"start"}, 3600000,
                                     &active_pid_);
        } else {
            std::vector<std::string> args = {"stop"};
            args.push_back(timeout_seconds.has_value()
                               ? std::to_string(*timeout_seconds)
                               : std::string("default"));
            res = run_backend_helper(backend_helper_, args, 3600000, &active_pid_);
        }
        std::string error_code;
        if (!res.ok || res.overflow) {
            error_code = res.overflow ? "BACKEND_OUTPUT_LIMIT"
                                      : "LIFECYCLE_FAILED";
            std::istringstream stream(res.err);
            std::string line;
            while (std::getline(stream, line)) {
                line = trim(line);
                if (line.rfind("CODE=", 0) == 0 && line.size() > 5) {
                    std::string candidate = line.substr(5);
                    if (valid_error_code(candidate))
                        error_code = candidate;
                }
            }
        }
        {
            std::lock_guard<std::mutex> guard(op_lock_);
            op.finished_at = now_epoch();
            if (error_code.empty()) {
                op.status = "succeeded";
            } else {
                op.status = "failed";
                op.error_code = error_code;
            }
            last_op_ = op;
            has_last_ = true;
            active_ = false;
        }
        {
            std::lock_guard<std::mutex> guard(readiness_lock_);
            readiness_cache_valid_ = false;
        }
        log("operation id=" + op.id + " action=" + op.action +
            " status=" + op.status);
    }

    void idle_loop()
    {
        while (!stop_event_) {
            std::this_thread::sleep_for(std::chrono::milliseconds(200));
            if (stop_event_ || idle_timeout_seconds_ <= 0)
                continue;
            double now = monotonic_seconds();
            if (now - last_activity_.load() < idle_timeout_seconds_)
                continue;
            {
                std::lock_guard<std::mutex> guard(op_lock_);
                if (active_)
                    continue;
            }
            try {
                StackStatus status = stack_status();
                if (status.state != "running")
                    continue;
                std::lock_guard<std::mutex> guard(op_lock_);
                if (active_)
                    continue;
                begin_operation_locked("stop", std::nullopt, "idle_timeout", "");
                last_activity_.store(monotonic_seconds());
            } catch (...) {
                continue;
            }
        }
    }

    fs::path control_dir_;
    fs::path backend_helper_;
    int readiness_cache_seconds_ = 10;
    int idle_timeout_seconds_ = 0;
    int shutdown_timeout_seconds_ = 15;
    std::thread idle_thread_;
    std::atomic<bool> stop_event_{false};
    std::atomic<pid_t> active_pid_{0};
    std::atomic<double> last_activity_{0};

    std::mutex log_lock_;
    std::mutex op_lock_;
    bool active_ = false;
    bool has_last_ = false;
    Operation active_op_;
    Operation last_op_;

    std::mutex lifecycle_lock_;
    std::condition_variable lifecycle_cv_;
    int active_ops_ = 0;
    int active_clients_ = 0;
    bool shutting_down_ = false;

    std::mutex idempotency_lock_;
    std::map<std::tuple<std::string, std::string, std::string>, IdempotencyEntry>
        idempotency_;

    std::mutex readiness_lock_;
    bool readiness_cache_valid_ = false;
    double readiness_cache_time_ = 0;
    std::string readiness_cache_state_;
    Json readiness_cache_;
};

struct HttpRequest {
    std::string method;
    std::string target;
    std::map<std::string, std::vector<std::string>> headers;
    std::string body;
    std::string request_id;
    std::string client_id = "-";
};

std::optional<std::string> single_header(const HttpRequest& req,
                                         const std::string& lower_name)
{
    auto it = req.headers.find(lower_name);
    if (it == req.headers.end())
        return std::nullopt;
    if (it->second.size() != 1)
        raise(400, "INVALID_REQUEST", "duplicate header");
    return it->second[0];
}

bool parse_ipv4_loopback(const std::string& host)
{
    struct in_addr addr {};
    return ::inet_pton(AF_INET, host.c_str(), &addr) == 1 &&
           (ntohl(addr.s_addr) >> 24) == 127;
}

bool parse_ipv6_loopback(const std::string& host)
{
    struct in6_addr addr {};
    if (::inet_pton(AF_INET6, host.c_str(), &addr) != 1)
        return false;
    static const unsigned char loopback[16] = {0, 0, 0, 0, 0, 0, 0, 0,
                                               0, 0, 0, 0, 0, 0, 0, 1};
    return std::memcmp(addr.s6_addr, loopback, 16) == 0;
}

void validate_host_header(const HttpRequest& req, int bound_port)
{
    auto it = req.headers.find("host");
    if (it == req.headers.end() || it->second.size() != 1)
        raise(400, "INVALID_HOST", "valid loopback Host header required");
    std::string host_header = trim(it->second[0]);
    if (host_header.empty())
        raise(400, "INVALID_HOST", "valid loopback Host header required");
    std::string host;
    std::optional<std::string> port_text;
    if (host_header[0] == '[') {
        size_t end = host_header.find(']');
        if (end == std::string::npos)
            raise(400, "INVALID_HOST", "valid loopback Host header required");
        host = host_header.substr(1, end - 1);
        std::string rest = host_header.substr(end + 1);
        if (!rest.empty()) {
            if (rest[0] != ':')
                raise(400, "INVALID_HOST", "valid loopback Host header required");
            port_text = rest.substr(1);
        }
    } else {
        size_t colon = host_header.find(':');
        if (colon != host_header.rfind(':'))
            raise(400, "INVALID_HOST", "valid loopback Host header required");
        if (colon != std::string::npos) {
            host = host_header.substr(0, colon);
            port_text = host_header.substr(colon + 1);
        } else {
            host = host_header;
        }
    }
    if (!parse_ipv4_loopback(host) && !parse_ipv6_loopback(host))
        raise(400, "INVALID_HOST", "valid loopback Host header required");
    if (!port_text) {
        if (bound_port != 80)
            raise(400, "INVALID_HOST", "Host header port must match control port");
    } else {
        try {
            size_t used = 0;
            int port = std::stoi(*port_text, &used);
            if (used != port_text->size() || port != bound_port)
                raise(400, "INVALID_HOST", "Host header port must match control port");
        } catch (const ControlError&) {
            throw;
        } catch (...) {
            raise(400, "INVALID_HOST", "Host header port must match control port");
        }
    }
}

std::string resolve_path(const std::string& target)
{
    if (target.find('?') != std::string::npos ||
        target.find('#') != std::string::npos)
        raise(400, "INVALID_REQUEST", "query strings are not supported");
    if (target.empty() || target[0] != '/')
        raise(400, "INVALID_REQUEST", "invalid request target");
    return target;
}

std::vector<Client> load_clients(const fs::path& dir)
{
    std::vector<Client> out;
    Json data = load_clients_json(dir);
    auto it = data.object.find("clients");
    if (it == data.object.end() || it->second.type != Json::Type::Array)
        raise(500, "STATE_CORRUPT", "clients state invalid");
    for (const auto& entry : it->second.array) {
        if (entry.type != Json::Type::Object)
            continue;
        Client client;
        auto id = entry.object.find("client_id");
        if (id != entry.object.end() && id->second.type == Json::Type::String)
            client.client_id = id->second.text;
        auto token_hash = entry.object.find("token_hash");
        if (token_hash != entry.object.end() &&
            token_hash->second.type == Json::Type::String)
            client.token_hash = token_hash->second.text;
        auto label = entry.object.find("label");
        if (label != entry.object.end() && label->second.type == Json::Type::String)
            client.label = label->second.text;
        auto scopes = entry.object.find("scopes");
        if (scopes != entry.object.end())
            client.scopes = parse_scopes(scopes->second);
        auto created = entry.object.find("created_at");
        if (created != entry.object.end() && created->second.type == Json::Type::Int)
            client.created_at = created->second.integer;
        out.push_back(std::move(client));
    }
    return out;
}

Client authenticate(const HttpRequest& req, const fs::path& control_dir)
{
    auto header = single_header(req, "authorization");
    auto unauthorized = [&]() -> Client {
        raise(401, "UNAUTHORIZED", "valid paired bearer token required", false,
              {{"WWW-Authenticate", "Bearer"}});
    };
    if (!header || header->rfind("Bearer ", 0) != 0 || header->size() > 520)
        unauthorized();
    std::string token = header->substr(7);
    if (token.empty())
        unauthorized();
    for (unsigned char c : token) {
        if (c < 0x21 || c > 0x7e)
            unauthorized();
    }
    std::string token_hash = sha256_bytes(token);
    std::vector<Client> clients;
    try {
        clients = load_clients(control_dir);
    } catch (const ControlError&) {
        unauthorized();
    }
    std::optional<Client> matched;
    for (const auto& client : clients) {
        if (constant_time_equal(token_hash, client.token_hash))
            matched = client;
    }
    if (!matched)
        unauthorized();
    return *matched;
}

Json make_error_body(const std::string& code, const std::string& message,
                     bool retryable, const std::string& request_id)
{
    Json err = jobject();
    put(err, "code", jstr(code));
    put(err, "message", jstr(message));
    put(err, "retryable", jbool(retryable));
    put(err, "request_id", jstr(request_id));
    Json body = jobject();
    put(body, "contract_version", jint(CONTRACT_VERSION));
    put(body, "error", std::move(err));
    return body;
}

Json parse_request_body(const HttpRequest& req, bool required)
{
    auto transfer = single_header(req, "transfer-encoding");
    if (transfer)
        raise(400, "INVALID_REQUEST", "chunked encoding unsupported");
    auto length_header = single_header(req, "content-length");
    if (!length_header) {
        if (required)
            raise(400, "INVALID_REQUEST", "request body required");
        return jobject();
    }
    long long length = -1;
    try {
        size_t used = 0;
        length = std::stoll(*length_header, &used);
        if (used != length_header->size() || length < 0)
            raise(400, "INVALID_REQUEST", "invalid Content-Length");
    } catch (const ControlError&) {
        throw;
    } catch (...) {
        raise(400, "INVALID_REQUEST", "invalid Content-Length");
    }
    if (length > static_cast<long long>(MAX_BODY))
        raise(413, "PAYLOAD_TOO_LARGE", "request body too large");
    if (length == 0) {
        if (required)
            raise(400, "INVALID_REQUEST", "request body required");
        return jobject();
    }
    auto content_type = single_header(req, "content-type");
    std::string ct = content_type ? *content_type : "";
    std::string lower = ct;
    std::transform(lower.begin(), lower.end(), lower.begin(),
                   [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    if (lower.rfind("application/json", 0) != 0)
        raise(415, "UNSUPPORTED_MEDIA_TYPE", "application/json required");
    if (req.body.size() != static_cast<size_t>(length))
        raise(400, "INVALID_REQUEST", "request body truncated");
    auto parsed = parse_json(req.body);
    if (!parsed)
        raise(400, "INVALID_REQUEST", "invalid JSON body");
    if (parsed->type != Json::Type::Object)
        raise(400, "INVALID_REQUEST", "JSON object body required");
    return *parsed;
}

struct HttpResponse {
    int status = 200;
    Json body;
    std::map<std::string, std::string> headers;
};

void handle_pair(const HttpRequest& req, AppState& app, HttpResponse& resp)
{
    Json body = parse_request_body(req, true);
    for (const auto& kv : body.object) {
        if (kv.first != "code" && kv.first != "client_label")
            raise(400, "INVALID_REQUEST", "unexpected pairing fields");
    }
    auto code_it = body.object.find("code");
    if (code_it == body.object.end() || code_it->second.type != Json::Type::String ||
        code_it->second.text.empty() || code_it->second.text.size() > 64)
        raise(401, "PAIRING_INVALID", "pairing code invalid");
    std::string code = code_it->second.text;
    std::string label = "client";
    auto label_it = body.object.find("client_label");
    if (label_it != body.object.end() && label_it->second.type != Json::Type::Null) {
        if (label_it->second.type != Json::Type::String)
            raise(400, "INVALID_REQUEST", "invalid client_label");
        if (!label_it->second.text.empty())
            label = label_it->second.text;
    }
    if (!valid_label(label))
        raise(400, "INVALID_REQUEST", "invalid client_label");
    std::string normalized = trim(code);
    std::transform(normalized.begin(), normalized.end(), normalized.begin(),
                   [](unsigned char c) { return static_cast<char>(std::toupper(c)); });
    std::string code_hash = sha256_bytes(normalized);
    std::optional<Json> response;
    {
        ControlLock lock(app.control_dir());
        lock.lock();
        int64_t now = now_epoch();
        Json failures = load_pair_failures_json(app.control_dir());
        std::vector<int64_t> attempts = active_pair_attempts(failures, now);
        if (static_cast<int>(attempts.size()) >= PAIR_RATE_LIMIT)
            raise(429, "PAIRING_RATE_LIMITED", "too many pairing attempts", true,
                  {{"Retry-After", std::to_string(PAIR_RATE_WINDOW)}});
        Json pairings_root = load_pairings_json(app.control_dir());
        Json active = jarray();
        Json match = jnull();
        bool matched = false;
        auto it = pairings_root.object.find("pairings");
        if (it != pairings_root.object.end() && it->second.type == Json::Type::Array) {
            for (const auto& entry : it->second.array) {
                if (entry.type != Json::Type::Object)
                    continue;
                auto expires = entry.object.find("expires_at");
                if (expires == entry.object.end() ||
                    expires->second.type != Json::Type::Int ||
                    expires->second.integer <= now)
                    continue;
                active.array.push_back(entry);
                auto stored = entry.object.find("code_hash");
                if (stored != entry.object.end() &&
                    stored->second.type == Json::Type::String &&
                    constant_time_equal(stored->second.text, code_hash)) {
                    match = entry;
                    matched = true;
                }
            }
        }
        if (matched) {
            std::string token = random_token(32);
            std::string client_id = "client-" + random_hex(6);
            std::vector<std::string> scopes;
            auto mscopes = match.object.find("scopes");
            if (mscopes != match.object.end())
                scopes = parse_scopes(mscopes->second);
            if (std::find(scopes.begin(), scopes.end(), "read") == scopes.end())
                scopes.push_back("read");
            Json clients_root = load_clients_json(app.control_dir());
            Json clients = jarray();
            auto cit = clients_root.object.find("clients");
            if (cit != clients_root.object.end() && cit->second.type == Json::Type::Array)
                clients = cit->second;
            Json client = jobject();
            put(client, "client_id", jstr(client_id));
            put(client, "token_hash", jstr(sha256_bytes(token)));
            put(client, "label", jstr(label));
            put(client, "scopes", scopes_json_value(scopes));
            put(client, "created_at", jint(now));
            clients.array.push_back(client);
            Json kept = jarray();
            auto mid = match.object.find("id");
            for (const auto& entry : active.array) {
                auto eid = entry.object.find("id");
                if (mid != match.object.end() && eid != entry.object.end() &&
                    eid->second.type == Json::Type::String &&
                    mid->second.type == Json::Type::String &&
                    eid->second.text == mid->second.text)
                    continue;
                kept.array.push_back(entry);
            }
            Json pair_out = jobject();
            put(pair_out, "schema", jstr(PAIRINGS_SCHEMA));
            put(pair_out, "pairings", std::move(kept));
            Json clients_out = jobject();
            put(clients_out, "schema", jstr(CLIENTS_SCHEMA));
            put(clients_out, "clients", std::move(clients));
            write_atomic(app.control_dir() / "pairings.json",
                         dump_json(pair_out) + "\n");
            write_atomic(app.control_dir() / "clients.json",
                         dump_json(clients_out) + "\n");
            save_pair_attempts(app.control_dir(), {});
            Json resp_body = jobject();
            put(resp_body, "contract_version", jint(CONTRACT_VERSION));
            put(resp_body, "client_id", jstr(client_id));
            put(resp_body, "token", jstr(token));
            put(resp_body, "scopes", scopes_json_value(scopes));
            response = resp_body;
        } else {
            Json pair_out = jobject();
            put(pair_out, "schema", jstr(PAIRINGS_SCHEMA));
            put(pair_out, "pairings", std::move(active));
            write_atomic(app.control_dir() / "pairings.json",
                         dump_json(pair_out) + "\n");
            attempts.push_back(now);
            save_pair_attempts(app.control_dir(), attempts);
        }
    }
    if (!response)
        raise(401, "PAIRING_INVALID", "pairing code invalid");
    resp.status = 200;
    resp.body = *response;
}

void handle_status(const HttpRequest&, AppState& app, HttpResponse& resp)
{
    StackStatus status = app.stack_status();
    Json body = jobject();
    put(body, "contract_version", jint(CONTRACT_VERSION));
    put(body, "server_version", jstr(SERVER_VERSION));
    put(body, "state", jstr(status.state));
    Json db = jobject();
    put(db, "state", jstr(status.database_state));
    put(body, "database", std::move(db));
    Json services = jarray();
    for (const auto& svc : status.services) {
        Json item = jobject();
        put(item, "name", jstr(svc.name));
        put(item, "state", jstr(svc.state));
        put(item, "ready", jbool(svc.ready));
        services.array.push_back(item);
    }
    put(body, "services", std::move(services));
    put(body, "operation", app.operation_summary());
    put(body, "last_error", status.last_error.empty() ? jnull() : jstr(status.last_error));
    put(body, "idle_timeout_seconds", jint(app.idle_timeout_seconds()));
    put(body, "shutdown_timeout_seconds", jint(status.shutdown_timeout_seconds));
    put(body, "last_readiness", app.last_readiness_summary());
    resp.status = 200;
    resp.body = std::move(body);
}

void handle_readiness(const HttpRequest&, AppState& app, HttpResponse& resp)
{
    Json body = app.readiness();
    put(body, "contract_version", jint(CONTRACT_VERSION));
    resp.status = 200;
    resp.body = std::move(body);
}

std::string require_idempotency_key(const HttpRequest& req)
{
    auto key = single_header(req, "idempotency-key");
    if (!key)
        raise(400, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key header required");
    if (!valid_idempotency_key(*key))
        raise(400, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key header invalid");
    return *key;
}

void handle_start(const HttpRequest& req, AppState& app, HttpResponse& resp)
{
    std::string key = require_idempotency_key(req);
    Json body = parse_request_body(req, false);
    if (!body.object.empty())
        raise(400, "INVALID_REQUEST", "start accepts an empty object");
    std::string fingerprint = sha256_bytes("{}");
    auto cached = app.idempotent_get(req.client_id, "/v1/start", key, fingerprint);
    if (cached) {
        resp.status = std::get<0>(*cached);
        resp.body = std::get<1>(*cached);
        return;
    }
    std::unique_lock<std::mutex> guard(app.op_mutex());
    cached = app.idempotent_get(req.client_id, "/v1/start", key, fingerprint);
    if (cached) {
        resp.status = std::get<0>(*cached);
        resp.body = std::get<1>(*cached);
        return;
    }
    if (app.has_active_locked())
        raise(409, "OPERATION_BUSY", "another lifecycle operation is active", true,
              {{"Retry-After", "2"}});
    StackStatus status = app.stack_status();
    if (status.state == "stopping")
        raise(409, "OPERATION_BUSY", "lifecycle stop is in progress", true,
              {{"Retry-After", "2"}});
    if (status.state == "running") {
        Json response = jobject();
        put(response, "contract_version", jint(CONTRACT_VERSION));
        put(response, "accepted", jbool(false));
        put(response, "state", jstr("running"));
        put(response, "operation_id", jnull());
        app.idempotent_put(req.client_id, "/v1/start", key, 200, response, fingerprint);
        resp.status = 200;
        resp.body = response;
        return;
    }
    Json response = app.begin_operation_locked("start", std::nullopt, "", req.request_id);
    app.idempotent_put(req.client_id, "/v1/start", key, 202, response, fingerprint);
    resp.status = 202;
    resp.body = response;
}

void handle_stop(const HttpRequest& req, AppState& app, HttpResponse& resp)
{
    std::string key = require_idempotency_key(req);
    Json body = parse_request_body(req, false);
    for (const auto& kv : body.object) {
        if (kv.first != "timeout_seconds")
            raise(400, "INVALID_REQUEST", "unexpected stop fields");
    }
    std::optional<int> timeout_seconds;
    auto t_it = body.object.find("timeout_seconds");
    if (t_it != body.object.end()) {
        if (t_it->second.type != Json::Type::Int || t_it->second.integer < 1 ||
            t_it->second.integer > 120)
            raise(400, "INVALID_REQUEST", "timeout_seconds must be 1..120");
        timeout_seconds = static_cast<int>(t_it->second.integer);
    }
    Json fp_obj = jobject();
    put(fp_obj, "timeout_seconds", timeout_seconds.has_value()
                                         ? jint(*timeout_seconds)
                                         : jnull());
    std::string fingerprint = sha256_bytes(dump_json(fp_obj));
    auto cached = app.idempotent_get(req.client_id, "/v1/stop", key, fingerprint);
    if (cached) {
        resp.status = std::get<0>(*cached);
        resp.body = std::get<1>(*cached);
        return;
    }
    std::unique_lock<std::mutex> guard(app.op_mutex());
    cached = app.idempotent_get(req.client_id, "/v1/stop", key, fingerprint);
    if (cached) {
        resp.status = std::get<0>(*cached);
        resp.body = std::get<1>(*cached);
        return;
    }
    if (app.has_active_locked())
        raise(409, "OPERATION_BUSY", "another lifecycle operation is active", true,
              {{"Retry-After", "2"}});
    StackStatus status = app.stack_status();
    if (status.state == "stopped") {
        Json response = jobject();
        put(response, "contract_version", jint(CONTRACT_VERSION));
        put(response, "accepted", jbool(false));
        put(response, "state", jstr("stopped"));
        put(response, "operation_id", jnull());
        app.idempotent_put(req.client_id, "/v1/stop", key, 200, response, fingerprint);
        resp.status = 200;
        resp.body = response;
        return;
    }
    Json response = app.begin_operation_locked("stop", timeout_seconds, "", req.request_id);
    app.idempotent_put(req.client_id, "/v1/stop", key, 202, response, fingerprint);
    resp.status = 202;
    resp.body = response;
}

HttpResponse dispatch_request(HttpRequest& req, AppState& app, int bound_port)
{
    HttpResponse resp;
    req.request_id = random_hex(8);
    try {
        validate_host_header(req, bound_port);
        if (req.headers.count("origin"))
            raise(403, "FORBIDDEN_ORIGIN", "browser origins are not allowed");
        std::string path = resolve_path(req.target);
        static const std::set<std::string> known = {
            "/v1/pair", "/v1/status", "/v1/readiness", "/v1/start", "/v1/stop"
        };
        if (!known.count(path)) {
            authenticate(req, app.control_dir());
            raise(404, "NOT_FOUND", "unknown endpoint");
        }
        auto version = single_header(req, "x-loa-contract-version");
        if (!version)
            raise(400, "CONTRACT_VERSION_REQUIRED",
                  "X-LoA-Contract-Version header required");
        if (*version != std::to_string(CONTRACT_VERSION))
            raise(426, "UNSUPPORTED_CONTRACT_VERSION", "unsupported contract version",
                  false, {{"X-LoA-Contract-Version", std::to_string(CONTRACT_VERSION)}});
        if (path == "/v1/pair") {
            if (req.method != "POST")
                raise(405, "METHOD_NOT_ALLOWED", "method not allowed", false,
                      {{"Allow", "POST"}});
            handle_pair(req, app, resp);
            app.touch();
            return resp;
        }
        Client client = authenticate(req, app.control_dir());
        req.client_id = client.client_id;
        auto has_scope = [&](const std::string& scope) {
            return std::find(client.scopes.begin(), client.scopes.end(), scope) !=
                   client.scopes.end();
        };
        if (path == "/v1/status") {
            if (req.method != "GET")
                raise(405, "METHOD_NOT_ALLOWED", "method not allowed", false,
                      {{"Allow", "GET"}});
            if (!has_scope("read"))
                raise(403, "FORBIDDEN_SCOPE", "read scope required");
            handle_status(req, app, resp);
        } else if (path == "/v1/readiness") {
            if (req.method != "GET")
                raise(405, "METHOD_NOT_ALLOWED", "method not allowed", false,
                      {{"Allow", "GET"}});
            if (!has_scope("read"))
                raise(403, "FORBIDDEN_SCOPE", "read scope required");
            handle_readiness(req, app, resp);
        } else if (path == "/v1/start") {
            if (req.method != "POST")
                raise(405, "METHOD_NOT_ALLOWED", "method not allowed", false,
                      {{"Allow", "POST"}});
            if (!has_scope("control"))
                raise(403, "FORBIDDEN_SCOPE", "control scope required");
            handle_start(req, app, resp);
        } else if (path == "/v1/stop") {
            if (req.method != "POST")
                raise(405, "METHOD_NOT_ALLOWED", "method not allowed", false,
                      {{"Allow", "POST"}});
            if (!has_scope("control"))
                raise(403, "FORBIDDEN_SCOPE", "control scope required");
            handle_stop(req, app, resp);
        }
        app.touch();
    } catch (const ControlError& exc) {
        resp.status = exc.status;
        resp.body = make_error_body(exc.code, exc.message, exc.retryable,
                                    req.request_id);
        resp.headers = exc.headers;
    } catch (const std::exception&) {
        resp.status = 500;
        resp.body = make_error_body("INTERNAL_ERROR", "internal error", false,
                                    req.request_id);
    } catch (...) {
        resp.status = 500;
        resp.body = make_error_body("INTERNAL_ERROR", "internal error", false,
                                    req.request_id);
    }
    app.log("request id=" + req.request_id + " method=" + req.method +
            " path=" + req.target.substr(0, req.target.find('?')) +
            " status=" + std::to_string(resp.status) + " client=" + req.client_id);
    return resp;
}

const char* reason_phrase(int status)
{
    switch (status) {
    case 200: return "OK";
    case 202: return "Accepted";
    case 400: return "Bad Request";
    case 401: return "Unauthorized";
    case 403: return "Forbidden";
    case 404: return "Not Found";
    case 405: return "Method Not Allowed";
    case 408: return "Request Timeout";
    case 409: return "Conflict";
    case 413: return "Payload Too Large";
    case 415: return "Unsupported Media Type";
    case 426: return "Upgrade Required";
    case 429: return "Too Many Requests";
    case 500: return "Internal Server Error";
    case 503: return "Service Unavailable";
    default: return "Error";
    }
}

void send_all(int fd, const std::string& data)
{
    size_t done = 0;
    while (done < data.size()) {
        ssize_t n = ::send(fd, data.data() + done, data.size() - done, MSG_NOSIGNAL);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            return;
        done += static_cast<size_t>(n);
    }
}

void write_response(int fd, const HttpRequest& req, const HttpResponse& resp)
{
    std::string payload = dump_json(resp.body);
    std::string head = "HTTP/1.1 " + std::to_string(resp.status) + " " +
                       reason_phrase(resp.status) + "\r\n";
    head += "Content-Type: application/json\r\n";
    head += "Content-Length: " + std::to_string(payload.size()) + "\r\n";
    head += "Cache-Control: no-store\r\n";
    head += "X-Request-Id: " + req.request_id + "\r\n";
    head += "Connection: close\r\n";
    for (const auto& kv : resp.headers)
        head += kv.first + ": " + kv.second + "\r\n";
    head += "\r\n";
    send_all(fd, head);
    if (req.method != "HEAD")
        send_all(fd, payload);
}

void handle_client(int fd, AppState* app, int bound_port)
{
    struct timeval tv {};
    tv.tv_sec = 5;
    ::setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    ::setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    HttpRequest req;
    std::string raw;
    char buffer[4096];
    size_t header_end = std::string::npos;
    while (header_end == std::string::npos && raw.size() < 65536) {
        ssize_t n = ::recv(fd, buffer, sizeof(buffer), 0);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0) {
            ::close(fd);
            return;
        }
        raw.append(buffer, static_cast<size_t>(n));
        header_end = raw.find("\r\n\r\n");
    }
    if (header_end == std::string::npos) {
        ::close(fd);
        return;
    }
    size_t line_end = raw.find("\r\n");
    if (line_end == std::string::npos || line_end > 8192) {
        ::close(fd);
        return;
    }
    std::string request_line = raw.substr(0, line_end);
    std::istringstream rl(request_line);
    std::string version;
    if (!(rl >> req.method >> req.target >> version)) {
        ::close(fd);
        return;
    }
    size_t pos = line_end + 2;
    bool malformed = false;
    while (pos < header_end) {
        size_t next = raw.find("\r\n", pos);
        if (next == std::string::npos || next > header_end)
            break;
        std::string line = raw.substr(pos, next - pos);
        pos = next + 2;
        size_t colon = line.find(':');
        if (colon == std::string::npos) {
            malformed = true;
            break;
        }
        std::string name = line.substr(0, colon);
        std::transform(name.begin(), name.end(), name.begin(),
                       [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
        std::string value = trim(line.substr(colon + 1));
        req.headers[name].push_back(value);
    }
    if (malformed) {
        ::close(fd);
        return;
    }
    std::string rest = raw.substr(header_end + 4);
    long long content_length = -1;
    auto cl_it = req.headers.find("content-length");
    if (cl_it != req.headers.end() && cl_it->second.size() == 1) {
        try {
            size_t used = 0;
            content_length = std::stoll(cl_it->second[0], &used);
            if (used != cl_it->second[0].size() || content_length < 0)
                content_length = -1;
        } catch (...) {
            content_length = -1;
        }
    }
    if (content_length >= 0 && content_length <= static_cast<long long>(MAX_BODY)) {
        req.body = rest;
        while (static_cast<long long>(req.body.size()) < content_length) {
            ssize_t n = ::recv(fd, buffer, sizeof(buffer), 0);
            if (n < 0 && errno == EINTR)
                continue;
            if (n <= 0)
                break;
            req.body.append(buffer, static_cast<size_t>(n));
        }
        if (static_cast<long long>(req.body.size()) > content_length)
            req.body.resize(static_cast<size_t>(content_length));
    }
    HttpResponse resp = dispatch_request(req, *app, bound_port);
    write_response(fd, req, resp);
    ::shutdown(fd, SHUT_WR);
    ::close(fd);
}

int run_pair_command(const std::vector<std::string>& args)
{
    fs::path control_dir;
    std::string scope = "control";
    std::string label = "client";
    int ttl = 120;
    for (size_t i = 0; i < args.size(); ++i) {
        auto need = [&](const char* name) -> std::string {
            if (i + 1 >= args.size())
                raise(400, "USAGE", name);
            return args[++i];
        };
        if (args[i] == "--control-dir")
            control_dir = need("--control-dir");
        else if (args[i] == "--scope")
            scope = need("--scope");
        else if (args[i] == "--label")
            label = need("--label");
        else if (args[i] == "--ttl") {
            std::string raw = need("--ttl");
            try {
                size_t used = 0;
                ttl = std::stoi(raw, &used);
                if (used != raw.size())
                    raise(400, "INVALID_TTL", "ttl must be 10..600 seconds");
            } catch (const ControlError&) {
                throw;
            } catch (...) {
                raise(400, "INVALID_TTL", "ttl must be 10..600 seconds");
            }
        } else {
            raise(400, "USAGE", "unknown argument");
        }
    }
    if (control_dir.empty())
        raise(400, "USAGE", "--control-dir required");
    auto result = create_pairing(control_dir, scope, label, ttl);
    std::cout << "PAIRING_CODE=" << result.first << "\n"
              << "PAIRING_EXPIRES_AT=" << result.second << std::endl;
    return 0;
}

int run_revoke_command(const std::vector<std::string>& args)
{
    fs::path control_dir;
    std::string client_id;
    for (size_t i = 0; i < args.size(); ++i) {
        auto need = [&](const char* name) -> std::string {
            if (i + 1 >= args.size())
                raise(400, "USAGE", name);
            return args[++i];
        };
        if (args[i] == "--control-dir")
            control_dir = need("--control-dir");
        else if (args[i] == "--client-id")
            client_id = need("--client-id");
        else
            raise(400, "USAGE", "unknown argument");
    }
    if (control_dir.empty() || client_id.empty())
        raise(400, "USAGE", "--control-dir and --client-id required");
    if (revoke_client(control_dir, client_id)) {
        std::cout << "CLIENT_REVOKED" << std::endl;
        return 0;
    }
    std::cout << "CLIENT_NOT_FOUND" << std::endl;
    return 1;
}

int run_serve_command(const std::vector<std::string>& args)
{
    fs::path control_dir;
    fs::path backend_helper;
    std::string host = "127.0.0.1";
    int port = 49152;
    int readiness_cache_seconds = 10;
    int idle_timeout_seconds = 0;
    int shutdown_timeout_seconds = 15;
    for (size_t i = 0; i < args.size(); ++i) {
        auto need = [&](const char* name) -> std::string {
            if (i + 1 >= args.size())
                raise(400, "USAGE", name);
            return args[++i];
        };
        if (args[i] == "--control-dir")
            control_dir = need("--control-dir");
        else if (args[i] == "--backend-helper")
            backend_helper = need("--backend-helper");
        else if (args[i] == "--host")
            host = need("--host");
        else if (args[i] == "--port" || args[i] == "--readiness-cache-seconds" ||
                 args[i] == "--idle-timeout-seconds" || args[i] == "--shutdown-timeout") {
            std::string key = args[i];
            std::string raw = need(args[i].c_str());
            int value = -1;
            try {
                size_t used = 0;
                value = std::stoi(raw, &used);
                if (used != raw.size())
                    raise(400, "USAGE", key.c_str());
            } catch (const ControlError&) {
                throw;
            } catch (...) {
                raise(400, "USAGE", key.c_str());
            }
            if (key == "--port") {
                if (value < 0 || value > 65535)
                    raise(400, "INVALID_PORT", "port out of range");
                port = value;
            } else if (key == "--readiness-cache-seconds") {
                if (value < 0)
                    raise(400, "INVALID_CACHE_TTL", "cache seconds must be >= 0");
                readiness_cache_seconds = value;
            } else if (key == "--idle-timeout-seconds") {
                if (value < 0 || value > 86400)
                    raise(400, "USAGE", "--idle-timeout-seconds");
                idle_timeout_seconds = value;
            } else {
                if (value < 1 || value > 3600)
                    raise(400, "USAGE", "--shutdown-timeout");
                shutdown_timeout_seconds = value;
            }
        } else {
            raise(400, "USAGE", "unknown argument");
        }
    }
    if (control_dir.empty())
        raise(400, "USAGE", "--control-dir required");
    if (!parse_ipv4_loopback(host) && !parse_ipv6_loopback(host))
        raise(400, "NON_LOOPBACK_BIND", "bind host must be a loopback IP");
    if (!backend_helper.string().empty() &&
        (backend_helper.string()[0] != '/' ||
         backend_helper.string().find('\n') != std::string::npos))
        raise(400, "USAGE", "--backend-helper must be an absolute path");
    bool ipv6 = parse_ipv6_loopback(host);
    int fd = ::socket(ipv6 ? AF_INET6 : AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0)
        raise(500, "SOCKET_FAILED", "listen socket failed");
    int one = 1;
    ::setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    int rc = -1;
    if (ipv6) {
        struct sockaddr_in6 addr {};
        addr.sin6_family = AF_INET6;
        addr.sin6_port = htons(static_cast<uint16_t>(port));
        addr.sin6_addr = in6addr_loopback;
        rc = ::bind(fd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr));
    } else {
        struct sockaddr_in addr {};
        addr.sin_family = AF_INET;
        addr.sin_port = htons(static_cast<uint16_t>(port));
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        rc = ::bind(fd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr));
    }
    if (rc != 0 || ::listen(fd, 64) != 0) {
        ::close(fd);
        raise(500, "BIND_FAILED", "control listener bind failed");
    }
    struct sockaddr_storage bound {};
    socklen_t bound_len = sizeof(bound);
    if (::getsockname(fd, reinterpret_cast<struct sockaddr*>(&bound), &bound_len) != 0) {
        ::close(fd);
        raise(500, "BIND_FAILED", "control listener address unavailable");
    }
    int bound_port = ipv6 ? ntohs(reinterpret_cast<struct sockaddr_in6*>(&bound)->sin6_port)
                          : ntohs(reinterpret_cast<struct sockaddr_in*>(&bound)->sin_port);
    auto app = std::make_shared<AppState>(control_dir, backend_helper,
                                          readiness_cache_seconds,
                                          idle_timeout_seconds,
                                          shutdown_timeout_seconds);
    Json endpoint = jobject();
    put(endpoint, "schema", jstr(ENDPOINT_SCHEMA));
    put(endpoint, "contract_version", jint(CONTRACT_VERSION));
    put(endpoint, "host", jstr(host));
    put(endpoint, "port", jint(bound_port));
    put(endpoint, "pid", jint(::getpid()));
    fs::path endpoint_path = app->control_dir() / "endpoint.json";
    write_atomic(endpoint_path, dump_json(endpoint) + "\n");
    app->log("listening host=" + host + " port=" + std::to_string(bound_port) +
             " contract=" + std::to_string(CONTRACT_VERSION));
    struct sigaction sa {};
    sa.sa_handler = on_stop;
    sigemptyset(&sa.sa_mask);
    ::sigaction(SIGTERM, &sa, nullptr);
    ::sigaction(SIGINT, &sa, nullptr);
    while (!g_stop_signal) {
        struct pollfd pfd {};
        pfd.fd = fd;
        pfd.events = POLLIN;
        int prc = ::poll(&pfd, 1, 200);
        if (prc <= 0)
            continue;
        int client_fd = ::accept4(fd, nullptr, nullptr, SOCK_CLOEXEC);
        if (client_fd < 0) {
            if (errno == EINTR)
                continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK)
                continue;
            break;
        }
        auto app_ref = app;
        app_ref->client_started();
        std::thread([client_fd, app_ref, bound_port]() {
            handle_client(client_fd, app_ref.get(), bound_port);
            app_ref->client_finished();
        }).detach();
    }
    ::close(fd);
    app->shutdown();
    try {
        auto current = parse_json(companion_game_data::read_safe_file(
            endpoint_path, 65536, "STATE_CORRUPT"));
        if (current && current->type == Json::Type::Object) {
            auto pid_it = current->object.find("pid");
            if (pid_it != current->object.end() &&
                pid_it->second.type == Json::Type::Int &&
                pid_it->second.integer == static_cast<int64_t>(::getpid())) {
                ::unlink(endpoint_path.c_str());
                fsync_dir(endpoint_path.parent_path());
            }
        }
    } catch (...) {
    }
    return 0;
}

}  // namespace

int main(int argc, char** argv)
{
    try {
        if (argc < 2)
            raise(400, "USAGE", "pair|revoke|serve required");
        std::string command = argv[1];
        std::vector<std::string> args;
        for (int i = 2; i < argc; ++i)
            args.emplace_back(argv[i]);
        if (command == "pair")
            return run_pair_command(args);
        if (command == "revoke")
            return run_revoke_command(args);
        if (command == "serve")
            return run_serve_command(args);
        raise(400, "USAGE", "unknown command");
    } catch (const ControlError& exc) {
        std::cerr << "CONTROL_FAILED " << exc.code << ": " << exc.message << std::endl;
        return 1;
    } catch (const Failure& exc) {
        std::cerr << "CONTROL_FAILED " << exc.code << std::endl;
        return 1;
    } catch (const std::exception&) {
        std::cerr << "CONTROL_FAILED INTERNAL_ERROR" << std::endl;
        return 1;
    }
}
