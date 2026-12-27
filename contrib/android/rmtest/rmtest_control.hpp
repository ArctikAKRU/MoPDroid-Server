#ifndef RMTEST_CONTROL_HPP
#define RMTEST_CONTROL_HPP
#include "rmtest_runtime.hpp"

namespace rm {

inline int readiness_code_class(const std::string& code)
{
    if (code == "OK") return 0;
    if (code == "SOCKET_TABLE_UNREADABLE") return 71;
    if (code == "NON_LOOPBACK_LISTENER") return 72;
    if (code == "PORT_NOT_LISTENING") return 73;
    if (code == "PORT_IN_USE") return 74;
    if (code == "INVALID_PORT") return 75;
    if (code == "EMPTY_MAPS") return 51;
    if (code == "PLACEHOLDER_MAP") return 52;
    if (code == "MISSING_MAPS_DIR") return 53;
    if (code == "MAP_SCAN_FAILED" || code == "MAP_STAT_FAILED" ||
        code == "MAP_SYMLINK" || code == "ZERO_MAP") return 54;
    if (code == "ZERO_MAP") return 55;
    if (code == "INCOMPLETE_TILE_COVERAGE") return 41;
    if (code == "MISSING_UPDATES_TABLE") return 61;
    if (code == "PENDING_UPDATES") return 62;
    if (code == "SCHEMA_NEWER_THAN_BINARY") return 63;
    if (code == "SQL_QUERY_FAILED" || code == "SQL_EXEC_FAILED") return 64;
    if (code == "UNSAFE_UPDATE_PATH") return 66;
    if (code == "DUPLICATE_UPDATE_NAME") return 67;
    if (code == "ENGINE_PROBE_FAILED") return 81;
    if (code == "DB_ENGINE_UNSUPPORTED") return 82;
    if (code == "SUBSTITUTE_ENGINE") return 83;
    if (code == "SERVICE_NOT_RUNNING") return 91;
    if (code == "SERVICE_NOT_READY") return 92;
    if (code == "BACKEND_READINESS_FAILED" || code == "BACKEND_READINESS_INVALID") return 93;
    if (code == "BACKEND_STATUS_FAILED" || code == "BACKEND_STATUS_INVALID") return 94;
    if (code.rfind("GAME_DATA_", 0) == 0 || code.rfind("TERRAIN_", 0) == 0 ||
        code.rfind("MANIFEST_", 0) == 0) return 30;
    return 99;
}

inline int readiness_status_class(const std::string& status)
{
    if (status == "pass") return 1;
    if (status == "warn") return 2;
    if (status == "fail") return 3;
    return 9;
}

inline bool readiness_item_chunk(const std::string& body, const std::string& id,
                                 std::string* chunk)
{
    std::string needle = "\"id\":\"" + id + "\"";
    size_t pos = body.find(needle);
    if (pos == std::string::npos) return false;
    size_t end = body.find("\"id\":\"", pos + needle.size());
    if (chunk) *chunk = body.substr(pos, end == std::string::npos ? end : end - pos);
    return true;
}

inline bool readiness_item_state(const std::string& body, const std::string& id,
                                 std::string* status, std::string* code)
{
    std::string needle = "\"id\":\"" + id + "\"";
    size_t pos = body.find(needle);
    if (pos == std::string::npos) return false;
    size_t start = body.rfind('{', pos);
    if (start == std::string::npos) return false;
    size_t end = body.find('}', pos + needle.size());
    if (end == std::string::npos) return false;
    std::string chunk = body.substr(start, end - start + 1);
    std::string st;
    if (!json_extract_string(chunk, "status", &st)) return false;
    if (status) *status = st;
    json_extract_string(chunk, "code", code);
    return true;
}

inline bool socket_table_readable()
{
    const char* paths[2] = {"/proc/net/tcp", "/proc/net/tcp6"};
    for (int idx = 0; idx < 2; ++idx) {
        int fd = ::open(paths[idx], O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            if (idx == 1 && errno == ENOENT) continue;
            return false;
        }
        char buf[256];
        bool read_ok = false;
        for (;;) {
            ssize_t n = ::read(fd, buf, sizeof(buf));
            if (n < 0 && errno == EINTR) continue;
            read_ok = n >= 0;
            break;
        }
        ::close(fd);
        if (!read_ok) return false;
    }
    return true;
}

inline long long readiness_expected_pass_diag(const std::string& body,
                                              const std::vector<std::string>& ids)
{
    int mask = 0;
    int first = -1;
    std::string first_code;
    for (size_t i = 0; i < ids.size(); ++i) {
        std::string st;
        std::string code;
        bool ok = readiness_item_state(body, ids[i], &st, &code) && st == "pass";
        if (!ok) {
            if (i < 31) mask |= (1 << i);
            if (first < 0) { first = static_cast<int>(i); first_code = code; }
        }
    }
    if (first < 0) return 0;
    int cls = readiness_code_class(first_code);
    return 120000000LL + static_cast<long long>(mask) * 1000LL +
           static_cast<long long>(first) * 100LL + cls;
}

inline std::string write_backend_config(Suite& s, const GameInfo& game,
                                        bool real_services = false)
{
    std::string path = path_join(s.config_dir, "companion-backend.conf");
    std::map<std::string, std::string> values = {
        {"format", "loa-backend-config/v1"},
        {"runtime", path_join(s.lib_dir, "libcompanion_runtime.so")},
        {"config_dir", s.config_dir},
        {"db_data_dir", s.db_dir},
        {"run_dir", s.run_dir},
        {"log_dir", s.log_dir},
        {"game_data_dir", game.data_dir},
        {"game_manifest", game.manifest},
        {"socket", s.socket_path},
        {"mariadbd", path_join(s.lib_dir, "libmariadbd.so")},
        {"authserver", real_services ? path_join(s.lib_dir, "libauthserver.so") : s.driver_path},
        {"worldserver", real_services ? path_join(s.lib_dir, "libworldserver.so") : s.driver_path},
        {"mariadb_cli", path_join(s.lib_dir, "libmariadb_cli.so")},
        {"source_dir", s.runtime_dir},
        {"auth_port", "43924"},
        {"world_port", "48085"},
        {"startup_timeout", "90"},
        {"shutdown_timeout", "20"},
        {"restart_attempts", "0"},
        {"restart_backoff", "1"},
        {"idle_timeout", "0"},
        {"battery_stop_percent", "0"},
        {"battery_start_min_percent", "0"},
        {"on_power_save", "ignore"},
        {"power_debounce", "30"},
        {"power_state_max_age", "120"},
    };
    std::string text;
    for (const auto& kv : values)
        text += kv.first + "=" + kv.second + "\n";
    write_file_atomic(path, text, 0600);
    return path;
}

inline ProcResult run_backend_cli(Suite& s, const std::string& cfg_path,
                                  const std::string& command, int timeout_ms)
{
    std::vector<std::string> argv = {
        path_join(s.lib_dir, "libcompanion_backend.so"), command
    };
    std::map<std::string, std::string> env = {
        {"COMPANION_BACKEND_CONFIG", cfg_path}
    };
    return run_process(argv, s.root, "", "", budget_ms(s, timeout_ms), 256 * 1024,
                       -1, 0, 0, env);
}

inline bool ensure_update_tracking_tables(Suite& s, int* failed_db)
{
    static const std::vector<std::string> dbs = {
        "auth", "characters", "world", "playerbots"
    };
    const std::string sql =
        "CREATE TABLE IF NOT EXISTS `updates` ("
        "`name` VARCHAR(255) NOT NULL PRIMARY KEY"
        ") ENGINE=InnoDB DEFAULT CHARSET=utf8;"
        "CREATE TABLE IF NOT EXISTS `updates_include` ("
        "`path` VARCHAR(255) NOT NULL PRIMARY KEY,"
        "`state` VARCHAR(64) NOT NULL DEFAULT 'RELEASED'"
        ") ENGINE=InnoDB DEFAULT CHARSET=utf8;";
    for (size_t i = 0; i < dbs.size(); ++i) {
        ProcResult r = run_sql(s, dbs[i], sql, "", 15000);
        if (r.timed_out || r.exit_code != 0) {
            if (failed_db) *failed_db = static_cast<int>(i);
            return false;
        }
    }
    return true;
}

inline bool wait_runtime_child_stopped(RuntimeRun& rr, int timeout_ms)
{
    int64_t deadline = now_ms() + timeout_ms;
    while (!child_poll_exit(rr.child) && now_ms() < deadline) {
        pump_child_output(rr.child);
        ::usleep(50000);
    }
    pump_child_output(rr.child);
    return rr.child.exited;
}

inline bool stop_control_child(ChildHandle& child, int timeout_ms, int* exit_code)
{
    if (child.pid <= 0) return true;
    if (!child.exited && ::kill(child.pid, SIGTERM) != 0 && errno != ESRCH)
        return false;
    int64_t deadline = now_ms() + timeout_ms;
    while (!child_poll_exit(child) && now_ms() < deadline) {
        pump_child_output(child);
        ::usleep(50000);
    }
    if (!child.exited) {
        ::kill(child.pid, SIGKILL);
        int st = 0;
        while (::waitpid(child.pid, &st, 0) < 0 && errno == EINTR) {}
        child.exited = true;
        child.status = st;
    }
    pump_child_output(child);
    if (!WIFEXITED(child.status)) return false;
    if (exit_code) *exit_code = WEXITSTATUS(child.status);
    return true;
}

inline void run_control_stopped_checks(Suite& s, const std::string& cfg_path,
                                       const std::string& pairing_code)
{
    std::string control_bin = path_join(s.lib_dir, "libcompanion_control.so");
    std::string backend_bin = path_join(s.lib_dir, "libcompanion_backend.so");
    std::string control_dir = path_join(
        s.run_dir, "control-stopped-" + std::to_string(static_cast<long long>(::getpid())) +
                       "-" + std::to_string(now_ms()));
    mkdir_p(control_dir, 0700);

    std::vector<std::string> pair_argv = {
        control_bin, "pair", "--control-dir", control_dir,
        "--scope", "control", "--label", "rmtest"
    };
    ProcResult pr = run_process(pair_argv, s.root, "", "", budget_ms(s, 15000), 65536);
    std::string code;
    size_t code_pos = pr.out.find("PAIRING_CODE=");
    if (code_pos != std::string::npos) {
        size_t start = code_pos + 13;
        size_t end = pr.out.find_first_of("\r\n", start);
        code = trim(pr.out.substr(start, end == std::string::npos ? end : end - start));
    }
    if (pr.timed_out || pr.exit_code != 0 || code.empty()) {
        emit_check("socket", "fail", pr.timed_out ? 1151 : 1152);
        fail(19);
    }

    std::vector<std::string> serve_argv = {
        control_bin, "serve", "--control-dir", control_dir,
        "--backend-helper", backend_bin,
        "--host", "127.0.0.1", "--port", "43924",
        "--readiness-cache-seconds", "0",
        "--idle-timeout-seconds", "0",
        "--shutdown-timeout", "5"
    };
    std::map<std::string, std::string> env = {
        {"COMPANION_BACKEND_CONFIG", cfg_path}
    };
    ChildHandle srv = spawn_child(serve_argv, s.root, "", env);
    bool ready = false;
    int64_t deadline = now_ms() + 15000;
    while (now_ms() < deadline) {
        pump_child_output(srv);
        if (child_poll_exit(srv)) break;
        if (is_regular(path_join(control_dir, "endpoint.json")) &&
            tcp_loopback_ready(43924)) {
            ready = true;
            break;
        }
        ::usleep(50000);
    }
    if (!ready) {
        bool exited = child_poll_exit(srv);
        int diag = 1304;
        if (exited) {
            if (srv.output.find("BIND_FAILED") != std::string::npos) diag = 1301;
            else if (srv.output.find("CONFIG") != std::string::npos) diag = 1302;
            else diag = 1303;
        } else if (srv.output.find("BIND_FAILED") != std::string::npos) {
            diag = 1301;
        }
        stop_control_child(srv, 3000, nullptr);
        emit_check("socket", "fail", diag);
        fail(19);
    }

    std::string endpoint = read_file_or_empty(path_join(control_dir, "endpoint.json"), 65536);
    std::string ep_host;
    long long ep_port = 0;
    if (!json_extract_string(endpoint, "host", &ep_host) || ep_host != "127.0.0.1" ||
        !json_extract_int(endpoint, "port", &ep_port) || ep_port != 43924) {
        stop_control_child(srv, 3000, nullptr);
        emit_check("socket", "fail", 1305);
        fail(19);
    }

    std::map<std::string, std::string> contract = {
        {"X-LoA-Contract-Version", "1"}
    };
    HttpResult unauth = http_loopback_request(43924, "GET", "/v1/status", "", "", contract);
    if (!unauth.ok || unauth.status != 401 || unauth.body.find("\"code\":\"UNAUTHORIZED\"") == std::string::npos) {
        stop_control_child(srv, 3000, nullptr);
        emit_check("socket", "fail", unauth.status == 401 ? 1311 : 1310);
        fail(19);
    }

    std::string pair_body = "{\"code\":\"" + json_escape_text(code) +
                            "\",\"client_label\":\"rmtest\"}";
    HttpResult paired = http_loopback_request(43924, "POST", "/v1/pair", "", pair_body, contract);
    std::string token;
    long long contract_version = 0;
    if (!paired.ok || paired.status != 200 ||
        !json_extract_int(paired.body, "contract_version", &contract_version) ||
        contract_version != 1 ||
        !json_extract_string(paired.body, "token", &token) || token.empty() ||
        paired.body.find("\"scopes\":[\"read\",\"control\"]") == std::string::npos) {
        stop_control_child(srv, 3000, nullptr);
        emit_check("socket", "fail", paired.status == 200 ? 1321 : 1320);
        fail(19);
    }

    HttpResult st = http_loopback_request(43924, "GET", "/v1/status", token, "", contract);
    std::string top_state;
    std::string db_state;
    bool got_state = json_extract_string(st.body, "state", &top_state);
    bool got_db = json_extract_string_in_object(st.body, "database", "state", &db_state);
    long long status_timeout = 0;
    bool got_timeout = json_extract_int(st.body, "shutdown_timeout_seconds", &status_timeout);
    if (!st.ok || st.status != 200 || !got_state || top_state != "stopped" ||
        !got_db || db_state != "stopped" ||
        st.body.find("\"name\":\"auth\"") == std::string::npos ||
        st.body.find("\"name\":\"world\"") == std::string::npos ||
        st.body.find("\"ready\":true") != std::string::npos ||
        !got_timeout || status_timeout != 20) {
        stop_control_child(srv, 3000, nullptr);
        emit_check("socket", "fail", st.status == 200 ? 1331 : 1330);
        fail(19);
    }

    HttpResult rd = http_loopback_request(43924, "GET", "/v1/readiness", token, "", contract);
    std::string schema;
    bool ready_flag = true;
    bool got_ready = json_extract_bool(rd.body, "ready", &ready_flag);
    long long fail_count = -1;
    bool got_counts = json_extract_int_in_object(rd.body, "counts", "fail", &fail_count);
    if (!rd.ok || rd.status != 200 ||
        !json_extract_string(rd.body, "schema", &schema) || schema != "loa-readiness/v1" ||
        !got_ready || ready_flag || !got_counts || fail_count < 3 ||
        rd.body.find("\"contract_version\":1") == std::string::npos) {
        stop_control_child(srv, 3000, nullptr);
        emit_check("socket", "fail", rd.status == 200 ? 1349 : 1348);
        fail(19);
    }
    bool proc_ok = socket_table_readable();
    (void)proc_ok;
    struct ExpectItem { const char* id; const char* status; };
    const std::vector<ExpectItem> expected = {
        {"database_reachable", "fail"},
        {"database_engine", "fail"},
        {"schema_current", "fail"},
        {"manifest_complete", "pass"},
        {"no_placeholder_tiles", "pass"},
        {"mmap_coverage", "pass"},
#if defined(__ANDROID__)
        {"loopback_only_ports", "fail"},
#else
        {"loopback_only_ports", proc_ok ? "pass" : "fail"},
#endif
        {"auth_service", "fail"},
        {"world_service", "fail"},
    };
    for (size_t i = 0; i < expected.size(); ++i) {
        std::string item_status;
        std::string item_code;
        bool state_ok = readiness_item_state(rd.body, expected[i].id, &item_status, &item_code) &&
                        item_status == expected[i].status;
        if (state_ok && expected[i].id == std::string("loopback_only_ports") &&
            item_status == "fail" && item_code != "SOCKET_TABLE_UNREADABLE" &&
            item_code != "LISTENER_UNVERIFIED")
            state_ok = false;
        if (!state_ok) {
            long long diag = 134000000LL + static_cast<long long>(i) * 1000LL +
                             static_cast<long long>(readiness_status_class(item_status)) * 100LL +
                             readiness_code_class(item_code);
            stop_control_child(srv, 3000, nullptr);
            emit_check("socket", "fail", diag);
            fail(19);
        }
    }

    int exit_code = -1;
    if (!stop_control_child(srv, 5000, &exit_code) || exit_code != 0) {
        emit_check("socket", "fail", 1350);
        fail(19);
    }
    if (path_exists_lstat(path_join(control_dir, "endpoint.json"))) {
        emit_check("socket", "fail", 1352);
        fail(19);
    }
    emit_check("socket", "pass");

    std::string control_log = read_file_or_empty(path_join(control_dir, "control.log"), 1024 * 1024);
    if (control_log.empty()) {
        emit_check("config", "fail", 1366);
        fail(19);
    }
    if (control_log.find(code) != std::string::npos) {
        emit_check("config", "fail", 1360);
        fail(19);
    }
    if (control_log.find(token) != std::string::npos) {
        emit_check("config", "fail", 1361);
        fail(19);
    }
    if (!path_mode_is(control_dir, 0700)) {
        emit_check("config", "fail", 1362);
        fail(19);
    }
    if (!path_mode_is(path_join(control_dir, "control.log"), 0600)) {
        emit_check("config", "fail", 1363);
        fail(19);
    }
    if (!path_mode_is(path_join(control_dir, "clients.json"), 0600)) {
        emit_check("config", "fail", 1364);
        fail(19);
    }
    if (!path_mode_is(path_join(control_dir, "pairings.json"), 0600)) {
        emit_check("config", "fail", 1365);
        fail(19);
    }
    emit_check("config", "pass");

    bool port_free = proc_ok ? tcp_loopback_port_free(43924)
                             : !tcp_loopback_ready(43924);
    if (!port_free) {
        emit_check("port", "fail", 1370);
        fail(19);
    }
    emit_check("port", "pass");
    (void)pairing_code;
}

inline bool run_backend_and_control_checks(Suite& s, const GameInfo& game, RuntimeRun& rr,
                                           bool run_control = true,
                                           bool real_services = false)
{
    int failed_db = -1;
    if (!ensure_update_tracking_tables(s, &failed_db)) {
        emit_check("readiness", "fail", 1100 + failed_db);
        fail(31);
    }
    std::string cfg_path = write_backend_config(s, game, real_services);

    ProcResult bst = run_backend_cli(s, cfg_path, "status", 15000);
    if (bst.timed_out || bst.exit_code != 0) {
        emit_check("readiness", "fail", bst.timed_out ? 1101 : 1102);
        fail(31);
    }
    std::string state;
    if (!json_extract_string(bst.out, "state", &state) || state != "running" ||
        bst.out.find("\"services\":[{\"name\":\"auth\",\"state\":\"running\",\"ready\":true},"
                     "{\"name\":\"world\",\"state\":\"running\",\"ready\":true}]") ==
            std::string::npos) {
        emit_check("readiness", "fail", 1103);
        fail(31);
    }

    ProcResult brd = run_backend_cli(s, cfg_path, "readiness", 30000);
    if (brd.timed_out || brd.exit_code != 0) {
        emit_check("readiness", "fail", brd.timed_out ? 1111 : 1112);
        fail(31);
    }
    const std::vector<std::string> backend_ids = {
        "database_reachable", "database_engine", "schema_current",
        "manifest_complete", "no_placeholder_tiles", "mmap_coverage",
        "loopback_only_ports"
    };
    bool proc_ok = socket_table_readable();
    (void)proc_ok;
    bool degraded = false;
    {
        int mask = 0;
        int first = -1;
        std::string first_code;
        for (size_t i = 0; i < backend_ids.size(); ++i) {
            std::string st;
            std::string code;
            bool ok = readiness_item_state(brd.out, backend_ids[i], &st, &code);
            if (backend_ids[i] == "loopback_only_ports") {
                bool proof_failed = st == "fail" &&
                    (code.rfind("LISTENER_", 0) == 0 || code == "SOCKET_TABLE_UNREADABLE");
                ok = ok && (st == "pass" || proof_failed);
            } else {
                ok = ok && st == "pass";
            }
            if (!ok) {
                if (i < 31) mask |= (1 << static_cast<int>(i));
                if (first < 0) { first = static_cast<int>(i); first_code = code; }
            }
        }
        if (first >= 0) {
            long long diag = 120000000LL + static_cast<long long>(mask) * 1000LL +
                             static_cast<long long>(first) * 100LL +
                             readiness_code_class(first_code);
            emit_check("readiness", "fail", diag);
            fail(31);
        }
        std::string loopback_status;
        std::string loopback_code;
        bool have_loopback = readiness_item_state(brd.out, "loopback_only_ports",
                                                   &loopback_status, &loopback_code);
        bool listener_unverified = have_loopback && loopback_status == "fail" &&
            (loopback_code.rfind("LISTENER_", 0) == 0 ||
             loopback_code == "SOCKET_TABLE_UNREADABLE");
        if (listener_unverified) {
            size_t idx = 6;
            long long diag = 120000000LL + static_cast<long long>(1 << idx) * 1000LL +
                             static_cast<long long>(idx) * 100LL + 71;
            emit_check("readiness", "fail", diag);
            degraded = true;
        } else if (brd.out.find("auth=listening") == std::string::npos ||
                   brd.out.find("world=listening") == std::string::npos) {
            emit_check("readiness", "fail", 1113);
            fail(31);
        } else {
            emit_check("readiness", "pass");
        }
    }

    ProcResult bstop = run_backend_cli(s, cfg_path, "stop", 40000);
    if (bstop.timed_out || bstop.exit_code != 0) {
        emit_check("shutdown", "fail", bstop.timed_out ? 1121 : 1122);
        fail(18);
    }
    bool exited = wait_runtime_child_stopped(rr, 25000);
    if (!exited) {
        emit_check("shutdown", "fail", 1123);
        fail(18);
    }
    rr.running = false;
    bool marker_ok = rr.child.output.find("COMPANION_RUNTIME_STOPPED") != std::string::npos;
    bool rc_ok = WIFEXITED(rr.child.status) && WEXITSTATUS(rr.child.status) == 0;
    if (!marker_ok || !rc_ok) {
        emit_check("shutdown", "fail", marker_ok ? 1125 : 1124);
        fail(18);
    }
    PortRebindResult auth_port = probe_tcp_loopback_port_release(43924);
    PortRebindResult world_port = probe_tcp_loopback_port_release(48085);
    bool socket_clean = !socket_connect_unix(s.socket_path);
    if (!auth_port.ok() || !world_port.ok() || !socket_clean) {
        bool emitted = false;
        if (!auth_port.ok()) { emit_check("shutdown", "fail", auth_port.diag_code()); emitted = true; }
        if (!world_port.ok()) { emit_check("shutdown", "fail", world_port.diag_code()); emitted = true; }
        if (!emitted) emit_check("shutdown", "fail", 1126);
        fail(18);
    }

    ProcResult st2 = run_backend_cli(s, cfg_path, "status", 15000);
    std::string state2;
    std::string db_state2;
    if (st2.timed_out || st2.exit_code != 0 ||
        !json_extract_string(st2.out, "state", &state2) || state2 != "stopped" ||
        !json_extract_string_in_object(st2.out, "database", "state", &db_state2) ||
        db_state2 != "stopped") {
        emit_check("shutdown", "fail", st2.timed_out ? 1130 : 1131);
        fail(18);
    }

    ProcResult rd2 = run_backend_cli(s, cfg_path, "readiness", 30000);
    if (rd2.timed_out || rd2.exit_code != 0) {
        emit_check("shutdown", "fail", rd2.timed_out ? 1134 : 1135);
        fail(18);
    }
    struct ExpectItem2 { const char* id; const char* status; };
    const std::vector<ExpectItem2> stopped_expected = {
        {"database_reachable", "fail"},
        {"schema_current", "fail"},
        {"manifest_complete", "pass"},
        {"no_placeholder_tiles", "pass"},
        {"mmap_coverage", "pass"},
#if defined(__ANDROID__)
        {"loopback_only_ports", "fail"},
#else
        {"loopback_only_ports", proc_ok ? "pass" : "fail"},
#endif
    };
    for (size_t i = 0; i < stopped_expected.size(); ++i) {
        std::string item_status;
        std::string item_code;
        bool ok = readiness_item_state(rd2.out, stopped_expected[i].id, &item_status, &item_code) &&
                  item_status == stopped_expected[i].status;
        if (ok && stopped_expected[i].id == std::string("loopback_only_ports") &&
            item_status == "fail" && item_code != "SOCKET_TABLE_UNREADABLE" &&
            item_code != "LISTENER_UNVERIFIED")
            ok = false;
        if (!ok) {
            long long item_diag = 121000000LL + static_cast<long long>(i) * 1000LL +
                                  static_cast<long long>(readiness_status_class(item_status)) * 100LL +
                                  readiness_code_class(item_code);
            emit_check("shutdown", "fail", item_diag);
            fail(18);
        }
    }
    emit_check("shutdown", "pass");

    if (run_control)
        run_control_stopped_checks(s, cfg_path, "");
    return degraded;
}

}  // namespace rm

#endif
