#ifndef SUPERVISED_LISTENER_PROTOCOL_H
#define SUPERVISED_LISTENER_PROTOCOL_H

#include <arpa/inet.h>
#include <cerrno>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <string>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

namespace loa_listener
{
    constexpr char const* kSupervisedEnv = "LOA_SUPERVISED_LISTENERS";
    constexpr char const* kProofFdEnv = "LOA_LISTENER_PROOF_FD";
    constexpr char const* kRoleEnv = "LOA_LISTENER_ROLE";
    constexpr char const* kGenerationEnv = "LOA_LISTENER_GENERATION";
    constexpr char const* kChallengeEnv = "LOA_LISTENER_CHALLENGE";
    constexpr char const* kPortEnv = "LOA_LISTENER_PORT";
    constexpr char const* kVerifySocketName = "listener-verify.sock";

    constexpr uint32_t kVersion = 1;
    constexpr size_t kHexLen = 32;
    constexpr int kHandshakeTimeoutMs = 15000;
    constexpr int kVerifyTimeoutMs = 1500;

    enum MessageType : uint32_t
    {
        MsgAdopt = 1,
        MsgProof = 2,
        MsgVerify = 3
    };

    enum Role : uint32_t
    {
        RoleNone = 0,
        RoleAuth = 1,
        RoleWorld = 2
    };

    struct Frame
    {
        char magic[8];
        uint32_t version;
        uint32_t type;
        uint32_t role;
        uint32_t port;
        char generation[kHexLen];
        char nonce[kHexLen];
    };

    static_assert(sizeof(Frame) == 88, "unexpected protocol frame size");

    inline char const* kMagic()
    {
        return "LOASN001";
    }

    inline Role RoleFromName(char const* name)
    {
        if (!name)
            return RoleNone;
        if (std::strcmp(name, "auth") == 0)
            return RoleAuth;
        if (std::strcmp(name, "world") == 0)
            return RoleWorld;
        return RoleNone;
    }

    inline char const* RoleName(Role role)
    {
        if (role == RoleAuth)
            return "auth";
        if (role == RoleWorld)
            return "world";
        return "none";
    }

