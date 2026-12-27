#ifndef COMPANION_SRP6_HPP
#define COMPANION_SRP6_HPP

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <stdexcept>
#include <string>
#include <vector>

namespace companion_srp6 {

using Bytes = std::vector<uint8_t>;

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
        for (int i = 0; i < 8; ++i)
            lenbuf[7 - i] = static_cast<uint8_t>((bits >> (8 * i)) & 0xff);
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
    static std::array<uint8_t, 20> digest(const std::string& s)
    {
        return digest(s.data(), s.size());
    }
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

inline Bytes hex_decode(const std::string& hex)
{
    if (hex.size() % 2 != 0)
        throw std::runtime_error("SRP_HEX_INVALID");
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
        if (a < 0 || b < 0)
            throw std::runtime_error("SRP_HEX_INVALID");
        out.push_back(static_cast<uint8_t>((a << 4) | b));
    }
    return out;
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
        if (m.is_zero()) throw std::runtime_error("SRP_MOD_ZERO");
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
    Bytes to_le(size_t fixed = 0) const
    {
        size_t need = fixed ? fixed : (bitlen() + 7) / 8;
        Bytes out(need, 0);
        for (size_t i = 0; i < need; ++i) {
            size_t w = i / 4, b = i % 4;
            if (w < d.size())
                out[i] = static_cast<uint8_t>((d[w] >> (8 * b)) & 0xff);
        }
        return out;
    }
};

inline BigUInt srp_n()
{
    static BigUInt n = [] {
        std::string hex =
            "894B645E89E1535BBDAD5B8B290650530801B18EBFBF5E8FAB3C82872A3E9BB7";
        Bytes be = hex_decode(hex);
        std::reverse(be.begin(), be.end());
        return BigUInt::from_le(be.data(), be.size());
    }();
    return n;
}

inline std::string upper_ascii(std::string s)
{
    for (char& c : s)
        if (c >= 'a' && c <= 'z')
            c = static_cast<char>(c - 'a' + 'A');
    return s;
}

struct Registration {
    std::string salt_db_hex;
    std::string verifier_db_hex;
};

inline Registration make_registration(const std::string& account,
                                      const std::string& password,
                                      const std::string& salt_hex)
{
    Bytes salt_wire = hex_decode(salt_hex);
    if (salt_wire.size() != 32)
        throw std::runtime_error("SRP_SALT_INVALID");
    std::string user = upper_ascii(account);
    std::string pass = upper_ascii(password);
    auto inner = Sha1::digest(user + ":" + pass);
    Sha1 xh;
    xh.update(salt_wire);
    xh.update(inner.data(), inner.size());
    auto xdigest = xh.finish();
    volatile char* pass_wipe = pass.empty() ? nullptr : &pass[0];
    for (size_t i = 0; i < pass.size(); ++i)
        pass_wipe[i] = 0;
    BigUInt x = BigUInt::from_le(xdigest.data(), xdigest.size());
    BigUInt v = BigUInt::pow_mod(BigUInt(7), x, srp_n());
    Bytes v_le = v.to_le(32);
    Bytes s_le = salt_wire;
    std::reverse(v_le.begin(), v_le.end());
    std::reverse(s_le.begin(), s_le.end());
    Registration reg;
    reg.verifier_db_hex = hex_lower(v_le.data(), v_le.size());
    reg.salt_db_hex = hex_lower(s_le.data(), s_le.size());
    volatile char* wipe = pass.empty() ? nullptr : &pass[0];
    for (size_t i = 0; i < pass.size(); ++i)
        wipe[i] = 0;
    return reg;
}

}  // namespace companion_srp6

#endif
