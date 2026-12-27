#pragma once
// Shared build-18414 game-data manifest validation for native companion helpers.
#include <algorithm>
#include <array>
#include <cctype>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <filesystem>
#include <iomanip>
#include <map>
#include <set>
#include <sstream>
#include <string>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>
#include <vector>

namespace companion_game_data {
namespace fs = std::filesystem;

struct Error {
    std::string code;
};

[[noreturn]] static void gd_fail(const char* code)
{
    throw Error{code};
}

inline std::string read_safe_file(const fs::path& path, size_t limit,
                                  const char* error_code)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0)
        gd_fail(error_code);
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode) ||
        st.st_size < 0 || static_cast<size_t>(st.st_size) > limit)
        gd_fail(error_code);
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0)
        gd_fail(error_code);
    std::string out;
    out.resize(static_cast<size_t>(st.st_size));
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

inline std::string sha256_bytes(const std::string& data)
{
    Sha256 hash;
    hash.update(reinterpret_cast<const uint8_t*>(data.data()), data.size());
    return hash.final_hex();
}

struct Json {
    enum class Type { Null, Bool, Int, String, Array, Object };
    Type type = Type::Null;
    bool boolean = false;
    int64_t integer = 0;
    std::string text;
    std::vector<Json> array;
    std::map<std::string, Json> object;
};

struct JsonParseError {};

class JsonParser {
public:
    explicit JsonParser(const std::string& input) : input_(input) {}

    Json parse_document()
    {
        skip_ws();
        Json value = parse_value(0);
        skip_ws();
        if (pos_ != input_.size())
            throw JsonParseError{};
        return value;
    }

private:
    void skip_ws()
    {
        while (pos_ < input_.size() &&
               (input_[pos_] == ' ' || input_[pos_] == '\t' ||
                input_[pos_] == '\r' || input_[pos_] == '\n'))
            ++pos_;
    }

    char peek() const
    {
        if (pos_ >= input_.size())
            throw JsonParseError{};
        return input_[pos_];
    }

    void expect(char c)
    {
        if (pos_ >= input_.size() || input_[pos_] != c)
            throw JsonParseError{};
        ++pos_;
    }

