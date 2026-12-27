#include "rmtest_common.hpp"
#include "rmtest_runtime.hpp"
#include <cassert>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <iostream>
#include <string>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <unistd.h>

using namespace rm;

static bool proc_state(pid_t pid, char* state_out)
{
    std::ifstream in("/proc/" + std::to_string(pid) + "/stat");
    std::string line;
    if (!in || !std::getline(in, line)) return false;
    size_t rp = line.rfind(')');
    if (rp == std::string::npos || rp + 2 >= line.size()) return false;
    *state_out = line[rp + 2];
    return true;
}

static void reap_all()
{
    for (;;) {
        int st = 0;
        pid_t rc = ::waitpid(-1, &st, WNOHANG);
        if (rc <= 0) break;
    }
}

int main()
{
    assert(::prctl(PR_SET_CHILD_SUBREAPER, 1) == 0);

    pid_t parent = ::fork();
    assert(parent >= 0);
    if (parent == 0) {
        pid_t grand = ::fork();
        if (grand == 0) {
            for (;;) ::pause();
        }
        for (;;) ::pause();
    }
    int64_t deadline = now_ms() + 3000;
    std::map<pid_t, std::string> tree;
    while (now_ms() < deadline) {
        std::string start = child_proc_start_token(parent);
        tree = snapshot_process_tree(parent, start, {});
        if (tree.size() >= 2) break;
        ::usleep(20000);
    }
    assert(tree.size() >= 2);
    int st = 0;
    assert(::kill(parent, SIGKILL) == 0);
    assert(::waitpid(parent, &st, 0) == parent);
    assert(!process_tree_gone(tree, 100));
    for (const auto& kv : tree) {
        if (kv.first != parent) ::kill(kv.first, SIGKILL);
    }
    reap_all();
    assert(process_tree_gone(tree, 2000));

    int port_pipe[2] = {-1, -1};
    assert(::pipe2(port_pipe, O_CLOEXEC) == 0);
    pid_t listener = ::fork();
    assert(listener >= 0);
    if (listener == 0) {
        ::close(port_pipe[0]);
        int fd = ::socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (fd < 0) ::_exit(1);
        int one = 1;
        ::setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
        sockaddr_in addr {};
        addr.sin_family = AF_INET;
        addr.sin_port = 0;
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        if (::bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 ||
            ::listen(fd, 1) != 0)
            ::_exit(2);
        socklen_t len = sizeof(addr);
        if (::getsockname(fd, reinterpret_cast<sockaddr*>(&addr), &len) != 0)
            ::_exit(3);
        int port = ntohs(addr.sin_port);
        if (::write(port_pipe[1], &port, sizeof(port)) != sizeof(port)) ::_exit(4);
        for (;;) ::pause();
    }
    ::close(port_pipe[1]);
    int port = 0;
    assert(::read(port_pipe[0], &port, sizeof(port)) == sizeof(port));
    ::close(port_pipe[0]);
    assert(port > 0);
    assert(::kill(listener, SIGSTOP) == 0);
    ::usleep(50000);
    char pstate = '?';
    assert(proc_state(listener, &pstate));
    assert(pstate == 'T');
    PortRebindResult frozen = probe_tcp_loopback_port_release(port);
    assert(!frozen.ok());
    assert(::kill(listener, SIGKILL) == 0);
    assert(::waitpid(listener, &st, 0) == listener);
    PortRebindResult released = probe_tcp_loopback_port_release(port);
    assert(released.ok());

    std::vector<std::string> sleep_argv = {"/bin/sleep", "5"};
    ChildHandle real_child = spawn_child(sleep_argv, "", "");
    assert(real_child.pid > 0 && !real_child.start_time.empty());
    ChildHandle wrong_identity;
    wrong_identity.pid = real_child.pid;
    wrong_identity.start_time = "1";
    assert(stop_child_graceful(wrong_identity, 200) == 1);
    assert(child_identity_matches(real_child.pid, real_child.start_time));
    stop_child_graceful(real_child, 3000);
    assert(real_child.exited);
    assert(!child_identity_matches(real_child.pid, real_child.start_time));
    std::cout << "RM_RUNTIME_HELPERS_PASS" << std::endl;
    return 0;
}
