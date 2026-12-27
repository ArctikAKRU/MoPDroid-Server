#include <algorithm>
#include <array>
#include <cctype>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <filesystem>
#include <iomanip>
#include <iostream>
#include <map>
#include <optional>
#include <signal.h>
#include <sstream>
#include <string>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <unistd.h>

#include "companion_db_lease.hpp"
#include <vector>

namespace fs = std::filesystem;

struct Failure {
    std::string code;
};

[[noreturn]] static void fail(const char* code)
{
    throw Failure{code};
}

struct Options {
    std::string command;
    fs::path config_dir;
    fs::path db_data_dir;
    fs::path run_dir;
    fs::path log_dir;
    fs::path backup_dir;
    fs::path incoming_dir;
};

static std::string trim(const std::string& value)
{
    size_t start = 0;
    size_t end = value.size();
    while (start < end && std::isspace(static_cast<unsigned char>(value[start])))
        ++start;
    while (end > start && std::isspace(static_cast<unsigned char>(value[end - 1])))
        --end;
    return value.substr(start, end - start);
}

static bool valid_rel_path(const std::string& rel)
{
    if (rel.empty() || rel[0] == '/' || rel.back() == '/' ||
        rel.find('\\') != std::string::npos ||
        rel.find('\t') != std::string::npos ||
        rel.find('\n') != std::string::npos ||
        rel.find('\r') != std::string::npos)
        return false;
    if (rel != "db" && rel != "config" &&
        rel.rfind("db/", 0) != 0 && rel.rfind("config/", 0) != 0)
        return false;
    std::stringstream stream(rel);
    std::string part;
    while (std::getline(stream, part, '/')) {
        if (part.empty() || part == "." || part == "..")
            return false;
    }
    return true;
}

static fs::path require_abs_path(const std::string& text)
{
    if (text.empty() || text[0] != '/' || text.find('\n') != std::string::npos ||
        text.find('\0') != std::string::npos)
        fail("INVALID_ARGUMENT");
    fs::path normalized = fs::path(text).lexically_normal();
    if (normalized.filename().empty())
        normalized = normalized.parent_path();
    return normalized;
}

static Options parse_args(int argc, char** argv)
{
    if (argc < 2)
        fail("USAGE");
    Options opt;
    opt.command = argv[1];
    std::vector<std::string> allowed = {
        "--config-dir", "--db-data-dir", "--run-dir", "--log-dir"
    };
    if (opt.command == "backup" || opt.command == "restore")
        allowed.push_back("--backup-dir");
    else if (opt.command == "install-transfer")
        allowed.push_back("--incoming-dir");
    else if (opt.command != "recover")
        fail("USAGE");
    std::map<std::string, std::string> values;
    for (int i = 2; i < argc; ++i) {
        std::string key = argv[i];
        if (key.rfind("--", 0) != 0 || i + 1 >= argc)
            fail("USAGE");
        if (values.count(key))
            fail("DUPLICATE_ARGUMENT");
        values[key] = argv[++i];
    }
    for (const auto& kv : values) {
        if (std::find(allowed.begin(), allowed.end(), kv.first) == allowed.end())
            fail("UNKNOWN_ARGUMENT");
    }
    for (const std::string& key : allowed) {
        auto it = values.find(key);
        if (it == values.end())
            fail("MISSING_ARGUMENT");
        fs::path value = require_abs_path(it->second);
        if (key == "--config-dir")
            opt.config_dir = value;
        else if (key == "--db-data-dir")
            opt.db_data_dir = value;
        else if (key == "--run-dir")
            opt.run_dir = value;
        else if (key == "--log-dir")
            opt.log_dir = value;
        else if (key == "--incoming-dir")
            opt.incoming_dir = value;
        else
            opt.backup_dir = value;
    }
    return opt;
}

struct Sha256 {
    std::array<uint32_t, 8> state {0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
                                   0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19};
    std::array<uint8_t, 64> buffer {};
    size_t buffered = 0;
    uint64_t total = 0;

    static uint32_t rotr(uint32_t value, uint32_t bits)
    {
        return (value >> bits) | (value << (32 - bits));
    }

    void transform(const uint8_t* block)
    {
        static const uint32_t k[64] = {
            0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1,
            0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3,
            0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786,
            0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
            0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147,
            0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
            0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
            0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
            0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a,
            0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
            0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
        };
        uint32_t w[64];
        for (int i = 0; i < 16; ++i) {
            w[i] = (static_cast<uint32_t>(block[i * 4]) << 24) |
                   (static_cast<uint32_t>(block[i * 4 + 1]) << 16) |
                   (static_cast<uint32_t>(block[i * 4 + 2]) << 8) |
                   static_cast<uint32_t>(block[i * 4 + 3]);
        }
        for (int i = 16; i < 64; ++i) {
            uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
            uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint32_t a = state[0], b = state[1], c = state[2], d = state[3];
        uint32_t e = state[4], f = state[5], g = state[6], h = state[7];
        for (int i = 0; i < 64; ++i) {
            uint32_t s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            uint32_t ch = (e & f) ^ (~e & g);
            uint32_t temp1 = h + s1 + ch + k[i] + w[i];
            uint32_t s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            uint32_t temp2 = s0 + maj;
            h = g;
            g = f;
            f = e;
            e = d + temp1;
            d = c;
            c = b;
            b = a;
            a = temp1 + temp2;
        }
        state[0] += a;
        state[1] += b;
        state[2] += c;
        state[3] += d;
        state[4] += e;
        state[5] += f;
        state[6] += g;
        state[7] += h;
    }

    void update(const uint8_t* data, size_t length)
    {
        total += length;
        while (length > 0) {
            size_t take = std::min(length, buffer.size() - buffered);
            std::memcpy(buffer.data() + buffered, data, take);
            buffered += take;
            data += take;
            length -= take;
            if (buffered == buffer.size()) {
                transform(buffer.data());
                buffered = 0;
            }
        }
    }

    std::string final_hex()
    {
        uint64_t bits = total * 8;
        uint8_t pad = 0x80;
        update(&pad, 1);
        uint8_t zero = 0;
        while (buffered != 56)
            update(&zero, 1);
        uint8_t length_bytes[8];
        for (int i = 0; i < 8; ++i)
            length_bytes[7 - i] = static_cast<uint8_t>(bits >> (i * 8));
        update(length_bytes, 8);
        std::ostringstream out;
        out << std::hex << std::setfill('0');
        for (uint32_t word : state)
            out << std::setw(8) << word;
        return out.str();
    }
};

static std::string sha256_bytes(const std::string& data)
{
    Sha256 hash;
    hash.update(reinterpret_cast<const uint8_t*>(data.data()), data.size());
    return hash.final_hex();
}

static std::string sha256_file(const fs::path& path, uint64_t* size_out = nullptr)
{
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0)
        fail("READ_FAILED");
    struct stat st {};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        ::close(fd);
        fail("UNSAFE_PATH");
    }
    Sha256 hash;
    char buffer[1024 * 1024];
    uint64_t total = 0;
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0) {
            ::close(fd);
            fail("READ_FAILED");
        }
        if (n == 0)
            break;
        hash.update(reinterpret_cast<const uint8_t*>(buffer), static_cast<size_t>(n));
        total += static_cast<uint64_t>(n);
    }
    ::close(fd);
    if (size_out)
        *size_out = total;
    return hash.final_hex();
}