    static void append_utf8(std::string& out, uint32_t cp)
    {
        if (cp <= 0x7f) {
            out.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7ff) {
            out.push_back(static_cast<char>(0xc0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3f)));
        } else if (cp <= 0xffff) {
            out.push_back(static_cast<char>(0xe0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3f)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3f)));
        } else {
            out.push_back(static_cast<char>(0xf0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3f)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3f)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3f)));
        }
    }

    uint32_t parse_hex4()
    {
        if (pos_ + 4 > input_.size())
            throw JsonParseError{};
        uint32_t value = 0;
        for (int i = 0; i < 4; ++i) {
            char c = input_[pos_++];
            value <<= 4;
            if (c >= '0' && c <= '9')
                value |= static_cast<uint32_t>(c - '0');
            else if (c >= 'a' && c <= 'f')
                value |= static_cast<uint32_t>(c - 'a' + 10);
            else if (c >= 'A' && c <= 'F')
                value |= static_cast<uint32_t>(c - 'A' + 10);
            else
                throw JsonParseError{};
        }
        return value;
    }

    std::string parse_string()
    {
        expect('"');
        std::string out;
        for (;;) {
            if (pos_ >= input_.size())
                throw JsonParseError{};
            unsigned char c = static_cast<unsigned char>(input_[pos_++]);
            if (c == '"')
                return out;
            if (c < 0x20)
                throw JsonParseError{};
            if (c != '\\') {
                out.push_back(static_cast<char>(c));
                continue;
            }
            char esc = peek();
            ++pos_;
            switch (esc) {
            case '"': out.push_back('"'); break;
            case '\\': out.push_back('\\'); break;
            case '/': out.push_back('/'); break;
            case 'b': out.push_back('\b'); break;
            case 'f': out.push_back('\f'); break;
            case 'n': out.push_back('\n'); break;
            case 'r': out.push_back('\r'); break;
            case 't': out.push_back('\t'); break;
            case 'u': {
                uint32_t cp = parse_hex4();
                if (cp >= 0xd800 && cp <= 0xdbff) {
                    if (pos_ + 2 > input_.size() || input_[pos_] != '\\' ||
                        input_[pos_ + 1] != 'u')
                        throw JsonParseError{};
                    pos_ += 2;
                    uint32_t low = parse_hex4();
                    if (low < 0xdc00 || low > 0xdfff)
                        throw JsonParseError{};
                    cp = 0x10000 + ((cp - 0xd800) << 10) + (low - 0xdc00);
                } else if (cp >= 0xdc00 && cp <= 0xdfff) {
                    throw JsonParseError{};
                }
                append_utf8(out, cp);
                break;
            }
            default:
                throw JsonParseError{};
            }
        }
    }

    Json parse_number()
    {
        size_t start = pos_;
        bool negative = false;
        if (pos_ < input_.size() && input_[pos_] == '-') {
            negative = true;
            ++pos_;
        }
        if (pos_ >= input_.size() || !std::isdigit(static_cast<unsigned char>(input_[pos_])))
            throw JsonParseError{};
        if (input_[pos_] == '0') {
            ++pos_;
            if (pos_ < input_.size() &&
                std::isdigit(static_cast<unsigned char>(input_[pos_])))
                throw JsonParseError{};
        } else {
            while (pos_ < input_.size() &&
                   std::isdigit(static_cast<unsigned char>(input_[pos_])))
                ++pos_;
        }
        if (pos_ < input_.size() &&
            (input_[pos_] == '.' || input_[pos_] == 'e' || input_[pos_] == 'E'))
            throw JsonParseError{};
        uint64_t value = 0;
        size_t i = start + (negative ? 1 : 0);
        for (; i < pos_; ++i) {
            uint64_t digit = static_cast<uint64_t>(input_[i] - '0');
            if (value > (UINT64_MAX - digit) / 10)
                throw JsonParseError{};
            value = value * 10 + digit;
        }
        if (negative ? value > static_cast<uint64_t>(INT64_MAX) + 1
                     : value > static_cast<uint64_t>(INT64_MAX))
            throw JsonParseError{};
        Json result;
        result.type = Json::Type::Int;
        if (negative)
            result.integer = value == static_cast<uint64_t>(INT64_MAX) + 1
                                 ? INT64_MIN
                                 : -static_cast<int64_t>(value);
        else
            result.integer = static_cast<int64_t>(value);
        return result;
    }

    Json parse_value(int depth)
    {
        if (depth > 64)
            throw JsonParseError{};
        skip_ws();
        char c = peek();
        if (c == '"') {
            Json result;
            result.type = Json::Type::String;
            result.text = parse_string();
            return result;
        }
        if (c == '{') {
            ++pos_;
            Json result;
            result.type = Json::Type::Object;
            skip_ws();
            if (peek() == '}') {
                ++pos_;
                return result;
            }
            for (;;) {
                skip_ws();
                std::string key = parse_string();
                skip_ws();
                expect(':');
                Json value = parse_value(depth + 1);
                if (result.object.count(key))
                    throw JsonParseError{};
                result.object.emplace(std::move(key), std::move(value));
                skip_ws();
                char sep = peek();
                ++pos_;
                if (sep == '}')
                    break;
                if (sep != ',')
                    throw JsonParseError{};
            }
            return result;
        }
        if (c == '[') {
            ++pos_;
            Json result;
            result.type = Json::Type::Array;
            skip_ws();
            if (peek() == ']') {
                ++pos_;
                return result;
            }
            for (;;) {
                result.array.push_back(parse_value(depth + 1));
                skip_ws();
                char sep = peek();
                ++pos_;
                if (sep == ']')
                    break;
                if (sep != ',')
                    throw JsonParseError{};
            }
            return result;
        }
        if (c == 't' || c == 'f' || c == 'n') {
            auto parse_literal = [&](const char* word, Json::Type type, bool bool_val) {
                size_t len = std::strlen(word);
                if (input_.compare(pos_, len, word) != 0)
                    throw JsonParseError{};
                pos_ += len;
                Json result;
                result.type = type;
                result.boolean = bool_val;
                return result;
            };
            if (c == 't') return parse_literal("true", Json::Type::Bool, true);
            if (c == 'f') return parse_literal("false", Json::Type::Bool, false);
            return parse_literal("null", Json::Type::Null, false);
        }
        if (c == '-' || std::isdigit(static_cast<unsigned char>(c)))
            return parse_number();
        throw JsonParseError{};
    }

    const std::string& input_;
    size_t pos_ = 0;
};

