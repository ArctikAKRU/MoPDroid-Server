#ifndef RMTEST_MIGRATE_HPP
#define RMTEST_MIGRATE_HPP
#include "rmtest_suite.hpp"

namespace rm {

inline void walk_sql_dir(const std::string& dir, std::map<std::string, std::string>& out)
{
    DIR* d = ::opendir(dir.c_str());
    if (!d) fail(7);
    struct dirent* ent = nullptr;
    while ((ent = ::readdir(d)) != nullptr) {
        std::string name(ent->d_name);
        if (name == "." || name == "..") continue;
        std::string full = path_join(dir, name);
        struct stat st {};
        if (::lstat(full.c_str(), &st) != 0) { ::closedir(d); fail(7); }
        if (S_ISLNK(st.st_mode)) { ::closedir(d); fail(7); }
        if (S_ISDIR(st.st_mode)) {
            walk_sql_dir(full, out);
        } else if (S_ISREG(st.st_mode)) {
            if (name.size() > 4 && name.substr(name.size() - 4) == ".sql") {
                if (out.count(name)) { ::closedir(d); fail(7); }
                out[name] = full;
            }
        }
    }
    ::closedir(d);
}

inline bool valid_update_name(const std::string& name)
{
    if (name.empty() || name.size() > 255) return false;
    for (char c : name) {
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
              (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-'))
            return false;
    }
    return name.size() > 4 && name.substr(name.size() - 4) == ".sql";
}

struct MigrateInfo {
    long long table_total = 0;
    long long update_applied = 0;
    long long imports = 0;
};

struct SqlChunk {
    uint64_t offset = 0;
    uint64_t length = 0;
};

struct SqlPlan {
    std::vector<SqlChunk> chunks;
    uint64_t prefix_len = 0;
};

inline SqlPlan plan_sql_chunks(const std::string& path)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) fail(7);
    uint64_t size = static_cast<uint64_t>(st.st_size);
    const uint64_t max_chunk = 260ULL * 1024ULL * 1024ULL;
    SqlPlan plan;
    if (size <= max_chunk) {
        plan.chunks.push_back(SqlChunk{0, size});
        return plan;
    }
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) fail(7);
    std::vector<uint64_t> bounds;
    uint64_t pos = 0, line_start = 0, first_drop = UINT64_MAX;
    char prefix[33];
    size_t plen = 0;
    std::vector<char> buf(1024 * 1024);
    for (;;) {
        ssize_t n = ::read(fd, buf.data(), buf.size());
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) { ::close(fd); fail(7); }
        if (n == 0) break;
        for (ssize_t i = 0; i < n; ++i) {
            char c = buf[static_cast<size_t>(i)];
            ++pos;
            if (plen < 32) prefix[plen++] = c;
            if (c == '\n') {
                size_t l = plen;
                if (l > 0 && prefix[l - 1] == '\n') --l;
                if (l > 0 && prefix[l - 1] == '\r') --l;
                if (l == 14 && std::memcmp(prefix, "UNLOCK TABLES;", 14) == 0) {
                    bounds.push_back(pos);
                } else if (first_drop == UINT64_MAX && l >= 11 &&
                           std::memcmp(prefix, "DROP TABLE ", 11) == 0) {
                    first_drop = line_start;
                }
                line_start = pos;
                plen = 0;
            }
        }
    }
    ::close(fd);
    if (first_drop != UINT64_MAX) plan.prefix_len = first_drop;
    size_t nchunks = static_cast<size_t>((size + max_chunk - 1) / max_chunk);
    if (nchunks < 2) nchunks = 2;
    uint64_t prev = 0;
    for (size_t k = 1; k < nchunks; ++k) {
        uint64_t ideal = (size * static_cast<uint64_t>(k)) / static_cast<uint64_t>(nchunks);
        uint64_t best = 0, bestdist = UINT64_MAX;
        for (uint64_t b : bounds) {
            if (b <= prev || b >= size) continue;
            if (size - b < 1024ULL * 1024ULL) continue;
            uint64_t d = b > ideal ? b - ideal : ideal - b;
            if (d < bestdist) { bestdist = d; best = b; }
        }
        if (best == 0) fail(7);
        plan.chunks.push_back(SqlChunk{prev, best - prev});
        prev = best;
    }
    plan.chunks.push_back(SqlChunk{prev, size - prev});
    return plan;
}

