#ifndef LOA_COMPANION_SOCKET_GUARD_HPP
#define LOA_COMPANION_SOCKET_GUARD_HPP

#include <cerrno>
#include <cctype>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <filesystem>
#include <fstream>
#include <poll.h>
#include <sstream>
#include <string>
#include <vector>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <unistd.h>

#include "companion_diag.hpp"
#include "companion_db_lease.hpp"

namespace loa_socket_guard {
namespace fs = std::filesystem;

inline std::string normalized_path(const fs::path& path)
{
    std::string text = path.lexically_normal().string();
    while (text.size() > 1 && text.back() == '/')
        text.pop_back();
    return text;
}

inline bool parse_proc_pid(const char* text, pid_t& pid)
{
    if (!text || !*text)
        return false;
    long long value = 0;
    for (const unsigned char* p =
             reinterpret_cast<const unsigned char*>(text); *p; ++p) {
        if (!std::isdigit(*p))
            return false;
        value = value * 10 + (*p - '0');
        if (value > 2147483647LL)
            return false;
    }
    if (value <= 0)
        return false;
    pid = static_cast<pid_t>(value);
    return true;
}

inline std::string trim_spaces(const std::string& text)
{
    size_t start = 0;
    size_t end = text.size();
    while (start < end &&
           (text[start] == ' ' || text[start] == '\t' ||
            text[start] == '\r' || text[start] == '\n'))
        ++start;
    while (end > start &&
           (text[end - 1] == ' ' || text[end - 1] == '\t' ||
            text[end - 1] == '\r' || text[end - 1] == '\n'))
        --end;
    return text.substr(start, end - start);
}

inline void set_diag(std::string* detail, const char* stage, int error = 0)
{
    if (detail)
        *detail = loa_diag::stage_errno(stage, error);
}

inline std::string socket_holders(const fs::path& socket_path,
                                  bool* table_available = nullptr,
                                  std::string* detail = nullptr)
{
    if (table_available)
        *table_available = true;
    int table_fd = ::open("/proc/net/unix", O_RDONLY | O_CLOEXEC);
    if (table_fd < 0) {
        int saved = errno;
        if (table_available)
            *table_available = false;
        set_diag(detail, "socket_proc_net_unix_open", saved);
        return "SOCKET_STATE_AMBIGUOUS";
    }
    FILE* table = ::fdopen(table_fd, "r");
    if (!table) {
        int saved = errno;
        ::close(table_fd);
        if (table_available)
            *table_available = false;
        set_diag(detail, "socket_proc_net_unix_fdopen", saved);
        return "SOCKET_STATE_AMBIGUOUS";
    }
    std::string wanted_path = socket_path.string();
    std::vector<std::string> wanted;
    char* raw_line = nullptr;
    size_t raw_cap = 0;
    ssize_t raw_len = 0;
    bool first_line = true;
    while ((raw_len = ::getline(&raw_line, &raw_cap, table)) >= 0) {
        std::string line(raw_line, static_cast<size_t>(raw_len));
        if (first_line) {
            first_line = false;
            continue;
        }
        std::istringstream stream(line);
        std::string num, ref, protocol, flags, type, state, inode;
        if (!(stream >> num >> ref >> protocol >> flags >> type >> state >>
              inode))
            continue;
        std::string path;
        std::getline(stream, path);
        path = trim_spaces(path);
        if (path != wanted_path)
            continue;
        if (!inode.empty() && inode.find_first_not_of("0123456789") ==
                std::string::npos)
            wanted.push_back("socket:[" + inode + "]");
    }
    int read_error = ferror(table) ? errno : 0;
    ::free(raw_line);
    ::fclose(table);
    if (read_error != 0) {
        set_diag(detail, "socket_proc_net_unix_read", read_error);
        return "SOCKET_STATE_AMBIGUOUS";
    }
    if (wanted.empty())
        return "";
    DIR* proc = ::opendir("/proc");
    if (!proc) {
        set_diag(detail, "socket_proc_open", errno);
        return "SOCKET_STATE_AMBIGUOUS";
    }
    std::string result;
    bool found_holder = false;
    struct dirent* entry = nullptr;
    while (result.empty() && (entry = ::readdir(proc)) != nullptr) {
        pid_t pid = 0;
        if (!parse_proc_pid(entry->d_name, pid))
            continue;
        std::string proc_dir = "/proc/" + std::string(entry->d_name);
        struct stat proc_st {};
        if (::lstat(proc_dir.c_str(), &proc_st) != 0) {
            int saved = errno;
            if (saved == ENOENT || saved == ESRCH)
                continue;
            set_diag(detail, "socket_proc_lstat", saved);
            result = "SOCKET_STATE_AMBIGUOUS";
            break;
        }
        if (proc_st.st_uid != ::geteuid())
            continue;
        std::string fd_dir = proc_dir + "/fd";
        DIR* fds = ::opendir(fd_dir.c_str());
        if (!fds) {
            int saved = errno;
            if (saved == ENOENT || saved == ESRCH)
                continue;
            set_diag(detail, "socket_fd_dir_open", saved);
            if (saved == EACCES || saved == EPERM)
                result = "SOCKET_ACCESS_DENIED";
            else
                result = "SOCKET_STATE_AMBIGUOUS";
            break;
        }
        struct dirent* fd_entry = nullptr;
        while (result.empty() &&
               (fd_entry = ::readdir(fds)) != nullptr) {
            if (fd_entry->d_name[0] == '.' &&
                (fd_entry->d_name[1] == '\0' ||
                 (fd_entry->d_name[1] == '.' &&
                  fd_entry->d_name[2] == '\0')))
                continue;
            std::string link = fd_dir + "/" + fd_entry->d_name;
            char target[160];
            ssize_t n = ::readlink(link.c_str(), target, sizeof(target) - 1);
            if (n < 0) {
                int saved = errno;
                if (saved == ENOENT || saved == ESRCH)
                    continue;
                set_diag(detail, "socket_fd_readlink", saved);
                if (saved == EACCES || saved == EPERM)
                    result = "SOCKET_ACCESS_DENIED";
                else
                    result = "SOCKET_STATE_AMBIGUOUS";
                break;
            }
            target[n] = '\0';
            std::string text(target, static_cast<size_t>(n));
            for (const std::string& holder : wanted) {
                if (holder == text) {
                    found_holder = true;
                    break;
                }
            }
            if (found_holder) {
                set_diag(detail, "socket_holder_match");
                result = "RECOVERY_DB_IN_USE";
                break;
            }
        }
        ::closedir(fds);
    }
    ::closedir(proc);
    if (result.empty() && !found_holder) {
        set_diag(detail, "socket_holder_ambiguous");
        result = "SOCKET_STATE_AMBIGUOUS";
    }
    return result;
}

inline std::string classify_connect_error(int error)
{
    switch (error) {
    case 0:
        return "RECOVERY_DB_IN_USE";
    case EAGAIN:
#if defined(EWOULDBLOCK) && EWOULDBLOCK != EAGAIN
    case EWOULDBLOCK:
#endif
        return "RECOVERY_DB_IN_USE";
    case ECONNREFUSED:
        return "";
    case EACCES:
    case EPERM:
        return "SOCKET_ACCESS_DENIED";
    case ENOENT:
    case ESRCH:
        return "SOCKET_CHANGED";
    case ENOTSOCK:
    case EPROTOTYPE:
        return "SOCKET_TYPE_UNSAFE";
    default:
        return "SOCKET_STATE_AMBIGUOUS";
    }
}

inline std::string probe_socket(const fs::path& path,
                                std::string* detail = nullptr)
{
    std::string text = path.string();
    sockaddr_un addr {};
    addr.sun_family = AF_UNIX;
    if (text.empty() || text.size() + 1 > sizeof(addr.sun_path)) {
        set_diag(detail, "socket_probe_path", ENAMETOOLONG);
        return "SOCKET_TYPE_UNSAFE";
    }
    std::memcpy(addr.sun_path, text.c_str(), text.size() + 1);
    int fd = ::socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) {
        int saved = errno;
        set_diag(detail, "socket_probe_socket", saved);
        if (saved == EACCES || saved == EPERM)
            return "SOCKET_ACCESS_DENIED";
        return "SOCKET_STATE_AMBIGUOUS";
    }
    int rc = ::connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr));
    int error = rc == 0 ? 0 : errno;
    if (rc != 0 && error == EINPROGRESS) {
        pollfd pfd {fd, POLLOUT, 0};
        int prc = 0;
        do {
            prc = ::poll(&pfd, 1, 200);
        } while (prc < 0 && errno == EINTR);
        if (prc < 0) {
            int saved = errno;
            ::close(fd);
            set_diag(detail, "socket_probe_poll", saved);
            return "SOCKET_STATE_AMBIGUOUS";
        }
        if (prc == 0) {
            ::close(fd);
            set_diag(detail, "socket_probe_poll_timeout", ETIMEDOUT);
            return "SOCKET_STATE_AMBIGUOUS";
        }
        int socket_error = 0;
        socklen_t length = sizeof(socket_error);
        if (::getsockopt(fd, SOL_SOCKET, SO_ERROR, &socket_error, &length) != 0) {
            int saved = errno;
            ::close(fd);
            set_diag(detail, "socket_probe_getsockopt", saved);
            return "SOCKET_STATE_AMBIGUOUS";
        }
        error = socket_error;
    }
    ::close(fd);
    set_diag(detail, "socket_probe_connect", error);
    return classify_connect_error(error);
}