inline void decode_utf8(const std::string& text, size_t& pos, uint32_t& cp)
{
    unsigned char b0 = static_cast<unsigned char>(text[pos++]);
    if (b0 < 0x80) {
        cp = b0;
        return;
    }
    int extra = 0;
    uint32_t min_value = 0;
    if ((b0 & 0xe0) == 0xc0) { cp = b0 & 0x1f; extra = 1; min_value = 0x80; }
    else if ((b0 & 0xf0) == 0xe0) { cp = b0 & 0x0f; extra = 2; min_value = 0x800; }
    else if ((b0 & 0xf8) == 0xf0) { cp = b0 & 0x07; extra = 3; min_value = 0x10000; }
    else gd_fail("GAME_DATA_MANIFEST_INVALID");
    if (pos + static_cast<size_t>(extra) > text.size())
        gd_fail("GAME_DATA_MANIFEST_INVALID");
    for (int i = 0; i < extra; ++i) {
        unsigned char bx = static_cast<unsigned char>(text[pos++]);
        if ((bx & 0xc0) != 0x80)
            gd_fail("GAME_DATA_MANIFEST_INVALID");
        cp = (cp << 6) | (bx & 0x3f);
    }
    if (cp < min_value || cp > 0x10ffff || (cp >= 0xd800 && cp <= 0xdfff))
        gd_fail("GAME_DATA_MANIFEST_INVALID");
}

inline void emit_json_string(const std::string& text, std::string& out)
{
    static const char* hex = "0123456789abcdef";
    out.push_back('"');
    size_t pos = 0;
    while (pos < text.size()) {
        uint32_t cp = 0;
        decode_utf8(text, pos, cp);
        switch (cp) {
        case '"': out += "\\\""; break;
        case '\\': out += "\\\\"; break;
        case '\b': out += "\\b"; break;
        case '\f': out += "\\f"; break;
        case '\n': out += "\\n"; break;
        case '\r': out += "\\r"; break;
        case '\t': out += "\\t"; break;
        default:
            if (cp < 0x20) {
                out += "\\u00";
                out.push_back(hex[(cp >> 4) & 0xf]);
                out.push_back(hex[cp & 0xf]);
            } else if (cp < 0x7f) {
                out.push_back(static_cast<char>(cp));
            } else if (cp <= 0xffff) {
                out += "\\u";
                for (int shift = 12; shift >= 0; shift -= 4)
                    out.push_back(hex[(cp >> shift) & 0xf]);
            } else {
                uint32_t v = cp - 0x10000;
                uint32_t high = 0xd800 + (v >> 10);
                uint32_t low = 0xdc00 + (v & 0x3ff);
                out += "\\u";
                for (int shift = 12; shift >= 0; shift -= 4)
                    out.push_back(hex[(high >> shift) & 0xf]);
                out += "\\u";
                for (int shift = 12; shift >= 0; shift -= 4)
                    out.push_back(hex[(low >> shift) & 0xf]);
            }
            break;
        }
    }
    out.push_back('"');
}

inline void emit_canonical_json(const Json& value, std::string& out)
{
    switch (value.type) {
    case Json::Type::Null:
        out += "null";
        break;
    case Json::Type::Bool:
        out += value.boolean ? "true" : "false";
        break;
    case Json::Type::Int:
        out += std::to_string(value.integer);
        break;
    case Json::Type::String:
        emit_json_string(value.text, out);
        break;
    case Json::Type::Array:
        out.push_back('[');
        for (size_t i = 0; i < value.array.size(); ++i) {
            if (i)
                out.push_back(',');
            emit_canonical_json(value.array[i], out);
        }
        out.push_back(']');
        break;
    case Json::Type::Object:
        out.push_back('{');
        {
            bool first = true;
            for (const auto& kv : value.object) {
                if (!first)
                    out.push_back(',');
                first = false;
                emit_json_string(kv.first, out);
                out.push_back(':');
                emit_canonical_json(kv.second, out);
            }
        }
        out.push_back('}');
        break;
    }
}

