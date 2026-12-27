#ifndef LOA_COMPANION_DIAG_HPP
#define LOA_COMPANION_DIAG_HPP

#include <cerrno>
#include <string>

namespace loa_diag {

inline const char* errno_token(int error)
{
    switch (error) {
    case 0: return "OK";
    case EACCES: return "EACCES";
    case EPERM: return "EPERM";
    case ENOENT: return "ENOENT";
    case ESRCH: return "ESRCH";
    case ELOOP: return "ELOOP";
    case ENOTDIR: return "ENOTDIR";
    case EISDIR: return "EISDIR";
    case EINVAL: return "EINVAL";
    case EBADF: return "EBADF";
    case EMFILE: return "EMFILE";
    case ENFILE: return "ENFILE";
    case ENOMEM: return "ENOMEM";
    case EIO: return "EIO";
    case EROFS: return "EROFS";
    case EAGAIN: return "EAGAIN";
    case ETIMEDOUT: return "ETIMEDOUT";
    case ECONNREFUSED: return "ECONNREFUSED";
    case ENOBUFS: return "ENOBUFS";
    case EOVERFLOW: return "EOVERFLOW";
    case ENAMETOOLONG: return "ENAMETOOLONG";
    case EEXIST: return "EEXIST";
    case EBUSY: return "EBUSY";
    case ENODEV: return "ENODEV";
    case ENXIO: return "ENXIO";
    case ENOTSOCK: return "ENOTSOCK";
    case EPROTOTYPE: return "EPROTOTYPE";
    default: return "ERRNO_OTHER";
    }
}

inline std::string stage_errno(const char* stage, int error)
{
    std::string out = "stage=";
    out += stage;
    out += " errno=";
    out += errno_token(error);
    if (error != 0 && error != EACCES && error != EPERM &&
        error != ENOENT && error != ESRCH && error != ELOOP &&
        error != ENOTDIR && error != EISDIR && error != EINVAL &&
        error != EBADF && error != EMFILE && error != ENFILE &&
        error != ENOMEM && error != EIO && error != EROFS &&
        error != EAGAIN && error != ETIMEDOUT && error != ECONNREFUSED &&
        error != ENOBUFS && error != EOVERFLOW &&
        error != ENAMETOOLONG && error != EEXIST && error != EBUSY &&
        error != ENODEV && error != ENXIO && error != ENOTSOCK &&
        error != EPROTOTYPE) {
        out += " numeric=";
        out += std::to_string(error);
    }
    return out;
}

inline std::string stage_only(const char* stage)
{
    std::string out = "stage=";
    out += stage;
    return out;
}

}

#endif
