#ifndef RMTEST_COMMON_HPP
#define RMTEST_COMMON_HPP
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <algorithm>
#include <array>
#include <cerrno>
#include <chrono>
#include <climits>
#include <cmath>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <fstream>
#include <iostream>
#include <map>
#include <poll.h>
#include <set>
#include <sstream>
#include <string>
#include <sys/file.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>
#include <arpa/inet.h>
#include <netinet/in.h>
#include <vector>
#include <zlib.h>

namespace rm {

using Clock = std::chrono::steady_clock;
using Bytes = std::vector<uint8_t>;

struct Failure {
    int code;
};

[[noreturn]] inline void fail(int code) { throw Failure{code}; }

inline bool g_failure_reported = false;

inline void emit_check(const std::string& label, const char* status, long long num = -1)
{
    if (std::string(status) == "fail") g_failure_reported = true;
    std::cout << "RM_CHECK " << label << " " << status;
    if (num >= 0) {
        if (num > 999999999LL)
            num = 999999999LL;
        std::cout << " " << num;
    }
    std::cout << "\n" << std::flush;
}

inline void check_or_fail(bool ok, const std::string& label, int code)
{
    if (!ok) {
        emit_check(label, "fail", code);
        fail(code);
    }
}

inline void pass_check(const std::string& label, long long num = -1)
{
    emit_check(label, "pass", num);
}

inline std::string trim(const std::string& s)
{
    size_t a = 0, b = s.size();
    while (a < b && (s[a] == ' ' || s[a] == '\t' || s[a] == '\r' || s[a] == '\n')) ++a;
    while (b > a && (s[b - 1] == ' ' || s[b - 1] == '\t' || s[b - 1] == '\r' || s[b - 1] == '\n')) --b;
    return s.substr(a, b - a);
}

inline std::string path_join(const std::string& a, const std::string& b)
{
    if (a.empty()) return b;
    if (a.back() == '/') return a + b;
    return a + "/" + b;
}

inline std::string dirname_of(const std::string& p)
{
    size_t slash = p.rfind('/');
    if (slash == std::string::npos) return ".";
    if (slash == 0) return "/";
    return p.substr(0, slash);
}

inline std::string basename_of(const std::string& p)
{
    size_t slash = p.rfind('/');
    return slash == std::string::npos ? p : p.substr(slash + 1);
}

inline bool path_exists_lstat(const std::string& p, struct stat* out = nullptr)
{
    struct stat st {};
    if (::lstat(p.c_str(), &st) != 0)
        return false;
    if (out) *out = st;
    return true;
}

inline bool path_exists_stat(const std::string& p, struct stat* out = nullptr)
{
    struct stat st {};
    if (::stat(p.c_str(), &st) != 0)
        return false;
    if (out) *out = st;
    return true;
}

inline std::string real_or_abs(const std::string& p)
{
    if (p.empty() || p[0] != '/') fail(2);
    char* resolved = ::realpath(p.c_str(), nullptr);
    if (!resolved) return p;
    std::string out(resolved);
    ::free(resolved);
    return out;
}

inline void mkdir_one(const std::string& p, mode_t mode)
{
    struct stat st {};
    if (::lstat(p.c_str(), &st) == 0) {
        if (S_ISLNK(st.st_mode) || !S_ISDIR(st.st_mode)) fail(3);
        return;
    }
    if (errno != ENOENT) fail(3);
    if (::mkdir(p.c_str(), mode) != 0) {
        if (errno == EEXIST) return;
        fail(3);
    }
    ::chmod(p.c_str(), mode);
}

inline void mkdir_p(const std::string& path, mode_t mode)
{
    if (path.empty() || path[0] != '/') fail(3);
    std::string cur;
    size_t i = 0;
    if (path[0] == '/') { cur = "/"; i = 1; }
    while (i <= path.size()) {
        size_t slash = path.find('/', i);
        std::string part = slash == std::string::npos ? path.substr(i) : path.substr(i, slash - i);
        if (!part.empty()) {
            if (cur != "/") cur += "/";
            cur += part;
            mkdir_one(cur, mode);
        }
        if (slash == std::string::npos) break;
        i = slash + 1;
    }
}

inline void write_all_fd(int fd, const void* data, size_t len)
{
    const uint8_t* p = static_cast<const uint8_t*>(data);
    size_t done = 0;
    while (done < len) {
        ssize_t n = ::write(fd, p + done, len - done);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) fail(3);
        done += static_cast<size_t>(n);
    }
}

inline void write_file_atomic(const std::string& path, const std::string& data, mode_t mode)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) == 0 && S_ISLNK(st.st_mode)) fail(3);
    std::string tmp = path + ".tmp." + std::to_string(static_cast<long long>(::getpid()));
    ::unlink(tmp.c_str());
    int fd = ::open(tmp.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, mode);
    if (fd < 0) fail(3);
    try {
        if (::fchmod(fd, mode) != 0) fail(3);
        write_all_fd(fd, data.data(), data.size());
        if (::fsync(fd) != 0) fail(3);
        if (::close(fd) != 0) { fd = -1; fail(3); }
        fd = -1;
        if (::rename(tmp.c_str(), path.c_str()) != 0) fail(3);
    } catch (...) {
        if (fd >= 0) ::close(fd);
        ::unlink(tmp.c_str());
        throw;
    }
}

inline std::string read_file_limited(const std::string& path, size_t limit)
{
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) fail(3);
    struct stat st {};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size < 0 ||
        static_cast<uint64_t>(st.st_size) > limit) {
        ::close(fd);
        fail(3);
    }
    std::string out;
    out.resize(static_cast<size_t>(st.st_size));
    size_t done = 0;
    while (done < out.size()) {
        ssize_t n = ::read(fd, out.data() + done, out.size() - done);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) { ::close(fd); fail(3); }
        done += static_cast<size_t>(n);
    }
    ::close(fd);
    return out;
}

inline std::string read_file_or_empty(const std::string& path, size_t limit = 16 * 1024 * 1024)
{
    try {
        struct stat st {};
        if (!path_exists_lstat(path, &st) || !S_ISREG(st.st_mode) || S_ISLNK(st.st_mode)) return {};
        return read_file_limited(path, limit);
    } catch (...) {
        return {};
    }
}

inline std::map<std::string, std::string> parse_key_values(const std::string& text)
{
    std::map<std::string, std::string> values;
    std::istringstream stream(text);
    std::string line;
    while (std::getline(stream, line)) {
        std::string item = trim(line);
        if (item.empty() || item[0] == '#' || item[0] == '[') continue;
        size_t eq = item.find('=');
        if (eq == std::string::npos) {
            values[item] = "";
            continue;
        }
        std::string key = trim(item.substr(0, eq));
        std::string value = trim(item.substr(eq + 1));
        if (value.size() >= 2 && value.front() == '"' && value.back() == '"')
            value = value.substr(1, value.size() - 2);
        values[key] = value;
    }
    return values;
}

