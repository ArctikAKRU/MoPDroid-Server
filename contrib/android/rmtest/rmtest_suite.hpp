#ifndef RMTEST_SUITE_HPP
#define RMTEST_SUITE_HPP
#include "rmtest_common.hpp"

namespace rm {

struct Credentials {
    std::string user;
    std::string password;
    std::string root_password;
};

struct GameInfo {
    std::string manifest;
    std::string data_dir;
    long long files = 0;
};

struct Suite {
    std::string name;
    std::string root;
    std::string runtime_dir;
    std::string lib_dir;
    std::string state_root;
    std::string config_dir;
    std::string run_dir;
    std::string log_dir;
    std::string tmp_dir;
    std::string db_dir;
    std::string state_config_dir;
    std::string cred_state_path;
    std::string checkpoint_dir;
    std::string socket_path;
    std::string driver_path;
    Credentials creds;
    int lock_fd = -1;
    int64_t start_ms = 0;
    bool initialized = false;

    ~Suite()
    {
        if (lock_fd >= 0) {
            ::flock(lock_fd, LOCK_UN);
            ::close(lock_fd);
        }
    }
};

// The device watchdog supplies the allowed working time after shutdown reserve.
inline int suite_budget_ms()
{
    const char* raw = std::getenv("RM_DRIVER_BUDGET_MS");
    if (!raw || !*raw) return 388000;
    char* end = nullptr;
    long value = std::strtol(raw, &end, 10);
    if (*end || value < 1000 || value > 3540000) return 388000;
    return static_cast<int>(value);
}

inline int budget_ms(const Suite& s, int want)
{
    int64_t deadline = s.start_ms + suite_budget_ms();
    int64_t remain = deadline - now_ms();
    if (remain < 1000) return 1000;
    if (remain < want) return static_cast<int>(remain);
    return want;
}

inline std::string self_executable()
{
    char buf[PATH_MAX];
    ssize_t n = ::readlink("/proc/self/exe", buf, sizeof(buf) - 1);
    if (n <= 0) fail(3);
    buf[n] = 0;
    std::string path(buf);
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) fail(3);
    if (::access(path.c_str(), X_OK) != 0) fail(3);
    return path;
}

inline bool is_dir(const std::string& p)
{
    struct stat st {};
    return path_exists_stat(p, &st) && S_ISDIR(st.st_mode);
}

inline bool is_regular(const std::string& p)
{
    struct stat st {};
    return path_exists_lstat(p, &st) && S_ISREG(st.st_mode) && !S_ISLNK(st.st_mode);
}

