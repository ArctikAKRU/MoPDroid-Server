#ifndef LOA_COMPANION_DB_LEASE_HPP
#define LOA_COMPANION_DB_LEASE_HPP

#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <filesystem>
#include <string>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>

#include "companion_diag.hpp"

namespace loa_db_lease {
namespace fs = std::filesystem;

inline fs::path lease_path(const fs::path& run_dir)
{
    return run_dir / ".mariadb.lease";
}

inline bool same_file(const struct stat& a, const struct stat& b)
{
    return a.st_dev == b.st_dev && a.st_ino == b.st_ino &&
           a.st_mode == b.st_mode && a.st_uid == b.st_uid &&
           a.st_gid == b.st_gid && a.st_nlink == b.st_nlink;
}

inline void set_diag(std::string* detail, const char* stage, int error = 0)
{
    if (detail)
        *detail = loa_diag::stage_errno(stage, error);
}

inline bool safe_parent(int dirfd, const fs::path& run_dir, struct stat& out,
                        std::string* detail = nullptr)
{
    struct stat opened {};
    if (::fstat(dirfd, &opened) != 0) {
        set_diag(detail, "lease_parent_fstat", errno);
        return false;
    }
    if (!S_ISDIR(opened.st_mode)) {
        set_diag(detail, "lease_parent_type", 0);
        return false;
    }
    if (opened.st_uid != ::geteuid()) {
        set_diag(detail, "lease_parent_owner", 0);
        return false;
    }
    if ((opened.st_mode & 0077) != 0) {
        set_diag(detail, "lease_parent_mode", 0);
        return false;
    }
    struct stat path_st {};
    if (::lstat(run_dir.c_str(), &path_st) != 0) {
        set_diag(detail, "lease_parent_lstat", errno);
        return false;
    }
    if (S_ISLNK(path_st.st_mode) || !S_ISDIR(path_st.st_mode)) {
        set_diag(detail, "lease_parent_type", 0);
        return false;
    }
    if (path_st.st_uid != ::geteuid() ||
        path_st.st_dev != opened.st_dev ||
        path_st.st_ino != opened.st_ino) {
        set_diag(detail, "lease_parent_identity", 0);
        return false;
    }
    out = opened;
    return true;
}

struct Guard {
    int fd = -1;

    Guard() = default;
    Guard(const Guard&) = delete;
    Guard& operator=(const Guard&) = delete;
    ~Guard() { release(); }

    bool held() const { return fd >= 0; }

    void release()
    {
        if (fd >= 0) {
            ::close(fd);
            fd = -1;
        }
    }