inline std::vector<std::string> split_lines(const std::string& text)
{
    std::vector<std::string> out;
    std::istringstream stream(text);
    std::string line;
    while (std::getline(stream, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        out.push_back(line);
    }
    return out;
}

inline void append_bytes(Bytes& out, const void* data, size_t n)
{
    const uint8_t* p = static_cast<const uint8_t*>(data);
    out.insert(out.end(), p, p + n);
}

inline void append_u8(Bytes& out, uint8_t v) { out.push_back(v); }

inline void append_u16le(Bytes& out, uint16_t v)
{
    out.push_back(static_cast<uint8_t>(v & 0xff));
    out.push_back(static_cast<uint8_t>((v >> 8) & 0xff));
}

inline void append_u32le(Bytes& out, uint32_t v)
{
    for (int i = 0; i < 4; ++i) out.push_back(static_cast<uint8_t>((v >> (8 * i)) & 0xff));
}

inline void append_u64le(Bytes& out, uint64_t v)
{
    for (int i = 0; i < 8; ++i) out.push_back(static_cast<uint8_t>((v >> (8 * i)) & 0xff));
}

inline uint16_t get_u16le(const Bytes& b, size_t off)
{
    if (off + 2 > b.size()) fail(3);
    return static_cast<uint16_t>(b[off] | (b[off + 1] << 8));
}

inline uint32_t get_u32le(const Bytes& b, size_t off)
{
    if (off + 4 > b.size()) fail(3);
    return static_cast<uint32_t>(b[off]) |
           (static_cast<uint32_t>(b[off + 1]) << 8) |
           (static_cast<uint32_t>(b[off + 2]) << 16) |
           (static_cast<uint32_t>(b[off + 3]) << 24);
}

class Sha1 {
public:
    Sha1() { reset(); }
    void reset()
    {
        h_[0] = 0x67452301u; h_[1] = 0xEFCDAB89u; h_[2] = 0x98BADCFEu;
        h_[3] = 0x10325476u; h_[4] = 0xC3D2E1F0u;
        total_ = 0; fill_ = 0;
    }
    void update(const void* data, size_t len)
    {
        const uint8_t* p = static_cast<const uint8_t*>(data);
        total_ += len;
        while (len > 0) {
            size_t take = std::min(len, sizeof(buf_) - fill_);
            std::memcpy(buf_ + fill_, p, take);
            fill_ += take; p += take; len -= take;
            if (fill_ == 64) { block(buf_); fill_ = 0; }
        }
    }
    void update(const std::string& s) { update(s.data(), s.size()); }
    void update(const Bytes& b) { update(b.data(), b.size()); }
    std::array<uint8_t, 20> finish()
    {
        uint64_t bits = total_ * 8;
        uint8_t pad = 0x80;
        update(&pad, 1);
        uint8_t zero = 0;
        while (fill_ != 56) update(&zero, 1);
        uint8_t lenbuf[8];
        for (int i = 0; i < 8; ++i) lenbuf[7 - i] = static_cast<uint8_t>((bits >> (8 * i)) & 0xff);
        update(lenbuf, 8);
        std::array<uint8_t, 20> out {};
        for (int i = 0; i < 5; ++i) {
            out[4 * i] = static_cast<uint8_t>(h_[i] >> 24);
            out[4 * i + 1] = static_cast<uint8_t>(h_[i] >> 16);
            out[4 * i + 2] = static_cast<uint8_t>(h_[i] >> 8);
            out[4 * i + 3] = static_cast<uint8_t>(h_[i]);
        }
        return out;
    }
    static std::array<uint8_t, 20> digest(const void* data, size_t len)
    {
        Sha1 s; s.update(data, len); return s.finish();
    }
    static std::array<uint8_t, 20> digest(const std::string& s) { return digest(s.data(), s.size()); }
private:
    static uint32_t rol(uint32_t v, int n) { return (v << n) | (v >> (32 - n)); }
    void block(const uint8_t* p)
    {
        uint32_t w[80];
        for (int i = 0; i < 16; ++i) {
            w[i] = (static_cast<uint32_t>(p[4 * i]) << 24) |
                   (static_cast<uint32_t>(p[4 * i + 1]) << 16) |
                   (static_cast<uint32_t>(p[4 * i + 2]) << 8) |
                   static_cast<uint32_t>(p[4 * i + 3]);
        }
        for (int i = 16; i < 80; ++i)
            w[i] = rol(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);
        uint32_t a = h_[0], b = h_[1], c = h_[2], d = h_[3], e = h_[4];
        for (int i = 0; i < 80; ++i) {
            uint32_t f, k;
            if (i < 20) { f = (b & c) | ((~b) & d); k = 0x5A827999u; }
            else if (i < 40) { f = b ^ c ^ d; k = 0x6ED9EBA1u; }
            else if (i < 60) { f = (b & c) | (b & d) | (c & d); k = 0x8F1BBCDCu; }
            else { f = b ^ c ^ d; k = 0xCA62C1D6u; }
            uint32_t temp = rol(a, 5) + f + e + k + w[i];
            e = d; d = c; c = rol(b, 30); b = a; a = temp;
        }
        h_[0] += a; h_[1] += b; h_[2] += c; h_[3] += d; h_[4] += e;
    }
    uint32_t h_[5];
    uint64_t total_;
    uint8_t buf_[64];
    size_t fill_;
};

class Sha256 {
public:
    Sha256() { reset(); }
    void reset()
    {
        h_[0] = 0x6a09e667u; h_[1] = 0xbb67ae85u; h_[2] = 0x3c6ef372u; h_[3] = 0xa54ff53au;
        h_[4] = 0x510e527fu; h_[5] = 0x9b05688cu; h_[6] = 0x1f83d9abu; h_[7] = 0x5be0cd19u;
        total_ = 0; fill_ = 0;
    }
    void update(const void* data, size_t len)
    {
        const uint8_t* p = static_cast<const uint8_t*>(data);
        total_ += len;
        while (len > 0) {
            size_t take = std::min(len, sizeof(buf_) - fill_);
            std::memcpy(buf_ + fill_, p, take);
            fill_ += take; p += take; len -= take;
            if (fill_ == 64) { block(buf_); fill_ = 0; }
        }
    }
    void update(const std::string& s) { update(s.data(), s.size()); }
    void update(const Bytes& b) { update(b.data(), b.size()); }
    std::array<uint8_t, 32> finish()
    {
        uint64_t bits = total_ * 8;
        uint8_t pad = 0x80;
        update(&pad, 1);
        uint8_t zero = 0;
        while (fill_ != 56) update(&zero, 1);
        uint8_t lenbuf[8];
        for (int i = 0; i < 8; ++i) lenbuf[7 - i] = static_cast<uint8_t>((bits >> (8 * i)) & 0xff);
        update(lenbuf, 8);
        std::array<uint8_t, 32> out {};
        for (int i = 0; i < 8; ++i) {
            out[4 * i] = static_cast<uint8_t>(h_[i] >> 24);
            out[4 * i + 1] = static_cast<uint8_t>(h_[i] >> 16);
            out[4 * i + 2] = static_cast<uint8_t>(h_[i] >> 8);
            out[4 * i + 3] = static_cast<uint8_t>(h_[i]);
        }
        return out;
    }
    static std::array<uint8_t, 32> digest(const void* data, size_t len)
    {
        Sha256 s; s.update(data, len); return s.finish();
    }
    static std::array<uint8_t, 32> digest(const std::string& s) { return digest(s.data(), s.size()); }
private:
    static uint32_t ror(uint32_t v, int n) { return (v >> n) | (v << (32 - n)); }
    void block(const uint8_t* p)
    {
        static const uint32_t K[64] = {
            0x428a2f98u,0x71374491u,0xb5c0fbcfu,0xe9b5dba5u,0x3956c25bu,0x59f111f1u,0x923f82a4u,0xab1c5ed5u,
            0xd807aa98u,0x12835b01u,0x243185beu,0x550c7dc3u,0x72be5d74u,0x80deb1feu,0x9bdc06a7u,0xc19bf174u,
            0xe49b69c1u,0xefbe4786u,0x0fc19dc6u,0x240ca1ccu,0x2de92c6fu,0x4a7484aau,0x5cb0a9dcu,0x76f988dau,
            0x983e5152u,0xa831c66du,0xb00327c8u,0xbf597fc7u,0xc6e00bf3u,0xd5a79147u,0x06ca6351u,0x14292967u,
            0x27b70a85u,0x2e1b2138u,0x4d2c6dfcu,0x53380d13u,0x650a7354u,0x766a0abbu,0x81c2c92eu,0x92722c85u,
            0xa2bfe8a1u,0xa81a664bu,0xc24b8b70u,0xc76c51a3u,0xd192e819u,0xd6990624u,0xf40e3585u,0x106aa070u,
            0x19a4c116u,0x1e376c08u,0x2748774cu,0x34b0bcb5u,0x391c0cb3u,0x4ed8aa4au,0x5b9cca4fu,0x682e6ff3u,
            0x748f82eeu,0x78a5636fu,0x84c87814u,0x8cc70208u,0x90befffau,0xa4506cebu,0xbef9a3f7u,0xc67178f2u
        };
        uint32_t w[64];
        for (int i = 0; i < 16; ++i) {
            w[i] = (static_cast<uint32_t>(p[4 * i]) << 24) |
                   (static_cast<uint32_t>(p[4 * i + 1]) << 16) |
                   (static_cast<uint32_t>(p[4 * i + 2]) << 8) |
                   static_cast<uint32_t>(p[4 * i + 3]);
        }
        for (int i = 16; i < 64; ++i) {
            uint32_t s0 = ror(w[i - 15], 7) ^ ror(w[i - 15], 18) ^ (w[i - 15] >> 3);
            uint32_t s1 = ror(w[i - 2], 17) ^ ror(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint32_t a = h_[0], b = h_[1], c = h_[2], d = h_[3], e = h_[4], f = h_[5], g = h_[6], h = h_[7];
        for (int i = 0; i < 64; ++i) {
            uint32_t S1 = ror(e, 6) ^ ror(e, 11) ^ ror(e, 25);
            uint32_t ch = (e & f) ^ ((~e) & g);
            uint32_t temp1 = h + S1 + ch + K[i] + w[i];
            uint32_t S0 = ror(a, 2) ^ ror(a, 13) ^ ror(a, 22);
            uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            uint32_t temp2 = S0 + maj;
            h = g; g = f; f = e; e = d + temp1; d = c; c = b; b = a; a = temp1 + temp2;
        }
        h_[0] += a; h_[1] += b; h_[2] += c; h_[3] += d; h_[4] += e; h_[5] += f; h_[6] += g; h_[7] += h;
    }
    uint32_t h_[8];
    uint64_t total_;
    uint8_t buf_[64];
    size_t fill_;
};

inline std::string hex_lower(const uint8_t* data, size_t len)
{
    static const char* digits = "0123456789abcdef";
    std::string out;
    out.resize(len * 2);
    for (size_t i = 0; i < len; ++i) {
        out[2 * i] = digits[data[i] >> 4];
        out[2 * i + 1] = digits[data[i] & 0x0f];
    }
    return out;
}
inline std::string hex_lower(const Bytes& b) { return hex_lower(b.data(), b.size()); }
inline std::string hex_lower(const std::array<uint8_t, 20>& b) { return hex_lower(b.data(), b.size()); }
inline std::string hex_lower(const std::array<uint8_t, 32>& b) { return hex_lower(b.data(), b.size()); }
inline std::string hex_lower(const std::array<uint8_t, 40>& b) { return hex_lower(b.data(), b.size()); }

inline Bytes hex_decode(const std::string& hex)
{
    if (hex.size() % 2 != 0) fail(3);
    Bytes out;
    out.reserve(hex.size() / 2);
    auto val = [](char c) -> int {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    };
    for (size_t i = 0; i < hex.size(); i += 2) {
        int a = val(hex[i]), b = val(hex[i + 1]);
        if (a < 0 || b < 0) fail(3);
        out.push_back(static_cast<uint8_t>((a << 4) | b));
    }
    return out;
}

inline std::string sha256_file_hex(const std::string& path)
{
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) fail(3);
    Sha256 h;
    std::vector<uint8_t> buf(1024 * 1024);
    for (;;) {
        ssize_t n = ::read(fd, buf.data(), buf.size());
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) { ::close(fd); fail(3); }
        if (n == 0) break;
        h.update(buf.data(), static_cast<size_t>(n));
    }
    ::close(fd);
    auto d = h.finish();
    return hex_lower(d);
}

inline void random_bytes(uint8_t* out, size_t len)
{
    int fd = ::open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        size_t done = 0;
        while (done < len) {
            ssize_t n = ::read(fd, out + done, len - done);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) break;
            done += static_cast<size_t>(n);
        }
        ::close(fd);
        if (done == len) return;
    }
    for (size_t i = 0; i < len; ++i)
        out[i] = static_cast<uint8_t>(::rand() & 0xff);
}

