#include <poll.h>
#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <filesystem>
#include <fstream>
#include <functional>
#include <iostream>
#include <map>
#include <optional>
#include <set>
#include <signal.h>
#include <sstream>
#include <string>
#include <string_view>
#include <sys/file.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <thread>
#include <unistd.h>
#include <vector>

#include "companion_srp6.hpp"
#include "../../../src/server/shared/Networking/SupervisedListenerProtocol.h"
#include "companion_game_data.hpp"
#include "companion_character.hpp"
#include "companion_process_guard.hpp"
#include "companion_db_lease.hpp"
#include "companion_socket_guard.hpp"

namespace fs = std::filesystem;

struct Failure {
    std::string code;
    std::string detail;
};

[[noreturn]] static void fail(const std::string& code, const std::string& detail = "")
{
    throw Failure{code, detail};
}

static std::string trim(std::string value)
{
    while (!value.empty() && (value.back() == '\n' || value.back() == '\r' ||
                              value.back() == ' ' || value.back() == '\t'))
        value.pop_back();
    size_t start = 0;
    while (start < value.size() && (value[start] == '\n' || value[start] == '\r' ||
                                    value[start] == ' ' || value[start] == '\t'))
        ++start;
    return value.substr(start);
}

static void close_fd(int& fd)
{
    if (fd >= 0) {
        close(fd);
        fd = -1;
    }
}

static void set_cloexec(int fd)
{
    int flags = fcntl(fd, F_GETFD);
    if (flags < 0 || fcntl(fd, F_SETFD, flags | FD_CLOEXEC) < 0)
        fail("FD_SETUP_FAILED");
}

static void write_all(int fd, const char* data, size_t len)
{
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, data + off, len - off);
        if (n < 0) {
            if (errno == EINTR)
                continue;
            if (errno == EPIPE)
                return;
            fail("WRITE_FAILED");
        }
        off += static_cast<size_t>(n);
    }
}

static void fsync_dir(const fs::path& path)
{
    int fd = open(path.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0)
        fail("DIR_FSYNC_FAILED");
    if (fsync(fd) != 0) {
        close(fd);
        fail("DIR_FSYNC_FAILED");
    }
    close(fd);
}

static void check_plain_value(const std::string& name, const std::string& value)
{
    if (value.empty() || value.size() > 4096)
        fail("INVALID_VALUE", name);
    for (unsigned char c : value) {
        if (c < 0x20 || c == 0x7f || c == '"' || c == '\\')
            fail("INVALID_VALUE", name);
    }
}

static void check_sql_value(const std::string& name, const std::string& value)
{
    if (value.empty() || value.size() > 128)
        fail("INVALID_VALUE", name);
    for (unsigned char c : value) {
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
              (c >= '0' && c <= '9') || c == '_'))
            fail("INVALID_VALUE", name);
    }
}

static void ensure_dir(const fs::path& path, bool create)
{
    struct stat st {};
    if (lstat(path.c_str(), &st) == 0) {
        if (S_ISLNK(st.st_mode) || !S_ISDIR(st.st_mode))
            fail("UNSAFE_PATH", path.string());
        return;
    }
    if (errno != ENOENT)
        fail("UNSAFE_PATH", path.string());
    if (!create)
        fail("MISSING_DIRECTORY", path.string());
    std::error_code ec;
    fs::create_directories(path, ec);
    if (ec)
        fail("MKDIR_FAILED", path.string());
    if (lstat(path.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
        !S_ISDIR(st.st_mode))
        fail("UNSAFE_PATH", path.string());
    if (chmod(path.c_str(), 0700) != 0)
        fail("CHMOD_FAILED", path.string());
}

static bool path_exists(const fs::path& path, struct stat* out = nullptr)
{
    struct stat st {};
    if (lstat(path.c_str(), &st) == 0) {
        if (out != nullptr)
            *out = st;
        return true;
    }
    if (errno == ENOENT)
        return false;
    fail("UNSAFE_PATH", path.string());
}

static bool dir_is_empty(const fs::path& path)
{
    std::error_code ec;
    fs::directory_iterator it(path, ec);
    if (ec)
        fail("READ_DIR_FAILED", path.string());
    return it == fs::directory_iterator();
}

static std::string read_text_file(const fs::path& path, size_t max_bytes = 16 * 1024 * 1024)
{
    struct stat st {};
    if (!path_exists(path, &st))
        fail("MISSING_ASSET", path.string());
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
        fail("UNSAFE_PATH", path.string());
    if (st.st_size < 0 || static_cast<size_t>(st.st_size) > max_bytes)
        fail("FILE_TOO_LARGE", path.string());
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0)
        fail("OPEN_FAILED", path.string());
    std::string data;
    data.resize(static_cast<size_t>(st.st_size));
    size_t off = 0;
    while (off < data.size()) {
        ssize_t n = read(fd, data.data() + off, data.size() - off);
        if (n < 0) {
            if (errno == EINTR)
                continue;
            close(fd);
            fail("READ_FAILED", path.string());
        }
        if (n == 0)
            break;
        off += static_cast<size_t>(n);
    }
    close(fd);
    data.resize(off);
    return data;
}

static void write_atomic_file(const fs::path& path, const std::string& content,
                              mode_t mode)
{
    struct stat st {};
    if (path_exists(path, &st)) {
        if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
            fail("UNSAFE_PATH", path.string());
    }
    fs::path parent = path.parent_path();
    fs::path tmp = parent / (path.filename().string() + ".tmp." +
                             std::to_string(static_cast<long long>(getpid())));
    int fd = open(tmp.c_str(), O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC | O_NOFOLLOW,
                  mode);
    if (fd < 0)
        fail("WRITE_FAILED", tmp.string());
    try {
        write_all(fd, content.data(), content.size());
        if (fsync(fd) != 0)
            fail("FSYNC_FAILED", tmp.string());
        if (fchmod(fd, mode) != 0)
            fail("CHMOD_FAILED", tmp.string());
        close(fd);
        fd = -1;
        if (rename(tmp.c_str(), path.c_str()) != 0)
            fail("RENAME_FAILED", path.string());
        fsync_dir(parent);
    } catch (...) {
        if (fd >= 0)
            close(fd);
        unlink(tmp.c_str());
        throw;
    }
}

static void write_direct_file(const fs::path& path, const std::string& content,
                              mode_t mode)
{
    struct stat st {};
    if (path_exists(path, &st)) {
        if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
            fail("UNSAFE_PATH", path.string());
    }
    int fd = open(path.c_str(), O_CREAT | O_WRONLY | O_TRUNC | O_CLOEXEC | O_NOFOLLOW,
                  mode);
    if (fd < 0)
        fail("WRITE_FAILED", path.string());
    write_all(fd, content.data(), content.size());
    if (fsync(fd) != 0) {
        close(fd);
        fail("FSYNC_FAILED", path.string());
    }
    if (fchmod(fd, mode) != 0) {
        close(fd);
        fail("CHMOD_FAILED", path.string());
    }
    close(fd);
}

static std::string random_hex(size_t bytes)
{
    int fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd < 0)
        fail("RANDOM_FAILED");
    std::vector<unsigned char> buf(bytes);
    size_t off = 0;
    while (off < bytes) {
        ssize_t n = read(fd, buf.data() + off, bytes - off);
        if (n < 0) {
            if (errno == EINTR)
                continue;
            close(fd);
            fail("RANDOM_FAILED");
        }
        if (n == 0) {
            close(fd);
            fail("RANDOM_FAILED");
        }
        off += static_cast<size_t>(n);
    }
    close(fd);
    static const char hex[] = "0123456789abcdef";
    std::string out;
    out.reserve(bytes * 2);
    for (unsigned char b : buf) {
        out.push_back(hex[b >> 4]);
        out.push_back(hex[b & 0x0f]);
    }
    return out;
}

static std::string render_template(const std::string& input,
                                   const std::map<std::string, std::string>& values)
{
    std::string out;
    out.reserve(input.size() + 1024);
    size_t pos = 0;
    while (pos < input.size()) {
        size_t open = input.find("{{", pos);
        if (open == std::string::npos) {
            out.append(input, pos, std::string::npos);
            break;
        }
        out.append(input, pos, open - pos);
        size_t close = input.find("}}", open + 2);
        if (close == std::string::npos)
            fail("BAD_TEMPLATE");
        std::string key = input.substr(open + 2, close - open - 2);
        auto it = values.find(key);
        if (it == values.end())
            fail("UNKNOWN_PLACEHOLDER", key);
        out += it->second;
        pos = close + 2;
    }
    if (out.find("{{") != std::string::npos || out.find("}}") != std::string::npos)
        fail("UNRESOLVED_PLACEHOLDER");
    return out;
}

struct ProcResult {
    int exit_code = -1;
    int term_signal = 0;
    bool timed_out = false;
    std::string out;
    std::string err;
};

