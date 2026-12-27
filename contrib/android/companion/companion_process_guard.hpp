#ifndef LOA_COMPANION_PROCESS_GUARD_HPP
#define LOA_COMPANION_PROCESS_GUARD_HPP

#include <cerrno>
#include <cctype>
#include <climits>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <filesystem>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

#include "companion_diag.hpp"

namespace loa_process_guard {

namespace fs = std::filesystem;

enum class ScanState { Absent, Present, Unverified };

inline bool expected_native_library_name(const std::string& name)
{
    return name == "libmariadbd.so" ||
           name == "libauthserver.so" ||
           name == "libworldserver.so" ||
           name == "libcompanion_runtime.so" ||
           name == "libcompanion_backend.so" ||
           name == "libmariadb_cli.so";
}

inline void set_diag(std::string* detail, const char* stage, int error = 0)
{
    if (detail)
        *detail = loa_diag::stage_errno(stage, error);
}

inline bool validate_trusted_library_dir(const fs::path& trusted_dir,
                                         struct stat& dir_st, int& dir_fd,
                                         std::string* detail = nullptr)
{
    dir_fd = -1;
    if (trusted_dir.empty() || !trusted_dir.is_absolute()) {
        set_diag(detail, "trusted_dir_path", EINVAL);
        return false;
    }
    int fd = ::open(trusted_dir.c_str(),
                    O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) {
        set_diag(detail, "trusted_dir_open", errno);
        return false;
    }
    struct stat opened {};
    if (::fstat(fd, &opened) != 0) {
        int saved = errno;
        ::close(fd);
        set_diag(detail, "trusted_dir_fstat", saved);
        return false;
    }
    if (!S_ISDIR(opened.st_mode) || (opened.st_mode & 0022) != 0) {
        ::close(fd);
        set_diag(detail, "trusted_dir_mode", 0);
        return false;
    }
    if (opened.st_uid != 0 && opened.st_uid != 1000 &&
        opened.st_uid != ::geteuid()) {
        ::close(fd);
        set_diag(detail, "trusted_dir_owner", 0);
        return false;
    }
    struct stat path_st {};
    if (::lstat(trusted_dir.c_str(), &path_st) != 0) {
        int saved = errno;
        ::close(fd);
        set_diag(detail, "trusted_dir_lstat", saved);
        return false;
    }
    if (S_ISLNK(path_st.st_mode) || !S_ISDIR(path_st.st_mode)) {
        ::close(fd);
        set_diag(detail, "trusted_dir_type", 0);
        return false;
    }
    if (path_st.st_dev != opened.st_dev ||
        path_st.st_ino != opened.st_ino ||
        path_st.st_mode != opened.st_mode ||
        path_st.st_uid != opened.st_uid) {
        ::close(fd);
        set_diag(detail, "trusted_dir_identity", 0);
        return false;
    }
    dir_st = opened;
    dir_fd = fd;
    return true;
}

inline bool trusted_binary_identity(const fs::path& path, struct stat& st,
                                    bool& script,
                                    std::string* detail = nullptr)
{
    script = false;
    fs::path trusted_dir = path.parent_path();
    std::string name = path.filename().string();
    if (!expected_native_library_name(name)) {
        set_diag(detail, "trusted_binary_name", 0);
        return false;
    }
    struct stat dir_st {};
    int dir_fd = -1;
    if (!validate_trusted_library_dir(trusted_dir, dir_st, dir_fd, detail))
        return false;
    struct stat path_st {};
    if (::lstat(path.c_str(), &path_st) != 0) {
        int saved = errno;
        ::close(dir_fd);
        set_diag(detail, "trusted_binary_lstat", saved);
        return false;
    }
    if (S_ISLNK(path_st.st_mode) || !S_ISREG(path_st.st_mode)) {
        ::close(dir_fd);
        set_diag(detail, "trusted_binary_type", 0);
        return false;
    }
    if (path_st.st_nlink != 1 || (path_st.st_mode & 0111) == 0 ||
        (path_st.st_mode & 0022) != 0 ||
        (path_st.st_uid != ::geteuid() &&
         path_st.st_uid != 0 && path_st.st_uid != 1000)) {
        ::close(dir_fd);
        set_diag(detail, "trusted_binary_mode", 0);
        return false;
    }
    int fd = ::openat(dir_fd, name.c_str(),
                      O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) {
        int saved = errno;
        ::close(dir_fd);
        set_diag(detail, "trusted_binary_open", saved);
        return false;
    }
    struct stat opened {};
    if (::fstat(fd, &opened) != 0) {
        int saved = errno;
        ::close(fd);
        ::close(dir_fd);
        set_diag(detail, "trusted_binary_fstat", saved);
        return false;
    }
    if (S_ISLNK(opened.st_mode) || !S_ISREG(opened.st_mode) ||
        opened.st_nlink != 1 || (opened.st_mode & 0111) == 0 ||
        (opened.st_mode & 0022) != 0 ||
        (opened.st_uid != ::geteuid() &&
         opened.st_uid != 0 && opened.st_uid != 1000)) {
        ::close(fd);
        ::close(dir_fd);
        set_diag(detail, "trusted_binary_opened_mode", 0);
        return false;
    }
    if (opened.st_dev != path_st.st_dev || opened.st_ino != path_st.st_ino ||
        opened.st_mode != path_st.st_mode ||
        opened.st_uid != path_st.st_uid) {
        ::close(fd);
        ::close(dir_fd);
        set_diag(detail, "trusted_binary_identity", 0);
        return false;
    }
    struct stat again {};
    if (::fstatat(dir_fd, name.c_str(), &again, AT_SYMLINK_NOFOLLOW) != 0) {
        int saved = errno;
        ::close(fd);
        ::close(dir_fd);
        set_diag(detail, "trusted_binary_restat", saved);
        return false;
    }
    if (again.st_dev != opened.st_dev || again.st_ino != opened.st_ino ||
        again.st_mode != opened.st_mode || again.st_uid != opened.st_uid) {
        ::close(fd);
        ::close(dir_fd);
        set_diag(detail, "trusted_binary_changed", 0);
        return false;
    }
    unsigned char head[20] = {};
    size_t total = 0;
    int saved = 0;
    while (total < sizeof(head)) {
        ssize_t n = ::read(fd, head + total, sizeof(head) - total);
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0) {
            saved = errno;
            break;
        }
        if (n == 0)
            break;
        total += static_cast<size_t>(n);
    }
    ::close(fd);
    ::close(dir_fd);
    if (saved != 0) {
        errno = saved;
        set_diag(detail, "trusted_binary_read", saved);
        return false;
    }
    if (total >= 2 && head[0] == '#' && head[1] == '!') {
        set_diag(detail, "trusted_binary_script", 0);
        return false;
    }
    if (total < sizeof(head) || head[0] != 0x7f || head[1] != 'E' ||
        head[2] != 'L' || head[3] != 'F') {
        set_diag(detail, "trusted_binary_elf", 0);
        return false;
    }
    constexpr unsigned char expected_class =
#if UINTPTR_MAX > 0xffffffffULL
        2;
#else
        1;
#endif
    constexpr unsigned char expected_data =
#if defined(__BYTE_ORDER__) && __BYTE_ORDER__ == __ORDER_BIG_ENDIAN__
        2;
#else
        1;
#endif
    constexpr uint16_t expected_machine =
#if defined(__aarch64__)
        183;
#elif defined(__x86_64__)
        62;
#elif defined(__arm__)
        40;
#elif defined(__i386__)
        3;
#else
        0;
#endif
    if (expected_machine == 0 || head[4] != expected_class ||
        head[5] != expected_data) {
        set_diag(detail, "trusted_binary_elf_header", 0);
        return false;
    }
    uint16_t elf_type = static_cast<uint16_t>(head[16]) |
        (static_cast<uint16_t>(head[17]) << 8);
    uint16_t machine = static_cast<uint16_t>(head[18]) |
        (static_cast<uint16_t>(head[19]) << 8);
    if (expected_data == 2) {
        elf_type = static_cast<uint16_t>((head[16] << 8) | head[17]);
        machine = static_cast<uint16_t>((head[18] << 8) | head[19]);
    }
    if ((elf_type != 2 && elf_type != 3) || machine != expected_machine) {
        set_diag(detail, "trusted_binary_elf_arch", 0);
        return false;
    }
    st = opened;
    return true;
}