class BigUInt {
public:
    std::vector<uint32_t> d;
    BigUInt() {}
    explicit BigUInt(uint32_t v) { if (v) d.push_back(v); }
    void norm() { while (!d.empty() && d.back() == 0) d.pop_back(); }
    bool is_zero() const { return d.empty(); }
    size_t bitlen() const
    {
        if (d.empty()) return 0;
        uint32_t top = d.back();
        size_t bits = (d.size() - 1) * 32;
        while (top) { ++bits; top >>= 1; }
        return bits;
    }
    bool bit(size_t i) const
    {
        size_t w = i / 32, b = i % 32;
        if (w >= d.size()) return false;
        return ((d[w] >> b) & 1u) != 0;
    }
    void set_bit0() { if (d.empty()) d.push_back(1); else d[0] |= 1u; }
    void shl1()
    {
        uint32_t carry = 0;
        for (uint32_t& x : d) {
            uint32_t nc = x >> 31;
            x = (x << 1) | carry;
            carry = nc;
        }
        if (carry) d.push_back(carry);
    }
    static int cmp(const BigUInt& a, const BigUInt& b)
    {
        if (a.d.size() != b.d.size()) return a.d.size() < b.d.size() ? -1 : 1;
        for (size_t i = a.d.size(); i-- > 0;) {
            if (a.d[i] != b.d[i]) return a.d[i] < b.d[i] ? -1 : 1;
        }
        return 0;
    }
    static BigUInt sub(const BigUInt& a, const BigUInt& b)
    {
        BigUInt r;
        r.d.resize(a.d.size());
        uint64_t borrow = 0;
        for (size_t i = 0; i < a.d.size(); ++i) {
            uint64_t av = a.d[i];
            uint64_t bv = i < b.d.size() ? b.d[i] : 0;
            uint64_t cur = av - bv - borrow;
            borrow = (av < bv + borrow) ? 1 : 0;
            r.d[i] = static_cast<uint32_t>(cur);
        }
        r.norm();
        return r;
    }
    static BigUInt add(const BigUInt& a, const BigUInt& b)
    {
        BigUInt r;
        size_t n = std::max(a.d.size(), b.d.size());
        r.d.resize(n);
        uint64_t carry = 0;
        for (size_t i = 0; i < n; ++i) {
            uint64_t av = i < a.d.size() ? a.d[i] : 0;
            uint64_t bv = i < b.d.size() ? b.d[i] : 0;
            uint64_t s = av + bv + carry;
            r.d[i] = static_cast<uint32_t>(s);
            carry = s >> 32;
        }
        if (carry) r.d.push_back(static_cast<uint32_t>(carry));
        return r;
    }
    static BigUInt mul(const BigUInt& a, const BigUInt& b)
    {
        BigUInt r;
        if (a.is_zero() || b.is_zero()) return r;
        r.d.assign(a.d.size() + b.d.size(), 0);
        for (size_t i = 0; i < a.d.size(); ++i) {
            uint64_t carry = 0;
            for (size_t j = 0; j < b.d.size(); ++j) {
                uint64_t cur = static_cast<uint64_t>(a.d[i]) * b.d[j] +
                               r.d[i + j] + carry;
                r.d[i + j] = static_cast<uint32_t>(cur);
                carry = cur >> 32;
            }
            size_t k = i + b.d.size();
            while (carry) {
                uint64_t cur = r.d[k] + carry;
                r.d[k] = static_cast<uint32_t>(cur);
                carry = cur >> 32;
                ++k;
            }
        }
        r.norm();
        return r;
    }
    static BigUInt mod(const BigUInt& a, const BigUInt& m)
    {
        if (m.is_zero()) fail(3);
        BigUInt rem;
        size_t n = a.bitlen();
        for (size_t idx = n; idx-- > 0;) {
            rem.shl1();
            if (a.bit(idx)) rem.set_bit0();
            if (cmp(rem, m) >= 0) rem = sub(rem, m);
        }
        return rem;
    }
    static BigUInt mul_mod(const BigUInt& a, const BigUInt& b, const BigUInt& m)
    {
        return mod(mul(a, b), m);
    }
    static BigUInt pow_mod(BigUInt base, const BigUInt& exp, const BigUInt& m)
    {
        base = mod(base, m);
        BigUInt result(1);
        size_t n = exp.bitlen();
        for (size_t i = 0; i < n; ++i) {
            if (exp.bit(i)) result = mul_mod(result, base, m);
            base = mul_mod(base, base, m);
        }
        return result;
    }
    static BigUInt from_le(const uint8_t* data, size_t len)
    {
        BigUInt r;
        for (size_t i = 0; i < len; ++i) {
            size_t w = i / 4, b = i % 4;
            if (w >= r.d.size()) r.d.resize(w + 1, 0);
            r.d[w] |= static_cast<uint32_t>(data[i]) << (8 * b);
        }
        r.norm();
        return r;
    }
    static BigUInt from_le(const Bytes& b) { return from_le(b.data(), b.size()); }
    Bytes to_le(size_t fixed = 0) const
    {
        size_t need = fixed ? fixed : (bitlen() + 7) / 8;
        Bytes out(need, 0);
        for (size_t i = 0; i < need; ++i) {
            size_t w = i / 4, b = i % 4;
            if (w < d.size()) out[i] = static_cast<uint8_t>((d[w] >> (8 * b)) & 0xff);
        }
        return out;
    }
};