static void fsync_dir(const fs::path& dir)
{
    int fd = ::open(dir.c_str(), O_RDONLY | O_CLOEXEC | O_DIRECTORY);
    if (fd < 0)
        fail("FSYNC_FAILED");
    int rc = ::fsync(fd);
    ::close(fd);
    if (rc != 0)
        fail("FSYNC_FAILED");
}

static void write_all(int fd, const char* data, size_t length)
{
    size_t done = 0;
    while (done < length) {
        ssize_t n = ::write(fd, data + done, length - done);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            fail("WRITE_FAILED");
        done += static_cast<size_t>(n);
    }
}

static void write_atomic_file(const fs::path& path, const std::string& data,
                              mode_t mode)
{
    struct stat existing {};
    if (::lstat(path.c_str(), &existing) == 0 && S_ISLNK(existing.st_mode))
        fail("UNSAFE_PATH");
    fs::path tmp = path;
    tmp += ".tmp." + std::to_string(::getpid());
    int fd = ::open(tmp.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW,
                    mode);
    if (fd < 0)
        fail("WRITE_FAILED");
    try {
        if (::fchmod(fd, mode) != 0)
            fail("WRITE_FAILED");
        write_all(fd, data.data(), data.size());
        if (::fsync(fd) != 0)
            fail("FSYNC_FAILED");
        if (::close(fd) != 0) {
            fd = -1;
            fail("WRITE_FAILED");
        }
        fd = -1;
        if (::rename(tmp.c_str(), path.c_str()) != 0)
            fail("WRITE_FAILED");
        fsync_dir(path.parent_path());
    } catch (...) {
        if (fd >= 0)
            ::close(fd);
        ::unlink(tmp.c_str());
        throw;
    }
}

static std::string read_file_nofollow(const fs::path& path, size_t limit = 16 * 1024 * 1024)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0)
        fail("READ_FAILED");
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
        fail("UNSAFE_PATH");
    if (st.st_size < 0 || static_cast<size_t>(st.st_size) > limit)
        fail("READ_FAILED");
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0)
        fail("READ_FAILED");
    std::string out;
    out.resize(static_cast<size_t>(st.st_size));
    size_t done = 0;
    while (done < out.size()) {
        ssize_t n = ::read(fd, out.data() + done, out.size() - done);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0) {
            ::close(fd);
            fail("READ_FAILED");
        }
        done += static_cast<size_t>(n);
    }
    ::close(fd);
    return out;
}

static std::map<std::string, std::string> parse_key_values(const std::string& text)
{
    std::map<std::string, std::string> values;
    std::istringstream stream(text);
    std::string line;
    while (std::getline(stream, line)) {
        std::string item = trim(line);
        if (item.empty() || item[0] == '#')
            continue;
        size_t eq = item.find('=');
        if (eq == std::string::npos)
            continue;
        values[trim(item.substr(0, eq))] = trim(item.substr(eq + 1));
    }
    return values;
}

static void ensure_dir_exists(const fs::path& path)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
        !S_ISDIR(st.st_mode))
        fail("UNSAFE_PATH");
}

static void append_log(const fs::path& log_dir, const std::string& name,
                       const std::string& message)
{
    if (log_dir.empty() || message.find('\n') != std::string::npos)
        return;
    struct stat st {};
    if (::lstat(log_dir.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
        !S_ISDIR(st.st_mode))
        return;
    fs::path path = log_dir / name;
    int fd = ::open(path.c_str(),
                    O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0)
        return;
    std::string line = message + "\n";
    ssize_t ignored = ::write(fd, line.data(), line.size());
    (void)ignored;
    ::close(fd);
}

static std::optional<std::string> proc_start_time(pid_t pid)
{
    if (pid <= 0)
        return std::nullopt;
    int fd = ::open(("/proc/" + std::to_string(pid) + "/stat").c_str(),
                    O_RDONLY | O_CLOEXEC);
    if (fd < 0)
        return std::nullopt;
    std::string data;
    char buffer[4096];
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            break;
        data.append(buffer, static_cast<size_t>(n));
        if (data.size() > 65536)
            break;
    }
    ::close(fd);
    size_t end = data.rfind(')');
    if (end == std::string::npos || end + 2 >= data.size())
        return std::nullopt;
    std::istringstream stream(data.substr(end + 2));
    std::vector<std::string> fields;
    std::string token;
    while (stream >> token)
        fields.push_back(token);
    if (fields.empty() || fields[0] == "Z" || fields.size() <= 19)
        return std::nullopt;
    return fields[19];
}

