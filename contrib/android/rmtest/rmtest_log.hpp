#ifndef RMTEST_LOG_HPP
#define RMTEST_LOG_HPP
#include <algorithm>
#include <chrono>
#include <cerrno>
#include <cstdint>
#include <fcntl.h>
#include <sstream>
#include <string>
#include <sys/stat.h>
#include <unistd.h>

namespace rm {

inline int64_t log_now_ms()
{
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

inline int64_t file_size_or_zero(const std::string& path)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) == 0 && S_ISREG(st.st_mode)) return st.st_size;
    return 0;
}

struct LogWindow {
    std::string path;
    int64_t offset = 0;
    uint64_t dev = 0;
    uint64_t ino = 0;
};

inline bool prepare_log_window(const std::string& path, LogWindow& window, std::string& error)
{
    int fd = ::open(path.c_str(), O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0) {
        error = "open";
        return false;
    }
    struct stat st {};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        ::close(fd);
        error = "stat";
        return false;
    }
    if (::ftruncate(fd, 0) != 0) {
        ::close(fd);
        error = "truncate";
        return false;
    }
    struct stat after {};
    if (::fstat(fd, &after) != 0 || after.st_size != 0) {
        ::close(fd);
        error = "verify";
        return false;
    }
    ::close(fd);
    window.path = path;
    window.offset = 0;
    window.dev = static_cast<uint64_t>(after.st_dev);
    window.ino = static_cast<uint64_t>(after.st_ino);
    return true;
}

inline bool file_contains_from(const std::string& path, const std::string& needle,
                               int64_t from_offset)
{
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return false;
    struct stat st {};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        ::close(fd);
        return false;
    }
    int64_t start = from_offset;
    if (start < 0 || st.st_size < start) start = 0;
    if (st.st_size > start) {
        std::string data(static_cast<size_t>(st.st_size - start), '\0');
        if (::lseek(fd, start, SEEK_SET) == start) {
            size_t done = 0;
            while (done < data.size()) {
                ssize_t n = ::read(fd, data.data() + done, data.size() - done);
                if (n < 0 && errno == EINTR) continue;
                if (n <= 0) break;
                done += static_cast<size_t>(n);
            }
            data.resize(done);
            if (data.find(needle) != std::string::npos) {
                ::close(fd);
                return true;
            }
        }
    }
    ::close(fd);
    return false;
}

inline bool scan_log_window(const LogWindow& window, const std::string& needle)
{
    int fd = ::open(window.path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return false;
    struct stat st {};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        ::close(fd);
        return false;
    }
    int64_t start = window.offset;
    if (static_cast<uint64_t>(st.st_dev) != window.dev ||
        static_cast<uint64_t>(st.st_ino) != window.ino ||
        st.st_size < start)
        start = 0;
    if (st.st_size > start) {
        std::string data(static_cast<size_t>(st.st_size - start), '\0');
        if (::lseek(fd, start, SEEK_SET) == start) {
            size_t done = 0;
            while (done < data.size()) {
                ssize_t n = ::read(fd, data.data() + done, data.size() - done);
                if (n < 0 && errno == EINTR) continue;
                if (n <= 0) break;
                done += static_cast<size_t>(n);
            }
            data.resize(done);
            if (data.find(needle) != std::string::npos) {
                ::close(fd);
                return true;
            }
        }
    }
    ::close(fd);
    return false;
}

inline bool wait_file_contains(const std::string& path, const std::string& needle,
                               int timeout_ms, int64_t from_offset = 0)
{
    int64_t deadline = log_now_ms() + std::max(0, timeout_ms);
    for (;;) {
        if (file_contains_from(path, needle, from_offset)) return true;
        int64_t now = log_now_ms();
        if (now >= deadline) return false;
        int64_t remain = deadline - now;
        int64_t sleep_ms = std::min<int64_t>(250, remain);
        if (sleep_ms <= 0) return false;
        ::usleep(static_cast<useconds_t>(sleep_ms * 1000));
    }
}

struct PlayerbotDiag {
    bool bot_log = false;
    bool bot_db = false;
    bool enabled_yes = false;
    bool module_disabled = false;
    bool creating_accounts = false;
    bool account_created = false;
    bool creating_characters = false;
    bool character_failed = false;
    bool no_unused_names = false;
    bool account_create_failed = false;
    bool not_enough_accounts = false;
    bool new_bots_advisory = false;
    bool login_logged = false;
    bool server_log_nonempty = false;
    bool world_out_nonempty = false;
    bool world_initialized = false;
    bool playerbots_log = false;
    bool loading_config = false;
    bool initializing_ai = false;
    long long rnd_accounts = -1;
    long long add_events = -1;
    long long char_count = -1;
};

inline std::string format_playerbot_diag(const PlayerbotDiag& d)
{
    std::ostringstream out;
    out << "RM_DETAIL playerbots";
    auto b = [&](const char* name, bool value) {
        out << " " << name << "=" << (value ? 1 : 0);
    };
    auto n = [&](const char* name, long long value) {
        out << " " << name << "=" << value;
    };
    b("bot_log", d.bot_log);
    b("bot_db", d.bot_db);
    b("enabled_yes", d.enabled_yes);
    b("module_disabled", d.module_disabled);
    b("creating_accounts", d.creating_accounts);
    b("account_created", d.account_created);
    b("creating_characters", d.creating_characters);
    b("character_failed", d.character_failed);
    b("no_unused_names", d.no_unused_names);
    b("account_create_failed", d.account_create_failed);
    b("not_enough_accounts", d.not_enough_accounts);
    b("new_bots_advisory", d.new_bots_advisory);
    b("login_logged", d.login_logged);
    b("server_log_nonempty", d.server_log_nonempty);
    b("world_out_nonempty", d.world_out_nonempty);
    b("world_initialized", d.world_initialized);
    b("playerbots_log", d.playerbots_log);
    b("loading_config", d.loading_config);
    b("initializing_ai", d.initializing_ai);
    n("rnd_accounts", d.rnd_accounts);
    n("add_events", d.add_events);
    n("char_count", d.char_count);
    return out.str() + "\n";
}

}  // namespace rm

#endif