inline BigUInt srp_n()
{
    static BigUInt n = [] {
        std::string hex = "894B645E89E1535BBDAD5B8B290650530801B18EBFBF5E8FAB3C82872A3E9BB7";
        Bytes be = hex_decode(hex);
        std::reverse(be.begin(), be.end());
        return BigUInt::from_le(be);
    }();
    return n;
}

inline std::string upper_ascii(std::string s)
{
    for (char& c : s) if (c >= 'a' && c <= 'z') c = static_cast<char>(c - 'a' + 'A');
    return s;
}

inline std::array<uint8_t, 40> srp_interleave(const Bytes& s_le)
{
    std::array<uint8_t, 16> buf0 {}, buf1 {};
    for (size_t i = 0; i < 16; ++i) {
        buf0[i] = s_le[2 * i];
        buf1[i] = s_le[2 * i + 1];
    }
    size_t p = 0;
    while (p < 32 && s_le[p] == 0) ++p;
    if (p & 1) ++p;
    p /= 2;
    auto h0 = Sha1::digest(buf0.data() + p, 16 - p);
    auto h1 = Sha1::digest(buf1.data() + p, 16 - p);
    std::array<uint8_t, 40> out {};
    for (size_t i = 0; i < 20; ++i) {
        out[2 * i] = h0[i];
        out[2 * i + 1] = h1[i];
    }
    return out;
}

struct Srp6Registration {
    std::string salt_db_hex;
    std::string verifier_db_hex;
    Bytes salt_wire;
    BigUInt verifier;
};

inline Srp6Registration make_srp_registration(const std::string& account, const std::string& password)
{
    Srp6Registration reg;
    reg.salt_wire.resize(32);
    random_bytes(reg.salt_wire.data(), reg.salt_wire.size());
    std::string user = upper_ascii(account);
    std::string pass = upper_ascii(password);
    auto inner = Sha1::digest(user + ":" + pass);
    Sha1 xh;
    xh.update(reg.salt_wire);
    xh.update(inner.data(), inner.size());
    auto xdigest = xh.finish();
    BigUInt x = BigUInt::from_le(xdigest.data(), xdigest.size());
    BigUInt n = srp_n();
    reg.verifier = BigUInt::pow_mod(BigUInt(7), x, n);
    Bytes v_le = reg.verifier.to_le(32);
    Bytes s_le = reg.salt_wire;
    std::reverse(v_le.begin(), v_le.end());
    std::reverse(s_le.begin(), s_le.end());
    reg.verifier_db_hex = hex_lower(v_le);
    reg.salt_db_hex = hex_lower(s_le);
    return reg;
}

struct ProcResult {
    int exit_code = -1;
    bool timed_out = false;
    bool signaled = false;
    std::string out;
};

inline int64_t now_ms()
{
    return std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now().time_since_epoch()).count();
}