static bool pid_matches(const std::string& pid_text, const std::string& start)
{
    if (pid_text.empty() || start.empty())
        return false;
    try {
        size_t used = 0;
        long pid = std::stol(pid_text, &used);
        if (used != pid_text.size() || pid <= 0 || pid > 2147483647L)
            return false;
        auto current = proc_start_time(static_cast<pid_t>(pid));
        return current.has_value() && *current == start;
    } catch (...) {
        return false;
    }
}

// The caller keeps the lease until it is done: this helper outlives a killed
// app, and a reopened app must not start the database in the meantime. An
// installation from before the lease gets one, so that two helpers never meet.
static void check_clean_stopped(const Options& opt, loa_db_lease::Guard& lease_guard)
{
    ensure_dir_exists(opt.run_dir);
    loa_db_lease::AcquireState lease_state =
        loa_db_lease::acquire_existing(opt.run_dir, lease_guard, true);
    if (lease_state == loa_db_lease::AcquireState::Busy)
        fail("RUNTIME_ACTIVE");
    if (lease_state == loa_db_lease::AcquireState::Unsafe)
        fail("UNSAFE_PATH");
    if (lease_state == loa_db_lease::AcquireState::Unavailable)
        fail("RUNTIME_NOT_STOPPED");
    fs::path state_path = opt.run_dir / "runtime.state";
    struct stat st {};
    if (::lstat(state_path.c_str(), &st) == 0) {
        if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
            fail("UNSAFE_PATH");
        auto state = parse_key_values(read_file_nofollow(state_path));
        if (state["format"] != "loa-runtime-state/v1")
            fail("STATE_CORRUPT");
        if (state["state"] != "stopped")
            fail("RUNTIME_NOT_STOPPED");
        for (const char* name : {"db", "auth", "world"}) {
            std::string key = name;
            if (pid_matches(state[key + "_pid"], state[key + "_start"]))
                fail("RUNTIME_ACTIVE");
        }
    }
    for (const fs::path& path : {opt.run_dir / "mariadb.pid",
                                 opt.run_dir / "authserver.pid",
                                 opt.run_dir / "worldserver.pid",
                                 opt.run_dir / "db.sock"}) {
        struct stat item {};
        if (::lstat(path.c_str(), &item) == 0) {
            if (S_ISLNK(item.st_mode))
                fail("UNSAFE_PATH");
            fail("RUNTIME_NOT_STOPPED");
        }
    }
}

static void check_space(const fs::path& path, uint64_t needed)
{
    struct statvfs vfs {};
    if (::statvfs(path.c_str(), &vfs) != 0)
        fail("SPACE_CHECK_FAILED");
    uint64_t unit = vfs.f_frsize ? static_cast<uint64_t>(vfs.f_frsize) : 4096;
    uint64_t available = static_cast<uint64_t>(vfs.f_bavail) * unit;
    uint64_t reserve = 16ULL * 1024 * 1024;
    if (needed > UINT64_MAX - reserve || available < needed + reserve)
        fail("INSUFFICIENT_SPACE");
}

static void remove_tree_checked(const fs::path& path)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0) {
        if (errno == ENOENT)
            return;
        fail("CLEANUP_FAILED");
    }
    if (S_ISLNK(st.st_mode))
        fail("UNSAFE_PATH");
    if (S_ISDIR(st.st_mode)) {
        std::error_code ec;
        for (const auto& entry : fs::directory_iterator(path, ec)) {
            if (ec)
                fail("CLEANUP_FAILED");
            remove_tree_checked(entry.path());
        }
        if (ec || ::rmdir(path.c_str()) != 0)
            fail("CLEANUP_FAILED");
    } else {
        if (::unlink(path.c_str()) != 0)
            fail("CLEANUP_FAILED");
    }
}