inline bool binary_identity(const fs::path& path, struct stat& st, bool& script,
                            const fs::path& trusted_lib_dir = {},
                            std::string* detail = nullptr)
{
    script = false;
    if (!trusted_lib_dir.empty()) {
        auto normalized_dir = [](fs::path value) {
            value = value.lexically_normal();
            std::string text = value.string();
            while (text.size() > 1 && text.back() == '/')
                text.pop_back();
            return fs::path(text);
        };
        fs::path normalized = path.lexically_normal();
        fs::path parent = normalized.parent_path();
        if (!trusted_lib_dir.is_absolute() ||
            normalized.filename().string().find('/') != std::string::npos ||
            parent.lexically_normal() != normalized_dir(trusted_lib_dir)) {
            set_diag(detail, "trusted_binary_path", 0);
            return false;
        }
        return trusted_binary_identity(path, st, script, detail);
    }
    if (::lstat(path.c_str(), &st) != 0) {
        set_diag(detail, "binary_lstat", errno);
        return false;
    }
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) ||
        st.st_uid != ::geteuid() || (st.st_mode & 0111) == 0) {
        set_diag(detail, "binary_mode", 0);
        return false;
    }
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) {
        set_diag(detail, "binary_open", errno);
        return false;
    }
    char head[2] = {0, 0};
    ssize_t n;
    do {
        n = ::read(fd, head, sizeof(head));
    } while (n < 0 && errno == EINTR);
    int saved = errno;
    ::close(fd);
    if (n < 0) {
        errno = saved;
        set_diag(detail, "binary_read", saved);
        return false;
    }
    script = n == 2 && head[0] == '#' && head[1] == '!';
    return true;
}