inline std::string chunk_checkpoint_path(Suite& s, const std::string& name, size_t index)
{
    return path_join(s.checkpoint_dir, "import-" + name + "-chunk" +
                     std::to_string(static_cast<long long>(index)) + ".sha256");
}

inline std::string locate_ci_file(Suite& s, const std::string& name)
{
    const std::string candidates[] = {
        path_join(s.root, path_join("ci", name)),
        path_join(s.runtime_dir, path_join("ci", name)),
        path_join(s.root, name),
        path_join(s.runtime_dir, name)
    };
    for (const std::string& p : candidates) {
        if (is_regular(p)) return real_or_abs(p);
    }
    fail(7);
}

inline void ensure_realm_config(Suite& s)
{
    std::string sql =
        "ALTER TABLE `realmlist` MODIFY COLUMN `port` SMALLINT UNSIGNED NOT NULL DEFAULT 8085;\n"
        "DELETE FROM `realmlist` WHERE `id` <> 1;\n"
        "REPLACE INTO `realmlist` (`id`,`name`,`address`,`port`,`localAddress`,"
        "`localSubnetMask`,`icon`,`flag`,`timezone`,`allowedSecurityLevel`,`population`,"
        "`gamebuild`) VALUES (1,'MoP','127.0.0.1',48085,'127.0.0.1','255.255.255.0',"
        "0,0,14,0,0,18414);\n";
    ProcResult r = run_sql(s, "auth", sql, "", 15000);
    check_or_fail(!r.timed_out && r.exit_code == 0, "config", 6);
}

