#include <algorithm>
#include <cerrno>
#include <csignal>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <cstdlib>
#include <dirent.h>
#include <fcntl.h>
#include <filesystem>
#include <iostream>
#include <map>
#include <set>
#include <sstream>
#include <string>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <unistd.h>
#include <vector>

#include "companion_game_data.hpp"

namespace fs = std::filesystem;
using companion_game_data::Error;
using companion_game_data::GameManifest;
using companion_game_data::ManifestEntry;
using companion_game_data::gd_fail;

struct Options {
    std::string command;
    fs::path manifest;
    fs::path source;
    fs::path target;
    fs::path data_dir;
    fs::path state;
    fs::path anchor;
    fs::path live;
    fs::path live_manifest;
    fs::path pending;
    std::string expected_manifest_sha256;
    bool require_marker = false;
    bool require_terrain_coverage = true;
    bool progress = false;
};

static const size_t MAX_MANIFEST_BYTES = 64 * 1024 * 1024;
static const char* const STAGED_MARKER = ".loa-game-data-staged.json";

// Lines for a caller that shows progress (--progress): one when a pass starts,
// then at most one a second, and one when it ends.
class Progress {
public:
    explicit Progress(bool enabled) : enabled_(enabled) {}

    void start(const char* pass, uint64_t files, uint64_t bytes)
    {
        pass_ = pass;
        files_total_ = files;
        bytes_total_ = bytes;
        files_ = 0;
        bytes_ = 0;
        report();
    }
    void add(const ManifestEntry& entry)
    {
        ++files_;
        bytes_ += entry.size;
        if (files_ == files_total_ ||
            std::chrono::steady_clock::now() - last_ >= std::chrono::seconds(1))
            report();
    }

private:
    void report()
    {
        if (!enabled_)
            return;
        last_ = std::chrono::steady_clock::now();
        std::cout << "COMPANION_DATA_PROGRESS pass=" << pass_ << " files="
                  << files_ << "/" << files_total_ << " bytes=" << bytes_ << "/"
                  << bytes_total_ << std::endl;
    }

    bool enabled_;
    const char* pass_ = "";
    uint64_t files_total_ = 0;
    uint64_t bytes_total_ = 0;
    uint64_t files_ = 0;
    uint64_t bytes_ = 0;
    std::chrono::steady_clock::time_point last_;
};

static uint64_t manifest_bytes(const GameManifest& manifest)
{
    uint64_t total = 0;
    for (const ManifestEntry& entry : manifest.files)
        total += entry.size;
    return total;
}

class ScopedFd {
public:
    explicit ScopedFd(int fd = -1) : fd_(fd) {}
    ScopedFd(const ScopedFd&) = delete;
    ScopedFd& operator=(const ScopedFd&) = delete;
    ~ScopedFd()
    {
        if (fd_ >= 0)
            ::close(fd_);
    }
    int get() const { return fd_; }

private:
    int fd_;
};

#ifdef LOA_COMPANION_DATA_TEST_HOOK
// Host-test-only interruption and failure injection; never compiled into the APK.
static void test_point(const char* name)
{
    const char* crash = ::getenv("LOA_COMPANION_DATA_TEST_CRASH_POINT");
    if (crash != nullptr && std::string(crash) == name)
        ::kill(::getpid(), SIGKILL);
    const char* fail = ::getenv("LOA_COMPANION_DATA_TEST_FAIL_POINT");
    if (fail != nullptr && std::string(fail) == name)
        gd_fail("TEST_INJECTED_FAILURE");
}
#else
static void test_point(const char*) {}
#endif

static fs::path require_abs_path(const std::string& text)
{
    if (text.empty() || text[0] != '/' || text.find('\n') != std::string::npos ||
        text.find('\0') != std::string::npos)
        gd_fail("INVALID_ARGUMENT");
    size_t start = 1;
    while (start < text.size()) {
        size_t slash = text.find('/', start);
        std::string part = slash == std::string::npos
                               ? text.substr(start)
                               : text.substr(start, slash - start);
        if (part.empty())
            gd_fail("INVALID_ARGUMENT");
        if (part == ".." || part == ".")
            gd_fail("OUTSIDE_ANCHOR");
        if (slash == std::string::npos)
            break;
        start = slash + 1;
    }
    return fs::path(text);
}

static Options parse_args(int argc, char** argv)
{
    struct Spec {
        std::set<std::string> required;
        std::set<std::string> optional;
        bool marker_flag;
        bool coverage_flags;
    };
    static const std::map<std::string, Spec> specs = {
        {"stage", {{"--anchor", "--manifest", "--source", "--target"},
                   {"--state", "--live", "--expected-manifest-sha256"},
                   false, true}},
        {"verify", {{"--anchor", "--manifest", "--data-dir"},
                    {"--expected-manifest-sha256"}, true, true}},
        {"preflight", {{"--anchor", "--state", "--live", "--live-manifest",
                        "--pending"}, {}, false, false}},
        {"publish", {{"--anchor", "--state", "--live", "--live-manifest",
                      "--pending", "--manifest",
                      "--expected-manifest-sha256"}, {}, false, false}},
        {"recover", {{"--anchor", "--state", "--live", "--live-manifest",
                      "--pending"}, {}, false, false}},
        {"discard", {{"--anchor", "--state", "--live", "--live-manifest",
                      "--pending"}, {}, false, false}},
    };
    if (argc < 2)
        gd_fail("MISSING_COMMAND");
    Options opt;
    opt.command = argv[1];
    auto found = specs.find(opt.command);
    if (found == specs.end())
        gd_fail("UNKNOWN_COMMAND");
    const Spec& spec = found->second;
    std::map<std::string, std::string> values;
    std::set<std::string> flags;
    for (int i = 2; i < argc; ++i) {
        std::string key = argv[i];
        bool is_flag =
                (spec.marker_flag && key == "--require-marker") ||
                (spec.coverage_flags && (key == "--progress" ||
                                         key == "--require-terrain-coverage" ||
                                         key == "--allow-missing-terrain-coverage"));
        if (is_flag) {
            if (!flags.insert(key).second)
                gd_fail("DUPLICATE_ARGUMENT");
            continue;
        }
        if (!spec.required.count(key) && !spec.optional.count(key))
            gd_fail("UNKNOWN_ARGUMENT");
        if (i + 1 >= argc)
            gd_fail("MISSING_ARGUMENT");
        if (!values.emplace(key, argv[++i]).second)
            gd_fail("DUPLICATE_ARGUMENT");
    }
    for (const std::string& key : spec.required) {
        if (!values.count(key))
            gd_fail("MISSING_ARGUMENT");
    }
    if (flags.count("--require-terrain-coverage") &&
        flags.count("--allow-missing-terrain-coverage"))
        gd_fail("CONFLICTING_ARGUMENT");
    opt.require_marker = flags.count("--require-marker") != 0;
    opt.progress = flags.count("--progress") != 0;
    opt.require_terrain_coverage =
            flags.count("--allow-missing-terrain-coverage") == 0;
    auto path_value = [&values](const char* key, fs::path& out) {
        auto it = values.find(key);
        if (it != values.end())
            out = require_abs_path(it->second);
    };
    path_value("--anchor", opt.anchor);
    path_value("--manifest", opt.manifest);
    path_value("--source", opt.source);
    path_value("--target", opt.target);
    path_value("--data-dir", opt.data_dir);
    path_value("--state", opt.state);
    path_value("--live", opt.live);
    path_value("--live-manifest", opt.live_manifest);
    path_value("--pending", opt.pending);
    if (opt.command == "stage" && opt.state.empty())
        opt.state = fs::path(opt.target.string() + ".stage-state.jsonl");
    auto digest = values.find("--expected-manifest-sha256");
    if (digest != values.end()) {
        if (!companion_game_data::valid_sha256(digest->second))
            gd_fail("INVALID_ARGUMENT");
        opt.expected_manifest_sha256 = digest->second;
    }
    return opt;
}

struct Anchor {
    fs::path path;
    int fd = -1;
    dev_t dev = 0;
    ino_t ino = 0;