static int wait_child(pid_t pid, int timeout_sec, bool& timed_out, bool graceful = false)
{
    timed_out = false;
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(timeout_sec);
    int status = 0;
    while (true) {
        pid_t r = waitpid(pid, &status, WNOHANG);
        if (r == pid)
            return status;
        if (r < 0) {
            if (errno == EINTR)
                continue;
            fail("WAIT_FAILED");
        }
        if (std::chrono::steady_clock::now() >= deadline) {
            timed_out = true;
            kill(pid, SIGTERM);
            auto grace_deadline = std::chrono::steady_clock::now() +
                                  std::chrono::seconds(graceful ? 30 : 3);
            while (true) {
                r = waitpid(pid, &status, WNOHANG);
                if (r == pid)
                    return status;
                if (r < 0) {
                    if (errno == EINTR)
                        continue;
                    fail("WAIT_FAILED");
                }
                if (std::chrono::steady_clock::now() >= grace_deadline) {
                    kill(pid, SIGKILL);
                    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {
                    }
                    return status;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(50));
            }
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
    }
}

static void child_prepare(pid_t parent)
{
    prctl(PR_SET_PDEATHSIG, SIGTERM);
    if (getppid() != parent)
        _exit(125);
    signal(SIGPIPE, SIG_DFL);
}

static void exec_argv(const std::vector<std::string>& args)
{
    std::vector<char*> argv;
    argv.reserve(args.size() + 1);
    for (const auto& arg : args)
        argv.push_back(const_cast<char*>(arg.c_str()));
    argv.push_back(nullptr);
    execvp(argv[0], argv.data());
    _exit(127);
}

static void cleanup_db_launch_paths(const fs::path& socket_path,
                                    const fs::path& run_dir,
                                    int held_lease_fd,
                                    bool legacy_absence_proven = false,
                                    std::string* detail = nullptr)
{
    if (!socket_path.empty()) {
        std::string code = loa_socket_guard::remove_stale_socket(
            socket_path, run_dir, nullptr, held_lease_fd,
            legacy_absence_proven, detail);
        if (code == "RECOVERY_DB_IN_USE")
            fail("DB_ALREADY_RUNNING", detail ? *detail : "");
        if (!code.empty())
            fail(code, detail ? *detail : "");
    }
    fs::path pid_path = run_dir / "mariadb.pid";
    struct stat pid_st {};
    if (::lstat(pid_path.c_str(), &pid_st) == 0) {
        if (S_ISLNK(pid_st.st_mode) || !S_ISREG(pid_st.st_mode) ||
            pid_st.st_uid != ::geteuid())
            fail("UNSAFE_PATH", pid_path.string());
        if (::unlink(pid_path.c_str()) != 0)
            fail("REMOVE_FAILED", pid_path.string());
    } else if (errno != ENOENT) {
        fail("UNSAFE_PATH", pid_path.string());
    }
}

static void acquire_db_launch_lease(const fs::path& run_dir,
                                    const fs::path& socket_path,
                                    const fs::path& mariadbd,
                                    const fs::path& native_lib_dir,
                                    loa_db_lease::Guard& guard)
{
    bool legacy_absent = false;
    std::string lease_detail;
    std::string code = loa_db_lease::acquire_for_cleanup(
        run_dir, guard, legacy_absent, &lease_detail);
    if (code == "RECOVERY_DB_IN_USE")
        fail("DB_ALREADY_RUNNING", lease_detail);
    if (!code.empty())
        fail(code, lease_detail);
    auto require_absent_process = [&]() {
        std::string scan_detail;
        loa_process_guard::ScanState scan =
            loa_process_guard::scan_binary_processes(mariadbd, 0,
                                                     native_lib_dir,
                                                     &scan_detail);
        if (scan == loa_process_guard::ScanState::Present)
            fail("DB_ALREADY_RUNNING", scan_detail);
        if (scan == loa_process_guard::ScanState::Unverified)
            fail("SOCKET_STATE_AMBIGUOUS", scan_detail);
    };
    require_absent_process();
    if (legacy_absent) {
        std::string create_detail;
        code = loa_db_lease::create_for_launch(run_dir, guard, &create_detail);
        if (code == "RECOVERY_DB_IN_USE")
            fail("DB_ALREADY_RUNNING", create_detail);
        if (!code.empty())
            fail(code, create_detail);
    }
    require_absent_process();
    std::string socket_detail;
    cleanup_db_launch_paths(socket_path, run_dir, guard.fd, false,
                            &socket_detail);
}

static void write_secret_pipe(int fd, const std::string& input)
{
    if (input.empty()) {
        close(fd);
        return;
    }
    write_all(fd, input.data(), input.size());
    close(fd);
}

static std::optional<std::string> read_small_file(const fs::path& path)
{
    struct stat st {};
    if (!path_exists(path, &st))
        return std::nullopt;
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
        fail("UNSAFE_PATH", path.string());
    return read_text_file(path);
}

static ProcResult run_client_capture(const std::vector<std::string>& args,
                                     const std::string& input,
                                     const fs::path& run_dir,
                                     int timeout_sec)
{
    if (input.size() > 60 * 1024)
        fail("CLIENT_INPUT_TOO_LARGE");
    int in_pipe[2];
    if (pipe(in_pipe) != 0)
        fail("PIPE_FAILED");
    set_cloexec(in_pipe[0]);
    set_cloexec(in_pipe[1]);
    std::string suffix = std::to_string(static_cast<long long>(getpid())) + "." +
                         random_hex(4);
    fs::path out_path = run_dir / (".client-out." + suffix);
    fs::path err_path = run_dir / (".client-err." + suffix);
    int out_fd = open(out_path.c_str(), O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC | O_NOFOLLOW,
                      0600);
    if (out_fd < 0) {
        close(in_pipe[0]);
        close(in_pipe[1]);
        fail("TEMP_FILE_FAILED");
    }
    int err_fd = open(err_path.c_str(), O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC | O_NOFOLLOW,
                      0600);
    if (err_fd < 0) {
        close(in_pipe[0]);
        close(in_pipe[1]);
        close(out_fd);
        unlink(out_path.c_str());
        fail("TEMP_FILE_FAILED");
    }
    pid_t parent = getpid();
    pid_t pid = fork();
    if (pid < 0) {
        close(in_pipe[0]);
        close(in_pipe[1]);
        close(out_fd);
        close(err_fd);
        unlink(out_path.c_str());
        unlink(err_path.c_str());
        fail("FORK_FAILED");
    }
    if (pid == 0) {
        close(in_pipe[1]);
        if (dup2(in_pipe[0], STDIN_FILENO) < 0 ||
            dup2(out_fd, STDOUT_FILENO) < 0 ||
            dup2(err_fd, STDERR_FILENO) < 0)
            _exit(126);
        child_prepare(parent);
        exec_argv(args);
    }
    close(in_pipe[0]);
    close(out_fd);
    close(err_fd);
    write_secret_pipe(in_pipe[1], input);
    bool timed_out = false;
    int status = wait_child(pid, timeout_sec, timed_out);
    ProcResult result;
    result.timed_out = timed_out;
    if (WIFEXITED(status))
        result.exit_code = WEXITSTATUS(status);
    if (WIFSIGNALED(status))
        result.term_signal = WTERMSIG(status);
    auto out_text = read_small_file(out_path);
    auto err_text = read_small_file(err_path);
    unlink(out_path.c_str());
    unlink(err_path.c_str());
    if (out_text)
        result.out = *out_text;
    if (err_text)
        result.err = *err_text;
    return result;
}

static ProcResult run_file_stdin(const std::vector<std::string>& args,
                                 const fs::path& input_file,
                                 const fs::path& log_file,
                                 int timeout_sec,
                                 int lease_fd = -1)
{
    struct stat st {};
    if (!path_exists(input_file, &st) || S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
        fail("MISSING_ASSET", input_file.string());
    int in_fd = open(input_file.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (in_fd < 0)
        fail("OPEN_FAILED", input_file.string());
    int log_fd = open(log_file.c_str(),
                      O_CREAT | O_WRONLY | O_APPEND | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (log_fd < 0) {
        close(in_fd);
        fail("LOG_OPEN_FAILED", log_file.string());
    }
    pid_t parent = getpid();
    pid_t pid = fork();
    if (pid < 0) {
        close(in_fd);
        close(log_fd);
        fail("FORK_FAILED");
    }
    if (pid == 0) {
        if (dup2(in_fd, STDIN_FILENO) < 0 || dup2(log_fd, STDOUT_FILENO) < 0 ||
            dup2(log_fd, STDERR_FILENO) < 0)
            _exit(126);
        child_prepare(parent);
        if (lease_fd >= 0 && fcntl(lease_fd, F_SETFD, 0) != 0)
            _exit(126);
        exec_argv(args);
    }
    close(in_fd);
    close(log_fd);
    bool timed_out = false;
    int status = wait_child(pid, timeout_sec, timed_out);
    ProcResult result;
    result.timed_out = timed_out;
    if (WIFEXITED(status))
        result.exit_code = WEXITSTATUS(status);
    if (WIFSIGNALED(status))
        result.term_signal = WTERMSIG(status);
    return result;
}

struct Options {
    fs::path runtime_dir;
    fs::path config_dir;
    fs::path db_data_dir;
    fs::path run_dir;
    fs::path tmp_dir;
    fs::path log_dir;
    fs::path game_data_dir;
    fs::path socket;
    fs::path native_lib_dir;
    fs::path mariadbd;
    fs::path mariadb_cli;
    int auth_port = 3724;
    int world_port = 8085;
    int init_timeout = 120;
    int ready_timeout = 30;
    int playerbots_bots = 0;
};

static int parse_port(const std::string& text, const char* name)
{
    try {
        size_t used = 0;
        int value = std::stoi(text, &used);
        if (used != text.size() || value < 1 || value > 65535)
            fail("INVALID_ARGUMENT", name);
        return value;
    } catch (const Failure&) {
        throw;
    } catch (...) {
        fail("INVALID_ARGUMENT", name);
    }
}

static int parse_nonnegative(const std::string& text, const char* name)
{
    try {
        size_t used = 0;
        int value = std::stoi(text, &used);
        if (used != text.size() || value < 0 || value > 65535)
            fail("INVALID_ARGUMENT", name);
        return value;
    } catch (const Failure&) {
        throw;
    } catch (...) {
        fail("INVALID_ARGUMENT", name);
    }
}

static Options parse_args(int argc, char** argv)
{
    if (argc < 2 || std::string(argv[1]) != "init")
        fail("INVALID_ARGUMENT", "usage: companion_db init [options]");
    Options opt;
    std::map<std::string, std::string> values;
    for (int i = 2; i < argc; ++i) {
        std::string key = argv[i];
        if (key == "--help") {
            std::cout << "usage: companion_db init [options]\n";
            std::exit(0);
        }
        if (key.rfind("--", 0) != 0 || i + 1 >= argc)
            fail("INVALID_ARGUMENT", key);
        if (values.count(key))
            fail("INVALID_ARGUMENT", "duplicate " + key);
        values[key] = argv[++i];
    }
    auto req = [&](const char* key) -> std::string {
        auto it = values.find(key);
        if (it == values.end() || it->second.empty())
            fail("INVALID_ARGUMENT", key);
        return it->second;
    };
    auto absolute = [&](const std::string& raw, const char* name) -> fs::path {
        check_plain_value(name, raw);
        fs::path p(raw);
        if (!p.is_absolute())
            fail("INVALID_ARGUMENT", name);
        return p.lexically_normal();
    };
    opt.runtime_dir = absolute(req("--runtime-dir"), "--runtime-dir");
    opt.config_dir = absolute(req("--config-dir"), "--config-dir");
    opt.db_data_dir = absolute(req("--db-data-dir"), "--db-data-dir");
    opt.run_dir = absolute(req("--run-dir"), "--run-dir");
    opt.tmp_dir = absolute(req("--tmp-dir"), "--tmp-dir");
    opt.log_dir = absolute(req("--log-dir"), "--log-dir");
    opt.game_data_dir = absolute(req("--game-data-dir"), "--game-data-dir");
    opt.socket = absolute(req("--socket"), "--socket");
    if (values.count("--native-lib-dir"))
        opt.native_lib_dir = absolute(values["--native-lib-dir"], "--native-lib-dir");
    opt.mariadbd = absolute(req("--mariadbd"), "--mariadbd");
    opt.mariadb_cli = absolute(req("--mariadb-cli"), "--mariadb-cli");
    if (values.count("--auth-port"))
        opt.auth_port = parse_port(values["--auth-port"], "--auth-port");
    if (values.count("--world-port"))
        opt.world_port = parse_port(values["--world-port"], "--world-port");
    if (opt.auth_port == opt.world_port)
        fail("INVALID_ARGUMENT", "ports must differ");
    if (values.count("--init-timeout"))
        opt.init_timeout = parse_port(values["--init-timeout"], "--init-timeout");
    if (values.count("--ready-timeout"))
        opt.ready_timeout = parse_port(values["--ready-timeout"], "--ready-timeout");
    if (values.count("--playerbots-bots"))
        opt.playerbots_bots = parse_nonnegative(values["--playerbots-bots"],
                                                "--playerbots-bots");
    for (const auto& kv : values) {
        static const std::vector<std::string> allowed = {
            "--runtime-dir", "--config-dir", "--db-data-dir", "--run-dir",
            "--tmp-dir", "--log-dir", "--game-data-dir", "--socket",
            "--native-lib-dir", "--mariadbd", "--mariadb-cli",
            "--auth-port", "--world-port",
            "--init-timeout", "--ready-timeout", "--playerbots-bots"
        };
        if (std::find(allowed.begin(), allowed.end(), kv.first) == allowed.end())
            fail("INVALID_ARGUMENT", kv.first);
    }
    if (opt.socket.string().size() >= 107)
        fail("SOCKET_PATH_TOO_LONG");
    return opt;
}

static void remove_stale_temps(const fs::path& parent, const std::string& base)
{
    std::error_code ec;
    fs::directory_iterator it(parent, ec);
    if (ec)
        return;
    const std::string prefix = base + ".tmp.";
    std::vector<fs::path> remove_list;
    for (const auto& entry : it) {
        std::string name = entry.path().filename().string();
        if (name.rfind(prefix, 0) != 0)
            continue;
        struct stat st {};
        if (lstat(entry.path().c_str(), &st) != 0)
            continue;
        if (S_ISLNK(st.st_mode))
            continue;
        remove_list.push_back(entry.path());
    }
    for (const auto& path : remove_list) {
        std::error_code rm_ec;
        fs::remove_all(path, rm_ec);
    }
}

static void remove_stale_run_temps(const fs::path& run_dir)
{
    std::error_code ec;
    fs::directory_iterator it(run_dir, ec);
    if (ec)
        return;
    static const char* prefixes[] = {
        "mariadb-init.", ".client-cnf.", ".client-out.", ".client-err."
    };
    std::vector<fs::path> remove_list;
    for (const auto& entry : it) {
        std::string name = entry.path().filename().string();
        bool matches = false;
        for (const char* prefix : prefixes) {
            if (name.rfind(prefix, 0) == 0) {
                matches = true;
                break;
            }
        }
        if (!matches)
            continue;
        struct stat st {};
        if (lstat(entry.path().c_str(), &st) != 0)
            continue;
        if (!S_ISLNK(st.st_mode) && S_ISREG(st.st_mode))
            remove_list.push_back(entry.path());
    }
    for (const auto& path : remove_list)
        unlink(path.c_str());
}

static fs::path make_client_cnf(const fs::path& run_dir, const std::string& user,
                                const std::optional<std::string>& password,
                                const fs::path& socket)
{
    static uint64_t seq = 0;
    fs::path path = run_dir / (".client-cnf." +
                               std::to_string(static_cast<long long>(getpid())) +
                               "." + std::to_string(++seq));
    std::string content = "[client]\n";
    content += "user=" + user + "\n";
    if (password)
        content += "password=" + *password + "\n";
    content += "socket=\"" + socket.string() + "\"\n";
    content += "protocol=socket\n";
    content += "connect-timeout=5\n";
    int fd = open(path.c_str(), O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC | O_NOFOLLOW,
                  0600);
    if (fd < 0)
        fail("TEMP_FILE_FAILED");
    try {
        write_all(fd, content.data(), content.size());
        if (fsync(fd) != 0)
            fail("FSYNC_FAILED");
        close(fd);
        fd = -1;
    } catch (...) {
        if (fd >= 0)
            close(fd);
        unlink(path.c_str());
        throw;
    }
    return path;
}

static ProcResult query_client(const fs::path& client, const fs::path& run_dir,
                               const fs::path& socket, const std::string& user,
                               const std::optional<std::string>& password,
                               const std::string& sql, int timeout_sec)
{
    fs::path cnf = make_client_cnf(run_dir, user, password, socket);
    try {
        std::vector<std::string> args = {
            client.string(), "--defaults-file=" + cnf.string(), "-N", "-B"
        };
        ProcResult result = run_client_capture(args, sql, run_dir, timeout_sec);
        unlink(cnf.c_str());
        return result;
    } catch (...) {
        unlink(cnf.c_str());
        throw;
    }
}

static int import_sql_file(const fs::path& client, const fs::path& run_dir,
                          const fs::path& socket, const std::string& user,
                          const std::string& password, const std::string& database,
                          const fs::path& sql_file, const fs::path& log_file,
                          int timeout_sec)
{
    if (database != "auth" && database != "characters" &&
        database != "world" && database != "playerbots")
        fail("INVALID_ARGUMENT", "database");
    fs::path cnf = make_client_cnf(run_dir, user, password, socket);
    try {
        std::vector<std::string> args = {
            client.string(), "--defaults-file=" + cnf.string(),
            "--database=" + database, "-N", "-B"
        };
        ProcResult result = run_file_stdin(args, sql_file, log_file, timeout_sec);
        unlink(cnf.c_str());
        if (result.timed_out)
            fail("SQL_IMPORT_TIMEOUT", database);
        return result.exit_code;
    } catch (...) {
        unlink(cnf.c_str());
        throw;
    }
}

static void ensure_realmlist_port_unsigned(const fs::path& client,
                                           const fs::path& run_dir,
                                           const fs::path& socket,
                                           const std::string& user,
                                           const std::string& password)
{
    auto column_query = [&]() {
        return query_client(
            client, run_dir, socket, user, password,
            "SELECT DATA_TYPE, COLUMN_TYPE FROM information_schema.COLUMNS "
            "WHERE TABLE_SCHEMA='auth' AND TABLE_NAME='realmlist' "
            "AND COLUMN_NAME='port';\n", 15);
    };
    ProcResult column = column_query();
    if (column.timed_out || column.exit_code != 0)
        fail("REALMLIST_SCHEMA_UNEXPECTED");
    std::vector<std::string> fields;
    {
        std::string line = trim(column.out);
        if (line.find('\n') != std::string::npos ||
            line.find('\r') != std::string::npos)
            fail("REALMLIST_SCHEMA_UNEXPECTED");
        std::stringstream ss(line);
        std::string field;
        while (std::getline(ss, field, '\t'))
            fields.push_back(field);
    }
    if (fields.size() != 2 || fields[0] != "smallint")
        fail("REALMLIST_SCHEMA_UNEXPECTED");
    if (fields[1].find("unsigned") != std::string::npos)
        return;
    ProcResult altered = query_client(
        client, run_dir, socket, user, password,
        "ALTER TABLE auth.realmlist MODIFY COLUMN port SMALLINT UNSIGNED "
        "NOT NULL DEFAULT 8085;\n", 20);
    if (altered.timed_out || altered.exit_code != 0)
        fail("REALMLIST_SCHEMA_UNEXPECTED");
    ProcResult verified = column_query();
    if (verified.timed_out || verified.exit_code != 0 ||
        trim(verified.out).find("unsigned") == std::string::npos)
        fail("REALMLIST_SCHEMA_UNEXPECTED");
}

static void clear_fresh_auth_seed(const fs::path& client,
                                  const fs::path& run_dir,
                                  const fs::path& socket,
                                  const std::string& user,
                                  const std::string& password)
{
    ProcResult cleared = query_client(
        client, run_dir, socket, user, password,
        "START TRANSACTION;\n"
        "DELETE FROM `auth`.`account_access`;\n"
        "DELETE FROM `auth`.`account`;\n"
        "COMMIT;\n"
        "SELECT (SELECT COUNT(*) FROM `auth`.`account`) + "
        "(SELECT COUNT(*) FROM `auth`.`account_access`);\n",
        20);
    if (cleared.timed_out || cleared.exit_code != 0 ||
        trim(cleared.out) != "0")
        fail("AUTH_SEED_CLEAR_FAILED");
}

static bool process_running(pid_t pid, int& status)
{
    pid_t r = waitpid(pid, &status, WNOHANG);
    if (r == pid)
        return false;
    if (r < 0 && errno != EINTR)
        fail("WAIT_FAILED");
    return true;
}

static int stop_child(pid_t pid, bool& graceful)
{
    graceful = false;
    if (pid <= 0)
        return 0;
    kill(pid, SIGTERM);
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(30);
    int status = 0;
    while (true) {
        pid_t r = waitpid(pid, &status, WNOHANG);
        if (r == pid) {
            graceful = WIFEXITED(status) && WEXITSTATUS(status) == 0;
            return status;
        }
        if (r < 0) {
            if (errno == EINTR)
                continue;
            if (errno == ECHILD) {
                graceful = true;
                return 0;
            }
            fail("WAIT_FAILED");
        }
        if (std::chrono::steady_clock::now() >= deadline) {
            kill(pid, SIGKILL);
            while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {
            }
            return status;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(50));
    }
}

static void run_init(const Options& opt)
{
    ensure_dir(opt.runtime_dir, false);
    ensure_dir(opt.run_dir, true);
    ensure_dir(opt.tmp_dir, true);
    ensure_dir(opt.log_dir, true);
    ensure_dir(opt.config_dir, true);
    fs::path data_parent = opt.db_data_dir.parent_path();
    if (data_parent.empty())
        fail("UNSAFE_PATH", opt.db_data_dir.string());
    ensure_dir(data_parent, true);
    fs::path socket_parent = opt.socket.parent_path();
    if (!socket_parent.empty())
        ensure_dir(socket_parent, true);
    if (!path_exists(opt.mariadbd) || access(opt.mariadbd.c_str(), X_OK) != 0)
        fail("MISSING_EXECUTABLE", opt.mariadbd.string());
    if (!path_exists(opt.mariadb_cli) || access(opt.mariadb_cli.c_str(), X_OK) != 0)
        fail("MISSING_EXECUTABLE", opt.mariadb_cli.string());

    fs::path lock_path = opt.run_dir / ".db-init.lock";
    struct stat lock_st {};
    if (path_exists(lock_path, &lock_st)) {
        if (S_ISLNK(lock_st.st_mode) || !S_ISREG(lock_st.st_mode))
            fail("UNSAFE_PATH", lock_path.string());
    }
    int lock_fd = open(lock_path.c_str(), O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW,
                       0600);
    if (lock_fd < 0)
        fail("LOCK_FAILED");
    if (flock(lock_fd, LOCK_EX | LOCK_NB) != 0) {
        close(lock_fd);
        if (errno == EWOULDBLOCK || errno == EAGAIN)
            fail("DB_INIT_LOCKED");
        fail("LOCK_FAILED");
    }

    remove_stale_run_temps(opt.run_dir);
    loa_db_lease::Guard db_lease;
    try {
        acquire_db_launch_lease(opt.run_dir, opt.socket, opt.mariadbd,
                                opt.native_lib_dir, db_lease);
    } catch (...) {
        close_fd(lock_fd);
        throw;
    }

    fs::path bootstrap_sql = opt.runtime_dir / "share/mariadb/bootstrap.sql";
    fs::path upgrade_info_path = opt.runtime_dir / "share/mariadb/mariadb_upgrade_info";
    fs::path mariadb_template = opt.runtime_dir / "templates/mariadb.cnf.in";
    fs::path auth_template = opt.runtime_dir / "templates/authserver.conf.in";
    fs::path world_template = opt.runtime_dir / "templates/worldserver.conf.in";
    fs::path post_init_template = opt.runtime_dir / "templates/post-init.sql.in";
    fs::path playerbots_template = opt.runtime_dir / "templates/playerbots.conf.in";
    std::string bootstrap_text_check = read_text_file(bootstrap_sql, 64 * 1024 * 1024);
    if (bootstrap_text_check.empty())
        fail("EMPTY_ASSET", bootstrap_sql.string());
    std::string upgrade_info = read_text_file(upgrade_info_path, 256);
    if (upgrade_info.rfind("11.8.", 0) != 0 || upgrade_info.find('\n') != std::string::npos ||
        upgrade_info.find('\r') != std::string::npos)
        fail("BAD_UPGRADE_INFO");

    std::vector<std::string> template_texts = {
        read_text_file(mariadb_template), read_text_file(auth_template),
        read_text_file(world_template), read_text_file(post_init_template),
        read_text_file(playerbots_template)
    };

    struct stat data_st {};
    if (path_exists(opt.db_data_dir, &data_st)) {
        if (S_ISLNK(data_st.st_mode) || !S_ISDIR(data_st.st_mode))
            fail("DB_UNSAFE_DATA_DIR");
        if (!dir_is_empty(opt.db_data_dir)) {
            fs::path marker = opt.db_data_dir / ".loa-init-complete";
            struct stat marker_st {};
            if (!path_exists(marker, &marker_st))
                fail("DB_INIT_INCOMPLETE");
            if (S_ISLNK(marker_st.st_mode) || !S_ISREG(marker_st.st_mode))
                fail("DB_UNSAFE_DATA_DIR");
            fail("DB_ALREADY_INITIALIZED");
        }
    }
    remove_stale_temps(data_parent, opt.db_data_dir.filename().string());

    std::string db_user = "loa_" + random_hex(4);
    std::string db_password = random_hex(16);
    std::string root_password = random_hex(16);
    check_sql_value("DB_USER", db_user);
    check_sql_value("DB_PASSWORD", db_password);
    check_sql_value("DB_ROOT_PASSWORD", root_password);

    auto runtime_text = opt.runtime_dir.string();
    auto config_text = opt.config_dir.string();
    auto data_text = opt.db_data_dir.string();
    auto run_text = opt.run_dir.string();
    auto tmp_text = opt.tmp_dir.string();
    auto log_text = opt.log_dir.string();
    auto game_text = opt.game_data_dir.string();
    auto socket_text = opt.socket.string();
    auto mariadb_cli_text = opt.mariadb_cli.string();
    for (const std::string* value : {&runtime_text, &config_text, &data_text,
                                     &run_text, &tmp_text, &log_text, &game_text,
                                     &socket_text, &mariadb_cli_text}) {
        check_plain_value("path", *value);
    }

    std::map<std::string, std::string> vars = {
        {"RUNTIME_DIR", runtime_text},
        {"DB_DATA_DIR", data_text},
        {"DB_TMP_DIR", tmp_text},
        {"DB_SOCKET", socket_text},
        {"RUN_DIR", run_text},
        {"LOG_DIR", log_text},
        {"DATA_DIR", game_text},
        {"MYSQL_CLI", mariadb_cli_text},
        {"DB_USER", db_user},
        {"DB_PASSWORD", db_password},
        {"DB_ROOT_PASSWORD", root_password},
        {"AUTH_PORT", std::to_string(opt.auth_port)},
        {"WORLD_PORT", std::to_string(opt.world_port)},
        {"PLAYERBOTS_ENABLED", opt.playerbots_bots > 0 ? "1" : "0"},
        {"PLAYERBOTS_RANDOM_AUTOLOGIN", opt.playerbots_bots > 0 ? "1" : "0"},
        {"PLAYERBOTS_MIN_RANDOM_BOTS", std::to_string(opt.playerbots_bots)},
        {"PLAYERBOTS_MAX_RANDOM_BOTS", std::to_string(opt.playerbots_bots)},
        {"PLAYERBOTS_RANDOM_ACCOUNT_COUNT", opt.playerbots_bots > 0 ? "1" : "0"},
        {"PLAYERBOTS_ADDCLASS_ACCOUNT_POOL", "0"},
        {"PLAYERBOTS_RANDOM_LOGIN_AT_STARTUP", opt.playerbots_bots > 0 ? "1" : "0"},
    };
    std::string mariadb_conf = render_template(template_texts[0], vars);
    std::string auth_conf = render_template(template_texts[1], vars);
    std::string world_conf = render_template(template_texts[2], vars);
    std::string post_init_sql = render_template(template_texts[3], vars);
    std::string playerbots_conf = render_template(template_texts[4], vars);

    fs::path temp_data = data_parent / (opt.db_data_dir.filename().string() +
                                        ".tmp." +
                                        std::to_string(static_cast<long long>(getpid())));
    if (path_exists(temp_data))
        fail("STALE_TEMP_PRESENT");
    if (mkdir(temp_data.c_str(), 0700) != 0)
        fail("MKDIR_FAILED", temp_data.string());

    pid_t server_pid = -1;
    fs::path temp_cnf = opt.run_dir / ("mariadb-init." +
                                       std::to_string(static_cast<long long>(getpid())) +
                                       ".cnf");
    auto cleanup = [&](bool remove_data) {
        if (server_pid > 0) {
            bool graceful = false;
            try {
                stop_child(server_pid, graceful);
            } catch (...) {
            }
            server_pid = -1;
        }
        unlink(temp_cnf.c_str());
        if (remove_data) {
            std::error_code ec;
            fs::remove_all(temp_data, ec);
        }
    };

    try {
        fs::path bootstrap_log = opt.log_dir / "mariadb-init.log";
        std::vector<std::string> bootstrap_args = {
            opt.mariadbd.string(), "--no-defaults", "--bootstrap",
            "--basedir=" + runtime_text, "--datadir=" + temp_data.string(),
            "--lc-messages-dir=" + (opt.runtime_dir / "share/mariadb").string(),
            "--plugin-dir=" + (opt.runtime_dir / "plugins").string(),
            "--tmpdir=" + tmp_text, "--log-warnings=0",
            "--enforce-storage-engine=", "--max_allowed_packet=8M",
            "--net_buffer_length=16K"
        };
        ProcResult bootstrap = run_file_stdin(bootstrap_args, bootstrap_sql,
                                              bootstrap_log, opt.init_timeout,
                                              db_lease.fd);
        if (bootstrap.timed_out)
            fail("BOOTSTRAP_TIMEOUT");
        if (bootstrap.exit_code != 0)
            fail("BOOTSTRAP_FAILED", std::to_string(bootstrap.exit_code));
        struct stat mysql_st {};
        fs::path mysql_dir = temp_data / "mysql";
        if (!path_exists(mysql_dir, &mysql_st) || S_ISLNK(mysql_st.st_mode) ||
            !S_ISDIR(mysql_st.st_mode))
            fail("BOOTSTRAP_INCOMPLETE");
        write_direct_file(temp_data / "mariadb_upgrade_info", upgrade_info, 0600);

        std::map<std::string, std::string> temp_vars = vars;
        temp_vars["DB_DATA_DIR"] = temp_data.string();
        std::string temp_conf_text = render_template(template_texts[0], temp_vars);
        write_atomic_file(temp_cnf, temp_conf_text, 0600);
        fs::path server_log = opt.log_dir / "mariadb-init.log";
        int log_fd = open(server_log.c_str(),
                          O_CREAT | O_WRONLY | O_APPEND | O_CLOEXEC | O_NOFOLLOW, 0600);
        if (log_fd < 0)
            fail("LOG_OPEN_FAILED", server_log.string());
        pid_t parent = getpid();
        server_pid = fork();
        if (server_pid < 0) {
            close(log_fd);
            fail("FORK_FAILED");
        }
        if (server_pid == 0) {
            if (dup2(log_fd, STDOUT_FILENO) < 0 ||
                dup2(log_fd, STDERR_FILENO) < 0 ||
                dup2(log_fd, STDIN_FILENO) < 0)
                _exit(126);
            child_prepare(parent);
            if (db_lease.fd >= 0 && fcntl(db_lease.fd, F_SETFD, 0) != 0)
                _exit(126);
            std::vector<std::string> server_args = {
                opt.mariadbd.string(), "--defaults-file=" + temp_cnf.string()
            };
            exec_argv(server_args);
        }
        close(log_fd);

        auto ready_deadline = std::chrono::steady_clock::now() +
                              std::chrono::seconds(opt.ready_timeout);
        bool ready = false;
        while (std::chrono::steady_clock::now() < ready_deadline) {
            int child_status = 0;
            if (!process_running(server_pid, child_status))
                fail("SERVER_EXITED_EARLY");
            ProcResult probe = query_client(opt.mariadb_cli, opt.run_dir, opt.socket,
                                            "root", std::nullopt, "SELECT 1;\n", 5);
            if (!probe.timed_out && probe.exit_code == 0 &&
                trim(probe.out) == "1") {
                ready = true;
                break;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(250));
        }
        if (!ready)
            fail("SERVER_NOT_READY");

        ProcResult applied = query_client(opt.mariadb_cli, opt.run_dir, opt.socket,
                                          "root", std::nullopt, post_init_sql, 30);
        if (applied.timed_out)
            fail("POST_INIT_TIMEOUT");
        if (applied.exit_code != 0)
            fail("POST_INIT_FAILED");

        fs::path auth_sql = opt.runtime_dir / "sql/base/auth.sql";
        struct stat auth_st {};
        if (!path_exists(auth_sql, &auth_st) || S_ISLNK(auth_st.st_mode) ||
            !S_ISREG(auth_st.st_mode))
            fail("AUTH_SCHEMA_IMPORT_FAILED");
        if (import_sql_file(opt.mariadb_cli, opt.run_dir, opt.socket,
                            db_user, db_password, "auth", auth_sql,
                            opt.log_dir / "auth-schema-import.log", 60) != 0)
            fail("AUTH_SCHEMA_IMPORT_FAILED");
        ensure_realmlist_port_unsigned(opt.mariadb_cli, opt.run_dir,
                                       opt.socket, db_user, db_password);
        ProcResult realm_init = query_client(
            opt.mariadb_cli, opt.run_dir, opt.socket, db_user, db_password,
            "UPDATE auth.realmlist SET address='127.0.0.1', "
            "localAddress='127.0.0.1', port=" +
            std::to_string(opt.world_port) + " WHERE id=1;\n"
            "SELECT port, address, localAddress FROM auth.realmlist WHERE id=1;\n",
            15);
        if (realm_init.timed_out || realm_init.exit_code != 0 ||
            trim(realm_init.out) !=
                std::to_string(opt.world_port) + "\t127.0.0.1\t127.0.0.1")
            fail("REALMLIST_PROVISION_FAILED");
        clear_fresh_auth_seed(opt.mariadb_cli, opt.run_dir, opt.socket,
                              db_user, db_password);

        ProcResult no_pass = query_client(opt.mariadb_cli, opt.run_dir, opt.socket,
                                          "root", std::nullopt, "SELECT 1;\n", 15);
        if (no_pass.exit_code == 0 && trim(no_pass.out) == "1")
            fail("ROOT_PASSWORDLESS_ALLOWED");

        ProcResult meta = query_client(
            opt.mariadb_cli, opt.run_dir, opt.socket, db_user, db_password,
            "SELECT VERSION(), @@skip_networking, @@port, @@bind_address;\n", 15);
        if (meta.timed_out || meta.exit_code != 0)
            fail("VERIFY_QUERY_FAILED");
        std::string meta_line = trim(meta.out);
        std::vector<std::string> fields;
        {
            std::stringstream ss(meta_line);
            std::string field;
            while (std::getline(ss, field, '\t'))
                fields.push_back(field);
        }
        if (fields.size() != 4 || fields[0].rfind("11.8.", 0) != 0 ||
            fields[1] != "1" || fields[2] != "0" || fields[3] != "127.0.0.1")
            fail("ENGINE_POLICY_FAILED");

        ProcResult remote = query_client(
            opt.mariadb_cli, opt.run_dir, opt.socket, "root", root_password,
            "SELECT User, Host FROM mysql.global_priv WHERE Host <> 'localhost';\n", 15);
        if (remote.timed_out || remote.exit_code != 0)
            fail("ROOT_QUERY_FAILED");
        if (!trim(remote.out).empty())
            fail("REMOTE_ACCOUNT_REMAINS");

        ProcResult probe = query_client(
            opt.mariadb_cli, opt.run_dir, opt.socket, db_user, db_password,
            "CREATE TABLE auth.companion_init_probe (id INT PRIMARY KEY, note VARCHAR(32));\n"
            "INSERT INTO auth.companion_init_probe VALUES (1, 'persisted');\n"
            "SELECT note FROM auth.companion_init_probe;\n"
            "DROP TABLE auth.companion_init_probe;\n", 20);
        if (probe.timed_out || probe.exit_code != 0 ||
            trim(probe.out) != "persisted")
            fail("APP_USER_PROBE_FAILED");

        ProcResult denied_db = query_client(
            opt.mariadb_cli, opt.run_dir, opt.socket, db_user, db_password,
            "CREATE DATABASE companion_init_forbidden;\n", 15);
        if (denied_db.exit_code == 0)
            fail("APP_USER_OVERPRIVILEGED");

        ProcResult denied_mysql = query_client(
            opt.mariadb_cli, opt.run_dir, opt.socket, db_user, db_password,
            "CREATE TABLE mysql.companion_init_probe (id INT);\n", 15);
        if (denied_mysql.exit_code == 0)
            fail("APP_USER_OVERPRIVILEGED");

        bool graceful = false;
        int stop_status = stop_child(server_pid, graceful);
        server_pid = -1;
        if (!graceful)
            fail("SERVER_STOP_FAILED", std::to_string(WIFEXITED(stop_status) ?
                                                       WEXITSTATUS(stop_status) : -1));

        write_atomic_file(opt.config_dir / "mariadb.cnf", mariadb_conf, 0600);
        write_atomic_file(opt.config_dir / "authserver.conf", auth_conf, 0600);
        write_atomic_file(opt.config_dir / "worldserver.conf", world_conf, 0600);
        write_atomic_file(opt.config_dir / "playerbots.conf", playerbots_conf, 0600);
        write_atomic_file(opt.config_dir / "db-credentials",
                          "DB_USER=" + db_user + "\n" +
                          "DB_PASSWORD=" + db_password + "\n" +
                          "DB_ROOT_PASSWORD=" + root_password + "\n", 0600);

        std::string marker = "format=loa-db-init/v1\nengine_version=" + upgrade_info + "\n";
        write_atomic_file(temp_data / ".loa-init-complete", marker, 0600);
        fsync_dir(temp_data);
        if (rename(temp_data.c_str(), opt.db_data_dir.c_str()) != 0)
            fail("PUBLISH_FAILED");
        fsync_dir(data_parent);
    } catch (...) {
        cleanup(true);
        close_fd(lock_fd);
        throw;
    }
    unlink(temp_cnf.c_str());
    close_fd(lock_fd);
}

struct AccountOptions {
    fs::path config_dir;
    fs::path run_dir;
    fs::path socket;
    fs::path mariadb_cli;
    std::string username;
    // Only ever set by an explicit "--role gm", never derived from a name.
    bool game_master = false;
};

static void wipe_string(std::string& value)
{
    if (value.empty())
        return;
    volatile char* p = &value[0];
    for (size_t i = 0; i < value.size(); ++i)
        p[i] = 0;
    value.clear();
}

static AccountOptions parse_account_args(int argc, char** argv)
{
    if (argc < 2)
        fail("INVALID_ARGUMENT",
             "usage: companion_db account-create|account-count [options]");
    std::string command = argv[1];
    // Both only ask the running database and take no name.
    bool count_only = command == "account-count" ||
                      command == "database-access";
    if (command != "account-create" && !count_only)
        fail("INVALID_ARGUMENT",
             "usage: companion_db account-create|account-count [options]");
    AccountOptions opt;
    std::map<std::string, std::string> values;
    for (int i = 2; i < argc; ++i) {
        std::string key = argv[i];
        if (key == "--help") {
            std::cout << "usage: companion_db " << command << " "
                         "--config-dir DIR --run-dir DIR --mariadb-cli PATH "
                         "--socket PATH"
                      << (count_only ? "" : " --username NAME [--role player|gm]") << "\n";
            std::exit(0);
        }
        if (key.rfind("--", 0) != 0 || i + 1 >= argc)
            fail("INVALID_ARGUMENT", key);
        if (values.count(key))
            fail("INVALID_ARGUMENT", "duplicate " + key);
        values[key] = argv[++i];
    }
    auto req = [&](const char* key) -> std::string {
        auto it = values.find(key);
        if (it == values.end() || it->second.empty())
            fail("INVALID_ARGUMENT", key);
        return it->second;
    };
    auto absolute = [&](const std::string& raw, const char* name) -> fs::path {
        check_plain_value(name, raw);
        fs::path p(raw);
        if (!p.is_absolute())
            fail("INVALID_ARGUMENT", name);
        return p.lexically_normal();
    };
    opt.config_dir = absolute(req("--config-dir"), "--config-dir");
    opt.run_dir = absolute(req("--run-dir"), "--run-dir");
    opt.mariadb_cli = absolute(req("--mariadb-cli"), "--mariadb-cli");
    opt.socket = absolute(req("--socket"), "--socket");
    std::vector<std::string> allowed = {
        "--config-dir", "--run-dir", "--mariadb-cli", "--socket"
    };
    if (!count_only) {
        opt.username = req("--username");
        allowed.push_back("--username");
        allowed.push_back("--role");
        auto role = values.find("--role");
        if (role != values.end()) {
            if (role->second != "player" && role->second != "gm")
                fail("INVALID_ARGUMENT", "--role");
            opt.game_master = role->second == "gm";
        }
    }
    for (const auto& kv : values) {
        if (std::find(allowed.begin(), allowed.end(), kv.first) == allowed.end())
            fail("INVALID_ARGUMENT", kv.first);
    }
    if (opt.socket.string().size() >= 107)
        fail("SOCKET_PATH_TOO_LONG");
    if (!count_only) {
        if (opt.username.empty() || opt.username.size() > 16)
            fail("INVALID_VALUE", "username");
        check_sql_value("username", opt.username);
        opt.username = companion_srp6::upper_ascii(opt.username);
    }
    return opt;
}

static std::map<std::string, std::string> parse_credentials_text(
    const std::string& text)
{
    std::map<std::string, std::string> values;
    size_t pos = 0;
    while (pos < text.size()) {
        size_t nl = text.find('\n', pos);
        std::string line = nl == std::string::npos ? text.substr(pos) :
                           text.substr(pos, nl - pos);
        pos = nl == std::string::npos ? text.size() : nl + 1;
        if (!line.empty() && line.back() == '\r')
            line.pop_back();
        if (line.empty())
            continue;
        size_t eq = line.find('=');
        if (eq == std::string::npos || eq == 0 || eq + 1 >= line.size())
            fail("DB_CREDENTIALS_INVALID");
        std::string key = line.substr(0, eq);
        std::string value = line.substr(eq + 1);
        if (values.count(key))
            fail("DB_CREDENTIALS_INVALID");
        if (key != "DB_USER" && key != "DB_PASSWORD" &&
            key != "DB_ROOT_PASSWORD")
            fail("DB_CREDENTIALS_INVALID");
        check_sql_value(key, value);
        values[key] = value;
    }
    if (!values.count("DB_USER") || !values.count("DB_PASSWORD"))
        fail("DB_CREDENTIALS_INVALID");
    return values;
}

struct DbCredentials {
    std::string user;
    std::string password;
};

static DbCredentials load_account_credentials(const fs::path& config_dir)
{
    struct stat dir_st {};
    if (lstat(config_dir.c_str(), &dir_st) != 0 ||
        S_ISLNK(dir_st.st_mode) || !S_ISDIR(dir_st.st_mode) ||
        dir_st.st_uid != ::geteuid() || (dir_st.st_mode & 077) != 0)
        fail("CONFIG_DIR_PERMISSIONS");
    fs::path path = config_dir / "db-credentials";
    struct stat st {};
    if (lstat(path.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
        !S_ISREG(st.st_mode) || st.st_uid != ::geteuid() ||
        (st.st_mode & 077) != 0)
        fail("DB_CREDENTIALS_PERMISSIONS");
    auto values = parse_credentials_text(read_text_file(path, 8192));
    DbCredentials creds{values["DB_USER"], values["DB_PASSWORD"]};
    for (std::string* value : {&creds.user, &creds.password}) {
        for (unsigned char c : *value) {
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                  (c >= '0' && c <= '9') || c == '_'))
                fail("DB_CREDENTIALS_INVALID");
        }
    }
    return creds;
}

struct RealmPortOptions {
    fs::path config_dir;
    fs::path db_data_dir;
    fs::path run_dir;
    fs::path tmp_dir;
    fs::path log_dir;
    fs::path socket;
    fs::path native_lib_dir;
    fs::path mariadbd;
    fs::path mariadb_cli;
    int world_port = 0;
    int expected_world_port = 0;
    // Both address columns hold the same one: the address both game ports
    // listen on. The server gives it to every client that asks for the realm.
    std::string address = loa_listener::kLoopbackAddress;
};

static RealmPortOptions parse_realm_args(int argc, char** argv)
{
    const std::string command = argv[1];
    RealmPortOptions opt;
    std::map<std::string, std::string> values;
    for (int i = 2; i < argc; ++i) {
        std::string key = argv[i];
        if (key == "--help") {
            std::cout << "usage: companion_db " << command << " [options]\n";
            std::exit(0);
        }
        if (key.rfind("--", 0) != 0 || i + 1 >= argc)
            fail("INVALID_ARGUMENT", key);
        if (values.count(key))
            fail("INVALID_ARGUMENT", "duplicate " + key);
        values[key] = argv[++i];
    }
    auto req = [&](const char* key) -> std::string {
        auto it = values.find(key);
        if (it == values.end() || it->second.empty())
            fail("INVALID_ARGUMENT", key);
        return it->second;
    };
    auto absolute = [&](const std::string& raw, const char* name) -> fs::path {
        check_plain_value(name, raw);
        fs::path p(raw);
        if (!p.is_absolute())
            fail("INVALID_ARGUMENT", name);
        return p.lexically_normal();
    };
    opt.config_dir = absolute(req("--config-dir"), "--config-dir");
    opt.db_data_dir = absolute(req("--db-data-dir"), "--db-data-dir");
    opt.run_dir = absolute(req("--run-dir"), "--run-dir");
    opt.tmp_dir = absolute(req("--tmp-dir"), "--tmp-dir");
    opt.log_dir = absolute(req("--log-dir"), "--log-dir");
    opt.socket = absolute(req("--socket"), "--socket");
    if (values.count("--native-lib-dir"))
        opt.native_lib_dir = absolute(values["--native-lib-dir"], "--native-lib-dir");
    opt.mariadbd = absolute(req("--mariadbd"), "--mariadbd");
    opt.mariadb_cli = absolute(req("--mariadb-cli"), "--mariadb-cli");
    if (command != "read-realm")
        opt.world_port = parse_port(req("--world-port"), "--world-port");
    if (command == "update-realm-address") {
        opt.address = req("--realm-address");
        in_addr parsed {};
        if (!loa_listener::ParseListenerAddress(opt.address, parsed))
            fail("REALMLIST_ADDRESS_INVALID");
    }
    if (values.count("--expected-world-port"))
        opt.expected_world_port = parse_port(values["--expected-world-port"],
                                             "--expected-world-port");
    for (const auto& kv : values) {
        static const std::vector<std::string> allowed = {
            "--config-dir", "--db-data-dir", "--run-dir", "--tmp-dir",
            "--log-dir", "--socket", "--native-lib-dir", "--mariadbd",
            "--mariadb-cli", "--world-port", "--expected-world-port",
            "--realm-address"
        };
        if (std::find(allowed.begin(), allowed.end(), kv.first) == allowed.end() ||
            (kv.first == "--realm-address" && command != "update-realm-address"))
            fail("INVALID_ARGUMENT", kv.first);
    }
    if (opt.socket.string().size() >= 107)
        fail("SOCKET_PATH_TOO_LONG");
    if (opt.socket.parent_path() != opt.run_dir)
        fail("INVALID_ARGUMENT", "--socket");
    return opt;
}

struct RealmRow {
    int port = 0;
    std::string address;
    std::string local_address;
};

static const char kRealmQuery[] =
    "SELECT port, address, localAddress FROM auth.realmlist WHERE id=1;\n";

// Addresses are only told in a form that is safe to pass on.
static RealmRow parse_realm_row(const ProcResult& row)
{
    if (row.timed_out || row.exit_code != 0)
        fail("REALMLIST_QUERY_FAILED");
    std::string line = trim(row.out);
    if (line.find('\n') != std::string::npos ||
        line.find('\r') != std::string::npos)
        fail("REALMLIST_ENDPOINT_UNEXPECTED");
    std::vector<std::string> fields;
    std::stringstream ss(line);
    std::string field;
    while (std::getline(ss, field, '\t'))
        fields.push_back(field);
    if (fields.size() != 3 || fields[0].empty() || fields[0].size() > 5 ||
        fields[0].find_first_not_of("0123456789") != std::string::npos)
        fail("REALMLIST_ENDPOINT_UNEXPECTED");
    RealmRow out;
    out.port = std::stoi(fields[0]);
    if (out.port < 1 || out.port > 65535)
        fail("REALMLIST_ENDPOINT_UNEXPECTED");
    auto plain = [](const std::string& text) {
        return !text.empty() && text.size() <= 64 &&
               text.find_first_not_of("abcdefghijklmnopqrstuvwxyz"
                                      "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
                                      "0123456789.:-") == std::string::npos ?
                   text : std::string("other");
    };
    out.address = plain(fields[1]);
    out.local_address = plain(fields[2]);
    return out;
}

static int realm_row_port(const ProcResult& row,
                          const std::string& address =
                              loa_listener::kLoopbackAddress)
{
    RealmRow realm = parse_realm_row(row);
    if (realm.address != address || realm.local_address != address)
        fail("REALMLIST_ENDPOINT_UNEXPECTED");
    return realm.port;
}

// Runs the task with the database alone: no game port, no network, and only
// while nothing else uses it.
static void with_private_database(
    const RealmPortOptions& opt,
    const std::function<void(const DbCredentials&)>& task)
{
    ensure_dir(opt.config_dir, false);
    ensure_dir(opt.db_data_dir, false);
    ensure_dir(opt.run_dir, false);
    ensure_dir(opt.tmp_dir, false);
    ensure_dir(opt.log_dir, false);
    struct stat dir_st {};
    if (lstat(opt.config_dir.c_str(), &dir_st) != 0 ||
        S_ISLNK(dir_st.st_mode) || !S_ISDIR(dir_st.st_mode) ||
        dir_st.st_uid != ::geteuid() || (dir_st.st_mode & 077) != 0)
        fail("CONFIG_DIR_PERMISSIONS");
    if (lstat(opt.run_dir.c_str(), &dir_st) != 0 ||
        S_ISLNK(dir_st.st_mode) || !S_ISDIR(dir_st.st_mode) ||
        dir_st.st_uid != ::geteuid() || (dir_st.st_mode & 077) != 0)
        fail("RUN_DIR_PERMISSIONS");
    if (lstat(opt.log_dir.c_str(), &dir_st) != 0 ||
        S_ISLNK(dir_st.st_mode) || !S_ISDIR(dir_st.st_mode) ||
        dir_st.st_uid != ::geteuid() || (dir_st.st_mode & 077) != 0)
        fail("LOG_DIR_PERMISSIONS");
    struct stat marker_st {};
    fs::path marker = opt.db_data_dir / ".loa-init-complete";
    if (!path_exists(marker, &marker_st) || S_ISLNK(marker_st.st_mode) ||
        !S_ISREG(marker_st.st_mode))
        fail("DB_NOT_INITIALIZED");
    std::string marker_text = read_text_file(marker, 4096);
    if (marker_text.find("format=loa-db-init/v1") == std::string::npos)
        fail("DB_NOT_INITIALIZED");
    fs::path mariadb_cnf = opt.config_dir / "mariadb.cnf";
    struct stat cnf_st {};
    if (!path_exists(mariadb_cnf, &cnf_st) || S_ISLNK(cnf_st.st_mode) ||
        !S_ISREG(cnf_st.st_mode))
        fail("MARIADB_CONFIG_UNSAFE");
    static_cast<void>(read_text_file(mariadb_cnf, 64 * 1024));
    DbCredentials creds = load_account_credentials(opt.config_dir);
    if (!path_exists(opt.mariadbd) || access(opt.mariadbd.c_str(), X_OK) != 0)
        fail("MISSING_EXECUTABLE", opt.mariadbd.string());
    if (!path_exists(opt.mariadb_cli) || access(opt.mariadb_cli.c_str(), X_OK) != 0)
        fail("MISSING_EXECUTABLE", opt.mariadb_cli.string());

    fs::path lock_path = opt.run_dir / ".db-init.lock";
    struct stat lock_st {};
    if (path_exists(lock_path, &lock_st)) {
        if (S_ISLNK(lock_st.st_mode) || !S_ISREG(lock_st.st_mode))
            fail("UNSAFE_PATH", lock_path.string());
    }
    int lock_fd = open(lock_path.c_str(),
                       O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (lock_fd < 0)
        fail("LOCK_FAILED");
    if (flock(lock_fd, LOCK_EX | LOCK_NB) != 0) {
        close(lock_fd);
        if (errno == EWOULDBLOCK || errno == EAGAIN)
            fail("DB_PORT_LOCKED");
        fail("LOCK_FAILED");
    }
    loa_db_lease::Guard db_lease;
    try {
        acquire_db_launch_lease(opt.run_dir, opt.socket, opt.mariadbd,
                                opt.native_lib_dir, db_lease);
    } catch (...) {
        close_fd(lock_fd);
        throw;
    }

    pid_t server_pid = -1;
    try {
        fs::path server_log = opt.log_dir / "mariadb-port-sync.log";
        int log_fd = open(server_log.c_str(),
                          O_CREAT | O_WRONLY | O_APPEND | O_CLOEXEC | O_NOFOLLOW,
                          0600);
        if (log_fd < 0)
            fail("LOG_OPEN_FAILED", server_log.string());
        pid_t parent = getpid();
        server_pid = fork();
        if (server_pid < 0) {
            close(log_fd);
            fail("FORK_FAILED");
        }
        if (server_pid == 0) {
            if (dup2(log_fd, STDOUT_FILENO) < 0 ||
                dup2(log_fd, STDERR_FILENO) < 0 ||
                dup2(log_fd, STDIN_FILENO) < 0)
                _exit(126);
            child_prepare(parent);
            if (db_lease.fd >= 0 && fcntl(db_lease.fd, F_SETFD, 0) != 0)
                _exit(126);
            std::vector<std::string> args = {
                opt.mariadbd.string(), "--defaults-file=" + mariadb_cnf.string()
            };
            exec_argv(args);
        }
        close(log_fd);
        auto deadline = std::chrono::steady_clock::now() +
                        std::chrono::seconds(30);
        bool ready = false;
        while (std::chrono::steady_clock::now() < deadline) {
            int child_status = 0;
            if (!process_running(server_pid, child_status))
                fail("SERVER_EXITED_EARLY");
            ProcResult probe = query_client(opt.mariadb_cli, opt.run_dir,
                                            opt.socket, creds.user,
                                            creds.password, "SELECT 1;\n", 5);
            if (!probe.timed_out && probe.exit_code == 0 &&
                trim(probe.out) == "1") {
                ready = true;
                break;
            }
            std::this_thread::sleep_for(
                std::chrono::milliseconds(250));
        }
        if (!ready)
            fail("SERVER_NOT_READY");
        task(creds);
        bool graceful = false;
        stop_child(server_pid, graceful);
        server_pid = -1;
        if (!graceful)
            fail("SERVER_STOP_FAILED");
    } catch (...) {
        if (server_pid > 0) {
            bool ignored = false;
            try {
                stop_child(server_pid, ignored);
            } catch (...) {
            }
        }
        throw;
    }
}

static void run_realm_port_update(const RealmPortOptions& opt)
{
    int previous = 0;
    with_private_database(opt, [&](const DbCredentials& creds) {
        ensure_realmlist_port_unsigned(opt.mariadb_cli, opt.run_dir,
                                       opt.socket, creds.user,
                                       creds.password);
        ProcResult before = query_client(
            opt.mariadb_cli, opt.run_dir, opt.socket, creds.user,
            creds.password,
            "SELECT port, address, localAddress FROM auth.realmlist WHERE id=1;\n",
            15);
        previous = realm_row_port(before);
        if (previous != opt.world_port) {
            if (previous != opt.expected_world_port)
                fail("REALMLIST_PORT_UNEXPECTED");
            ProcResult updated = query_client(
                opt.mariadb_cli, opt.run_dir, opt.socket, creds.user,
                creds.password,
                "UPDATE auth.realmlist SET port=" +
                std::to_string(opt.world_port) +
                " WHERE id=1 AND port=" + std::to_string(previous) +
                " AND address='127.0.0.1' AND localAddress='127.0.0.1';\n"
                "SELECT ROW_COUNT();\n", 15);
            if (updated.timed_out || updated.exit_code != 0 ||
                trim(updated.out) != "1")
                fail("REALMLIST_UPDATE_FAILED");
            ProcResult verified = query_client(
                opt.mariadb_cli, opt.run_dir, opt.socket, creds.user,
                creds.password,
                "SELECT port, address, localAddress FROM auth.realmlist WHERE id=1;\n",
                15);
            if (realm_row_port(verified) != opt.world_port)
                fail("REALMLIST_UPDATE_FAILED");
        }
    });
    std::cout << "COMPANION_DB_REALM_PORT_OK port=" << opt.world_port
              << " previous=" << previous << "\n";
}

// Whatever address the realm has, it gets the one the ports will listen on.
// Its port has to be the new or the former one, and both change in one step.
static void run_realm_address_update(const RealmPortOptions& opt)
{
    RealmRow previous;
    with_private_database(opt, [&](const DbCredentials& creds) {
        auto ask = [&](const std::string& sql) {
            return query_client(opt.mariadb_cli, opt.run_dir, opt.socket,
                                creds.user, creds.password, sql, 15);
        };
        previous = parse_realm_row(ask(kRealmQuery));
        if (previous.port != opt.world_port) {
            if (previous.port != opt.expected_world_port)
                fail("REALMLIST_PORT_UNEXPECTED");
            ensure_realmlist_port_unsigned(opt.mariadb_cli, opt.run_dir,
                                           opt.socket, creds.user,
                                           creds.password);
        }
        if (previous.port == opt.world_port &&
            previous.address == opt.address &&
            previous.local_address == opt.address)
            return;
        // Checked to be nothing but digits and dots.
        ProcResult updated = ask(
            "SET @address='" + opt.address + "', @port=" +
            std::to_string(opt.world_port) + ", @former=" +
            std::to_string(previous.port) + ";\n"
            "PREPARE realm FROM 'UPDATE auth.realmlist SET port=?, address=?, "
            "localAddress=? WHERE id=1 AND port=?';\n"
            "START TRANSACTION;\n"
            "EXECUTE realm USING @port, @address, @address, @former;\n"
            "SELECT ROW_COUNT();\n"
            "COMMIT;\n");
        if (updated.timed_out || updated.exit_code != 0 ||
            trim(updated.out) != "1")
            fail("REALMLIST_UPDATE_FAILED");
        if (realm_row_port(ask(kRealmQuery), opt.address) != opt.world_port)
            fail("REALMLIST_UPDATE_FAILED");
    });
    std::cout << "COMPANION_DB_REALM_ADDRESS_OK address=" << opt.address
              << " port=" << opt.world_port << " previous="
              << previous.address << "\n";
}

// Asks the running server's database, or starts it alone for the question.
static void run_realm_read(const RealmPortOptions& opt)
{
    RealmRow realm;
    bool answered = false;
    struct stat socket_st {};
    if (lstat(opt.socket.c_str(), &socket_st) == 0 &&
        S_ISSOCK(socket_st.st_mode) && socket_st.st_uid == ::geteuid()) {
        DbCredentials creds = load_account_credentials(opt.config_dir);
        ProcResult row = query_client(opt.mariadb_cli, opt.run_dir, opt.socket,
                                      creds.user, creds.password, kRealmQuery,
                                      15);
        if (!row.timed_out && row.exit_code == 0) {
            realm = parse_realm_row(row);
            answered = true;
        }
    }
    if (!answered) {
        with_private_database(opt, [&](const DbCredentials& creds) {
            realm = parse_realm_row(query_client(
                opt.mariadb_cli, opt.run_dir, opt.socket, creds.user,
                creds.password, kRealmQuery, 15));
        });
    }
    std::cout << "COMPANION_DB_REALM port=" << realm.port << " address="
              << realm.address << " local_address=" << realm.local_address
              << "\n";
}

static std::string read_account_password()
{
    char buf[129];
    size_t len = 0;
    while (true) {
        ssize_t n = ::read(STDIN_FILENO, buf + len, sizeof(buf) - len);
        if (n < 0) {
            if (errno == EINTR)
                continue;
            fail("PASSWORD_READ_FAILED");
        }
        if (n == 0)
            break;
        len += static_cast<size_t>(n);
        if (len == sizeof(buf))
            fail("PASSWORD_INVALID");
    }
    std::string raw(buf, len);
    volatile char* wipe_buf = buf;
    for (size_t i = 0; i < len; ++i)
        wipe_buf[i] = 0;
    if (!raw.empty() && raw.back() == '\n')
        raw.pop_back();
    // Original 18414 client/server limit: 1-16 single-line ASCII bytes.
    // Preserve spaces and symbols exactly; never trim or truncate.
    if (raw.empty() || raw.size() > 16)
        fail("PASSWORD_INVALID");
    for (unsigned char c : raw) {
        if (c < 0x20 || c > 0x7e)
            fail("PASSWORD_INVALID");
    }
    return raw;
}

// SEC_ADMINISTRATOR of Common.h: the highest level an account can have in the
// game. The level above it is only for the console of the server.
static const int kGameMasterLevel = 3;

// Rights are only given where all of it can be taken back in one step, and
// where the server gives this level its commands.
static void require_gm_storage(const AccountOptions& opt,
                               const DbCredentials& creds)
{
    ProcResult storage = query_client(
        opt.mariadb_cli, opt.run_dir, opt.socket, creds.user, creds.password,
        "SELECT (SELECT COUNT(*) FROM information_schema.TABLES WHERE "
        "TABLE_SCHEMA='auth' AND TABLE_NAME IN ('account','account_access') "
        "AND ENGINE='InnoDB'), (SELECT COUNT(*) FROM "
        "information_schema.COLUMNS WHERE TABLE_SCHEMA='auth' AND "
        "TABLE_NAME='account_access' AND COLUMN_NAME IN "
        "('id','gmlevel','RealmID')), (SELECT COUNT(*)>0 FROM "
        "auth.rbac_default_permissions WHERE secId=" +
        std::to_string(kGameMasterLevel) + " AND realmId=-1);\n", 15);
    if (storage.exit_code != 0 || storage.timed_out ||
        trim(storage.out) != "2\t3\t1")
        fail("ACCOUNT_GM_UNSUPPORTED");
}

static void run_account_create(const AccountOptions& opt)
{
    struct stat run_st {};
    if (lstat(opt.run_dir.c_str(), &run_st) != 0 ||
        S_ISLNK(run_st.st_mode) || !S_ISDIR(run_st.st_mode) ||
        run_st.st_uid != ::geteuid() || (run_st.st_mode & 077) != 0)
        fail("RUN_DIR_PERMISSIONS");
    if (!path_exists(opt.mariadb_cli) || access(opt.mariadb_cli.c_str(), X_OK) != 0)
        fail("MISSING_EXECUTABLE", opt.mariadb_cli.string());
    struct stat sock_st {};
    if (!path_exists(opt.socket, &sock_st) ||
        S_ISLNK(sock_st.st_mode) || !S_ISSOCK(sock_st.st_mode) ||
        sock_st.st_uid != ::geteuid())
        fail("DB_NOT_RUNNING");
    DbCredentials creds = load_account_credentials(opt.config_dir);
    auto sql_trim = [](std::string s) { return trim(std::move(s)); };
    ProcResult dup = query_client(
        opt.mariadb_cli, opt.run_dir, opt.socket, creds.user, creds.password,
        "SELECT COUNT(*) FROM auth.account WHERE username='" + opt.username + "';\n", 15);
    if (dup.exit_code != 0 || dup.timed_out)
        fail("DB_QUERY_FAILED");
    std::string count = sql_trim(dup.out);
    if (count != "0" && count != "1")
        fail("DB_QUERY_FAILED");
    if (count != "0")
        fail("ACCOUNT_EXISTS");
    std::string password = read_account_password();
    std::string salt_hex = random_hex(32);
    companion_srp6::Registration reg;
    try {
        reg = companion_srp6::make_registration(opt.username, password, salt_hex);
    } catch (const std::exception&) {
        wipe_string(password);
        fail("PASSWORD_INVALID");
    }
    wipe_string(password);
    if (opt.game_master)
        require_gm_storage(opt, creds);
    // One transaction on one connection. The client stops at the first error,
    // and a closed connection rolls back: there is never an account without
    // the rights that were asked for, nor one with rights nobody asked for.
    // The rights go to the id of this insert, not to a name.
    const std::string rights =
        "(SELECT COUNT(*) FROM `auth`.`account_access` WHERE `id`=@made)";
    const std::string own_rights =
        "(SELECT COUNT(*) FROM `auth`.`account_access` WHERE `id`=@made AND "
        "`gmlevel`=" + std::to_string(kGameMasterLevel) +
        " AND `RealmID`=-1)";
    auto require = [](const std::string& condition) {
        // A subquery with two rows is an error; that ends the client.
        return "SELECT IF(" + condition +
               ",1,(SELECT 1 UNION ALL SELECT 2)) INTO @checked;\n";
    };
    std::string sql =
        "START TRANSACTION;\n"
        "INSERT INTO `auth`.`account` (`username`,`sha_pass_hash`,`v`,`s`,`expansion`,"
        "`locked`,`failed_logins`,`online`,`sessionkey`) VALUES ('" +
        opt.username + "','','" + reg.verifier_db_hex + "','" +
        reg.salt_db_hex + "',4,0,0,0,'');\n"
        "SET @made=LAST_INSERT_ID();\n" +
        // Rights left behind by a deleted account must not come back.
        require("@made>0 AND " + rights + "=0 AND (SELECT COUNT(*) FROM "
                "`auth`.`rbac_account_permissions` WHERE `accountId`=@made)=0");
    if (opt.game_master)
        sql += "INSERT INTO `auth`.`account_access` (`id`,`gmlevel`,`RealmID`) "
               "VALUES (@made," + std::to_string(kGameMasterLevel) + ",-1);\n" +
               require(rights + "=1 AND " + own_rights + "=1");
    sql += "COMMIT;\n";
    ProcResult inserted = query_client(
        opt.mariadb_cli, opt.run_dir, opt.socket, creds.user, creds.password,
        sql, 15);
    const bool made = inserted.exit_code == 0 && !inserted.timed_out;
    // What is stored decides, also after a lost answer. The fresh salt tells
    // this account from one that somebody else made under the same name.
    ProcResult stored = query_client(
        opt.mariadb_cli, opt.run_dir, opt.socket, creds.user, creds.password,
        "SELECT a.id, a.s='" + reg.salt_db_hex + "', (SELECT COUNT(*) FROM "
        "auth.account_access aa WHERE aa.id=a.id), (SELECT COUNT(*) FROM "
        "auth.account_access aa WHERE aa.id=a.id AND aa.gmlevel=" +
        std::to_string(kGameMasterLevel) + " AND aa.RealmID=-1) "
        "FROM auth.account a WHERE a.username='" + opt.username + "';\n", 15);
    if (stored.exit_code != 0 || stored.timed_out)
        fail(made ? "ACCOUNT_ID_QUERY_FAILED" : "ACCOUNT_INSERT_FAILED");
    std::vector<std::string> fields;
    {
        std::stringstream line(sql_trim(stored.out));
        std::string field;
        while (std::getline(line, field, '\t'))
            fields.push_back(field);
    }
    if (fields.empty())
        fail(opt.game_master ? "ACCOUNT_GM_NOT_CREATED" : "ACCOUNT_INSERT_FAILED");
    if (fields.size() != 4)
        fail("ACCOUNT_ID_QUERY_FAILED");
    if (fields[1] != "1")
        fail("ACCOUNT_EXISTS");
    const std::string id = fields[0];
    if (id.empty() || id.size() > 10 ||
        !std::all_of(id.begin(), id.end(),
                     [](unsigned char c) { return c >= '0' && c <= '9'; }) ||
        id == "0")
        fail("ACCOUNT_ID_QUERY_FAILED");
    const std::string expected = opt.game_master ? "1" : "0";
    if (fields[2] != expected || fields[3] != expected)
        fail("ACCOUNT_ROLE_UNEXPECTED");
    std::cout << "COMPANION_DB_ACCOUNT_OK username=" << opt.username
              << " id=" << id << (opt.game_master ? " role=gm" : "") << "\n";
}



static void verify_account_helper_paths(const fs::path& run_dir,
                                       const fs::path& socket,
                                       const fs::path& mariadb_cli)
{
    struct stat run_st {};
    if (lstat(run_dir.c_str(), &run_st) != 0 ||
        S_ISLNK(run_st.st_mode) || !S_ISDIR(run_st.st_mode) ||
        run_st.st_uid != ::geteuid() || (run_st.st_mode & 077) != 0)
        fail("RUN_DIR_PERMISSIONS");
    if (!path_exists(mariadb_cli) || access(mariadb_cli.c_str(), X_OK) != 0)
        fail("MISSING_EXECUTABLE", mariadb_cli.string());
    struct stat sock_st {};
    if (!path_exists(socket, &sock_st) ||
        S_ISLNK(sock_st.st_mode) || !S_ISSOCK(sock_st.st_mode) ||
        sock_st.st_uid != ::geteuid())
        fail("DB_NOT_RUNNING");
}

// Counts the accounts of people. The server makes accounts for its bots at the
// first start; with them the app would never offer to create the first one.
static void run_account_count(const AccountOptions& opt)
{
    verify_account_helper_paths(opt.run_dir, opt.socket, opt.mariadb_cli);
    DbCredentials creds = load_account_credentials(opt.config_dir);
    ProcResult count_result = query_client(
        opt.mariadb_cli, opt.run_dir, opt.socket, creds.user, creds.password,
        "SELECT COUNT(*) FROM auth.account WHERE UPPER(username) NOT LIKE "
        "'RNDBOT%';\n", 15);
    if (count_result.exit_code != 0 || count_result.timed_out)
        fail("DB_QUERY_FAILED");
    std::string count = trim(count_result.out);
    if (count.empty() || count.size() > 10 ||
        !std::all_of(count.begin(), count.end(),
                     [](unsigned char c) { return c >= '0' && c <= '9'; }))
        fail("DB_QUERY_FAILED");
    std::cout << "COMPANION_DB_ACCOUNT_COUNT count=" << count << "\n";
}

// How the running database can be reached, as it says itself. Told are only
// facts that open nothing: no name, no password, no path.
static void run_database_access(const AccountOptions& opt)
{
    verify_account_helper_paths(opt.run_dir, opt.socket, opt.mariadb_cli);
    DbCredentials creds = load_account_credentials(opt.config_dir);
    ProcResult asked = query_client(
        opt.mariadb_cli, opt.run_dir, opt.socket, creds.user, creds.password,
        "SELECT VERSION(), @@skip_networking, @@port, "
        "IFNULL(@@bind_address,''), @@socket;\n"
        "SHOW CREATE USER CURRENT_USER();\n", 15);
    if (asked.exit_code != 0 || asked.timed_out) {
        wipe_string(asked.out);
        fail("DB_QUERY_FAILED");
    }
    const size_t end = asked.out.find('\n');
    std::string facts = asked.out.substr(0, end);
    std::string user = end == std::string::npos ? "" :
                       asked.out.substr(end + 1);
    wipe_string(asked.out);
    // The statement also holds the hash of the password; only the way of
    // the login is kept.
    std::string login = "other";
    if (user.find(" IDENTIFIED BY PASSWORD ") != std::string::npos ||
        user.find(" IDENTIFIED VIA mysql_native_password USING ") !=
            std::string::npos)
        login = "mysql_native_password";
    wipe_string(user);
    std::vector<std::string> fields;
    {
        std::stringstream line(facts);
        std::string field;
        while (std::getline(line, field, '\t'))
            fields.push_back(field);
    }
    auto plain = [](const std::string& text) {
        return !text.empty() && text.size() <= 64 &&
               std::all_of(text.begin(), text.end(), [](unsigned char c) {
                   return std::isalnum(c) || c == '.' || c == '-' ||
                          c == '_' || c == '+' || c == ':' || c == '*';
               });
    };
    if (fields.size() != 5 || !plain(fields[0]) ||
        (fields[1] != "0" && fields[1] != "1") || fields[2].size() > 5 ||
        !std::all_of(fields[2].begin(), fields[2].end(),
                     [](unsigned char c) { return std::isdigit(c); }) ||
        (!fields[3].empty() && !plain(fields[3])))
        fail("DB_QUERY_FAILED");
    if (fields[4] != opt.socket.string())
        fail("DB_SOCKET_UNEXPECTED");
    std::cout << "COMPANION_DB_ACCESS version=" << fields[0]
              << " networking=" << (fields[1] == "1" ? "off" : "on")
              << " port=" << fields[2] << " login=" << login << "\n";
}

struct WorldImportOptions {
    fs::path config_dir;
    fs::path db_data_dir;
    fs::path run_dir;
    fs::path tmp_dir;
    fs::path log_dir;
    fs::path socket;
    fs::path native_lib_dir;
    fs::path mariadbd;
    fs::path mariadb_cli;
    fs::path world_sql;
    uint64_t max_chunk_bytes = 64ULL * 1024ULL * 1024ULL;
    int chunk_timeout_sec = 900;
    bool progress = false;
    bool discard_unfinished = false;
};

// Lines for a caller that shows progress (--progress): one at the start, then
// at most one a second, and one for each finished part of the dump.
class WorldProgress {
public:
    WorldProgress(bool enabled, uint64_t parts, uint64_t bytes)
        : enabled_(enabled), parts_total_(parts), bytes_total_(bytes) {}

    void start(uint64_t parts, uint64_t bytes)
    {
        parts_ = parts;
        bytes_ = bytes;
        report();
    }
    void sent(uint64_t bytes)
    {
        bytes_ += bytes;
        if (std::chrono::steady_clock::now() - last_ >= std::chrono::seconds(1))
            report();
    }
    void part_done()
    {
        ++parts_;
        report();
    }

private:
    void report()
    {
        if (!enabled_)
            return;
        last_ = std::chrono::steady_clock::now();
        std::cout << "COMPANION_DB_PROGRESS pass=world files=" << parts_ << "/"
                  << parts_total_ << " bytes=" << bytes_ << "/" << bytes_total_
                  << std::endl;
    }

    bool enabled_;
    uint64_t parts_total_;
    uint64_t bytes_total_;
    uint64_t parts_ = 0;
    uint64_t bytes_ = 0;
    std::chrono::steady_clock::time_point last_;
};

struct WorldSqlChunk {
    uint64_t offset = 0;
    uint64_t length = 0;
};

struct WorldSqlPlan {
    uint64_t size = 0;
    uint64_t prefix_len = 0;
    uint64_t expected_tables = 0;
    std::vector<WorldSqlChunk> chunks;
};

struct WorldImportState {
    bool exists = false;
    bool complete = false;
    std::string digest;
    uint64_t size = 0;
    uint64_t prefix_len = 0;
    uint64_t expected_tables = 0;
    std::vector<WorldSqlChunk> chunks;
};

static uint64_t parse_uint64_field(const std::string& text, const char* name)
{
    if (text.empty() || text.size() > 20)
        fail("INVALID_ARGUMENT", name);
    uint64_t value = 0;
    for (unsigned char c : text) {
        if (c < '0' || c > '9')
            fail("INVALID_ARGUMENT", name);
        if (value > (UINT64_MAX - static_cast<uint64_t>(c - '0')) / 10)
            fail("INVALID_ARGUMENT", name);
        value = value * 10 + static_cast<uint64_t>(c - '0');
    }
    return value;
}

static uint64_t parse_world_table_count(const ProcResult& result)
{
    if (result.timed_out || result.exit_code != 0)
        fail("WORLD_TABLE_COUNT_FAILED");
    return parse_uint64_field(trim(result.out), "world table count");
}

static WorldImportOptions parse_world_import_args(int argc, char** argv)
{
    if (argc < 2 || std::string(argv[1]) != "import-world")
        fail("INVALID_ARGUMENT", "usage: companion_db import-world [options]");
    WorldImportOptions opt;
    std::map<std::string, std::string> values;
    for (int i = 2; i < argc; ++i) {
        std::string key = argv[i];
        if (key == "--help") {
            std::cout << "usage: companion_db import-world --config-dir DIR "
                         "--db-data-dir DIR --run-dir DIR --tmp-dir DIR "
                         "--log-dir DIR --socket PATH --mariadbd PATH "
                         "--mariadb-cli PATH --world-sql PATH "
                         "[--max-chunk-bytes N] [--chunk-timeout SEC] "
                         "[--progress] [--discard-unfinished]\n";
            std::exit(0);
        }
        if (key == "--discard-unfinished") {
            if (opt.discard_unfinished)
                fail("INVALID_ARGUMENT", "duplicate " + key);
            opt.discard_unfinished = true;
            continue;
        }
        if (key == "--progress") {
            if (opt.progress)
                fail("INVALID_ARGUMENT", "duplicate " + key);
            opt.progress = true;
            continue;
        }
        if (key.rfind("--", 0) != 0 || i + 1 >= argc)
            fail("INVALID_ARGUMENT", key);
        if (values.count(key))
            fail("INVALID_ARGUMENT", "duplicate " + key);
        values[key] = argv[++i];
    }
    auto req = [&](const char* key) -> std::string {
        auto it = values.find(key);
        if (it == values.end() || it->second.empty())
            fail("INVALID_ARGUMENT", key);
        return it->second;
    };
    auto absolute = [&](const std::string& raw, const char* name) -> fs::path {
        check_plain_value(name, raw);
        fs::path p(raw);
        if (!p.is_absolute())
            fail("INVALID_ARGUMENT", name);
        return p.lexically_normal();
    };
    opt.config_dir = absolute(req("--config-dir"), "--config-dir");
    opt.db_data_dir = absolute(req("--db-data-dir"), "--db-data-dir");
    opt.run_dir = absolute(req("--run-dir"), "--run-dir");
    opt.tmp_dir = absolute(req("--tmp-dir"), "--tmp-dir");
    opt.log_dir = absolute(req("--log-dir"), "--log-dir");
    opt.socket = absolute(req("--socket"), "--socket");
    if (values.count("--native-lib-dir"))
        opt.native_lib_dir = absolute(values["--native-lib-dir"], "--native-lib-dir");
    opt.mariadbd = absolute(req("--mariadbd"), "--mariadbd");
    opt.mariadb_cli = absolute(req("--mariadb-cli"), "--mariadb-cli");
    opt.world_sql = absolute(req("--world-sql"), "--world-sql");
    if (values.count("--max-chunk-bytes")) {
        opt.max_chunk_bytes = parse_uint64_field(values["--max-chunk-bytes"],
                                                 "--max-chunk-bytes");
        if (opt.max_chunk_bytes < 1024 ||
            opt.max_chunk_bytes > 512ULL * 1024ULL * 1024ULL)
            fail("INVALID_ARGUMENT", "--max-chunk-bytes");
    }
    if (values.count("--chunk-timeout"))
        opt.chunk_timeout_sec = parse_port(values["--chunk-timeout"],
                                           "--chunk-timeout");
    std::vector<std::string> allowed = {
        "--config-dir", "--db-data-dir", "--run-dir", "--tmp-dir",
        "--log-dir", "--socket", "--native-lib-dir", "--mariadbd",
        "--mariadb-cli", "--world-sql", "--max-chunk-bytes", "--chunk-timeout"
    };
    for (const auto& kv : values) {
        if (std::find(allowed.begin(), allowed.end(), kv.first) == allowed.end())
            fail("INVALID_ARGUMENT", kv.first);
    }
    if (opt.socket.string().size() >= 107)
        fail("SOCKET_PATH_TOO_LONG");
    if (opt.socket.parent_path() != opt.run_dir)
        fail("INVALID_ARGUMENT", "--socket");
    return opt;
}

static std::string world_file_sha256(const fs::path& path, uint64_t* size_out = nullptr)
{
    struct stat st {};
    if (!path_exists(path, &st) || S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) ||
        st.st_uid != ::geteuid())
        fail("WORLD_SQL_UNSAFE");
    if (st.st_size <= 0 || static_cast<uint64_t>(st.st_size) > 4ULL * 1024ULL * 1024ULL * 1024ULL)
        fail("WORLD_SQL_INVALID");
    if ((st.st_mode & 022) != 0)
        fail("WORLD_SQL_UNSAFE");
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0)
        fail("WORLD_SQL_UNSAFE");
    companion_game_data::Sha256 hash;
    std::vector<uint8_t> buffer(1024 * 1024);
    uint64_t total = 0;
    for (;;) {
        ssize_t n = read(fd, buffer.data(), buffer.size());
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0) {
            close(fd);
            fail("WORLD_SQL_UNSAFE");
        }
        if (n == 0)
            break;
        hash.update(buffer.data(), static_cast<size_t>(n));
        total += static_cast<uint64_t>(n);
    }
    close(fd);
    if (total != static_cast<uint64_t>(st.st_size))
        fail("WORLD_SQL_UNSAFE");
    if (size_out)
        *size_out = total;
    return hash.final_hex();
}

static WorldSqlPlan plan_world_sql(const fs::path& path, uint64_t max_chunk_bytes)
{
    struct stat st {};
    if (!path_exists(path, &st) || S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) ||
        st.st_size <= 0)
        fail("WORLD_SQL_INVALID");
    WorldSqlPlan plan;
    plan.size = static_cast<uint64_t>(st.st_size);
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0)
        fail("WORLD_SQL_UNSAFE");
    std::vector<uint64_t> bounds;
    uint64_t pos = 0;
    uint64_t line_start = 0;
    uint64_t first_drop = UINT64_MAX;
    uint64_t first_table_stmt = UINT64_MAX;
    std::string line;
    std::vector<char> buffer(1024 * 1024);
    for (;;) {
        ssize_t n = read(fd, buffer.data(), buffer.size());
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0) {
            close(fd);
            fail("WORLD_SQL_UNSAFE");
        }
        if (n == 0)
            break;
        for (ssize_t i = 0; i < n; ++i) {
            char c = buffer[static_cast<size_t>(i)];
            ++pos;
            if (c != '\n') {
                if (line.size() < 128)
                    line.push_back(c);
                continue;
            }
            if (!line.empty() && line.back() == '\r')
                line.pop_back();
            if (line == "UNLOCK TABLES;")
                bounds.push_back(pos);
            if (first_drop == UINT64_MAX && line.rfind("DROP TABLE ", 0) == 0)
                first_drop = line_start;
            if (line.rfind("CREATE TABLE ", 0) == 0 ||
                line.rfind("CREATE TABLE IF NOT EXISTS ", 0) == 0) {
                if (first_table_stmt == UINT64_MAX)
                    first_table_stmt = line_start;
                ++plan.expected_tables;
            }
            if (line.rfind("DROP TABLE ", 0) == 0 &&
                first_table_stmt == UINT64_MAX)
                first_table_stmt = line_start;
            line.clear();
            line_start = pos;
        }
    }
    close(fd);
    if (plan.expected_tables == 0)
        fail("WORLD_SQL_INVALID");
    plan.prefix_len = first_table_stmt == UINT64_MAX ? 0 : first_table_stmt;
    (void)first_drop;
    if (plan.size <= max_chunk_bytes) {
        plan.chunks.push_back(WorldSqlChunk{0, plan.size});
        return plan;
    }
    std::vector<uint64_t> usable;
    for (uint64_t b : bounds) {
        if (b > 0 && b < plan.size && (usable.empty() || b > usable.back()))
            usable.push_back(b);
    }
    if (usable.empty())
        fail("WORLD_SQL_UNSUPPORTED");
    uint64_t start = 0;
    while (start < plan.size) {
        uint64_t next = 0;
        for (uint64_t b : usable) {
            if (b <= start)
                continue;
            if (b - start > max_chunk_bytes)
                break;
            next = b;
        }
        if (next == 0) {
            for (uint64_t b : usable) {
                if (b > start) {
                    next = b;
                    break;
                }
            }
        }
        if (next == 0 || next >= plan.size)
            next = plan.size;
        plan.chunks.push_back(WorldSqlChunk{start, next - start});
        start = next;
        if (plan.chunks.size() > 1024)
            fail("WORLD_SQL_UNSUPPORTED");
    }
    return plan;
}