inline void suite_init(Suite& s, const std::string& name, const std::string& root_arg,
                       const std::string& lib_arg)
{
    s.name = name;
    s.start_ms = now_ms();
    if (root_arg.empty() || root_arg[0] != '/' || lib_arg.empty() || lib_arg[0] != '/')
        fail(2);
    s.root = root_arg;
    while (s.root.size() > 1 && s.root.back() == '/') s.root.pop_back();
    struct stat rst {};
    if (::stat(s.root.c_str(), &rst) != 0 || !S_ISDIR(rst.st_mode)) fail(2);
    std::string runtime_candidate = path_join(s.root, "runtime");
    if (is_dir(path_join(runtime_candidate, "templates")) &&
        is_regular(path_join(runtime_candidate, "share/mariadb/bootstrap.sql"))) {
        s.runtime_dir = real_or_abs(runtime_candidate);
    } else {
        s.runtime_dir = real_or_abs(s.root);
    }
    for (const char* rel : {"templates/mariadb.cnf.in", "templates/authserver.conf.in",
                            "templates/worldserver.conf.in", "templates/playerbots.conf.in",
                            "templates/post-init.sql.in", "share/mariadb/bootstrap.sql",
                            "share/mariadb/mariadb_upgrade_info"}) {
        if (!is_regular(path_join(s.runtime_dir, rel))) fail(2);
    }
    s.lib_dir = real_or_abs(lib_arg);
    for (const char* lib : {"libmariadbd.so", "libmariadb_cli.so", "libcompanion_db.so",
                            "libcompanion_runtime.so", "libcompanion_data.so",
                            "libauthserver.so", "libworldserver.so"}) {
        std::string p = path_join(s.lib_dir, lib);
        struct stat st {};
        if (!path_exists_lstat(p, &st) || !S_ISREG(st.st_mode) || ::access(p.c_str(), X_OK) != 0)
            fail(2);
    }
    s.driver_path = self_executable();
    std::string parent = dirname_of(s.root);
    s.state_root = path_join(parent, "rm-server-state");
    mkdir_p(s.state_root, 0700);
    mkdir_p(path_join(s.state_root, "config"), 0700);
    mkdir_p(path_join(s.state_root, "checkpoints"), 0700);
    s.config_dir = path_join(s.root, "config");
    s.run_dir = path_join(s.root, "run");
    s.log_dir = path_join(s.root, "log");
    s.tmp_dir = path_join(s.root, "tmp");
    mkdir_p(s.config_dir, 0700);
    mkdir_p(s.run_dir, 0700);
    mkdir_p(s.log_dir, 0700);
    mkdir_p(s.tmp_dir, 0700);
    s.db_dir = path_join(s.state_root, "db");
    s.state_config_dir = path_join(s.state_root, "config");
    s.cred_state_path = path_join(s.state_config_dir, "db-credentials");
    s.checkpoint_dir = path_join(s.state_root, "checkpoints");
    s.socket_path = path_join(s.run_dir, "db.sock");
    ::setenv("MYSQL_UNIX_PORT", s.socket_path.c_str(), 1);
    std::string lock_path = path_join(s.state_root, "lock");
    s.lock_fd = ::open(lock_path.c_str(), O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (s.lock_fd < 0) fail(4);
    if (::flock(s.lock_fd, LOCK_EX | LOCK_NB) != 0) fail(4);
}

inline Credentials parse_credentials(const std::string& text)
{
    auto kv = parse_key_values(text);
    Credentials c;
    c.user = kv["DB_USER"];
    c.password = kv["DB_PASSWORD"];
    c.root_password = kv["DB_ROOT_PASSWORD"];
    if (c.user.empty() || c.password.empty() || c.root_password.empty()) fail(4);
    return c;
}

inline std::string render_template(const std::string& tmpl,
                                   const std::map<std::string, std::string>& vars)
{
    std::string out;
    out.reserve(tmpl.size() + 4096);
    size_t pos = 0;
    while (pos < tmpl.size()) {
        size_t open = tmpl.find("{{", pos);
        if (open == std::string::npos) {
            out.append(tmpl, pos, std::string::npos);
            break;
        }
        out.append(tmpl, pos, open - pos);
        size_t close = tmpl.find("}}", open + 2);
        if (close == std::string::npos) fail(10);
        std::string key = tmpl.substr(open + 2, close - open - 2);
        auto it = vars.find(key);
        if (it == vars.end()) fail(10);
        out += it->second;
        pos = close + 2;
    }
    if (out.find("{{") != std::string::npos) fail(10);
    return out;
}

inline void replace_config_key(std::string& content, const std::string& key,
                               const std::string& value)
{
    std::vector<std::string> lines = split_lines(content);
    bool found = false;
    for (std::string& line : lines) {
        std::string item = trim(line);
        if (item.rfind(key, 0) == 0) {
            size_t k = key.size();
            while (k < item.size() && (item[k] == ' ' || item[k] == '\t')) ++k;
            if (k < item.size() && item[k] == '=') {
                line = key + " = " + value;
                found = true;
            }
        }
    }
    if (!found) fail(10);
    std::ostringstream out;
    for (const std::string& line : lines) out << line << "\n";
    content = out.str();
}

inline void suite_render_configs(Suite& s, const std::string& data_dir, int bots)
{
    std::string tmpls[4];
    const char* names[4] = {"mariadb.cnf.in", "authserver.conf.in",
                            "worldserver.conf.in", "playerbots.conf.in"};
    for (int i = 0; i < 4; ++i) {
        tmpls[i] = read_file_limited(
            path_join(s.runtime_dir, path_join("templates", names[i])), 4 * 1024 * 1024);
    }
    std::map<std::string, std::string> vars = {
        {"RUNTIME_DIR", s.runtime_dir},
        {"DB_DATA_DIR", s.db_dir},
        {"DB_TMP_DIR", s.tmp_dir},
        {"DB_SOCKET", s.socket_path},
        {"RUN_DIR", s.run_dir},
        {"LOG_DIR", s.log_dir},
        {"DATA_DIR", data_dir},
        {"MYSQL_CLI", path_join(s.lib_dir, "libmariadb_cli.so")},
        {"DB_USER", s.creds.user},
        {"DB_PASSWORD", s.creds.password},
        {"DB_ROOT_PASSWORD", s.creds.root_password},
        {"AUTH_PORT", "43924"},
        {"WORLD_PORT", "48085"},
        {"PLAYERBOTS_ENABLED", bots > 0 ? "1" : "0"},
        {"PLAYERBOTS_RANDOM_AUTOLOGIN", bots > 0 ? "1" : "0"},
        {"PLAYERBOTS_MIN_RANDOM_BOTS", std::to_string(bots)},
        {"PLAYERBOTS_MAX_RANDOM_BOTS", std::to_string(bots)},
        {"PLAYERBOTS_RANDOM_ACCOUNT_COUNT", bots > 0 ? "1" : "0"},
        {"PLAYERBOTS_ADDCLASS_ACCOUNT_POOL", "0"},
        {"PLAYERBOTS_RANDOM_LOGIN_AT_STARTUP", bots > 0 ? "1" : "0"},
    };
    std::string mariadb = render_template(tmpls[0], vars);
    std::string auth = render_template(tmpls[1], vars);
    std::string world = render_template(tmpls[2], vars);
    std::string pb = render_template(tmpls[3], vars);
    replace_config_key(auth, "Updates.EnableDatabases", "0");
    replace_config_key(auth, "Updates.AutoSetup", "0");
    replace_config_key(world, "Updates.EnableDatabases", "0");
    replace_config_key(world, "Updates.AutoSetup", "0");
    replace_config_key(world, "Updates.Redundancy", "0");
    replace_config_key(world, "Updates.AllowRehash", "0");
    replace_config_key(world, "Updates.ArchivedRedundancy", "0");
    replace_config_key(world, "Updates.CleanDeadRefMaxCount", "0");
    write_file_atomic(path_join(s.config_dir, "mariadb.cnf"), mariadb, 0600);
    write_file_atomic(path_join(s.config_dir, "authserver.conf"), auth, 0600);
    write_file_atomic(path_join(s.config_dir, "worldserver.conf"), world, 0600);
    write_file_atomic(path_join(s.config_dir, "playerbots.conf"), pb, 0600);
    std::string creds_text = "DB_USER=" + s.creds.user + "\nDB_PASSWORD=" +
                             s.creds.password + "\nDB_ROOT_PASSWORD=" +
                             s.creds.root_password + "\n";
    write_file_atomic(path_join(s.config_dir, "db-credentials"), creds_text, 0600);
}

inline void suite_ensure_initialized(Suite& s)
{
    if (s.initialized) return;
    std::string marker = path_join(s.db_dir, ".loa-init-complete");
    bool marker_ok = is_regular(marker);
    bool cred_ok = is_regular(s.cred_state_path);
    if (marker_ok && cred_ok) {
        s.creds = parse_credentials(read_file_limited(s.cred_state_path, 65536));
        s.initialized = true;
        return;
    }
    if (marker_ok && !cred_ok) fail(4);
    if (!marker_ok) {
        struct stat st {};
        if (path_exists_lstat(s.db_dir, &st) && (S_ISLNK(st.st_mode) || !S_ISDIR(st.st_mode)))
            fail(4);
    }
    std::vector<std::string> argv = {
        path_join(s.lib_dir, "libcompanion_db.so"), "init",
        "--runtime-dir", s.runtime_dir,
        "--config-dir", s.config_dir,
        "--db-data-dir", s.db_dir,
        "--run-dir", s.run_dir,
        "--tmp-dir", s.tmp_dir,
        "--log-dir", s.log_dir,
        "--game-data-dir", path_join(s.state_root, "lifecycle-data"),
        "--socket", s.socket_path,
        "--mariadbd", path_join(s.lib_dir, "libmariadbd.so"),
        "--mariadb-cli", path_join(s.lib_dir, "libmariadb_cli.so"),
        "--auth-port", "43924",
        "--world-port", "48085",
        "--init-timeout", "120",
        "--ready-timeout", "30",
        "--playerbots-bots", "0",
    };
    ProcResult r = run_process(argv, s.root, "", "", budget_ms(s, 190000), 65536);
    if (r.timed_out || r.exit_code != 0 || r.out.find("COMPANION_DB_INIT_OK") == std::string::npos)
        fail(4);
    std::string root_creds = read_file_limited(path_join(s.config_dir, "db-credentials"), 65536);
    s.creds = parse_credentials(root_creds);
    write_file_atomic(s.cred_state_path, root_creds, 0600);
    s.initialized = true;
}

inline std::string make_client_cnf(Suite& s, const std::string& user,
                                   const std::string& password)
{
    static int seq = 0;
    std::string path = path_join(s.run_dir, "client-" +
                                 std::to_string(static_cast<long long>(::getpid())) + "-" +
                                 std::to_string(++seq) + ".cnf");
    std::string content = "[client]\nuser=" + user + "\npassword=" + password +
                          "\nsocket=\"" + s.socket_path +
                          "\"\nprotocol=socket\nconnect-timeout=5\n";
    write_file_atomic(path, content, 0600);
    return path;
}

inline ProcResult run_sql(Suite& s, const std::string& db, const std::string& sql,
                          const std::string& input_file, int timeout_ms)
{
    std::string cnf = make_client_cnf(s, s.creds.user, s.creds.password);
    std::vector<std::string> argv = {
        path_join(s.lib_dir, "libmariadb_cli.so"),
        "--defaults-file=" + cnf, "-N", "-B"
    };
    if (!db.empty()) argv.push_back("--database=" + db);
    ProcResult r = run_process(argv, s.root, sql, input_file, budget_ms(s, timeout_ms), 128 * 1024);
    ::unlink(cnf.c_str());
    return r;
}

inline ProcResult run_sql_range(Suite& s, const std::string& db, const std::string& input_file,
                                long long prefix_len, long long offset, long long length,
                                int timeout_ms)
{
    std::string cnf = make_client_cnf(s, s.creds.user, s.creds.password);
    std::vector<std::string> argv = {
        path_join(s.lib_dir, "libmariadb_cli.so"),
        "--defaults-file=" + cnf, "-N", "-B"
    };
    if (!db.empty()) argv.push_back("--database=" + db);
    ProcResult r = run_process(argv, s.root, "", input_file, budget_ms(s, timeout_ms),
                               128 * 1024, offset, length, prefix_len);
    ::unlink(cnf.c_str());
    return r;
}

inline std::string query_one(Suite& s, const std::string& db, const std::string& sql,
                             int timeout_ms = 30000)
{
    ProcResult r = run_sql(s, db, sql, "", timeout_ms);
    if (r.timed_out || r.exit_code != 0) fail(6);
    auto lines = split_lines(r.out);
    if (lines.empty()) fail(6);
    return trim(lines[0]);
}

inline void exec_sql(Suite& s, const std::string& db, const std::string& sql,
                     const std::string& label, int code, int timeout_ms = 30000)
{
    ProcResult r = run_sql(s, db, sql, "", timeout_ms);
    check_or_fail(!r.timed_out && r.exit_code == 0, label, code);
}

struct TempDb {
    Suite* s = nullptr;
    ChildHandle child;
    bool running = false;
    ~TempDb() { if (running) stop(false); }
    void start(Suite& suite, int timeout_ms)
    {
        s = &suite;
        std::vector<std::string> argv = {
            path_join(s->lib_dir, "libmariadbd.so"),
            "--defaults-file=" + path_join(s->config_dir, "mariadb.cnf"),
            "--innodb-flush-log-at-trx-commit=0",
            "--innodb-doublewrite=0",
            "--innodb-flush-method=nosync",
            "--innodb-buffer-pool-size=1G",
            "--innodb-log-buffer-size=64M",
            "--innodb-io-capacity=1000",
            "--max-allowed-packet=64M"
        };
        child = spawn_child(argv, s->config_dir, path_join(s->log_dir, "mariadb-rmtest.out"));
        running = true;
        int64_t deadline = now_ms() + timeout_ms;
        bool ready = false;
        while (now_ms() < deadline) {
            if (socket_connect_unix(s->socket_path)) { ready = true; break; }
            if (child_poll_exit(child)) fail(5);
            ::usleep(100000);
        }
        if (!ready) fail(5);
    }
    bool stop(bool fail_on_error)
    {
        if (!running) return true;
        running = false;
        int rc = stop_child_graceful(child, budget_ms(*s, 30000));
        if (rc != 0 && fail_on_error) fail(18);
        return rc == 0;
    }
};

inline void verify_db_meta(Suite& s)
{
    bool ok = socket_connect_unix(s.socket_path);
    check_or_fail(ok, "socket", 5);
    std::string meta = query_one(s, "", "SELECT VERSION(), @@skip_networking, @@bind_address;", 15000);
    std::vector<std::string> fields;
    std::istringstream in(meta);
    std::string f;
    while (std::getline(in, f, '\t')) fields.push_back(trim(f));
    check_or_fail(fields.size() >= 3 && fields[0].rfind("11.8.", 0) == 0 &&
                  fields[1] == "1" && fields[2] == "127.0.0.1", "db", 5);
}

}  // namespace rm

#endif