    explicit Anchor(const fs::path& raw) : path(raw.lexically_normal())
    {
        if (path.empty() || path == fs::path("/"))
            gd_fail("ANCHOR_UNSAFE");
        struct stat st {};
        if (::lstat(path.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
            !S_ISDIR(st.st_mode) || st.st_uid != ::geteuid() ||
            (st.st_mode & S_IWOTH) != 0)
            gd_fail("ANCHOR_UNSAFE");
        int opened = ::open(path.c_str(),
                            O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        if (opened < 0)
            gd_fail("ANCHOR_UNSAFE");
        struct stat fst {};
        if (::fstat(opened, &fst) != 0 || !S_ISDIR(fst.st_mode) ||
            fst.st_uid != ::geteuid() || fst.st_dev != st.st_dev ||
            fst.st_ino != st.st_ino || (fst.st_mode & S_IWOTH) != 0) {
            ::close(opened);
            gd_fail("ANCHOR_UNSAFE");
        }
        fd = opened;
        dev = fst.st_dev;
        ino = fst.st_ino;
    }

    Anchor(const Anchor&) = delete;
    Anchor& operator=(const Anchor&) = delete;
    ~Anchor()
    {
        if (fd >= 0)
            ::close(fd);
    }
};

static std::vector<std::string> anchored_parts(const Anchor& anchor,
                                               const fs::path& path,
                                               const char* outside_code)
{
    std::string root = anchor.path.lexically_normal().string();
    while (root.size() > 1 && root.back() == '/')
        root.pop_back();
    std::string target = path.lexically_normal().string();
    while (target.size() > 1 && target.back() == '/')
        target.pop_back();
    if (root.empty() || target.size() <= root.size() ||
        target.compare(0, root.size(), root) != 0 ||
        target[root.size()] != '/')
        gd_fail(outside_code);
    std::string rel = target.substr(root.size() + 1);
    if (rel.empty())
        gd_fail(outside_code);
    std::vector<std::string> parts;
    size_t start = 0;
    while (start <= rel.size()) {
        size_t slash = rel.find('/', start);
        std::string part = slash == std::string::npos
                               ? rel.substr(start)
                               : rel.substr(start, slash - start);
        if (part.empty() || part == "." || part == "..")
            gd_fail(outside_code);
        parts.push_back(part);
        if (slash == std::string::npos)
            break;
        start = slash + 1;
    }
    if (parts.empty())
        gd_fail(outside_code);
    return parts;
}

static int open_dir_parts(const Anchor& anchor,
                          const std::vector<std::string>& parts, bool create,
                          mode_t mode, const char* unsafe_code,
                          const char* mkdir_code, const char* missing_code)
{
    int current = ::dup(anchor.fd);
    if (current < 0)
        gd_fail("ANCHOR_UNSAFE");
    for (const std::string& part : parts) {
        int next = ::openat(current, part.c_str(),
                            O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        if (next < 0 && errno == ENOENT) {
            if (!create) {
                ::close(current);
                gd_fail(missing_code);
            }
            int mk = ::mkdirat(current, part.c_str(), mode);
            if (mk == 0) {
                if (::fsync(current) != 0) {
                    ::close(current);
                    gd_fail("FSYNC_FAILED");
                }
            } else if (errno != EEXIST) {
                ::close(current);
                gd_fail(mkdir_code);
            }
            next = ::openat(current, part.c_str(),
                            O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        }
        if (next < 0) {
            int err = errno;
            ::close(current);
            if (err == ENOENT)
                gd_fail(missing_code);
            gd_fail(unsafe_code);
        }
        struct stat st {};
        if (::fstat(next, &st) != 0 || !S_ISDIR(st.st_mode) ||
            st.st_uid != ::geteuid()) {
            ::close(next);
            ::close(current);
            gd_fail(unsafe_code);
        }
        ::close(current);
        current = next;
    }
    return current;
}

static int open_anchored_dir(const Anchor& anchor, const fs::path& path,
                             bool create, mode_t mode, const char* unsafe_code,
                             const char* mkdir_code, const char* missing_code)
{
    return open_dir_parts(anchor, anchored_parts(anchor, path, "OUTSIDE_ANCHOR"),
                          create, mode, unsafe_code, mkdir_code, missing_code);
}

static int open_anchored_parent(const Anchor& anchor, const fs::path& path,
                                bool create_parent, mode_t mode,
                                const char* unsafe_code,
                                const char* mkdir_code,
                                const char* missing_code, std::string& leaf)
{
    std::vector<std::string> parts =
            anchored_parts(anchor, path, "OUTSIDE_ANCHOR");
    leaf = parts.back();
    parts.pop_back();
    return open_dir_parts(anchor, parts, create_parent, mode, unsafe_code,
                          mkdir_code, missing_code);
}

static bool anchored_file_exists(const Anchor& anchor, const fs::path& path,
                                 struct stat& out, const char* unsafe_code)
{
    std::vector<std::string> parts =
            anchored_parts(anchor, path, "OUTSIDE_ANCHOR");
    int current = ::dup(anchor.fd);
    if (current < 0)
        gd_fail("ANCHOR_UNSAFE");
    for (size_t i = 0; i + 1 < parts.size(); ++i) {
        int next = ::openat(current, parts[i].c_str(),
                            O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        ::close(current);
        if (next < 0) {
            int err = errno;
            if (err == ENOENT)
                return false;
            gd_fail(unsafe_code);
        }
        struct stat dst {};
        if (::fstat(next, &dst) != 0 || !S_ISDIR(dst.st_mode) ||
            dst.st_uid != ::geteuid()) {
            ::close(next);
            gd_fail(unsafe_code);
        }
        current = next;
    }
    int rc = ::fstatat(current, parts.back().c_str(), &out,
                       AT_SYMLINK_NOFOLLOW);
    int err = errno;
    ::close(current);
    if (rc != 0) {
        if (err == ENOENT)
            return false;
        gd_fail(unsafe_code);
    }
    return true;
}

static std::string read_anchored_file(const Anchor& anchor,
                                      const fs::path& path, size_t limit,
                                      const char* error_code)
{
    std::string leaf;
    int parent = open_anchored_parent(anchor, path, false, 0700, error_code,
                                      "TARGET_MKDIR_FAILED", error_code, leaf);
    int fd = ::openat(parent, leaf.c_str(),
                      O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    ::close(parent);
    if (fd < 0)
        gd_fail(error_code);
    struct stat fst {};
    if (::fstat(fd, &fst) != 0 || !S_ISREG(fst.st_mode) ||
        fst.st_uid != ::geteuid() || fst.st_size < 0 ||
        static_cast<size_t>(fst.st_size) > limit) {
        ::close(fd);
        gd_fail(error_code);
    }
    std::string out;
    out.resize(static_cast<size_t>(fst.st_size));
    size_t done = 0;
    while (done < out.size()) {
        ssize_t n = ::read(fd, out.data() + done, out.size() - done);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0) {
            ::close(fd);
            gd_fail(error_code);
        }
        done += static_cast<size_t>(n);
    }
    ::close(fd);
    return out;
}

static void fsync_dir_fd(int fd)
{
    if (::fsync(fd) != 0)
        gd_fail("FSYNC_FAILED");
}

static void write_all_fd(int fd, const char* data, size_t size)
{
    size_t done = 0;
    while (done < size) {
        ssize_t n = ::write(fd, data + done, size - done);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            gd_fail("WRITE_FAILED");
        done += static_cast<size_t>(n);
    }
}

static void ensure_dir_tree(const Anchor& anchor, const fs::path& path,
                            mode_t mode, const char* unsafe_code)
{
    if (!path.is_absolute())
        gd_fail("INVALID_ARGUMENT");
    if (path.lexically_normal() == anchor.path)
        return;
    int fd = open_anchored_dir(anchor, path, true, mode, unsafe_code,
                               "TARGET_MKDIR_FAILED", unsafe_code);
    ::close(fd);
}

static void write_atomic_file(const Anchor& anchor, const fs::path& path,
                              const std::string& data, mode_t mode)
{
    std::string leaf;
    int parent = open_anchored_parent(anchor, path, false, 0700,
                                      "TARGET_UNSAFE", "TARGET_MKDIR_FAILED",
                                      "TARGET_UNSAFE", leaf);
    std::string tmp_name = ".loa-stage-tmp-" + std::to_string(::getpid()) + "-" +
                           std::to_string(std::chrono::steady_clock::now()
                                              .time_since_epoch()
                                              .count());
    struct stat existing {};
    if (::fstatat(parent, leaf.c_str(), &existing,
                  AT_SYMLINK_NOFOLLOW) == 0 &&
        (S_ISLNK(existing.st_mode) || S_ISDIR(existing.st_mode))) {
        ::close(parent);
        gd_fail("TARGET_UNSAFE");
    }
    int fd = ::openat(parent, tmp_name.c_str(),
                      O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW,
                      mode);
    if (fd < 0) {
        ::close(parent);
        gd_fail("WRITE_FAILED");
    }
    bool created = true;
    try {
        if (::fchmod(fd, mode) != 0)
            gd_fail("WRITE_FAILED");
        write_all_fd(fd, data.data(), data.size());
        if (::fsync(fd) != 0)
            gd_fail("FSYNC_FAILED");
        if (::close(fd) != 0) {
            fd = -1;
            gd_fail("WRITE_FAILED");
        }
        fd = -1;
        if (::renameat(parent, tmp_name.c_str(), parent, leaf.c_str()) != 0)
            gd_fail("WRITE_FAILED");
        created = false;
        fsync_dir_fd(parent);
        ::close(parent);
    } catch (...) {
        if (fd >= 0)
            ::close(fd);
        if (created)
            ::unlinkat(parent, tmp_name.c_str(), 0);
        ::close(parent);
        throw;
    }
}

static bool is_within(const fs::path& child, const fs::path& parent)
{
    std::string c = child.lexically_normal().string();
    std::string p = parent.lexically_normal().string();
    if (!p.empty() && p.back() == '/')
        p.pop_back();
    if (c == p)
        return true;
    return c.size() > p.size() && c.compare(0, p.size(), p) == 0 &&
           c[p.size()] == '/';
}

static std::string random_hex()
{
    static const char* hex = "0123456789abcdef";
    unsigned char bytes[8] = {};
    int fd = ::open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        ssize_t n = ::read(fd, bytes, sizeof(bytes));
        (void)n;
        ::close(fd);
    }
    std::string out;
    for (unsigned char b : bytes) {
        out.push_back(hex[b >> 4]);
        out.push_back(hex[b & 0xf]);
    }
    return out;
}

static bool parse_json_text(const std::string& text, companion_game_data::Json& out)
{
    try {
        companion_game_data::JsonParser parser(text);
        out = parser.parse_document();
        return true;
    } catch (const companion_game_data::JsonParseError&) {
        return false;
    }
}

static std::string canonical_json(const companion_game_data::Json& value)
{
    std::string out;
    companion_game_data::emit_canonical_json(value, out);
    return out;
}

static std::string state_header_text(const GameManifest& manifest)
{
    companion_game_data::Json header;
    header.type = companion_game_data::Json::Type::Object;
    companion_game_data::Json schema;
    schema.type = companion_game_data::Json::Type::String;
    schema.text = "loa-game-data-stage-state/v1";
    header.object.emplace("schema", schema);
    companion_game_data::Json digest;
    digest.type = companion_game_data::Json::Type::String;
    digest.text = manifest.digest;
    header.object.emplace("manifest_sha256", digest);
    companion_game_data::Json build;
    build.type = companion_game_data::Json::Type::Int;
    build.integer = manifest.build;
    header.object.emplace("build", build);
    companion_game_data::Json locale;
    locale.type = companion_game_data::Json::Type::String;
    locale.text = manifest.locale;
    header.object.emplace("locale", locale);
    return canonical_json(header) + "\n";
}

static int open_stage_lock(const Anchor& anchor, const fs::path& state_path)
{
    ensure_dir_tree(anchor, state_path.parent_path(), 0700,
                    "INVALID_LOCK_PATH");
    std::string leaf;
    int parent = open_anchored_parent(anchor, state_path, false, 0700,
                                      "INVALID_LOCK_PATH", "TARGET_MKDIR_FAILED",
                                      "INVALID_LOCK_PATH", leaf);
    std::string lock_name = leaf + ".lock";
    struct stat st {};
    if (::fstatat(parent, lock_name.c_str(), &st, AT_SYMLINK_NOFOLLOW) == 0) {
        if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) ||
            st.st_uid != ::geteuid()) {
            ::close(parent);
            gd_fail("INVALID_LOCK_PATH");
        }
    } else if (errno != ENOENT) {
        ::close(parent);
        gd_fail("INVALID_LOCK_PATH");
    }
    int fd = ::openat(parent, lock_name.c_str(),
                      O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
    int open_err = errno;
    ::close(parent);
    if (fd < 0) {
        if (open_err == ELOOP || open_err == EISDIR || open_err == ENOTDIR)
            gd_fail("INVALID_LOCK_PATH");
        gd_fail("LOCK_OPEN_FAILED");
    }
    struct stat fst {};
    if (::fstat(fd, &fst) != 0 || !S_ISREG(fst.st_mode) ||
        fst.st_uid != ::geteuid()) {
        ::close(fd);
        gd_fail("INVALID_LOCK_PATH");
    }
    if (::flock(fd, LOCK_EX | LOCK_NB) != 0) {
        int err = errno;
        ::close(fd);
        if (err == EAGAIN || err == EACCES)
            gd_fail("STAGE_LOCKED");
        gd_fail("LOCK_FAILED");
    }
    return fd;
}

// Independent open file description: a dup would share the directory offset.
static std::vector<std::string> list_dir_names(int dir_fd, const char* error_code)
{
    int fd = ::openat(dir_fd, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0)
        gd_fail(error_code);
    DIR* dir = ::fdopendir(fd);
    if (dir == nullptr) {
        ::close(fd);
        gd_fail(error_code);
    }
    std::vector<std::string> names;
    int read_error = 0;
    for (;;) {
        errno = 0;
        struct dirent* entry = ::readdir(dir);
        if (entry == nullptr) {
            read_error = errno;
            break;
        }
        std::string name = entry->d_name;
        if (name != "." && name != "..")
            names.push_back(std::move(name));
    }
    ::closedir(dir);
    if (read_error != 0)
        gd_fail(error_code);
    return names;
}

static void cleanup_stale_temps_at(int dir_fd, bool& removed)
{
    for (const std::string& name : list_dir_names(dir_fd, "SCAN_FAILED")) {
        struct stat st {};
        if (::fstatat(dir_fd, name.c_str(), &st,
                      AT_SYMLINK_NOFOLLOW) != 0) {
            if (errno == ENOENT)
                continue;
            gd_fail("SCAN_FAILED");
        }
        if (S_ISLNK(st.st_mode))
            gd_fail("SYMLINK_REJECTED");
        if (S_ISDIR(st.st_mode)) {
            int child = ::openat(dir_fd, name.c_str(),
                                 O_RDONLY | O_DIRECTORY | O_CLOEXEC |
                                         O_NOFOLLOW);
            if (child < 0)
                gd_fail("SCAN_FAILED");
            try {
                cleanup_stale_temps_at(child, removed);
            } catch (...) {
                ::close(child);
                throw;
            }
            ::close(child);
        } else if (S_ISREG(st.st_mode) &&
                   name.rfind(".loa-stage-tmp-", 0) == 0) {
            if (::unlinkat(dir_fd, name.c_str(), 0) != 0 && errno != ENOENT)
                gd_fail("CLEANUP_FAILED");
            removed = true;
        }
    }
}

static void cleanup_stale_temps(const Anchor& anchor, const fs::path& target)
{
    int fd = open_anchored_dir(anchor, target, false, 0755, "TARGET_UNSAFE",
                               "TARGET_MKDIR_FAILED", "TARGET_UNSAFE");
    bool removed = false;
    try {
        cleanup_stale_temps_at(fd, removed);
    } catch (...) {
        ::close(fd);
        throw;
    }
    if (removed)
        fsync_dir_fd(fd);
    ::close(fd);
}

static void invalidate_marker(const Anchor& anchor, const fs::path& target)
{
    int parent = open_anchored_dir(anchor, target, false, 0755, "TARGET_UNSAFE",
                                   "TARGET_MKDIR_FAILED", "TARGET_UNSAFE");
    const std::string marker = STAGED_MARKER;
    struct stat st {};
    if (::fstatat(parent, marker.c_str(), &st, AT_SYMLINK_NOFOLLOW) != 0) {
        int err = errno;
        ::close(parent);
        if (err == ENOENT)
            return;
        gd_fail("TARGET_UNSAFE");
    }
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode)) {
        ::close(parent);
        gd_fail("INVALID_MARKER_PATH");
    }
    if (::unlinkat(parent, marker.c_str(), 0) != 0) {
        ::close(parent);
        gd_fail("CLEANUP_FAILED");
    }
    try {
        fsync_dir_fd(parent);
    } catch (...) {
        ::close(parent);
        throw;
    }
    ::close(parent);
}

static void verify_regular_fd(int fd, const ManifestEntry& entry,
                              const std::string& placeholder_sha)
{
    struct stat st {};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode))
        gd_fail("GAME_DATA_UNSAFE");
    companion_game_data::Sha256 hasher;
    std::vector<uint8_t> header;
    header.reserve(48);
    char buffer[1024 * 1024];
    uint64_t total = 0;
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0)
            gd_fail("READ_FAILED");
        if (n == 0)
            break;
        hasher.update(reinterpret_cast<const uint8_t*>(buffer),
                      static_cast<size_t>(n));
        if (header.size() < 48) {
            size_t take = std::min(static_cast<size_t>(48) - header.size(),
                                   static_cast<size_t>(n));
            header.insert(header.end(), reinterpret_cast<uint8_t*>(buffer),
                          reinterpret_cast<uint8_t*>(buffer) + take);
        }
        total += static_cast<uint64_t>(n);
    }
    if (total != entry.size || hasher.final_hex() != entry.sha256)
        gd_fail("GAME_DATA_HASH_MISMATCH");
    companion_game_data::validate_data_format(entry.path, header, total);
    std::string root_name = entry.path.substr(0, entry.path.find('/'));
    if ((root_name == "maps" || root_name == "mmaps" || root_name == "vmaps") &&
        entry.sha256 == placeholder_sha)
        gd_fail("GAME_DATA_PLACEHOLDER");
}