    bool inherit_for_child()
    {
        if (fd < 0)
            return false;
        return ::fcntl(fd, F_SETFD, 0) == 0;
    }
};

enum class AcquireState { Exclusive, Created, Absent, Busy, Unsafe, Unavailable };

inline AcquireState acquire_existing(const fs::path& run_dir, Guard& guard,
                                     bool create,
                                     std::string* detail = nullptr)
{
    guard.release();
    if (run_dir.empty()) {
        set_diag(detail, "lease_run_dir_empty", EINVAL);
        return AcquireState::Unsafe;
    }
    int dirfd = ::open(run_dir.c_str(),
                       O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (dirfd < 0) {
        set_diag(detail, "lease_run_dir_open", errno);
        return AcquireState::Unsafe;
    }
    struct stat parent_st {};
    if (!safe_parent(dirfd, run_dir, parent_st, detail)) {
        ::close(dirfd);
        return AcquireState::Unsafe;
    }
    const char* name = ".mariadb.lease";
    const int flags = O_RDWR | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK;
    bool created = false;
    int fd = ::openat(dirfd, name, flags);
    if (fd < 0 && create && errno == ENOENT) {
        fd = ::openat(dirfd, name, flags | O_CREAT | O_EXCL, 0600);
        if (fd >= 0)
            created = true;
        else if (errno == EEXIST)
            fd = ::openat(dirfd, name, flags);
    }
    if (fd < 0) {
        int saved = errno;
        ::close(dirfd);
        if (saved == ENOENT && !create)
            return AcquireState::Absent;
        set_diag(detail, "lease_open", saved);
        if (saved == ELOOP || saved == EACCES || saved == EPERM)
            return AcquireState::Unsafe;
        return AcquireState::Unavailable;
    }
    struct stat opened {};
    if (::fstat(fd, &opened) != 0) {
        int saved = errno;
        ::close(fd);
        ::close(dirfd);
        set_diag(detail, "lease_fstat", saved);
        return AcquireState::Unsafe;
    }
    if (!S_ISREG(opened.st_mode) || opened.st_uid != ::geteuid() ||
        opened.st_nlink != 1 || (opened.st_mode & 0077) != 0) {
        ::close(fd);
        ::close(dirfd);
        set_diag(detail, "lease_mode", 0);
        return AcquireState::Unsafe;
    }
    struct stat path_st {};
    if (::fstatat(dirfd, name, &path_st, AT_SYMLINK_NOFOLLOW) != 0) {
        int saved = errno;
        ::close(fd);
        ::close(dirfd);
        set_diag(detail, "lease_restat", saved);
        return AcquireState::Unsafe;
    }
    if (!S_ISREG(path_st.st_mode) || !same_file(opened, path_st)) {
        ::close(fd);
        ::close(dirfd);
        set_diag(detail, "lease_identity", 0);
        return AcquireState::Unsafe;
    }
    if (::flock(fd, LOCK_EX | LOCK_NB) != 0) {
        int saved = errno;
        ::close(fd);
        ::close(dirfd);
        set_diag(detail, "lease_flock", saved);
        if (saved == EWOULDBLOCK || saved == EAGAIN)
            return AcquireState::Busy;
        return AcquireState::Unavailable;
    }
    struct stat after {};
    if (::fstatat(dirfd, name, &after, AT_SYMLINK_NOFOLLOW) != 0) {
        int saved = errno;
        ::close(fd);
        ::close(dirfd);
        set_diag(detail, "lease_after_restat", saved);
        return AcquireState::Unsafe;
    }
    if (!same_file(opened, after)) {
        ::close(fd);
        ::close(dirfd);
        set_diag(detail, "lease_changed", 0);
        return AcquireState::Unsafe;
    }
    struct stat parent_after {};
    if (!safe_parent(dirfd, run_dir, parent_after, detail) ||
        parent_after.st_dev != parent_st.st_dev ||
        parent_after.st_ino != parent_st.st_ino) {
        ::close(fd);
        ::close(dirfd);
        set_diag(detail, "lease_parent_changed", 0);
        return AcquireState::Unsafe;
    }
    if (create && ::fchmod(fd, 0600) != 0) {
        int saved = errno;
        ::close(fd);
        ::close(dirfd);
        set_diag(detail, "lease_chmod", saved);
        return AcquireState::Unavailable;
    }
    ::close(dirfd);
    guard.fd = fd;
    return created ? AcquireState::Created : AcquireState::Exclusive;
}

inline std::string acquire_error(AcquireState state)
{
    switch (state) {
    case AcquireState::Busy:
        return "RECOVERY_DB_IN_USE";
    case AcquireState::Unsafe:
        return "RECOVERY_LOCK_UNSAFE";
    case AcquireState::Unavailable:
        return "RECOVERY_LOCK_UNAVAILABLE";
    default:
        return "";
    }
}

inline std::string acquire_for_cleanup(const fs::path& run_dir, Guard& guard,
                                       bool& legacy_absent,
                                       std::string* detail = nullptr)
{
    legacy_absent = false;
    AcquireState state = acquire_existing(run_dir, guard, false, detail);
    if (state == AcquireState::Exclusive ||
        state == AcquireState::Created)
        return "";
    if (state == AcquireState::Absent) {
        legacy_absent = true;
        return "";
    }
    return acquire_error(state);
}

inline std::string create_for_launch(const fs::path& run_dir, Guard& guard,
                                     std::string* detail = nullptr,
                                     bool* created = nullptr)
{
    if (created)
        *created = false;
    AcquireState state = acquire_existing(run_dir, guard, true, detail);
    if (state == AcquireState::Created) {
        if (created)
            *created = true;
        return "";
    }
    if (state == AcquireState::Exclusive)
        return "";
    return acquire_error(state);
}

inline bool lease_held(const fs::path& run_dir)
{
    Guard guard;
    AcquireState state = acquire_existing(run_dir, guard, false);
    if (state == AcquireState::Exclusive ||
        state == AcquireState::Created) {
        guard.release();
        return false;
    }
    return state == AcquireState::Busy;
}

} // namespace loa_db_lease

#endif
