#ifndef RMTEST_WORLD_HPP
#define RMTEST_WORLD_HPP
#include "rmtest_auth.hpp"

namespace rm {

struct WorldPacket {
    uint16_t opcode = 0;
    Bytes body;
};

struct WorldSession {
    int fd = -1;
    Arc4 recv_crypt;
    Arc4 send_crypt;
    bool crypt_enabled = false;
    int64_t login_ms = 0;

    ~WorldSession() { if (fd >= 0) ::close(fd); }

    void enable_crypt(const std::array<uint8_t, 40>& session_key)
    {
        static const uint8_t server_enc_key[16] = {
            0x08,0xF1,0x95,0x9F,0x47,0xE5,0xD2,0xDB,0xA1,0x3D,0x77,0x8F,0x3F,0x3E,0xE7,0x00};
        static const uint8_t server_dec_key[16] = {
            0x40,0xAA,0xD3,0x92,0x26,0x71,0x43,0x47,0x3A,0x31,0x08,0xA6,0xE7,0xDC,0x98,0x2A};
        Bytes K(session_key.begin(), session_key.end());
        Bytes recv_key(server_enc_key, server_enc_key + 16);
        Bytes send_key(server_dec_key, server_dec_key + 16);
        recv_crypt.init(hmac_sha1(recv_key, K));
        send_crypt.init(hmac_sha1(send_key, K));
        Bytes zeros(1024, 0);
        recv_crypt.crypt(zeros);
        send_crypt.crypt(zeros);
        crypt_enabled = true;
    }

    bool read_packet(WorldPacket& pkt, int timeout_ms)
    {
        uint8_t hdr[4];
        if (!recv_exact_sock(fd, hdr, 4, timeout_ms)) return false;
        uint16_t opcode;
        size_t size;
        if (crypt_enabled) {
            Bytes hb(hdr, hdr + 4);
            Bytes dec = recv_crypt.crypt(hb);
            uint32_t value = static_cast<uint32_t>(dec[0]) |
                             (static_cast<uint32_t>(dec[1]) << 8) |
                             (static_cast<uint32_t>(dec[2]) << 16) |
                             (static_cast<uint32_t>(dec[3]) << 24);
            opcode = static_cast<uint16_t>(value & 0x1fff);
            size = value >> 13;
        } else {
            uint16_t raw_size = static_cast<uint16_t>(hdr[0] | (hdr[1] << 8));
            opcode = static_cast<uint16_t>(hdr[2] | (hdr[3] << 8));
            if (raw_size < 2) return false;
            size = raw_size - 2;
        }
        if (size > 0x7ffff) return false;
        Bytes body(size);
        if (size && !recv_exact_sock(fd, body.data(), size, timeout_ms)) return false;
        if (opcode == 0x1568) {
            if (body.size() < 12) return false;
            Bytes raw = inflate_raw(body.data() + 12, body.size() - 12);
            if (raw.size() < 4) return false;
            pkt.opcode = static_cast<uint16_t>(get_u32le(raw, 0));
            pkt.body.assign(raw.begin() + 4, raw.end());
            return true;
        }
        pkt.opcode = opcode;
        pkt.body = std::move(body);
        return true;
    }

    bool send_packet(uint16_t opcode, const Bytes& body)
    {
        Bytes frame;
        if (!crypt_enabled) {
            append_u16le(frame, static_cast<uint16_t>(body.size() + 4));
            append_u32le(frame, opcode);
        } else {
            uint32_t value = (static_cast<uint32_t>(body.size()) << 13) |
                             (static_cast<uint32_t>(opcode) & 0x1fff);
            Bytes plain;
            append_u32le(plain, value);
            frame = send_crypt.crypt(plain);
        }
        frame.insert(frame.end(), body.begin(), body.end());
        return send_all_sock(fd, frame.data(), frame.size());
    }

    void send_time_sync(uint32_t counter)
    {
        Bytes body;
        append_u32le(body, counter);
        uint32_t ticks = static_cast<uint32_t>(now_ms() - login_ms);
        append_u32le(body, ticks);
        send_packet(0x01DB, body);
    }

