#ifndef RMTEST_RUNTIME_HPP
#define RMTEST_RUNTIME_HPP
#include "rmtest_data.hpp"
#include "rmtest_world_phases.hpp"
#include "../../../src/server/shared/Networking/SupervisedListenerProtocol.h"

inline std::string read_proc_text(const std::string& path, size_t limit = 65536)
{
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return {};
    std::string out;
    char buf[4096];
    while (out.size() < limit) {
        size_t want = std::min(sizeof(buf), limit - out.size());
        ssize_t n = ::read(fd, buf, want);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        out.append(buf, static_cast<size_t>(n));
    }
    ::close(fd);
    return out;
}

namespace rm {

constexpr int kRuntimeShutdownTimeoutSeconds = 40;

struct StopCommandResult {
    bool not_running = false;
    bool cmd_timed_out = false;
    int cmd_exit_code = -1;
    bool cmd_signaled = false;
    bool cmd_marker = false;
    bool child_exited = false;
    bool child_killed = false;
    bool child_natural_exit = false;
    bool child_signaled = false;
    int child_signal = 0;
    int child_exit_code = -1;
    bool child_marker = false;
    bool world_log_present = false;
    bool auth_log_present = false;
    bool world_halting = false;
    bool auth_halting = false;
    long long pre_diag_code = 700000000LL;
    long long post_diag_code = 800000000LL;
    long long pre_state_code = 910000000LL;
    long long pre_auth_state_code = 930000000LL;
    long long pre_wchan_code = 920000000LL;
    long long stop_elapsed_code = 900000000LL;
    pid_t pre_world_pid = 0;
    pid_t pre_auth_pid = 0;
    std::string pre_world_start;
    std::string pre_auth_start;
    std::vector<long long> extra_codes;

    bool ok() const
    {
        if (not_running) return true;
        bool cmd_ok = !cmd_timed_out && !cmd_signaled && cmd_exit_code == 0 &&
                      cmd_marker;
        bool child_ok = child_exited && !child_killed && child_natural_exit &&
                        !child_signaled && child_exit_code == 0 && child_marker;
        return cmd_ok && child_ok;
    }

    long long diag_code() const
    {
        long long packed = (cmd_timed_out ? 1LL : 0LL) |
                           (static_cast<long long>(rmtest_clamp_field(cmd_exit_code, 255)) << 1) |
                           ((cmd_signaled ? 1LL : 0LL) << 9) |
                           ((cmd_marker ? 1LL : 0LL) << 10) |
                           ((child_killed ? 1LL : 0LL) << 11) |
                           ((child_signaled ? 1LL : 0LL) << 12) |
                           (static_cast<long long>(rmtest_clamp_field(child_signal, 63)) << 13) |
                           (static_cast<long long>(rmtest_clamp_field(child_exit_code, 255)) << 19) |
                           ((child_marker ? 1LL : 0LL) << 27) |
                           ((child_natural_exit ? 1LL : 0LL) << 28);
        return 300000000LL + packed;
    }