static ProcResult run_sql_range(const std::vector<std::string>& args,
                                const fs::path& input_file,
                                uint64_t prefix_len,
                                uint64_t offset, uint64_t length,
                                const fs::path& log_file,
                                int timeout_sec, WorldProgress& progress)
{
    struct stat st {};
    if (!path_exists(input_file, &st) || S_ISLNK(st.st_mode) ||
        !S_ISREG(st.st_mode))
        fail("WORLD_SQL_UNSAFE");
    uint64_t file_size = static_cast<uint64_t>(st.st_size);
    if (offset > file_size || length == 0 || length > file_size - offset ||
        prefix_len > file_size)
        fail("WORLD_SQL_INVALID");
    int in_fd = open(input_file.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (in_fd < 0)
        fail("OPEN_FAILED", input_file.string());
    int log_fd = open(log_file.c_str(),
                      O_CREAT | O_WRONLY | O_APPEND | O_CLOEXEC | O_NOFOLLOW,
                      0600);
    if (log_fd < 0) {
        close(in_fd);
        fail("LOG_OPEN_FAILED", log_file.string());
    }
    int pipe_fds[2];
    if (pipe(pipe_fds) != 0) {
        close(in_fd);
        close(log_fd);
        fail("PIPE_FAILED");
    }
    set_cloexec(pipe_fds[0]);
    set_cloexec(pipe_fds[1]);
    pid_t parent = getpid();
    pid_t pid = fork();
    if (pid < 0) {
        close(in_fd);
        close(log_fd);
        close(pipe_fds[0]);
        close(pipe_fds[1]);
        fail("FORK_FAILED");
    }
    if (pid == 0) {
        close(in_fd);
        close(pipe_fds[1]);
        if (dup2(pipe_fds[0], STDIN_FILENO) < 0 ||
            dup2(log_fd, STDOUT_FILENO) < 0 ||
            dup2(log_fd, STDERR_FILENO) < 0)
            _exit(126);
        child_prepare(parent);
        exec_argv(args);
    }
    close(log_fd);
    close(pipe_fds[0]);
    int pipe_w = pipe_fds[1];
    int flags = fcntl(pipe_w, F_GETFL, 0);
    if (flags < 0 || fcntl(pipe_w, F_SETFL, flags | O_NONBLOCK) != 0) {
        close(pipe_w);
        close(in_fd);
        kill(pid, SIGTERM);
        bool ignored = false;
        wait_child(pid, 3, ignored);
        fail("PIPE_FAILED");
    }
    struct Segment { uint64_t offset; uint64_t length; bool counted; };
    std::vector<Segment> segments;
    if (prefix_len > 0 && offset != 0)
        segments.push_back(Segment{0, prefix_len, false});
    segments.push_back(Segment{offset, length, true});
    auto deadline = std::chrono::steady_clock::now() +
                    std::chrono::seconds(timeout_sec);
    ProcResult result;
    bool reaped = false;
    bool timed_out = false;
    int status = 0;
    std::vector<uint8_t> buffer(64 * 1024);
    for (const Segment& seg : segments) {
        if (reaped || timed_out)
            break;
        if (lseek(in_fd, static_cast<off_t>(seg.offset), SEEK_SET) < 0) {
            close(pipe_w);
            close(in_fd);
            kill(pid, SIGTERM);
            bool ignored = false;
            wait_child(pid, 3, ignored);
            fail("WORLD_SQL_UNSAFE");
        }
        uint64_t remaining = seg.length;
        while (remaining > 0 && !reaped && !timed_out) {
            if (std::chrono::steady_clock::now() >= deadline) {
                timed_out = true;
                break;
            }
            pid_t rc = waitpid(pid, &status, WNOHANG);
            if (rc == pid) {
                reaped = true;
                break;
            }
            if (rc < 0 && errno != EINTR) {
                close(pipe_w);
                close(in_fd);
                kill(pid, SIGTERM);
                bool ignored = false;
                wait_child(pid, 3, ignored);
                fail("WAIT_FAILED");
            }
            size_t want = static_cast<size_t>(std::min<uint64_t>(remaining,
                                                                 buffer.size()));
            ssize_t n = read(in_fd, buffer.data(), want);
            if (n < 0 && errno == EINTR)
                continue;
            if (n <= 0) {
                close(pipe_w);
                close(in_fd);
                kill(pid, SIGTERM);
                bool ignored = false;
                wait_child(pid, 3, ignored);
                fail("WORLD_SQL_UNSAFE");
            }
            remaining -= static_cast<uint64_t>(n);
            size_t written = 0;
            while (written < static_cast<size_t>(n) && !reaped && !timed_out) {
                if (std::chrono::steady_clock::now() >= deadline) {
                    timed_out = true;
                    break;
                }
                pid_t wr = waitpid(pid, &status, WNOHANG);
                if (wr == pid) {
                    reaped = true;
                    break;
                }
                if (wr < 0 && errno != EINTR) {
                    close(pipe_w);
                    close(in_fd);
                    kill(pid, SIGTERM);
                    bool ignored = false;
                    wait_child(pid, 3, ignored);
                    fail("WAIT_FAILED");
                }
                ssize_t w = write(pipe_w, buffer.data() + written,
                                  static_cast<size_t>(n) - written);
                if (w > 0) {
                    written += static_cast<size_t>(w);
                    continue;
                }
                if (w < 0 && errno == EINTR)
                    continue;
                if (w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                    pollfd pfd{pipe_w, POLLOUT, 0};
                    int pr = poll(&pfd, 1, 150);
                    if (pr < 0 && errno != EINTR) {
                        close(pipe_w);
                        close(in_fd);
                        kill(pid, SIGTERM);
                        bool ignored = false;
                        wait_child(pid, 3, ignored);
                        fail("PIPE_FAILED");
                    }
                    continue;
                }
                if (w < 0 && errno == EPIPE) {
                    pid_t er;
                    do {
                        er = waitpid(pid, &status, 0);
                    } while (er < 0 && errno == EINTR);
                    reaped = er == pid;
                    break;
                }
                close(pipe_w);
                close(in_fd);
                kill(pid, SIGTERM);
                bool ignored = false;
                wait_child(pid, 3, ignored);
                fail("PIPE_FAILED");
            }
            if (seg.counted)
                progress.sent(written);
        }
    }
    close(pipe_w);
    close(in_fd);
    if (timed_out) {
        bool ignored = false;
        status = wait_child(pid, 0, ignored);
        result.timed_out = true;
        reaped = true;
    } else if (reaped) {
        result.timed_out = false;
    } else {
        auto remaining_duration = deadline - std::chrono::steady_clock::now();
        int remaining_sec = static_cast<int>(
            std::chrono::duration_cast<std::chrono::seconds>(remaining_duration).count());
        if (remaining_duration > std::chrono::seconds(0) && remaining_sec < 1)
            remaining_sec = 1;
        bool wait_timed_out = false;
        if (remaining_sec <= 0) {
            status = wait_child(pid, 0, wait_timed_out);
        } else {
            status = wait_child(pid, remaining_sec, wait_timed_out);
        }
        result.timed_out = wait_timed_out;
        reaped = true;
    }
    (void)reaped;
    if (WIFEXITED(status))
        result.exit_code = WEXITSTATUS(status);
    if (WIFSIGNALED(status))
        result.term_signal = WTERMSIG(status);
    return result;
}

static void check_private_existing_dir(const fs::path& path,
                                       const char* permission_code)
{
    struct stat st {};
    if (lstat(path.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
        !S_ISDIR(st.st_mode) || st.st_uid != ::geteuid() ||
        (st.st_mode & 077) != 0)
        fail(permission_code);
}

static void ensure_world_state_dir(const fs::path& state_dir)
{
    struct stat st {};
    if (lstat(state_dir.c_str(), &st) == 0) {
        if (S_ISLNK(st.st_mode) || !S_ISDIR(st.st_mode) ||
            st.st_uid != ::geteuid() || (st.st_mode & 077) != 0)
            fail("WORLD_IMPORT_STATE_INVALID");
        return;
    }
    if (errno != ENOENT)
        fail("WORLD_IMPORT_STATE_INVALID");
    if (mkdir(state_dir.c_str(), 0700) != 0)
        fail("WORLD_IMPORT_STATE_INVALID");
}

static std::string render_world_state(const WorldImportState& state)
{
    std::string out;
    out += "format=loa-world-import/v1\n";
    out += "state=" + std::string(state.complete ? "complete" : "in_progress") + "\n";
    out += "sql_sha256=" + state.digest + "\n";
    out += "sql_size=" + std::to_string(state.size) + "\n";
    out += "prefix_len=" + std::to_string(state.prefix_len) + "\n";
    out += "expected_tables=" + std::to_string(state.expected_tables) + "\n";
    out += "chunks=" + std::to_string(state.chunks.size()) + "\n";
    for (size_t i = 0; i < state.chunks.size(); ++i) {
        out += "chunk_" + std::to_string(i) + "=" +
               std::to_string(state.chunks[i].offset) + ":" +
               std::to_string(state.chunks[i].length) + "\n";
    }
    return out;
}

static WorldImportState load_world_state(const fs::path& state_file)
{
    WorldImportState state;
    struct stat st {};
    if (!path_exists(state_file, &st)) {
        state.exists = false;
        return state;
    }
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) ||
        st.st_uid != ::geteuid() || (st.st_mode & 077) != 0)
        fail("WORLD_IMPORT_STATE_INVALID");
    state.exists = true;
    std::string text = read_text_file(state_file, 64 * 1024);
    std::map<std::string, std::string> values;
    std::map<size_t, std::string> chunk_values;
    std::stringstream ss(text);
    std::string line;
    while (std::getline(ss, line)) {
        if (!line.empty() && line.back() == '\r')
            line.pop_back();
        if (line.empty())
            continue;
        size_t eq = line.find('=');
        if (eq == std::string::npos)
            fail("WORLD_IMPORT_STATE_INVALID");
        std::string key = line.substr(0, eq);
        std::string value = line.substr(eq + 1);
        if (key.rfind("chunk_", 0) == 0) {
            size_t idx = static_cast<size_t>(parse_uint64_field(
                key.substr(6), "chunk index"));
            if (chunk_values.count(idx))
                fail("WORLD_IMPORT_STATE_INVALID");
            chunk_values[idx] = value;
        } else {
            if (values.count(key))
                fail("WORLD_IMPORT_STATE_INVALID");
            values[key] = value;
        }
    }
    if (values["format"] != "loa-world-import/v1")
        fail("WORLD_IMPORT_STATE_INVALID");
    if (values["state"] == "complete")
        state.complete = true;
    else if (values["state"] != "in_progress")
        fail("WORLD_IMPORT_STATE_INVALID");
    state.digest = values["sql_sha256"];
    if (state.digest.size() != 64 ||
        !std::all_of(state.digest.begin(), state.digest.end(),
                     [](unsigned char c) {
                         return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
                     }))
        fail("WORLD_IMPORT_STATE_INVALID");
    state.size = parse_uint64_field(values["sql_size"], "sql_size");
    state.prefix_len = parse_uint64_field(values["prefix_len"], "prefix_len");
    state.expected_tables = parse_uint64_field(values["expected_tables"],
                                               "expected_tables");
    uint64_t chunks = parse_uint64_field(values["chunks"], "chunks");
    if (chunks == 0 || chunks > 1024 || chunk_values.size() != chunks)
        fail("WORLD_IMPORT_STATE_INVALID");
    uint64_t expected_offset = 0;
    for (size_t i = 0; i < chunks; ++i) {
        auto it = chunk_values.find(i);
        if (it == chunk_values.end())
            fail("WORLD_IMPORT_STATE_INVALID");
        size_t colon = it->second.find(':');
        if (colon == std::string::npos ||
            it->second.find(':', colon + 1) != std::string::npos)
            fail("WORLD_IMPORT_STATE_INVALID");
        uint64_t offset = parse_uint64_field(it->second.substr(0, colon),
                                             "chunk offset");
        uint64_t length = parse_uint64_field(it->second.substr(colon + 1),
                                             "chunk length");
        if (offset != expected_offset || length == 0 ||
            length > state.size - std::min(state.size, offset))
            fail("WORLD_IMPORT_STATE_INVALID");
        expected_offset = offset + length;
        state.chunks.push_back(WorldSqlChunk{offset, length});
    }
    if (expected_offset != state.size)
        fail("WORLD_IMPORT_STATE_INVALID");
    return state;
}