inline Json parse_json_file(const fs::path& path, const char* error_code)
{
    struct stat st {};
    if (::lstat(path.c_str(), &st) != 0)
        gd_fail(error_code);
    if (S_ISLNK(st.st_mode) || !S_ISREG(st.st_mode))
        gd_fail(error_code);
    std::string raw = read_safe_file(path, 64 * 1024 * 1024, error_code);
    try {
        JsonParser parser(raw);
        return parser.parse_document();
    } catch (const JsonParseError&) {
        gd_fail(error_code);
    }
}

inline const Json& json_member(const Json& obj, const char* key, const char* error_code)
{
    if (obj.type != Json::Type::Object)
        gd_fail(error_code);
    auto it = obj.object.find(key);
    if (it == obj.object.end())
        gd_fail(error_code);
    return it->second;
}

inline bool has_exact_keys(const Json& obj, std::initializer_list<const char*> keys)
{
    if (obj.type != Json::Type::Object || obj.object.size() != keys.size())
        return false;
    for (const char* key : keys) {
        if (!obj.object.count(key))
            return false;
    }
    return true;
}

inline const std::vector<std::string>& required_roots()
{
    static const std::vector<std::string> roots = {
        "dbc", "maps", "vmaps", "mmaps", "cameras"
    };
    return roots;
}

inline bool is_required_root(const std::string& name)
{
    return std::find(required_roots().begin(), required_roots().end(), name) !=
           required_roots().end();
}

inline bool valid_manifest_path(const std::string& path, bool* bad)
{
    if (bad)
        *bad = false;
    if (path.empty() || path.size() > 4096 || path[0] == '/' || path.back() == '/')
        return false;
    if (path.find('\\') != std::string::npos)
        return false;
    for (unsigned char c : path) {
        if (c < 0x20 || c == 0x7f || c >= 0x80) {
            if (bad) *bad = true;
            return false;
        }
    }
    size_t start = 0;
    size_t parts = 0;
    for (;;) {
        size_t slash = path.find('/', start);
        std::string part = slash == std::string::npos
                               ? path.substr(start)
                               : path.substr(start, slash - start);
        if (part.empty() || part == "." || part == ".." || part.size() > 255)
            return false;
        if (parts == 0 && !is_required_root(part))
            return false;
        ++parts;
        if (slash == std::string::npos)
            break;
        start = slash + 1;
        if (start >= path.size())
            return false;
    }
    return true;
}

inline bool valid_locale(const std::string& locale)
{
    return locale.size() == 4 &&
           locale[0] >= 'a' && locale[0] <= 'z' &&
           locale[1] >= 'a' && locale[1] <= 'z' &&
           locale[2] >= 'A' && locale[2] <= 'Z' &&
           locale[3] >= 'A' && locale[3] <= 'Z';
}

inline bool valid_sha256(const std::string& digest)
{
    if (digest.size() != 64)
        return false;
    for (char c : digest) {
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')))
            return false;
    }
    return true;
}

inline std::string lower_ascii(std::string text)
{
    for (char& c : text) {
        if (c >= 'A' && c <= 'Z')
            c = static_cast<char>(c - 'A' + 'a');
    }
    return text;
}

inline std::string path_suffix_lower(const std::string& path)
{
    size_t slash = path.rfind('/');
    size_t dot = path.rfind('.');
    if (dot == std::string::npos || (slash != std::string::npos && dot < slash))
        return {};
    return lower_ascii(path.substr(dot));
}

struct ManifestEntry {
    std::string path;
    uint64_t size = 0;
    std::string sha256;
};

struct GameManifest {
    int64_t build = 0;
    std::string locale;
    std::vector<ManifestEntry> files;
    std::string digest;
};