static void validate_initialized(const Options& opt)
{
    ensure_dir_exists(opt.db_data_dir);
    ensure_dir_exists(opt.config_dir);
    for (const char* name : {"mariadb.cnf", "authserver.conf", "worldserver.conf",
                             "playerbots.conf", "db-credentials"}) {
        fs::path path = opt.config_dir / name;
        struct stat st {};
        if (::lstat(path.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
            !S_ISREG(st.st_mode) || (st.st_mode & 077) != 0)
            fail("CONFIG_INVALID");
    }
    fs::path marker_path = opt.db_data_dir / ".loa-init-complete";
    struct stat st {};
    if (::lstat(marker_path.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
        !S_ISREG(st.st_mode))
        fail("DB_INIT_MARKER_INVALID");
    std::string marker = read_file_nofollow(marker_path);
    if (marker.find("format=loa-db-init/v1") == std::string::npos ||
        marker.find("engine_version=11.8.10-MariaDB") == std::string::npos)
        fail("DB_INIT_MARKER_INVALID");
    fs::path upgrade = opt.db_data_dir / "mariadb_upgrade_info";
    if (trim(read_file_nofollow(upgrade, 1024)) != "11.8.10-MariaDB")
        fail("DB_INIT_MARKER_INVALID");
}

struct ManifestEntry {
    char type = 'f';
    std::string sha256;
    std::string mode;
    uint64_t size = 0;
    std::string rel;
};

static bool shape_invalid_name(const std::string& name);

static void copy_tree(const fs::path& source, const fs::path& dest,
                      const std::string& rel,
                      std::vector<ManifestEntry>& entries)
{
    struct stat st {};
    if (::lstat(source.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
        !S_ISDIR(st.st_mode))
        fail("UNSAFE_PATH");
    if (::mkdir(dest.c_str(), 0700) != 0)
        fail("COPY_FAILED");
    if (::chmod(dest.c_str(), 0700) != 0)
        fail("COPY_FAILED");
    entries.push_back(ManifestEntry{'d', "-", "0700", 0, rel});
    std::vector<std::string> names;
    std::error_code ec;
    for (const auto& item : fs::directory_iterator(source, ec)) {
        if (ec)
            fail("COPY_FAILED");
        std::string name = item.path().filename().string();
        if (shape_invalid_name(name))
            fail("UNSAFE_PATH");
        names.push_back(name);
    }
    if (ec)
        fail("COPY_FAILED");
    std::sort(names.begin(), names.end());
    for (const std::string& name : names) {
        fs::path child_src = source / name;
        fs::path child_dst = dest / name;
        std::string child_rel = rel + "/" + name;
        struct stat child_st {};
        if (::lstat(child_src.c_str(), &child_st) != 0)
            fail("COPY_FAILED");
        if (S_ISLNK(child_st.st_mode))
            fail("UNSAFE_PATH");
        if (S_ISDIR(child_st.st_mode)) {
            copy_tree(child_src, child_dst, child_rel, entries);
        } else if (S_ISREG(child_st.st_mode)) {
            int in = ::open(child_src.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
            if (in < 0)
                fail("COPY_FAILED");
            int out = ::open(child_dst.c_str(),
                             O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW,
                             0600);
            if (out < 0) {
                ::close(in);
                fail("COPY_FAILED");
            }
            Sha256 hash;
            char buffer[1024 * 1024];
            uint64_t total = 0;
            try {
                if (::fchmod(out, 0600) != 0)
                    fail("COPY_FAILED");
                for (;;) {
                    ssize_t n = ::read(in, buffer, sizeof(buffer));
                    if (n < 0 && errno == EINTR)
                        continue;
                    if (n < 0)
                        fail("COPY_FAILED");
                    if (n == 0)
                        break;
                    write_all(out, buffer, static_cast<size_t>(n));
                    hash.update(reinterpret_cast<const uint8_t*>(buffer),
                                static_cast<size_t>(n));
                    total += static_cast<uint64_t>(n);
                }
                if (::fsync(out) != 0)
                    fail("FSYNC_FAILED");
                if (::close(out) != 0) {
                    out = -1;
                    fail("COPY_FAILED");
                }
                out = -1;
                ::close(in);
                in = -1;
            } catch (...) {
                if (in >= 0)
                    ::close(in);
                if (out >= 0)
                    ::close(out);
                throw;
            }
            entries.push_back(ManifestEntry{'f', hash.final_hex(), "0600", total,
                                            child_rel});
        } else {
            fail("UNSAFE_PATH");
        }
    }
    fsync_dir(dest);
}

static bool shape_invalid_name(const std::string& name)
{
    return name.empty() || name == "." || name == ".." ||
           name.find('/') != std::string::npos ||
           name.find('\\') != std::string::npos ||
           name.find('\t') != std::string::npos ||
           name.find('\n') != std::string::npos ||
           name.find('\r') != std::string::npos;
}

static std::string build_manifest(std::vector<ManifestEntry>& entries)
{
    std::sort(entries.begin(), entries.end(),
              [](const ManifestEntry& a, const ManifestEntry& b) {
                  return a.rel < b.rel;
              });
    std::ostringstream out;
    out << "format=loa-backup-manifest/v1\n";
    for (const auto& entry : entries)
        out << entry.type << "\t" << entry.sha256 << "\t" << entry.mode << "\t"
            << entry.size << "\t" << entry.rel << "\n";
    return out.str();
}

static std::map<std::string, ManifestEntry> parse_manifest(const std::string& text)
{
    std::map<std::string, ManifestEntry> entries;
    std::istringstream stream(text);
    std::string line;
    bool first = true;
    while (std::getline(stream, line)) {
        if (first) {
            if (line != "format=loa-backup-manifest/v1")
                fail("BACKUP_TAMPERED");
            first = false;
            continue;
        }
        std::vector<std::string> parts;
        std::stringstream fields(line);
        std::string part;
        while (std::getline(fields, part, '\t'))
            parts.push_back(part);
        if (parts.size() != 5 || !valid_rel_path(parts[4]))
            fail("BACKUP_TAMPERED");
        ManifestEntry entry;
        if (parts[0] == "d") {
            if (parts[1] != "-" || parts[2] != "0700" || parts[3] != "0")
                fail("BACKUP_TAMPERED");
            entry.type = 'd';
            entry.sha256 = "-";
        } else if (parts[0] == "f") {
            if (parts[1].size() != 64 || parts[2] != "0600")
                fail("BACKUP_TAMPERED");
            for (char c : parts[1]) {
                if (!std::isxdigit(static_cast<unsigned char>(c)))
                    fail("BACKUP_TAMPERED");
            }
            try {
                size_t used = 0;
                entry.size = std::stoull(parts[3], &used);
                if (used != parts[3].size())
                    fail("BACKUP_TAMPERED");
            } catch (...) {
                fail("BACKUP_TAMPERED");
            }
            entry.type = 'f';
            entry.sha256 = parts[1];
        } else {
            fail("BACKUP_TAMPERED");
        }
        entry.mode = parts[2];
        entry.rel = parts[4];
        if (entries.count(entry.rel))
            fail("BACKUP_TAMPERED");
        entries[entry.rel] = entry;
    }
    if (first)
        fail("BACKUP_TAMPERED");
    return entries;
}

static void collect_actual_entries(const fs::path& path, const std::string& rel,
                                   std::map<std::string, ManifestEntry>& actual)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0 || S_ISLNK(st.st_mode))
        fail("BACKUP_TAMPERED");
    if (S_ISDIR(st.st_mode)) {
        if ((st.st_mode & 0777) != 0700)
            fail("BACKUP_TAMPERED");
        if (!valid_rel_path(rel) || actual.count(rel))
            fail("BACKUP_TAMPERED");
        actual[rel] = ManifestEntry{'d', "-", "0700", 0, rel};
        std::vector<std::string> names;
        std::error_code ec;
        for (const auto& entry : fs::directory_iterator(path, ec)) {
            if (ec)
                fail("BACKUP_TAMPERED");
            std::string name = entry.path().filename().string();
            if (shape_invalid_name(name))
                fail("BACKUP_TAMPERED");
            names.push_back(name);
        }
        if (ec)
            fail("BACKUP_TAMPERED");
        std::sort(names.begin(), names.end());
        for (const std::string& name : names)
            collect_actual_entries(path / name, rel.empty() ? name : rel + "/" + name,
                                   actual);
    } else if (S_ISREG(st.st_mode)) {
        if ((st.st_mode & 0777) != 0600 || !valid_rel_path(rel) || actual.count(rel))
            fail("BACKUP_TAMPERED");
        uint64_t size = 0;
        std::string hash = sha256_file(path, &size);
        actual[rel] = ManifestEntry{'f', hash, "0600", size, rel};
    } else {
        fail("BACKUP_TAMPERED");
    }
}

static std::map<std::string, ManifestEntry> verify_backup(const fs::path& backup_dir)
{
    ensure_dir_exists(backup_dir);
    struct stat root_st {};
    if (::lstat(backup_dir.c_str(), &root_st) != 0 || S_ISLNK(root_st.st_mode) ||
        !S_ISDIR(root_st.st_mode) || (root_st.st_mode & 0777) != 0700)
        fail("BACKUP_TAMPERED");
    std::vector<std::string> names;
    std::error_code ec;
    for (const auto& entry : fs::directory_iterator(backup_dir, ec)) {
        if (ec)
            fail("BACKUP_TAMPERED");
        names.push_back(entry.path().filename().string());
    }
    if (ec)
        fail("BACKUP_TAMPERED");
    std::sort(names.begin(), names.end());
    std::vector<std::string> expected_names = {
        ".loa-backup-complete", "config", "db", "manifest.txt"
    };
    std::sort(expected_names.begin(), expected_names.end());
    if (names != expected_names)
        fail("BACKUP_TAMPERED");
    for (const char* name : {"manifest.txt", ".loa-backup-complete"}) {
        fs::path path = backup_dir / name;
        struct stat st {};
        if (::lstat(path.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
            !S_ISREG(st.st_mode) || (st.st_mode & 077) != 0)
            fail("BACKUP_TAMPERED");
    }
    std::string manifest_text = read_file_nofollow(backup_dir / "manifest.txt");
    auto expected = parse_manifest(manifest_text);
    std::map<std::string, ManifestEntry> actual;
    collect_actual_entries(backup_dir / "db", "db", actual);
    collect_actual_entries(backup_dir / "config", "config", actual);
    if (actual.size() != expected.size())
        fail("BACKUP_TAMPERED");
    for (const auto& kv : expected) {
        auto it = actual.find(kv.first);
        if (it == actual.end() || it->second.type != kv.second.type ||
            it->second.sha256 != kv.second.sha256 ||
            it->second.mode != kv.second.mode || it->second.size != kv.second.size)
            fail("BACKUP_TAMPERED");
    }
    auto completion = parse_key_values(
        read_file_nofollow(backup_dir / ".loa-backup-complete"));
    if (completion["format"] != "loa-db-backup/v1" ||
        completion["engine_version"] != "11.8.10-MariaDB" ||
        completion["manifest_sha256"] != sha256_bytes(manifest_text))
        fail("BACKUP_TAMPERED");
    for (const char* name : {"mariadb.cnf", "authserver.conf", "worldserver.conf",
                             "playerbots.conf", "db-credentials"}) {
        if (!expected.count(std::string("config/") + name))
            fail("BACKUP_TAMPERED");
    }
    for (const char* name : {".loa-init-complete", "mariadb_upgrade_info"}) {
        if (!expected.count(std::string("db/") + name))
            fail("BACKUP_TAMPERED");
    }
    std::string marker = read_file_nofollow(backup_dir / "db/.loa-init-complete");
    if (marker.find("format=loa-db-init/v1") == std::string::npos ||
        marker.find("engine_version=11.8.10-MariaDB") == std::string::npos)
        fail("BACKUP_TAMPERED");
    if (trim(read_file_nofollow(backup_dir / "db/mariadb_upgrade_info", 1024)) !=
        "11.8.10-MariaDB")
        fail("BACKUP_TAMPERED");
    return expected;
}

static uint64_t source_size(const fs::path& path)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0 || S_ISLNK(st.st_mode))
        fail("UNSAFE_PATH");
    if (S_ISREG(st.st_mode))
        return static_cast<uint64_t>(st.st_size);
    if (!S_ISDIR(st.st_mode))
        fail("UNSAFE_PATH");
    uint64_t total = 0;
    std::error_code ec;
    for (const auto& entry : fs::directory_iterator(path, ec)) {
        if (ec)
            fail("UNSAFE_PATH");
        total += source_size(entry.path());
    }
    return total;
}

static fs::path journal_path(const Options& opt)
{
    return opt.run_dir / ".restore-journal";
}

static std::pair<fs::path, fs::path> restore_side_paths(const fs::path& target)
{
    fs::path parent = target.parent_path();
    std::string name = target.filename().string();
    return {parent / ("." + name + ".restore.staged"),
            parent / ("." + name + ".restore.old")};
}

static std::string journal_text(const Options& opt, const std::string& phase,
                                const fs::path& staged_db, const fs::path& old_db,
                                const fs::path& staged_cfg, const fs::path& old_cfg)
{
    std::ostringstream out;
    out << "format=loa-restore-journal/v1\n"
        << "phase=" << phase << "\n"
        << "target_db=" << opt.db_data_dir.string() << "\n"
        << "staged_db=" << staged_db.string() << "\n"
        << "old_db=" << old_db.string() << "\n"
        << "target_cfg=" << opt.config_dir.string() << "\n"
        << "staged_cfg=" << staged_cfg.string() << "\n"
        << "old_cfg=" << old_cfg.string() << "\n";
    return out.str();
}

static void write_journal(const Options& opt, const std::string& phase,
                          const fs::path& staged_db, const fs::path& old_db,
                          const fs::path& staged_cfg, const fs::path& old_cfg)
{
    fs::path path = journal_path(opt);
    write_atomic_file(path, journal_text(opt, phase, staged_db, old_db, staged_cfg,
                                         old_cfg),
                      0600);
    fsync_dir(opt.run_dir);
}

static bool path_exists(const fs::path& path)
{
    struct stat st {};
    return ::lstat(path.c_str(), &st) == 0;
}

static void move_dir(const fs::path& from, const fs::path& to)
{
    struct stat st {};
    if (::lstat(from.c_str(), &st) != 0 || S_ISLNK(st.st_mode) ||
        !S_ISDIR(st.st_mode))
        fail("RESTORE_FAILED");
    if (path_exists(to))
        fail("RESTORE_RESIDUE");
    if (::rename(from.c_str(), to.c_str()) != 0)
        fail("RESTORE_FAILED");
    fsync_dir(to.parent_path());
}

static std::string recover_journal(const Options& opt)
{
    fs::path journal = journal_path(opt);
    struct stat st {};
    if (::lstat(journal.c_str(), &st) != 0) {
        if (errno == ENOENT)
            return "";
        fail("RESTORE_RECOVERY_FAILED");
    }
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
        fail("RESTORE_JOURNAL_INVALID");
    auto values = parse_key_values(read_file_nofollow(journal));
    if (values["format"] != "loa-restore-journal/v1")
        fail("RESTORE_JOURNAL_INVALID");
    std::string phase = values["phase"];
    static const std::vector<std::string> phases = {
        "prepared", "db_old_moved", "cfg_old_moved", "db_new_installed",
        "cfg_new_installed"
    };
    if (std::find(phases.begin(), phases.end(), phase) == phases.end())
        fail("RESTORE_JOURNAL_INVALID");
    if (values["target_db"] != opt.db_data_dir.string() ||
        values["target_cfg"] != opt.config_dir.string())
        fail("RESTORE_JOURNAL_INVALID");
    auto db_sides = restore_side_paths(opt.db_data_dir);
    auto cfg_sides = restore_side_paths(opt.config_dir);
    if (values["staged_db"] != db_sides.first.string() ||
        values["old_db"] != db_sides.second.string() ||
        values["staged_cfg"] != cfg_sides.first.string() ||
        values["old_cfg"] != cfg_sides.second.string())
        fail("RESTORE_JOURNAL_INVALID");

    if (phase == "cfg_new_installed") {
        remove_tree_checked(db_sides.second);
        remove_tree_checked(cfg_sides.second);
        remove_tree_checked(db_sides.first);
        remove_tree_checked(cfg_sides.first);
        fsync_dir(opt.db_data_dir.parent_path());
        if (opt.config_dir.parent_path() != opt.db_data_dir.parent_path())
            fsync_dir(opt.config_dir.parent_path());
        if (::unlink(journal.c_str()) != 0)
            fail("RESTORE_RECOVERY_FAILED");
        fsync_dir(opt.run_dir);
        append_log(opt.log_dir, "restore.log", "recovered committed restore");
        return "committed";
    }

    auto rollback_pair = [](const fs::path& target, const fs::path& staged,
                            const fs::path& old) {
        struct stat target_st {};
        struct stat old_st {};
        bool has_target = ::lstat(target.c_str(), &target_st) == 0;
        bool has_old = ::lstat(old.c_str(), &old_st) == 0;
        if (has_old) {
            if (S_ISLNK(old_st.st_mode) || !S_ISDIR(old_st.st_mode))
                fail("RESTORE_RECOVERY_FAILED");
            if (has_target) {
                if (S_ISLNK(target_st.st_mode) || !S_ISDIR(target_st.st_mode))
                    fail("RESTORE_RECOVERY_FAILED");
                remove_tree_checked(target);
            }
            if (::rename(old.c_str(), target.c_str()) != 0)
                fail("RESTORE_RECOVERY_FAILED");
        } else if (!has_target) {
            fail("RESTORE_RECOVERY_FAILED");
        } else if (S_ISLNK(target_st.st_mode) || !S_ISDIR(target_st.st_mode)) {
            fail("RESTORE_RECOVERY_FAILED");
        }
        remove_tree_checked(staged);
        fsync_dir(target.parent_path());
    };
    rollback_pair(opt.db_data_dir, db_sides.first, db_sides.second);
    rollback_pair(opt.config_dir, cfg_sides.first, cfg_sides.second);
    if (::unlink(journal.c_str()) != 0)
        fail("RESTORE_RECOVERY_FAILED");
    fsync_dir(opt.run_dir);
    append_log(opt.log_dir, "restore.log", "rolled back interrupted restore");
    return "rolled_back";
}

// A killed backup leaves its copy, up to the size of the database. The number
// at the end is the process that made it.
static void remove_abandoned_backups(const fs::path& parent)
{
    std::vector<fs::path> abandoned;
    std::error_code ec;
    for (const auto& entry : fs::directory_iterator(parent, ec)) {
        std::string name = entry.path().filename().string();
        size_t mark = name.rfind(".tmp.");
        if (mark == std::string::npos || mark == 0)
            continue;
        std::string pid = name.substr(mark + 5);
        if (pid.empty() || pid.size() > 9 ||
            !std::all_of(pid.begin(), pid.end(),
                         [](unsigned char c) { return c >= '0' && c <= '9'; }))
            continue;
        struct stat st {};
        if (::lstat(entry.path().c_str(), &st) != 0 || !S_ISDIR(st.st_mode))
            continue;
        if (::kill(static_cast<pid_t>(std::stol(pid)), 0) != 0 && errno == ESRCH)
            abandoned.push_back(entry.path());
    }
    for (const fs::path& path : abandoned)
        remove_tree_checked(path);
}

static int backup_command(const Options& opt)
{
    loa_db_lease::Guard lease;
    check_clean_stopped(opt, lease);
    struct stat journal_st {};
    if (::lstat(journal_path(opt).c_str(), &journal_st) == 0)
        fail("RESTORE_JOURNAL_PRESENT");
    validate_initialized(opt);
    fs::path parent = opt.backup_dir.parent_path();
    ensure_dir_exists(parent);
    struct stat existing {};
    if (::lstat(opt.backup_dir.c_str(), &existing) == 0)
        fail("BACKUP_EXISTS");
    remove_abandoned_backups(parent);
    uint64_t needed = source_size(opt.db_data_dir) + source_size(opt.config_dir);
    check_space(parent, needed);
    fs::path temp = opt.backup_dir;
    temp += ".tmp." + std::to_string(::getpid());
    if (path_exists(temp))
        fail("BACKUP_RESIDUE");
    try {
        if (::mkdir(temp.c_str(), 0700) != 0 || ::chmod(temp.c_str(), 0700) != 0)
            fail("BACKUP_FAILED");
        std::vector<ManifestEntry> entries;
        copy_tree(opt.db_data_dir, temp / "db", "db", entries);
        copy_tree(opt.config_dir, temp / "config", "config", entries);
        std::string manifest = build_manifest(entries);
        fs::path manifest_path = temp / "manifest.txt";
        int fd = ::open(manifest_path.c_str(),
                        O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600);
        if (fd < 0)
            fail("BACKUP_FAILED");
        if (::fchmod(fd, 0600) != 0)
            fail("BACKUP_FAILED");
        write_all(fd, manifest.data(), manifest.size());
        if (::fsync(fd) != 0)
            fail("FSYNC_FAILED");
        if (::close(fd) != 0)
            fail("BACKUP_FAILED");
        std::string completion = "format=loa-db-backup/v1\n"
                                 "engine_version=11.8.10-MariaDB\n"
                                 "manifest_sha256=" + sha256_bytes(manifest) + "\n";
        fs::path completion_path = temp / ".loa-backup-complete";
        fd = ::open(completion_path.c_str(),
                    O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600);
        if (fd < 0)
            fail("BACKUP_FAILED");
        if (::fchmod(fd, 0600) != 0)
            fail("BACKUP_FAILED");
        write_all(fd, completion.data(), completion.size());
        if (::fsync(fd) != 0)
            fail("FSYNC_FAILED");
        if (::close(fd) != 0)
            fail("BACKUP_FAILED");
        fsync_dir(temp);
        struct stat check {};
        if (::lstat(opt.backup_dir.c_str(), &check) == 0)
            fail("BACKUP_EXISTS");
        if (::rename(temp.c_str(), opt.backup_dir.c_str()) != 0)
            fail("BACKUP_FAILED");
        fsync_dir(parent);
        append_log(opt.log_dir, "backup.log", "backup completed");
        std::cout << "COMPANION_BACKUP_OK" << std::endl;
        return 0;
    } catch (...) {
        try {
            remove_tree_checked(temp);
        } catch (...) {
        }
        throw;
    }
}

// Files in config that describe this installation: the game data it has, and
// where the app is installed. No backup may replace or remove them.
static void keep_installation_files(const fs::path& current, const fs::path& staged)
{
    for (const char* name : {"game-data-manifest.json", "game-data-manifest.next.json",
                             "game-data-manifest.pending.json", "backend.conf"}) {
        if (::unlink((staged / name).c_str()) != 0 && errno != ENOENT)
            fail("RESTORE_FAILED");
        if (path_exists(current / name))
            write_atomic_file(staged / name, read_file_nofollow(current / name), 0600);
    }
    fsync_dir(staged);
}

// Nothing is moved before the journal exists, so without one a staged
// directory is only the copy an interrupted restore was making.
static void remove_abandoned_copy(const fs::path& target,
                                  const std::pair<fs::path, fs::path>& sides)
{
    struct stat st {};
    if (path_exists(sides.second) || ::lstat(target.c_str(), &st) != 0 ||
        !S_ISDIR(st.st_mode))
        fail("RESTORE_RESIDUE");
    remove_tree_checked(sides.first);
}

// Exchanges the live database and configuration for the staged ones. The
// journal makes this whole or undone, also after a kill or a power loss.
static void swap_in_staged(const Options& opt,
                           const std::pair<fs::path, fs::path>& db_sides,
                           const std::pair<fs::path, fs::path>& cfg_sides)
{
    auto journal = [&](const char* phase) {
        write_journal(opt, phase, db_sides.first, db_sides.second,
                      cfg_sides.first, cfg_sides.second);
    };
    move_dir(opt.db_data_dir, db_sides.second);
    journal("db_old_moved");
    move_dir(opt.config_dir, cfg_sides.second);
    journal("cfg_old_moved");
    move_dir(db_sides.first, opt.db_data_dir);
    journal("db_new_installed");
    move_dir(cfg_sides.first, opt.config_dir);
    journal("cfg_new_installed");
    remove_tree_checked(db_sides.second);
    remove_tree_checked(cfg_sides.second);
    if (::unlink(journal_path(opt).c_str()) != 0)
        fail("RESTORE_FAILED");
    fsync_dir(opt.run_dir);
}

// After a failed exchange. True if both parts were in place already and only
// the removal of the old ones had failed: then the exchange counts.
static bool undo_swap(const Options& opt, const char* failure)
{
    try {
        return recover_journal(opt) == "committed";
    } catch (...) {
        append_log(opt.log_dir, "restore.log", failure);
        throw Failure{"RESTORE_ROLLBACK_FAILED"};
    }
}

static int restore_command(const Options& opt)
{
    loa_db_lease::Guard lease;
    check_clean_stopped(opt, lease);
    std::string recovery = recover_journal(opt);
    (void)recovery;
    auto expected = verify_backup(opt.backup_dir);
    auto db_sides = restore_side_paths(opt.db_data_dir);
    auto cfg_sides = restore_side_paths(opt.config_dir);
    remove_abandoned_copy(opt.db_data_dir, db_sides);
    remove_abandoned_copy(opt.config_dir, cfg_sides);
    uint64_t needed = source_size(opt.backup_dir / "db") +
                      source_size(opt.backup_dir / "config");
    check_space(opt.db_data_dir.parent_path(), needed);
    check_space(opt.config_dir.parent_path(), needed);
    bool journal_created = false;
    try {
        std::vector<ManifestEntry> copied;
        copy_tree(opt.backup_dir / "db", db_sides.first, "db", copied);
        copy_tree(opt.backup_dir / "config", cfg_sides.first, "config", copied);
        std::sort(copied.begin(), copied.end(),
                  [](const ManifestEntry& a, const ManifestEntry& b) {
                      return a.rel < b.rel;
                  });
        std::map<std::string, ManifestEntry> copied_map;
        for (const auto& entry : copied)
            copied_map[entry.rel] = entry;
        if (copied_map.size() != expected.size())
            fail("RESTORE_FAILED");
        for (const auto& kv : expected) {
            auto it = copied_map.find(kv.first);
            if (it == copied_map.end() || it->second.type != kv.second.type ||
                it->second.sha256 != kv.second.sha256 ||
                it->second.size != kv.second.size ||
                it->second.mode != kv.second.mode)
                fail("RESTORE_FAILED");
        }
        keep_installation_files(opt.config_dir, cfg_sides.first);
        fsync_dir(opt.db_data_dir.parent_path());
        if (opt.config_dir.parent_path() != opt.db_data_dir.parent_path())
            fsync_dir(opt.config_dir.parent_path());
        write_journal(opt, "prepared", db_sides.first, db_sides.second,
                      cfg_sides.first, cfg_sides.second);
        journal_created = true;
        swap_in_staged(opt, db_sides, cfg_sides);
        append_log(opt.log_dir, "restore.log", "restore completed");
        std::cout << "COMPANION_RESTORE_OK" << std::endl;
        return 0;
    } catch (...) {
        if (journal_created) {
            if (undo_swap(opt, "restore rollback failed")) {
                std::cout << "COMPANION_RESTORE_OK" << std::endl;
                return 0;
            }
        } else {
            try {
                remove_tree_checked(db_sides.first);
                remove_tree_checked(cfg_sides.first);
            } catch (...) {
            }
        }
        throw;
    }
}

static void sync_tree(const fs::path& path)
{
    struct stat st {};
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0)
        fail("UNSAFE_PATH");
    bool known = ::fstat(fd, &st) == 0 && (S_ISREG(st.st_mode) || S_ISDIR(st.st_mode));
    bool synced = known && ::fsync(fd) == 0;
    ::close(fd);
    if (!synced)
        fail(known ? "FSYNC_FAILED" : "UNSAFE_PATH");
    if (!S_ISDIR(st.st_mode))
        return;
    std::error_code ec;
    for (const auto& entry : fs::directory_iterator(path, ec))
        sync_tree(entry.path());
    if (ec)
        fail("FSYNC_FAILED");
}