inline bool script_interpreter_stat(const fs::path& path, struct stat& interpreter)
{
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0)
        return false;
    std::string line;
    char ch = 0;
    while (line.size() < 512) {
        ssize_t n = ::read(fd, &ch, 1);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            break;
        if (ch == '\n' || ch == '\r')
            break;
        line.push_back(ch);
    }
    ::close(fd);
    if (line.size() < 3 || line[0] != '#' || line[1] != '!')
        return false;
    std::string rest = line.substr(2);
    while (!rest.empty() && std::isspace(static_cast<unsigned char>(rest.front())))
        rest.erase(rest.begin());
    if (rest.empty())
        return false;
    size_t split = 0;
    while (split < rest.size() &&
           !std::isspace(static_cast<unsigned char>(rest[split])))
        ++split;
    std::string interpreter_path = rest.substr(0, split);
    std::string argument;
    size_t arg_start = split;
    while (arg_start < rest.size() &&
           std::isspace(static_cast<unsigned char>(rest[arg_start])))
        ++arg_start;
    size_t arg_end = arg_start;
    while (arg_end < rest.size() &&
           !std::isspace(static_cast<unsigned char>(rest[arg_end])))
        ++arg_end;
    if (arg_start < rest.size())
        argument = rest.substr(arg_start, arg_end - arg_start);
    if (interpreter_path.empty())
        return false;
    if (fs::path(interpreter_path).filename() == "env" &&
        !argument.empty() && argument[0] != '-') {
        const char* path_env = ::getenv("PATH");
        if (!path_env)
            return false;
        std::string paths(path_env);
        size_t start = 0;
        while (start <= paths.size()) {
            size_t end = paths.find(':', start);
            std::string dir = end == std::string::npos
                ? paths.substr(start)
                : paths.substr(start, end - start);
            if (!dir.empty()) {
                fs::path candidate = fs::path(dir) / argument;
                struct stat st {};
                if (::stat(candidate.c_str(), &st) == 0 &&
                    S_ISREG(st.st_mode)) {
                    interpreter = st;
                    return true;
                }
            }
            if (end == std::string::npos)
                break;
            start = end + 1;
        }
        return false;
    }
    struct stat st {};
    if (::stat(interpreter_path.c_str(), &st) != 0 ||
        !S_ISREG(st.st_mode))
        return false;
    interpreter = st;
    return true;
}

inline bool pid_matches_binary(pid_t pid, const fs::path& binary, bool& unverified,
                               const fs::path& trusted_lib_dir = {},
                               std::string* detail = nullptr)
{
    unverified = false;
    struct stat expected {};
    bool script = false;
    if (!binary_identity(binary, expected, script, trusted_lib_dir, detail)) {
        unverified = true;
        return false;
    }
    std::string exe_path = "/proc/" +
        std::to_string(static_cast<long long>(pid)) + "/exe";
    struct stat actual {};
    if (::stat(exe_path.c_str(), &actual) != 0) {
        int saved = errno;
        if (saved == ENOENT || saved == ESRCH)
            return false;
        unverified = true;
        set_diag(detail, "pid_exe_stat", saved);
        return false;
    }
    if (!S_ISREG(actual.st_mode)) {
        unverified = true;
        set_diag(detail, "pid_exe_type", 0);
        return false;
    }
    if (script) {
        struct stat interpreter {};
        if (!script_interpreter_stat(binary, interpreter)) {
            unverified = true;
            set_diag(detail, "pid_interpreter", 0);
            return false;
        }
        return actual.st_dev == interpreter.st_dev &&
               actual.st_ino == interpreter.st_ino &&
               actual.st_uid == interpreter.st_uid;
    }
    return actual.st_dev == expected.st_dev &&
           actual.st_ino == expected.st_ino &&
           actual.st_uid == expected.st_uid;
}