inline void validate_manifest_root(const Json& root, GameManifest& manifest)
{
    const char* error = "GAME_DATA_MANIFEST_INVALID";
    if (!has_exact_keys(root, {"schema", "build", "locale", "generator", "roots",
                               "coverage", "files"}))
        gd_fail(error);
    const Json& schema = json_member(root, "schema", error);
    if (schema.type != Json::Type::String || schema.text != "loa-game-data-manifest/v1")
        gd_fail(error);
    const Json& build = json_member(root, "build", error);
    if (build.type != Json::Type::Int || build.integer != 18414)
        gd_fail(error);
    const Json& locale = json_member(root, "locale", error);
    if (locale.type != Json::Type::String || !valid_locale(locale.text))
        gd_fail(error);
    const Json& generator = json_member(root, "generator", error);
    if (generator.type != Json::Type::Object)
        gd_fail(error);
    const Json& source = json_member(generator, "source", error);
    if (source.type != Json::Type::String)
        gd_fail(error);
    bool nonblank = false;
    for (unsigned char c : source.text) {
        if (!std::isspace(c)) {
            nonblank = true;
            break;
        }
    }
    if (!nonblank)
        gd_fail(error);
    const Json& roots = json_member(root, "roots", error);
    if (roots.type != Json::Type::Array || roots.array.size() != required_roots().size())
        gd_fail(error);
    for (size_t i = 0; i < required_roots().size(); ++i) {
        if (roots.array[i].type != Json::Type::String ||
            roots.array[i].text != required_roots()[i])
            gd_fail(error);
    }
    const Json& files = json_member(root, "files", error);
    if (files.type != Json::Type::Array || files.array.empty())
        gd_fail(error);
    std::set<std::string> seen;
    std::set<std::string> folded;
    std::map<std::string, uint64_t> counts;
    std::string previous;
    bool first = true;
    manifest.files.clear();
    manifest.files.reserve(files.array.size());
    for (const Json& item : files.array) {
        if (!has_exact_keys(item, {"path", "size", "sha256"}))
            gd_fail(error);
        const Json& path = json_member(item, "path", error);
        const Json& size = json_member(item, "size", error);
        const Json& sha = json_member(item, "sha256", error);
        if (path.type != Json::Type::String || size.type != Json::Type::Int ||
            sha.type != Json::Type::String)
            gd_fail(error);
        if (!valid_manifest_path(path.text, nullptr))
            gd_fail(error);
        if (seen.count(path.text))
            gd_fail(error);
        std::string key = lower_ascii(path.text);
        if (folded.count(key))
            gd_fail(error);
        seen.insert(path.text);
        folded.insert(key);
        if (!first && !(previous < path.text))
            gd_fail(error);
        previous = path.text;
        first = false;
        if (size.integer < 0)
            gd_fail(error);
        if (size.integer == 0 && path_suffix_lower(path.text) != ".dbc")
            gd_fail(error);
        if (!valid_sha256(sha.text))
            gd_fail(error);
        std::string root_name = path.text.substr(0, path.text.find('/'));
        ++counts[root_name];
        ManifestEntry entry;
        entry.path = path.text;
        entry.size = static_cast<uint64_t>(size.integer);
        entry.sha256 = sha.text;
        manifest.files.push_back(std::move(entry));
    }
    const Json& coverage = json_member(root, "coverage", error);
    if (coverage.type != Json::Type::Object ||
        coverage.object.size() != required_roots().size())
        gd_fail(error);
    for (const std::string& root_name : required_roots()) {
        auto it = coverage.object.find(root_name);
        if (it == coverage.object.end() || it->second.type != Json::Type::Int ||
            it->second.integer < 0 ||
            static_cast<uint64_t>(it->second.integer) != counts[root_name])
            gd_fail(error);
    }
    manifest.build = build.integer;
    manifest.locale = locale.text;
    std::string canonical;
    emit_canonical_json(root, canonical);
    manifest.digest = sha256_bytes(canonical);
}

inline uint32_t le32(const std::vector<uint8_t>& data, size_t offset)
{
    return static_cast<uint32_t>(data[offset]) |
           (static_cast<uint32_t>(data[offset + 1]) << 8) |
           (static_cast<uint32_t>(data[offset + 2]) << 16) |
           (static_cast<uint32_t>(data[offset + 3]) << 24);
}

