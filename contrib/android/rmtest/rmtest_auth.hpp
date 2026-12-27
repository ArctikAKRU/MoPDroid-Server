#ifndef RMTEST_AUTH_HPP
#define RMTEST_AUTH_HPP
#include "rmtest_runtime.hpp"

namespace rm {

struct AuthAttempt {
    bool connected = false;
    bool challenge_ok = false;
    bool proof_ok = false;
    uint8_t result = 0xff;
    std::array<uint8_t, 40> session_key {};
};

inline AuthAttempt auth_attempt(int port, const std::string& account,
                                const std::string& password, int timeout_ms)
{
    AuthAttempt res;
    int fd = tcp_connect_loopback_raw(port, 3000);
    if (fd < 0) return res;
    res.connected = true;
    std::string ident = upper_ascii(account);
    Bytes req;
    append_u8(req, 0x00);
    append_u8(req, 0x00);
    append_u16le(req, static_cast<uint16_t>(30 + ident.size()));
    append_bytes(req, "WoW\0", 4);
    append_u8(req, 5); append_u8(req, 4); append_u8(req, 8);
    append_u16le(req, 18414);
    append_bytes(req, "x86\0", 4);
    append_bytes(req, "niW\0", 4);
    append_bytes(req, "SUne", 4);
    append_u32le(req, 0);
    append_u32le(req, 0);
    append_u8(req, static_cast<uint8_t>(ident.size()));
    req.insert(req.end(), ident.begin(), ident.end());
    if (!send_all_sock(fd, req.data(), req.size())) { ::close(fd); return res; }
    Bytes head(3);
    if (!recv_exact_sock(fd, head.data(), 3, timeout_ms)) { ::close(fd); return res; }
    if (head[1] != 0x00 || head[2] != 0x00) {
        res.challenge_ok = true;
        res.result = head[2];
        ::close(fd);
        return res;
    }
    Bytes data = head;
    Bytes rest(116);
    if (!recv_exact_sock(fd, rest.data(), rest.size(), timeout_ms)) { ::close(fd); return res; }
    data.insert(data.end(), rest.begin(), rest.end());
    Bytes n_wire = srp_n().to_le(32);
    Bytes B_le, salt;
    uint8_t flags = 0xff;
    bool located = false;
    for (size_t base : {size_t(3), size_t(2)}) {
        if (data.size() < base + 36) continue;
        Bytes cand_b(data.begin() + static_cast<std::ptrdiff_t>(base),
                     data.begin() + static_cast<std::ptrdiff_t>(base + 32));
        size_t glen = data[base + 32];
        if (glen != 1) continue;
        uint8_t g = data[base + 33];
        size_t nlen = data[base + 33 + glen];
        size_t off = base + 34 + glen + nlen;
        if (g != 7 || nlen != 32 || data.size() < off + 49) continue;
        Bytes cand_n(data.begin() + static_cast<std::ptrdiff_t>(base + 34 + glen),
                     data.begin() + static_cast<std::ptrdiff_t>(base + 34 + glen + 32));
        if (cand_n != n_wire) continue;
        B_le = cand_b;
        salt.assign(data.begin() + static_cast<std::ptrdiff_t>(off),
                    data.begin() + static_cast<std::ptrdiff_t>(off + 32));
        flags = data[off + 48];
        located = true;
        break;
    }
    if (!located || flags != 0) { ::close(fd); return res; }
    res.challenge_ok = true;
    BigUInt n = srp_n();
    BigUInt B = BigUInt::from_le(B_le);
    uint8_t abuf[19];
    random_bytes(abuf, sizeof(abuf));
    abuf[0] |= 1;
    BigUInt a = BigUInt::from_le(abuf, sizeof(abuf));
    BigUInt A = BigUInt::pow_mod(BigUInt(7), a, n);
    Bytes A_le = A.to_le(32);
    auto inner = Sha1::digest(upper_ascii(account) + ":" + upper_ascii(password));
    Bytes xinput = salt;
    append_bytes(xinput, inner.data(), inner.size());
    auto xdig = Sha1::digest(xinput.data(), xinput.size());
    BigUInt x = BigUInt::from_le(xdig.data(), xdig.size());
    Bytes uinput = A_le;
    append_bytes(uinput, B_le.data(), B_le.size());
    auto udig = Sha1::digest(uinput.data(), uinput.size());
    BigUInt u = BigUInt::from_le(udig.data(), udig.size());
    BigUInt v = BigUInt::pow_mod(BigUInt(7), x, n);
    BigUInt v3 = BigUInt::mul_mod(BigUInt(3), v, n);
    BigUInt diff;
    if (BigUInt::cmp(B, v3) >= 0) diff = BigUInt::sub(B, v3);
    else diff = BigUInt::mod(BigUInt::sub(BigUInt::add(B, n), v3), n);
    BigUInt exponent = BigUInt::add(a, BigUInt::mul(u, x));
    BigUInt S = BigUInt::pow_mod(diff, exponent, n);
    Bytes S_le = S.to_le(32);
    auto K = srp_interleave(S_le);
    auto Nh = Sha1::digest(n_wire.data(), n_wire.size());
    uint8_t gbyte = 7;
    auto gh = Sha1::digest(&gbyte, 1);
    std::array<uint8_t, 20> ng {};
    for (size_t i = 0; i < 20; ++i) ng[i] = Nh[i] ^ gh[i];
    auto ih = Sha1::digest(upper_ascii(account));
    Sha1 m1h;
    m1h.update(ng.data(), ng.size());
    m1h.update(ih.data(), ih.size());
    m1h.update(salt);
    m1h.update(A_le);
    m1h.update(B_le);
    m1h.update(K.data(), K.size());
    auto M1 = m1h.finish();
    Bytes proof;
    append_u8(proof, 0x01);
    append_bytes(proof, A_le.data(), A_le.size());
    append_bytes(proof, M1.data(), M1.size());
    for (int i = 0; i < 20; ++i) append_u8(proof, 0);
    append_u8(proof, 0);
    append_u8(proof, 0);
    if (!send_all_sock(fd, proof.data(), proof.size())) { ::close(fd); return res; }
    Bytes resp(2);
    if (!recv_exact_sock(fd, resp.data(), 2, timeout_ms)) { ::close(fd); return res; }
    res.result = resp[1];
    if (resp[1] != 0) { ::close(fd); return res; }
    Bytes tail(30);
    if (!recv_exact_sock(fd, tail.data(), 30, timeout_ms)) { ::close(fd); return res; }
    Sha1 sh;
    sh.update(A_le);
    sh.update(M1.data(), M1.size());
    sh.update(K.data(), K.size());
    auto expect = sh.finish();
    if (std::memcmp(tail.data(), expect.data(), 20) != 0) { ::close(fd); return res; }
    res.proof_ok = true;
    res.session_key = K;
    ::close(fd);
    return res;
}

inline std::string upsert_test_account_sql(const std::string& account,
                                           const std::string& password)
{
    Srp6Registration reg = make_srp_registration(account, password);
    return "INSERT INTO `account` (`username`,`sha_pass_hash`,`v`,`s`,`expansion`,"
           "`locked`,`failed_logins`,`online`,`sessionkey`) VALUES ('" +
           upper_ascii(account) + "','','" + reg.verifier_db_hex + "','" +
           reg.salt_db_hex + "',4,0,0,0,'') "
           "ON DUPLICATE KEY UPDATE `sha_pass_hash`='',`v`=VALUES(`v`),`s`=VALUES(`s`),"
           "`expansion`=4,`locked`=0,`failed_logins`=0,`online`=0,`sessionkey`='';\n";
}

}  // namespace rm

#endif