inline bool same_entry(const struct stat& a, const struct stat& b)
{
    return a.st_dev == b.st_dev && a.st_ino == b.st_ino &&
           a.st_mode == b.st_mode &&
           a.st_uid == b.st_uid && a.st_gid == b.st_gid &&
           a.st_nlink == b.st_nlink &&
           a.st_size == b.st_size &&
           a.st_ctim.tv_sec == b.st_ctim.tv_sec &&
           a.st_ctim.tv_nsec == b.st_ctim.tv_nsec;
}

inline bool parent_identity_matches(int dirfd, const fs::path& run_dir,
                                    struct stat& expected,
                                    std::string* detail = nullptr)
{
    struct stat opened {};
    if (::fstat(dirfd, &opened) != 0) {
        set_diag(detail, "socket_parent_fstat", errno);
        return false;
    }
    if (!S_ISDIR(opened.st_mode)) {
        set_diag(detail, "socket_parent_type", 0);
        return false;
    }
    if (opened.st_uid != ::geteuid()) {
        set_diag(detail, "socket_parent_owner", 0);
        return false;
    }
    if ((opened.st_mode & 0077) != 0) {
        set_diag(detail, "socket_parent_mode", 0);
        return false;
    }
    struct stat path_st {};
    if (::lstat(run_dir.c_str(), &path_st) != 0) {
        set_diag(detail, "socket_parent_lstat", errno);
        return false;
    }
    if (S_ISLNK(path_st.st_mode) || !S_ISDIR(path_st.st_mode)) {
        set_diag(detail, "socket_parent_type", 0);
        return false;
    }
    if (path_st.st_uid != ::geteuid() ||
        path_st.st_dev != opened.st_dev ||
        path_st.st_ino != opened.st_ino) {
        set_diag(detail, "socket_parent_identity", 0);
        return false;
    }
    expected = opened;
    return true;
}