static std::set<std::string> load_or_init_state(const Anchor& anchor,
                                                const fs::path& state_path,
                                                const GameManifest& manifest)
{
    std::set<std::string> existing;
    bool reset = true;
    struct stat st {};
    bool exists = anchored_file_exists(anchor, state_path, st, "INVALID_STATE_PATH");
    if (exists) {
        if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
            gd_fail("INVALID_STATE_PATH");
        std::string raw = read_anchored_file(anchor, state_path, 64 * 1024 * 1024,
                                             "INVALID_STATE_PATH");
        std::istringstream stream(raw);
        std::string line;
        if (std::getline(stream, line)) {
            companion_game_data::Json header;
            if (!line.empty() && line.back() == '\r')
                line.pop_back();
            if (parse_json_text(line, header) &&
                canonical_json(header) == state_header_text(manifest).substr(
                                              0, state_header_text(manifest).size() - 1)) {
                reset = false;
                std::map<std::string, const ManifestEntry*> entries;
                for (const auto& entry : manifest.files)
                    entries[entry.path] = &entry;
                bool saw_bad = false;
                while (std::getline(stream, line)) {
                    if (line.empty())
                        continue;
                    companion_game_data::Json record;
                    if (!parse_json_text(line, record) ||
                        !companion_game_data::has_exact_keys(
                            record, {"path", "size", "sha256"})) {
                        saw_bad = true;
                        break;
                    }
                    const auto& path = companion_game_data::json_member(
                        record, "path", "INVALID_STATE_PATH");
                    const auto& size = companion_game_data::json_member(
                        record, "size", "INVALID_STATE_PATH");
                    const auto& sha = companion_game_data::json_member(
                        record, "sha256", "INVALID_STATE_PATH");
                    if (path.type != companion_game_data::Json::Type::String ||
                        size.type != companion_game_data::Json::Type::Int ||
                        sha.type != companion_game_data::Json::Type::String) {
                        saw_bad = true;
                        break;
                    }
                    auto it = entries.find(path.text);
                    if (it != entries.end() &&
                        static_cast<int64_t>(it->second->size) == size.integer &&
                        it->second->sha256 == sha.text)
                        existing.insert(path.text);
                }
                if (saw_bad) {
                    existing.clear();
                    reset = true;
                }
            }
        }
    }
    if (reset) {
        write_atomic_file(anchor, state_path, state_header_text(manifest), 0600);
        existing.clear();
    }
    return existing;
}

