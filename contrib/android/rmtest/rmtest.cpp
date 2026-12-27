#include "rmtest_world.hpp"
#include "rmtest_control.hpp"
#include "rmtest_log.hpp"

namespace rm {

inline bool runtime_status_running(const Suite& s, const RuntimeRun& rr,
                                   std::map<std::string, std::string>* out_state = nullptr)
{
    std::vector<std::string> argv = {
        path_join(s.lib_dir, "libcompanion_runtime.so"), "status",
        "--run-dir", s.run_dir
    };
    ProcResult r = run_process(argv, s.root, "", "", budget_ms(const_cast<Suite&>(s), 15000), 65536);
    if (r.timed_out || r.exit_code != 0) return false;
    if (r.out.find("COMPANION_RUNTIME_STATUS state=running") == std::string::npos) return false;
    auto st = rr.state();
    if (!runtime_state_ready_consistent(st)) return false;
    if (st.count("supervisor_pid") && st.count("supervisor_start") &&
        !pid_matches(st["supervisor_pid"], st["supervisor_start"]))
        return false;
    if (out_state) *out_state = st;
    return true;
}

inline bool runtime_stopped_resources_clean(
    Suite& s, const std::map<std::string, std::string>& before,
    const std::map<pid_t, std::string>& tree, std::string* detail = nullptr)
{
    auto set_detail = [&](const char* value) {
        if (detail) *detail = value;
    };
    if (!process_tree_gone(tree, 10000)) {
        set_detail("process_tree_alive");
        return false;
    }
    for (const char* role : {"db", "auth", "world"}) {
        std::string pid_key = std::string(role) + "_pid";
        std::string start_key = std::string(role) + "_start";
        auto pit = before.find(pid_key);
        auto sit = before.find(start_key);
        if (pit != before.end() && sit != before.end() &&
            pid_matches(pit->second, sit->second)) {
            set_detail("tracked_child_alive");
            return false;
        }
    }
    PortRebindResult auth_port = probe_tcp_loopback_port_release(43924);
    if (!auth_port.ok()) {
        set_detail("auth_port_not_released");
        return false;
    }
    PortRebindResult world_port = probe_tcp_loopback_port_release(48085);
    if (!world_port.ok()) {
        set_detail("world_port_not_released");
        return false;
    }
    if (socket_connect_unix(s.socket_path)) {
        set_detail("db_socket_still_open");
        return false;
    }
    if (path_exists_lstat(s.socket_path)) {
        set_detail("db_socket_file_present");
        return false;
    }
    return true;
}

inline bool runtime_services_running_exact(Suite& s, const std::string& cfg_path,
                                           std::string* diag = nullptr)
{
    ProcResult bst = run_backend_cli(s, cfg_path, "status", 15000);
    if (diag) *diag = bst.out;
    if (bst.timed_out || bst.exit_code != 0) return false;
    std::string state;
    std::string failure_class;
    bool identity_verified = false;
    if (!json_extract_string(bst.out, "state", &state) || state != "running")
        return false;
    if (!json_extract_bool(bst.out, "identity_verified", &identity_verified) ||
        !identity_verified)
        return false;
    if (!json_extract_string(bst.out, "failure_class", &failure_class) ||
        failure_class != "none")
        return false;
    if (bst.out.find("\"telemetry\":{\"state\":\"fresh\"") == std::string::npos)
        return false;
    return bst.out.find("\"services\":[{\"name\":\"auth\",\"state\":\"running\",\"ready\":true},"
                        "{\"name\":\"world\",\"state\":\"running\",\"ready\":true}]") !=
           std::string::npos;
}


inline bool proc_exe_same(pid_t pid, const std::string& expected)
{
    if (pid <= 0 || expected.empty()) return false;
    std::string link_path = "/proc/" + std::to_string(pid) + "/exe";
    char buf[PATH_MAX];
    ssize_t n = ::readlink(link_path.c_str(), buf, sizeof(buf) - 1);
    if (n <= 0) return false;
    buf[n] = 0;
    struct stat actual {};
    struct stat want {};
    if (::stat(link_path.c_str(), &actual) != 0) return false;
    if (::stat(expected.c_str(), &want) != 0) return false;
    return actual.st_dev == want.st_dev && actual.st_ino == want.st_ino;
}

inline bool proc_stat_ppid(pid_t pid, char* state_out, pid_t* ppid_out)
{
    if (pid <= 0) return false;
    std::string path = "/proc/" + std::to_string(pid) + "/stat";
    std::ifstream in(path);
    if (!in) return false;
    std::string line;
    if (!std::getline(in, line)) return false;
    size_t rp = line.rfind(')');
    if (rp == std::string::npos || rp + 2 >= line.size()) return false;
    std::istringstream fields(line.substr(rp + 2));
    char state = '?';
    long long ppid = -1;
    if (!(fields >> state >> ppid)) return false;
    if (state_out) *state_out = state;
    if (ppid_out) *ppid_out = static_cast<pid_t>(ppid);
    return true;
}

inline std::set<pid_t> process_children(pid_t parent)
{
    std::set<pid_t> out;
    DIR* dir = ::opendir("/proc");
    if (!dir) return out;
    while (dirent* ent = ::readdir(dir)) {
        if (!ent->d_name[0] || ent->d_name[0] < '0' || ent->d_name[0] > '9')
            continue;
        pid_t pid = static_cast<pid_t>(std::atoll(ent->d_name));
        pid_t ppid = -1;
        if (pid > 0 && proc_stat_ppid(pid, nullptr, &ppid) && ppid == parent)
            out.insert(pid);
    }
    ::closedir(dir);
    return out;
}

inline bool runtime_role_identities_verified(Suite& s,
                                             const std::map<std::string, std::string>& st,
                                             std::string* detail)
{
    auto set_detail = [&](const char* value) { if (detail) *detail = value; };
    auto get = [&](const char* key) -> std::string {
        auto it = st.find(key);
        return it == st.end() ? std::string() : it->second;
    };
    if (get("restart_count") != "0") {
        set_detail("restart_count_nonzero");
        return false;
    }
    long long sup = std::atoll(get("supervisor_pid").c_str());
    long long db = std::atoll(get("db_pid").c_str());
    long long auth = std::atoll(get("auth_pid").c_str());
    long long world = std::atoll(get("world_pid").c_str());
    if (sup <= 0 || db <= 0 || auth <= 0 || world <= 0 ||
        sup == db || sup == auth || sup == world ||
        db == auth || db == world || auth == world) {
        set_detail("role_pids_not_distinct");
        return false;
    }
    std::string db_bin = path_join(s.lib_dir, "libmariadbd.so");
    std::string auth_bin = path_join(s.lib_dir, "libauthserver.so");
    std::string world_bin = path_join(s.lib_dir, "libworldserver.so");
    std::string runtime_bin = path_join(s.lib_dir, "libcompanion_runtime.so");
    if (db_bin == s.driver_path || auth_bin == s.driver_path ||
        world_bin == s.driver_path || runtime_bin == s.driver_path) {
        set_detail("driver_substitution");
        return false;
    }
    if (!pid_matches(get("supervisor_pid"), get("supervisor_start")) ||
        !proc_exe_same(static_cast<pid_t>(sup), runtime_bin)) {
        set_detail("supervisor_identity");
        return false;
    }
    if (!pid_matches(get("db_pid"), get("db_start")) ||
        !proc_exe_same(static_cast<pid_t>(db), db_bin)) {
        set_detail("db_identity");
        return false;
    }
    if (!pid_matches(get("auth_pid"), get("auth_start")) ||
        !proc_exe_same(static_cast<pid_t>(auth), auth_bin)) {
        set_detail("auth_identity");
        return false;
    }
    if (!pid_matches(get("world_pid"), get("world_start")) ||
        !proc_exe_same(static_cast<pid_t>(world), world_bin)) {
        set_detail("world_identity");
        return false;
    }
    std::set<pid_t> direct = process_children(static_cast<pid_t>(sup));
    std::set<pid_t> expected = {
        static_cast<pid_t>(db), static_cast<pid_t>(auth), static_cast<pid_t>(world)
    };
    if (direct != expected) {
        set_detail("direct_child_role_set");
        return false;
    }
    return true;
}

inline std::string runtime_identity_signature(
    const std::map<std::string, std::string>& st)
{
    static const char* const keys[] = {
        "supervisor_pid", "supervisor_start", "db_pid", "db_start",
        "auth_pid", "auth_start", "world_pid", "world_start",
        "restart_count", "listener_verify_token",
        "auth_listener_generation", "world_listener_generation"
    };
    std::string out;
    size_t index = 0;
    for (const char* key : keys) {
        if (index++) out += '|';
        auto it = st.find(key);
        out += it == st.end() ? std::string() : it->second;
    }
    return out;
}

inline bool self_children_clean(std::string* detail = nullptr)
{
    std::set<pid_t> kids = process_children(::getpid());
    if (!kids.empty()) {
        if (detail) *detail = "orphan_child_alive";
        return false;
    }
    return true;
}

inline bool persistence_tokens_match(Suite& s,
                                     const std::vector<std::string>& tokens,
                                     int timeout_ms = 15000)
{
    ProcResult r = run_sql(s, "auth",
        "SELECT `id`,`token` FROM `rm_lifecycle_probe` ORDER BY `id`;",
        "", timeout_ms);
    if (r.timed_out || r.exit_code != 0) return false;
    auto lines = split_lines(r.out);
    if (lines.size() != tokens.size()) return false;
    for (size_t i = 0; i < tokens.size(); ++i) {
        std::string expected = std::to_string(i) + "\t" + tokens[i];
        if (trim(lines[i]) != expected) return false;
    }
    return true;
}

struct PartialStartProbe {
    bool exited = false;
    bool timed_out = false;
    int exit_code = -1;
    std::string code;
    std::string output;
    std::map<std::string, std::string> state;
    bool saw_db_auth_ready = false;
    bool saw_world_ready = false;
};

inline PartialStartProbe run_partial_start_probe(Suite& s, const GameInfo& game,
                                                 int startup_timeout_s)
{
    PartialStartProbe probe;
    RuntimeRun rr = spawn_runtime(s, game, RuntimeMode::Real, 0, startup_timeout_s);
    int64_t deadline = now_ms() + budget_ms(s, startup_timeout_s * 1000 + 8000);
    while (now_ms() < deadline) {
        pump_child_output(rr.child);
        auto st = rr.state();
        if (st["state"] == "starting" && st["db_state"] == "ready" &&
            st["auth_state"] == "ready" &&
            st["auth_listener_state"] == "verified" &&
            st["world_state"] != "ready")
            probe.saw_db_auth_ready = true;
        if (st["state"] == "running" || st["world_state"] == "ready" ||
            st["world_listener_state"] == "verified")
            probe.saw_world_ready = true;
        if (child_poll_exit(rr.child)) {
            probe.exited = true;
            break;
        }
        ::usleep(10000);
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
    if (probe.code.empty())
        probe.code = probe.state.count("last_error") ? probe.state["last_error"] : "";
    return probe;
}

inline ProcResult run_backup_cli(Suite& s, const std::string& command,
                                 const std::string& config_dir,
                                 const std::string& db_dir,
                                 const std::string& backup_dir,
                                 int timeout_ms)
{
    std::vector<std::string> argv = {
        path_join(s.lib_dir, "libcompanion_backup.so"), command,
        "--config-dir", config_dir,
        "--db-data-dir", db_dir,
        "--run-dir", s.run_dir,
        "--log-dir", s.log_dir,
        "--backup-dir", backup_dir
    };
    return run_process(argv, s.root, "", "", budget_ms(s, timeout_ms), 65536);
}

inline void suite_backup_restore(Suite& s)
{
    std::string stamp = std::to_string(static_cast<long long>(::getpid())) + "-" +
                        std::to_string(now_ms());
    std::string backup_dir = path_join(s.tmp_dir, "backup-" + stamp);
    ProcResult br = run_backup_cli(s, "backup", s.config_dir, s.db_dir, backup_dir, 180000);
    if (br.timed_out || br.exit_code != 0 ||
        br.out.find("COMPANION_BACKUP_OK") == std::string::npos) {
        emit_check("backup", "fail", br.timed_out ? 1401 : 1402);
        fail(6);
    }
    if (!is_regular(path_join(backup_dir, "manifest.txt")) ||
        !is_regular(path_join(backup_dir, ".loa-backup-complete")) ||
        !path_mode_is(path_join(backup_dir, "manifest.txt"), 0600) ||
        !path_mode_is(path_join(backup_dir, ".loa-backup-complete"), 0600)) {
        emit_check("backup", "fail", 1403);
        fail(6);
    }
    std::string restored_cfg = path_join(s.tmp_dir, "restored-config-" + stamp);
    std::string restored_db = path_join(s.tmp_dir, "restored-db-" + stamp);
    mkdir_p(restored_cfg, 0700);
    mkdir_p(restored_db, 0700);
    ProcResult rr = run_backup_cli(s, "restore", restored_cfg, restored_db, backup_dir, 180000);
    if (rr.timed_out || rr.exit_code != 0 ||
        rr.out.find("COMPANION_RESTORE_OK") == std::string::npos) {
        emit_check("backup", "fail", rr.timed_out ? 1404 : 1405);
        fail(6);
    }
    if (!is_regular(path_join(restored_cfg, "db-credentials")) ||
        !path_mode_is(path_join(restored_cfg, "db-credentials"), 0600) ||
        !is_regular(path_join(restored_cfg, "mariadb.cnf")) ||
        !is_regular(path_join(restored_db, ".loa-init-complete")) ||
        path_exists_lstat(path_join(s.run_dir, ".restore-journal")) ||
        path_exists_lstat(path_join(s.tmp_dir, ".restored-db-" + stamp + ".restore.old")) ||
        path_exists_lstat(path_join(s.tmp_dir, ".restored-config-" + stamp + ".restore.old"))) {
        emit_check("backup", "fail", 1406);
        fail(6);
    }
    emit_check("backup", "pass");
}

inline void suite_migration(const std::string& root, const std::string& lib)
{
    Suite s;
    suite_init(s, "migration", root, lib);
    suite_ensure_initialized(s);
    std::string data_dir = path_join(s.state_root, "lifecycle-data");
    mkdir_p(data_dir, 0700);
    MigrateInfo info = suite_ensure_migrated(s, data_dir);
    emit_check("db", "pass");
    emit_check("socket", "pass");
    emit_check("sql", "pass", info.table_total);
    emit_check("migration", "pass", info.update_applied);
    emit_check("import", "pass", info.imports);
    suite_backup_restore(s);
    emit_check("shutdown", "pass");
}

inline void suite_combined(const std::string& root, const std::string& lib)
{
    Suite s;
    suite_init(s, "combined", root, lib);
    suite_ensure_initialized(s);
    GameInfo game = discover_game_data(s);
    emit_check("data", "pass", game.files);
    MigrateInfo minfo = suite_ensure_migrated(s, game.data_dir);
    emit_check("sql", "pass", minfo.table_total);
    suite_render_configs(s, game.data_dir, 0);
    emit_check("config", "pass");
    std::string cfg_path = write_backend_config(s, game, true);
    RuntimeRun rr = start_runtime(s, game, RuntimeMode::Real, 0, suite_budget_ms() > 388000 ? 1800 : 260);
    std::map<std::string, std::string> st;
    if (!runtime_status_running(s, rr, &st)) {
        emit_check("readiness", "fail", 11);
        rr.stop_signal(false);
        fail(11);
    }
    if (!runtime_services_running_exact(s, cfg_path)) {
        emit_check("readiness", "fail", 1103);
        rr.stop_signal(false);
        fail(31);
    }
    emit_check("readiness", "pass");
    bool sock_ok = socket_connect_unix(s.socket_path);
    check_or_fail(sock_ok, "socket", 5);
    emit_check("socket", "pass");
    bool ports_ok = tcp_loopback_ready(43924) && tcp_loopback_ready(48085);
    check_or_fail(ports_ok, "port", 12);
    emit_check("port", "pass");
    std::string upsert = upsert_test_account_sql("RMTEST", "RMPASS");
    ProcResult ar = run_sql(s, "auth", upsert, "", 15000);
    check_or_fail(!ar.timed_out && ar.exit_code == 0, "auth", 6);
    AuthAttempt wrong = auth_attempt(43924, "RMTEST", "WRONGPASS", 10000);
    check_or_fail(wrong.connected && wrong.challenge_ok && wrong.result != 0, "auth", 13);
    ProcResult reset = run_sql(s, "auth",
        "UPDATE `account` SET `failed_logins`=0 WHERE `username`='RMTEST';", "", 15000);
    check_or_fail(!reset.timed_out && reset.exit_code == 0, "auth", 6);
    AuthAttempt good = auth_attempt(43924, "RMTEST", "RMPASS", 10000);
    check_or_fail(good.connected && good.challenge_ok && good.proof_ok, "auth", 13);
    emit_check("auth", "pass");
    {
        WorldSession ws;
        check_or_fail(world_handshake(ws, 48085, good.session_key, "RMTEST", 15000) &&
                      world_char_enum(ws, 10000), "world", 15);
    }
    emit_check("login", "pass");
    emit_check("load", "pass", game.files);
    auto tree = snapshot_process_tree(rr.child.pid, st["supervisor_start"], st);
    StopCommandResult stop = rr.stop_command_result(false);
    PortRebindResult auth_port = probe_tcp_loopback_port_release(43924);
    PortRebindResult world_port = probe_tcp_loopback_port_release(48085);
    std::string clean_detail;
    bool resources_clean = auth_port.ok() && world_port.ok() &&
        runtime_stopped_resources_clean(s, st, tree, &clean_detail);
    if (!stop.ok() || !auth_port.ok() || !world_port.ok() || !resources_clean) {
        if (!resources_clean) emit_check("shutdown", "fail", 440000);
        if (!stop.ok()) emit_check("shutdown", "fail", stop.diag_code());
        if (!auth_port.ok()) emit_check("shutdown", "fail", auth_port.diag_code());
        if (!world_port.ok()) emit_check("shutdown", "fail", world_port.diag_code());
        if (!auth_port.ok() || !world_port.ok()) {
            emit_check("shutdown", "fail", stop.service_diag_code());
            emit_check("shutdown", "fail", stop.pre_diag_code);
            emit_check("shutdown", "fail", stop.post_diag_code);
            emit_check("shutdown", "fail", stop.pre_state_code);
            emit_check("shutdown", "fail", stop.pre_auth_state_code);
            emit_check("shutdown", "fail", stop.pre_wchan_code);
            emit_check("shutdown", "fail", stop.stop_elapsed_code);
            for (long long code : stop.extra_codes)
                emit_check("shutdown", "fail", code);
        }
        fail(18);
    }
    emit_check("shutdown", "pass");
}

inline void suite_gameplay(const std::string& root, const std::string& lib)
{
    Suite s;
    suite_init(s, "gameplay", root, lib);
    suite_ensure_initialized(s);
    GameInfo game = discover_game_data(s);
    emit_check("data", "pass", game.files);
    MigrateInfo minfo = suite_ensure_migrated(s, game.data_dir);
    emit_check("sql", "pass", minfo.table_total);
    suite_render_configs(s, game.data_dir, 1);
    std::string server_log = path_join(s.log_dir, "Server.log");
    std::string world_out = path_join(s.log_dir, "worldserver.out");
    LogWindow server_window;
    LogWindow console_window;
    std::string log_error;
    bool logs_ready = prepare_log_window(server_log, server_window, log_error) &&
                      prepare_log_window(world_out, console_window, log_error);
    check_or_fail(logs_ready, "config", 6);
    emit_check("config", "pass");
    RuntimeRun rr = start_runtime(s, game, RuntimeMode::Real, 0, suite_budget_ms() > 388000 ? 2400 : 260);
    emit_check("readiness", "pass");
    check_or_fail(socket_connect_unix(s.socket_path), "socket", 5);
    check_or_fail(tcp_loopback_ready(43924) && tcp_loopback_ready(48085), "port", 12);
    emit_check("socket", "pass");
    emit_check("port", "pass");
    ProcResult ar = run_sql(s, "auth", upsert_test_account_sql("RMTEST", "RMPASS"), "", 15000);
    check_or_fail(!ar.timed_out && ar.exit_code == 0, "auth", 6);
    AuthAttempt good = auth_attempt(43924, "RMTEST", "RMPASS", 10000);
    check_or_fail(good.connected && good.challenge_ok && good.proof_ok, "auth", 13);
    emit_check("auth", "pass");
    const char* bot_login_needle = "logged in - Active spec tab:";
    const char* bot_account_query =
        "SELECT COUNT(*) FROM `account` WHERE `username` LIKE 'RNDBOT%';";
    int64_t bot_deadline = now_ms() + 150000;
    bool bot_log = false;
    bool bot_db = false;
    while (now_ms() < bot_deadline) {
        if (!bot_log)
            bot_log = scan_log_window(server_window, bot_login_needle) ||
                      scan_log_window(console_window, bot_login_needle);
        if (!bot_db) {
            int64_t remain = bot_deadline - now_ms();
            int query_ms = static_cast<int>(
                std::max<int64_t>(500, std::min<int64_t>(5000, remain)));
            ProcResult r = run_sql(s, "auth", bot_account_query, "", query_ms);
            if (!r.timed_out && r.exit_code == 0 && std::atoll(trim(r.out).c_str()) > 0)
                bot_db = true;
        }
        if (bot_log && bot_db) break;
        if (child_poll_exit(rr.child)) break;
        int64_t remain = bot_deadline - now_ms();
        if (remain <= 0) break;
        int64_t sleep_ms = std::min<int64_t>(500, remain);
        ::usleep(static_cast<useconds_t>(sleep_ms * 1000));
    }
    if (!bot_log || !bot_db) {
        PlayerbotDiag d;
        d.bot_log = bot_log;
        d.bot_db = bot_db;
        auto mark = [&](const char* needle) {
            return scan_log_window(server_window, needle) ||
                   scan_log_window(console_window, needle);
        };
        d.enabled_yes = mark("Playerbots enabled: Yes");
        d.module_disabled = mark("Playerbots Module is disabled");
        d.creating_accounts = mark("Creating random bot accounts");
        d.account_created = mark("created for random bots");
        d.creating_characters = mark("Creating random bot characters");
        d.character_failed = mark("Fail to create character");
        d.no_unused_names = mark("No more unused names");
        d.account_create_failed = mark("Could not create random bot account");
        d.not_enough_accounts = mark("Not enough random bot accounts");
        d.new_bots_advisory = mark(" new bots");
        d.login_logged = mark(bot_login_needle);
        d.server_log_nonempty = file_size_or_zero(server_log) > 0;
        d.world_out_nonempty = file_size_or_zero(world_out) > 0;
        d.world_initialized = mark("World initialized in");
        d.playerbots_log = mark("Playerbots");
        d.loading_config = mark("Loading Playerbots Config");
        d.initializing_ai = mark("Initializing AI Playerbots");
        ProcResult cnt = run_sql(s, "auth", bot_account_query, "", 3000);
        d.rnd_accounts = (!cnt.timed_out && cnt.exit_code == 0)
            ? std::atoll(trim(cnt.out).c_str()) : -1;
        ProcResult ev = run_sql(s, "playerbots",
            "SELECT COUNT(*) FROM `playerbots_random_bots` WHERE `event`='add';", "", 3000);
        d.add_events = (!ev.timed_out && ev.exit_code == 0)
            ? std::atoll(trim(ev.out).c_str()) : -1;
        ProcResult chars = run_sql(s, "characters",
            "SELECT COUNT(*) FROM `characters`;", "", 3000);
        d.char_count = (!chars.timed_out && chars.exit_code == 0)
            ? std::atoll(trim(chars.out).c_str()) : -1;
        std::cout << format_playerbot_diag(d) << std::flush;
        rr.stop_command(false);
        emit_check("playerbots", "fail", 14);
        fail(14);
    }
    emit_check("playerbots", "pass");
    long long account_id = query_account_id(s, "RMTEST");
    check_or_fail(account_id > 0, "world", 15);
    WorldSession ws;
    bool handshake = world_handshake(ws, 48085, good.session_key, "RMTEST", 15000);
    check_or_fail(handshake, "world", 15);
    emit_check("login", "pass");
    check_or_fail(world_char_enum(ws, 10000), "world", 1501);
    int cres = world_char_create(ws, "Rmtestone", 15000);
    if (cres != 47 && cres != 50) {
        emit_check("world", "fail", 15000 + (cres >= 0 ? cres : 999));
        fail(15);
    }
    std::string guid_text = wait_character_guid(s, account_id, "Rmtestone", 15000);
    check_or_fail(!guid_text.empty(), "persistence", 16);
    uint64_t guid = std::strtoull(guid_text.c_str(), nullptr, 10);
    check_or_fail(guid > 0, "persistence", 16);
    long long map_id = -1;
    check_or_fail(world_player_login(ws, guid, 20000, map_id), "world", 1503);
    emit_check("world", "pass");
    StopCommandResult stop = rr.stop_command_result(false);
    PortRebindResult auth_port = probe_tcp_loopback_port_release(43924);
    PortRebindResult world_port = probe_tcp_loopback_port_release(48085);
    bool socket_clean = !socket_connect_unix(s.socket_path);
    if (!stop.ok() || !auth_port.ok() || !world_port.ok() || !socket_clean) {
        bool emitted = false;
        if (!stop.ok()) { emit_check("shutdown", "fail", stop.diag_code()); emitted = true; }
        if (!auth_port.ok()) { emit_check("shutdown", "fail", auth_port.diag_code()); emitted = true; }
        if (!world_port.ok()) { emit_check("shutdown", "fail", world_port.diag_code()); emitted = true; }
        if (!auth_port.ok() || !world_port.ok()) {
            emit_check("shutdown", "fail", stop.service_diag_code());
            emit_check("shutdown", "fail", stop.pre_diag_code);
            emit_check("shutdown", "fail", stop.post_diag_code);
            emit_check("shutdown", "fail", stop.pre_state_code);
            emit_check("shutdown", "fail", stop.pre_auth_state_code);
            emit_check("shutdown", "fail", stop.pre_wchan_code);
            emit_check("shutdown", "fail", stop.stop_elapsed_code);
            for (long long code : stop.extra_codes)
                emit_check("shutdown", "fail", code);
        }
        if (!emitted) emit_check("shutdown", "fail", 18);
        fail(18);
    }
    emit_check("shutdown", "pass");
    TempDb db;
    db.start(s, 60000);
    verify_db_meta(s);
    std::string row = query_one(s, "characters",
        "SELECT COUNT(*) FROM `characters` WHERE `guid`=" + std::to_string(guid) +
        " AND `account`=" + std::to_string(account_id) +
        " AND `name`='Rmtestone';", 15000);
    check_or_fail(std::atoll(row.c_str()) == 1, "persistence", 16);
    db.stop(true);
    emit_check("persistence", "pass");
}

inline void suite_lifecycle_fixture(const std::string& root, const std::string& lib)
{
    Suite s;
    suite_init(s, "lifecycle", root, lib);
    suite_ensure_initialized(s);
    GameInfo game = build_synthetic_game(s);
    emit_check("stage", "pass", game.files);
    suite_render_configs(s, game.data_dir, 0);
    emit_check("config", "pass");
    std::string cfg_path = write_backend_config(s, game);
    run_control_stopped_checks(s, cfg_path, "");
    RuntimeRun rr = start_runtime(s, game, RuntimeMode::Fixture, 2, 90);
    std::map<std::string, std::string> st;
    check_or_fail(runtime_status_running(s, rr, &st), "readiness", 11);
    emit_check("readiness", "pass");
    check_or_fail(socket_connect_unix(s.socket_path), "socket", 5);
    check_or_fail(tcp_loopback_ready(43924) && tcp_loopback_ready(48085), "port", 12);
    emit_check("socket", "pass");
    emit_check("port", "pass");
    uint8_t nb[16];
    random_bytes(nb, sizeof(nb));
    std::string token = hex_lower(nb, sizeof(nb));
    std::string setup =
        "DROP TABLE IF EXISTS `rm_lifecycle_probe`;\n"
        "CREATE TABLE `rm_lifecycle_probe` (`id` INT NOT NULL PRIMARY KEY,"
        "`token` VARCHAR(64) NOT NULL);\n"
        "REPLACE INTO `rm_lifecycle_probe` (`id`,`token`) VALUES (1,'" + token + "');\n";
    ProcResult sr = run_sql(s, "auth", setup, "", 15000);
    check_or_fail(!sr.timed_out && sr.exit_code == 0, "persistence", 6);
    bool degraded = run_backend_and_control_checks(s, game, rr, false);
    if (degraded) fail(31);
    RuntimeRun rr2 = start_runtime(s, game, RuntimeMode::Fixture, 2, 90);
    check_or_fail(runtime_status_running(s, rr2, &st), "readiness", 11);
    std::string got = query_one(s, "auth",
        "SELECT `token` FROM `rm_lifecycle_probe` WHERE `id`=1;", 15000);
    check_or_fail(got == token, "persistence", 16);
    ProcResult cleanup = run_sql(s, "auth",
        "DROP TABLE IF EXISTS `rm_lifecycle_probe`;", "", 15000);
    check_or_fail(!cleanup.timed_out && cleanup.exit_code == 0, "persistence", 6);
    emit_check("persistence", "pass");
    long long old_pid = std::atoll(st["world_pid"].c_str());
    std::string old_start = st["world_start"];
    check_or_fail(old_pid > 0 && pid_matches(st["world_pid"], old_start), "restart", 17);
    if (::kill(static_cast<pid_t>(old_pid), SIGKILL) != 0) {
        emit_check("restart", "fail", 17);
        fail(17);
    }
    bool restarted = false;
    int64_t deadline = now_ms() + 40000;
    while (now_ms() < deadline) {
        pump_child_output(rr2.child);
        if (child_poll_exit(rr2.child)) break;
        auto cur = rr2.state();
        long long new_pid = std::atoll(cur["world_pid"].c_str());
        if (cur["state"] == "running" && cur["world_state"] == "ready" &&
            new_pid > 0 && new_pid != old_pid &&
            pid_matches(cur["world_pid"], cur["world_start"]) &&
            cur["world_start"] != old_start &&
            !pid_matches(std::to_string(old_pid), old_start) &&
            tcp_loopback_ready(48085) && tcp_loopback_ready(43924)) {
            st = cur;
            restarted = true;
            break;
        }
        ::usleep(250000);
    }
    if (!restarted) {
        auto cur = rr2.state();
        int child_code = 0;
        if (rr2.child.exited) {
            if (WIFEXITED(rr2.child.status)) child_code = WEXITSTATUS(rr2.child.status);
            else if (WIFSIGNALED(rr2.child.status)) child_code = 128 + WTERMSIG(rr2.child.status);
            else child_code = 255;
        }
        int restarts = std::atoi(cur.count("restart_count") ? cur["restart_count"].c_str() : "0");
        if (restarts < 0) restarts = 0;
        if (restarts > 9) restarts = 9;
        std::string err = cur.count("last_error") ? cur["last_error"] : "";
        int err_code = 9;
        if (err.empty()) err_code = 0;
        else if (err == "DB_READY_TIMEOUT") err_code = 1;
        else if (err == "AUTH_READY_TIMEOUT") err_code = 2;
        else if (err == "WORLD_READY_TIMEOUT") err_code = 3;
        else if (err == "DB_EXITED") err_code = 4;
        else if (err == "AUTH_EXITED") err_code = 5;
        else if (err == "WORLD_EXITED") err_code = 6;
        else if (err == "SPAWN_FAILED") err_code = 7;
        long long new_pid = std::atoll(cur.count("world_pid") ? cur["world_pid"].c_str() : "0");
        bool new_alive = new_pid > 0 && new_pid != old_pid &&
                         pid_matches(cur["world_pid"], cur.count("world_start") ? cur["world_start"] : "");
        bool old_gone = !pid_matches(std::to_string(old_pid), old_start);
        bool ports = tcp_loopback_ready(48085) && tcp_loopback_ready(43924);
        int reason = 0;
        if (rr2.child.exited) {
            reason = 1;
            std::string marker = trim(read_file_or_empty(
                path_join(s.log_dir, ".rm-fake-world-error"), 128));
            if (marker == "config") reason = 2;
            else if (marker == "socket") reason = 3;
            else if (marker == "bind:98") reason = 4;
            else if (marker == "bind:13") reason = 5;
            else if (marker.rfind("bind:", 0) == 0) reason = 6;
            else if (marker.rfind("listen:", 0) == 0) reason = 7;
        } else if (cur.count("state") && cur["state"] == "running") {
            if (!(cur.count("world_state") && cur["world_state"] == "ready")) reason = 2;
            else if (!new_alive) reason = 3;
            else if (!old_gone) reason = 4;
            else if (!ports) reason = 5;
            else reason = 6;
        } else if (!err.empty()) reason = 7;
        else reason = 8;
        long long diag = 170000000LL + static_cast<long long>(child_code) * 1000000LL +
                         (rr2.child.exited ? 1 : 0) * 100000LL +
                         static_cast<long long>(restarts) * 10000LL +
                         static_cast<long long>(err_code) * 1000LL +
                         static_cast<long long>(reason) * 100LL +
                         (old_gone ? 10 : 0) + (ports ? 1 : 0);
        emit_check("restart", "fail", diag);
        fail(17);
    }
    emit_check("restart", "pass");
    check_or_fail(runtime_status_running(s, rr2, &st), "lifecycle", 11);
    StopCommandResult final_stop = rr2.stop_command_result(false);
    PortRebindResult auth_port = probe_tcp_loopback_port_release(43924);
    PortRebindResult world_port = probe_tcp_loopback_port_release(48085);
    bool socket_clean = !socket_connect_unix(s.socket_path);
    if (!final_stop.ok() || !auth_port.ok() || !world_port.ok() || !socket_clean) {
        bool emitted = false;
        if (!final_stop.ok()) { emit_check("shutdown", "fail", final_stop.diag_code()); emitted = true; }
        if (!auth_port.ok()) { emit_check("shutdown", "fail", auth_port.diag_code()); emitted = true; }
        if (!world_port.ok()) { emit_check("shutdown", "fail", world_port.diag_code()); emitted = true; }
        if (!auth_port.ok() || !world_port.ok()) {
            emit_check("shutdown", "fail", final_stop.service_diag_code());
            emit_check("shutdown", "fail", final_stop.pre_diag_code);
            emit_check("shutdown", "fail", final_stop.post_diag_code);
            emit_check("shutdown", "fail", final_stop.pre_state_code);
            emit_check("shutdown", "fail", final_stop.pre_auth_state_code);
            emit_check("shutdown", "fail", final_stop.pre_wchan_code);
            emit_check("shutdown", "fail", final_stop.stop_elapsed_code);
            for (long long code : final_stop.extra_codes)
                emit_check("shutdown", "fail", code);
        }
        if (!emitted) emit_check("shutdown", "fail", 18);
        fail(18);
    }
    emit_check("shutdown", "pass");
    emit_check("lifecycle", "pass");
}


struct LoopbackBlocker {
    int fd = -1;
    ~LoopbackBlocker() { close(); }
    void close()
    {
        if (fd >= 0) ::close(fd);
        fd = -1;
    }
    bool start(int port, int* err = nullptr)
    {
        close();
        fd = ::socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (fd < 0) {
            if (err) *err = errno;
            return false;
        }
        int one = 1;
        ::setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
        sockaddr_in addr {};
        addr.sin_family = AF_INET;
        addr.sin_port = htons(static_cast<uint16_t>(port));
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        if (::bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 ||
            ::listen(fd, 1) != 0) {
            if (err) *err = errno;
            close();
            return false;
        }
        return true;
    }
};

inline bool lifecycle_backend_readiness_ok(Suite& s, const std::string& cfg_path)
{
    ProcResult brd = run_backend_cli(s, cfg_path, "readiness",
                                     budget_ms(s, 300000));
    if (brd.timed_out || brd.exit_code != 0) return false;
    static const std::vector<std::string> ids = {
        "database_reachable", "database_engine", "schema_current",
        "manifest_complete", "no_placeholder_tiles", "mmap_coverage",
        "loopback_only_ports"
    };
    for (const auto& id : ids) {
        std::string st;
        std::string code;
        bool ok = readiness_item_state(brd.out, id, &st, &code);
        if (id == "loopback_only_ports") {
            bool listener_unverified = st == "fail" &&
                (code.rfind("LISTENER_", 0) == 0 || code == "SOCKET_TABLE_UNREADABLE");
            ok = ok && (st == "pass" || listener_unverified);
        } else {
            ok = ok && st == "pass";
        }
        if (!ok) return false;
    }
    return true;
}

inline bool runtime_lock_available(Suite& s)
{
    std::string path = path_join(s.run_dir, ".runtime.lock");
    int fd = ::open(path.c_str(), O_RDWR | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return true;
    bool ok = ::flock(fd, LOCK_EX | LOCK_NB) == 0;
    if (ok) ::flock(fd, LOCK_UN);
    ::close(fd);
    return ok;
}

inline bool wait_loopback_port_free(int port, int timeout_ms)
{
    int64_t deadline = now_ms() + timeout_ms;
    while (now_ms() < deadline) {
        if (tcp_loopback_port_free(port)) return true;
        ::usleep(100000);
    }
    return tcp_loopback_port_free(port);
}

inline void suite_lifecycle(const std::string& root, const std::string& lib)
{
    constexpr int kCleanCycles = 10;
    Suite s;
    suite_init(s, "lifecycle", root, lib);
    suite_ensure_initialized(s);
    GameInfo game = discover_game_data(s);
    emit_check("data", "pass", game.files);
    MigrateInfo minfo = suite_ensure_migrated(s, game.data_dir);
    emit_check("sql", "pass", minfo.table_total);
    suite_render_configs(s, game.data_dir, 0);
    emit_check("config", "pass");
    std::string cfg_path = write_backend_config(s, game, true);

    uint8_t nb[16];
    random_bytes(nb, sizeof(nb));
    std::string initial_token = hex_lower(nb, sizeof(nb));
    std::vector<std::string> expected_tokens = {initial_token};
    {
        TempDb db;
        db.start(s, 60000);
        verify_db_meta(s);
        int failed_db = -1;
        if (!ensure_update_tracking_tables(s, &failed_db)) {
            db.stop(true);
            emit_check("sql", "fail", 1100 + failed_db);
            fail(31);
        }
        ProcResult ar = run_sql(s, "auth", upsert_test_account_sql("RMTEST", "RMPASS"),
                                "", 15000);
        if (ar.timed_out || ar.exit_code != 0) {
            db.stop(true);
            emit_check("auth", "fail", 6);
            fail(6);
        }
        std::string setup =
            "DROP TABLE IF EXISTS `rm_lifecycle_probe`;\n"
            "CREATE TABLE `rm_lifecycle_probe` (`id` INT NOT NULL PRIMARY KEY,"
            "`token` VARCHAR(64) NOT NULL);\n"
            "REPLACE INTO `rm_lifecycle_probe` (`id`,`token`) VALUES (0,'" +
            initial_token + "');\n";
        ProcResult sr = run_sql(s, "auth", setup, "", 15000);
        if (sr.timed_out || sr.exit_code != 0) {
            db.stop(true);
            emit_check("persistence", "fail", 6);
            fail(6);
        }
        db.stop(true);
    }

    {
        LoopbackBlocker blocker;
        int blocker_err = 0;
        if (!blocker.start(48085, &blocker_err)) {
            emit_check("lifecycle", "fail", 410000 + blocker_err);
            fail(18);
        }
        RuntimeFailureProbe pf = run_runtime_expect_failure(
            s, game, RuntimeMode::Real, 0, 120);
        bool expected = pf.exited && !pf.timed_out && pf.exit_code != 0 &&
            pf.code == "WORLD_PORT_IN_USE";
        bool auth_released = probe_tcp_loopback_port_release(43924).ok();
        bool blocker_live = tcp_loopback_ready(48085);
        bool socket_clean = !socket_connect_unix(s.socket_path) &&
                            !path_exists_lstat(s.socket_path);
        bool lock_free = runtime_lock_available(s);
        bool self_clean = self_children_clean();
        blocker.close();
        bool port_free = wait_loopback_port_free(48085, 10000);
        if (!expected || !auth_released || !blocker_live || !socket_clean ||
            !lock_free || !self_clean || !port_free) {
            long long diag = 410000000LL +
                (expected ? 0 : 1000000LL) +
                (auth_released ? 0 : 100000LL) +
                (blocker_live ? 0 : 10000LL) +
                (socket_clean ? 0 : 1000LL) +
                (lock_free ? 0 : 100LL) +
                (self_clean ? 0 : 10LL) + (port_free ? 0 : 1LL);
            emit_check("lifecycle", "fail", diag);
            fail(18);
        }
        emit_check("shutdown", "pass");
    }

    {
        const std::string world_log = path_join(s.log_dir, "worldserver.out");
        if (path_exists_lstat(world_log)) {
            emit_check("lifecycle", "fail", 420001);
            fail(18);
        }
        if (::mkdir(world_log.c_str(), 0700) != 0) {
            emit_check("lifecycle", "fail", 420002);
            fail(18);
        }
        struct DirCleanup {
            std::string path;
            ~DirCleanup() { if (!path.empty()) ::rmdir(path.c_str()); }
        } cleanup{world_log};
        PartialStartProbe fp = run_partial_start_probe(s, game, 120);
        bool removed = ::rmdir(world_log.c_str()) == 0;
        if (removed) cleanup.path.clear();
        bool expected = removed && fp.exited && !fp.timed_out &&
            fp.exit_code != 0 && fp.code == "WORLD_EXITED" &&
            fp.saw_db_auth_ready && !fp.saw_world_ready &&
            fp.state["state"] == "degraded" &&
            fp.state["last_error"] == "WORLD_EXITED";
        bool children_stopped =
            !pid_matches(fp.state["db_pid"], fp.state["db_start"]) &&
            !pid_matches(fp.state["auth_pid"], fp.state["auth_start"]) &&
            !pid_matches(fp.state["world_pid"], fp.state["world_start"]) &&
            !pid_matches(fp.state["supervisor_pid"], fp.state["supervisor_start"]);
        bool auth_released = probe_tcp_loopback_port_release(43924).ok();
        bool world_released = probe_tcp_loopback_port_release(48085).ok();
        bool socket_clean = !socket_connect_unix(s.socket_path) &&
                            !path_exists_lstat(s.socket_path);
        bool lock_free = runtime_lock_available(s);
        bool self_clean = self_children_clean();
        if (!expected || !children_stopped || !auth_released ||
            !world_released || !socket_clean || !lock_free || !self_clean) {
            long long diag = 420000000LL +
                (expected ? 0 : 1000000LL) +
                (children_stopped ? 0 : 100000LL) +
                (auth_released ? 0 : 10000LL) +
                (world_released ? 0 : 1000LL) +
                (socket_clean ? 0 : 100LL) +
                (lock_free ? 0 : 10LL) + (self_clean ? 0 : 1LL);
            emit_check("lifecycle", "fail", diag);
            fail(18);
        }
        emit_check("shutdown", "pass");
    }

    long long prev_world_pid = -1;
    long long prev_db_pid = -1;
    long long prev_auth_pid = -1;
    long long prev_supervisor_pid = -1;
    std::string prev_world_start;
    std::string prev_db_start;
    std::string prev_auth_start;
    std::string prev_auth_gen;
    std::string prev_world_gen;
    std::string prev_verify_token;
    for (int cycle = 0; cycle < kCleanCycles; ++cycle) {
        int startup_timeout = suite_budget_ms() > 388000 ? 900 : 260;
        RuntimeRun rr = start_runtime(s, game, RuntimeMode::Real, 0, startup_timeout);
        std::map<std::string, std::string> st;
        if (!runtime_status_running(s, rr, &st) ||
            st["supervisor_pid"] != std::to_string(rr.child.pid)) {
            emit_check("readiness", "fail", 300 + cycle);
            rr.stop_signal(false);
            fail(11);
        }
        std::string identity_detail;
        if (!runtime_role_identities_verified(s, st, &identity_detail)) {
            emit_check("readiness", "fail", 380 + cycle);
            emit_check("readiness", "fail",
                       identity_detail == "restart_count_nonzero" ? 1 :
                       identity_detail == "role_pids_not_distinct" ? 2 :
                       identity_detail == "driver_substitution" ? 3 :
                       identity_detail == "supervisor_identity" ? 4 :
                       identity_detail == "db_identity" ? 5 :
                       identity_detail == "auth_identity" ? 6 :
                       identity_detail == "world_identity" ? 7 : 8);
            rr.stop_signal(false);
            fail(11);
        }
        if (cycle == 0 && !lifecycle_backend_readiness_ok(s, cfg_path)) {
            emit_check("readiness", "fail", 340);
            rr.stop_signal(false);
            fail(31);
        }
        std::string status_diag;
        if (!runtime_services_running_exact(s, cfg_path, &status_diag)) {
            emit_check("readiness", "fail", 360 + cycle);
            rr.stop_signal(false);
            fail(31);
        }
        emit_check("readiness", "pass");
        std::string sig_ready = runtime_identity_signature(st);
        if (!socket_connect_unix(s.socket_path)) {
            emit_check("socket", "fail", 5);
            rr.stop_signal(false);
            fail(5);
        }
        if (!tcp_loopback_ready(43924) || !tcp_loopback_ready(48085)) {
            emit_check("port", "fail", 12);
            rr.stop_signal(false);
            fail(12);
        }
        emit_check("socket", "pass");
        emit_check("port", "pass");

        AuthAttempt wrong = auth_attempt(43924, "RMTEST", "WRONGPASS", 10000);
        if (!(wrong.connected && wrong.challenge_ok && wrong.result != 0)) {
            emit_check("auth", "fail", 13);
            rr.stop_signal(false);
            fail(13);
        }
        ProcResult reset = run_sql(s, "auth",
            "UPDATE `account` SET `failed_logins`=0 WHERE `username`='RMTEST';",
            "", 15000);
        if (reset.timed_out || reset.exit_code != 0) {
            emit_check("auth", "fail", 6);
            rr.stop_signal(false);
            fail(6);
        }
        AuthAttempt good = auth_attempt(43924, "RMTEST", "RMPASS", 15000);
        if (!(good.connected && good.challenge_ok && good.proof_ok)) {
            emit_check("auth", "fail", 13);
            rr.stop_signal(false);
            fail(13);
        }
        emit_check("auth", "pass");
        {
            WorldSession ws;
            if (!world_handshake(ws, 48085, good.session_key, "RMTEST", 15000) ||
                !world_char_enum(ws, 10000)) {
                emit_check("world", "fail", 1510 + cycle);
                rr.stop_signal(false);
                fail(15);
            }
        }
        emit_check("world", "pass");

        if (!persistence_tokens_match(s, expected_tokens)) {
            emit_check("persistence", "fail", 330 + cycle);
            rr.stop_signal(false);
            fail(16);
        }
        if (cycle + 1 < kCleanCycles) {
            random_bytes(nb, sizeof(nb));
            std::string next_token = hex_lower(nb, sizeof(nb));
            ProcResult up = run_sql(s, "auth",
                "REPLACE INTO `rm_lifecycle_probe` (`id`,`token`) VALUES (" +
                std::to_string(cycle + 1) + ",'" + next_token + "');", "", 15000);
            if (up.timed_out || up.exit_code != 0) {
                emit_check("persistence", "fail", 350 + cycle);
                rr.stop_signal(false);
                fail(6);
            }
            expected_tokens.push_back(next_token);
        }
        emit_check("persistence", "pass");

        auto st_now = rr.state();
        if (st_now["state"] != "running" ||
            runtime_identity_signature(st_now) != sig_ready ||
            st_now["restart_count"] != "0") {
            emit_check("readiness", "fail", 370 + cycle);
            rr.stop_signal(false);
            fail(11);
        }
        long long world_pid = std::atoll(st["world_pid"].c_str());
        long long db_pid = std::atoll(st["db_pid"].c_str());
        long long auth_pid = std::atoll(st["auth_pid"].c_str());
        long long supervisor_pid = std::atoll(st["supervisor_pid"].c_str());
        bool fresh_generations = cycle == 0 ||
            (world_pid != prev_world_pid &&
             db_pid != prev_db_pid &&
             auth_pid != prev_auth_pid &&
             supervisor_pid != prev_supervisor_pid &&
             st["world_start"] != prev_world_start &&
             st["db_start"] != prev_db_start &&
             st["auth_start"] != prev_auth_start &&
             st["auth_listener_generation"] != prev_auth_gen &&
             st["world_listener_generation"] != prev_world_gen &&
             st["listener_verify_token"] != prev_verify_token);
        if (!fresh_generations) {
            emit_check("restart", "fail", 170000000LL + cycle);
            rr.stop_signal(false);
            fail(17);
        }
        auto tree = snapshot_process_tree(rr.child.pid, st["supervisor_start"], st);
        StopCommandResult stop = rr.stop_command_result(false);
        std::string detail;
        bool self_clean = self_children_clean(&detail);
        bool clean = stop.ok() &&
            runtime_stopped_resources_clean(s, st, tree, &detail) &&
            runtime_lock_available(s) && self_clean &&
            rr.state()["state"] == "stopped" &&
            rr.state()["last_error"].empty();
        if (!clean) {
            long long diag = 430000000LL + cycle * 10000LL;
            if (!stop.ok()) {
                emit_check("shutdown", "fail", stop.diag_code());
                diag += 9000;
            } else {
                if (detail == "process_tree_alive") diag += 1000;
                else if (detail == "tracked_child_alive") diag += 2000;
                else if (detail == "auth_port_not_released") diag += 3000;
                else if (detail == "world_port_not_released") diag += 4000;
                else if (detail == "db_socket_still_open") diag += 5000;
                else if (detail == "db_socket_file_present") diag += 6000;
                else if (detail == "orphan_child_alive") diag += 7500;
                else if (!runtime_lock_available(s)) diag += 7000;
                else diag += 8000;
                emit_check("shutdown", "fail", diag);
                emit_check("shutdown", "fail", stop.service_diag_code());
                emit_check("shutdown", "fail", stop.pre_diag_code);
                emit_check("shutdown", "fail", stop.post_diag_code);
                emit_check("shutdown", "fail", stop.pre_state_code);
                emit_check("shutdown", "fail", stop.pre_auth_state_code);
                emit_check("shutdown", "fail", stop.pre_wchan_code);
                emit_check("shutdown", "fail", stop.stop_elapsed_code);
                for (long long code : stop.extra_codes)
                    emit_check("shutdown", "fail", code);
            }
            fail(18);
        }
        emit_check("shutdown", "pass");
        prev_world_pid = world_pid;
        prev_db_pid = db_pid;
        prev_auth_pid = auth_pid;
        prev_supervisor_pid = supervisor_pid;
        prev_world_start = st["world_start"];
        prev_db_start = st["db_start"];
        prev_auth_start = st["auth_start"];
        prev_auth_gen = st["auth_listener_generation"];
        prev_world_gen = st["world_listener_generation"];
        prev_verify_token = st["listener_verify_token"];
    }
    {
        std::string mariadb_log = read_file_or_empty(
            path_join(s.log_dir, "mariadb.out"), 4 * 1024 * 1024);
        if (mariadb_log.find("Starting crash recovery") != std::string::npos ||
            mariadb_log.find("not shutdown normally") != std::string::npos) {
            emit_check("sql", "fail", 19);
            fail(6);
        }
    }
    emit_check("restart", "pass", kCleanCycles);
    emit_check("lifecycle", "pass", kCleanCycles);
}

}  // namespace rm

int main(int argc, char** argv)
{
    if (::prctl(PR_SET_CHILD_SUBREAPER, 1) != 0) return 3;
    if (argc == 3 && std::string(argv[1]) == "-c") {
        return rm::run_fake_service(argv[2]);
    }
    std::string suite = argc > 1 ? argv[1] : "";
    try {
        if (argc != 4) rm::fail(2);
        std::string root = argv[2];
        std::string lib = argv[3];
        if (suite == "migration") rm::suite_migration(root, lib);
        else if (suite == "combined") rm::suite_combined(root, lib);
        else if (suite == "gameplay") rm::suite_gameplay(root, lib);
        else if (suite == "lifecycle_fixture") rm::suite_lifecycle_fixture(root, lib);
        else if (suite == "lifecycle") rm::suite_lifecycle(root, lib);
        else rm::fail(2);
        return 0;
    } catch (const rm::Failure& f) {
        if (!rm::g_failure_reported) {
            std::string label = suite == "lifecycle" ? "lifecycle" :
                                suite == "combined" ? "readiness" :
                                suite == "gameplay" ? "world" : "migration";
            rm::emit_check(label, "fail", f.code);
        }
        return 1;
    } catch (...) {
        if (!rm::g_failure_reported)
            rm::emit_check("migration", "fail", 99);
        return 1;
    }
}