inline ProcResult run_process(const std::vector<std::string>& argv, const std::string& cwd,
                              const std::string& input_text = "", const std::string& input_file = "",
                              int timeout_ms = 60000, size_t max_capture = 256 * 1024,
                              long long slice_offset = -1, long long slice_len = 0,
                              long long prefix_len = 0,
                              const std::map<std::string, std::string>& env = {})
{
    if (argv.empty() || argv[0].empty() || argv[0][0] != '/') fail(3);
    int out_pipe[2], in_pipe[2] = {-1, -1};
    if (::pipe2(out_pipe, O_CLOEXEC) != 0) fail(3);
    bool use_pipe_in = !input_text.empty() && input_file.empty();
    if (use_pipe_in && ::pipe2(in_pipe, O_CLOEXEC) != 0) {
        ::close(out_pipe[0]); ::close(out_pipe[1]); fail(3);
    }
    pid_t pid = ::fork();
    if (pid < 0) fail(3);
    if (pid == 0) {
        ::setpgid(0, 0);
        ::prctl(PR_SET_PDEATHSIG, SIGKILL);
        if (::getppid() == 1) ::_exit(127);
        int in_fd = -1;
        if (!input_file.empty() && slice_offset >= 0) {
            int sp[2];
            if (::pipe2(sp, O_CLOEXEC) != 0) ::_exit(126);
            pid_t feeder = ::fork();
            if (feeder < 0) ::_exit(126);
            if (feeder == 0) {
                ::close(sp[0]);
                ::close(out_pipe[0]);
                ::close(out_pipe[1]);
                int fd = ::open(input_file.c_str(), O_RDONLY | O_CLOEXEC);
                if (fd < 0) ::_exit(126);
                std::vector<char> buf(1024 * 1024);
                auto copy_range = [&](long long off, long long len) -> bool {
                    if (len <= 0) return true;
                    if (::lseek(fd, static_cast<off_t>(off), SEEK_SET) == static_cast<off_t>(-1))
                        return false;
                    long long left = len;
                    while (left > 0) {
                        size_t want = static_cast<size_t>(std::min<long long>(left, static_cast<long long>(buf.size())));
                        ssize_t n = ::read(fd, buf.data(), want);
                        if (n < 0 && errno == EINTR) continue;
                        if (n <= 0) return false;
                        long long sent = 0;
                        while (sent < n) {
                            ssize_t w = ::write(sp[1], buf.data() + sent, static_cast<size_t>(n - sent));
                            if (w < 0 && errno == EINTR) continue;
                            if (w <= 0) return false;
                            sent += w;
                        }
                        left -= n;
                    }
                    return true;
                };
                bool ok = copy_range(0, prefix_len) && copy_range(slice_offset, slice_len);
                ::close(fd);
                ::close(sp[1]);
                ::_exit(ok ? 0 : 1);
            }
            ::close(sp[1]);
            in_fd = sp[0];
        } else if (!input_file.empty()) {
            in_fd = ::open(input_file.c_str(), O_RDONLY | O_CLOEXEC);
            if (in_fd < 0) ::_exit(126);
        } else if (use_pipe_in) {
            ::close(in_pipe[1]);
            in_fd = ::dup(in_pipe[0]);
        } else {
            in_fd = ::open("/dev/null", O_RDONLY | O_CLOEXEC);
        }
        if (in_fd < 0) ::_exit(126);
        ::dup2(in_fd, STDIN_FILENO);
        if (in_fd > 2) ::close(in_fd);
        ::close(out_pipe[0]);
        ::dup2(out_pipe[1], STDOUT_FILENO);
        ::dup2(out_pipe[1], STDERR_FILENO);
        if (out_pipe[1] > 2) ::close(out_pipe[1]);
        for (const auto& kv : env) {
            if (::setenv(kv.first.c_str(), kv.second.c_str(), 1) != 0) ::_exit(126);
        }
        if (!cwd.empty() && ::chdir(cwd.c_str()) != 0) ::_exit(126);
        std::vector<char*> cargv;
        cargv.reserve(argv.size() + 1);
        for (const std::string& a : argv) cargv.push_back(const_cast<char*>(a.c_str()));
        cargv.push_back(nullptr);
        ::execv(cargv[0], cargv.data());
        ::_exit(127);
    }
    if (use_pipe_in) {
        ::close(in_pipe[0]);
        size_t done = 0;
        while (done < input_text.size()) {
            ssize_t n = ::write(in_pipe[1], input_text.data() + done, input_text.size() - done);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) break;
            done += static_cast<size_t>(n);
        }
        ::close(in_pipe[1]);
    }
    ::close(out_pipe[1]);
    int fd = out_pipe[0];
    int flags = ::fcntl(fd, F_GETFL, 0);
    if (flags >= 0) ::fcntl(fd, F_SETFL, flags | O_NONBLOCK);
    ProcResult result;
    int64_t deadline = now_ms() + timeout_ms;
    bool exited = false;
    int status = 0;
    int64_t kill_deadline = 0;
    bool sent_term = false, sent_kill = false;
    std::array<char, 8192> buf;
    auto drain = [&]() {
        for (;;) {
            ssize_t n = ::read(fd, buf.data(), buf.size());
            if (n > 0) {
                if (result.out.size() < max_capture) {
                    size_t take = std::min(static_cast<size_t>(n), max_capture - result.out.size());
                    result.out.append(buf.data(), take);
                }
                continue;
            }
            if (n < 0 && errno == EINTR) continue;
            break;
        }
    };
    for (;;) {
        drain();
        if (!exited) {
            pid_t rc = ::waitpid(pid, &status, WNOHANG);
            if (rc == pid) {
                exited = true;
            } else if (rc < 0 && errno != EINTR) {
                exited = true;
            }
        }
        if (exited) {
            drain();
            break;
        }
        int64_t t = now_ms();
        if (!result.timed_out && t >= deadline) {
            result.timed_out = true;
            kill_deadline = t + 1500;
            if (!sent_term) { ::kill(-pid, SIGTERM); sent_term = true; }
        }
        if (result.timed_out && !sent_kill && t >= kill_deadline) {
            ::kill(-pid, SIGKILL);
            sent_kill = true;
        }
        pollfd pfd{fd, POLLIN, 0};
        ::poll(&pfd, 1, 50);
    }
    ::close(fd);
    if (!exited) {
        while (::waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    }
    if (WIFEXITED(status)) {
        result.exit_code = WEXITSTATUS(status);
    } else if (WIFSIGNALED(status)) {
        result.exit_code = 128 + WTERMSIG(status);
        result.signaled = true;
    } else {
        result.exit_code = 1;
    }
    return result;
}

inline std::string child_proc_start_token(pid_t pid)
{
    if (pid <= 0) return {};
    std::ifstream in("/proc/" + std::to_string(pid) + "/stat");
    if (!in) return {};
    std::string line;
    if (!std::getline(in, line)) return {};
    size_t rp = line.rfind(')');
    if (rp == std::string::npos || rp + 2 >= line.size()) return {};
    std::istringstream fields(line.substr(rp + 2));
    std::string state;
    long long ppid = 0;
    if (!(fields >> state >> ppid)) return {};
    std::string token;
    for (int field = 5; field <= 22; ++field) {
        if (!(fields >> token)) return {};
        if (field == 22) return token;
    }
    return {};
}

inline bool child_identity_matches(pid_t pid, const std::string& start)
{
    if (pid <= 0 || start.empty() || start == "0") return false;
    return child_proc_start_token(pid) == start;
}

struct ChildHandle {
    pid_t pid = -1;
    int out_fd = -1;
    std::string output;
    std::string start_time;
    bool exited = false;
    int status = 0;