static void append_state(const Anchor& anchor, const fs::path& state_path,
                         const ManifestEntry& entry)
{
    companion_game_data::Json record;
    record.type = companion_game_data::Json::Type::Object;
    companion_game_data::Json path;
    path.type = companion_game_data::Json::Type::String;
    path.text = entry.path;
    record.object.emplace("path", path);
    companion_game_data::Json size;
    size.type = companion_game_data::Json::Type::Int;
    size.integer = static_cast<int64_t>(entry.size);
    record.object.emplace("size", size);
    companion_game_data::Json sha;
    sha.type = companion_game_data::Json::Type::String;
    sha.text = entry.sha256;
    record.object.emplace("sha256", sha);
    std::string data = canonical_json(record) + "\n";
    std::string leaf;
    int parent = open_anchored_parent(anchor, state_path, false, 0700,
                                      "INVALID_STATE_PATH", "TARGET_MKDIR_FAILED",
                                      "INVALID_STATE_PATH", leaf);
    int fd = ::openat(parent, leaf.c_str(),
                      O_WRONLY | O_APPEND | O_CREAT | O_CLOEXEC | O_NOFOLLOW,
                      0600);
    int open_err = errno;
    ::close(parent);
    if (fd < 0) {
        if (open_err == ELOOP || open_err == EISDIR || open_err == ENOTDIR)
            gd_fail("INVALID_STATE_PATH");
        gd_fail("STATE_OPEN_FAILED");
    }
    struct stat st {};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) ||
        st.st_uid != ::geteuid()) {
        ::close(fd);
        gd_fail("INVALID_STATE_PATH");
    }
    try {
        write_all_fd(fd, data.data(), data.size());
        if (::fsync(fd) != 0)
            gd_fail("FSYNC_FAILED");
    } catch (...) {
        ::close(fd);
        throw;
    }
    ::close(fd);
}