static void ensure_state_matches_plan(const WorldImportState& state,
                                      const WorldSqlPlan& plan,
                                      const std::string& digest)
{
    if (state.digest != digest || state.size != plan.size)
        fail("WORLD_SQL_CHANGED");
    if (state.prefix_len != plan.prefix_len ||
        state.expected_tables != plan.expected_tables ||
        state.chunks.size() != plan.chunks.size())
        fail("WORLD_IMPORT_STATE_INVALID");
    for (size_t i = 0; i < plan.chunks.size(); ++i) {
        if (state.chunks[i].offset != plan.chunks[i].offset ||
            state.chunks[i].length != plan.chunks[i].length)
            fail("WORLD_IMPORT_STATE_INVALID");
    }
}

static fs::path world_chunk_checkpoint(const fs::path& state_dir, size_t index)
{
    return state_dir / ("chunk_" + std::to_string(index) + ".done");
}

static bool world_chunk_is_done(const fs::path& state_dir, size_t index,
                                const std::string& digest)
{
    fs::path path = world_chunk_checkpoint(state_dir, index);
    struct stat st {};
    if (!path_exists(path, &st))
        return false;
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) ||
        st.st_uid != ::geteuid() || (st.st_mode & 077) != 0)
        fail("WORLD_IMPORT_STATE_INVALID");
    if (trim(read_text_file(path, 256)) != digest)
        fail("WORLD_IMPORT_STATE_INVALID");
    return true;
}

