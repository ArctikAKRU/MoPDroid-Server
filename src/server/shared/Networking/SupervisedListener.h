#ifndef SUPERVISED_LISTENER_H
#define SUPERVISED_LISTENER_H

#include <atomic>
#include <cstdint>
#include <string>
#include <sys/types.h>
#include <thread>

class SupervisedListener
{
public:
    static SupervisedListener& Instance();

    static bool IsRequiredOrConfigured();

    bool Adopt(std::string const& role, std::string const& expectedIp,
               uint16_t expectedPort, int& asioFd, std::string& error);
    void Shutdown();

private:
    SupervisedListener() = default;
    SupervisedListener(SupervisedListener const&) = delete;
    SupervisedListener& operator=(SupervisedListener const&) = delete;

    void ProofLoop();

    bool adopted_ = false;
    bool thread_started_ = false;
    std::atomic<bool> stop_{false};
    bool channel_dead_ = false;
    int proof_channel_fd_ = -1;
    int listener_fd_ = -1;
    uint32_t role_ = 0;
    uint16_t port_ = 0;
    std::string address_;
    std::string generation_;
    std::string challenge_;
    pid_t supervisor_pid_ = -1;
    uid_t supervisor_uid_ = 0;
    gid_t supervisor_gid_ = 0;
    uint64_t listener_dev_ = 0;
    uint64_t listener_ino_ = 0;
    uint64_t listener_cookie_ = 0;
    bool listener_has_cookie_ = false;
    std::thread proof_thread_;
};

#endif