    ChildHandle() = default;
    ChildHandle(const ChildHandle&) = delete;
    ChildHandle& operator=(const ChildHandle&) = delete;
    ChildHandle(ChildHandle&& other) noexcept
        : pid(other.pid), out_fd(other.out_fd), output(std::move(other.output)),
          start_time(std::move(other.start_time)),
          exited(other.exited), status(other.status)
    {
        other.pid = -1;
        other.out_fd = -1;
        other.exited = true;
    }
    ChildHandle& operator=(ChildHandle&& other) noexcept
    {
        if (this != &other) {
            cleanup();
            pid = other.pid;
            out_fd = other.out_fd;
            output = std::move(other.output);
            start_time = std::move(other.start_time);
            exited = other.exited;
            status = other.status;
            other.pid = -1;
            other.out_fd = -1;
            other.exited = true;
        }
        return *this;
    }
    ~ChildHandle() { cleanup(); }
    void cleanup()
    {
        if (out_fd >= 0) { ::close(out_fd); out_fd = -1; }
        if (pid > 0 && !exited) {
            if (child_identity_matches(pid, start_time)) {
                ::kill(pid, SIGTERM);
                int64_t deadline = now_ms() + 3000;
                while (now_ms() < deadline) {
                    pid_t rc = ::waitpid(pid, &status, WNOHANG);
                    if (rc == pid || rc < 0) { exited = true; break; }
                    ::usleep(30000);
                }
                if (!exited && child_identity_matches(pid, start_time)) {
                    ::kill(pid, SIGKILL);
                    while (::waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
                    exited = true;
                }
            }
            if (!exited) {
                int st = 0;
                pid_t rc = ::waitpid(pid, &st, WNOHANG);
                if (rc == pid) { status = st; exited = true; }
            }
        }
        pid = -1;
        start_time.clear();
    }
};

inline ChildHandle spawn_child(const std::vector<std::string>& argv, const std::string& cwd,
                               const std::string& log_path,
                               const std::map<std::string, std::string>& env = {})
{
    if (argv.empty() || argv[0].empty() || argv[0][0] != '/') fail(3);
    int out_pipe[2] = {-1, -1};
    if (log_path.empty()) {
        if (::pipe2(out_pipe, O_CLOEXEC) != 0) fail(3);
    }
    pid_t pid = ::fork();
    if (pid < 0) {
        if (out_pipe[0] >= 0) { ::close(out_pipe[0]); ::close(out_pipe[1]); }
        fail(3);
    }
    if (pid == 0) {
        ::setsid();
        ::prctl(PR_SET_PDEATHSIG, SIGTERM);
        if (::getppid() == 1) ::_exit(127);
        ::umask(077);
        int in = ::open("/dev/null", O_RDONLY | O_CLOEXEC);
        int out = -1;
        if (!log_path.empty()) {
            out = ::open(log_path.c_str(), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC | O_NOFOLLOW, 0600);
        } else {
            ::close(out_pipe[0]);
            out = out_pipe[1];
        }
        if (in < 0 || out < 0) ::_exit(126);
        ::dup2(in, STDIN_FILENO);
        ::dup2(out, STDOUT_FILENO);
        ::dup2(out, STDERR_FILENO);
        if (in > 2) ::close(in);
        if (out > 2) ::close(out);
        for (const auto& kv : env) {
            if (::setenv(kv.first.c_str(), kv.second.c_str(), 1) != 0) ::_exit(126);
        }
        if (!cwd.empty() && ::chdir(cwd.c_str()) != 0) ::_exit(126);
        std::vector<char*> cargv;
        cargv.reserve(argv.size() + 1);
        for (const std::string& a : argv) cargv.push_back(const_cast<char*>(a.c_str()));
        cargv.push_back(nullptr);
        ::execv(cargv[0], cargv.data());
        ::_exit(127);
    }
    ChildHandle h;
    h.pid = pid;
    h.start_time = child_proc_start_token(pid);
    if (h.start_time.empty()) {
        ::kill(pid, SIGKILL);
        int st = 0;
        while (::waitpid(pid, &st, 0) < 0 && errno == EINTR) {}
        if (!log_path.empty()) {
            if (out_pipe[0] >= 0) ::close(out_pipe[0]);
        } else {
            ::close(out_pipe[0]);
            ::close(out_pipe[1]);
        }
        fail(3);
    }
    if (!log_path.empty()) {
        h.out_fd = -1;
    } else {
        ::close(out_pipe[1]);
        h.out_fd = out_pipe[0];
        int flags = ::fcntl(h.out_fd, F_GETFL, 0);
        if (flags >= 0) ::fcntl(h.out_fd, F_SETFL, flags | O_NONBLOCK);
    }
    return h;
}

inline bool child_poll_exit(ChildHandle& h)
{
    if (h.exited) return true;
    int st = 0;
    pid_t rc = ::waitpid(h.pid, &st, WNOHANG);
    if (rc == h.pid || (rc < 0 && errno != EINTR)) {
        h.exited = true;
        h.status = st;
        return true;
    }
    return false;
}

inline std::string drain_fd_string(int fd)
{
    std::string out;
    if (fd < 0) return out;
    std::array<char, 8192> buf;
    for (;;) {
        ssize_t n = ::read(fd, buf.data(), buf.size());
        if (n > 0) { out.append(buf.data(), static_cast<size_t>(n)); continue; }
        if (n < 0 && errno == EINTR) continue;
        break;
    }
    return out;
}

inline void pump_child_output(ChildHandle& h)
{
    if (h.out_fd < 0) return;
    std::string chunk = drain_fd_string(h.out_fd);
    if (!chunk.empty()) h.output += chunk;
}

inline bool wait_child_output_contains(ChildHandle& h, const std::string& needle, int timeout_ms)
{
    int64_t deadline = now_ms() + timeout_ms;
    for (;;) {
        pump_child_output(h);
        if (h.output.find(needle) != std::string::npos)
            return true;
        if (child_poll_exit(h)) {
            pump_child_output(h);
            return h.output.find(needle) != std::string::npos;
        }
        if (now_ms() >= deadline) return false;
        pollfd pfd{h.out_fd, POLLIN, 0};
        ::poll(&pfd, 1, 50);
    }
}

inline int stop_child_graceful(ChildHandle& h, int timeout_ms)
{
    if (h.pid <= 0 || h.exited) return 0;
    if (!child_identity_matches(h.pid, h.start_time)) {
        int st = 0;
        pid_t rc = ::waitpid(h.pid, &st, WNOHANG);
        if (rc == h.pid) { h.status = st; h.exited = true; }
        if (h.out_fd >= 0) { ::close(h.out_fd); h.out_fd = -1; }
        return 1;
    }
    ::kill(h.pid, SIGTERM);
    int64_t deadline = now_ms() + timeout_ms;
    while (now_ms() < deadline) {
        pump_child_output(h);
        if (child_poll_exit(h)) break;
        ::usleep(50000);
    }
    if (!h.exited) {
        if (!child_identity_matches(h.pid, h.start_time)) {
            int st = 0;
            pid_t rc = ::waitpid(h.pid, &st, WNOHANG);
            if (rc == h.pid) { h.status = st; h.exited = true; }
            if (h.out_fd >= 0) { ::close(h.out_fd); h.out_fd = -1; }
            return 1;
        }
        ::kill(h.pid, SIGKILL);
        int st = 0;
        while (::waitpid(h.pid, &st, 0) < 0 && errno == EINTR) {}
        h.exited = true;
        h.status = st;
    }
    pump_child_output(h);
    if (h.out_fd >= 0) { ::close(h.out_fd); h.out_fd = -1; }
    if (WIFEXITED(h.status)) return WEXITSTATUS(h.status);
    if (WIFSIGNALED(h.status)) return 128 + WTERMSIG(h.status);
    return 1;
}

inline bool socket_connect_unix(const std::string& path, int timeout_ms = 1000)
{
    int fd = ::socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;
    sockaddr_un addr {};
    addr.sun_family = AF_UNIX;
    if (path.size() + 1 > sizeof(addr.sun_path)) { ::close(fd); return false; }
    std::memcpy(addr.sun_path, path.c_str(), path.size() + 1);
    int rc = ::connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr));
    ::close(fd);
    (void)timeout_ms;
    return rc == 0;
}

inline int tcp_connect_loopback_raw(int port, int timeout_ms)
{
    int fd = ::socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return -1;
    sockaddr_in addr {};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<uint16_t>(port));
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    int rc = ::connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr));
    if (rc != 0 && errno != EINPROGRESS) { ::close(fd); return -1; }
    if (rc != 0) {
        pollfd pfd{fd, POLLOUT, 0};
        int pr = ::poll(&pfd, 1, timeout_ms);
        if (pr <= 0) { ::close(fd); return -1; }
        int err = 0;
        socklen_t len = sizeof(err);
        if (::getsockopt(fd, SOL_SOCKET, SO_ERROR, &err, &len) != 0 || err != 0) {
            ::close(fd);
            return -1;
        }
    }
    int flags = ::fcntl(fd, F_GETFL, 0);
    if (flags >= 0) ::fcntl(fd, F_SETFL, flags & ~O_NONBLOCK);
    return fd;
}

