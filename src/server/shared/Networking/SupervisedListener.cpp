#include "SupervisedListener.h"
#include "SupervisedListenerProtocol.h"

#include <cerrno>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

namespace
{
    bool ParseIntEnv(char const* name, int minimum, int maximum, int& value)
    {
        char const* raw = std::getenv(name);
        if (!raw || !*raw)
            return false;
        long result = 0;
        for (char const* p = raw; *p; ++p)
        {
            if (*p < '0' || *p > '9')
                return false;
            result = result * 10 + (*p - '0');
            if (result > maximum)
                return false;
        }
        if (result < minimum || result > maximum)
            return false;
        value = static_cast<int>(result);
        return true;
    }

    void CloseFd(int& fd)
    {
        if (fd >= 0)
        {
            ::close(fd);
            fd = -1;
        }
    }
}

SupervisedListener& SupervisedListener::Instance()
{
    static SupervisedListener instance;
    return instance;
}

bool SupervisedListener::IsRequiredOrConfigured()
{
#if defined(__ANDROID__)
    return true;
#else
    return std::getenv(loa_listener::kSupervisedEnv) != nullptr;
#endif
}

bool SupervisedListener::Adopt(std::string const& role, std::string const& expectedIp,
                               uint16_t expectedPort, int& asioFd, std::string& error)
{
    asioFd = -1;
    if (adopted_)
    {
        error = "DUPLICATE_ADOPTION";
        return false;
    }
    char const* enabled = std::getenv(loa_listener::kSupervisedEnv);
#if defined(__ANDROID__)
    if (!enabled || std::strcmp(enabled, "1") != 0)
    {
        error = "SUPERVISED_LISTENER_REQUIRED";
        return false;
    }
#else
    if (!enabled)
    {
        error = "SUPERVISED_LISTENER_NOT_CONFIGURED";
        return false;
    }
    if (std::strcmp(enabled, "1") != 0)
    {
        error = "SUPERVISED_LISTENER_CONFIG_INVALID";
        return false;
    }
#endif
    in_addr expectedAddress {};
    if (!loa_listener::ParseListenerAddress(expectedIp, expectedAddress) ||
        expectedPort == 0)
    {
        error = "INVALID_EXPECTED_ENDPOINT";
        return false;
    }
    loa_listener::Role expectedRole = loa_listener::RoleFromName(role.c_str());
    if (expectedRole == loa_listener::RoleNone)
    {
        error = "UNSUPPORTED_ROLE";
        return false;
    }
    int proofFd = -1;
    if (!ParseIntEnv(loa_listener::kProofFdEnv, 3, 1000000, proofFd))
    {
        error = "PROOF_FD_INVALID";
        return false;
    }
    char const* envRole = std::getenv(loa_listener::kRoleEnv);
    if (!envRole || loa_listener::RoleFromName(envRole) != expectedRole)
    {
        error = "ROLE_MISMATCH";
        return false;
    }
    char const* generation = std::getenv(loa_listener::kGenerationEnv);
    char const* challenge = std::getenv(loa_listener::kChallengeEnv);
    if (!loa_listener::IsHex32(generation) ||
        !loa_listener::IsHex32(challenge))
    {
        error = "PROTOCOL_TOKEN_INVALID";
        return false;
    }
    int envPort = 0;
    if (!ParseIntEnv(loa_listener::kPortEnv, 1, 65535, envPort) ||
        envPort != static_cast<int>(expectedPort))
    {
        error = "PORT_MISMATCH";
        return false;
    }

    struct stat proofSt {};
    if (::fstat(proofFd, &proofSt) != 0 || !S_ISSOCK(proofSt.st_mode))
    {
        error = "PROOF_CHANNEL_INVALID";
        return false;
    }
    int proofDomain = -1;
    int proofType = -1;
    if (!loa_listener::GetIntSockOpt(proofFd, SOL_SOCKET, SO_DOMAIN, proofDomain) ||
        proofDomain != AF_UNIX ||
        !loa_listener::GetIntSockOpt(proofFd, SOL_SOCKET, SO_TYPE, proofType) ||
        proofType != SOCK_SEQPACKET)
    {
        error = "PROOF_CHANNEL_INVALID";
        return false;
    }
    if (!loa_listener::EnablePassCred(proofFd))
    {
        error = "PASSCRED_FAILED";
        return false;
    }

    loa_listener::Frame adoptFrame {};
    int listenerFd = -1;
    loa_listener::PeerCred sender;
    if (!loa_listener::RecvFrame(proofFd, adoptFrame, listenerFd, sender, true,
                                  loa_listener::kHandshakeTimeoutMs, error))
        return false;
    if (!loa_listener::ValidateFrameHeader(adoptFrame, error) ||
        adoptFrame.type != loa_listener::MsgAdopt ||
        adoptFrame.role != static_cast<uint32_t>(expectedRole) ||
        adoptFrame.port != expectedPort ||
        loa_listener::FrameGeneration(adoptFrame) != generation ||
        loa_listener::FrameNonce(adoptFrame) != challenge)
    {
        if (error.empty())
            error = "ADOPT_FRAME_INVALID";
        CloseFd(listenerFd);
        return false;
    }
    pid_t parentPid = ::getppid();
    if (parentPid <= 1 || !sender.valid || sender.pid != parentPid ||
        sender.uid != ::getuid() || sender.gid != ::getgid())
    {
        error = "SUPERVISOR_CREDENTIALS_INVALID";
        CloseFd(listenerFd);
        return false;
    }
    loa_listener::SocketIdentity identity;
    if (!loa_listener::ValidateListenerFd(listenerFd, expectedIp, expectedPort,
                                          &identity, error))
    {
        CloseFd(listenerFd);
        return false;
    }
    int dupFd = ::fcntl(listenerFd, F_DUPFD_CLOEXEC, 3);
    if (dupFd < 0)
    {
        error = "DUP_FAILED";
        CloseFd(listenerFd);
        return false;
    }

    loa_listener::Frame proofFrame {};
    loa_listener::FillFrame(proofFrame, loa_listener::MsgProof, expectedRole,
                            expectedPort, generation, challenge);
    if (!loa_listener::SendFrame(proofFd, proofFrame, listenerFd,
                                 loa_listener::kHandshakeTimeoutMs, error))
    {
        CloseFd(dupFd);
        CloseFd(listenerFd);
        return false;
    }

    adopted_ = true;
    proof_channel_fd_ = proofFd;
    listener_fd_ = listenerFd;
    role_ = static_cast<uint32_t>(expectedRole);
    port_ = expectedPort;
    address_ = expectedIp;
    generation_ = generation;
    challenge_ = challenge;
    supervisor_pid_ = sender.pid;
    supervisor_uid_ = sender.uid;
    supervisor_gid_ = sender.gid;
    listener_dev_ = identity.dev;
    listener_ino_ = identity.ino;
    listener_cookie_ = identity.cookie;
    listener_has_cookie_ = identity.has_cookie;
    stop_.store(false);
    channel_dead_ = false;
    proof_thread_ = std::thread(&SupervisedListener::ProofLoop, this);
    thread_started_ = true;
    asioFd = dupFd;
    return true;
}