static void clear_world_import_state(const fs::path& state_dir)
{
    struct stat st {};
    if (!path_exists(state_dir, &st))
        return;
    if (S_ISLNK(st.st_mode) || !S_ISDIR(st.st_mode) ||
        st.st_uid != ::geteuid())
        fail("WORLD_IMPORT_ROLLBACK_FAILED");
    std::error_code ec;
    fs::directory_iterator it(state_dir, ec);
    if (ec)
        fail("WORLD_IMPORT_ROLLBACK_FAILED");
    std::vector<fs::path> entries;
    for (const auto& entry : it) {
        struct stat est {};
        if (lstat(entry.path().c_str(), &est) != 0)
            fail("WORLD_IMPORT_ROLLBACK_FAILED");
        if (S_ISLNK(est.st_mode) || !S_ISREG(est.st_mode))
            fail("WORLD_IMPORT_ROLLBACK_FAILED");
        entries.push_back(entry.path());
    }
    for (const auto& p : entries)
        unlink(p.c_str());
    rmdir(state_dir.c_str());
}

static void forget_finished_chunks(const fs::path& state_dir)
{
    std::error_code ec;
    fs::directory_iterator it(state_dir, ec);
    if (ec)
        fail("WORLD_IMPORT_ROLLBACK_FAILED");
    std::vector<fs::path> chunks;
    for (const auto& entry : it) {
        if (entry.path().filename().string().rfind("chunk_", 0) == 0)
            chunks.push_back(entry.path());
    }
    for (const auto& p : chunks) {
        if (unlink(p.c_str()) != 0)
            fail("WORLD_IMPORT_ROLLBACK_FAILED");
    }
    fsync_dir(state_dir);
}

static void drop_world_database_tables(const WorldImportOptions& opt,
                                       const DbCredentials& creds)
{
    ProcResult listed = query_client(
        opt.mariadb_cli, opt.run_dir, opt.socket, creds.user, creds.password,
        "SELECT TABLE_NAME, TABLE_TYPE FROM information_schema.TABLES "
        "WHERE TABLE_SCHEMA='world';\n", 30);
    if (listed.timed_out || listed.exit_code != 0)
        fail("WORLD_IMPORT_ROLLBACK_FAILED");
    std::string sql = "USE world;\nSET FOREIGN_KEY_CHECKS=0;\n";
    std::stringstream lines(listed.out);
    std::string line;
    size_t count = 0;
    while (std::getline(lines, line)) {
        if (!line.empty() && line.back() == '\r')
            line.pop_back();
        if (line.empty())
            continue;
        size_t tab = line.find('\t');
        if (tab == std::string::npos)
            fail("WORLD_IMPORT_ROLLBACK_FAILED");
        std::string name = line.substr(0, tab);
        std::string type = line.substr(tab + 1);
        if (name.empty() || name.size() > 64 ||
            !std::all_of(name.begin(), name.end(), [](unsigned char c) {
                return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                       (c >= '0' && c <= '9') || c == '_' || c == '$';
            }))
            fail("WORLD_IMPORT_ROLLBACK_FAILED");
        std::string escaped = name;
        if (type == "VIEW")
            sql += "DROP VIEW IF EXISTS `" + escaped + "`;\n";
        else if (type == "BASE TABLE")
            sql += "DROP TABLE IF EXISTS `" + escaped + "`;\n";
        else
            fail("WORLD_IMPORT_ROLLBACK_FAILED");
        ++count;
    }
    if (sql.size() > 60 * 1024)
        fail("WORLD_IMPORT_ROLLBACK_FAILED");
    sql += "SET FOREIGN_KEY_CHECKS=1;\n";
    if (count > 0) {
        ProcResult dropped = query_client(
            opt.mariadb_cli, opt.run_dir, opt.socket, creds.user,
            creds.password, sql, 120);
        if (dropped.timed_out || dropped.exit_code != 0)
            fail("WORLD_IMPORT_ROLLBACK_FAILED");
    }
}

// The engine is stopped between parts, often before it has counted the rows of
// the last tables. It then takes them for empty and can choose query plans that
// need minutes. Only speed depends on this, so a failure is not an error.
static void count_world_rows(const WorldImportOptions& opt,
                             const DbCredentials& creds)
{
    (void)query_client(
        opt.mariadb_cli, opt.run_dir, opt.socket, creds.user, creds.password,
        "SET SESSION group_concat_max_len=1000000;\n"
        "SET @tables=(SELECT GROUP_CONCAT('`world`.`',"
        "REPLACE(TABLE_NAME,'`','``'),'`') FROM information_schema.TABLES "
        "WHERE TABLE_SCHEMA='world' AND TABLE_TYPE='BASE TABLE');\n"
        "EXECUTE IMMEDIATE CONCAT('ANALYZE NO_WRITE_TO_BINLOG TABLE ',"
        "@tables);\n", 300);
}