inline void validate_data_format(const std::string& rel, const std::vector<uint8_t>& header,
                                 uint64_t size)
{
    const char* error = "GAME_DATA_FORMAT_INVALID";
    std::string suffix = path_suffix_lower(rel);
    if (suffix != ".dbc" && suffix != ".db2")
        return;
    if (size == 0 && suffix == ".dbc")
        return;
    if (suffix == ".dbc") {
        if (header.size() < 20 || std::memcmp(header.data(), "WDBC", 4) != 0)
            gd_fail(error);
        uint64_t count = le32(header, 4), fields = le32(header, 8);
        uint64_t record = le32(header, 12), strings = le32(header, 16);
        if (fields == 0 || record == 0)
            gd_fail(error);
        if (size != 20 + count * record + strings)
            gd_fail(error);
        return;
    }
    if (header.size() < 32 || std::memcmp(header.data(), "WDB2", 4) != 0)
        gd_fail(error);
    uint64_t count = le32(header, 4), fields = le32(header, 8);
    uint64_t record = le32(header, 12), strings = le32(header, 16);
    uint64_t build = le32(header, 24);
    if (fields == 0 || record == 0)
        gd_fail(error);
    uint64_t header_size = 32;
    uint64_t index_size = 0;
    if (build > 12880) {
        if (header.size() < 48)
            gd_fail(error);
        uint64_t min_index = le32(header, 32), max_index = le32(header, 36);
        header_size = 48;
        if (max_index != 0) {
            if (max_index < min_index)
                gd_fail(error);
            index_size = (max_index - min_index + 1) * 6;
        }
    }
    if (size != header_size + index_size + count * record + strings)
        gd_fail(error);
}

inline void check_game_dir(const fs::path& dir)
{
    struct stat st {};
    if (::lstat(dir.c_str(), &st) != 0)
        gd_fail("GAME_DATA_MISSING");
    if (S_ISLNK(st.st_mode) || !S_ISDIR(st.st_mode))
        gd_fail("GAME_DATA_UNSAFE");
}

inline fs::path resolve_game_file(const fs::path& root, const std::string& rel)
{
    fs::path current = root;
    size_t start = 0;
    while (start <= rel.size()) {
        size_t slash = rel.find('/', start);
        std::string part = slash == std::string::npos
                               ? rel.substr(start)
                               : rel.substr(start, slash - start);
        if (part.empty())
            gd_fail("GAME_DATA_UNSAFE");
        current /= part;
        struct stat st {};
        if (::lstat(current.c_str(), &st) != 0)
            gd_fail("GAME_DATA_MISSING");
        bool last = slash == std::string::npos;
        if (S_ISLNK(st.st_mode) || (last ? !S_ISREG(st.st_mode) : !S_ISDIR(st.st_mode)))
            gd_fail("GAME_DATA_UNSAFE");
        if (last)
            return current;
        start = slash + 1;
    }
    gd_fail("GAME_DATA_UNSAFE");
}

inline void verify_one_game_file(const fs::path& path, const ManifestEntry& entry,
                                 const std::string& placeholder_sha)
{
    int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0)
        gd_fail("GAME_DATA_MISSING");
    struct stat st {};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        ::close(fd);
        gd_fail("GAME_DATA_UNSAFE");
    }
    Sha256 hasher;
    std::vector<uint8_t> header;
    header.reserve(48);
    char buffer[1024 * 1024];
    uint64_t total = 0;
    for (;;) {
        ssize_t n = ::read(fd, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0) {
            ::close(fd);
            gd_fail("GAME_DATA_MISSING");
        }
        if (n == 0)
            break;
        hasher.update(reinterpret_cast<const uint8_t*>(buffer), static_cast<size_t>(n));
        if (header.size() < 48) {
            size_t take = std::min(static_cast<size_t>(48) - header.size(),
                                   static_cast<size_t>(n));
            header.insert(header.end(), reinterpret_cast<uint8_t*>(buffer),
                          reinterpret_cast<uint8_t*>(buffer) + take);
        }
        total += static_cast<uint64_t>(n);
    }
    ::close(fd);
    if (total != entry.size || hasher.final_hex() != entry.sha256)
        gd_fail("GAME_DATA_HASH_MISMATCH");
    validate_data_format(entry.path, header, total);
    std::string root_name = entry.path.substr(0, entry.path.find('/'));
    if ((root_name == "maps" || root_name == "mmaps" || root_name == "vmaps") &&
        entry.sha256 == placeholder_sha)
        gd_fail("GAME_DATA_PLACEHOLDER");
}