inline std::string handle_stale_socket(const fs::path& socket_path,
                                       const fs::path& run_dir,
                                       bool remove_entry,
                                       bool* removed,
                                       int held_lease_fd = -1,
                                       bool legacy_absence_proven = false,
                                       std::string* detail = nullptr)
{
    if (removed)
        *removed = false;
    if (socket_path.empty() || run_dir.empty()) {
        set_diag(detail, "socket_path_empty", EINVAL);
        return "SOCKET_PARENT_UNSAFE";
    }
    if (normalized_path(socket_path.parent_path()) !=
        normalized_path(run_dir)) {
        set_diag(detail, "socket_path_parent", 0);
        return "SOCKET_PARENT_UNSAFE";
    }
    std::string name = socket_path.filename().string();
    if (name.empty() || name == "." || name == ".." ||
        name.find('/') != std::string::npos) {
        set_diag(detail, "socket_path_name", EINVAL);
        return "SOCKET_PARENT_UNSAFE";
    }
    int dirfd = ::open(run_dir.c_str(),
                       O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (dirfd < 0) {
        set_diag(detail, "socket_parent_open", errno);
        return "SOCKET_PARENT_UNSAFE";
    }
    struct stat parent_st {};
    if (!parent_identity_matches(dirfd, run_dir, parent_st, detail)) {
        ::close(dirfd);
        return "SOCKET_PARENT_UNSAFE";
    }
    loa_db_lease::Guard lease_guard;
    bool lease_backed = held_lease_fd >= 0;
    bool lease_absent = false;
    if (held_lease_fd >= 0) {
        if (::fcntl(held_lease_fd, F_GETFD) < 0) {
            set_diag(detail, "socket_held_lease_fcntl", errno);
            ::close(dirfd);
            return "SOCKET_STATE_AMBIGUOUS";
        }
        struct stat held_st {};
        struct stat lease_st {};
        if (::fstat(held_lease_fd, &held_st) != 0) {
            set_diag(detail, "socket_held_lease_fstat", errno);
            ::close(dirfd);
            return "SOCKET_STATE_AMBIGUOUS";
        }
        if (!S_ISREG(held_st.st_mode) ||
            held_st.st_uid != ::geteuid() || held_st.st_nlink != 1 ||
            (held_st.st_mode & 0077) != 0) {
            set_diag(detail, "socket_held_lease_mode", 0);
            ::close(dirfd);
            return "SOCKET_STATE_AMBIGUOUS";
        }
        if (::fstatat(dirfd, ".mariadb.lease", &lease_st,
                      AT_SYMLINK_NOFOLLOW) != 0) {
            set_diag(detail, "socket_lease_lstat", errno);
            ::close(dirfd);
            return "SOCKET_STATE_AMBIGUOUS";
        }
        if (!loa_db_lease::same_file(held_st, lease_st)) {
            set_diag(detail, "socket_lease_identity", 0);
            ::close(dirfd);
            return "SOCKET_STATE_AMBIGUOUS";
        }
    } else {
        loa_db_lease::AcquireState lease_state =
            loa_db_lease::acquire_existing(run_dir, lease_guard, false, detail);
        if (lease_state == loa_db_lease::AcquireState::Exclusive ||
            lease_state == loa_db_lease::AcquireState::Created) {
            lease_backed = true;
        } else if (lease_state == loa_db_lease::AcquireState::Busy) {
            ::close(dirfd);
            return "RECOVERY_DB_IN_USE";
        } else if (lease_state == loa_db_lease::AcquireState::Absent) {
            lease_absent = true;
        } else if (lease_state == loa_db_lease::AcquireState::Unsafe ||
                   lease_state == loa_db_lease::AcquireState::Unavailable) {
            ::close(dirfd);
            return "SOCKET_STATE_AMBIGUOUS";
        }
    }
    bool legacy_proof = !lease_backed && lease_absent &&
                        legacy_absence_proven;
    auto check_holders = [&]() -> std::string {
        bool table_available = true;
        std::string holder = socket_holders(socket_path, &table_available,
                                            detail);
        if (holder == "RECOVERY_DB_IN_USE")
            return holder;
        if (lease_backed)
            return "";
        if (legacy_proof) {
            if (!table_available)
                return "";
            return holder;
        }
        return holder;
    };
    struct stat before {};
    if (::fstatat(dirfd, name.c_str(), &before, AT_SYMLINK_NOFOLLOW) != 0) {
        int saved = errno;
        ::close(dirfd);
        if (saved == ENOENT)
            return "";
        set_diag(detail, "socket_lstat", saved);
        if (saved == EACCES || saved == EPERM)
            return "SOCKET_ACCESS_DENIED";
        return "SOCKET_STATE_AMBIGUOUS";
    }
    if (!S_ISSOCK(before.st_mode)) {
        set_diag(detail, "socket_type", 0);
        ::close(dirfd);
        return "SOCKET_TYPE_UNSAFE";
    }
    if (before.st_uid != ::geteuid() || before.st_nlink != 1) {
        set_diag(detail, "socket_owner", 0);
        ::close(dirfd);
        return "SOCKET_OWNER_UNSAFE";
    }
    std::string holder = check_holders();
    if (!holder.empty()) {
        ::close(dirfd);
        return holder;
    }
    std::string probe = probe_socket(socket_path, detail);
    if (!probe.empty()) {
        ::close(dirfd);
        return probe;
    }
    holder = check_holders();
    if (!holder.empty()) {
        ::close(dirfd);
        return holder;
    }
    struct stat after_probe {};
    if (::fstatat(dirfd, name.c_str(), &after_probe,
                  AT_SYMLINK_NOFOLLOW) != 0) {
        int saved = errno;
        ::close(dirfd);
        if (saved == ENOENT || saved == ESRCH)
            return "SOCKET_CHANGED";
        set_diag(detail, "socket_after_lstat", saved);
        if (saved == EACCES || saved == EPERM)
            return "SOCKET_ACCESS_DENIED";
        return "SOCKET_STATE_AMBIGUOUS";
    }
    if (!S_ISSOCK(after_probe.st_mode)) {
        set_diag(detail, "socket_after_type", 0);
        ::close(dirfd);
        return "SOCKET_TYPE_UNSAFE";
    }
    if (after_probe.st_uid != ::geteuid() || after_probe.st_nlink != 1) {
        set_diag(detail, "socket_after_owner", 0);
        ::close(dirfd);
        return "SOCKET_OWNER_UNSAFE";
    }
    if (!same_entry(before, after_probe)) {
        set_diag(detail, "socket_changed", 0);
        ::close(dirfd);
        return "SOCKET_CHANGED";
    }
    if (!parent_identity_matches(dirfd, run_dir, parent_st, detail)) {
        ::close(dirfd);
        return "SOCKET_PARENT_UNSAFE";
    }
    if (!remove_entry) {
        ::close(dirfd);
        return "";
    }
    if (::unlinkat(dirfd, name.c_str(), 0) != 0) {
        int saved = errno;
        ::close(dirfd);
        if (saved == ENOENT || saved == ESRCH)
            return "SOCKET_CHANGED";
        set_diag(detail, "socket_unlink", saved);
        if (saved == EACCES || saved == EPERM)
            return "SOCKET_ACCESS_DENIED";
        return "SOCKET_CLEANUP_FAILED";
    }
    struct stat absent {};
    if (::fstatat(dirfd, name.c_str(), &absent, AT_SYMLINK_NOFOLLOW) == 0) {
        set_diag(detail, "socket_present_after_unlink", 0);
        ::close(dirfd);
        return "SOCKET_CHANGED";
    }
    if (errno != ENOENT) {
        set_diag(detail, "socket_absent_lstat", errno);
        ::close(dirfd);
        return "SOCKET_CLEANUP_FAILED";
    }
    if (!parent_identity_matches(dirfd, run_dir, parent_st, detail)) {
        ::close(dirfd);
        return "SOCKET_PARENT_UNSAFE";
    }
    if (::fsync(dirfd) != 0 && errno != EINVAL && errno != EROFS) {
        set_diag(detail, "socket_parent_fsync", errno);
        ::close(dirfd);
        return "SOCKET_CLEANUP_FAILED";
    }
    ::close(dirfd);
    if (removed)
        *removed = true;
    return "";
}

inline std::string probe_stale_socket(const fs::path& socket_path,
                                      const fs::path& run_dir,
                                      int held_lease_fd = -1,
                                      bool legacy_absence_proven = false,
                                      std::string* detail = nullptr)
{
    return handle_stale_socket(socket_path, run_dir, false, nullptr,
                               held_lease_fd, legacy_absence_proven, detail);
}

inline std::string remove_stale_socket(const fs::path& socket_path,
                                       const fs::path& run_dir,
                                       bool* removed = nullptr,
                                       int held_lease_fd = -1,
                                       bool legacy_absence_proven = false,
                                       std::string* detail = nullptr)
{
    return handle_stale_socket(socket_path, run_dir, true, removed,
                               held_lease_fd, legacy_absence_proven, detail);
}

} // namespace loa_socket_guard

#endif