static void run_world_import(const WorldImportOptions& opt)
{
    ensure_dir(opt.config_dir, false);
    ensure_dir(opt.db_data_dir, false);
    ensure_dir(opt.run_dir, false);
    ensure_dir(opt.tmp_dir, false);
    ensure_dir(opt.log_dir, false);
    check_private_existing_dir(opt.config_dir, "CONFIG_DIR_PERMISSIONS");
    check_private_existing_dir(opt.db_data_dir, "DATA_DIR_PERMISSIONS");
    check_private_existing_dir(opt.run_dir, "RUN_DIR_PERMISSIONS");
    check_private_existing_dir(opt.log_dir, "LOG_DIR_PERMISSIONS");
    struct stat marker_st {};
    fs::path marker = opt.db_data_dir / ".loa-init-complete";
    if (!path_exists(marker, &marker_st) || S_ISLNK(marker_st.st_mode) ||
        !S_ISREG(marker_st.st_mode))
        fail("DB_NOT_INITIALIZED");
    if (read_text_file(marker, 4096).find("format=loa-db-init/v1") ==
        std::string::npos)
        fail("DB_NOT_INITIALIZED");
    fs::path mariadb_cnf = opt.config_dir / "mariadb.cnf";
    struct stat cnf_st {};
    if (!path_exists(mariadb_cnf, &cnf_st) || S_ISLNK(cnf_st.st_mode) ||
        !S_ISREG(cnf_st.st_mode))
        fail("MARIADB_CONFIG_UNSAFE");
    static_cast<void>(read_text_file(mariadb_cnf, 64 * 1024));
    DbCredentials creds = load_account_credentials(opt.config_dir);
    if (!path_exists(opt.mariadbd) || access(opt.mariadbd.c_str(), X_OK) != 0)
        fail("MISSING_EXECUTABLE", opt.mariadbd.string());
    if (!path_exists(opt.mariadb_cli) || access(opt.mariadb_cli.c_str(), X_OK) != 0)
        fail("MISSING_EXECUTABLE", opt.mariadb_cli.string());
    remove_stale_run_temps(opt.run_dir);
    struct stat sql_st {};
    if (!path_exists(opt.world_sql, &sql_st) || S_ISLNK(sql_st.st_mode) ||
        !S_ISREG(sql_st.st_mode) || sql_st.st_uid != ::geteuid())
        fail("WORLD_SQL_UNSAFE");
    if (sql_st.st_size <= 0)
        fail("WORLD_SQL_INVALID");
    if ((sql_st.st_mode & 022) != 0)
        fail("WORLD_SQL_UNSAFE");

    fs::path lock_path = opt.run_dir / ".db-init.lock";
    struct stat lock_st {};
    if (path_exists(lock_path, &lock_st)) {
        if (S_ISLNK(lock_st.st_mode) || !S_ISREG(lock_st.st_mode))
            fail("UNSAFE_PATH", lock_path.string());
    }
    int lock_fd = open(lock_path.c_str(),
                       O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (lock_fd < 0)
        fail("LOCK_FAILED");
    if (flock(lock_fd, LOCK_EX | LOCK_NB) != 0) {
        close(lock_fd);
        if (errno == EWOULDBLOCK || errno == EAGAIN)
            fail("WORLD_IMPORT_LOCKED");
        fail("LOCK_FAILED");
    }
    loa_db_lease::Guard db_lease;
    try {
        acquire_db_launch_lease(opt.run_dir, opt.socket, opt.mariadbd,
                                opt.native_lib_dir, db_lease);
    } catch (...) {
        close_fd(lock_fd);
        throw;
    }

    uint64_t sql_size = 0;
    std::string sql_digest = world_file_sha256(opt.world_sql, &sql_size);
    WorldSqlPlan plan = plan_world_sql(opt.world_sql, opt.max_chunk_bytes);
    if (plan.size != sql_size)
        fail("WORLD_SQL_UNSAFE");
    WorldProgress progress(opt.progress, plan.chunks.size(), plan.size);
    fs::path state_dir = opt.db_data_dir / ".loa-world-import";
    fs::path state_file = state_dir / "state";
    WorldImportState state = load_world_state(state_file);
    bool discard = opt.discard_unfinished && state.exists && !state.complete;
    if (state.exists) {
        if (!discard)
            ensure_state_matches_plan(state, plan, sql_digest);
        ensure_world_state_dir(state_dir);
    }

    pid_t server_pid = -1;
    auto stop_engine = [&]() {
        if (server_pid <= 0)
            return;
        bool graceful = false;
        stop_child(server_pid, graceful);
        server_pid = -1;
        if (!graceful)
            fail("SERVER_STOP_FAILED");
    };
    auto start_engine = [&]() {
        fs::path server_log = opt.log_dir / "mariadb-world-import.log";
        int log_fd = open(server_log.c_str(),
                          O_CREAT | O_WRONLY | O_APPEND | O_CLOEXEC | O_NOFOLLOW,
                          0600);
        if (log_fd < 0)
            fail("LOG_OPEN_FAILED", server_log.string());
        pid_t parent = getpid();
        server_pid = fork();
        if (server_pid < 0) {
            close(log_fd);
            fail("FORK_FAILED");
        }
        if (server_pid == 0) {
            if (dup2(log_fd, STDOUT_FILENO) < 0 ||
                dup2(log_fd, STDERR_FILENO) < 0 ||
                dup2(log_fd, STDIN_FILENO) < 0)
                _exit(126);
            child_prepare(parent);
            if (db_lease.fd >= 0 && fcntl(db_lease.fd, F_SETFD, 0) != 0)
                _exit(126);
            std::vector<std::string> args = {
                opt.mariadbd.string(), "--defaults-file=" + mariadb_cnf.string()
            };
            exec_argv(args);
        }
        close(log_fd);
        auto deadline = std::chrono::steady_clock::now() +
                        std::chrono::seconds(30);
        bool ready = false;
        while (std::chrono::steady_clock::now() < deadline) {
            int child_status = 0;
            if (!process_running(server_pid, child_status))
                fail("SERVER_EXITED_EARLY");
            ProcResult probe = query_client(opt.mariadb_cli, opt.run_dir,
                                            opt.socket, creds.user,
                                            creds.password, "SELECT 1;\n", 5);
            if (!probe.timed_out && probe.exit_code == 0 &&
                trim(probe.out) == "1") {
                ready = true;
                break;
            }
            std::this_thread::sleep_for(
                std::chrono::milliseconds(250));
        }
        if (!ready)
            fail("SERVER_NOT_READY");
    };
    // An unfinished import began in an empty world database, so all its tables
    // are its own. The finished parts are forgotten first: if this stops
    // halfway, the next run starts at the first part and replaces what is left.
    auto drop_unfinished = [&]() {
        forget_finished_chunks(state_dir);
        drop_world_database_tables(opt, creds);
        stop_engine();
        clear_world_import_state(state_dir);
    };
    try {
        start_engine();
        if (discard) {
            drop_unfinished();
            state = WorldImportState();
            std::cout << "COMPANION_DB_WORLD_IMPORT_DISCARDED\n";
            start_engine();
        }
        auto count_tables = [&]() {
            return parse_world_table_count(query_client(
                opt.mariadb_cli, opt.run_dir, opt.socket, creds.user,
                creds.password,
                "SELECT COUNT(*) FROM information_schema.TABLES "
                "WHERE TABLE_SCHEMA='world' AND TABLE_TYPE='BASE TABLE';\n",
                30));
        };
        uint64_t table_count = count_tables();
        if (state.exists) {
            if (state.complete) {
                if (table_count < state.expected_tables)
                    fail("WORLD_IMPORT_COMPLETE_MISMATCH");
                stop_engine();
                std::cout << "COMPANION_DB_WORLD_IMPORT_OK already=yes tables="
                          << table_count << "\n";
                return;
            }
            size_t resume = 0;
            while (resume < plan.chunks.size() &&
                   world_chunk_is_done(state_dir, resume, sql_digest))
                ++resume;
            if (resume < plan.chunks.size()) {
                for (size_t i = resume + 1; i < plan.chunks.size(); ++i) {
                    if (path_exists(world_chunk_checkpoint(state_dir, i)))
                        fail("WORLD_IMPORT_STATE_INVALID");
                }
            }
            if (resume > 0 && table_count == 0) {
                clear_world_import_state(state_dir);
                ensure_world_state_dir(state_dir);
                state.complete = false;
                write_atomic_file(state_file, render_world_state(state), 0600);
                resume = 0;
            } else if (resume == 0 && table_count > 0) {
                // A previous run stopped during the first chunk; rerunning it
                // uses the dump's DROP TABLE IF EXISTS statements.
            }
            if (resume > 0) {
                std::cout << "COMPANION_DB_WORLD_IMPORT_RESUME done=" << resume
                          << " total=" << plan.chunks.size() << "\n";
            }
            progress.start(resume, resume < plan.chunks.size() ?
                           plan.chunks[resume].offset : plan.size);
            for (size_t ci = resume; ci < plan.chunks.size(); ++ci) {
                if (!world_chunk_is_done(state_dir, ci, sql_digest)) {
                    fs::path cnf = make_client_cnf(opt.run_dir, creds.user,
                                                   creds.password, opt.socket);
                    ProcResult imported;
                    try {
                        std::vector<std::string> args = {
                            opt.mariadb_cli.string(),
                            "--defaults-file=" + cnf.string(),
                            "--database=world", "-N", "-B"
                        };
                        const WorldSqlChunk& ch = plan.chunks[ci];
                        uint64_t prefix = ci == 0 ? 0 : plan.prefix_len;
                        imported = run_sql_range(
                            args, opt.world_sql, prefix, ch.offset, ch.length,
                            opt.log_dir / "world-import-sql.log",
                            opt.chunk_timeout_sec, progress);
                    } catch (...) {
                        unlink(cnf.c_str());
                        throw;
                    }
                    unlink(cnf.c_str());
                    if (imported.timed_out || imported.exit_code != 0 ||
                        imported.term_signal != 0) {
                        try {
                            stop_engine();
                            start_engine();
                            drop_unfinished();
                        } catch (...) {
                            throw Failure{
                                "WORLD_IMPORT_ROLLBACK_FAILED",
                                "chunk=" + std::to_string(ci)};
                        }
                        fail("WORLD_SQL_IMPORT_FAILED", "chunk=" +
                             std::to_string(ci));
                    }
                    stop_engine();
                    write_atomic_file(world_chunk_checkpoint(state_dir, ci),
                                      sql_digest + "\n", 0600);
                    progress.part_done();
                    start_engine();
                }
            }
            table_count = count_tables();
            if (table_count != plan.expected_tables)
                fail("WORLD_IMPORT_INCOMPLETE");
            stop_engine();
            state.complete = true;
            write_atomic_file(state_file, render_world_state(state), 0600);
            std::cout << "COMPANION_DB_WORLD_IMPORT_OK tables=" << table_count
                      << "\n";
            return;
        }
        if (table_count != 0)
            fail("WORLD_ALREADY_POPULATED");
        struct stat state_dir_st {};
        if (path_exists(state_dir, &state_dir_st))
            clear_world_import_state(state_dir);
        ensure_world_state_dir(state_dir);
        WorldImportState fresh;
        fresh.exists = true;
        fresh.complete = false;
        fresh.digest = sql_digest;
        fresh.size = plan.size;
        fresh.prefix_len = plan.prefix_len;
        fresh.expected_tables = plan.expected_tables;
        fresh.chunks = plan.chunks;
        write_atomic_file(state_file, render_world_state(fresh), 0600);
        state = fresh;
        progress.start(0, 0);
        for (size_t ci = 0; ci < plan.chunks.size(); ++ci) {
            fs::path cnf = make_client_cnf(opt.run_dir, creds.user,
                                           creds.password, opt.socket);
            ProcResult imported;
            try {
                std::vector<std::string> args = {
                    opt.mariadb_cli.string(),
                    "--defaults-file=" + cnf.string(),
                    "--database=world", "-N", "-B"
                };
                const WorldSqlChunk& ch = plan.chunks[ci];
                uint64_t prefix = ci == 0 ? 0 : plan.prefix_len;
                imported = run_sql_range(
                    args, opt.world_sql, prefix, ch.offset, ch.length,
                    opt.log_dir / "world-import-sql.log",
                    opt.chunk_timeout_sec, progress);
            } catch (...) {
                unlink(cnf.c_str());
                throw;
            }
            unlink(cnf.c_str());
            if (imported.timed_out || imported.exit_code != 0 ||
                imported.term_signal != 0) {
                try {
                    stop_engine();
                    start_engine();
                    drop_unfinished();
                } catch (...) {
                    throw Failure{"WORLD_IMPORT_ROLLBACK_FAILED",
                                  "chunk=" + std::to_string(ci)};
                }
                fail("WORLD_SQL_IMPORT_FAILED", "chunk=" +
                     std::to_string(ci));
            }
            stop_engine();
            write_atomic_file(world_chunk_checkpoint(state_dir, ci),
                              sql_digest + "\n", 0600);
            progress.part_done();
            start_engine();
        }
        table_count = count_tables();
        if (table_count != plan.expected_tables)
            fail("WORLD_IMPORT_INCOMPLETE");
        count_world_rows(opt, creds);
        stop_engine();
        state.complete = true;
        write_atomic_file(state_file, render_world_state(state), 0600);
        std::cout << "COMPANION_DB_WORLD_IMPORT_OK tables=" << table_count
                  << "\n";
    } catch (...) {
        if (server_pid > 0) {
            bool ignored = false;
            try {
                stop_child(server_pid, ignored);
            } catch (...) {
            }
            server_pid = -1;
        }
        throw;
    }
}

struct TransferOptions {
    fs::path config_dir;
    fs::path runtime_dir;
    fs::path run_dir;
    fs::path tmp_dir;
    fs::path log_dir;
    fs::path socket;
    fs::path native_lib_dir;
    fs::path mariadbd;
    fs::path mariadb_cli;
    fs::path incoming_dir;
    int world_port = 0;
};

static TransferOptions parse_transfer_args(int argc, char** argv)
{
    TransferOptions opt;
    const std::map<std::string, fs::path*> paths = {
        {"--config-dir", &opt.config_dir}, {"--runtime-dir", &opt.runtime_dir},
        {"--run-dir", &opt.run_dir}, {"--tmp-dir", &opt.tmp_dir},
        {"--log-dir", &opt.log_dir}, {"--socket", &opt.socket},
        {"--native-lib-dir", &opt.native_lib_dir}, {"--mariadbd", &opt.mariadbd},
        {"--mariadb-cli", &opt.mariadb_cli}, {"--incoming-dir", &opt.incoming_dir}
    };
    for (int i = 2; i < argc; i += 2) {
        std::string key = argv[i];
        std::string value = i + 1 < argc ? argv[i + 1] : "";
        auto path = paths.find(key);
        if (value.empty() || (path == paths.end() && key != "--world-port"))
            fail("INVALID_ARGUMENT", key);
        if (path == paths.end()) {
            if (opt.world_port != 0)
                fail("INVALID_ARGUMENT", "duplicate " + key);
            opt.world_port = parse_port(value, "--world-port");
            continue;
        }
        check_plain_value(key, value);
        if (!path->second->empty())
            fail("INVALID_ARGUMENT", "duplicate " + key);
        *path->second = fs::path(value).lexically_normal();
        if (!path->second->is_absolute())
            fail("INVALID_ARGUMENT", key);
    }
    for (const auto& path : paths) {
        if (path.second->empty() && path.first != "--native-lib-dir")
            fail("INVALID_ARGUMENT", path.first);
    }
    if (opt.world_port == 0)
        fail("INVALID_ARGUMENT", "--world-port");
    if (opt.socket.string().size() >= 107)
        fail("SOCKET_PATH_TOO_LONG");
    if (opt.socket.parent_path() != opt.run_dir)
        fail("INVALID_ARGUMENT", "--socket");
    return opt;
}

// The files come from another device. Links would lead out of the directory,
// .isl files name InnoDB files elsewhere, and the server has no triggers.
static void check_transfer_tree(const fs::path& dir, int depth)
{
    std::error_code ec;
    fs::directory_iterator it(dir, ec);
    if (ec || depth > 16)
        fail("TRANSFER_UNSAFE_FILE");
    for (const auto& entry : it) {
        struct stat st {};
        if (lstat(entry.path().c_str(), &st) != 0 || st.st_uid != ::geteuid())
            fail("TRANSFER_UNSAFE_FILE");
        if (S_ISDIR(st.st_mode)) {
            check_transfer_tree(entry.path(), depth + 1);
            continue;
        }
        std::string kind = entry.path().extension().string();
        std::transform(kind.begin(), kind.end(), kind.begin(),
                       [](unsigned char c) { return static_cast<char>(tolower(c)); });
        if (!S_ISREG(st.st_mode) || st.st_nlink != 1 || kind == ".isl" ||
            kind == ".trg" || kind == ".trn")
            fail("TRANSFER_UNSAFE_FILE");
    }
}

static std::set<std::string> output_lines(const ProcResult& result, const char* code)
{
    if (result.timed_out || result.exit_code != 0)
        fail(code);
    std::set<std::string> lines;
    std::stringstream ss(result.out);
    std::string line;
    while (std::getline(ss, line)) {
        if (!line.empty())
            lines.insert(line);
    }
    return lines;
}

static std::set<std::string> shipped_updates(const fs::path& runtime_dir)
{
    std::set<std::string> names;
    for (const char* tree : {"sql/updates", "modules"}) {
        std::error_code ec;
        fs::recursive_directory_iterator it(runtime_dir / tree, ec), end;
        for (; !ec && it != end; it.increment(ec)) {
            if (it->path().extension() == ".sql")
                names.insert(it->path().filename().string());
        }
        if (ec)
            fail("MISSING_ASSET", tree);
    }
    return names;
}

// Prepares a database from another device for this one, in its own directory.
// The live database is neither read nor written. The engine first starts
// without the foreign accounts, plugins and events, replaces all accounts by
// the ones of this installation, and starts again in the normal way to prove
// that this installation can use the result. May be repeated.
static void run_transfer_adopt(const TransferOptions& opt)
{
    check_private_existing_dir(opt.config_dir, "CONFIG_DIR_PERMISSIONS");
    check_private_existing_dir(opt.run_dir, "RUN_DIR_PERMISSIONS");
    check_private_existing_dir(opt.log_dir, "LOG_DIR_PERMISSIONS");
    check_private_existing_dir(opt.incoming_dir, "TRANSFER_MISSING");
    ensure_dir(opt.tmp_dir, false);
    ensure_dir(opt.runtime_dir, false);
    for (const fs::path& path : {opt.mariadbd, opt.mariadb_cli}) {
        if (!path_exists(path) || access(path.c_str(), X_OK) != 0)
            fail("MISSING_EXECUTABLE", path.string());
    }
    DbCredentials creds = load_account_credentials(opt.config_dir);
    fs::path credentials_file = opt.config_dir / "db-credentials";
    std::string root_password =
        parse_credentials_text(read_text_file(credentials_file, 8192))["DB_ROOT_PASSWORD"];
    if (root_password.empty())
        fail("DB_CREDENTIALS_INVALID");
    std::string cnf_text = read_text_file(opt.config_dir / "mariadb.cnf", 64 * 1024);
    size_t datadir = cnf_text.find("\ndatadir=");
    if (datadir == std::string::npos ||
        cnf_text.find("\ndatadir=", datadir + 1) != std::string::npos)
        fail("MARIADB_CONFIG_UNSAFE");
    fs::path data = opt.incoming_dir / "db";
    cnf_text.replace(datadir, cnf_text.find('\n', datadir + 1) - datadir,
                     "\ndatadir=" + data.string());
    std::string accounts_sql = render_template(
        read_text_file(opt.runtime_dir / "templates/post-init.sql.in"),
        {{"DB_USER", creds.user}, {"DB_PASSWORD", creds.password},
         {"DB_ROOT_PASSWORD", root_password}});
    std::set<std::string> known = shipped_updates(opt.runtime_dir);

    int lock_fd = open((opt.run_dir / ".db-init.lock").c_str(),
                       O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (lock_fd < 0)
        fail("LOCK_FAILED");
    loa_db_lease::Guard lock;
    lock.fd = lock_fd;
    if (flock(lock_fd, LOCK_EX | LOCK_NB) != 0)
        fail(errno == EWOULDBLOCK ? "TRANSFER_LOCKED" : "LOCK_FAILED");
    loa_db_lease::Guard db_lease;
    acquire_db_launch_lease(opt.run_dir, opt.socket, opt.mariadbd,
                            opt.native_lib_dir, db_lease);
    remove_stale_run_temps(opt.run_dir);

    fs::path ready_file = opt.incoming_dir / "ready";
    if (unlink(ready_file.c_str()) != 0 && errno != ENOENT)
        fail("REMOVE_FAILED", ready_file.string());
    if (!path_exists(data) || !path_exists(opt.incoming_dir / "source") ||
        read_text_file(opt.incoming_dir / "source", 4096).find(
            "format=loa-transfer-source/v1") == std::string::npos)
        fail("TRANSFER_MISSING");
    ensure_dir(data, false);
    check_transfer_tree(data, 0);
    if (!path_exists(data / ".loa-init-complete") ||
        !path_exists(data / "mariadb_upgrade_info") ||
        read_text_file(data / ".loa-init-complete", 4096).find(
            "format=loa-db-init/v1") == std::string::npos ||
        trim(read_text_file(data / "mariadb_upgrade_info", 256)) !=
            trim(read_text_file(
                opt.runtime_dir / "share/mariadb/mariadb_upgrade_info", 256)))
        fail("TRANSFER_ENGINE_VERSION");
    WorldImportState world = load_world_state(data / ".loa-world-import/state");
    if (world.exists && !world.complete)
        fail("TRANSFER_WORLD_UNFINISHED");

    fs::path cnf = opt.run_dir / ("mariadb-init." + std::to_string(getpid()) + ".cnf");
    pid_t server_pid = -1;
    auto query = [&](const std::string& user, const std::optional<std::string>& password,
                     const std::string& sql, int timeout_sec) {
        return query_client(opt.mariadb_cli, opt.run_dir, opt.socket, user,
                            password, sql, timeout_sec);
    };
    auto start_engine = [&](bool without_accounts) {
        fs::path log = opt.log_dir / "mariadb-transfer.log";
        int log_fd = open(log.c_str(),
                          O_CREAT | O_WRONLY | O_APPEND | O_CLOEXEC | O_NOFOLLOW, 0600);
        if (log_fd < 0)
            fail("LOG_OPEN_FAILED", log.string());
        pid_t parent = getpid();
        server_pid = fork();
        if (server_pid < 0) {
            close(log_fd);
            fail("FORK_FAILED");
        }
        if (server_pid == 0) {
            if (dup2(log_fd, STDOUT_FILENO) < 0 || dup2(log_fd, STDERR_FILENO) < 0 ||
                dup2(log_fd, STDIN_FILENO) < 0)
                _exit(126);
            child_prepare(parent);
            if (fcntl(db_lease.fd, F_SETFD, 0) != 0)
                _exit(126);
            std::vector<std::string> args = {
                opt.mariadbd.string(), "--defaults-file=" + cnf.string()
            };
            if (without_accounts)
                args.push_back("--skip-grant-tables");
            exec_argv(args);
        }
        close(log_fd);
        auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(60);
        while (std::chrono::steady_clock::now() < deadline) {
            int child_status = 0;
            if (!process_running(server_pid, child_status)) {
                server_pid = -1;
                fail("TRANSFER_DATABASE_UNUSABLE");
            }
            ProcResult probe = without_accounts ?
                query("root", std::nullopt, "SELECT 1;\n", 5) :
                query(creds.user, creds.password, "SELECT 1;\n", 5);
            if (!probe.timed_out && probe.exit_code == 0 && trim(probe.out) == "1")
                return;
            std::this_thread::sleep_for(std::chrono::milliseconds(250));
        }
        fail("SERVER_NOT_READY");
    };
    auto stop_engine = [&]() {
        bool graceful = false;
        stop_child(server_pid, graceful);
        server_pid = -1;
        if (!graceful)
            fail("SERVER_STOP_FAILED");
    };
    std::string counts;
    try {
        write_atomic_file(cnf, cnf_text, 0600);
        start_engine(true);
        std::set<std::string> schemas = output_lines(
            query("root", std::nullopt,
                  "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA "
                  "WHERE SCHEMA_NAME NOT IN ('mysql','sys','information_schema',"
                  "'performance_schema') AND SCHEMA_NAME NOT LIKE '#mysql50#.%';\n", 30),
            "TRANSFER_QUERY_FAILED");
        if (schemas != std::set<std::string>{"auth", "characters", "playerbots", "world"})
            fail("TRANSFER_CONTENT_UNEXPECTED", "databases");
        // Nothing that could run by itself or reach outside the database.
        std::set<std::string> extras = output_lines(
            query("root", std::nullopt,
                  "SELECT (SELECT COUNT(*) FROM information_schema.TRIGGERS) + "
                  "(SELECT COUNT(*) FROM mysql.event) + "
                  "(SELECT COUNT(*) FROM mysql.proc WHERE db NOT IN ('mysql','sys')) + "
                  "(SELECT COUNT(*) FROM mysql.plugin) + "
                  "(SELECT COUNT(*) FROM mysql.func) + "
                  "(SELECT COUNT(*) FROM mysql.servers) + "
                  "(SELECT COUNT(*) FROM information_schema.VIEWS WHERE "
                  "TABLE_SCHEMA NOT IN ('mysql','sys') AND SECURITY_TYPE<>'INVOKER') + "
                  "(SELECT COUNT(*) FROM information_schema.TABLES WHERE "
                  "TABLE_SCHEMA IN ('auth','characters','playerbots','world') AND "
                  "TABLE_TYPE<>'VIEW' AND COALESCE(ENGINE,'') NOT IN "
                  "('InnoDB','MyISAM','Aria','MEMORY'));\n", 60),
            "TRANSFER_QUERY_FAILED");
        if (extras != std::set<std::string>{"0"})
            fail("TRANSFER_CONTENT_UNEXPECTED", "objects");
        std::set<std::string> tables = output_lines(
            query("root", std::nullopt,
                  "SELECT CONCAT(TABLE_SCHEMA,'.',TABLE_NAME) FROM "
                  "information_schema.TABLES WHERE TABLE_SCHEMA IN "
                  "('auth','characters','playerbots','world');\n", 30),
            "TRANSFER_QUERY_FAILED");
        if (!tables.count("auth.account") || !tables.count("auth.account_access") ||
            !tables.count("auth.realmlist"))
            fail("TRANSFER_CONTENT_UNEXPECTED", "tables");
        for (const std::string& schema : schemas) {
            if (!tables.count(schema + ".updates"))
                continue;
            for (const std::string& name : output_lines(
                     query("root", std::nullopt, "SELECT name FROM " + schema +
                           ".updates WHERE state='RELEASED';\n", 30),
                     "TRANSFER_QUERY_FAILED")) {
                if (!known.count(name))
                    fail("TRANSFER_NEWER_VERSION", schema);
            }
        }
        ProcResult adapted = query(
            "root", std::nullopt,
            "DELETE FROM mysql.global_priv;\n"
            "INSERT INTO mysql.global_priv (Host,User,Priv) VALUES "
            "('localhost','mariadb.sys','{\"access\":0,"
            "\"plugin\":\"mysql_native_password\",\"authentication_string\":\"\","
            "\"account_locked\":true,\"password_last_changed\":0}');\n"
            "DELETE FROM mysql.db;\n"
            "DELETE FROM mysql.tables_priv WHERE NOT (Host='localhost' AND "
            "User='mariadb.sys' AND Db='mysql' AND Table_name='global_priv');\n"
            "DELETE FROM mysql.columns_priv;\n"
            "DELETE FROM mysql.procs_priv;\n"
            "DELETE FROM mysql.proxies_priv;\n"
            "INSERT INTO mysql.proxies_priv (Host,User,Proxied_host,"
            "Proxied_user,With_grant,Grantor) VALUES "
            "('localhost','root','','',1,'');\n"
            "DELETE FROM mysql.roles_mapping;\n"
            "FLUSH PRIVILEGES;\n"
            "CREATE USER 'root'@'localhost' IDENTIFIED BY '" + root_password + "';\n"
            "GRANT ALL PRIVILEGES ON *.* TO 'root'@'localhost' WITH GRANT OPTION;\n" +
            accounts_sql, 60);
        if (adapted.timed_out || adapted.exit_code != 0)
            fail("TRANSFER_ACCOUNTS_FAILED");
        stop_engine();

        start_engine(false);
        if (query("root", std::nullopt, "SELECT 1;\n", 15).exit_code == 0)
            fail("ROOT_PASSWORDLESS_ALLOWED");
        std::set<std::string> users = output_lines(
            query("root", root_password,
                  "SELECT CONCAT(User,'@',Host) FROM mysql.global_priv;\n", 15),
            "ROOT_QUERY_FAILED");
        if (users != std::set<std::string>{creds.user + "@localhost",
                                           "mariadb.sys@localhost", "root@localhost"})
            fail("TRANSFER_ACCOUNTS_FAILED");
        ensure_realmlist_port_unsigned(opt.mariadb_cli, opt.run_dir, opt.socket,
                                       creds.user, creds.password);
        ProcResult realm = query(
            creds.user, creds.password,
            "UPDATE auth.realmlist SET address='127.0.0.1', "
            "localAddress='127.0.0.1', port=" + std::to_string(opt.world_port) +
            " WHERE id=1;\n"
            "SELECT port, address, localAddress FROM auth.realmlist WHERE id=1;\n", 15);
        if (realm_row_port(realm) != opt.world_port)
            fail("REALMLIST_UPDATE_FAILED");
        // Accounts of people and of the server's own bots are told apart.
        std::string people = "(SELECT id FROM auth.account WHERE "
                             "UPPER(username) NOT LIKE 'RNDBOT%')";
        ProcResult counted = query(
            creds.user, creds.password,
            "SELECT CONCAT('accounts=',(SELECT COUNT(*) FROM auth.account WHERE "
            "UPPER(username) NOT LIKE 'RNDBOT%'),' characters='," +
            std::string(tables.count("characters.characters") ?
                "(SELECT COUNT(*) FROM characters.characters WHERE account IN " +
                people + ")" : "0") +
            ",' bot_accounts=',(SELECT COUNT(*) FROM auth.account WHERE "
            "UPPER(username) LIKE 'RNDBOT%'));\n", 60);
        counts = trim(counted.out);
        if (counted.timed_out || counted.exit_code != 0 || counts.find('\n') !=
                std::string::npos || counts.rfind("accounts=", 0) != 0)
            fail("TRANSFER_QUERY_FAILED");
        stop_engine();
    } catch (...) {
        if (server_pid > 0) {
            bool ignored = false;
            try {
                stop_child(server_pid, ignored);
            } catch (...) {
            }
        }
        unlink(cnf.c_str());
        throw;
    }
    unlink(cnf.c_str());
    std::string ready = "format=loa-transfer-ready/v1\n" + counts +
                        " world_port=" + std::to_string(opt.world_port) +
                        " credentials_sha256=" + world_file_sha256(credentials_file) + "\n";
    std::replace(ready.begin(), ready.end(), ' ', '\n');
    write_atomic_file(ready_file, ready, 0600);
    std::cout << "COMPANION_DB_TRANSFER_OK " << counts << "\n";
}

// One character as a file: see companion_character.hpp for the file itself.
// All of this runs with the server stopped and the database alone.
struct CharacterOptions {
    RealmPortOptions db;
    fs::path game_data_dir;
    fs::path source;
    fs::path output;
    std::string sha256;
    std::string plan;
    std::string name;
    uint32_t account = 0;
    uint32_t guid = 0;
};

static uint32_t parse_character_number(const std::string& text, const char* name)
{
    uint64_t value = parse_uint64_field(text, name);
    if (value == 0 || value > 0xFFFFFFFEULL)
        fail("INVALID_ARGUMENT", name);
    return static_cast<uint32_t>(value);
}

static CharacterOptions parse_character_args(int argc, char** argv)
{
    const std::string command = argv[1];
    CharacterOptions opt;
    std::map<std::string, fs::path*> paths = {
        {"--config-dir", &opt.db.config_dir}, {"--db-data-dir", &opt.db.db_data_dir},
        {"--run-dir", &opt.db.run_dir}, {"--tmp-dir", &opt.db.tmp_dir},
        {"--log-dir", &opt.db.log_dir}, {"--socket", &opt.db.socket},
        {"--native-lib-dir", &opt.db.native_lib_dir},
        {"--mariadbd", &opt.db.mariadbd}, {"--mariadb-cli", &opt.db.mariadb_cli}};
    std::set<std::string> texts;
    if (command == "character-inspect" || command == "character-import") {
        paths["--game-data-dir"] = &opt.game_data_dir;
        paths["--source"] = &opt.source;
    }
    if (command == "character-import")
        texts = {"--sha256", "--plan", "--account", "--name-hex"};
    if (command == "character-export") {
        paths["--output"] = &opt.output;
        texts = {"--account", "--guid"};
    }
    std::set<std::string> seen;
    for (int i = 2; i < argc; i += 2) {
        const std::string key = argv[i];
        const std::string value = i + 1 < argc ? argv[i + 1] : "";
        if (value.empty() || !seen.insert(key).second)
            fail("INVALID_ARGUMENT", key);
        if (auto path = paths.find(key); path != paths.end()) {
            check_plain_value(key, value);
            *path->second = fs::path(value).lexically_normal();
            if (!path->second->is_absolute())
                fail("INVALID_ARGUMENT", key);
        } else if (!texts.count(key)) {
            fail("INVALID_ARGUMENT", key);
        } else if (key == "--account") {
            opt.account = parse_character_number(value, "--account");
        } else if (key == "--guid") {
            opt.guid = parse_character_number(value, "--guid");
        } else if (key == "--sha256" || key == "--plan") {
            if (!companion_game_data::valid_sha256(value))
                fail("INVALID_ARGUMENT", key);
            (key == "--plan" ? opt.plan : opt.sha256) = value;
        } else {
            auto name = loa_character::from_hex(value);
            if (!name || name->size() > 64)
                fail("INVALID_ARGUMENT", key);
            opt.name = *name;
        }
    }
    for (const auto& path : paths)
        if (!seen.count(path.first) && path.first != "--native-lib-dir")
            fail("INVALID_ARGUMENT", path.first);
    for (const std::string& text : texts)
        if (!seen.count(text))
            fail("INVALID_ARGUMENT", text);
    if (opt.db.socket.string().size() >= 107)
        fail("SOCKET_PATH_TOO_LONG");
    if (opt.db.socket.parent_path() != opt.db.run_dir)
        fail("INVALID_ARGUMENT", "--socket");
    return opt;
}

// Statements and answers hold somebody's character. They go through files
// without a name, and an error is told by its number only.
static ProcResult character_sql(const RealmPortOptions& opt,
                                const DbCredentials& creds,
                                const std::string& sql, int timeout_sec)
{
    std::vector<int> fds;
    auto nameless = [&]() {
        fs::path path = opt.run_dir / (".client-out." + std::to_string(getpid()) +
                                       "." + random_hex(4));
        int fd = open(path.c_str(),
                      O_CREAT | O_EXCL | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
        if (fd < 0)
            fail("TEMP_FILE_FAILED");
        unlink(path.c_str());
        fds.push_back(fd);
        return fd;
    };
    auto content = [](int fd) {
        std::string text;
        char buffer[65536];
        for (;;) {
            ssize_t n = pread(fd, buffer, sizeof buffer,
                              static_cast<off_t>(text.size()));
            if (n < 0 && errno == EINTR)
                continue;
            if (n < 0 || text.size() > 512U * 1024U * 1024U)
                fail("READ_FAILED");
            if (n == 0)
                return text;
            text.append(buffer, static_cast<size_t>(n));
        }
    };
    fs::path cnf = make_client_cnf(opt.run_dir, creds.user, creds.password,
                                   opt.socket);
    ProcResult result;
    try {
        const int in = nameless();
        const int out = nameless();
        const int err = nameless();
        write_all(in, sql.data(), sql.size());
        if (lseek(in, 0, SEEK_SET) != 0)
            fail("TEMP_FILE_FAILED");
        const std::vector<std::string> args = {
            opt.mariadb_cli.string(), "--defaults-file=" + cnf.string(), "-N", "-B",
            "--default-character-set=utf8mb4"};
        pid_t parent = getpid();
        pid_t pid = fork();
        if (pid < 0)
            fail("FORK_FAILED");
        if (pid == 0) {
            if (dup2(in, STDIN_FILENO) < 0 || dup2(out, STDOUT_FILENO) < 0 ||
                dup2(err, STDERR_FILENO) < 0)
                _exit(126);
            child_prepare(parent);
            exec_argv(args);
        }
        int status = wait_child(pid, timeout_sec, result.timed_out);
        if (WIFEXITED(status))
            result.exit_code = WEXITSTATUS(status);
        if (WIFSIGNALED(status))
            result.term_signal = WTERMSIG(status);
        result.out = content(out);
        const std::string message = content(err);
        size_t at = message.find("ERROR ");
        if (at != std::string::npos)
            for (at += 6; at < message.size() && message[at] >= '0' &&
                          message[at] <= '9' && result.err.size() < 6; ++at)
                result.err += message[at];
    } catch (...) {
        for (int fd : fds)
            close(fd);
        unlink(cnf.c_str());
        throw;
    }
    for (int fd : fds)
        close(fd);
    unlink(cnf.c_str());
    return result;
}

static std::vector<std::vector<std::string>> character_query(
    const RealmPortOptions& opt, const DbCredentials& creds,
    const std::string& sql)
{
    ProcResult result = character_sql(opt, creds, sql, 120);
    if (result.timed_out || result.exit_code != 0)
        fail("CHARACTER_QUERY_FAILED",
             result.err.empty() ? "" : "sql_error=" + result.err);
    std::vector<std::vector<std::string>> rows;
    for (size_t start = 0; start < result.out.size();) {
        size_t end = result.out.find('\n', start);
        if (end == std::string::npos)
            fail("CHARACTER_QUERY_FAILED", "cut");
        std::vector<std::string> fields(1);
        for (size_t i = start; i < end; ++i) {
            if (result.out[i] == '\t')
                fields.emplace_back();
            else
                fields.back() += result.out[i];
        }
        rows.push_back(std::move(fields));
        start = end + 1;
    }
    return rows;
}

// Everything is read and written column by column. A database that looks
// different, or that cannot take a change back, is left alone.
static void require_character_schema(const RealmPortOptions& opt,
                                     const DbCredentials& creds)
{
    std::map<std::string, std::vector<std::string>> found;
    for (const auto& row : character_query(opt, creds,
             "SELECT TABLE_NAME, COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE FROM "
             "information_schema.COLUMNS WHERE TABLE_SCHEMA='characters' ORDER BY "
             "TABLE_NAME, ORDINAL_POSITION;\n")) {
        if (row.size() != 4)
            fail("CHARACTER_QUERY_FAILED");
        std::string type = row[2];
        const size_t open = type.find('(');
        const size_t close = type.find(')');
        if (open != std::string::npos && close != std::string::npos &&
            type.compare(0, 7, "varchar") != 0)
            type.erase(open, close - open + 1);
        found[row[0]].push_back(row[1] + " " + type +
                                (row[3] == "YES" ? " null" : ""));
    }
    std::set<std::string> engines;
    for (const auto& row : character_query(opt, creds,
             "SELECT TABLE_SCHEMA, TABLE_NAME FROM information_schema.TABLES WHERE "
             "TABLE_SCHEMA IN ('characters','auth') AND ENGINE='InnoDB';\n"))
        engines.insert(row.at(0) + "." + row.at(row.size() - 1));
    for (const loa_character::Table& table : loa_character::tables()) {
        std::vector<std::string> wanted;
        for (const loa_character::Column& column : table.columns)
            wanted.push_back(column.name + " " + column.type +
                             (column.nullable ? " null" : ""));
        if (found[table.name] != wanted || !engines.count("characters." + table.name))
            fail("CHARACTER_SCHEMA_UNSUPPORTED", table.name);
    }
    if (!engines.count("auth.realmcharacters") || !engines.count("auth.account"))
        fail("CHARACTER_SCHEMA_UNSUPPORTED", "auth");
    if (!character_query(opt, creds,
             "SELECT 1 FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA IN "
             "('characters','auth') LIMIT 1;\n").empty())
        fail("CHARACTER_SCHEMA_UNSUPPORTED", "trigger");
}

static std::string owner_condition(const loa_character::Table& table,
                                   const std::string& guid)
{
    for (const loa_character::Column& column : table.columns)
        if (column.role == loa_character::Role::Self)
            return "`" + column.name + "`=" + guid;
    // What belongs to a companion in battle.
    return "`guid` IN (SELECT `id` FROM `characters`.`character_pet` WHERE "
           "`owner`=" + guid + ")";
}

static loa_character::Rows read_character(const RealmPortOptions& opt,
                                          const DbCredentials& creds,
                                          uint32_t guid)
{
    using namespace loa_character;
    std::string sql = "SET NAMES utf8mb4;\n";
    for (const Table& table : tables()) {
        sql += "SELECT '" + table.name + "'";
        for (const Column& column : table.columns) {
            const std::string name = "`" + column.name + "`";
            sql += ",IFNULL(HEX(" +
                   (column.kind == Kind::Binary ? name :
                    column.kind == Kind::Text ? "CONVERT(" + name + " USING utf8mb4)" :
                    column.kind == Kind::Float ?
                        "CAST(CAST(" + name + " AS DOUBLE) AS CHAR)" :
                        "CAST(" + name + " AS CHAR)") + "),'-')";
        }
        sql += " FROM `characters`.`" + table.name + "` WHERE " +
               owner_condition(table, std::to_string(guid)) + ";\n";
    }
    Rows rows;
    for (const auto& line : character_query(opt, creds, sql)) {
        const Table* table = find_table(line[0]);
        if (!table || line.size() != table->columns.size() + 1)
            fail("CHARACTER_QUERY_FAILED");
        Row row;
        for (size_t i = 0; i < table->columns.size(); ++i) {
            if (line[i + 1] == "-") {
                row.push_back(Value{true, ""});
                continue;
            }
            auto text = from_hex(line[i + 1]);
            if (!text)
                fail("CHARACTER_QUERY_FAILED");
            const Kind kind = table->columns[i].kind;
            if (kind == Kind::Float) {
                auto value = canonical_float(*text);
                if (!value)
                    fail("CHARACTER_QUERY_FAILED");
                text = value;
            }
            row.push_back(Value{false, *text});
        }
        rows[table->name].push_back(std::move(row));
    }
    return rows;
}

static bool same_character(loa_character::Rows a, loa_character::Rows b)
{
    for (loa_character::Rows* rows : {&a, &b})
        for (auto it = rows->begin(); it != rows->end();) {
            std::sort(it->second.begin(), it->second.end());
            it = it->second.empty() ? rows->erase(it) : std::next(it);
        }
    return a == b;
}

static uint64_t world_setting(const fs::path& config_dir, const std::string& name,
                              uint64_t otherwise)
{
    const std::string text = read_text_file(config_dir / "worldserver.conf",
                                            1024 * 1024);
    for (size_t start = 0; start < text.size();) {
        size_t end = text.find('\n', start);
        if (end == std::string::npos)
            end = text.size();
        const std::string line = trim(text.substr(start, end - start));
        start = end + 1;
        const size_t equal = line.find('=');
        if (equal == std::string::npos || trim(line.substr(0, equal)) != name)
            continue;
        const std::string value = trim(line.substr(equal + 1));
        if (!value.empty() && value.size() < 10 &&
            value.find_first_not_of("0123456789") == std::string::npos)
            return std::stoull(value);
        return otherwise;
    }
    return otherwise;
}

struct CharacterAccount {
    uint32_t id = 0;
    std::string name;
    uint64_t characters = 0;
    uint64_t heroes = 0;                // death knights
    uint64_t alliance = 0;
    uint64_t horde = 0;
};

// The accounts of people; the server makes others for its bots.
static std::vector<CharacterAccount> character_accounts(
    const RealmPortOptions& opt, const DbCredentials& creds)
{
    std::vector<CharacterAccount> out;
    for (const auto& row : character_query(opt, creds,
             "SELECT a.id, HEX(CONVERT(a.username USING utf8mb4)), COUNT(c.guid), "
             "IFNULL(SUM(c.class=6),0), "
             "IFNULL(SUM(c.race IN (1,3,4,7,11,22,25)),0), "
             "IFNULL(SUM(c.race IN (2,5,6,8,9,10,26)),0) FROM auth.account a LEFT "
             "JOIN characters.characters c ON c.account=a.id WHERE "
             "UPPER(a.username) NOT LIKE 'RNDBOT%' GROUP BY a.id, a.username ORDER "
             "BY a.id LIMIT 500;\n")) {
        auto name = row.size() == 6 ? loa_character::from_hex(row[1]) : std::nullopt;
        if (!name)
            fail("CHARACTER_QUERY_FAILED");
        out.push_back({parse_character_number(row[0], "account"), *name,
                       parse_uint64_field(row[2], "characters"),
                       parse_uint64_field(row[3], "heroes"),
                       parse_uint64_field(row[4], "alliance"),
                       parse_uint64_field(row[5], "horde")});
    }
    return out;
}

// The limits the server has when a character is made, "" for none.
static std::string character_account_blocked(const CharacterOptions& opt,
                                             const CharacterAccount& account,
                                             uint32_t race, uint32_t class_)
{
    const fs::path& config = opt.db.config_dir;
    if (account.characters >= std::min<uint64_t>(
                                  world_setting(config, "CharactersPerRealm", 11), 11))
        return "CHARACTER_ACCOUNT_FULL";
    if (class_ == 6 && account.heroes >=
                           world_setting(config, "HeroicCharactersPerRealm", 1))
        return "CHARACTER_DEATH_KNIGHT_LIMIT";
    const uint64_t type = world_setting(config, "GameType", 0);
    static const std::set<uint32_t> alliance = {1, 3, 4, 7, 11, 22, 25};
    if ((type == 1 || type == 8 || type == 16) && race != 24 &&
        (alliance.count(race) ? account.horde : account.alliance) != 0)
        return "CHARACTER_OTHER_FACTION";
    return "";
}

static std::string sql_text(const std::string& text)
{
    return "CONVERT(X'" + loa_character::to_hex(text) + "' USING utf8mb4)";
}

static bool character_name_taken(const RealmPortOptions& opt,
                                 const DbCredentials& creds,
                                 const std::string& name)
{
    return !character_query(opt, creds,
                "SELECT 1 FROM characters.characters WHERE name=" + sql_text(name) +
                " LIMIT 1;\n").empty();
}

static bool character_name_reserved(const RealmPortOptions& opt,
                                    const DbCredentials& creds,
                                    const std::string& name)
{
    return !character_query(opt, creds,
                "SELECT 1 FROM characters.reserved_name WHERE name=" +
                sql_text(name) + " LIMIT 1;\n").empty();
}

static std::string free_character_name(const RealmPortOptions& opt,
                                       const DbCredentials& creds,
                                       const std::string& name)
{
    for (const std::string& other : loa_character::similar_names(name))
        if (!character_name_taken(opt, creds, other) &&
            !character_name_reserved(opt, creds, other))
            return other;
    return "";
}

// A table of the game data. "" if it is not there; a link, or a folder that is
// none, is refused.
static std::string game_table(const CharacterOptions& opt, const std::string& folder,
                              const std::string& name)
{
    fs::path path = opt.game_data_dir;
    std::vector<std::string> parts = {"", "dbc"};
    if (!folder.empty())
        parts.push_back(folder);
    parts.push_back(name);
    for (const std::string& part : parts) {
        if (!part.empty())
            path /= part;
        struct stat st {};
        if (!path_exists(path, &st))
            return "";
        if (&part == &parts.back() ? !S_ISREG(st.st_mode) : !S_ISDIR(st.st_mode))
            fail("CHARACTER_GAME_TABLE_INVALID", name);
    }
    const std::string text = read_text_file(path, 256 * 1024 * 1024);
    try {
        loa_character::ClientTable table(text);
    } catch (const loa_character::Problem&) {
        fail("CHARACTER_GAME_TABLE_INVALID", name);
    }
    return text;
}

struct ItemTables {
    std::string items;                      // Item.db2
    std::string described;                  // Item-sparse.db2
};

// Where the server looks for them (LoadDB2 in DB2Stores.cpp): in the folder of
// its language, for English also in that of the British client, then where old
// extractors left them. Last in the folder of the language this game data was
// checked for. Both tables come from the same folder.
static ItemTables item_tables(const CharacterOptions& opt)
{
    static const std::vector<std::string> languages = {
        "enUS", "koKR", "frFR", "deDE", "zhCN", "zhTW",
        "esES", "esMX", "ruRU", "itIT", "ptBR", "ptPT"};
    const uint64_t setting = world_setting(opt.db.config_dir, "DBC.Locale", 0);
    std::vector<std::string> folders = {
        languages[setting < languages.size() ? setting : 0]};
    if (folders[0] == "enUS")
        folders.push_back("enGB");
    folders.push_back("");
    const fs::path manifest = opt.db.config_dir / "game-data-manifest.json";
    if (path_exists(manifest)) {
        // Only its language is of interest here; the start checks all of it.
        const std::string text = read_text_file(manifest, 64 * 1024 * 1024);
        const std::string key = "\"locale\":\"";
        const size_t at = text.find(key);
        const std::string checked =
            at == std::string::npos ? "" : text.substr(at + key.size(), 5);
        if (checked.size() == 5 && checked[4] == '"' &&
            companion_game_data::valid_locale(checked.substr(0, 4)))
            folders.push_back(checked.substr(0, 4));
    }
    for (const std::string& folder : folders) {
        ItemTables found{game_table(opt, folder, "Item.db2"),
                         game_table(opt, folder, "Item-sparse.db2")};
        if (found.items.empty() && found.described.empty())
            continue;
        if (found.items.empty() || found.described.empty())
            fail("CHARACTER_GAME_DATA_MISSING",
                 found.items.empty() ? "Item.db2" : "Item-sparse.db2");
        return found;
    }
    fail("CHARACTER_GAME_DATA_MISSING", "Item.db2");
}

static loa_character::Known known_content(const CharacterOptions& opt,
                                          const DbCredentials& creds,
                                          const loa_character::Dump& dump,
                                          const ItemTables& tables)
{
    using namespace loa_character;
    auto client_table = [&](const char* name, size_t column) {
        const std::string text = game_table(opt, "", name);
        if (text.empty())
            fail("CHARACTER_GAME_DATA_MISSING", name);
        return read_client_table(text, column);
    };
    Known known;
    for (const auto& map : client_table("Map.dbc", 0))
        known.maps.insert(map.first);
    for (const auto& spell : client_table("Spell.dbc", 0))
        known.spells.insert(spell.first);
    known.achievements = client_table("Achievement.dbc", 9);
    const auto described = read_client_table(tables.described);
    for (const auto& item : read_client_table(tables.items))
        if (described.count(item.first))
            known.items.insert(item.first);

    std::set<uint64_t> items;
    std::set<uint64_t> quests;
    for (const auto& table : dump.tables) {
        const Table& layout = the_table(table.first);
        for (size_t i = 0; i < layout.columns.size(); ++i) {
            const bool item = layout.columns[i].name == "itemEntry";
            if (item || layout.columns[i].name == "quest")
                for (const Row& row : table.second)
                    (item ? items : quests).insert(number(row[i]));
        }
    }
    auto in_world = [&](const char* table, const char* column,
                        const std::set<uint64_t>& numbers,
                        std::unordered_set<uint32_t>& out) {
        std::string list;
        for (uint64_t value : numbers)
            list += (list.empty() ? "" : ",") + std::to_string(value);
        if (!list.empty())
            for (const auto& row : character_query(
                     opt.db, creds, std::string("SELECT ") + column +
                     " FROM world." + table + " WHERE " + column + " IN (" + list +
                     ");\n"))
                out.insert(static_cast<uint32_t>(
                    parse_uint64_field(row[0], column)));
    };
    in_world("item_template", "entry", items, known.items);
    in_world("quest_template", "Id", quests, known.quests);
    return known;
}

struct CharacterSource {
    std::string sha256;
    size_t bytes = 0;
    loa_character::Dump dump;
};

static CharacterSource read_character_source(const fs::path& path)
{
    struct stat st {};
    if (!path_exists(path, &st) || S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) ||
        st.st_uid != ::geteuid() || (st.st_mode & 022) != 0)
        fail("CHARACTER_FILE_UNSAFE");
    if (static_cast<uint64_t>(st.st_size) > loa_character::kMaxFileBytes)
        fail("CHARACTER_FILE_TOO_LARGE");
    const std::string text = read_text_file(path, loa_character::kMaxFileBytes);
    CharacterSource out;
    out.sha256 = companion_game_data::sha256_bytes(text);
    out.bytes = text.size();
    out.dump = loa_character::read_dump(text);
    // Refused before the database is started, if it can be.
    loa_character::adopt(out.dump, nullptr, nullptr, nullptr);
    return out;
}

static std::optional<loa_character::Place> start_place(
    const RealmPortOptions& opt, const DbCredentials& creds, uint32_t race,
    uint32_t class_)
{
    auto rows = character_query(opt, creds,
        "SELECT map, zone, CAST(position_x AS DOUBLE), CAST(position_y AS DOUBLE), "
        "CAST(position_z AS DOUBLE), CAST(orientation AS DOUBLE) FROM "
        "world.playercreateinfo WHERE race=" + std::to_string(race) +
        " AND class=" + std::to_string(class_) + ";\n");
    if (rows.size() != 1 || rows[0].size() != 6)
        return std::nullopt;
    loa_character::Place place;
    place.map = static_cast<uint32_t>(parse_uint64_field(rows[0][0], "map"));
    place.zone = static_cast<uint32_t>(parse_uint64_field(rows[0][1], "zone"));
    place.x = std::strtof(rows[0][2].c_str(), nullptr);
    place.y = std::strtof(rows[0][3].c_str(), nullptr);
    place.z = std::strtof(rows[0][4].c_str(), nullptr);
    place.o = std::strtof(rows[0][5].c_str(), nullptr);
    return place;
}

static void tell_character(const loa_character::Character& character,
                           const std::string& name)
{
    using loa_character::to_hex;
    std::cout << "COMPANION_CHARACTER_PREVIEW name_hex=" << to_hex(name)
              << " race=" << character.race << " class=" << character.class_
              << " gender=" << character.gender << " level=" << character.level
              << " items=" << character.count("item_instance")
              << " stored=" << character.count("character_void_storage")
              << " pets=" << character.count("character_pet")
              << " spells=" << character.count("character_spell")
              << " skills=" << character.count("character_skills")
              << " quests=" << character.count("character_queststatus")
              << " quests_done=" << character.count("character_queststatus_rewarded")
              << " achievements=" << character.count("character_achievement")
              << " reputations=" << character.count("character_reputation")
              << " currencies=" << character.count("character_currency") << "\n";
    for (const auto& [which, items] : character.omitted) {
        std::cout << "COMPANION_CHARACTER_OMITTED reason=" << which.first
                  << " entry=" << which.second << " stacks=" << items.stacks
                  << " count=" << items.count << " worn=" << items.worn
                  << " stored=" << items.stored << " holds=" << items.holds
                  << " enchanted=" << items.enchanted
                  << " transmogrified=" << items.transmogrified
                  << " reforged=" << items.reforged << " upgraded=" << items.upgraded
                  << " written=" << items.written << " wrapped=" << items.wrapped
                  << " sets=" << items.sets;
        if (!items.name.empty())
            std::cout << " name_hex=" << to_hex(items.name);
        std::cout << "\n";
    }
    for (const auto& note : character.notes)
        std::cout << "COMPANION_CHARACTER_NOTE code=" << note.first
                  << " count=" << note.second << "\n";
}

struct CharacterPlan {
    loa_character::Known known;
    loa_character::Place start;
    loa_character::Character character;
    std::string sha256;                     // of all that somebody has agreed to
};

static std::string plan_sha256(const loa_character::Character& character)
{
    std::ostringstream text;
    text << loa_character::write_dump(character.rows);
    for (const auto& note : character.notes)
        text << note.first << " " << note.second << "\n";
    for (const auto& [which, items] : character.omitted)
        text << which.first << " " << which.second << " " << items.stacks << " "
             << items.count << " " << items.worn << " " << items.stored << " "
             << items.holds << "\n";
    return companion_game_data::sha256_bytes(text.str());
}

static CharacterPlan plan_character(const CharacterOptions& opt,
                                    const DbCredentials& creds,
                                    const CharacterSource& source)
{
    require_character_schema(opt.db, creds);
    CharacterPlan plan;
    const ItemTables tables = item_tables(opt);
    plan.known = known_content(opt, creds, source.dump, tables);
    plan.character = loa_character::adopt(source.dump, &plan.known, nullptr, nullptr);
    auto start = start_place(opt.db, creds, plan.character.race,
                             plan.character.class_);
    if (!start)
        fail("CHARACTER_RACE_CLASS_UNKNOWN");
    plan.start = *start;
    plan.character = loa_character::adopt(source.dump, &plan.known, nullptr,
                                          &plan.start);
    if (plan.character.level > world_setting(opt.db.config_dir, "MaxPlayerLevel", 90))
        fail("CHARACTER_LEVEL_TOO_HIGH");
    // A name only where this server knows the item; nobody can say what the
    // number of an unknown one stood for.
    std::set<uint32_t> named;
    for (const auto& one : plan.character.omitted)
        if (plan.known.items.count(one.first.second))
            named.insert(one.first.second);
    if (!named.empty()) {
        const auto names = loa_character::read_item_names(tables.described, named);
        for (auto& one : plan.character.omitted)
            if (auto name = names.find(one.first.second); name != names.end())
                one.second.name = name->second;
    }
    plan.sha256 = plan_sha256(plan.character);
    return plan;
}

static void run_character_inspect(const CharacterOptions& opt)
{
    const CharacterSource source = read_character_source(opt.source);
    with_private_database(opt.db, [&](const DbCredentials& creds) {
        const CharacterPlan plan = plan_character(opt, creds, source);
        const loa_character::Character& character = plan.character;
        std::cout << "COMPANION_CHARACTER_SOURCE format="
                  << (source.dump.own ? "mopdroid" : "pdump") << " sha256="
                  << source.sha256 << " bytes=" << source.bytes << " rows="
                  << source.dump.rows << " plan=" << plan.sha256 << "\n";
        tell_character(character, character.source_name);
        auto name = loa_character::valid_name(
            character.source_name, world_setting(opt.db.config_dir, "MinPlayerName", 2));
        const char* state = !name ? "invalid" :
            character_name_reserved(opt.db, creds, *name) ? "reserved" :
            character_name_taken(opt.db, creds, *name) ? "taken" : "free";
        std::string other = name && std::string(state) != "free" ?
                                free_character_name(opt.db, creds, *name) : "";
        std::cout << "COMPANION_CHARACTER_NAME state=" << state;
        if (!other.empty())
            std::cout << " suggestion_hex=" << loa_character::to_hex(other);
        std::cout << "\n";
        for (const CharacterAccount& account : character_accounts(opt.db, creds)) {
            const std::string blocked = character_account_blocked(
                opt, account, character.race, character.class_);
            std::cout << "COMPANION_CHARACTER_ACCOUNT id=" << account.id
                      << " name_hex=" << loa_character::to_hex(account.name)
                      << " characters=" << account.characters << " blocked="
                      << (blocked.empty() ? "none" : blocked) << "\n";
        }
    });
    std::cout << "COMPANION_CHARACTER_INSPECT_OK\n";
}

static void run_character_list(const CharacterOptions& opt)
{
    with_private_database(opt.db, [&](const DbCredentials& creds) {
        std::string ids;
        for (const CharacterAccount& account : character_accounts(opt.db, creds)) {
            ids += (ids.empty() ? "" : ",") + std::to_string(account.id);
            std::cout << "COMPANION_CHARACTER_ACCOUNT id=" << account.id
                      << " name_hex=" << loa_character::to_hex(account.name)
                      << " characters=" << account.characters << " blocked=none\n";
        }
        if (ids.empty())
            return;
        for (const auto& row : character_query(opt.db, creds,
                 "SELECT guid, account, race, class, gender, level, "
                 "HEX(CONVERT(name USING utf8mb4)) FROM characters.characters WHERE "
                 "account IN (" + ids + ") AND deleteInfos_Name IS NULL AND "
                 "IFNULL(name,'')<>'' ORDER BY account, slot, guid LIMIT 5000;\n")) {
            if (row.size() != 7 || !loa_character::from_hex(row[6]))
                fail("CHARACTER_QUERY_FAILED");
            std::cout << "COMPANION_CHARACTER_ENTRY guid=" << row[0] << " account="
                      << row[1] << " race=" << row[2] << " class=" << row[3]
                      << " gender=" << row[4] << " level=" << row[5]
                      << " name_hex=" << row[6] << "\n";
        }
    });
    std::cout << "COMPANION_CHARACTER_LIST_OK\n";
}

static std::string sql_value(const loa_character::Column& column,
                             const loa_character::Value& value)
{
    using loa_character::Kind;
    if (value.null)
        return "NULL";
    switch (column.kind) {
        case Kind::Unsigned:
        case Kind::Signed:
            return value.text;
        case Kind::Float: {
            // Exactly the number the column holds, as a double.
            char text[64];
            std::snprintf(text, sizeof text, "%.17e", static_cast<double>(
                              std::strtof(value.text.c_str(), nullptr)));
            return text;
        }
        case Kind::Text:
            return sql_text(value.text);
        case Kind::Binary:
            return "X'" + loa_character::to_hex(value.text) + "'";
    }
    fail("CHARACTER_INTERNAL");
}

static std::string sql_require(const std::string& condition)
{
    // A subquery with two rows is an error, and an error ends the client.
    return "SELECT IF(" + condition +
           ",1,(SELECT 1 UNION ALL SELECT 2)) INTO @checked;\n";
}

// One transaction on one connection: every row is bound to a prepared
// statement and read back before the end. The client stops at the first error,
// and a closed connection takes everything back.
static std::string character_import_sql(const CharacterOptions& opt,
                                        const loa_character::Rows& rows,
                                        const loa_character::Target& target,
                                        uint64_t limit)
{
    using namespace loa_character;
    const std::string account = std::to_string(target.account);
    const std::string guid = std::to_string(target.guid);
    std::string sql =
        "SET NAMES utf8mb4;\n"
        "SET SESSION sql_mode='STRICT_ALL_TABLES,NO_ENGINE_SUBSTITUTION';\n"
        "SET SESSION autocommit=0;\n"
        "START TRANSACTION;\n";
    sql += sql_require("(SELECT COUNT(*) FROM `auth`.`account` WHERE `id`=" + account +
                       " AND UPPER(`username`) NOT LIKE 'RNDBOT%')=1");
    sql += sql_require("(SELECT COUNT(*) FROM `characters`.`characters` WHERE "
                       "`account`=" + account + ")<" + std::to_string(limit));
    sql += sql_require("(SELECT COUNT(*) FROM `characters`.`characters` WHERE "
                       "`name`=" + sql_text(target.name) + ")=0");
    for (const Table& table : tables())
        sql += sql_require("(SELECT COUNT(*) FROM `characters`.`" + table.name +
                           "` WHERE " + owner_condition(table, guid) + ")=0");
    for (const Table& table : tables()) {
        auto found = rows.find(table.name);
        if (found == rows.end())
            continue;
        std::string columns, marks, same, bound;
        for (size_t i = 0; i < table.columns.size(); ++i) {
            const Column& column = table.columns[i];
            const std::string name = "`" + column.name + "`";
            const std::string comma = i ? "," : "";
            columns += comma + name;
            marks += comma + "?";
            bound += comma + "@c" + std::to_string(i);
            same += (i ? " AND " : "") +
                    (column.kind == Kind::Text ? "BINARY " + name + "<=>BINARY ?" :
                                                 name + "<=>?");
        }
        const std::string place = "`characters`.`" + table.name + "`";
        sql += "PREPARE put FROM 'INSERT INTO " + place + " (" + columns +
               ") VALUES (" + marks + ")';\n";
        sql += "PREPARE look FROM 'SELECT COUNT(*) INTO @found FROM " + place +
               " WHERE " + same + "';\n";
        sql += "SET @seen=0;\n";
        for (const Row& row : found->second) {
            sql += "SET ";
            for (size_t i = 0; i < row.size(); ++i)
                sql += (i ? ",@c" : "@c") + std::to_string(i) + "=" +
                       sql_value(table.columns[i], row[i]);
            sql += ";\nEXECUTE put USING " + bound + ";\nEXECUTE look USING " + bound +
                   ";\nSET @seen=@seen+@found;\n";
        }
        const std::string count = std::to_string(found->second.size());
        sql += sql_require("@seen=" + count + " AND (SELECT COUNT(*) FROM " + place +
                           " WHERE " + owner_condition(table, guid) + ")=" + count);
    }
    sql += "INSERT INTO `auth`.`realmcharacters` (`realmid`,`acctid`,`numchars`) "
           "SELECT 1," + account + ",COUNT(*) FROM `characters`.`characters` WHERE "
           "`account`=" + account +
           " ON DUPLICATE KEY UPDATE `numchars`=VALUES(`numchars`);\n";
    sql += "COMMIT;\nSELECT 'done';\n";
    static_cast<void>(opt);
    return sql;
}

static void run_character_import(const CharacterOptions& opt)
{
    using namespace loa_character;
    const CharacterSource source = read_character_source(opt.source);
    if (source.sha256 != opt.sha256)
        fail("CHARACTER_SOURCE_CHANGED");
    Target target;
    Character character;
    bool stored_whole = false;
    try {
        with_private_database(opt.db, [&](const DbCredentials& creds) {
            CharacterPlan plan = plan_character(opt, creds, source);
            // What was looked at and agreed to, or nothing at all.
            if (plan.sha256 != opt.plan)
                fail("CHARACTER_PLAN_CHANGED");
            auto name = valid_name(opt.name,
                                   world_setting(opt.db.config_dir, "MinPlayerName", 2));
            if (!name)
                fail("CHARACTER_NAME_INVALID");
            if (character_name_reserved(opt.db, creds, *name))
                fail("CHARACTER_NAME_RESERVED");
            if (character_name_taken(opt.db, creds, *name)) {
                const std::string other = free_character_name(opt.db, creds, *name);
                fail("CHARACTER_NAME_TAKEN",
                     other.empty() ? "" : "suggestion_hex=" + to_hex(other));
            }
            const auto accounts = character_accounts(opt.db, creds);
            auto account = std::find_if(accounts.begin(), accounts.end(),
                                        [&](const CharacterAccount& a) {
                                            return a.id == opt.account;
                                        });
            if (account == accounts.end())
                fail("CHARACTER_ACCOUNT_MISSING");
            const std::string blocked = character_account_blocked(
                opt, *account, plan.character.race, plan.character.class_);
            if (!blocked.empty())
                fail(blocked);

            // Above every number that is used or still mentioned anywhere.
            std::string own = "0", pets = "0";
            for (const Table& table : tables())
                for (const Column& column : table.columns) {
                    const std::string most = ",(SELECT IFNULL(MAX(`" + column.name +
                                             "`),0) FROM `characters`.`" + table.name +
                                             "`)";
                    if (column.role == Role::Self)
                        own += most;
                    else if (column.role == Role::Pet)
                        pets += most;
                }
            const auto numbers = character_query(opt.db, creds,
                "SELECT GREATEST(" + own + "), GREATEST(0,"
                "(SELECT IFNULL(MAX(guid),0) FROM characters.item_instance),"
                "(SELECT IFNULL(MAX(item),0) FROM characters.character_inventory),"
                "(SELECT IFNULL(MAX(item_guid),0) FROM characters.mail_items),"
                "(SELECT IFNULL(MAX(itemguid),0) FROM characters.auctionhouse),"
                "(SELECT IFNULL(MAX(item_guid),0) FROM characters.guild_bank_item),"
                "(SELECT IFNULL(MAX(item_guid),0) FROM characters.character_gifts)), "
                "GREATEST(" + pets + "), "
                "(SELECT IFNULL(MAX(setguid),0) FROM characters.character_equipmentsets), "
                "(SELECT IFNULL(MAX(itemId),0) FROM characters.character_void_storage), "
                "UNIX_TIMESTAMP(), (SELECT IFNULL(MAX(slot),0) FROM "
                "characters.characters WHERE account=" + std::to_string(opt.account) +
                ");\n");
            if (numbers.size() != 1 || numbers[0].size() != 7)
                fail("CHARACTER_QUERY_FAILED");
            auto next = [&](size_t i, uint64_t most) {
                const uint64_t value = parse_uint64_field(numbers[0][i], "number");
                if (value >= most)
                    fail("CHARACTER_NUMBERS_EXHAUSTED");
                return value + 1;
            };
            target.guid = static_cast<uint32_t>(next(0, 0x7FFFFFFE));
            target.first_item = static_cast<uint32_t>(next(1, 0xFFFF0000));
            target.first_pet = static_cast<uint32_t>(next(2, 0xFFFF0000));
            target.first_set = next(3, 0x7FFFFFFFFFFF0000ULL);
            target.first_void = next(4, 0x7FFFFFFFFFFF0000ULL);
            target.now = static_cast<uint32_t>(parse_uint64_field(numbers[0][5], "now"));
            target.slot = account->characters == 0 ? 0 : static_cast<uint32_t>(
                std::min<uint64_t>(next(6, 255), 255));
            target.account = opt.account;
            target.name = *name;
            character = adopt(source.dump, &plan.known, &target, &plan.start);
            for (auto& one : character.omitted)
                one.second.name = plan.character.omitted[one.first].name;

            const uint64_t limit = std::min<uint64_t>(
                world_setting(opt.db.config_dir, "CharactersPerRealm", 11), 11);
            const ProcResult done = character_sql(
                opt.db, creds, character_import_sql(opt, character.rows, target, limit),
                600);
            const std::string why =
                (done.timed_out ? "timeout" : done.err.empty() ? "" :
                                  "sql_error=" + done.err);
            // What is stored decides, read through a new connection. Nobody else can
            // have used this number: the database is ours alone.
            Rows stored;
            try {
                stored = read_character(opt.db, creds, target.guid);
            } catch (const Failure&) {
                fail("CHARACTER_IMPORT_UNCERTAIN", why);
            }
            if (stored.empty())
                fail("CHARACTER_IMPORT_FAILED", why);
            if (!same_character(stored, character.rows))
                fail("CHARACTER_IMPORT_UNCERTAIN", "different");
            stored_whole = true;
        });
    } catch (const Failure& f) {
        if (stored_whole)
            fail("CHARACTER_IMPORT_UNCERTAIN", f.code);
        throw;
    }
    size_t rows = 0;
    for (const auto& table : character.rows)
        rows += table.second.size();
    // Told only after the database has been closed in good order.
    tell_character(character, target.name);
    std::cout << "COMPANION_CHARACTER_IMPORT_OK guid=" << target.guid << " account="
              << target.account << " rows=" << rows << "\n";
}

static void run_character_export(const CharacterOptions& opt)
{
    using namespace loa_character;
    Character character;
    std::string text;
    size_t shared = 0;
    with_private_database(opt.db, [&](const DbCredentials& creds) {
        require_character_schema(opt.db, creds);
        const std::string guid = std::to_string(opt.guid);
        const std::string account = std::to_string(opt.account);
        if (character_query(opt.db, creds,
                "SELECT 1 FROM characters.characters WHERE guid=" + guid +
                " AND account=" + account + " AND deleteInfos_Name IS NULL;\n")
                .size() != 1)
            fail("CHARACTER_MISSING");
        Dump dump;
        dump.own = true;
        dump.tables = read_character(opt.db, creds, opt.guid);
        // Mounts and companions are kept for the whole account. The ".pdump"
        // command knows them among the spells of a character.
        for (const auto& row : character_query(opt.db, creds,
                 "SELECT spell, active, disabled FROM characters.account_spell WHERE "
                 "account=" + account + " AND spell NOT IN (SELECT spell FROM "
                 "characters.character_spell WHERE guid=" + guid + ");\n")) {
            Row spell = {Value{false, guid}};
            for (const std::string& value : row)
                spell.push_back(Value{false, value});
            dump.tables["character_spell"].push_back(std::move(spell));
            ++shared;
        }
        // What the server itself has lost is no reason to refuse.
        const size_t broken = drop_lost_rows(dump);
        character = adopt(dump, nullptr, nullptr, nullptr);
        if (broken)
            character.notes["ROWS_WITHOUT_ITEM"] = broken;
        if (shared)
            character.notes["SPELLS_OF_ACCOUNT"] = shared;
        // What belongs to the account stays there, but the owner has to know.
        // The server also copies there what is the character's own.
        const auto left = character_query(opt.db, creds,
            "SELECT (SELECT COUNT(*) FROM characters.account_achievement WHERE "
            "account=" + account + " AND guid=" + guid + " AND achievement NOT IN "
            "(SELECT achievement FROM characters.character_achievement WHERE guid=" +
            guid + ")), (SELECT COUNT(*) FROM characters.account_battle_pet WHERE "
            "accountId=" + account + ");\n");
        if (left.size() != 1 || left[0].size() != 2)
            fail("CHARACTER_QUERY_FAILED");
        const uint64_t earned = parse_uint64_field(left[0][0], "achievements");
        const uint64_t battle = parse_uint64_field(left[0][1], "battle_pets");
        if (earned)
            character.notes["ACHIEVEMENTS_OF_ACCOUNT"] = earned;
        if (battle)
            character.notes["BATTLE_PETS_OF_ACCOUNT"] = battle;
        text = write_dump(character.rows);
        const Dump again = read_dump(text);
        if (!again.own ||
            !same_character(adopt(again, nullptr, nullptr, nullptr).rows,
                            character.rows))
            fail("CHARACTER_EXPORT_DIFFERENT");
    });
    write_direct_file(opt.output, text, 0600);
    if (read_text_file(opt.output, kMaxFileBytes) != text)
        fail("CHARACTER_EXPORT_DIFFERENT");
    tell_character(character, character.source_name);
    std::cout << "COMPANION_CHARACTER_EXPORT_OK sha256="
              << companion_game_data::sha256_bytes(text) << " bytes=" << text.size()
              << "\n";
}

static int run_character_command(int argc, char** argv)
{
    std::string failure;
    try {
        const std::string command = argv[1];
        const CharacterOptions opt = parse_character_args(argc, argv);
        if (command == "character-list")
            run_character_list(opt);
        else if (command == "character-inspect")
            run_character_inspect(opt);
        else if (command == "character-import")
            run_character_import(opt);
        else if (command == "character-export")
            run_character_export(opt);
        else
            fail("INVALID_ARGUMENT");
        std::cout.flush();
        return 0;
    } catch (const loa_character::Problem& problem) {
        failure = problem.code +
                  (problem.detail.empty() ? "" : " detail=" + problem.detail);
    } catch (const Failure& f) {
        failure = f.code + (f.detail.empty() ? "" : " detail=" + f.detail);
    } catch (const std::exception&) {
        failure = "EXCEPTION";
    }
    std::cerr << "COMPANION_CHARACTER_FAIL code=" << failure << "\n";
    return 1;
}

int main(int argc, char** argv)
{
    signal(SIGPIPE, SIG_IGN);
    if (argc >= 2 && std::string(argv[1]).rfind("character-", 0) == 0)
        return run_character_command(argc, argv);
    if (argc >= 2 && std::string(argv[1]) == "adopt-transfer") {
        try {
            run_transfer_adopt(parse_transfer_args(argc, argv));
            return 0;
        } catch (const Failure& f) {
            std::cerr << "COMPANION_DB_TRANSFER_FAIL code=" << f.code;
            if (!f.detail.empty())
                std::cerr << " detail=" << f.detail;
            std::cerr << "\n";
            return 1;
        } catch (const std::exception&) {
            std::cerr << "COMPANION_DB_TRANSFER_FAIL code=EXCEPTION\n";
            return 1;
        }
    }
    if (argc >= 2 && std::string(argv[1]) == "account-create") {
        try {
            AccountOptions opt = parse_account_args(argc, argv);
            run_account_create(opt);
            return 0;
        } catch (const Failure& f) {
            std::cerr << "COMPANION_DB_ACCOUNT_FAIL code=" << f.code;
            if (!f.detail.empty())
                std::cerr << " detail=" << f.detail;
            std::cerr << "\n";
            return 1;
        } catch (const std::exception&) {
            std::cerr << "COMPANION_DB_ACCOUNT_FAIL code=EXCEPTION\n";
            return 1;
        }
    }
    if (argc >= 2 && std::string(argv[1]) == "account-count") {
        try {
            AccountOptions opt = parse_account_args(argc, argv);
            run_account_count(opt);
            return 0;
        } catch (const Failure& f) {
            std::cerr << "COMPANION_DB_ACCOUNT_COUNT_FAIL code=" << f.code;
            if (!f.detail.empty())
                std::cerr << " detail=" << f.detail;
            std::cerr << "\n";
            return 1;
        } catch (const std::exception&) {
            std::cerr << "COMPANION_DB_ACCOUNT_COUNT_FAIL code=EXCEPTION\n";
            return 1;
        }
    }
    if (argc >= 2 && std::string(argv[1]) == "database-access") {
        try {
            AccountOptions opt = parse_account_args(argc, argv);
            run_database_access(opt);
            return 0;
        } catch (const Failure& f) {
            std::cerr << "COMPANION_DB_ACCESS_FAIL code=" << f.code << "\n";
            return 1;
        } catch (const std::exception&) {
            std::cerr << "COMPANION_DB_ACCESS_FAIL code=EXCEPTION\n";
            return 1;
        }
    }
    if (argc >= 2 && std::string(argv[1]) == "import-world") {
        try {
            WorldImportOptions opt = parse_world_import_args(argc, argv);
            run_world_import(opt);
            return 0;
        } catch (const Failure& f) {
            std::cerr << "COMPANION_DB_WORLD_IMPORT_FAIL code=" << f.code;
            if (!f.detail.empty())
                std::cerr << " detail=" << f.detail;
            std::cerr << "\n";
            return 1;
        } catch (const std::exception&) {
            std::cerr << "COMPANION_DB_WORLD_IMPORT_FAIL code=EXCEPTION\n";
            return 1;
        }
    }
    const std::string command = argc >= 2 ? argv[1] : "";
    if (command == "update-realm-port" || command == "update-realm-address" ||
        command == "read-realm") {
        std::string failure;
        try {
            RealmPortOptions opt = parse_realm_args(argc, argv);
            if (command == "update-realm-port")
                run_realm_port_update(opt);
            else if (command == "update-realm-address")
                run_realm_address_update(opt);
            else
                run_realm_read(opt);
            return 0;
        } catch (const Failure& f) {
            failure = f.code + (f.detail.empty() ? "" : " detail=" + f.detail);
        } catch (const std::exception&) {
            failure = "EXCEPTION";
        }
        std::cerr << (command == "update-realm-port" ?
                          "COMPANION_DB_REALM_PORT_FAIL" :
                          "COMPANION_DB_REALM_FAIL")
                  << " code=" << failure << "\n";
        return 1;
    }
    try {
        Options opt = parse_args(argc, argv);
        run_init(opt);
        std::cout << "COMPANION_DB_INIT_OK\n";
        return 0;
    } catch (const Failure& f) {
        std::cerr << "COMPANION_DB_INIT_FAIL code=" << f.code;
        if (!f.detail.empty())
            std::cerr << " detail=" << f.detail;
        std::cerr << "\n";
        return 1;
    } catch (const std::exception& e) {
        std::cerr << "COMPANION_DB_INIT_FAIL code=EXCEPTION\n";
        return 1;
    }
}