inline void scan_extra_game_files(const fs::path& dir, const std::string& rel_prefix,
                                  const std::set<std::string>& expected)
{
    std::error_code ec;
    fs::directory_iterator it(dir, ec);
    if (ec)
        gd_fail("GAME_DATA_UNSAFE");
    for (const auto& entry : it) {
        std::string name = entry.path().filename().string();
        if (name.empty() || name == "." || name == "..")
            gd_fail("GAME_DATA_UNSAFE");
        std::string rel = rel_prefix + "/" + name;
        fs::file_status status = entry.symlink_status(ec);
        if (ec)
            gd_fail("GAME_DATA_UNSAFE");
        if (fs::is_symlink(status))
            gd_fail("GAME_DATA_UNSAFE");
        if (fs::is_directory(status)) {
            scan_extra_game_files(entry.path(), rel, expected);
        } else if (fs::is_regular_file(status)) {
            if (!expected.count(rel))
                gd_fail("GAME_DATA_EXTRA_FILE");
        } else {
            gd_fail("GAME_DATA_UNSAFE");
        }
    }
}

inline std::string staged_marker_text(const GameManifest& manifest)
{
    Json marker;
    marker.type = Json::Type::Object;
    Json schema;
    schema.type = Json::Type::String;
    schema.text = "loa-game-data-staged/v1";
    marker.object.emplace("schema", schema);
    Json sha;
    sha.type = Json::Type::String;
    sha.text = manifest.digest;
    marker.object.emplace("manifest_sha256", sha);
    Json build;
    build.type = Json::Type::Int;
    build.integer = manifest.build;
    marker.object.emplace("build", build);
    Json locale;
    locale.type = Json::Type::String;
    locale.text = manifest.locale;
    marker.object.emplace("locale", locale);
    Json files;
    files.type = Json::Type::Int;
    files.integer = static_cast<int64_t>(manifest.files.size());
    marker.object.emplace("files", files);
    std::string canonical;
    emit_canonical_json(marker, canonical);
    return canonical + "\n";
}

inline std::string placeholder_sha256()
{
    return sha256_bytes(std::string(256, '\0'));
}

inline std::string terrain_expected_hash(const std::set<std::string>& map_paths)
{
    Sha256 hash;
    for (const std::string& path : map_paths) {
        hash.update(reinterpret_cast<const uint8_t*>(path.data()), path.size());
        const char newline = '\n';
        hash.update(reinterpret_cast<const uint8_t*>(&newline), 1);
    }
    return hash.final_hex();
}

inline const char* terrain_sidecar_path()
{
    return "dbc/terrain-coverage.json";
}

// True when the manifest lists the sidecar; fails when it is required but absent.
inline bool terrain_sidecar_listed(const GameManifest& manifest,
                                   bool require_terrain_coverage)
{
    for (const ManifestEntry& entry : manifest.files) {
        if (entry.path == terrain_sidecar_path())
            return true;
    }
    if (require_terrain_coverage)
        gd_fail("TERRAIN_SOURCE_MISSING");
    return false;
}

inline void validate_terrain_sidecar(const Json& sidecar,
                                     const GameManifest& manifest)
{
    const char* error = "TERRAIN_SIDECAR_MISMATCH";
    if (!has_exact_keys(sidecar, {"schema", "target_build", "header_build",
                                  "expected_tiles", "present_tiles", "maps_expected",
                                  "maps_present", "expected_tiles_sha256", "result",
                                  "build_override"}))
        gd_fail(error);
    const Json& schema = json_member(sidecar, "schema", error);
    const Json& target = json_member(sidecar, "target_build", error);
    const Json& header = json_member(sidecar, "header_build", error);
    const Json& expected = json_member(sidecar, "expected_tiles", error);
    const Json& present_tiles = json_member(sidecar, "present_tiles", error);
    const Json& maps_expected = json_member(sidecar, "maps_expected", error);
    const Json& maps_present = json_member(sidecar, "maps_present", error);
    const Json& expected_sha = json_member(sidecar, "expected_tiles_sha256", error);
    const Json& result = json_member(sidecar, "result", error);
    const Json& override_flag = json_member(sidecar, "build_override", error);
    if (schema.type != Json::Type::String || schema.text != "loa-terrain-coverage/v1" ||
        result.type != Json::Type::String || result.text != "pass" ||
        target.type != Json::Type::Int || target.integer != manifest.build ||
        expected_sha.type != Json::Type::String ||
        (header.type != Json::Type::Null &&
         (header.type != Json::Type::Int || header.integer <= 0)) ||
        expected.type != Json::Type::Int || expected.integer < 0 ||
        present_tiles.type != Json::Type::Int || present_tiles.integer < 0 ||
        maps_expected.type != Json::Type::Int || maps_expected.integer < 0 ||
        maps_present.type != Json::Type::Int || maps_present.integer < 0 ||
        override_flag.type != Json::Type::Bool)
        gd_fail(error);

    std::set<std::string> map_paths;
    std::set<std::string> map_ids;
    uint64_t maps_count = 0;
    for (const ManifestEntry& entry : manifest.files) {
        if (entry.path.rfind("maps/", 0) != 0 ||
            entry.path.size() < 4 ||
            entry.path.compare(entry.path.size() - 4, 4, ".map") != 0)
            continue;
        map_paths.insert(entry.path);
        const std::string base = entry.path.substr(5);
        const size_t underscore = base.find('_');
        if (underscore != std::string::npos)
            map_ids.insert(base.substr(0, underscore));
        ++maps_count;
    }
    if (static_cast<uint64_t>(expected.integer) != map_paths.size() ||
        static_cast<uint64_t>(present_tiles.integer) != map_paths.size() ||
        maps_count != map_paths.size() ||
        static_cast<uint64_t>(maps_expected.integer) != map_ids.size() ||
        static_cast<uint64_t>(maps_present.integer) != map_ids.size() ||
        expected_sha.text != terrain_expected_hash(map_paths))
        gd_fail(error);
    const bool override_needed =
        header.type == Json::Type::Int && header.integer != manifest.build;
    if (override_flag.boolean != override_needed)
        gd_fail(error);
}