inline bool tcp_loopback_ready(int port)
{
    int fd = tcp_connect_loopback_raw(port, 500);
    if (fd < 0) return false;
    ::close(fd);
    return true;
}

inline bool tcp_loopback_port_free(int port)
{
    int fd = ::socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;
    int one = 1;
    ::setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    sockaddr_in addr {};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<uint16_t>(port));
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    bool ok = ::bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0;
    ::close(fd);
    return ok;
}

inline int rmtest_clamp_field(int value, int max_value)
{
    if (value < 0) return 0;
    if (value > max_value) return max_value;
    return value;
}

struct PortRebindResult {
    int port = 0;
    bool bind_ok = false;
    int bind_errno = 0;
    bool live = false;
    int connect_errno = 0;

    bool ok() const { return bind_ok && !live; }

    long long diag_code() const
    {
        long long base = port == 43924 ? 400000000LL :
                         port == 48085 ? 500000000LL : 600000000LL;
        long long packed = (bind_ok ? 1LL : 0LL) |
                           (static_cast<long long>(rmtest_clamp_field(bind_errno, 255)) << 1) |
                           ((live ? 1LL : 0LL) << 9) |
                           (static_cast<long long>(rmtest_clamp_field(connect_errno, 255)) << 10);
        return base + packed;
    }
};

inline PortRebindResult probe_tcp_loopback_port_release(int port)
{
    PortRebindResult result;
    result.port = port;
    int bind_fd = ::socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (bind_fd < 0) {
        result.bind_errno = errno;
    } else {
        int one = 1;
        ::setsockopt(bind_fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
        sockaddr_in addr {};
        addr.sin_family = AF_INET;
        addr.sin_port = htons(static_cast<uint16_t>(port));
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        if (::bind(bind_fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0) {
            result.bind_ok = true;
            result.bind_errno = 0;
        } else {
            result.bind_errno = errno;
        }
        ::close(bind_fd);
    }

    int conn_fd = ::socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (conn_fd < 0) {
        result.connect_errno = errno;
    } else {
        sockaddr_in addr {};
        addr.sin_family = AF_INET;
        addr.sin_port = htons(static_cast<uint16_t>(port));
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        int rc = ::connect(conn_fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr));
        if (rc == 0) {
            result.live = true;
        } else if (errno != EINPROGRESS) {
            result.connect_errno = errno;
        } else {
            pollfd pfd{conn_fd, POLLOUT, 0};
            int pr = 0;
            do {
                pr = ::poll(&pfd, 1, 500);
            } while (pr < 0 && errno == EINTR);
            if (pr == 0) {
                result.connect_errno = ETIMEDOUT;
            } else if (pr < 0) {
                result.connect_errno = errno;
            } else {
                int sock_err = 0;
                socklen_t len = sizeof(sock_err);
                if (::getsockopt(conn_fd, SOL_SOCKET, SO_ERROR, &sock_err, &len) != 0) {
                    result.connect_errno = errno;
                } else if (sock_err != 0) {
                    result.connect_errno = sock_err;
                } else {
                    result.live = true;
                }
            }
        }
        ::close(conn_fd);
    }
    return result;
}

inline bool send_all_sock(int fd, const uint8_t* data, size_t len)
{
    size_t done = 0;
    while (done < len) {
        ssize_t n = ::send(fd, data + done, len - done, MSG_NOSIGNAL);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

struct HttpResult {
    int status = 0;
    bool ok = false;
    std::string body;
};

inline std::string json_escape_text(const std::string& text)
{
    std::string out;
    out.reserve(text.size() + 2);
    for (unsigned char c : text) {
        switch (c) {
        case '"': out += "\\\""; break;
        case '\\': out += "\\\\"; break;
        case '\b': out += "\\b"; break;
        case '\f': out += "\\f"; break;
        case '\n': out += "\\n"; break;
        case '\r': out += "\\r"; break;
        case '\t': out += "\\t"; break;
        default:
            if (c < 0x20) {
                char buf[8];
                std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                out += buf;
            } else {
                out.push_back(static_cast<char>(c));
            }
        }
    }
    return out;
}

inline bool json_find_value_start(const std::string& body, const std::string& key,
                                  size_t start, size_t* value_pos)
{
    std::string needle = "\"" + key + "\"";
    size_t pos = body.find(needle, start);
    if (pos == std::string::npos) return false;
    pos += needle.size();
    while (pos < body.size() && (body[pos] == ' ' || body[pos] == '\t' ||
                                 body[pos] == '\r' || body[pos] == '\n'))
        ++pos;
    if (pos >= body.size() || body[pos] != ':') return false;
    ++pos;
    while (pos < body.size() && (body[pos] == ' ' || body[pos] == '\t' ||
                                 body[pos] == '\r' || body[pos] == '\n'))
        ++pos;
    *value_pos = pos;
    return true;
}

inline bool json_extract_string(const std::string& body, const std::string& key,
                                std::string* out, size_t start = 0)
{
    size_t pos = 0;
    if (!json_find_value_start(body, key, start, &pos)) return false;
    if (pos >= body.size() || body[pos] != '"') return false;
    ++pos;
    std::string value;
    while (pos < body.size()) {
        char c = body[pos++];
        if (c == '"') {
            if (out) *out = value;
            return true;
        }
        if (c == '\\') {
            if (pos >= body.size()) return false;
            char esc = body[pos++];
            switch (esc) {
            case '"': value.push_back('"'); break;
            case '\\': value.push_back('\\'); break;
            case '/': value.push_back('/'); break;
            case 'b': value.push_back('\b'); break;
            case 'f': value.push_back('\f'); break;
            case 'n': value.push_back('\n'); break;
            case 'r': value.push_back('\r'); break;
            case 't': value.push_back('\t'); break;
            default: value.push_back(esc); break;
            }
        } else {
            value.push_back(c);
        }
    }
    return false;
}

inline bool json_extract_int(const std::string& body, const std::string& key,
                             long long* out, size_t start = 0)
{
    size_t pos = 0;
    if (!json_find_value_start(body, key, start, &pos)) return false;
    if (pos >= body.size()) return false;
    bool neg = false;
    if (body[pos] == '-') { neg = true; ++pos; }
    if (pos >= body.size() || body[pos] < '0' || body[pos] > '9') return false;
    long long value = 0;
    while (pos < body.size() && body[pos] >= '0' && body[pos] <= '9') {
        value = value * 10 + (body[pos] - '0');
        ++pos;
    }
    if (out) *out = neg ? -value : value;
    return true;
}

inline bool json_extract_bool(const std::string& body, const std::string& key,
                              bool* out, size_t start = 0)
{
    size_t pos = 0;
    if (!json_find_value_start(body, key, start, &pos)) return false;
    if (body.compare(pos, 4, "true") == 0) { if (out) *out = true; return true; }
    if (body.compare(pos, 5, "false") == 0) { if (out) *out = false; return true; }
    return false;
}

inline bool json_extract_string_in_object(const std::string& body, const std::string& object_key,
                                          const std::string& key, std::string* out)
{
    size_t pos = 0;
    if (!json_find_value_start(body, object_key, 0, &pos)) return false;
    if (pos >= body.size() || body[pos] != '{') return false;
    size_t end = body.find('}', pos);
    if (end == std::string::npos) return false;
    return json_extract_string(body.substr(pos, end - pos + 1), key, out);
}

inline bool json_extract_int_in_object(const std::string& body, const std::string& object_key,
                                       const std::string& key, long long* out)
{
    size_t pos = 0;
    if (!json_find_value_start(body, object_key, 0, &pos)) return false;
    if (pos >= body.size() || body[pos] != '{') return false;
    size_t end = body.find('}', pos);
    if (end == std::string::npos) return false;
    return json_extract_int(body.substr(pos, end - pos + 1), key, out);
}

inline HttpResult http_loopback_request(int port, const std::string& method,
                                        const std::string& path, const std::string& token,
                                        const std::string& body,
                                        const std::map<std::string, std::string>& headers = {})
{
    HttpResult result;
    int fd = tcp_connect_loopback_raw(port, 5000);
    if (fd < 0) return result;
    std::string request = method + " " + path + " HTTP/1.1\r\n";
    request += "Host: 127.0.0.1:" + std::to_string(port) + "\r\n";
    request += "Connection: close\r\n";
    for (const auto& kv : headers)
        request += kv.first + ": " + kv.second + "\r\n";
    if (!token.empty())
        request += "Authorization: Bearer " + token + "\r\n";
    if (!body.empty()) {
        request += "Content-Type: application/json\r\n";
        request += "Content-Length: " + std::to_string(body.size()) + "\r\n";
    }
    request += "\r\n";
    request += body;
    bool sent = send_all_sock(fd, reinterpret_cast<const uint8_t*>(request.data()), request.size());
    if (!sent) { ::close(fd); return result; }
    std::string raw;
    char buf[8192];
    int64_t deadline = now_ms() + 30000;
    for (;;) {
        int64_t remain = deadline - now_ms();
        if (remain <= 0) break;
        pollfd pfd{fd, POLLIN, 0};
        int pr = ::poll(&pfd, 1, static_cast<int>(std::min<int64_t>(remain, 1000)));
        if (pr < 0 && errno == EINTR) continue;
        if (pr == 0) continue;
        if (pr < 0) break;
        ssize_t n = ::recv(fd, buf, sizeof(buf), 0);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) continue;
        if (n <= 0) break;
        raw.append(buf, static_cast<size_t>(n));
        if (raw.size() > 4 * 1024 * 1024) break;
    }
    ::close(fd);
    size_t line_end = raw.find("\r\n");
    if (line_end == std::string::npos) return result;
    std::string status_line = raw.substr(0, line_end);
    if (status_line.rfind("HTTP/", 0) != 0) return result;
    size_t sp = status_line.find(' ');
    if (sp == std::string::npos) return result;
    int status = 0;
    for (size_t i = sp + 1; i < status_line.size() && status_line[i] >= '0' && status_line[i] <= '9'; ++i)
        status = status * 10 + (status_line[i] - '0');
    size_t delim = raw.find("\r\n\r\n");
    if (status <= 0 || delim == std::string::npos) return result;
    result.status = status;
    result.body = raw.substr(delim + 4);
    result.ok = true;
    return result;
}

inline bool path_mode_is(const std::string& path, mode_t expected)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0) return false;
    return (st.st_mode & 07777) == expected;
}