// Makes the database that companion_db adopt-transfer has prepared the live
// one. The configuration of this installation stays; the journal covers it as
// well, so that a kill at any point leaves a matching pair.
static int install_transfer_command(const Options& opt)
{
    loa_db_lease::Guard lease;
    check_clean_stopped(opt, lease);
    recover_journal(opt);
    validate_initialized(opt);
    if (opt.incoming_dir != opt.db_data_dir.parent_path() / "incoming")
        fail("INVALID_ARGUMENT");
    fs::path incoming_db = opt.incoming_dir / "db";
    if (!path_exists(incoming_db) || !path_exists(opt.incoming_dir / "ready"))
        fail("TRANSFER_MISSING");
    Options incoming = opt;
    incoming.db_data_dir = incoming_db;
    validate_initialized(incoming);
    auto ready = parse_key_values(read_file_nofollow(opt.incoming_dir / "ready", 4096));
    auto world = parse_key_values(read_file_nofollow(opt.config_dir / "worldserver.conf"));
    // Prepared for other passwords or another port, for example before a
    // restore. It has to be prepared again.
    if (ready["format"] != "loa-transfer-ready/v1" ||
        ready["credentials_sha256"] != sha256_file(opt.config_dir / "db-credentials") ||
        ready["world_port"] != world["WorldServerPort"])
        fail("TRANSFER_STALE");
    auto db_sides = restore_side_paths(opt.db_data_dir);
    auto cfg_sides = restore_side_paths(opt.config_dir);
    remove_abandoned_copy(opt.db_data_dir, db_sides);
    remove_abandoned_copy(opt.config_dir, cfg_sides);
    check_space(opt.config_dir.parent_path(), source_size(opt.config_dir));
    sync_tree(incoming_db);
    bool journal_created = false;
    try {
        std::vector<ManifestEntry> copied;
        copy_tree(opt.config_dir, cfg_sides.first, "config", copied);
        fsync_dir(opt.config_dir.parent_path());
        write_journal(opt, "prepared", db_sides.first, db_sides.second,
                      cfg_sides.first, cfg_sides.second);
        journal_created = true;
        move_dir(incoming_db, db_sides.first);
        fsync_dir(opt.incoming_dir);
        swap_in_staged(opt, db_sides, cfg_sides);
    } catch (...) {
        if (!journal_created) {
            try {
                remove_tree_checked(cfg_sides.first);
            } catch (...) {
            }
            throw;
        }
        if (!undo_swap(opt, "transfer rollback failed"))
            throw;
    }
    append_log(opt.log_dir, "restore.log", "transfer completed");
    try {
        remove_tree_checked(opt.incoming_dir);
    } catch (...) {
        // Only markers are left; the next transfer removes them.
    }
    std::cout << "COMPANION_TRANSFER_OK" << std::endl;
    return 0;
}

// Ends an exchange that was interrupted: undone, or completed if both the
// database and the configuration were in place already.
static int recover_command(const Options& opt)
{
    loa_db_lease::Guard lease;
    check_clean_stopped(opt, lease);
    std::string state = recover_journal(opt);
    std::cout << "COMPANION_RESTORE_RECOVERED state="
              << (state.empty() ? "none" : state) << std::endl;
    return 0;
}

int main(int argc, char** argv)
{
    try {
        Options opt = parse_args(argc, argv);
        if (opt.command == "backup")
            return backup_command(opt);
        if (opt.command == "install-transfer")
            return install_transfer_command(opt);
        if (opt.command == "recover")
            return recover_command(opt);
        return restore_command(opt);
    } catch (const Failure& failure) {
        std::cerr << "code=" << failure.code << std::endl;
        return 1;
    } catch (...) {
        std::cerr << "code=INTERNAL_ERROR" << std::endl;
        return 1;
    }
}