inline bool cmdline_contains_path(pid_t pid, const fs::path& binary,
                                  bool& unverified,
                                  std::string* detail = nullptr)
{
    unverified = false;
    std::string path = "/proc/" +
        std::to_string(static_cast<long long>(pid)) + "/cmdline";
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) {
        int saved = errno;
        if (saved == ENOENT || saved == ESRCH)
            return false;
        unverified = true;
        set_diag(detail, "cmdline_open", saved);
        return false;
    }
    std::string data;
    char buffer[4096];
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0) {
            int saved = errno;
            ::close(fd);
            if (saved == ENOENT || saved == ESRCH)
                return false;
            unverified = true;
            set_diag(detail, "cmdline_read", saved);
            return false;
        }
        if (n == 0)
            break;
        data.append(buffer, static_cast<size_t>(n));
        if (data.size() > 128 * 1024) {
            ::close(fd);
            unverified = true;
            set_diag(detail, "cmdline_size", 0);
            return false;
        }
    }
    ::close(fd);
    std::string expected = binary.string();
    size_t start = 0;
    while (start < data.size()) {
        size_t end = data.find('\0', start);
        if (end == std::string::npos)
            end = data.size();
        if (data.compare(start, end - start, expected) == 0)
            return true;
        start = end + 1;
    }
    return false;
}

inline ScanState scan_binary_processes(const fs::path& binary,
                                       pid_t ignore_pid = 0,
                                       const fs::path& trusted_lib_dir = {},
                                       std::string* detail = nullptr)
{
    struct stat expected {};
    bool script = false;
    if (!binary_identity(binary, expected, script, trusted_lib_dir, detail))
        return ScanState::Unverified;
    DIR* dir = ::opendir("/proc");
    if (!dir) {
        set_diag(detail, "proc_open", errno);
        return ScanState::Unverified;
    }
    bool found = false;
    while (dirent* entry = ::readdir(dir)) {
        const char* name = entry->d_name;
        if (!name || !*name)
            continue;
        long long parsed = 0;
        bool digits = true;
        for (const char* p = name; *p; ++p) {
            if (!std::isdigit(static_cast<unsigned char>(*p))) {
                digits = false;
                break;
            }
            parsed = parsed * 10 + (*p - '0');
            if (parsed > INT_MAX) {
                digits = false;
                break;
            }
        }
        if (!digits || parsed <= 1)
            continue;
        pid_t pid = static_cast<pid_t>(parsed);
        if (pid == ::getpid() || pid == ignore_pid)
            continue;
        std::string proc_path = std::string("/proc/") + name;
        struct stat proc_st {};
        if (::lstat(proc_path.c_str(), &proc_st) != 0) {
            int saved = errno;
            if (saved == ENOENT || saved == ESRCH)
                continue;
            ::closedir(dir);
            set_diag(detail, "proc_lstat", saved);
            return ScanState::Unverified;
        }
        if (!S_ISDIR(proc_st.st_mode) || proc_st.st_uid != ::geteuid())
            continue;
        std::string exe_path = proc_path + "/exe";
        struct stat exe_st {};
        if (::stat(exe_path.c_str(), &exe_st) != 0) {
            int saved = errno;
            if (saved == ENOENT || saved == ESRCH)
                continue;
            ::closedir(dir);
            set_diag(detail, "proc_exe_stat", saved);
            return ScanState::Unverified;
        }
        if (script) {
            bool cmd_unverified = false;
            bool matches = cmdline_contains_path(pid, binary,
                                                 cmd_unverified, detail);
            if (cmd_unverified) {
                ::closedir(dir);
                return ScanState::Unverified;
            }
            if (matches) {
                found = true;
                break;
            }
            continue;
        }
        if (!S_ISREG(exe_st.st_mode))
            continue;
        if (exe_st.st_dev == expected.st_dev &&
            exe_st.st_ino == expected.st_ino &&
            exe_st.st_uid == expected.st_uid) {
            found = true;
            break;
        }
    }
    ::closedir(dir);
    return found ? ScanState::Present : ScanState::Absent;
}

}

#endif