inline bool recv_exact_sock(int fd, uint8_t* data, size_t len, int timeout_ms)
{
    int64_t deadline = now_ms() + timeout_ms;
    size_t done = 0;
    while (done < len) {
        int64_t remain = deadline - now_ms();
        if (remain <= 0) return false;
        pollfd pfd{fd, POLLIN, 0};
        int pr = ::poll(&pfd, 1, static_cast<int>(std::min<int64_t>(remain, 1000)));
        if (pr < 0 && errno == EINTR) continue;
        if (pr <= 0) {
            if (now_ms() >= deadline) return false;
            continue;
        }
        ssize_t n = ::recv(fd, data + done, len - done, 0);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

class Arc4 {
public:
    void init(const Bytes& key)
    {
        for (int i = 0; i < 256; ++i) s_[i] = static_cast<uint8_t>(i);
        int j = 0;
        for (int i = 0; i < 256; ++i) {
            j = (j + s_[i] + key[static_cast<size_t>(i) % key.size()]) & 0xff;
            std::swap(s_[i], s_[j]);
        }
        i_ = 0; j_ = 0;
    }
    Bytes crypt(const uint8_t* data, size_t len)
    {
        Bytes out(data, data + len);
        for (size_t n = 0; n < len; ++n) {
            i_ = (i_ + 1) & 0xff;
            j_ = (j_ + s_[i_]) & 0xff;
            std::swap(s_[i_], s_[j_]);
            out[n] ^= s_[(s_[i_] + s_[j_]) & 0xff];
        }
        return out;
    }
    Bytes crypt(const Bytes& data) { return crypt(data.data(), data.size()); }
private:
    uint8_t s_[256] {};
    int i_ = 0;
    int j_ = 0;
};

inline Bytes hmac_sha1(const Bytes& key, const Bytes& data)
{
    Bytes k = key;
    if (k.size() > 64) {
        auto h = Sha1::digest(k.data(), k.size());
        k.assign(h.begin(), h.end());
    }
    k.resize(64, 0);
    Bytes inner(64 + data.size(), 0);
    Bytes outer(64 + 20, 0);
    for (int i = 0; i < 64; ++i) {
        inner[i] = k[i] ^ 0x36;
        outer[i] = k[i] ^ 0x5c;
    }
    std::memcpy(inner.data() + 64, data.data(), data.size());
    auto ih = Sha1::digest(inner.data(), inner.size());
    std::memcpy(outer.data() + 64, ih.data(), ih.size());
    auto oh = Sha1::digest(outer.data(), outer.size());
    return Bytes(oh.begin(), oh.end());
}

class BitWriter {
public:
    std::vector<uint8_t> buf;
    uint8_t cur = 0;
    int pos = 8;
    void bit(int value)
    {
        --pos;
        if (value) cur |= static_cast<uint8_t>(1u << pos);
        if (pos == 0) {
            buf.push_back(cur);
            cur = 0;
            pos = 8;
        }
    }
    void bits(uint64_t value, int count)
    {
        for (int i = count - 1; i >= 0; --i) bit(static_cast<int>((value >> i) & 1));
    }
    Bytes flush()
    {
        if (pos != 8) {
            buf.push_back(cur);
            cur = 0;
            pos = 8;
        }
        return buf;
    }
};

inline Bytes inflate_raw(const uint8_t* data, size_t len)
{
    z_stream zs {};
    if (inflateInit2(&zs, -15) != Z_OK) fail(3);
    zs.next_in = const_cast<Bytef*>(reinterpret_cast<const Bytef*>(data));
    zs.avail_in = static_cast<uInt>(std::min<size_t>(len, 0xffffffffu));
    Bytes out;
    size_t total_in = 0;
    int rc = Z_OK;
    std::array<uint8_t, 32768> buf;
    while (rc == Z_OK || rc == Z_BUF_ERROR) {
        zs.next_out = buf.data();
        zs.avail_out = buf.size();
        rc = inflate(&zs, Z_NO_FLUSH);
        size_t produced = buf.size() - zs.avail_out;
        if (produced > 0) {
            if (out.size() + produced > 64 * 1024 * 1024) { inflateEnd(&zs); fail(3); }
            out.insert(out.end(), buf.begin(), buf.begin() + static_cast<std::ptrdiff_t>(produced));
        }
        total_in = zs.total_in;
        if (rc == Z_STREAM_END) break;
        if (zs.avail_in == 0 && produced == 0) break;
    }
    inflateEnd(&zs);
    (void)total_in;
    if (out.empty()) fail(3);
    return out;
}

}  // namespace rm

#endif