    bool pump_until(uint16_t wanted, WorldPacket& out, int timeout_ms)
    {
        int64_t deadline = now_ms() + timeout_ms;
        while (now_ms() < deadline) {
            WorldPacket pkt;
            if (!read_packet(pkt, static_cast<int>(std::max<int64_t>(1, deadline - now_ms()))))
                return false;
            if (pkt.opcode == 0x1A8F && pkt.body.size() >= 4) {
                send_time_sync(get_u32le(pkt.body, 0));
                continue;
            }
            if (pkt.opcode == wanted) {
                out = std::move(pkt);
                return true;
            }
        }
        return false;
    }
};

inline bool world_handshake(WorldSession& ws, int port,
                            const std::array<uint8_t, 40>& session_key,
                            const std::string& account, int timeout_ms)
{
    ws.login_ms = now_ms();
    ws.fd = tcp_connect_loopback_raw(port, 5000);
    if (ws.fd < 0) return false;
    Bytes hdr(4);
    if (!recv_exact_sock(ws.fd, hdr.data(), 4, timeout_ms)) return false;
    uint16_t raw_size = static_cast<uint16_t>(hdr[0] | (hdr[1] << 8));
    uint16_t opcode = static_cast<uint16_t>(hdr[2] | (hdr[3] << 8));
    if (opcode != 0x4F57 || raw_size < 2) return false;
    Bytes payload(raw_size - 2);
    if (!payload.empty() && !recv_exact_sock(ws.fd, payload.data(), payload.size(), timeout_ms))
        return false;
    const std::string init_payload = "WORLD OF WARCRAFT CONNECTION - CLIENT TO SERVER";
    Bytes init;
    append_u16le(init, static_cast<uint16_t>(init_payload.size()));
    init.insert(init.end(), init_payload.begin(), init_payload.end());
    init.push_back(0);
    if (!send_all_sock(ws.fd, init.data(), init.size())) return false;
    WorldPacket challenge;
    if (!ws.read_packet(challenge, timeout_ms)) return false;
    if (challenge.opcode != 0x0949 || challenge.body.size() != 39) return false;
    Bytes server_seed(challenge.body.begin() + 35, challenge.body.begin() + 39);
    uint8_t client_seed_raw[4];
    random_bytes(client_seed_raw, 4);
    Bytes client_seed(client_seed_raw, client_seed_raw + 4);
    std::string acct = upper_ascii(account);
    Sha1 dh;
    dh.update(acct);
    uint8_t zeros4[4] = {0, 0, 0, 0};
    dh.update(zeros4, 4);
    dh.update(client_seed);
    dh.update(server_seed);
    dh.update(session_key.data(), session_key.size());
    auto digest = dh.finish();
    Bytes pkt;
    append_u32le(pkt, 0);
    append_u32le(pkt, 0);
    uint8_t b1[5] = {digest[18], digest[14], digest[3], digest[4], digest[0]};
    append_bytes(pkt, b1, 5);
    append_u32le(pkt, 1);
    append_u8(pkt, digest[11]);
    append_bytes(pkt, client_seed.data(), client_seed.size());
    uint8_t b2[6] = {digest[19], 0, 0, digest[2], digest[9], digest[12]};
    append_bytes(pkt, b2, 6);
    append_u64le(pkt, 0);
    append_u32le(pkt, 0);
    uint8_t b3[4] = {digest[16], digest[5], digest[6], digest[8]};
    append_bytes(pkt, b3, 4);
    append_u16le(pkt, 18414);
    uint8_t b4[6] = {digest[17], digest[7], digest[13], digest[15], digest[1], digest[10]};
    append_bytes(pkt, b4, 6);
    append_u32le(pkt, 4);
    append_u32le(pkt, 0);
    BitWriter bw;
    bw.bit(0);
    bw.bits(acct.size(), 11);
    Bytes tail = bw.flush();
    pkt.insert(pkt.end(), tail.begin(), tail.end());
    pkt.insert(pkt.end(), acct.begin(), acct.end());
    Bytes frame;
    append_u16le(frame, static_cast<uint16_t>(pkt.size() + 4));
    append_u32le(frame, 0x00B2);
    frame.insert(frame.end(), pkt.begin(), pkt.end());
    if (!send_all_sock(ws.fd, frame.data(), frame.size())) return false;
    ws.enable_crypt(session_key);
    bool auth_ok = false;
    for (int i = 0; i < 10; ++i) {
        WorldPacket p;
        if (!ws.read_packet(p, timeout_ms)) return false;
        if (p.opcode == 0x0ABA) {
            if (p.body.empty() || (p.body[0] & 0x80) == 0) return false;
            auth_ok = true;
            break;
        }
    }
    return auth_ok;
}

inline bool world_char_enum(WorldSession& ws, int timeout_ms)
{
    if (!ws.send_packet(0x00E0, Bytes{})) return false;
    WorldPacket pkt;
    return ws.pump_until(0x11C3, pkt, timeout_ms);
}

inline int world_char_create(WorldSession& ws, const std::string& name, int timeout_ms)
{
    Bytes body;
    append_u8(body, 0);
    append_u8(body, 0);
    append_u8(body, 1);
    append_u8(body, 0);
    append_u8(body, 0);
    append_u8(body, 2);
    append_u8(body, 0);
    append_u8(body, 0);
    append_u8(body, 0);
    BitWriter bw;
    bw.bits(name.size(), 6);
    bw.bit(0);
    Bytes nm = bw.flush();
    body.insert(body.end(), nm.begin(), nm.end());
    body.insert(body.end(), name.begin(), name.end());
    if (!ws.send_packet(0x0F1D, body)) return -1;
    int64_t deadline = now_ms() + timeout_ms;
    while (now_ms() < deadline) {
        WorldPacket pkt;
        if (!ws.read_packet(pkt, static_cast<int>(std::max<int64_t>(1, deadline - now_ms()))))
            return -1;
        if (pkt.opcode == 0x1A8F && pkt.body.size() >= 4) {
            ws.send_time_sync(get_u32le(pkt.body, 0));
            continue;
        }
        if (pkt.opcode == 0x1CAA && !pkt.body.empty())
            return pkt.body[0];
    }
    return -1;
}

inline uint64_t encode_packed_guid(uint64_t guid, Bytes& out)
{
    uint8_t b[8];
    for (int i = 0; i < 8; ++i) b[i] = static_cast<uint8_t>((guid >> (8 * i)) & 0xff);
    const int mask_order[8] = {1, 4, 7, 3, 2, 6, 5, 0};
    const int byte_order[8] = {5, 1, 0, 6, 2, 4, 7, 3};
    BitWriter bw;
    for (int off : mask_order) bw.bit(b[off] != 0);
    Bytes mask = bw.flush();
    out.insert(out.end(), mask.begin(), mask.end());
    for (int off : byte_order) {
        if (b[off]) out.push_back(static_cast<uint8_t>(b[off] ^ 1));
    }
    return guid;
}

inline bool world_player_login(WorldSession& ws, uint64_t guid, int timeout_ms,
                               long long& map_id)
{
    uint64_t raw = (static_cast<uint64_t>(0x070) << 52) | (guid & 0xFFFFFFFFFFFFULL);
    Bytes body;
    append_u32le(body, 0);
    encode_packed_guid(raw, body);
    if (!ws.send_packet(0x158F, body)) return false;
    WorldPacket pkt;
    if (!ws.pump_until(0x1C0F, pkt, timeout_ms)) return false;
    if (pkt.body.size() < 20) return false;
    map_id = static_cast<long long>(get_u32le(pkt.body, 12));
    return true;
}

inline long long query_account_id(Suite& s, const std::string& account)
{
    std::string v = query_one(s, "auth",
        "SELECT `id` FROM `account` WHERE `username`='" + upper_ascii(account) + "';", 15000);
    return std::atoll(v.c_str());
}

inline long long query_character_guid(Suite& s, long long account_id,
                                      const std::string& name)
{
    std::string v = query_one(s, "characters",
        "SELECT `guid` FROM `characters` WHERE `name`='" + name +
        "' AND `account`=" + std::to_string(account_id) + ";", 15000);
    return std::atoll(v.c_str());
}

inline std::string wait_character_guid(Suite& s, long long account_id,
                                       const std::string& name, int timeout_ms)
{
    int64_t deadline = now_ms() + timeout_ms;
    for (;;) {
        ProcResult r = run_sql(s, "characters",
            "SELECT `guid` FROM `characters` WHERE `name`='" + name +
            "' AND `account`=" + std::to_string(account_id) + " LIMIT 1;", "", 10000);
        if (!r.timed_out && r.exit_code == 0) {
            std::string v = trim(r.out);
            size_t nl = v.find('\n');
            if (nl != std::string::npos) v = trim(v.substr(0, nl));
            if (!v.empty()) return v;
        }
        if (now_ms() >= deadline) return {};
        ::usleep(500000);
    }
}

}  // namespace rm

#endif