void SupervisedListener::ProofLoop()
{
    while (!stop_.load())
    {
        pollfd pfd {};
        pfd.fd = proof_channel_fd_;
        pfd.events = POLLIN;
        int prc = ::poll(&pfd, 1, 200);
        if (prc < 0)
        {
            if (errno == EINTR)
                continue;
            channel_dead_ = true;
            break;
        }
        if (prc == 0)
            continue;
        if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL))
        {
            channel_dead_ = true;
            break;
        }
        if (!(pfd.revents & POLLIN))
            continue;
        loa_listener::Frame request {};
        int receivedFd = -1;
        loa_listener::PeerCred sender;
        std::string error;
        if (!loa_listener::RecvFrame(proof_channel_fd_, request, receivedFd,
                                      sender, false, loa_listener::kVerifyTimeoutMs,
                                      error))
        {
            channel_dead_ = true;
            break;
        }
        if (!loa_listener::ValidateFrameHeader(request, error) ||
            request.type != loa_listener::MsgVerify ||
            request.role != role_ || request.port != port_ ||
            loa_listener::FrameGeneration(request) != generation_ ||
            !sender.valid || sender.pid != supervisor_pid_ ||
            sender.uid != supervisor_uid_ || sender.gid != supervisor_gid_)
        {
            channel_dead_ = true;
            break;
        }
        loa_listener::SocketIdentity current;
        if (!loa_listener::ValidateListenerFd(listener_fd_, address_, port_,
                                              &current, error))
        {
            channel_dead_ = true;
            break;
        }
        loa_listener::SocketIdentity registered;
        registered.dev = listener_dev_;
        registered.ino = listener_ino_;
        registered.cookie = listener_cookie_;
        registered.has_cookie = listener_has_cookie_;
        if (!loa_listener::SameIdentity(current, registered))
        {
            channel_dead_ = true;
            break;
        }
        loa_listener::Frame proof {};
        loa_listener::FillFrame(proof, loa_listener::MsgProof,
                                static_cast<loa_listener::Role>(role_), port_,
                                generation_, loa_listener::FrameNonce(request));
        if (!loa_listener::SendFrame(proof_channel_fd_, proof, listener_fd_,
                                     loa_listener::kVerifyTimeoutMs, error))
        {
            channel_dead_ = true;
            break;
        }
    }
    if (channel_dead_)
        ::shutdown(proof_channel_fd_, SHUT_RDWR);
}

void SupervisedListener::Shutdown()
{
    stop_.store(true);
    if (proof_channel_fd_ >= 0)
        ::shutdown(proof_channel_fd_, SHUT_RDWR);
    if (thread_started_ && proof_thread_.joinable())
    {
        if (std::this_thread::get_id() != proof_thread_.get_id())
            proof_thread_.join();
        else
            proof_thread_.detach();
        thread_started_ = false;
    }
    CloseFd(listener_fd_);
    CloseFd(proof_channel_fd_);
    adopted_ = false;
}