    inline bool IsHex32(char const* value)
    {
        if (!value)
            return false;
        for (size_t i = 0; i < kHexLen; ++i)
        {
            char c = value[i];
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') ||
                  (c >= 'A' && c <= 'F')))
                return false;
        }
        return true;
    }

    inline bool IsHex32Text(std::string const& value)
    {
        if (value.size() != kHexLen)
            return false;
        for (char c : value)
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') ||
                  (c >= 'A' && c <= 'F')))
                return false;
        return true;
    }

    inline void FillFrame(Frame& frame, MessageType type, Role role, uint16_t port,
                          std::string const& generation, std::string const& nonce)
    {
        std::memset(&frame, 0, sizeof(frame));
        std::memcpy(frame.magic, kMagic(), 8);
        frame.version = kVersion;
        frame.type = static_cast<uint32_t>(type);
        frame.role = static_cast<uint32_t>(role);
        frame.port = port;
        if (generation.size() == kHexLen)
            std::memcpy(frame.generation, generation.data(), kHexLen);
        if (nonce.size() == kHexLen)
            std::memcpy(frame.nonce, nonce.data(), kHexLen);
    }

    inline std::string FrameGeneration(Frame const& frame)
    {
        return std::string(frame.generation, frame.generation + kHexLen);
    }

    inline std::string FrameNonce(Frame const& frame)
    {
        return std::string(frame.nonce, frame.nonce + kHexLen);
    }

    inline bool ValidateFrameHeader(Frame const& frame, std::string& error)
    {
        if (std::memcmp(frame.magic, kMagic(), 8) != 0)
        {
            error = "BAD_MAGIC";
            return false;
        }
        if (frame.version != kVersion)
        {
            error = "BAD_VERSION";
            return false;
        }
        if (frame.role != RoleAuth && frame.role != RoleWorld)
        {
            error = "BAD_ROLE";
            return false;
        }
        if (frame.port < 1 || frame.port > 65535)
        {
            error = "BAD_PORT";
            return false;
        }
        if (!IsHex32(frame.generation) || !IsHex32(frame.nonce))
        {
            error = "BAD_TOKEN";
            return false;
        }
        return true;
    }

    inline bool RandomHex(std::string& output)
    {
        unsigned char bytes[16];
        int fd = ::open("/dev/urandom", O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
        if (fd < 0)
            return false;
        size_t done = 0;
        while (done < sizeof(bytes))
        {
            ssize_t n = ::read(fd, bytes + done, sizeof(bytes) - done);
            if (n < 0 && errno == EINTR)
                continue;
            if (n <= 0)
            {
                ::close(fd);
                return false;
            }
            done += static_cast<size_t>(n);
        }
        ::close(fd);
        static char const digits[] = "0123456789abcdef";
        output.resize(kHexLen);
        for (size_t i = 0; i < sizeof(bytes); ++i)
        {
            output[i * 2] = digits[bytes[i] >> 4];
            output[i * 2 + 1] = digits[bytes[i] & 0x0f];
        }
        return true;
    }

    inline bool EnablePassCred(int fd)
    {
        int one = 1;
        return ::setsockopt(fd, SOL_SOCKET, SO_PASSCRED, &one, sizeof(one)) == 0;
    }

    struct PeerCred
    {
        pid_t pid = -1;
        uid_t uid = static_cast<uid_t>(-1);
        gid_t gid = static_cast<gid_t>(-1);
        bool valid = false;
    };

    inline bool WaitFd(int fd, short events, int timeout_ms)
    {
        auto deadline = std::chrono::steady_clock::now() +
                        std::chrono::milliseconds(timeout_ms);
        for (;;)
        {
            auto remaining = std::chrono::duration_cast<std::chrono::milliseconds>(
                deadline - std::chrono::steady_clock::now());
            int wait_ms = remaining.count() < 0 ? 0 : static_cast<int>(remaining.count());
            pollfd pfd {};
            pfd.fd = fd;
            pfd.events = events;
            int prc = ::poll(&pfd, 1, wait_ms);
            if (prc < 0)
            {
                if (errno == EINTR)
                    continue;
                return false;
            }
            if (prc == 0)
                return false;
            if (pfd.revents & POLLNVAL)
                return false;
            if (pfd.revents & events)
                return true;
            if (pfd.revents & (POLLERR | POLLHUP))
                return false;
        }
    }

    inline bool SendFrame(int fd, Frame const& frame, int pass_fd, int timeout_ms,
                          std::string& error)
    {
        if (!WaitFd(fd, POLLOUT, timeout_ms))
        {
            error = "SEND_TIMEOUT";
            return false;
        }
        iovec iov {};
        iov.iov_base = const_cast<Frame*>(&frame);
        iov.iov_len = sizeof(frame);
        alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int)) +
                                     CMSG_SPACE(sizeof(struct ucred))] {};
        msghdr msg {};
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = control;
        msg.msg_controllen = sizeof(control);
        cmsghdr* cmsg = CMSG_FIRSTHDR(&msg);
        if (pass_fd >= 0)
        {
            cmsg->cmsg_level = SOL_SOCKET;
            cmsg->cmsg_type = SCM_RIGHTS;
            cmsg->cmsg_len = CMSG_LEN(sizeof(int));
            std::memcpy(CMSG_DATA(cmsg), &pass_fd, sizeof(int));
            cmsg = CMSG_NXTHDR(&msg, cmsg);
        }
        cmsg->cmsg_level = SOL_SOCKET;
        cmsg->cmsg_type = SCM_CREDENTIALS;
        cmsg->cmsg_len = CMSG_LEN(sizeof(struct ucred));
        struct ucred cred {};
        cred.pid = ::getpid();
        cred.uid = ::getuid();
        cred.gid = ::getgid();
        std::memcpy(CMSG_DATA(cmsg), &cred, sizeof(cred));
        if (pass_fd >= 0)
            msg.msg_controllen = CMSG_SPACE(sizeof(int)) + CMSG_SPACE(sizeof(struct ucred));
        else
            msg.msg_controllen = CMSG_SPACE(sizeof(struct ucred));
        for (;;)
        {
            ssize_t n = ::sendmsg(fd, &msg, MSG_NOSIGNAL);
            if (n < 0 && errno == EINTR)
                continue;
            if (n < 0)
            {
                error = errno == EPIPE || errno == ECONNRESET ? "CHANNEL_CLOSED" : "SEND_FAILED";
                return false;
            }
            if (n != static_cast<ssize_t>(sizeof(frame)))
            {
                error = "SEND_TRUNCATED";
                return false;
            }
            return true;
        }
    }

    inline void CloseControlRights(msghdr const& msg)
    {
        if (!msg.msg_control || msg.msg_controllen < CMSG_LEN(0))
            return;
        char const* base = static_cast<char const*>(msg.msg_control);
        size_t total = static_cast<size_t>(msg.msg_controllen);
        size_t offset = 0;
        while (offset + CMSG_LEN(0) <= total)
        {
            cmsghdr const* cmsg = reinterpret_cast<cmsghdr const*>(base + offset);
            if (cmsg->cmsg_len < CMSG_LEN(0))
                break;
            size_t available = total - offset;
            size_t step = (static_cast<size_t>(cmsg->cmsg_len) +
                           sizeof(size_t) - 1) & ~(sizeof(size_t) - 1);
            if (step < CMSG_LEN(0) || step > available)
                step = available;
            if (cmsg->cmsg_level == SOL_SOCKET &&
                cmsg->cmsg_type == SCM_RIGHTS)
            {
                size_t payload = static_cast<size_t>(cmsg->cmsg_len) - CMSG_LEN(0);
                if (payload > available - CMSG_LEN(0))
                    payload = available - CMSG_LEN(0);
                for (size_t fd_offset = 0;
                     fd_offset + sizeof(int) <= payload;
                     fd_offset += sizeof(int))
                {
                    int fd = -1;
                    std::memcpy(&fd, CMSG_DATA(cmsg) + fd_offset, sizeof(int));
                    if (fd >= 0)
                        ::close(fd);
                }
            }
            if (step == 0)
                break;
            offset += step;
        }
    }

    inline bool FailRecv(msghdr const& msg, int& received_fd,
                         std::string& error, char const* code)
    {
        CloseControlRights(msg);
        received_fd = -1;
        error = code;
        return false;
    }

    inline bool RecvFrame(int fd, Frame& frame, int& received_fd, PeerCred& peer,
                          bool expect_fd, int timeout_ms, std::string& error)
    {
        received_fd = -1;
        peer = PeerCred{};
        if (!WaitFd(fd, POLLIN, timeout_ms))
        {
            error = "RECV_TIMEOUT";
            return false;
        }
        iovec iov {};
        iov.iov_base = &frame;
        iov.iov_len = sizeof(frame);
        alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int)) +
                                     CMSG_SPACE(sizeof(struct ucred))] {};
        msghdr msg {};
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = control;
        msg.msg_controllen = sizeof(control);
        ssize_t n;
        for (;;)
        {
            n = ::recvmsg(fd, &msg, MSG_CMSG_CLOEXEC);
            if (n < 0 && errno == EINTR)
                continue;
            break;
        }
        if (n <= 0)
        {
            error = n == 0 ? "CHANNEL_EOF" : "RECV_FAILED";
            return false;
        }
        if (n != static_cast<ssize_t>(sizeof(frame)))
            return FailRecv(msg, received_fd, error, "RECV_LENGTH");
        if (msg.msg_flags & MSG_CTRUNC)
            return FailRecv(msg, received_fd, error, "CONTROL_TRUNCATED");
        if (msg.msg_flags & MSG_TRUNC)
            return FailRecv(msg, received_fd, error, "MESSAGE_TRUNCATED");
        int fd_count = 0;
        int cred_count = 0;
        for (cmsghdr* cmsg = CMSG_FIRSTHDR(&msg); cmsg;
             cmsg = CMSG_NXTHDR(&msg, cmsg))
        {
            if (cmsg->cmsg_level != SOL_SOCKET)
                return FailRecv(msg, received_fd, error, "UNEXPECTED_CONTROL_LEVEL");
            if (cmsg->cmsg_type == SCM_RIGHTS)
            {
                if (cmsg->cmsg_len != CMSG_LEN(sizeof(int)) || fd_count != 0)
                    return FailRecv(msg, received_fd, error, "BAD_RIGHTS_COUNT");
                std::memcpy(&received_fd, CMSG_DATA(cmsg), sizeof(int));
                ++fd_count;
            }
            else if (cmsg->cmsg_type == SCM_CREDENTIALS)
            {
                if (cmsg->cmsg_len != CMSG_LEN(sizeof(struct ucred)) ||
                    cred_count != 0)
                    return FailRecv(msg, received_fd, error, "BAD_CREDENTIALS");
                struct ucred raw {};
                std::memcpy(&raw, CMSG_DATA(cmsg), sizeof(raw));
                peer.pid = raw.pid;
                peer.uid = raw.uid;
                peer.gid = raw.gid;
                peer.valid = true;
                ++cred_count;
            }
            else
                return FailRecv(msg, received_fd, error, "UNEXPECTED_CONTROL_TYPE");
        }
        if (!peer.valid || cred_count != 1)
            return FailRecv(msg, received_fd, error, "MISSING_CREDENTIALS");
        if (expect_fd)
        {
            if (fd_count != 1 || received_fd < 0)
                return FailRecv(msg, received_fd, error, "MISSING_LISTENER_FD");
        }
        else if (fd_count != 0)
            return FailRecv(msg, received_fd, error, "UNEXPECTED_LISTENER_FD");
        return true;
    }

    constexpr char const* kLoopbackAddress = "127.0.0.1";

    // One exact IPv4 address in its usual spelling: this device, or an address
    // of a private network (RFC 1918). Never a wildcard or a public address.
    inline bool ParseListenerAddress(std::string const& text, in_addr& address)
    {
        in_addr parsed {};
        char spelled[INET_ADDRSTRLEN] {};
        if (::inet_pton(AF_INET, text.c_str(), &parsed) != 1 ||
            !::inet_ntop(AF_INET, &parsed, spelled, sizeof(spelled)) ||
            text != spelled)
            return false;
        uint32_t value = ntohl(parsed.s_addr);
        bool allowed = value == INADDR_LOOPBACK || (value >> 24) == 10 ||
                       (value >> 20) == 0xac1 || (value >> 16) == 0xc0a8;
#if !defined(__ANDROID__)
        // Stands for a local network on test hosts that have none.
        allowed = allowed || value == INADDR_LOOPBACK + 1;
#endif
        if (!allowed)
            return false;
        address = parsed;
        return true;
    }

    struct SocketIdentity
    {
        uint64_t dev = 0;
        uint64_t ino = 0;
        uint64_t cookie = 0;
        bool has_cookie = false;
    };

    inline bool SameIdentity(SocketIdentity const& left, SocketIdentity const& right)
    {
        if (left.dev != right.dev || left.ino != right.ino)
            return false;
        if (left.has_cookie != right.has_cookie)
            return false;
        return !left.has_cookie || left.cookie == right.cookie;
    }

    inline bool GetIntSockOpt(int fd, int level, int option, int& value)
    {
        socklen_t len = sizeof(value);
        value = -1;
        return ::getsockopt(fd, level, option, &value, &len) == 0 &&
               len == sizeof(value);
    }

    inline bool ValidateListenerFd(int fd, std::string const& expected_ip,
                                   uint16_t expected_port, SocketIdentity* identity,
                                   std::string& error)
    {
        if (fd < 0)
        {
            error = "INVALID_FD";
            return false;
        }
        in_addr expected_address {};
        if (!ParseListenerAddress(expected_ip, expected_address))
        {
            error = "BAD_EXPECTED_ADDRESS";
            return false;
        }
        if (expected_port == 0)
        {
            error = "BAD_EXPECTED_PORT";
            return false;
        }
        struct stat st {};
        if (::fstat(fd, &st) != 0 || !S_ISSOCK(st.st_mode))
        {
            error = "NOT_SOCKET";
            return false;
        }
        int domain = -1;
        int type = -1;
        int protocol = -1;
        int accepting = 0;
        if (!GetIntSockOpt(fd, SOL_SOCKET, SO_DOMAIN, domain) ||
            domain != AF_INET)
        {
            error = "NOT_TCP_AF_INET";
            return false;
        }
        if (!GetIntSockOpt(fd, SOL_SOCKET, SO_TYPE, type) ||
            type != SOCK_STREAM)
        {
            error = "NOT_STREAM";
            return false;
        }
        if (!GetIntSockOpt(fd, SOL_SOCKET, SO_PROTOCOL, protocol) ||
            protocol != IPPROTO_TCP)
        {
            error = "NOT_TCP_PROTOCOL";
            return false;
        }
        if (!GetIntSockOpt(fd, SOL_SOCKET, SO_ACCEPTCONN, accepting) ||
            accepting != 1)
        {
            error = "NOT_LISTENING";
            return false;
        }
#ifdef SO_REUSEPORT
        int reuse_port = -1;
        if (!GetIntSockOpt(fd, SOL_SOCKET, SO_REUSEPORT, reuse_port))
        {
            error = "REUSEPORT_UNREADABLE";
            return false;
        }
        if (reuse_port != 0)
        {
            error = "REUSEPORT_SET";
            return false;
        }
#endif
        sockaddr_storage bound {};
        socklen_t bound_len = sizeof(bound);
        std::memset(&bound, 0, sizeof(bound));
        if (::getsockname(fd, reinterpret_cast<sockaddr*>(&bound), &bound_len) != 0)
        {
            error = "GETSOCKNAME_FAILED";
            return false;
        }
        if (bound_len != sizeof(sockaddr_in) || bound.ss_family != AF_INET)
        {
            error = "WRONG_BOUND_FAMILY";
            return false;
        }
        sockaddr_in const* addr = reinterpret_cast<sockaddr_in const*>(&bound);
        if (addr->sin_addr.s_addr != expected_address.s_addr)
        {
            error = expected_ip == kLoopbackAddress ? "NON_LOOPBACK_BIND" :
                                                      "WRONG_BOUND_ADDRESS";
            return false;
        }
        if (ntohs(addr->sin_port) != expected_port)
        {
            error = "WRONG_PORT";
            return false;
        }
        if (identity)
        {
            identity->dev = static_cast<uint64_t>(st.st_dev);
            identity->ino = static_cast<uint64_t>(st.st_ino);
#ifdef SO_COOKIE
            uint64_t cookie = 0;
            socklen_t cookie_len = sizeof(cookie);
            if (::getsockopt(fd, SOL_SOCKET, SO_COOKIE, &cookie, &cookie_len) == 0 &&
                cookie_len == sizeof(cookie))
            {
                identity->cookie = cookie;
                identity->has_cookie = true;
            }
#endif
            if (identity->ino == 0)
            {
                error = "SOCKET_IDENTITY_UNAVAILABLE";
                return false;
            }
        }
        return true;
    }
}

#endif