inline MigrateInfo suite_ensure_migrated(Suite& s, const std::string& data_dir)
{
    MigrateInfo info;
    suite_render_configs(s, data_dir, 0);
    struct DbSpec {
        const char* name;
        const char* sql_name;
        long long expected_tables;
    };
    const DbSpec specs[] = {
        {"auth", "auth.sql", 44},
        {"characters", "characters.sql", 132},
        {"world", "world.sql", 238},
        {"playerbots", "playerbots.sql", 33}
    };
    TempDb db;
    db.start(s, 60000);
    verify_db_meta(s);
    for (size_t si = 0; si < sizeof(specs) / sizeof(specs[0]); ++si) {
        const DbSpec& spec = specs[si];
        std::string path = locate_ci_file(s, spec.sql_name);
        std::string cp_path = path_join(s.checkpoint_dir, "import-" + std::string(spec.name) + ".sha256");
        std::string cp = trim(read_file_or_empty(cp_path, 1024));
        std::string digest;
        long long count = std::atoll(query_one(s, "",
            "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='" +
            std::string(spec.name) + "' AND table_type='BASE TABLE';", 15000).c_str());
        bool force_reimport = false;
        if (!cp.empty()) {
            digest = sha256_file_hex(path);
            if (cp == digest && count == spec.expected_tables) {
                info.table_total += count;
                continue;
            }
            force_reimport = true;
        }
        SqlPlan plan = plan_sql_chunks(path);
        if (digest.empty() && plan.chunks.size() > 1) {
            bool any_chunk_cp = false;
            for (size_t ci = 0; ci + 1 < plan.chunks.size(); ++ci) {
                if (is_regular(chunk_checkpoint_path(s, spec.name, ci))) {
                    any_chunk_cp = true;
                    break;
                }
            }
            if (any_chunk_cp) digest = sha256_file_hex(path);
        }
        auto sql_fail = [&](size_t chunk_index, int reason, int value) {
            db.stop(false);
            long long diag = static_cast<long long>(si + 1) * 100000000LL +
                             static_cast<long long>(chunk_index) * 10000000LL +
                             static_cast<long long>(reason) * 100000LL +
                             static_cast<long long>(std::max(0, std::min(value, 99999)));
            emit_check("sql", "fail", diag);
            fail(7);
        };
        size_t resume_prefix = 0;
        if (!force_reimport && !digest.empty()) {
            while (resume_prefix + 1 < plan.chunks.size() &&
                   trim(read_file_or_empty(chunk_checkpoint_path(s, spec.name, resume_prefix), 1024)) == digest)
                ++resume_prefix;
        }
        if (resume_prefix == 0) {
            std::string reset = "DROP DATABASE IF EXISTS `" + std::string(spec.name) +
                                "`; CREATE DATABASE `" + std::string(spec.name) +
                                "` DEFAULT CHARACTER SET utf8 COLLATE utf8_general_ci;";
            ProcResult rr = run_sql(s, "", reset, "", 30000);
            if (rr.timed_out || rr.exit_code != 0)
                sql_fail(0, 4, rr.timed_out ? 0 : rr.exit_code);
        }
        auto server_exit_value = [&]() -> int {
            if (!child_poll_exit(db.child)) return -1;
            int st = db.child.status;
            if (WIFEXITED(st)) return WEXITSTATUS(st);
            if (WIFSIGNALED(st)) return 128 + WTERMSIG(st);
            return 99999;
        };
        auto classify_failure = [&](const ProcResult& r, int& reason, int& value) {
            reason = 2;
            value = r.exit_code;
            if (r.timed_out) { reason = 1; value = 0; return; }
            int srv = server_exit_value();
            if (srv >= 0) { reason = 6; value = srv; return; }
            std::string lower = r.out;
            for (char& c : lower) {
                if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
            }
            if (lower.find("lost connection") != std::string::npos ||
                lower.find("server has gone away") != std::string::npos ||
                lower.find("can't connect") != std::string::npos) {
                reason = 5;
                return;
            }
            size_t ep = lower.find("error");
            if (ep != std::string::npos) {
                size_t p = ep + 5;
                if (p < lower.size() && lower[p] == ':') ++p;
                while (p < lower.size() && (lower[p] == ' ' || lower[p] == '\t')) ++p;
                int num = 0;
                bool any = false;
                while (p < lower.size() && lower[p] >= '0' && lower[p] <= '9') {
                    if (num < 100000) num = num * 10 + (lower[p] - '0');
                    any = true;
                    ++p;
                }
                if (any) { reason = 7; value = std::min(num, 99999); return; }
            }
            if (lower.find("no space left") != std::string::npos) {
                reason = 8; value = 28;
            } else if (lower.find("corrupt") != std::string::npos ||
                       lower.find("crashed") != std::string::npos ||
                       lower.find("assertion") != std::string::npos) {
                reason = 9;
            } else if (r.out.empty()) {
                reason = 20;
            } else {
                reason = 21;
                value = static_cast<int>(std::min<size_t>(r.out.size(), 99999));
            }
        };
        for (size_t ci = 0; ci < plan.chunks.size(); ++ci) {
            bool last = ci + 1 == plan.chunks.size();
            std::string chunk_cp = chunk_checkpoint_path(s, spec.name, ci);
            if (!last && ci < resume_prefix) continue;
            const SqlChunk& ch = plan.chunks[ci];
            long long prefix = ci == 0 ? 0 : static_cast<long long>(plan.prefix_len);
            ProcResult r = run_sql_range(s, spec.name, path, prefix,
                static_cast<long long>(ch.offset), static_cast<long long>(ch.length), suite_budget_ms() > 388000 ? 1740000 : 345000);
            if (r.timed_out || r.exit_code != 0) {
                int reason = 2, value = r.exit_code;
                classify_failure(r, reason, value);
                sql_fail(ci, reason, value);
            }
            if (!last) {
                if (!db.stop(false)) sql_fail(ci, 4, 0);
                if (digest.empty()) digest = sha256_file_hex(path);
                write_file_atomic(chunk_cp, digest + "\n", 0600);
                db.start(s, 60000);
            }
        }
        count = std::atoll(query_one(s, "",
            "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='" +
            std::string(spec.name) + "' AND table_type='BASE TABLE';", 15000).c_str());
        if (count != spec.expected_tables)
            sql_fail(plan.chunks.size() - 1, 3, static_cast<int>(count));
        if (digest.empty())
            digest = sha256_file_hex(path);
        write_file_atomic(cp_path, digest + "\n", 0600);
        info.table_total += count;
        ++info.imports;
    }
    struct UpdateSpec {
        const char* db;
        std::string dir;
    };
    std::vector<UpdateSpec> uspecs = {
        {"auth", path_join(s.runtime_dir, "sql/updates/master/auth")},
        {"characters", path_join(s.runtime_dir, "sql/updates/characters")},
        {"world", path_join(s.runtime_dir, "sql/updates/world")},
        {"playerbots", path_join(s.runtime_dir, "modules/mod_playerbots/data/sql/playerbots/updates")}
    };
    for (const UpdateSpec& us : uspecs) {
        std::map<std::string, std::string> available;
        walk_sql_dir(us.dir, available);
        ProcResult names_r = run_sql(s, us.db, "SELECT `name` FROM `updates`;", "", 30000);
        if (names_r.timed_out || names_r.exit_code != 0) {
            db.stop(false);
            emit_check("migration", "fail", 7);
            fail(7);
        }
        std::set<std::string> applied;
        for (const std::string& line : split_lines(names_r.out)) {
            std::string n = trim(line);
            if (!n.empty()) applied.insert(n);
        }
        std::vector<std::string> pending;
        for (const auto& kv : available) {
            if (!applied.count(kv.first)) pending.push_back(kv.first);
        }
        std::sort(pending.begin(), pending.end());
        for (const std::string& name : pending) {
            if (!valid_update_name(name)) {
                db.stop(false);
                emit_check("migration", "fail", 7);
                fail(7);
            }
            int64_t t0 = now_ms();
            ProcResult r = run_sql(s, us.db, "", available[name], 180000);
            long long elapsed = now_ms() - t0;
            if (r.timed_out || r.exit_code != 0) {
                db.stop(false);
                emit_check("migration", "fail", 7);
                fail(7);
            }
            std::string sql = "REPLACE INTO `updates` (`name`,`hash`,`state`,`speed`) VALUES ('" +
                              name + "','','RELEASED'," + std::to_string(elapsed) + ");";
            ProcResult wr = run_sql(s, us.db, sql, "", 15000);
            if (wr.timed_out || wr.exit_code != 0) {
                db.stop(false);
                emit_check("migration", "fail", 7);
                fail(7);
            }
            applied.insert(name);
            ++info.update_applied;
            ++info.imports;
        }
        ProcResult after_r = run_sql(s, us.db, "SELECT `name` FROM `updates`;", "", 30000);
        if (after_r.timed_out || after_r.exit_code != 0) {
            db.stop(false);
            emit_check("migration", "fail", 7);
            fail(7);
        }
        std::set<std::string> after;
        for (const std::string& line : split_lines(after_r.out)) {
            std::string n = trim(line);
            if (!n.empty()) after.insert(n);
        }
        for (const auto& kv : available) {
            if (!after.count(kv.first)) {
                db.stop(false);
                emit_check("migration", "fail", 7);
                fail(7);
            }
        }
    }
    ensure_realm_config(s);
    if (!db.stop(false)) {
        emit_check("shutdown", "fail", 18);
        fail(18);
    }
    return info;
}

}  // namespace rm

#endif
