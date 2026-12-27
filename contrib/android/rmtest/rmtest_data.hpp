#ifndef RMTEST_DATA_HPP
#define RMTEST_DATA_HPP
#include "rmtest_migrate.hpp"

namespace rm {

inline long long data_error_diag(const ProcResult& r)
{
    if (r.timed_out) return 300;
    std::string code;
    size_t pos = r.out.rfind("code=");
    if (pos != std::string::npos) {
        size_t start = pos + 5;
        size_t end = r.out.find_first_of(" \t\r\n", start);
        code = r.out.substr(start, end == std::string::npos ? end : end - start);
    }
    if (code == "GAME_DATA_MARKER_INVALID") return 201;
    if (code == "TERRAIN_SIDECAR_MISMATCH") return 202;
    if (code == "GAME_DATA_HASH_MISMATCH") return 203;
    if (code == "GAME_DATA_EXTRA_FILE") return 204;
    if (code == "GAME_DATA_MISSING") return 205;
    if (code == "GAME_DATA_UNSAFE") return 206;
    if (code == "GAME_DATA_PLACEHOLDER") return 207;
    if (code == "GAME_DATA_MANIFEST_INVALID") return 208;
    if (code == "TERRAIN_SOURCE_MISSING") return 209;
    if (code == "GAME_DATA_FORMAT_INVALID") return 210;
    if (code == "ANCHOR_UNSAFE") return 211;
    if (code == "OUTSIDE_ANCHOR") return 212;
    if (code == "INVALID_LOCK_PATH") return 213;
    if (code == "INVALID_STATE_PATH") return 214;
    if (code == "TARGET_UNSAFE") return 215;
    if (code == "PREFLIGHT_UNSAFE") return 216;
    if (code == "PREFLIGHT_FAILED") return 217;
    if (code == "SYMLINK_REJECTED") return 218;
    if (code.empty()) return 290 + std::min(9, std::max(0, r.exit_code));
    return 299;
}

inline std::string data_anchor(Suite& s)
{
    std::string parent = dirname_of(s.root);
    if (parent.empty() || parent == "/") parent = s.root;
    return real_or_abs(parent);
}

inline long long companion_data_verify(Suite& s, const std::string& manifest,
                                       const std::string& data_dir, int timeout_ms,
                                       long long* diag = nullptr)
{
    std::string mreal = real_or_abs(manifest);
    std::string dreal = real_or_abs(data_dir);
    std::vector<std::string> argv = {
        path_join(s.lib_dir, "libcompanion_data.so"), "verify",
        "--anchor", data_anchor(s),
        "--manifest", mreal, "--data-dir", dreal, "--require-marker",
        "--require-terrain-coverage"
    };
    ProcResult r = run_process(argv, s.root, "", "", budget_ms(s, timeout_ms), 65536);
    if (r.timed_out || r.exit_code != 0 || r.out.find("COMPANION_DATA_VERIFY_OK") == std::string::npos) {
        if (diag) *diag = 2000 + data_error_diag(r);
        return -1;
    }
    size_t pos = r.out.find("files=");
    if (pos == std::string::npos) return 0;
    return std::atoll(r.out.c_str() + pos + 6);
}

inline bool has_required_roots(const std::string& dir)
{
    for (const char* root : {"dbc", "maps", "vmaps", "mmaps", "cameras"}) {
        if (!is_dir(path_join(dir, root))) return false;
    }
    return true;
}

inline GameInfo stage_game_from(Suite& s, const std::string& manifest,
                                const std::string& source)
{
    std::string mreal = real_or_abs(manifest);
    std::string sreal = real_or_abs(source);
    std::string target = path_join(s.state_root, "game-data");
    std::string state = path_join(s.state_root, "game-stage.state");
    mkdir_p(s.state_root, 0700);
    std::vector<std::string> argv = {
        path_join(s.lib_dir, "libcompanion_data.so"), "stage",
        "--anchor", data_anchor(s),
        "--manifest", mreal, "--source", sreal, "--target", target, "--state", state,
        "--require-terrain-coverage"
    };
    int stage_budget = suite_budget_ms() > 388000 ? 900000 : 300000;
    ProcResult r = run_process(argv, s.root, "", "", budget_ms(s, stage_budget), 65536);
    if (r.timed_out || r.exit_code != 0 || r.out.find("COMPANION_DATA_STAGE_OK") == std::string::npos) {
        emit_check("data", "fail", 1000 + data_error_diag(r));
        fail(9);
    }
    long long diag = 2999;
    long long files = companion_data_verify(s, mreal, target,
                                            suite_budget_ms() > 388000 ? 900000 : 240000,
                                            &diag);
    if (files < 0) {
        emit_check("data", "fail", diag);
        fail(9);
    }
    std::string saved_manifest = path_join(s.state_root, "game-manifest.json");
    std::string manifest_text = read_file_limited(mreal, 16 * 1024 * 1024);
    write_file_atomic(saved_manifest, manifest_text, 0600);
    return GameInfo{saved_manifest, target, files};
}

inline GameInfo discover_game_data(Suite& s)
{
    std::vector<std::string> manifests = {
        path_join(s.root, "game.json"),
        path_join(s.root, "game/game.json"),
        path_join(s.runtime_dir, "game.json"),
        path_join(s.root, "runtime/game.json")
    };
    std::vector<std::string> datas = {
        path_join(s.root, "game"),
        path_join(s.root, "game/data"),
        path_join(s.root, "runtime/game"),
        path_join(s.runtime_dir, "game")
    };
    std::string state_manifest = path_join(s.state_root, "game-manifest.json");
    std::string state_data = path_join(s.state_root, "game-data");
    if (is_regular(state_manifest) && is_dir(state_data)) {
        long long files = companion_data_verify(s, state_manifest, state_data, suite_budget_ms() > 388000 ? 900000 : 240000);
        if (files >= 0) return GameInfo{state_manifest, state_data, files};
    }
    std::string manifest;
    for (const std::string& m : manifests) {
        if (is_regular(m)) { manifest = m; break; }
    }
    if (manifest.empty()) { emit_check("data", "fail", 91); fail(9); }
    std::vector<std::string> sources;
    for (const std::string& d : datas) {
        if (is_dir(d) && has_required_roots(d)) sources.push_back(d);
    }
    for (const std::string& d : sources) {
        long long files = companion_data_verify(s, manifest, d, suite_budget_ms() > 388000 ? 900000 : 120000);
        if (files >= 0) return GameInfo{real_or_abs(manifest), real_or_abs(d), files};
    }
    if (sources.empty()) { emit_check("data", "fail", 92); fail(9); }
    return stage_game_from(s, manifest, sources.front());
}

inline GameInfo build_synthetic_game(Suite& s)
{
    std::string manifest = path_join(s.state_root, "synth4-manifest.json");
    std::string data = path_join(s.state_root, "synth4-data");
    if (is_regular(manifest) && is_dir(data)) {
        long long existing = companion_data_verify(s, manifest, data, 30000);
        if (existing >= 0) return GameInfo{manifest, data, existing};
    }
    std::string src = path_join(s.state_root, "synth4-src");
    for (const char* root : {"dbc", "maps", "vmaps", "mmaps", "cameras"})
        mkdir_p(path_join(src, root), 0700);
    Bytes dbc;
    append_bytes(dbc, "WDBC", 4);
    append_u32le(dbc, 0);
    append_u32le(dbc, 1);
    append_u32le(dbc, 1);
    append_u32le(dbc, 0);
    std::string dbc_text(reinterpret_cast<const char*>(dbc.data()), dbc.size());
    write_file_atomic(path_join(src, "dbc/synthetic.dbc"), dbc_text, 0600);
    std::string sidecar_text =
        "{\"schema\":\"loa-terrain-coverage/v1\",\"target_build\":18414,"
        "\"header_build\":18414,\"expected_tiles\":1,\"present_tiles\":1,"
        "\"maps_expected\":1,\"maps_present\":1,"
        "\"expected_tiles_sha256\":\"59a301a026864e274164c0ec15334107edfae05fcb45effbd726a6a2372804fc\","
        "\"result\":\"pass\",\"build_override\":false}";
    write_file_atomic(path_join(src, "dbc/terrain-coverage.json"), sidecar_text, 0600);
    std::string map_text = std::string("MAPS|10|18414|") + std::string(30, '\0');
    write_file_atomic(path_join(src, "maps/0001_01_02.map"), map_text, 0600);
    write_file_atomic(path_join(src, "mmaps/0001_01_02.mmtile"), "mmap", 0600);
    write_file_atomic(path_join(src, "vmaps/0001_02_01.vmtile"), "vmap", 0600);
    struct Entry { std::string path; unsigned long long size; std::string sha; };
    std::vector<Entry> entries;
    auto add_entry = [&](const std::string& rel, const std::string& content) {
        auto d = Sha256::digest(reinterpret_cast<const uint8_t*>(content.data()), content.size());
        entries.push_back(Entry{rel, static_cast<unsigned long long>(content.size()), hex_lower(d)});
    };
    add_entry("dbc/synthetic.dbc", dbc_text);
    add_entry("dbc/terrain-coverage.json", sidecar_text);
    add_entry("maps/0001_01_02.map", map_text);
    add_entry("mmaps/0001_01_02.mmtile", "mmap");
    add_entry("vmaps/0001_02_01.vmtile", "vmap");
    std::sort(entries.begin(), entries.end(),
              [](const Entry& a, const Entry& b) { return a.path < b.path; });
    std::string files_json;
    for (size_t i = 0; i < entries.size(); ++i) {
        if (i) files_json += ",";
        files_json += "{\"path\":\"" + entries[i].path + "\",\"size\":" +
                      std::to_string(entries[i].size) + ",\"sha256\":\"" +
                      entries[i].sha + "\"}";
    }
    std::string manifest_text =
        "{\"schema\":\"loa-game-data-manifest/v1\",\"build\":18414,\"locale\":\"enUS\","
        "\"generator\":{\"source\":\"rmtest-synthetic\"},"
        "\"roots\":[\"dbc\",\"maps\",\"vmaps\",\"mmaps\",\"cameras\"],"
        "\"coverage\":{\"dbc\":2,\"maps\":1,\"vmaps\":1,\"mmaps\":1,\"cameras\":0},"
        "\"files\":[" + files_json + "]}";
    write_file_atomic(manifest, manifest_text, 0600);
    std::string state = path_join(s.state_root, "synth4-stage.state");
    std::vector<std::string> argv = {
        path_join(s.lib_dir, "libcompanion_data.so"), "stage",
        "--anchor", data_anchor(s),
        "--manifest", manifest, "--source", src, "--target", data, "--state", state
    };
    ProcResult r = run_process(argv, s.root, "", "", budget_ms(s, 60000), 65536);
    check_or_fail(!r.timed_out && r.exit_code == 0 &&
                  r.out.find("COMPANION_DATA_STAGE_OK") != std::string::npos, "stage", 9);
    long long files = companion_data_verify(s, manifest, data, 30000);
    check_or_fail(files >= 0, "stage", 9);
    return GameInfo{manifest, data, files};
}
}  // namespace rm

#endif