    long long service_diag_code() const
    {
        long long code = 600000000LL;
        if (world_log_present) code += 1;
        if (auth_log_present) code += 2;
        if (world_halting) code += 4;
        if (auth_halting) code += 8;
        return code;
    }
};

inline unsigned long long diag_fnv(const std::string& v)
{
    unsigned long long h = 1469598103934665603ULL;
    for (unsigned char c : v) { h ^= c; h *= 1099511628211ULL; }
    return h;
}

inline std::vector<long long> parse_crash_report_codes(const std::string& text)
{
    std::vector<long long> codes;
    if (text.empty()) return codes;
    int signal = -1;
    struct Frame { std::string module; unsigned long long offset = 0; bool has = false; };
    Frame frames[6];
    std::istringstream in(text);
    std::string line;
    while (std::getline(in, line)) {
        if (line.rfind("CRASH signal=", 0) == 0) {
            signal = std::atoi(line.c_str() + 13);
            for (int i = 0; i < 6; ++i) frames[i] = Frame();
        } else if (line.rfind("F ", 0) == 0) {
            int idx = std::atoi(line.c_str() + 2);
            if (idx < 0 || idx >= 6) continue;
            size_t mo = line.find("module=");
            size_t oo = line.find(" offset=");
            if (mo == std::string::npos || oo == std::string::npos || mo + 7 > oo) continue;
            frames[idx].module = line.substr(mo + 7, oo - (mo + 7));
            frames[idx].offset = std::strtoull(line.c_str() + oo + 8, nullptr, 10);
            frames[idx].has = true;
        }
    }
    if (signal < 0) {
        codes.push_back(940999999LL);
        return codes;
    }
    codes.push_back(940000000LL + signal);
    static const long long low_bases[6] = {
        941000000LL, 945000000LL, 951000000LL, 955000000LL, 961000000LL, 965000000LL
    };
    static const long long hash_bases[6] = {
        944000000LL, 948000000LL, 954000000LL, 958000000LL, 964000000LL, 968000000LL
    };
    for (int i = 0; i < 6; ++i) {
        if (!frames[i].has) continue;
        unsigned long long off = frames[i].offset;
        long long base = low_bases[i];
        codes.push_back(base + static_cast<long long>(off & 0xFFFFULL));
        codes.push_back(base + 1000000LL + static_cast<long long>((off >> 16) & 0xFFFFULL));
        codes.push_back(base + 2000000LL + static_cast<long long>((off >> 32) & 0xFFFFULL));
        codes.push_back(hash_bases[i] + static_cast<long long>(diag_fnv(frames[i].module) % 1000000ULL));
    }
    return codes;
}

inline void append_assert_codes(const std::string& text, std::vector<long long>& codes)
{
    size_t marker = text.rfind("ASSERTION FAILED:");
    if (marker == std::string::npos) return;
    size_t line_start = text.rfind('\n', marker);
    line_start = line_start == std::string::npos ? 0 : line_start + 1;
    size_t line_end = text.find('\n', line_start);
    std::string header = text.substr(line_start, (line_end == std::string::npos ? text.size() : line_end) - line_start);
    size_t failed = header.find(" ASSERTION FAILED:");
    if (failed == std::string::npos) return;
    header.resize(failed);
    size_t inpos = header.rfind(" in ");
    if (inpos == std::string::npos) return;
    std::string fileline = header.substr(0, inpos);
    std::string func = header.substr(inpos + 4);
    size_t colon = fileline.rfind(':');
    if (colon == std::string::npos) return;
    std::string file = fileline.substr(0, colon);
    long long line_no = std::atoll(fileline.substr(colon + 1).c_str());
    size_t slash = file.rfind('/');
    std::string base = slash == std::string::npos ? file : file.substr(slash + 1);
    std::string msg;
    if (line_end != std::string::npos) {
        size_t mstart = line_end + 1;
        while (mstart < text.size() && (text[mstart] == ' ' || text[mstart] == '\t')) ++mstart;
        size_t mend = text.find('\n', mstart);
        msg = text.substr(mstart, (mend == std::string::npos ? text.size() : mend) - mstart);
    }
    codes.push_back(970000000LL + (line_no % 1000000LL));
    codes.push_back(971000000LL + static_cast<long long>(diag_fnv(base) % 1000000ULL));
    codes.push_back(972000000LL + static_cast<long long>(diag_fnv(func) % 1000000ULL));
    if (!msg.empty())
        codes.push_back(973000000LL + static_cast<long long>(diag_fnv(msg) % 1000000ULL));
}

inline bool proc_state_and_start(pid_t pid, char* state, std::string& start)
{
    if (pid <= 0) return false;
    std::string data = read_proc_text("/proc/" + std::to_string(pid) + "/stat", 65536);
    size_t end = data.rfind(')');
    if (end == std::string::npos || end + 2 >= data.size()) return false;
    std::istringstream in(data.substr(end + 2));
    std::vector<std::string> f;
    std::string t;
    while (in >> t) f.push_back(t);
    if (f.size() <= 19) return false;
    if (state) *state = f[0].empty() ? '?' : f[0][0];
    start = f[19];
    return f[0] != "Z";
}

struct ProcTreeRecord {
    pid_t pid = 0;
    pid_t ppid = 0;
    char state = '?';
    std::string start;
};

inline bool read_proc_tree_record(pid_t pid, ProcTreeRecord& rec)
{
    if (pid <= 0) return false;
    std::string data = read_proc_text("/proc/" + std::to_string(pid) + "/stat", 65536);
    size_t end = data.rfind(')');
    if (end == std::string::npos || end + 2 >= data.size()) return false;
    std::istringstream in(data.substr(end + 2));
    std::vector<std::string> f;
    std::string t;
    while (in >> t) f.push_back(t);
    if (f.size() <= 19) return false;
    rec.pid = pid;
    rec.state = f[0].empty() ? '?' : f[0][0];
    rec.ppid = static_cast<pid_t>(std::atoll(f[1].c_str()));
    rec.start = f[19];
    return !rec.start.empty() && rec.start != "0";
}

inline bool is_hex32_text(const std::string& value)
{
    if (value.size() != 32) return false;
    for (char c : value) {
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')))
            return false;
    }
    return true;
}

inline std::map<pid_t, std::string> snapshot_process_tree(
    pid_t root_pid, const std::string& root_start,
    const std::map<std::string, std::string>& runtime_state = {})
{
    std::map<pid_t, ProcTreeRecord> records;
    DIR* dir = ::opendir("/proc");
    if (!dir) return {};
    struct dirent* ent = nullptr;
    while ((ent = ::readdir(dir)) != nullptr) {
        char* end = nullptr;
        long value = std::strtol(ent->d_name, &end, 10);
        if (end == ent->d_name || *end != '\0' || value <= 0 || value > INT_MAX)
            continue;
        ProcTreeRecord rec;
        if (read_proc_tree_record(static_cast<pid_t>(value), rec))
            records[rec.pid] = rec;
    }
    ::closedir(dir);
    std::set<pid_t> selected;
    std::map<pid_t, std::string> out;
    auto add_seed = [&](pid_t pid, const std::string& start) {
        if (pid <= 0 || start.empty() || start == "0") return;
        auto it = records.find(pid);
        if (it != records.end() && it->second.start == start &&
            it->second.state != 'Z') {
            selected.insert(pid);
        } else if (it == records.end()) {
            out[pid] = start;
        }
    };
    add_seed(root_pid, root_start);
    for (const char* role : {"db", "auth", "world"}) {
        std::string pid_key = std::string(role) + "_pid";
        std::string start_key = std::string(role) + "_start";
        auto pit = runtime_state.find(pid_key);
        auto sit = runtime_state.find(start_key);
        if (pit != runtime_state.end() && sit != runtime_state.end())
            add_seed(static_cast<pid_t>(std::atoll(pit->second.c_str())), sit->second);
    }
    bool changed = true;
    while (changed) {
        changed = false;
        for (const auto& kv : records) {
            if (selected.count(kv.first)) continue;
            if (selected.count(kv.second.ppid)) {
                selected.insert(kv.first);
                changed = true;
            }
        }
    }
    for (pid_t pid : selected) {
        auto it = records.find(pid);
        if (it != records.end() && it->second.state != 'Z')
            out[pid] = it->second.start;
    }
    return out;
}

inline bool process_tree_gone(const std::map<pid_t, std::string>& tree, int timeout_ms)
{
    int64_t deadline = now_ms() + std::max(0, timeout_ms);
    for (;;) {
        bool any_live = false;
        for (const auto& kv : tree) {
            ProcTreeRecord rec;
            if (read_proc_tree_record(kv.first, rec) &&
                rec.state != 'Z' && rec.start == kv.second) {
                any_live = true;
                break;
            }
        }
        if (!any_live) return true;
        if (now_ms() >= deadline) return false;
        ::usleep(100000);
    }
}

struct RuntimeRun {
    Suite* s = nullptr;
    ChildHandle child;
    std::string state_path;
    bool running = false;
    RuntimeRun() = default;
    RuntimeRun(const RuntimeRun&) = delete;
    RuntimeRun& operator=(const RuntimeRun&) = delete;
    RuntimeRun(RuntimeRun&& other) noexcept
        : s(other.s), child(std::move(other.child)),
          state_path(std::move(other.state_path)), running(other.running)
    {
        other.running = false;
    }
    RuntimeRun& operator=(RuntimeRun&& other) noexcept
    {
        if (this != &other) {
            if (running) stop_signal(false);
            s = other.s;
            child = std::move(other.child);
            state_path = std::move(other.state_path);
            running = other.running;
            other.running = false;
        }
        return *this;
    }
    ~RuntimeRun() { if (running) stop_signal(false); }
    std::map<std::string, std::string> state() const
    {
        return parse_key_values(read_file_or_empty(state_path, 65536));
    }
    bool stop_signal(bool fail_on_error)
    {
        if (!running) return true;
        running = false;
        int rc = stop_child_graceful(child, budget_ms(*s, 40000));
        bool stopped = child.output.find("COMPANION_RUNTIME_STOPPED") != std::string::npos;
        if (fail_on_error && (rc != 0 || !stopped)) fail(18);
        return rc == 0 && stopped;
    }
    StopCommandResult stop_command_result(bool fail_on_error)
    {
        StopCommandResult result;
        if (!running) {
            result.not_running = true;
            return result;
        }
        running = false;
        auto pre_state = parse_key_values(read_file_or_empty(state_path, 65536));
        pid_t pre_wpid = static_cast<pid_t>(std::atoll(pre_state.count("world_pid") ? pre_state["world_pid"].c_str() : "0"));
        pid_t pre_apid = static_cast<pid_t>(std::atoll(pre_state.count("auth_pid") ? pre_state["auth_pid"].c_str() : "0"));
        std::string pre_wstart = pre_state.count("world_start") ? pre_state["world_start"] : "";
        std::string pre_astart = pre_state.count("auth_start") ? pre_state["auth_start"] : "";
        char pre_wstate = '?';
        std::string pre_wactual;
        bool pre_wlive = proc_state_and_start(pre_wpid, &pre_wstate, pre_wactual);
        char pre_astate = '?';
        std::string pre_aactual;
        bool pre_alive = proc_state_and_start(pre_apid, &pre_astate, pre_aactual);
        std::string pre_rtlog = read_file_or_empty(path_join(s->log_dir, "runtime.log"), 1024 * 1024);
        std::string pre_wout = read_file_or_empty(path_join(s->log_dir, "worldserver.out"), 1024 * 1024);
        auto has_any = [](const std::string& text, const char* const* needles, size_t n) {
            for (size_t i = 0; i < n; ++i)
                if (text.find(needles[i]) != std::string::npos) return true;
            return false;
        };
        static const char* const kCrashNeedles[] = {
            "Segmentation", "terminate called", "Aborted", "Assertion",
            "stack smashing", "pure virtual", "SIGSEGV", "SIGABRT", "core dumped"
        };
        long long pre = 700000000LL;
        if (!pre_state.empty()) pre += 1;
        if (pre_wlive && pre_wactual == pre_wstart) pre += 2;
        if (pre_wlive && pre_wactual != pre_wstart) pre += 4;
        if (pre_wlive && pre_wstate == 'R') pre += 8;
        if (pre_wlive && pre_wstate == 'S') pre += 16;
        if (pre_wlive && pre_wstate == 'D') pre += 32;
        if (pre_wlive && pre_wstate == 'T') pre += 64;
        if (pre_wlive && pre_wstate != 'R' && pre_wstate != 'S' && pre_wstate != 'D' && pre_wstate != 'T') pre += 128;
        if (pre_alive) pre += 256;
        if (!pre_rtlog.empty()) pre += 512;
        if (pre_rtlog.find("runtime ready") != std::string::npos) pre += 1024;
        if (pre_rtlog.find("service exited") != std::string::npos) pre += 2048;
        if (pre_rtlog.find("WORLD_EXITED") != std::string::npos) pre += 4096;
        if (has_any(pre_wout, kCrashNeedles, sizeof(kCrashNeedles) / sizeof(kCrashNeedles[0]))) pre += 8192;
        if (pre_rtlog.find("restart after service exit") != std::string::npos) pre += 16384;
        result.pre_diag_code = pre;
        result.pre_state_code = 910000000LL + static_cast<unsigned char>(pre_wstate);
        result.pre_auth_state_code = 930000000LL + static_cast<unsigned char>(pre_astate);
        {
            std::string wchan = read_proc_text("/proc/" + std::to_string(pre_wpid) + "/wchan", 256);
            while (!wchan.empty() && (wchan.back() == '\n' || wchan.back() == '\r' || wchan.back() == ' '))
                wchan.pop_back();
            int wc = 19;
            if (pre_wstate == 'R') wc = 1;
            else if (pre_wstate == 'D') wc = 2;
            else if (pre_wstate == 'Z') wc = 3;
            else if (pre_wstate == 'T' || pre_wstate == 't') wc = 4;
            else if (wchan.find("futex") != std::string::npos) wc = 11;
            else if (wchan.find("ep_poll") != std::string::npos || wchan.find("epoll") != std::string::npos) wc = 12;
            else if (wchan.find("poll") != std::string::npos || wchan.find("select") != std::string::npos) wc = 13;
            else if (wchan.find("unix") != std::string::npos || wchan.find("socket") != std::string::npos ||
                     wchan.find("tcp") != std::string::npos || wchan.find("recv") != std::string::npos ||
                     wchan.find("send") != std::string::npos) wc = 14;
            else if (wchan.find("pipe") != std::string::npos) wc = 15;
            else if (wchan.find("wait") != std::string::npos) wc = 16;
            else if (wchan.find("bio") != std::string::npos || wchan.find("read") != std::string::npos ||
                     wchan.find("write") != std::string::npos || wchan.find("fs") != std::string::npos) wc = 17;
            else if (wchan.find("freez") != std::string::npos) wc = 18;
            else if (wchan == "0" || wchan.empty()) wc = 20;
            result.pre_wchan_code = 920000000LL + wc;
        }
        result.pre_world_pid = pre_wpid;
        result.pre_auth_pid = pre_apid;
        result.pre_world_start = pre_wstart;
        result.pre_auth_start = pre_astart;
        std::string shutdown_timeout = std::to_string(kRuntimeShutdownTimeoutSeconds);
        std::vector<std::string> argv = {
            path_join(s->lib_dir, "libcompanion_runtime.so"), "stop",
            "--run-dir", s->run_dir, "--shutdown-timeout", shutdown_timeout
        };
        int stop_budget_ms = (kRuntimeShutdownTimeoutSeconds + 25) * 1000;
        int64_t stop_started_ms = now_ms();
        ProcResult r = run_process(argv, s->root, "", "",
                                   budget_ms(*s, stop_budget_ms), 65536);
        result.cmd_timed_out = r.timed_out;
        result.cmd_exit_code = r.exit_code;
        result.cmd_signaled = r.signaled;
        result.cmd_marker = r.out.find("COMPANION_RUNTIME_STOPPED") != std::string::npos;
        int64_t deadline = now_ms() + budget_ms(*s, stop_budget_ms);
        while (!child_poll_exit(child) && now_ms() < deadline) {
            pump_child_output(child);
            ::usleep(50000);
        }
        if (!child.exited) {
            result.child_killed = true;
            ::kill(child.pid, SIGKILL);
            int st = 0;
            while (::waitpid(child.pid, &st, 0) < 0 && errno == EINTR) {}
            child.exited = true;
            child.status = st;
        }
        pump_child_output(child);
        long long stop_elapsed_s = (now_ms() - stop_started_ms) / 1000;
        if (stop_elapsed_s > 999999) stop_elapsed_s = 999999;
        result.stop_elapsed_code = 900000000LL + stop_elapsed_s;
        result.child_exited = child.exited;
        result.child_marker = child.output.find("COMPANION_RUNTIME_STOPPED") != std::string::npos;
        result.child_natural_exit = !result.child_killed && WIFEXITED(child.status);
        if (WIFEXITED(child.status)) {
            result.child_exit_code = WEXITSTATUS(child.status);
        } else if (WIFSIGNALED(child.status)) {
            result.child_signaled = true;
            result.child_signal = WTERMSIG(child.status);
        }
        std::string world_log = read_file_or_empty(path_join(s->log_dir, "Server.log"),
                                                   4 * 1024 * 1024);
        std::string auth_log = read_file_or_empty(path_join(s->log_dir, "Auth.log"),
                                                  4 * 1024 * 1024);
        result.world_log_present = !world_log.empty();
        result.auth_log_present = !auth_log.empty();
        result.world_halting = world_log.find("Halting process...") != std::string::npos;
        result.auth_halting = auth_log.find("Halting process...") != std::string::npos;
        std::string post_rtlog = read_file_or_empty(path_join(s->log_dir, "runtime.log"), 1024 * 1024);
        std::string post_wout = read_file_or_empty(path_join(s->log_dir, "worldserver.out"), 1024 * 1024);
        char post_ws = '?', post_as = '?';
        std::string post_wa, post_aa;
        bool post_walive = proc_state_and_start(result.pre_world_pid, &post_ws, post_wa);
        bool post_aalive = proc_state_and_start(result.pre_auth_pid, &post_as, post_aa);
        long long post = 800000000LL;
        if (!post_rtlog.empty()) post += 1;
        if (post_rtlog.find("runtime ready") != std::string::npos) post += 2;
        if (post_rtlog.find("runtime stopped") != std::string::npos) post += 4;
        if (post_rtlog.find("service exited") != std::string::npos) post += 8;
        if (post_rtlog.find("WORLD_EXITED") != std::string::npos) post += 16;
        if (post_rtlog.find("restart after service exit") != std::string::npos) post += 32;
        if (post_rtlog.find("policy stop") != std::string::npos) post += 64;
        if (result.world_halting) post += 128;
        if (result.auth_halting) post += 256;
        if (post_walive && post_wa == result.pre_world_start) post += 512;
        if (post_aalive && post_aa == result.pre_auth_start) post += 1024;
        if (post_walive && post_wa != result.pre_world_start) post += 2048;
        if (post_aalive && post_aa != result.pre_auth_start) post += 4096;
        if (has_any(post_wout, kCrashNeedles, sizeof(kCrashNeedles) / sizeof(kCrashNeedles[0]))) post += 8192;
        if (result.cmd_marker) post += 16384;
        if (result.world_log_present) post += 32768;
        result.post_diag_code = post;
        std::string crash_text = read_file_or_empty(path_join(s->log_dir, "crash-report.txt"),
                                                    4 * 1024 * 1024);
        result.extra_codes = parse_crash_report_codes(crash_text);
        if (pre_wout.find("ASSERTION FAILED:") != std::string::npos)
            append_assert_codes(pre_wout, result.extra_codes);
        else
            append_assert_codes(post_wout, result.extra_codes);
        if (fail_on_error && !result.ok()) fail(18);
        return result;
    }
    bool stop_command(bool fail_on_error)
    {
        return stop_command_result(fail_on_error).ok();
    }
};

enum class RuntimeMode { Real, Fixture };

inline std::vector<std::string> runtime_run_argv(
    Suite& s, const GameInfo& game, RuntimeMode mode, int restart_attempts,
    int startup_timeout_s)
{
    bool fixture = mode == RuntimeMode::Fixture;
    if (fixture && s.name != "lifecycle_fixture") fail(2);
    if (!fixture && s.name == "lifecycle_fixture") fail(2);
    std::string auth_bin = fixture ? s.driver_path : path_join(s.lib_dir, "libauthserver.so");
    std::string world_bin = fixture ? s.driver_path : path_join(s.lib_dir, "libworldserver.so");
    return {
        path_join(s.lib_dir, "libcompanion_runtime.so"), "run",
        "--config-dir", s.config_dir,
        "--db-data-dir", s.db_dir,
        "--run-dir", s.run_dir,
        "--log-dir", s.log_dir,
        "--game-data-dir", game.data_dir,
        "--game-manifest", game.manifest,
        "--socket", s.socket_path,
        "--mariadbd", path_join(s.lib_dir, "libmariadbd.so"),
        "--authserver", auth_bin,
        "--worldserver", world_bin,
        "--auth-port", "43924",
        "--world-port", "48085",
        "--startup-timeout", std::to_string(startup_timeout_s),
        "--shutdown-timeout", std::to_string(kRuntimeShutdownTimeoutSeconds),
        "--restart-attempts", std::to_string(restart_attempts),
        "--restart-backoff", "1"
    };
}

inline RuntimeRun spawn_runtime(Suite& s, const GameInfo& game, RuntimeMode mode,
                                int restart_attempts, int startup_timeout_s)
{
    RuntimeRun rr;
    rr.s = &s;
    rr.state_path = path_join(s.run_dir, "runtime.state");
    std::vector<std::string> argv = runtime_run_argv(
        s, game, mode, restart_attempts, startup_timeout_s);
    rr.child = spawn_child(argv, s.config_dir, "");
    rr.running = true;
    return rr;
}

struct RuntimeFailureProbe {
    bool exited = false;
    bool timed_out = false;
    int exit_code = -1;
    std::string code;
    std::string output;
    std::map<std::string, std::string> state;
};

inline RuntimeFailureProbe run_runtime_expect_failure(
    Suite& s, const GameInfo& game, RuntimeMode mode, int restart_attempts,
    int startup_timeout_s)
{
    RuntimeFailureProbe probe;
    RuntimeRun rr = spawn_runtime(s, game, mode, restart_attempts, startup_timeout_s);
    int64_t deadline = now_ms() + budget_ms(s, startup_timeout_s * 1000 + 8000);
    while (now_ms() < deadline) {
        pump_child_output(rr.child);
        if (child_poll_exit(rr.child)) {
            probe.exited = true;
            break;
        }
        ::usleep(100000);
    }
    pump_child_output(rr.child);
    if (!probe.exited) {
        probe.timed_out = true;
        rr.stop_signal(false);
    } else {
        rr.running = false;
        if (WIFEXITED(rr.child.status)) probe.exit_code = WEXITSTATUS(rr.child.status);
        else if (WIFSIGNALED(rr.child.status)) probe.exit_code = 128 + WTERMSIG(rr.child.status);
        else probe.exit_code = 255;
    }
    probe.output = rr.child.output;
    probe.state = rr.state();
    size_t pos = probe.output.find("code=");
    if (pos != std::string::npos) {
        size_t start = pos + 5;
        size_t end = probe.output.find_first_of(" \t\r\n", start);
        probe.code = probe.output.substr(start, end == std::string::npos ? end : end - start);
    }
    if (probe.code.empty()) probe.code = probe.state.count("last_error") ? probe.state["last_error"] : "";
    return probe;
}

inline RuntimeRun start_runtime(Suite& s, const GameInfo& game, RuntimeMode mode,
                                int restart_attempts, int startup_timeout_s)
{
    RuntimeRun rr = spawn_runtime(s, game, mode, restart_attempts, startup_timeout_s);
    bool ready = false;
    int64_t deadline = now_ms() + budget_ms(s, startup_timeout_s * 1000 + 8000);
    int64_t last_probe = 0;
    int64_t last_log_change = 0;
    long long last_log_size = -1;
    long long last_ticks = -1;
    long long last_world_pid = 0;
    std::string last_state_sig;
    int cpu_class = 0;
    bool world_seen = false;
    while (now_ms() < deadline) {
        pump_child_output(rr.child);
        if (rr.child.output.find("COMPANION_RUNTIME_READY") != std::string::npos) {
            ready = true;
            break;
        }
        if (child_poll_exit(rr.child)) break;
        int64_t now = now_ms();
        if (now - last_probe >= 2000) {
            last_probe = now;
            std::string server_log = read_file_or_empty(path_join(s.log_dir, "Server.log"), 8 * 1024 * 1024);
            std::string world_out = read_file_or_empty(path_join(s.log_dir, "worldserver.out"), 1024 * 1024);
            long long log_size = static_cast<long long>(server_log.size() + world_out.size());
            if (log_size != last_log_size) {
                last_log_size = log_size;
                last_log_change = now;
            }
            auto st = parse_key_values(read_file_or_empty(rr.state_path, 65536));
            std::string state_sig;
            for (const char* key : {"state", "db_state", "auth_state", "world_state",
                                    "db_pid", "auth_pid", "world_pid"})
                state_sig += (st.count(key) ? st[key] : "") + "|";
            if (last_state_sig.empty() || state_sig != last_state_sig) {
                last_state_sig = state_sig;
                last_log_change = now;
            }
            std::string wpid_text = st.count("world_pid") ? st["world_pid"] : "";
            long long wpid = std::atoll(wpid_text.c_str());
            if (wpid > 0) {
                if (wpid != last_world_pid) {
                    last_world_pid = wpid;
                    last_log_change = now;
                    last_ticks = -1;
                }
                world_seen = true;
                std::string stat_text = read_proc_text("/proc/" + std::to_string(wpid) + "/stat");
                char pstate = '?';
                unsigned long long ticks = 0;
                size_t rp = stat_text.rfind(')');
                if (rp != std::string::npos && rp + 2 < stat_text.size()) {
                    std::istringstream in(stat_text.substr(rp + 2));
                    std::vector<std::string> f;
                    std::string t;
                    while (in >> t) f.push_back(t);
                    if (!f.empty()) pstate = f[0].empty() ? '?' : f[0][0];
                    if (f.size() > 12) {
                        ticks = std::strtoull(f[11].c_str(), nullptr, 10) +
                                std::strtoull(f[12].c_str(), nullptr, 10);
                    }
                }
                if (last_ticks >= 0) {
                    long long delta = static_cast<long long>(ticks) - last_ticks;
                    cpu_class = delta <= 0 ? 0 : (delta <= 2 ? 1 : (delta <= 10 ? 2 : 3));
                }
                last_ticks = static_cast<long long>(ticks);
                if (last_log_change == 0) last_log_change = now;
                if (now - last_log_change > 60000) {
                    int phase = 0;
                    std::string all = server_log + world_out;
                    for (size_t i = 0; i < kWorldPhaseNeedles.size(); ++i) {
                        if (all.find(kWorldPhaseNeedles[i]) != std::string::npos)
                            phase = static_cast<int>(i) + 1;
                    }
                    if (phase > 250) phase = 250;
                    int main_flag = 0;
                    if (all.find("Using configuration file") != std::string::npos) main_flag = 1;
                    if (all.find("Using World DB") != std::string::npos) main_flag = 2;
                    std::string wchan = read_proc_text("/proc/" + std::to_string(wpid) + "/wchan", 256);
                    while (!wchan.empty() && (wchan.back() == '\n' || wchan.back() == '\r' || wchan.back() == ' '))
                        wchan.pop_back();
                    int wait_class = 19;
                    if (pstate == 'R') wait_class = 1;
                    else if (pstate == 'D') wait_class = 2;
                    else if (pstate == 'Z') wait_class = 3;
                    else if (pstate == 'T' || pstate == 't') wait_class = 4;
                    else if (wchan.find("futex") != std::string::npos) wait_class = 11;
                    else if (wchan.find("ep_poll") != std::string::npos || wchan.find("epoll") != std::string::npos) wait_class = 12;
                    else if (wchan.find("poll") != std::string::npos || wchan.find("select") != std::string::npos) wait_class = 13;
                    else if (wchan.find("unix") != std::string::npos || wchan.find("socket") != std::string::npos ||
                             wchan.find("tcp") != std::string::npos || wchan.find("recv") != std::string::npos ||
                             wchan.find("send") != std::string::npos) wait_class = 14;
                    else if (wchan.find("pipe") != std::string::npos) wait_class = 15;
                    else if (wchan.find("wait") != std::string::npos) wait_class = 16;
                    else if (wchan.find("bio") != std::string::npos || wchan.find("read") != std::string::npos ||
                             wchan.find("write") != std::string::npos || wchan.find("fs") != std::string::npos) wait_class = 17;
                    else if (wchan.find("freez") != std::string::npos) wait_class = 18;
                    int state_class = pstate == 'R' ? 1 : (pstate == 'S' ? 2 : (pstate == 'D' ? 3 : (pstate == 'Z' ? 4 : (pstate == 'T' ? 5 : 6))));
                    int code = 100000000 + phase * 100000 + main_flag * 10000 + wait_class * 100 + cpu_class * 10 + state_class;
                    rr.stop_signal(false);
                    emit_check("readiness", "fail", code);
                    fail(code);
                }
            } else if (world_seen && now - last_log_change > 60000) {
                int phase = 0;
                std::string all = server_log + world_out;
                for (size_t i = 0; i < kWorldPhaseNeedles.size(); ++i) {
                    if (all.find(kWorldPhaseNeedles[i]) != std::string::npos)
                        phase = static_cast<int>(i) + 1;
                }
                if (phase > 250) phase = 250;
                int code = 100000000 + phase * 100000 + 90000 + 9900 + cpu_class * 10 + 9;
                rr.stop_signal(false);
                emit_check("readiness", "fail", code);
                fail(code);
            }
        }
        ::usleep(100000);
    }
    if (!ready) {
        if (child_poll_exit(rr.child)) {
            pump_child_output(rr.child);
            int status = 0;
            if (WIFEXITED(rr.child.status)) status = WEXITSTATUS(rr.child.status);
            else if (WIFSIGNALED(rr.child.status)) status = 128 + WTERMSIG(rr.child.status);
            else status = 255;
            int reason = 24;
            const std::string& out = rr.child.output;
            auto has = [&](const char* needle) {
                return out.find(needle) != std::string::npos;
            };
            if (has("code=GAME_DATA_")) reason = 1;
            else if (has("code=CONFIG_PERMISSIONS")) reason = 2;
            else if (has("code=CONFIG_INVALID")) reason = 3;
            else if (has("code=DB_INIT_MARKER_INVALID")) reason = 4;
            else if (has("code=RESTORE_JOURNAL_PRESENT")) reason = 5;
            else if (has("code=RUNTIME_ALREADY_RUNNING")) reason = 6;
            else if (has("code=RUNTIME_LOCKED")) reason = 7;
            else if (has("code=AUTH_PORT_IN_USE")) reason = 8;
            else if (has("code=WORLD_PORT_IN_USE")) reason = 9;
            else if (has("code=LOCK_FAILED")) reason = 10;
            else if (has("code=PROC_READ_FAILED")) reason = 11;
            else if (has("code=SPAWN_FAILED")) reason = 12;
            else if (has("code=STATE_CORRUPT") || has("code=STATE_READ_FAILED")) reason = 13;
            else if (has("code=PLAYERBOTS_CONFIG_FAILED")) reason = 14;
            else if (has("code=ORPHANED")) reason = 15;
            else if (has("code=DIR_CREATE_FAILED")) reason = 16;
            else if (has("code=UNSAFE_PATH")) reason = 17;
            else if (has("code=NOT_EXECUTABLE") || has("code=MISSING_FILE")) reason = 18;
            else if (has("code=LOG_")) reason = 19;
            else if (has("code=STOP_")) reason = 20;
            else if (has("code=FSYNC_FAILED") || has("code=READ_FAILED") ||
                     has("code=WRITE_FAILED") || has("code=CLEANUP_FAILED")) reason = 21;
            else if (has("code=INTERNAL_ERROR")) reason = 22;
            else {
                static char const* const kListenerSuffixes[] = {
                    "SOCKET_FAILED", "OPTION_FAILED", "BIND_FAILED", "LISTEN_FAILED",
                    "INVALID_FD", "BAD_EXPECTED_ADDRESS", "BAD_EXPECTED_PORT",
                    "NOT_SOCKET", "NOT_TCP_AF_INET", "NOT_STREAM", "NOT_TCP_PROTOCOL",
                    "NOT_LISTENING", "REUSEPORT_UNREADABLE", "REUSEPORT_SET",
                    "GETSOCKNAME_FAILED", "WRONG_BOUND_FAMILY", "NON_LOOPBACK_BIND",
                    "WRONG_PORT", "SOCKET_IDENTITY_UNAVAILABLE", "INVALID",
                    "START_TIMEOUT", "REVOKED"
                };
                auto has_code = [&](std::string const& value) {
                    std::string needle = "code=" + value;
                    size_t pos = out.find(needle);
                    if (pos == std::string::npos) return false;
                    size_t end = pos + needle.size();
                    return end == out.size() || out[end] == '\n' ||
                           out[end] == '\r' || out[end] == ' ' || out[end] == '\t';
                };
                for (int role = 0; role < 2; ++role) {
                    std::string prefix = role == 0 ? "AUTH_LISTENER_" : "WORLD_LISTENER_";
                    for (size_t i = 0; i < sizeof(kListenerSuffixes) / sizeof(kListenerSuffixes[0]); ++i) {
                        if (has_code(prefix + kListenerSuffixes[i])) {
                            reason = 30 + static_cast<int>(i) * 2 + role;
                            break;
                        }
                    }
                    if (reason >= 30) break;
                }
                if (reason == 24 && has("code=")) reason = 23;
            }
            int code = 200000 + reason * 1000 + status;
            rr.stop_signal(false);
            emit_check("readiness", "fail", code);
            fail(code);
        }
        rr.stop_signal(false);
        emit_check("readiness", "fail", 123);
        fail(123);
    }
    return rr;
}

inline uint64_t pid_start_time(pid_t pid)
{
    if (pid <= 0) return 0;
    std::string path = "/proc/" + std::to_string(static_cast<long long>(pid)) + "/stat";
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    char buf[4096];
    std::string data;
    for (;;) {
        ssize_t n = ::read(fd, buf, sizeof(buf));
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        data.append(buf, static_cast<size_t>(n));
        if (data.size() > 65536) break;
    }
    ::close(fd);
    size_t end = data.rfind(')');
    if (end == std::string::npos || end + 2 >= data.size()) return 0;
    std::istringstream in(data.substr(end + 2));
    std::vector<std::string> fields;
    std::string t;
    while (in >> t) fields.push_back(t);
    if (fields.empty() || fields.size() <= 19 || fields[0] == "Z") return 0;
    return std::strtoull(fields[19].c_str(), nullptr, 10);
}

inline bool pid_matches(const std::string& pid_text, const std::string& start_text)
{
    pid_t pid = static_cast<pid_t>(std::atoll(pid_text.c_str()));
    if (pid <= 0 || start_text.empty() || start_text == "0") return false;
    uint64_t cur = pid_start_time(pid);
    return cur != 0 && std::to_string(cur) == start_text;
}

inline bool pid_file_matches(const std::string& path, pid_t expected)
{
    if (!is_regular(path)) return false;
    std::string text = trim(read_file_or_empty(path, 1024));
    return !text.empty() && static_cast<pid_t>(std::atoll(text.c_str())) == expected;
}

inline bool runtime_state_ready_consistent(const std::map<std::string, std::string>& st)
{
    auto get = [&](const char* key) -> std::string {
        auto it = st.find(key);
        return it == st.end() ? std::string() : it->second;
    };
    if (get("state") != "running" || get("db_state") != "ready" ||
        get("auth_state") != "ready" || get("world_state") != "ready")
        return false;
    if (get("auth_listener_state") != "verified" ||
        get("world_listener_state") != "verified")
        return false;
    std::string auth_gen = get("auth_listener_generation");
    std::string world_gen = get("world_listener_generation");
    if (!is_hex32_text(auth_gen) || !is_hex32_text(world_gen) ||
        auth_gen == world_gen || !is_hex32_text(get("listener_verify_token")))
        return false;
    if (!pid_matches(get("db_pid"), get("db_start")) ||
        !pid_matches(get("auth_pid"), get("auth_start")) ||
        !pid_matches(get("world_pid"), get("world_start")))
        return false;
    return true;
}

inline int run_fake_service(const std::string& config_path)
{
    auto kv = parse_key_values(read_file_or_empty(config_path, 4 * 1024 * 1024));
    std::string base = basename_of(config_path);
    bool is_auth = base.find("authserver") != std::string::npos;
    bool is_world = base.find("worldserver") != std::string::npos;
    if (!is_auth && !is_world) return 1;
    std::string bind_ip = kv["BindIP"];
    int port = std::atoi(is_auth ? kv["RealmServerPort"].c_str() : kv["WorldServerPort"].c_str());
    std::string pid_path = kv["PidFile"];
    std::string log_dir = kv["LogsDir"];
    auto fail_marker = [&](const std::string& reason) {
        if (!is_world || log_dir.empty()) return;
        std::string marker = path_join(log_dir, ".rm-fake-world-error");
        int fd = ::open(marker.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
        if (fd >= 0) {
            ssize_t ignored = ::write(fd, reason.data(), reason.size());
            (void)ignored;
            ::close(fd);
        }
    };
    if (bind_ip != "127.0.0.1" || port <= 0 || port > 65535 || pid_path.empty()) {
        fail_marker("config");
        return 1;
    }
    static volatile sig_atomic_t stop = 0;
    auto handler = [](int) { stop = 1; };
    struct sigaction sa {};
    sa.sa_handler = handler;
    sigemptyset(&sa.sa_mask);
    ::sigaction(SIGTERM, &sa, nullptr);
    ::sigaction(SIGINT, &sa, nullptr);
    ::sigaction(SIGHUP, &sa, nullptr);
    ::signal(SIGPIPE, SIG_IGN);
    char const* supervised = std::getenv(loa_listener::kSupervisedEnv);
    char const* role_env = std::getenv(loa_listener::kRoleEnv);
    char const* generation = std::getenv(loa_listener::kGenerationEnv);
    char const* challenge = std::getenv(loa_listener::kChallengeEnv);
    char const* port_env = std::getenv(loa_listener::kPortEnv);
    char const* proof_env = std::getenv(loa_listener::kProofFdEnv);
    if (!supervised || std::strcmp(supervised, "1") != 0 || !role_env ||
        !generation || !challenge || !port_env || !proof_env ||
        std::strcmp(role_env, is_auth ? "auth" : "world") != 0 ||
        !loa_listener::IsHex32(generation) || !loa_listener::IsHex32(challenge) ||
        std::atoi(port_env) != port) {
        fail_marker("listener_env");
        return 1;
    }
    char* end = nullptr;
    errno = 0;
    long proof_long = std::strtol(proof_env, &end, 10);
    if (errno != 0 || !end || *end != '\0' || proof_long < 3 || proof_long > 1000000) {
        fail_marker("listener_env");
        return 1;
    }
    int proof_fd = static_cast<int>(proof_long);
    if (!loa_listener::EnablePassCred(proof_fd)) {
        fail_marker("listener_channel");
        return 1;
    }
    loa_listener::Role role = is_auth ? loa_listener::RoleAuth : loa_listener::RoleWorld;
    loa_listener::Frame adopt {};
    int listen_fd = -1;
    loa_listener::PeerCred supervisor_cred;
    std::string protocol_error;
    if (!loa_listener::RecvFrame(proof_fd, adopt, listen_fd, supervisor_cred, true,
                                 loa_listener::kHandshakeTimeoutMs, protocol_error) ||
        !loa_listener::ValidateFrameHeader(adopt, protocol_error) ||
        adopt.type != loa_listener::MsgAdopt ||
        adopt.role != static_cast<uint32_t>(role) ||
        adopt.port != static_cast<uint32_t>(port) ||
        loa_listener::FrameGeneration(adopt) != generation ||
        loa_listener::FrameNonce(adopt) != challenge ||
        !supervisor_cred.valid || supervisor_cred.pid != ::getppid() ||
        supervisor_cred.uid != ::getuid() || supervisor_cred.gid != ::getgid()) {
        if (listen_fd >= 0) ::close(listen_fd);
        fail_marker("listener_adopt");
        return 1;
    }
    loa_listener::SocketIdentity listener_identity;
    if (!loa_listener::ValidateListenerFd(listen_fd, bind_ip, static_cast<uint16_t>(port),
                                         &listener_identity, protocol_error)) {
        ::close(listen_fd);
        fail_marker("listener_validate");
        return 1;
    }
    loa_listener::Frame initial_proof {};
    loa_listener::FillFrame(initial_proof, loa_listener::MsgProof, role,
                            static_cast<uint16_t>(port), generation, challenge);
    if (!loa_listener::SendFrame(proof_fd, initial_proof, listen_fd,
                                 loa_listener::kHandshakeTimeoutMs, protocol_error)) {
        ::close(listen_fd);
        fail_marker("listener_proof");
        return 1;
    }
    int flags = ::fcntl(listen_fd, F_GETFL, 0);
    if (flags >= 0) ::fcntl(listen_fd, F_SETFL, flags | O_NONBLOCK);
    write_file_atomic(pid_path, std::to_string(static_cast<long long>(::getpid())) + "\n", 0600);
    if (is_world) {
        std::string log_path = path_join(log_dir, "Server.log");
        int fd = ::open(log_path.c_str(), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
        if (fd >= 0) {
            std::string line = "World initialized in 1 ms\n";
            ssize_t ignored = ::write(fd, line.data(), line.size());
            (void)ignored;
            ::fsync(fd);
            ::close(fd);
        }
    }
    while (!stop) {
        pollfd pfds[2] = {{listen_fd, POLLIN, 0}, {proof_fd, POLLIN, 0}};
        int pr = ::poll(pfds, 2, 100);
        if (pr > 0 && (pfds[0].revents & POLLIN)) {
            int cfd = ::accept(listen_fd, nullptr, nullptr);
            if (cfd >= 0) ::close(cfd);
        }
        if (pr > 0 && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR | POLLNVAL))) {
            if (!(pfds[1].revents & POLLIN)) {
                ::close(listen_fd);
                ::close(proof_fd);
                ::unlink(pid_path.c_str());
                return 1;
            }
            loa_listener::Frame request {};
            int unexpected_fd = -1;
            loa_listener::PeerCred sender;
            if (!loa_listener::RecvFrame(proof_fd, request, unexpected_fd, sender, false,
                                         loa_listener::kVerifyTimeoutMs, protocol_error)) {
                if (unexpected_fd >= 0) ::close(unexpected_fd);
                ::close(listen_fd);
                ::close(proof_fd);
                ::unlink(pid_path.c_str());
                return 1;
            }
            loa_listener::SocketIdentity current;
            if (!loa_listener::ValidateFrameHeader(request, protocol_error) ||
                request.type != loa_listener::MsgVerify ||
                request.role != static_cast<uint32_t>(role) ||
                request.port != static_cast<uint32_t>(port) ||
                loa_listener::FrameGeneration(request) != generation ||
                !sender.valid || sender.pid != supervisor_cred.pid ||
                sender.uid != supervisor_cred.uid || sender.gid != supervisor_cred.gid ||
                !loa_listener::ValidateListenerFd(listen_fd, bind_ip,
                                                  static_cast<uint16_t>(port),
                                                  &current, protocol_error) ||
                !loa_listener::SameIdentity(current, listener_identity)) {
                ::close(listen_fd);
                ::close(proof_fd);
                ::unlink(pid_path.c_str());
                return 1;
            }
            loa_listener::Frame proof {};
            loa_listener::FillFrame(proof, loa_listener::MsgProof, role,
                                    static_cast<uint16_t>(port), generation,
                                    loa_listener::FrameNonce(request));
            if (!loa_listener::SendFrame(proof_fd, proof, listen_fd,
                                         loa_listener::kVerifyTimeoutMs, protocol_error)) {
                ::close(listen_fd);
                ::close(proof_fd);
                ::unlink(pid_path.c_str());
                return 1;
            }
        }
    }
    ::close(listen_fd);
    ::close(proof_fd);
    ::unlink(pid_path.c_str());
    return 0;
}

}  // namespace rm

#endif