static bool target_file_valid(const Anchor& anchor, const fs::path& target,
                              const ManifestEntry& entry,
                              const std::string& placeholder_sha)
{
    struct stat root_st {};
    if (!anchored_file_exists(anchor, target, root_st, "TARGET_UNSAFE"))
        return false;
    if (S_ISLNK(root_st.st_mode) || !S_ISDIR(root_st.st_mode))
        gd_fail("TARGET_UNSAFE");
    int current = open_anchored_dir(anchor, target, false, 0755, "TARGET_UNSAFE",
                                    "TARGET_MKDIR_FAILED", "TARGET_UNSAFE");
    size_t start = 0;
    for (;;) {
        size_t slash = entry.path.find('/', start);
        std::string part = slash == std::string::npos
                               ? entry.path.substr(start)
                               : entry.path.substr(start, slash - start);
        struct stat st {};
        if (::fstatat(current, part.c_str(), &st, AT_SYMLINK_NOFOLLOW) != 0) {
            int err = errno;
            ::close(current);
            if (err == ENOENT)
                return false;
            gd_fail("TARGET_UNSAFE");
        }
        bool last = slash == std::string::npos;
        if (S_ISLNK(st.st_mode)) {
            ::close(current);
            gd_fail("SYMLINK_REJECTED");
        }
        if (!last) {
            if (!S_ISDIR(st.st_mode)) {
                ::close(current);
                gd_fail("NOT_DIRECTORY_COMPONENT");
            }
            int next = ::openat(current, part.c_str(),
                                O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
            ::close(current);
            if (next < 0)
                gd_fail("TARGET_UNSAFE");
            current = next;
            start = slash + 1;
            continue;
        }
        if (S_ISDIR(st.st_mode)) {
            ::close(current);
            gd_fail("TARGET_IS_DIRECTORY");
        }
        if (!S_ISREG(st.st_mode)) {
            ::close(current);
            gd_fail("TARGET_NOT_REGULAR");
        }
        int fd = ::openat(current, part.c_str(),
                          O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
        ::close(current);
        if (fd < 0)
            return false;
        try {
            verify_regular_fd(fd, entry, placeholder_sha);
        } catch (const Error&) {
            ::close(fd);
            return false;
        }
        ::close(fd);
        return true;
    }
}

static int prepare_target_parent(const Anchor& anchor, const fs::path& target,
                                 const std::string& rel,
                                 std::string& dest_name)
{
    int current = open_anchored_dir(anchor, target, false, 0755, "TARGET_UNSAFE",
                                    "TARGET_MKDIR_FAILED", "TARGET_UNSAFE");
    size_t start = 0;
    for (;;) {
        size_t slash = rel.find('/', start);
        if (slash == std::string::npos) {
            dest_name = rel.substr(start);
            if (dest_name.empty() || dest_name == "." || dest_name == "..") {
                ::close(current);
                gd_fail("TARGET_UNSAFE");
            }
            return current;
        }
        std::string part = rel.substr(start, slash - start);
        if (part.empty() || part == "." || part == "..") {
            ::close(current);
            gd_fail("TARGET_UNSAFE");
        }
        struct stat st {};
        if (::fstatat(current, part.c_str(), &st, AT_SYMLINK_NOFOLLOW) != 0) {
            if (errno != ENOENT) {
                ::close(current);
                gd_fail("TARGET_UNSAFE");
            }
            if (::mkdirat(current, part.c_str(), 0755) != 0) {
                if (errno != EEXIST) {
                    ::close(current);
                    gd_fail("TARGET_MKDIR_FAILED");
                }
            } else if (::fsync(current) != 0) {
                ::close(current);
                gd_fail("FSYNC_FAILED");
            }
            if (::fstatat(current, part.c_str(), &st, AT_SYMLINK_NOFOLLOW) != 0) {
                ::close(current);
                gd_fail("TARGET_UNSAFE");
            }
        }
        if (S_ISLNK(st.st_mode)) {
            ::close(current);
            gd_fail("SYMLINK_REJECTED");
        }
        if (!S_ISDIR(st.st_mode)) {
            ::close(current);
            gd_fail("NOT_DIRECTORY_COMPONENT");
        }
        int next = ::openat(current, part.c_str(),
                            O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        ::close(current);
        if (next < 0)
            gd_fail("TARGET_UNSAFE");
        current = next;
        start = slash + 1;
    }
}

// Opens one manifest entry below root_fd without following any symlink.
// Only a missing or replaced entry is a verdict about the data. Every other
// error (permissions, descriptors, I/O) leaves its state unknown.
static const char* entry_error_code(int err)
{
    if (err == ENOENT)
        return "GAME_DATA_MISSING";
    return err == ENOTDIR || err == ELOOP ? "GAME_DATA_UNSAFE" : "READ_FAILED";
}

static int open_game_file_at(int root_fd, const std::string& rel,
                             const char* open_failed_code)
{
    int current = ::dup(root_fd);
    if (current < 0)
        gd_fail("READ_FAILED");
    size_t start = 0;
    for (;;) {
        size_t slash = rel.find('/', start);
        bool last = slash == std::string::npos;
        std::string part = last ? rel.substr(start)
                                : rel.substr(start, slash - start);
        struct stat st {};
        if (::fstatat(current, part.c_str(), &st, AT_SYMLINK_NOFOLLOW) != 0) {
            int err = errno;
            ::close(current);
            gd_fail(entry_error_code(err));
        }
        if (last ? !S_ISREG(st.st_mode) : !S_ISDIR(st.st_mode)) {
            ::close(current);
            gd_fail("GAME_DATA_UNSAFE");
        }
        int next = ::openat(current, part.c_str(),
                            O_RDONLY | O_CLOEXEC | O_NOFOLLOW |
                                    (last ? O_NONBLOCK : O_DIRECTORY));
        int err = errno;
        ::close(current);
        if (next < 0) {
            if (!last)
                gd_fail(entry_error_code(err));
            gd_fail(err == ENOENT ? "GAME_DATA_MISSING" : open_failed_code);
        }
        if (last)
            return next;
        current = next;
        start = slash + 1;
    }
}

static int open_source_file(const Anchor& anchor, const fs::path& source,
                            const std::string& rel)
{
    ScopedFd root(open_anchored_dir(anchor, source, false, 0755,
                                    "GAME_DATA_UNSAFE", "TARGET_MKDIR_FAILED",
                                    "GAME_DATA_MISSING"));
    return open_game_file_at(root.get(), rel, "SOURCE_CHANGED");
}

static GameManifest parse_manifest_text(const std::string& raw,
                                        const std::string& expected_sha256)
{
    companion_game_data::Json root;
    if (!parse_json_text(raw, root))
        gd_fail("GAME_DATA_MANIFEST_INVALID");
    GameManifest manifest;
    companion_game_data::validate_manifest_root(root, manifest);
    if (!expected_sha256.empty() && manifest.digest != expected_sha256)
        gd_fail("MANIFEST_DIGEST_MISMATCH");
    return manifest;
}

// The digest covers the exact bytes parsed, so a path swap cannot substitute them.
static GameManifest load_anchored_manifest(const Anchor& anchor,
                                           const fs::path& path,
                                           const std::string& expected_sha256)
{
    return parse_manifest_text(
            read_anchored_file(anchor, path, MAX_MANIFEST_BYTES,
                               "GAME_DATA_MANIFEST_INVALID"),
            expected_sha256);
}

static void scan_extra_at(int dir_fd, const std::string& prefix,
                          const std::set<std::string>& expected)
{
    for (const std::string& name : list_dir_names(dir_fd, "READ_FAILED")) {
        std::string rel = prefix + "/" + name;
        struct stat st {};
        if (::fstatat(dir_fd, name.c_str(), &st, AT_SYMLINK_NOFOLLOW) != 0)
            gd_fail(entry_error_code(errno));
        if (S_ISDIR(st.st_mode)) {
            ScopedFd child(::openat(dir_fd, name.c_str(),
                                    O_RDONLY | O_DIRECTORY | O_CLOEXEC |
                                            O_NOFOLLOW));
            if (child.get() < 0)
                gd_fail(entry_error_code(errno));
            scan_extra_at(child.get(), rel, expected);
        } else if (S_ISREG(st.st_mode)) {
            if (!expected.count(rel))
                gd_fail("GAME_DATA_EXTRA_FILE");
        } else {
            gd_fail("GAME_DATA_UNSAFE");
        }
    }
}

// Descriptor-relative equivalent of companion_game_data::verify_game_data_dir.
static void verify_anchored_tree(const Anchor& anchor,
                                 const GameManifest& manifest,
                                 const fs::path& data_dir, bool require_marker,
                                 bool require_terrain_coverage,
                                 Progress& progress, const char* pass)
{
    ScopedFd root(open_anchored_dir(anchor, data_dir, false, 0755,
                                    "GAME_DATA_UNSAFE", "TARGET_MKDIR_FAILED",
                                    "GAME_DATA_MISSING"));
    struct stat marker_st {};
    bool marker_exists = ::fstatat(root.get(), STAGED_MARKER, &marker_st,
                                   AT_SYMLINK_NOFOLLOW) == 0;
    if (marker_exists || require_marker) {
        companion_game_data::Json marker;
        if (!parse_json_text(read_anchored_file(anchor, data_dir / STAGED_MARKER,
                                                4096, "GAME_DATA_MARKER_INVALID"),
                             marker))
            gd_fail("GAME_DATA_MARKER_INVALID");
        companion_game_data::validate_staged_marker(marker, manifest);
    }
    for (const std::string& name : companion_game_data::required_roots())
        ::close(open_anchored_dir(anchor, data_dir / name, false, 0755,
                                  "GAME_DATA_UNSAFE", "TARGET_MKDIR_FAILED",
                                  "GAME_DATA_MISSING"));
    const std::string placeholder = companion_game_data::placeholder_sha256();
    std::set<std::string> expected;
    progress.start(pass, manifest.files.size(), manifest_bytes(manifest));
    for (const ManifestEntry& entry : manifest.files) {
        ScopedFd file(open_game_file_at(root.get(), entry.path, "READ_FAILED"));
        verify_regular_fd(file.get(), entry, placeholder);
        expected.insert(entry.path);
        progress.add(entry);
    }
    for (const std::string& name : companion_game_data::required_roots()) {
        ScopedFd child(open_anchored_dir(anchor, data_dir / name, false, 0755,
                                         "GAME_DATA_UNSAFE",
                                         "TARGET_MKDIR_FAILED",
                                         "GAME_DATA_MISSING"));
        scan_extra_at(child.get(), name, expected);
    }
    if (companion_game_data::terrain_sidecar_listed(manifest,
                                                    require_terrain_coverage)) {
        companion_game_data::Json sidecar;
        if (!parse_json_text(
                    read_anchored_file(
                            anchor,
                            data_dir / companion_game_data::terrain_sidecar_path(),
                            MAX_MANIFEST_BYTES, "TERRAIN_SIDECAR_MISMATCH"),
                    sidecar))
            gd_fail("TERRAIN_SIDECAR_MISMATCH");
        companion_game_data::validate_terrain_sidecar(sidecar, manifest);
    }
}

static void copy_verified_atomic(const Anchor& anchor, const fs::path& source,
                                 const fs::path& target,
                                 const ManifestEntry& entry)
{
    int src_fd = open_source_file(anchor, source, entry.path);
    struct stat sst {};
    if (::fstat(src_fd, &sst) != 0 || !S_ISREG(sst.st_mode) ||
        static_cast<uint64_t>(sst.st_size) != entry.size) {
        ::close(src_fd);
        gd_fail("SOURCE_CHANGED");
    }
    std::string dest_name;
    int parent = prepare_target_parent(anchor, target, entry.path, dest_name);
    struct stat dst_st {};
    if (::fstatat(parent, dest_name.c_str(), &dst_st,
                  AT_SYMLINK_NOFOLLOW) == 0) {
        if (S_ISLNK(dst_st.st_mode)) {
            ::close(parent);
            ::close(src_fd);
            gd_fail("SYMLINK_REJECTED");
        }
        if (S_ISDIR(dst_st.st_mode)) {
            ::close(parent);
            ::close(src_fd);
            gd_fail("TARGET_IS_DIRECTORY");
        }
        if (!S_ISREG(dst_st.st_mode)) {
            ::close(parent);
            ::close(src_fd);
            gd_fail("TARGET_NOT_REGULAR");
        }
    }
    std::string tmp_name = ".loa-stage-tmp-" + random_hex();
    int dst_fd = ::openat(parent, tmp_name.c_str(),
                          O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW,
                          0600);
    if (dst_fd < 0) {
        ::close(parent);
        ::close(src_fd);
        gd_fail("TARGET_WRITE_FAILED");
    }
    bool created = true;
    try {
        companion_game_data::Sha256 hasher;
        uint64_t total = 0;
        char buffer[1024 * 1024];
        for (;;) {
            ssize_t n = ::read(src_fd, buffer, sizeof(buffer));
            if (n < 0 && errno == EINTR)
                continue;
            if (n < 0) {
                ::close(src_fd);
                src_fd = -1;
                gd_fail("READ_FAILED");
            }
            if (n == 0)
                break;
            hasher.update(reinterpret_cast<const uint8_t*>(buffer),
                          static_cast<size_t>(n));
            write_all_fd(dst_fd, buffer, static_cast<size_t>(n));
            total += static_cast<uint64_t>(n);
#ifdef LOA_COMPANION_DATA_TEST_HOOK
            if (const char* hook = ::getenv("LOA_COMPANION_DATA_TEST_HOOK_FILE");
                hook != nullptr && hook[0] != '\0') {
                int hfd = ::open(hook, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
                if (hfd >= 0) {
                    std::string pid_text = std::to_string(static_cast<long long>(::getpid()));
                    ssize_t wrote = ::write(hfd, pid_text.data(), pid_text.size());
                    (void)wrote;
                    (void)::fsync(hfd);
                    ::close(hfd);
                    for (;;)
                        ::pause();
                }
            }
#endif
        }
        ::close(src_fd);
        src_fd = -1;
        if (::fsync(dst_fd) != 0)
            gd_fail("FSYNC_FAILED");
        if (::fchmod(dst_fd, 0644) != 0)
            gd_fail("TARGET_WRITE_FAILED");
        if (::close(dst_fd) != 0) {
            dst_fd = -1;
            gd_fail("TARGET_WRITE_FAILED");
        }
        dst_fd = -1;
        if (total != entry.size || hasher.final_hex() != entry.sha256)
            gd_fail("SOURCE_CHANGED_DURING_COPY");
        if (::renameat(parent, tmp_name.c_str(), parent, dest_name.c_str()) != 0)
            gd_fail("TARGET_WRITE_FAILED");
        created = false;
        fsync_dir_fd(parent);
    } catch (...) {
        if (src_fd >= 0)
            ::close(src_fd);
        if (dst_fd >= 0)
            ::close(dst_fd);
        if (created)
            ::unlinkat(parent, tmp_name.c_str(), 0);
        ::close(parent);
        throw;
    }
    ::close(parent);
}

static uint64_t available_bytes(const fs::path& path)
{
#ifdef LOA_COMPANION_DATA_TEST_HOOK
    if (const char* override_value =
                ::getenv("LOA_COMPANION_DATA_TEST_AVAILABLE_BYTES");
        override_value != nullptr && override_value[0] != '\0') {
        char* end = nullptr;
        errno = 0;
        unsigned long long parsed = ::strtoull(override_value, &end, 10);
        if (errno == 0 && end != override_value && *end == '\0')
            return static_cast<uint64_t>(parsed);
    }
#endif
    fs::path probe = path;
    while (!probe.empty()) {
        struct statvfs vfs {};
        if (::statvfs(probe.c_str(), &vfs) == 0)
            return static_cast<uint64_t>(vfs.f_bavail) *
                   static_cast<uint64_t>(vfs.f_frsize);
        probe = probe.parent_path();
    }
    return UINT64_MAX;
}

// Removes one entry below dir_fd without following symlinks. Callers pass only
// helper-reserved names while holding the stage lock.
static void remove_tree_at(int dir_fd, const std::string& name)
{
    struct stat st {};
    if (::fstatat(dir_fd, name.c_str(), &st, AT_SYMLINK_NOFOLLOW) != 0) {
        if (errno == ENOENT)
            return;
        gd_fail("CLEANUP_FAILED");
    }
    if (!S_ISDIR(st.st_mode)) {
        if (::unlinkat(dir_fd, name.c_str(), 0) != 0 && errno != ENOENT)
            gd_fail("CLEANUP_FAILED");
        return;
    }
    {
        ScopedFd child(::openat(dir_fd, name.c_str(),
                                O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW));
        if (child.get() < 0)
            gd_fail("CLEANUP_FAILED");
        for (const std::string& entry :
             list_dir_names(child.get(), "CLEANUP_FAILED"))
            remove_tree_at(child.get(), entry);
    }
    if (::unlinkat(dir_fd, name.c_str(), AT_REMOVEDIR) != 0 && errno != ENOENT)
        gd_fail("CLEANUP_FAILED");
}

// Drops everything a manifest does not list, so an abandoned staging of another
// data set can never surface as an extra file or block a retry.
static void prune_unlisted_at(int dir_fd, const std::string& prefix,
                              const std::set<std::string>& files,
                              const std::set<std::string>& dirs)
{
    for (const std::string& name : list_dir_names(dir_fd, "SCAN_FAILED")) {
        std::string rel = prefix.empty() ? name : prefix + "/" + name;
        struct stat st {};
        if (::fstatat(dir_fd, name.c_str(), &st, AT_SYMLINK_NOFOLLOW) != 0)
            gd_fail("SCAN_FAILED");
        if (S_ISDIR(st.st_mode) && dirs.count(rel)) {
            ScopedFd child(::openat(dir_fd, name.c_str(),
                                    O_RDONLY | O_DIRECTORY | O_CLOEXEC |
                                            O_NOFOLLOW));
            if (child.get() < 0)
                gd_fail("SCAN_FAILED");
            prune_unlisted_at(child.get(), rel, files, dirs);
        } else if (!S_ISREG(st.st_mode) || !files.count(rel)) {
            remove_tree_at(dir_fd, name);
        }
    }
}

static const char* const PREFLIGHT_SCRATCH = ".companion-staging-preflight";

// The published directory and its two helper-owned siblings, all direct children
// of the pinned anchor. Sibling names are derived here and never accepted from
// the caller, so no argument can aim a deletion at published or source data.
struct LiveNames {
    std::string live;
    std::string staging;
    std::string previous;
};

static LiveNames live_names(const Anchor& anchor, const fs::path& live)
{
    std::vector<std::string> parts =
            anchored_parts(anchor, live, "OUTSIDE_ANCHOR");
    if (parts.size() != 1 || parts[0][0] == '.')
        gd_fail("LIVE_PATH_UNSAFE");
    return LiveNames{parts[0], parts[0] + ".next", parts[0] + ".previous"};
}

// Every file the transaction touches must lie outside every directory it moves
// or deletes, and the files must be distinct from one another.
static LiveNames publication_names(const Anchor& anchor, const Options& opt)
{
    LiveNames names = live_names(anchor, opt.live);
    std::vector<fs::path> files = {opt.state, fs::path(opt.state.string() + ".lock"),
                                   opt.live_manifest, opt.pending};
    if (!opt.manifest.empty())
        files.push_back(opt.manifest);
    for (size_t i = 0; i < files.size(); ++i) {
        anchored_parts(anchor, files[i], "OUTSIDE_ANCHOR");
        for (const std::string& dir : {names.live, names.staging, names.previous,
                                       std::string(PREFLIGHT_SCRATCH)}) {
            if (is_within(files[i], anchor.path / dir))
                gd_fail("STATE_INSIDE_TREE");
        }
        for (size_t j = 0; j < i; ++j) {
            if (is_within(files[i], files[j]) || is_within(files[j], files[i]))
                gd_fail("OVERLAPPING_PATHS");
        }
    }
    return names;
}

// Returns whether the entry exists, rejecting anything but an owned directory.
static bool owned_dir_exists(const Anchor& anchor, const std::string& name)
{
    struct stat st {};
    if (::fstatat(anchor.fd, name.c_str(), &st, AT_SYMLINK_NOFOLLOW) != 0) {
        if (errno == ENOENT)
            return false;
        gd_fail("TARGET_UNSAFE");
    }
    if (!S_ISDIR(st.st_mode) || st.st_uid != ::geteuid())
        gd_fail("TARGET_UNSAFE");
    return true;
}

static bool dir_is_empty(const Anchor& anchor, const std::string& name)
{
    ScopedFd fd(open_dir_parts(anchor, {name}, false, 0755, "TARGET_UNSAFE",
                               "TARGET_MKDIR_FAILED", "TARGET_UNSAFE"));
    return list_dir_names(fd.get(), "SCAN_FAILED").empty();
}

static bool owned_file_exists(const Anchor& anchor, const fs::path& path,
                              const char* unsafe_code)
{
    struct stat st {};
    if (!anchored_file_exists(anchor, path, st, unsafe_code))
        return false;
    if (!S_ISREG(st.st_mode) || st.st_uid != ::geteuid())
        gd_fail(unsafe_code);
    return true;
}

// Digest a directory claims to hold, or empty when it is not a finished set.
static std::string marker_digest(const Anchor& anchor, const std::string& dir)
{
    try {
        companion_game_data::Json marker;
        if (!parse_json_text(read_anchored_file(anchor,
                                                anchor.path / dir / STAGED_MARKER,
                                                4096, "GAME_DATA_MARKER_INVALID"),
                             marker))
            return "";
        const auto& schema = companion_game_data::json_member(
                marker, "schema", "GAME_DATA_MARKER_INVALID");
        const auto& sha = companion_game_data::json_member(
                marker, "manifest_sha256", "GAME_DATA_MARKER_INVALID");
        if (schema.text != "loa-game-data-staged/v1" ||
            !companion_game_data::valid_sha256(sha.text))
            return "";
        return sha.text;
    } catch (const Error&) {
        return "";
    }
}

static std::string manifest_digest(const Anchor& anchor, const fs::path& path)
{
    if (!owned_file_exists(anchor, path, "GAME_DATA_MANIFEST_INVALID"))
        return "";
    try {
        return load_anchored_manifest(anchor, path, "").digest;
    } catch (const Error&) {
        return "";
    }
}

static void move_owned_dir(const Anchor& anchor, const std::string& from,
                           const std::string& to)
{
    if (::renameat(anchor.fd, from.c_str(), anchor.fd, to.c_str()) != 0)
        gd_fail("PUBLISH_RENAME_FAILED");
    fsync_dir_fd(anchor.fd);
}

static void rename_anchored_file(const Anchor& anchor, const fs::path& from,
                                 const fs::path& to)
{
    std::string from_leaf;
    std::string to_leaf;
    ScopedFd from_dir(open_anchored_parent(anchor, from, false, 0700,
                                           "TARGET_UNSAFE", "TARGET_MKDIR_FAILED",
                                           "TARGET_UNSAFE", from_leaf));
    ScopedFd to_dir(open_anchored_parent(anchor, to, false, 0700, "TARGET_UNSAFE",
                                         "TARGET_MKDIR_FAILED", "TARGET_UNSAFE",
                                         to_leaf));
    if (::renameat(from_dir.get(), from_leaf.c_str(), to_dir.get(),
                   to_leaf.c_str()) != 0)
        gd_fail("PUBLISH_RENAME_FAILED");
    fsync_dir_fd(to_dir.get());
    fsync_dir_fd(from_dir.get());
}

static void unlink_anchored_file(const Anchor& anchor, const fs::path& path)
{
    std::string leaf;
    ScopedFd dir(open_anchored_parent(anchor, path, false, 0700, "TARGET_UNSAFE",
                                      "TARGET_MKDIR_FAILED", "TARGET_UNSAFE",
                                      leaf));
    if (::unlinkat(dir.get(), leaf.c_str(), 0) != 0 && errno != ENOENT)
        gd_fail("CLEANUP_FAILED");
    fsync_dir_fd(dir.get());
}

// Its marker goes first so a half-deleted set can never look complete.
static void remove_owned_dir(const Anchor& anchor, const std::string& name)
{
    if (!owned_dir_exists(anchor, name))
        return;
    invalidate_marker(anchor, anchor.path / name);
    remove_tree_at(anchor.fd, name);
    fsync_dir_fd(anchor.fd);
}

// Resolves an interrupted publication from durable state alone. A pending
// manifest marks a transaction in flight:
//   live missing/empty, previous present -> restore previous   (roll back)
//   live holds the pending set           -> commit its manifest (roll forward)
//   live still matches its manifest      -> drop leftovers
// The app recreates an empty live directory at launch, hence "missing/empty".
// Must be called with the stage lock held.
static const char* recover_locked(const Anchor& anchor, const LiveNames& names,
                                  const Options& opt)
{
    bool has_pending = owned_file_exists(anchor, opt.pending, "TARGET_UNSAFE");
    bool has_previous = owned_dir_exists(anchor, names.previous);
    if (!has_pending && !has_previous)
        return "clean";
    bool has_live = owned_dir_exists(anchor, names.live);
    bool live_empty = !has_live || dir_is_empty(anchor, names.live);
    if (live_empty) {
        if (has_previous) {
            if (has_live && ::unlinkat(anchor.fd, names.live.c_str(),
                                       AT_REMOVEDIR) != 0)
                gd_fail("PUBLISH_RENAME_FAILED");
            move_owned_dir(anchor, names.previous, names.live);
        }
        if (has_pending)
            unlink_anchored_file(anchor, opt.pending);
        return "rolled_back";
    }
    std::string live = marker_digest(anchor, names.live);
    if (!live.empty() && has_pending &&
        live == manifest_digest(anchor, opt.pending)) {
        rename_anchored_file(anchor, opt.pending, opt.live_manifest);
        remove_owned_dir(anchor, names.previous);
        return "rolled_forward";
    }
    if (!live.empty() && live == manifest_digest(anchor, opt.live_manifest)) {
        if (has_pending)
            unlink_anchored_file(anchor, opt.pending);
        remove_owned_dir(anchor, names.previous);
        return "cleaned";
    }
    if (has_previous)
        gd_fail("PUBLISH_STATE_AMBIGUOUS");
    // An unfinished in-place staging from an older build: readiness stays blocked
    // by the pending manifest until a new set is published over it.
    return "unresolved";
}

static void verify_command(const Options& opt)
{
    Anchor anchor(opt.anchor);
    GameManifest manifest = load_anchored_manifest(
            anchor, opt.manifest, opt.expected_manifest_sha256);
    Progress progress(opt.progress);
    verify_anchored_tree(anchor, manifest, opt.data_dir, opt.require_marker,
                         opt.require_terrain_coverage, progress, "verify");
    std::cout << "COMPANION_DATA_VERIFY_OK files=" << manifest.files.size()
              << std::endl;
}

static void probe_dir_write_rename(int dir_fd)
{
    std::string first = ".loa-stage-tmp-preflight-" + random_hex();
    std::string second = first + "-renamed";
    ScopedFd fd(::openat(dir_fd, first.c_str(),
                         O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW,
                         0600));
    if (fd.get() < 0)
        gd_fail("PREFLIGHT_FAILED");
    const char data[] = "preflight\n";
    ssize_t wrote = ::write(fd.get(), data, sizeof(data) - 1);
    bool ok = wrote == static_cast<ssize_t>(sizeof(data) - 1) &&
              ::fsync(fd.get()) == 0 &&
              ::renameat(dir_fd, first.c_str(), dir_fd, second.c_str()) == 0 &&
              ::fsync(dir_fd) == 0;
    ::unlinkat(dir_fd, first.c_str(), 0);
    bool removed = ::unlinkat(dir_fd, second.c_str(), 0) == 0;
    if (!ok || !removed || ::fsync(dir_fd) != 0)
        gd_fail("PREFLIGHT_FAILED");
}

// Exercises the real lock, state, manifest and live paths through the same code
// as staging and publication, before any long-running work. It never writes to
// the published directory.
static void preflight_command(const Options& opt)
{
    Anchor anchor(opt.anchor);
    LiveNames names = publication_names(anchor, opt);
    ScopedFd lock(open_stage_lock(anchor, opt.state));
    owned_file_exists(anchor, opt.state, "INVALID_STATE_PATH");
    owned_file_exists(anchor, opt.live_manifest, "GAME_DATA_MANIFEST_INVALID");
    owned_file_exists(anchor, opt.pending, "GAME_DATA_MANIFEST_INVALID");
    owned_dir_exists(anchor, names.live);
    owned_dir_exists(anchor, names.staging);
    owned_dir_exists(anchor, names.previous);
    for (const fs::path& path : {opt.state, opt.live_manifest, opt.pending}) {
        std::string leaf;
        ScopedFd parent(open_anchored_parent(anchor, path, false, 0700,
                                             "PREFLIGHT_UNSAFE",
                                             "TARGET_MKDIR_FAILED",
                                             "PREFLIGHT_UNSAFE", leaf));
        probe_dir_write_rename(parent.get());
    }
    // The name is fixed and the persistent lock is held, so an existing scratch
    // directory can only be the leftover of a killed preflight.
    struct stat st {};
    if (::fstatat(anchor.fd, PREFLIGHT_SCRATCH, &st, AT_SYMLINK_NOFOLLOW) == 0 &&
        (!S_ISDIR(st.st_mode) || st.st_uid != ::geteuid()))
        gd_fail("PREFLIGHT_UNSAFE");
    remove_tree_at(anchor.fd, PREFLIGHT_SCRATCH);
    if (::mkdirat(anchor.fd, PREFLIGHT_SCRATCH, 0700) != 0)
        gd_fail("PREFLIGHT_FAILED");
    test_point("preflight_scratch");
    try {
        const fs::path scratch = anchor.path / PREFLIGHT_SCRATCH;
        ensure_dir_tree(anchor, scratch / "next/nested", 0700,
                        "PREFLIGHT_UNSAFE");
        write_atomic_file(anchor, scratch / "next/nested/probe", "preflight\n",
                          0600);
        ScopedFd dir(open_dir_parts(anchor, {PREFLIGHT_SCRATCH}, false, 0700,
                                    "PREFLIGHT_UNSAFE", "TARGET_MKDIR_FAILED",
                                    "PREFLIGHT_UNSAFE"));
        // Publication depends on renaming whole directories.
        if (::renameat(dir.get(), "next", dir.get(), "live") != 0 ||
            ::fsync(dir.get()) != 0 ||
            read_anchored_file(anchor, scratch / "live/nested/probe", 64,
                               "PREFLIGHT_FAILED") != "preflight\n")
            gd_fail("PREFLIGHT_FAILED");
    } catch (...) {
        try {
            remove_tree_at(anchor.fd, PREFLIGHT_SCRATCH);
        } catch (const Error&) {
        }
        throw;
    }
    remove_tree_at(anchor.fd, PREFLIGHT_SCRATCH);
    fsync_dir_fd(anchor.fd);
    if (available_bytes(anchor.path) == 0)
        gd_fail("INSUFFICIENT_SPACE");
    std::cout << "COMPANION_DATA_PREFLIGHT_OK" << std::endl;
}

static void stage_command(const Options& opt)
{
    Anchor anchor(opt.anchor);
    anchored_parts(anchor, opt.manifest, "OUTSIDE_ANCHOR");
    anchored_parts(anchor, opt.source, "OUTSIDE_ANCHOR");
    anchored_parts(anchor, opt.target, "OUTSIDE_ANCHOR");
    anchored_parts(anchor, opt.state, "OUTSIDE_ANCHOR");
    if (is_within(opt.source, opt.target) || is_within(opt.target, opt.source))
        gd_fail("OVERLAPPING_TREES");
    if (is_within(opt.state, opt.source) || is_within(opt.state, opt.target))
        gd_fail("STATE_INSIDE_TREE");
    // With --live the target is the helper-owned sibling of a published set.
    const bool owned_staging = !opt.live.empty();
    if (owned_staging) {
        LiveNames names = live_names(anchor, opt.live);
        if (opt.target != anchor.path / names.staging)
            gd_fail("TARGET_NOT_STAGING");
        for (const std::string& dir : {names.live, names.previous}) {
            fs::path path = anchor.path / dir;
            if (is_within(opt.source, path) || is_within(path, opt.source))
                gd_fail("OVERLAPPING_TREES");
            if (is_within(opt.state, path))
                gd_fail("STATE_INSIDE_TREE");
        }
    }
    // Held until return: the checks below stay true for the mutations after them.
    ScopedFd lock(open_stage_lock(anchor, opt.state));
    GameManifest manifest = load_anchored_manifest(
            anchor, opt.manifest, opt.expected_manifest_sha256);
    Progress progress(opt.progress);
    verify_anchored_tree(anchor, manifest, opt.source, false,
                         opt.require_terrain_coverage, progress, "source");

    struct stat target_st {};
    bool target_exists =
            anchored_file_exists(anchor, opt.target, target_st, "TARGET_UNSAFE");
    if (target_exists &&
        (!S_ISDIR(target_st.st_mode) || target_st.st_uid != ::geteuid()))
        gd_fail("TARGET_UNSAFE");
    if (target_exists && owned_staging) {
        invalidate_marker(anchor, opt.target);
        std::set<std::string> files;
        std::set<std::string> dirs(
                companion_game_data::required_roots().begin(),
                companion_game_data::required_roots().end());
        for (const ManifestEntry& entry : manifest.files) {
            files.insert(entry.path);
            for (size_t slash = entry.path.find('/');
                 slash != std::string::npos;
                 slash = entry.path.find('/', slash + 1))
                dirs.insert(entry.path.substr(0, slash));
        }
        ScopedFd root(open_anchored_dir(anchor, opt.target, false, 0755,
                                        "TARGET_UNSAFE", "TARGET_MKDIR_FAILED",
                                        "TARGET_UNSAFE"));
        prune_unlisted_at(root.get(), "", files, dirs);
    }

    std::string placeholder = companion_game_data::placeholder_sha256();
    std::set<std::string> existing_valid;
    uint64_t required_bytes = 0;
    if (target_exists)
        progress.start("existing", manifest.files.size(),
                       manifest_bytes(manifest));
    for (const ManifestEntry& entry : manifest.files) {
        if (target_file_valid(anchor, opt.target, entry, placeholder))
            existing_valid.insert(entry.path);
        else
            required_bytes += entry.size;
        if (target_exists)
            progress.add(entry);
    }
    if (required_bytes > 0) {
        uint64_t reserve = std::max<uint64_t>(1024 * 1024,
                                               (required_bytes * 5 + 99) / 100);
        uint64_t available = available_bytes(opt.target);
        if (available < required_bytes + reserve)
            gd_fail("INSUFFICIENT_SPACE");
    }
    // Durable before the first mutation: a mixed tree must never keep a marker.
    if (target_exists)
        invalidate_marker(anchor, opt.target);
    ensure_dir_tree(anchor, opt.target, 0755, "TARGET_UNSAFE");
    for (const std::string& root_name : companion_game_data::required_roots()) {
        ensure_dir_tree(anchor, opt.target / root_name, 0755, "TARGET_UNSAFE");
    }
    cleanup_stale_temps(anchor, opt.target);

    std::set<std::string> state_paths =
            load_or_init_state(anchor, opt.state, manifest);
    size_t reused = 0;
    size_t copied = 0;
    if (existing_valid.size() < manifest.files.size())
        progress.start("copy", manifest.files.size() - existing_valid.size(),
                       required_bytes);
    for (const ManifestEntry& entry : manifest.files) {
        if (existing_valid.count(entry.path)) {
            ++reused;
        } else {
            copy_verified_atomic(anchor, opt.source, opt.target, entry);
            ++copied;
            test_point("stage_file_copied");
            progress.add(entry);
        }
        if (!state_paths.count(entry.path)) {
            append_state(anchor, opt.state, entry);
            state_paths.insert(entry.path);
        }
    }
    verify_anchored_tree(anchor, manifest, opt.target, false,
                         opt.require_terrain_coverage, progress, "staged");
    test_point("stage_before_marker");
    write_atomic_file(anchor, opt.target / STAGED_MARKER,
                      companion_game_data::staged_marker_text(manifest), 0644);
    test_point("stage_after_marker");
    std::cout << "COMPANION_DATA_STAGE_OK files=" << manifest.files.size()
              << " reused=" << reused << " copied=" << copied << std::endl;
}

// Switches a finished staging directory live. The published set is renamed aside
// and stays restorable until the new manifest is durable.
static void publish_command(const Options& opt)
{
    Anchor anchor(opt.anchor);
    LiveNames names = publication_names(anchor, opt);
    ScopedFd lock(open_stage_lock(anchor, opt.state));
    recover_locked(anchor, names, opt);
    std::string raw = read_anchored_file(anchor, opt.manifest, MAX_MANIFEST_BYTES,
                                         "GAME_DATA_MANIFEST_INVALID");
    GameManifest manifest =
            parse_manifest_text(raw, opt.expected_manifest_sha256);
    if (!owned_dir_exists(anchor, names.staging) ||
        marker_digest(anchor, names.staging) != manifest.digest)
        gd_fail("STAGED_SET_INVALID");
    bool has_live = owned_dir_exists(anchor, names.live);
    owned_file_exists(anchor, opt.live_manifest, "GAME_DATA_MANIFEST_INVALID");
    try {
        write_atomic_file(anchor, opt.pending, raw, 0600);
        test_point("publish_after_pending");
        if (has_live)
            move_owned_dir(anchor, names.live, names.previous);
        test_point("publish_after_retire");
        move_owned_dir(anchor, names.staging, names.live);
        test_point("publish_after_switch");
        rename_anchored_file(anchor, opt.pending, opt.live_manifest);
    } catch (...) {
        try {
            recover_locked(anchor, names, opt);
        } catch (const Error&) {
            // The next recover resolves the same durable state.
        }
        throw;
    }
    test_point("publish_after_commit");
    // Committed. A leftover previous set only costs space until the next recover.
    const char* previous = "removed";
    try {
        remove_owned_dir(anchor, names.previous);
    } catch (const Error&) {
        previous = "retained";
    }
    std::cout << "COMPANION_DATA_PUBLISH_OK files=" << manifest.files.size()
              << " previous=" << (has_live ? previous : "none") << std::endl;
}

static void recover_command(const Options& opt)
{
    Anchor anchor(opt.anchor);
    LiveNames names = publication_names(anchor, opt);
    ScopedFd lock(open_stage_lock(anchor, opt.state));
    std::cout << "COMPANION_DATA_RECOVER_OK state="
              << recover_locked(anchor, names, opt) << std::endl;
}

// Abandons an unpublished staging directory. Published data is not touched.
static void discard_command(const Options& opt)
{
    Anchor anchor(opt.anchor);
    LiveNames names = publication_names(anchor, opt);
    ScopedFd lock(open_stage_lock(anchor, opt.state));
    recover_locked(anchor, names, opt);
    remove_owned_dir(anchor, names.staging);
    std::cout << "COMPANION_DATA_DISCARD_OK" << std::endl;
}

int main(int argc, char** argv)
{
    try {
        Options opt = parse_args(argc, argv);
        if (opt.command == "verify")
            verify_command(opt);
        else if (opt.command == "preflight")
            preflight_command(opt);
        else if (opt.command == "publish")
            publish_command(opt);
        else if (opt.command == "recover")
            recover_command(opt);
        else if (opt.command == "discard")
            discard_command(opt);
        else
            stage_command(opt);
        return 0;
    } catch (const Error& error) {
        std::cerr << "code=" << error.code << std::endl;
        return 1;
    } catch (...) {
        std::cerr << "code=INTERNAL_ERROR" << std::endl;
        return 1;
    }
}