inline void verify_terrain_sidecar(const GameManifest& manifest,
                                   const fs::path& data_dir,
                                   bool require_terrain_coverage)
{
    if (!terrain_sidecar_listed(manifest, require_terrain_coverage))
        return;
    validate_terrain_sidecar(
        parse_json_file(resolve_game_file(data_dir, terrain_sidecar_path()),
                        "TERRAIN_SIDECAR_MISMATCH"),
        manifest);
}

inline void validate_staged_marker(const Json& marker, const GameManifest& manifest)
{
    const char* error = "GAME_DATA_MARKER_INVALID";
    if (!has_exact_keys(marker, {"schema", "manifest_sha256", "build", "locale",
                                 "files"}))
        gd_fail(error);
    const Json& schema = json_member(marker, "schema", error);
    const Json& sha = json_member(marker, "manifest_sha256", error);
    const Json& build = json_member(marker, "build", error);
    const Json& locale = json_member(marker, "locale", error);
    const Json& files = json_member(marker, "files", error);
    if (schema.type != Json::Type::String ||
        schema.text != "loa-game-data-staged/v1" ||
        sha.type != Json::Type::String || sha.text != manifest.digest ||
        build.type != Json::Type::Int || build.integer != manifest.build ||
        locale.type != Json::Type::String || locale.text != manifest.locale ||
        files.type != Json::Type::Int ||
        files.integer != static_cast<int64_t>(manifest.files.size()))
        gd_fail(error);
}

inline GameManifest verify_game_data_dir(const fs::path& manifest_path,
                                         const fs::path& data_dir,
                                         bool require_marker,
                                         bool reject_placeholders,
                                         bool require_terrain_coverage)
{
    check_game_dir(data_dir);
    Json manifest_json = parse_json_file(manifest_path, "GAME_DATA_MANIFEST_INVALID");
    GameManifest manifest;
    validate_manifest_root(manifest_json, manifest);

    fs::path marker_path = data_dir / ".loa-game-data-staged.json";
    struct stat marker_stat {};
    bool marker_exists = ::lstat(marker_path.c_str(), &marker_stat) == 0;
    if (marker_exists || require_marker) {
        validate_staged_marker(
            parse_json_file(marker_path, "GAME_DATA_MARKER_INVALID"), manifest);
    }

    for (const std::string& root_name : required_roots())
        check_game_dir(data_dir / root_name);

    std::string placeholder = placeholder_sha256();
    std::set<std::string> expected;
    for (const ManifestEntry& entry : manifest.files) {
        fs::path path = resolve_game_file(data_dir, entry.path);
        verify_one_game_file(path, entry, reject_placeholders ? placeholder : "");
        expected.insert(entry.path);
    }
    for (const std::string& root_name : required_roots())
        scan_extra_game_files(data_dir / root_name, root_name, expected);
    verify_terrain_sidecar(manifest, data_dir, require_terrain_coverage);
    return manifest;
}

}  // namespace companion_game_data
