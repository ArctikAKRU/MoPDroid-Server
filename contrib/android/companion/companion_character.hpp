#ifndef LOA_COMPANION_CHARACTER_HPP
#define LOA_COMPANION_CHARACTER_HPP

// One character as a file. Reads the dump format of the server's own ".pdump"
// command, and writes it. A file is untrusted: nothing of it is ever run. It is
// taken apart into known tables and typed values, checked as a whole, freed from
// everything that belongs to its old server, and given new numbers. What cannot
// be understood for certain is refused; what is left out is counted.

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <limits>
#include <map>
#include <optional>
#include <set>
#include <string>
#include <string_view>
#include <unordered_set>
#include <utility>
#include <vector>

#include "companion_game_data.hpp"

namespace loa_character {

struct Problem {
    std::string code;
    std::string detail;                 // never a value of the file
};

[[noreturn]] inline void refuse(const std::string& code,
                                const std::string& detail = "")
{
    throw Problem{code, detail};
}

constexpr size_t kMaxFileBytes = 64 * 1024 * 1024;
constexpr size_t kMaxLineBytes = 8 * 1024 * 1024;
constexpr size_t kMaxNameLetters = 12;
constexpr uint64_t kMaxMoney = 99999999999ULL;

enum class Kind { Unsigned, Signed, Float, Text, Binary };

// What a number in a column stands for. Everything but Plain is given anew.
enum class Role {
    Plain, Self, Item, ItemOrNone, Pet, SetNumber, VoidNumber, Creator, Caster,
    CastItem
};

struct Column {
    std::string name;
    std::string type;
    Kind kind = Kind::Text;
    uint64_t limit = 0;                 // largest number, or bytes
    size_t letters = 0;                 // varchar only
    bool nullable = false;
    Role role = Role::Plain;
};

struct Table {
    std::string name;
    std::vector<Column> columns;
    std::vector<size_t> key;            // what is unique
    size_t max_rows = 0;
    bool extra = false;                 // unknown to the ".pdump" command

    size_t index(std::string_view column) const
    {
        for (size_t i = 0; i < columns.size(); ++i)
            if (columns[i].name == column)
                return i;
        refuse("CHARACTER_INTERNAL", name);
    }
};

struct Value {
    bool null = false;
    std::string text;

    bool operator==(const Value& other) const
    {
        return null == other.null && text == other.text;
    }
    bool operator<(const Value& other) const
    {
        return std::tie(null, text) < std::tie(other.null, other.text);
    }
};

using Row = std::vector<Value>;
using Rows = std::map<std::string, std::vector<Row>>;

namespace detail {

inline Column column(const std::string& spec)
{
    Column out;
    const size_t colon = spec.find(':');
    out.name = spec.substr(0, colon);
    std::string rest = spec.substr(colon + 1);
    const size_t equal = rest.find('=');
    std::string role;
    if (equal != std::string::npos) {
        role = rest.substr(equal + 1);
        rest.resize(equal);
    }
    if (!rest.empty() && rest.back() == '?') {
        out.nullable = true;
        rest.pop_back();
    }
    static const std::map<std::string, std::pair<std::string, uint64_t>> numbers = {
        {"u8", {"tinyint unsigned", 0xFF}}, {"u16", {"smallint unsigned", 0xFFFF}},
        {"u24", {"mediumint unsigned", 0xFFFFFF}},
        {"u32", {"int unsigned", 0xFFFFFFFFULL}},
        {"u64", {"bigint unsigned", 0xFFFFFFFFFFFFFFFFULL}},
        {"i8", {"tinyint", 0x7F}}, {"i16", {"smallint", 0x7FFF}},
        {"i32", {"int", 0x7FFFFFFF}}, {"i64", {"bigint", 0x7FFFFFFFFFFFFFFFULL}}};
    static const std::map<std::string, std::pair<std::string, uint64_t>> texts = {
        {"tiny", {"tinytext", 255}}, {"text", {"text", 65535}},
        {"long", {"longtext", 1024 * 1024}}, {"blob", {"blob", 65535}}};
    if (auto number = numbers.find(rest); number != numbers.end()) {
        out.kind = rest[0] == 'u' ? Kind::Unsigned : Kind::Signed;
        out.type = number->second.first;
        out.limit = number->second.second;
    } else if (rest == "f32") {
        out.kind = Kind::Float;
        out.type = "float";
    } else if (auto text = texts.find(rest); text != texts.end()) {
        out.kind = rest == "blob" ? Kind::Binary : Kind::Text;
        out.type = text->second.first;
        out.limit = text->second.second;
    } else if (rest[0] == 'v') {
        out.letters = std::strtoul(rest.c_str() + 1, nullptr, 10);
        out.type = "varchar(" + rest.substr(1) + ")";
        out.limit = out.letters * 4;
    } else {
        refuse("CHARACTER_INTERNAL", spec);
    }
    static const std::map<std::string, Role> roles = {
        {"", Role::Plain}, {"self", Role::Self}, {"item", Role::Item},
        {"bag", Role::ItemOrNone}, {"pet", Role::Pet}, {"set", Role::SetNumber},
        {"void", Role::VoidNumber}, {"maker", Role::Creator},
        {"caster", Role::Caster}, {"castitem", Role::CastItem}};
    out.role = roles.at(role);
    return out;
}

inline Table table(const std::string& name, size_t max_rows,
                   const std::string& key, const std::string& columns,
                   bool extra = false)
{
    Table out;
    out.name = name;
    out.max_rows = max_rows;
    out.extra = extra;
    auto words = [](const std::string& text, auto&& each) {
        size_t start = 0;
        while (start < text.size()) {
            size_t end = text.find(' ', start);
            if (end == std::string::npos)
                end = text.size();
            if (end > start)
                each(text.substr(start, end - start));
            start = end + 1;
        }
    };
    words(columns, [&](const std::string& spec) {
        out.columns.push_back(column(spec));
    });
    words(key, [&](const std::string& column) {
        out.key.push_back(out.index(column));
    });
    return out;
}

}  // namespace detail

// The tables of the ".pdump" command in its order, column by column as in
// sql/base/characters.sql, then those it forgets. Compared with the database
// before anything is written.
inline const std::vector<Table>& tables()
{
    using detail::table;
    static const std::string aura =
        " slot:u8 caster_guid:u64=caster item_guid:u64=castitem spell:u24"
        " effect_mask:u32 recalculate_mask:u32? stackcount:u8 maxduration:i32"
        " remaintime:i32 remaincharges:u8";
    static const std::string declined =
        " genitive:vN dative:vN accusative:vN instrumental:vN prepositional:vN";
    auto sized = [](std::string text, const std::string& length) {
        for (size_t at; (at = text.find("vN")) != std::string::npos;)
            text.replace(at + 1, 1, length);
        return text;
    };
    static const std::vector<Table> all = {
        table("characters", 1, "guid",
              "guid:u32=self account:u32 name:v12? slot:u8 race:u8 class:u8 "
              "gender:u8 level:u8 xp:u32 money:u64 playerBytes:u32 "
              "playerBytes2:u32 playerFlags:u32 position_x:f32 position_y:f32 "
              "position_z:f32 map:u16 instance_id:u32 instance_mode_mask:u8 "
              "orientation:f32 taximask:text online:u8 cinematic:u8 "
              "totaltime:u32 leveltime:u32 logout_time:u32 "
              "is_logout_resting:u8 rest_bonus:f32 resettalents_cost:u32 "
              "resettalents_time:u32 talentTree:v10 trans_x:f32 trans_y:f32 "
              "trans_z:f32 trans_o:f32 transguid:u24 extra_flags:u16 "
              "stable_slots:u8 at_login:u16 zone:u16 death_expire_time:u32 "
              "taxi_path:text? totalKills:u32 todayKills:u16 "
              "yesterdayKills:u16 chosenTitle:u32 watchedFaction:u32 drunk:u8 "
              "health:u32 power1:u32 power2:u32 power3:u32 power4:u32 "
              "power5:u32 latency:u24 speccount:u8 activespec:u8 "
              "exploredZones:long? equipmentCache:long? knownTitles:long? "
              "actionBars:u8 grantableLevels:u8 deleteInfos_Account:u32? "
              "deleteInfos_Name:v12? deleteDate:u32? lootspec:u32 "
              "project_transfer:u32? project_original_cloned:u32? "
              "project_original_migrated:u32? project_original_realm_id:u32? "
              "project_original_guid:u32? project_clone_created:u32? "
              "project_clone_realm_id:u32? project_clone_guid:u32? "
              "project_migrant_created:u32? project_migrant_realm_id:u32? "
              "project_migrant_guid:u32? last_login:u32 taxi_path_point:u16"),
        table("character_account_data", 8, "type",
              "guid:u32=self type:u8 time:u32 data:blob"),
        table("character_achievement", 20000, "achievement",
              "guid:u32=self achievement:u16 date:u32"),
        table("character_achievement_progress", 65536, "criteria",
              "guid:u32=self criteria:u16 counter:u64 date:u32"),
        table("character_action", 1024, "spec button",
              "guid:u32=self spec:u8 button:u8 action:u32 type:u8"),
        table("character_aura", 1024,
              "caster_guid item_guid spell effect_mask", "guid:u32=self" + aura),
        table("character_currency", 4096, "currency",
              "guid:u32=self currency:u16 total_count:u32 week_count:u32 "
              "season_count:u32 flags:u32"),
        table("character_cuf_profiles", 16, "id",
              "guid:u32=self id:u8 name:v12 frameHeight:u16 frameWidth:u16 "
              "sortBy:u8 healthText:u8 boolOptions:u32 unk146:u8 unk147:u8 "
              "unk148:u8 unk150:u16 unk152:u16 unk154:u16"),
        table("character_declinedname", 1, "guid",
              "guid:u32=self" + sized(declined, "15")),
        table("character_equipmentsets", 32, "setguid",
              "guid:i32=self setguid:i64=set setindex:u8 name:v31 iconname:v100 "
              "ignore_mask:u32 item0:u32 item1:u32 item2:u32 item3:u32 item4:u32 "
              "item5:u32 item6:u32 item7:u32 item8:u32 item9:u32 item10:u32 "
              "item11:u32 item12:u32 item13:u32 item14:u32 item15:u32 item16:u32 "
              "item17:u32 item18:u32"),
        table("character_gifts", 4096, "item_guid",
              "guid:u32=self item_guid:u32=item entry:u32 flags:u32"),
        table("character_glyphs", 2, "spec",
              "guid:u32=self spec:u8 glyph1:u16? glyph2:u16? glyph3:u16? "
              "glyph4:u16? glyph5:u16? glyph6:u16?"),
        table("character_homebind", 1, "guid",
              "guid:u32=self mapId:u16 zoneId:u16 posX:f32 posY:f32 posZ:f32"),
        table("character_inventory", 4096, "item",
              "guid:u32=self bag:u32=bag slot:u8 item:u32=item"),
        table("character_pet", 256, "id",
              "id:u32=pet entry:u32 owner:u32=self modelid:u32? "
              "CreatedBySpell:u24 PetType:u8 level:u16 exp:u32 Reactstate:u8 "
              "name:v21 renamed:u8 slot:u8 curhealth:u32 curmana:u32 savetime:u32 "
              "abdata:text? specialization:i16"),
        table("character_pet_declinedname", 256, "id",
              "id:u32=pet owner:u32=self" + sized(declined, "12")),
        table("character_queststatus", 8192, "quest",
              "guid:u32=self quest:u32 status:u8 explored:u8 timer:u32"),
        table("character_queststatus_rewarded", 65536, "quest",
              "guid:u32=self quest:u32 active:u8"),
        table("character_reputation", 4096, "faction",
              "guid:u32=self faction:u16 standing:f32 flags:u16"),
        table("character_research_digsites", 1024, "digsiteId",
              "guid:i32=self digsiteId:i32 currentFindGUID:i32 "
              "remainingFindCount:i8"),
        table("character_research_history", 4096, "projectId",
              "guid:i32=self projectId:i32 researchCount:i32 "
              "firstResearchTimestamp:i32"),
        table("character_research_projects", 1024, "projectId",
              "guid:i32=self projectId:i32"),
        table("character_skills", 1024, "skill",
              "guid:u32=self skill:u16 value:u16 max:u16"),
        table("character_spell", 65536, "spell",
              "guid:u32=self spell:u24 active:u8 disabled:u8"),
        table("character_spell_cooldown", 4096, "spell",
              "guid:u32=self spell:u24 item:u32 time:u64 category_end:u64"),
        table("character_talent", 512, "spell spec",
              "guid:u32=self spell:u24 spec:u8"),
        table("character_void_storage", 160, "itemId",
              "itemId:u64=void playerGuid:u32=self itemEntry:u24 slot:u8 "
              "creatorGuid:u32=maker randomProperty:u32 suffixFactor:u32 "
              "upgradeId:u32"),
        table("item_instance", 8192, "guid",
              "guid:u32=item itemEntry:u24 owner_guid:u32=self "
              "creatorGuid:u32=maker giftCreatorGuid:u32=maker count:u32 "
              "duration:i32 charges:tiny? flags:u24 enchantments:text "
              "randomPropertyId:i16 reforgeID:i32 transmogrifyId:i32 "
              "upgradeID:i32 durability:u16 playedTime:u32 text:text? "
              "pet_species:u32 pet_breed:u32 pet_quality:u32 pet_level:u32"),
        // Read to say what stays behind, never written.
        table("mail", 8192, "id",
              "id:u32 messageType:u8 stationery:i8 mailTemplateId:u16 sender:u32 "
              "receiver:u32=self subject:long? body:long? has_items:u8 "
              "expire_time:u32 deliver_time:u32 money:u64 cod:u64 checked:u32"),
        table("mail_items", 65536, "item_guid",
              "mail_id:u32 item_guid:u32 receiver:u32=self"),
        table("pet_aura", 4096, "guid caster_guid item_guid spell effect_mask",
              "guid:u32=pet" + aura),
        table("pet_spell", 16384, "guid spell", "guid:u32=pet spell:u24 active:u8"),
        table("pet_spell_cooldown", 4096, "guid spell",
              "guid:u32=pet spell:u24 time:u64 category_end:u64?"),
        table("character_aura_effect", 8192, "slot effect",
              "guid:u32=self slot:u8 effect:u8 base_amount:i32 amount:i32", true),
        table("pet_aura_effect", 32768, "guid slot effect",
              "guid:u32=pet slot:u8 effect:u8 base_amount:i32 amount:i32", true),
        table("character_queststatus_objective", 16384, "objectiveId",
              "guid:u32=self objectiveId:u32 amount:u32", true),
        table("character_queststatus_daily", 4096, "quest",
              "guid:u32=self quest:u32 time:u32", true),
        table("character_queststatus_weekly", 4096, "quest",
              "guid:u32=self quest:u32", true),
        table("character_queststatus_monthly", 4096, "quest",
              "guid:u32=self quest:u32", true),
        table("character_queststatus_seasonal", 4096, "quest",
              "guid:u32=self quest:u32 event:u32", true),
        table("character_spell_charges", 1024, "category",
              "guid:u32=self category:u32 reset_time:u64 used_charges:u32", true),
        table("character_pet_current", 1, "owner",
              "owner:u32=self pet_id:u32=pet", true),
        table("character_completed_challenges", 1024, "map",
              "guid:u32=self map:u32 best_time:u32 last_time:u32 best_medal:u8 "
              "best_medal_date:u32", true),
        table("character_bonus_roll", 1, "guid",
              "guid:u32=self bonus_chance:f32?", true),
        table("character_battleground_stats", 1, "guid",
              "guid:u32=self total_count:u32 total_wins:u32", true),
        table("character_arena_stats", 16, "slot",
              "guid:i32=self slot:i8 matchMakerRating:i16", true),
        table("rated_pvp_info", 1024, "slot season",
              "guid:u32=self slot:u8 season:u16 rank:u16? rating:u16? "
              "matchmaker_rating:u16? week_best:u16? week_games:u16? "
              "week_wins:u16? season_best:u16? season_games:u16? "
              "season_wins:u16? last_week_best:u16? bonus_reward:i8 "
              "win_streak:u32", true),
    };
    return all;
}

inline const Table* find_table(std::string_view name)
{
    for (const Table& table : tables())
        if (table.name == name)
            return &table;
    return nullptr;
}

inline const Table& the_table(std::string_view name)
{
    const Table* table = find_table(name);
    if (!table)
        refuse("CHARACTER_INTERNAL", std::string(name));
    return *table;
}

// Text --------------------------------------------------------------------

// Strict UTF-8 without the character zero.
inline bool decode_utf8(std::string_view text, std::vector<uint32_t>& out)
{
    out.clear();
    for (size_t i = 0; i < text.size();) {
        const auto first = static_cast<unsigned char>(text[i]);
        size_t more = 0;
        uint32_t letter = first;
        uint32_t least = 1;
        if (first >= 0xF0 && first < 0xF5) {
            more = 3;
            letter = first & 0x07;
            least = 0x10000;
        } else if (first >= 0xE0 && first < 0xF0) {
            more = 2;
            letter = first & 0x0F;
            least = 0x800;
        } else if (first >= 0xC2 && first < 0xE0) {
            more = 1;
            letter = first & 0x1F;
            least = 0x80;
        } else if (first >= 0x80) {
            return false;
        }
        if (i + more >= text.size() + (more ? 0 : 1))
            return false;
        for (size_t k = 1; k <= more; ++k) {
            const auto next = static_cast<unsigned char>(text[i + k]);
            if ((next & 0xC0) != 0x80)
                return false;
            letter = (letter << 6) | (next & 0x3F);
        }
        if (letter < least || letter > 0x10FFFF ||
            (letter >= 0xD800 && letter <= 0xDFFF))
            return false;
        out.push_back(letter);
        i += more + 1;
    }
    return true;
}

inline std::string encode_utf8(const std::vector<uint32_t>& letters)
{
    std::string out;
    for (uint32_t c : letters) {
        if (c < 0x80) {
            out += static_cast<char>(c);
        } else if (c < 0x800) {
            out += static_cast<char>(0xC0 | (c >> 6));
            out += static_cast<char>(0x80 | (c & 0x3F));
        } else if (c < 0x10000) {
            out += static_cast<char>(0xE0 | (c >> 12));
            out += static_cast<char>(0x80 | ((c >> 6) & 0x3F));
            out += static_cast<char>(0x80 | (c & 0x3F));
        } else {
            out += static_cast<char>(0xF0 | (c >> 18));
            out += static_cast<char>(0x80 | ((c >> 12) & 0x3F));
            out += static_cast<char>(0x80 | ((c >> 6) & 0x3F));
            out += static_cast<char>(0x80 | (c & 0x3F));
        }
    }
    return out;
}

inline std::string to_hex(std::string_view bytes)
{
    static const char digits[] = "0123456789ABCDEF";
    std::string out;
    out.reserve(bytes.size() * 2);
    for (unsigned char c : bytes) {
        out += digits[c >> 4];
        out += digits[c & 15];
    }
    return out;
}

inline std::optional<std::string> from_hex(std::string_view hex)
{
    if (hex.size() % 2)
        return std::nullopt;
    auto digit = [](char c) -> int {
        return c >= '0' && c <= '9' ? c - '0' :
               c >= 'A' && c <= 'F' ? c - 'A' + 10 :
               c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
    };
    std::string out;
    out.reserve(hex.size() / 2);
    for (size_t i = 0; i < hex.size(); i += 2) {
        const int high = digit(hex[i]);
        const int low = digit(hex[i + 1]);
        if (high < 0 || low < 0)
            return std::nullopt;
        out += static_cast<char>(high * 16 + low);
    }
    return out;
}

// The server's own rules for the name of a character (ObjectMgr::
// CheckPlayerName and normalizePlayerName, Util.h): letters of one script,
// the first one large, none three times in a row.
inline uint32_t large_letter(uint32_t c)
{
    if ((c >= 'a' && c <= 'z') || (c >= 0xE0 && c <= 0xF6) ||
        (c >= 0xF8 && c <= 0xFE) || (c >= 0x430 && c <= 0x44F))
        return c - 0x20;
    if (c == 0xDF)
        return 0x1E9E;
    if (c >= 0x101 && c <= 0x12F && c % 2 == 1)
        return c - 1;
    return c == 0x451 ? 0x401 : c;
}

inline uint32_t small_letter(uint32_t c)
{
    if ((c >= 'A' && c <= 'Z') || (c >= 0xC0 && c <= 0xD6) ||
        (c >= 0xD8 && c <= 0xDE) || (c >= 0x410 && c <= 0x42F))
        return c + 0x20;
    if (c >= 0x100 && c <= 0x12E && c % 2 == 0)
        return c + 1;
    if (c == 0x1E9E)
        return 0xDF;
    return c == 0x401 ? 0x451 : c;
}

inline std::optional<std::string> valid_name(std::string_view text,
                                             size_t least = 2)
{
    std::vector<uint32_t> name;
    if (!decode_utf8(text, name) || name.size() < std::max<size_t>(least, 1) ||
        name.size() > kMaxNameLetters)
        return std::nullopt;
    auto within = [](uint32_t c, std::initializer_list<
                                     std::pair<uint32_t, uint32_t>> ranges) {
        return std::any_of(ranges.begin(), ranges.end(), [c](const auto& range) {
            return c >= range.first && c <= range.second;
        });
    };
    auto latin = [&](uint32_t c) {
        return within(c, {{'a', 'z'}, {'A', 'Z'}, {0xC0, 0xD6}, {0xD8, 0xF6},
                          {0xF8, 0xFE}, {0x100, 0x12F}, {0x1E9E, 0x1E9E}});
    };
    auto cyrillic = [&](uint32_t c) {
        return within(c, {{0x410, 0x44F}, {0x401, 0x401}, {0x451, 0x451}});
    };
    auto eastern = [&](uint32_t c) {
        return within(c, {{0x1100, 0x11F9}, {0x3041, 0x30FF}, {0x3131, 0x318E},
                          {0x31F0, 0x31FF}, {0x3400, 0x4DB5}, {0x4E00, 0x9FC3},
                          {0xAC00, 0xD7A3}, {0xFF01, 0xFFEE}});
    };
    if (!std::all_of(name.begin(), name.end(), latin) &&
        !std::all_of(name.begin(), name.end(), cyrillic) &&
        !std::all_of(name.begin(), name.end(), eastern))
        return std::nullopt;
    name[0] = large_letter(name[0]);
    for (size_t i = 1; i < name.size(); ++i)
        name[i] = small_letter(name[i]);
    for (size_t i = 2; i < name.size(); ++i)
        if (small_letter(name[i]) == small_letter(name[i - 1]) &&
            small_letter(name[i]) == small_letter(name[i - 2]))
            return std::nullopt;
    return encode_utf8(name);
}

// Other names close to this one, for the case that it is taken.
inline std::vector<std::string> similar_names(const std::string& name)
{
    std::vector<std::string> out;
    std::vector<uint32_t> letters;
    if (!decode_utf8(name, letters) || letters.empty())
        return out;
    // The ending has to be of the same script as the name.
    const uint32_t first = letters[0];
    const bool cyrillic = first >= 0x400 && first < 0x500;
    if (!cyrillic && first >= 0x1100 && first != 0x1E9E)
        return out;
    static const char* latin[] = {"a", "o", "i", "en", "ar", "us", "ia", "or",
                                  "an", "el", "is", "yn"};
    static const char* russian[] = {"а", "о", "и", "ен", "ар", "ус", "ия", "ор"};
    auto add = [&](const char* ending) {
        std::vector<uint32_t> tail;
        decode_utf8(ending, tail);
        std::vector<uint32_t> made = letters;
        if (made.size() + tail.size() > kMaxNameLetters)
            made.resize(kMaxNameLetters - tail.size());
        made.insert(made.end(), tail.begin(), tail.end());
        if (auto valid = valid_name(encode_utf8(made)); valid && *valid != name)
            out.push_back(*valid);
    };
    if (cyrillic)
        for (const char* ending : russian)
            add(ending);
    else
        for (const char* ending : latin)
            add(ending);
    return out;
}

// Values --------------------------------------------------------------------

inline std::string float_text(float value)
{
    char text[64];
    std::snprintf(text, sizeof text, "%.9g", static_cast<double>(value));
    return text;
}

inline std::optional<std::string> canonical_number(const std::string& text,
                                                   const Column& column)
{
    size_t at = 0;
    const bool minus = !text.empty() && text[0] == '-';
    if (minus)
        ++at;
    if (at == text.size() || text.size() - at > 20)
        return std::nullopt;
    uint64_t value = 0;
    for (; at < text.size(); ++at) {
        if (text[at] < '0' || text[at] > '9')
            return std::nullopt;
        const auto digit = static_cast<uint64_t>(text[at] - '0');
        if (value > (std::numeric_limits<uint64_t>::max() - digit) / 10)
            return std::nullopt;
        value = value * 10 + digit;
    }
    if (minus && value != 0) {
        if (column.kind != Kind::Signed || value > column.limit + 1)
            return std::nullopt;
        return "-" + std::to_string(value);
    }
    if (value > column.limit)
        return std::nullopt;
    return std::to_string(value);
}

inline std::optional<std::string> canonical_float(const std::string& text)
{
    if (text.empty() || text.size() > 48 ||
        text.find_first_not_of("0123456789+-.eE") != std::string::npos ||
        text.find_first_of("0123456789") == std::string::npos)
        return std::nullopt;
    char* end = nullptr;
    const float value = std::strtof(text.c_str(), &end);
    if (end != text.c_str() + text.size() || !std::isfinite(value))
        return std::nullopt;
    return float_text(value == 0.0f ? 0.0f : value);
}

// The ".pdump" command writes an empty text for NULL. Two columns that may not
// be empty here were empty in dumps of other servers; both mean "none yet".
inline Value typed(const Table& table, const Column& column, std::string text)
{
    const bool number = column.kind == Kind::Unsigned ||
                        column.kind == Kind::Signed || column.kind == Kind::Float;
    const std::string place = table.name + "." + column.name;
    if (column.nullable && (text == "NULL" || (number && text.empty())))
        return Value{true, ""};
    if (number && text.empty()) {
        if (table.name == "characters" &&
            (column.name == "last_login" || column.name == "taxi_path_point"))
            return Value{false, "0"};
        refuse("CHARACTER_VALUE_MISSING", place);
    }
    if (number) {
        auto value = column.kind == Kind::Float ? canonical_float(text) :
                                                  canonical_number(text, column);
        if (!value)
            refuse("CHARACTER_VALUE_INVALID", place);
        return Value{false, *value};
    }
    if (text.size() > column.limit)
        refuse("CHARACTER_VALUE_INVALID", place);
    if (column.kind == Kind::Text) {
        std::vector<uint32_t> letters;
        if (!decode_utf8(text, letters) ||
            (column.letters && letters.size() > column.letters))
            refuse("CHARACTER_VALUE_INVALID", place);
    }
    return Value{false, std::move(text)};
}

// The file ------------------------------------------------------------------

struct Dump {
    bool own = false;                   // written by this app
    size_t rows = 0;
    Rows tables;
};

namespace detail {

inline constexpr std::string_view kNote = "IMPORTANT NOTE:";
inline constexpr std::string_view kOwn = "IMPORTANT NOTE: MOPDROID ";
inline constexpr std::string_view kInsert = "INSERT INTO `";

inline bool starts(std::string_view text, std::string_view with)
{
    return text.substr(0, with.size()) == with;
}

inline void read_row(std::string_view line, bool extra, size_t number, Dump& out)
{
    const std::string place = "line=" + std::to_string(number);
    if (!starts(line, kInsert))
        refuse("CHARACTER_STATEMENT_UNSUPPORTED", place);
    line.remove_prefix(kInsert.size());
    const size_t quote = line.find('`');
    if (quote == std::string_view::npos || quote > 64)
        refuse("CHARACTER_STATEMENT_UNSUPPORTED", place);
    const Table* table = find_table(line.substr(0, quote));
    if (!table || table->extra != extra)
        refuse("CHARACTER_TABLE_UNSUPPORTED", place);
    line.remove_prefix(quote);
    constexpr std::string_view kValues = "` VALUES (";
    if (!starts(line, kValues))
        refuse("CHARACTER_STATEMENT_UNSUPPORTED", place);
    line.remove_prefix(kValues.size());
    Row row;
    size_t at = 0;
    for (;;) {
        if (at >= line.size() || line[at] != '\'')
            refuse("CHARACTER_ROW_BROKEN", place);
        std::string text;
        for (++at;; ++at) {
            if (at >= line.size())
                refuse("CHARACTER_ROW_BROKEN", place);
            char c = line[at];
            if (c == '\'')
                break;
            if (c == '\\') {
                if (++at >= line.size())
                    refuse("CHARACTER_ROW_BROKEN", place);
                switch (line[at]) {
                    case '0': c = '\0'; break;
                    case 'n': c = '\n'; break;
                    case 'r': c = '\r'; break;
                    case 't': c = '\t'; break;
                    case 'b': c = '\b'; break;
                    case 'Z': c = '\x1a'; break;
                    case '\\': case '\'': case '"': c = line[at]; break;
                    default: refuse("CHARACTER_ROW_BROKEN", place);
                }
            }
            text += c;
        }
        ++at;
        if (row.size() == table->columns.size())
            refuse("CHARACTER_LAYOUT_UNSUPPORTED", table->name);
        row.push_back(typed(*table, table->columns[row.size()], std::move(text)));
        if (at < line.size() && line[at] == ',') {
            for (++at; at < line.size() && line[at] == ' ';)
                ++at;
            continue;
        }
        break;
    }
    if (line.substr(at) != ");")
        refuse("CHARACTER_ROW_BROKEN", place);
    if (row.size() != table->columns.size())
        refuse("CHARACTER_LAYOUT_UNSUPPORTED", table->name);
    std::vector<Row>& rows = out.tables[table->name];
    if (rows.size() >= table->max_rows)
        refuse("CHARACTER_TOO_MANY_ROWS", table->name);
    rows.push_back(std::move(row));
    ++out.rows;
}

}  // namespace detail

inline Dump read_dump(std::string_view file)
{
    using namespace detail;
    if (file.size() > kMaxFileBytes)
        refuse("CHARACTER_FILE_TOO_LARGE");
    if (file.find('\0') != std::string_view::npos)
        refuse("CHARACTER_FORMAT_UNKNOWN");
    Dump out;
    bool marked = false;                // it says that it is a dump
    bool ended = false;
    // The ".pdump" command ends a file with an empty line, and has none between
    // two rows. Without it the rest is missing, whatever the last row looks like.
    bool closed = false;
    bool framed = false;                // the kind with a first and a last line
    size_t number = 0;
    for (size_t start = 0; start < file.size();) {
        ++number;
        size_t stop = file.find('\n', start);
        const size_t next = stop == std::string_view::npos ? file.size() : stop + 1;
        std::string_view line = file.substr(
            start, (stop == std::string_view::npos ? file.size() : stop) - start);
        const size_t line_start = start;
        start = next;
        if (line.size() > kMaxLineBytes)
            refuse("CHARACTER_LINE_TOO_LONG", "line=" + std::to_string(number));
        while (!line.empty() && (line.back() == '\r' || line.back() == ' ' ||
                                 line.back() == '\t'))
            line.remove_suffix(1);
        while (!line.empty() && (line.front() == ' ' || line.front() == '\t'))
            line.remove_prefix(1);
        if (line.empty()) {
            closed |= !framed;
            continue;
        }
        if (ended)
            refuse("CHARACTER_FILE_CHANGED");
        if (starts(line, kOwn)) {
            std::string_view rest = line.substr(kOwn.size());
            if (starts(rest, "CHARACTER ")) {
                if (rest != "CHARACTER 1")
                    refuse("CHARACTER_VERSION_UNSUPPORTED");
                if (out.own || out.rows)
                    refuse("CHARACTER_FILE_CHANGED");
                out.own = marked = true;
            } else if (out.own && starts(rest, "ROW ")) {
                read_row(rest.substr(4), true, number, out);
            } else if (out.own && starts(rest, "END ")) {
                const std::string expected =
                    "END rows=" + std::to_string(out.rows) + " sha256=" +
                    companion_game_data::sha256_bytes(
                        std::string(file.substr(0, line_start)));
                if (rest != expected)
                    refuse("CHARACTER_FILE_CHANGED");
                ended = true;
            } else {
                refuse("CHARACTER_FILE_CHANGED");
            }
        } else if (starts(line, kNote)) {
            marked = true;
        } else if (line == "== START DUMP ==" && !out.rows) {
            marked = framed = true;
        } else if (line == "== END DUMP ==" && framed) {
            closed = true;
        } else if (!marked || !starts(line, "INSERT INTO")) {
            refuse(out.rows ? "CHARACTER_STATEMENT_UNSUPPORTED" :
                              "CHARACTER_FORMAT_UNKNOWN",
                   out.rows ? "line=" + std::to_string(number) : "");
        } else {
            read_row(line, false, number, out);
            closed = false;
        }
    }
    if (!out.rows)
        refuse("CHARACTER_FORMAT_UNKNOWN");
    if (out.own ? !ended : !closed)
        refuse("CHARACTER_FILE_INCOMPLETE", "end");
    return out;
}

inline std::string write_dump(const Rows& rows)
{
    std::string out =
        "IMPORTANT NOTE: THIS DUMPFILE IS MADE FOR USE WITH THE 'PDUMP' COMMAND "
        "ONLY - EITHER THROUGH INGAME CHAT OR ON CONSOLE!\n"
        "IMPORTANT NOTE: DO NOT apply it directly - it will irreversibly DAMAGE "
        "and CORRUPT your database! You have been warned!\n";
    out += std::string(detail::kOwn) + "CHARACTER 1\n\n";
    size_t count = 0;
    for (const Table& table : tables()) {
        auto found = rows.find(table.name);
        if (found == rows.end())
            continue;
        for (const Row& row : found->second) {
            if (table.extra)
                out += std::string(detail::kOwn) + "ROW ";
            out += "INSERT INTO `" + table.name + "` VALUES (";
            for (size_t i = 0; i < row.size(); ++i) {
                out += i ? ", '" : "'";
                // The ".pdump" command turns this text back into NULL.
                for (char c : row[i].null ? std::string("NULL") : row[i].text) {
                    switch (c) {
                        case '\0': out += "\\0"; break;
                        case '\n': out += "\\n"; break;
                        case '\r': out += "\\r"; break;
                        case '\x1a': out += "\\Z"; break;
                        case '\\': case '\'': case '"':
                            out += '\\';
                            out += c;
                            break;
                        default: out += c;
                    }
                }
                out += '\'';
            }
            out += ");\n";
            ++count;
        }
    }
    const std::string digest = companion_game_data::sha256_bytes(out);
    out += std::string(detail::kOwn) + "END rows=" + std::to_string(count) +
           " sha256=" + digest + "\n";
    return out;
}

// From one server to another --------------------------------------------------

struct Known {                          // what the server here has
    std::unordered_set<uint32_t> items;
    std::unordered_set<uint32_t> spells;
    std::unordered_set<uint32_t> quests;
    std::map<uint32_t, uint32_t> achievements;      // number, flags
    std::unordered_set<uint32_t> maps;
};

struct Place {
    uint32_t map = 0;
    uint32_t zone = 0;
    float x = 0, y = 0, z = 0, o = 0;
};

struct Target {
    uint32_t guid = 0;
    uint32_t account = 0;
    uint32_t slot = 0;
    std::string name;
    uint32_t first_item = 0;
    uint32_t first_pet = 0;
    uint64_t first_set = 0;
    uint64_t first_void = 0;
    uint32_t now = 0;
};

// Items of one kind that do not come along, and what goes with them.
struct Omitted {
    size_t stacks = 0;
    uint64_t count = 0;
    size_t worn = 0, stored = 0, holds = 0;
    size_t enchanted = 0, transmogrified = 0, reforged = 0, upgraded = 0;
    size_t written = 0, wrapped = 0, sets = 0;
    std::string name;                               // only if this server has one
};

struct Character {
    Rows rows;
    std::map<std::string, size_t> notes;            // what was left out or changed
    std::map<std::pair<std::string, uint32_t>, Omitted> omitted;    // why, which
    bool own = false;
    uint32_t source_guid = 0;
    std::string source_name;
    uint32_t race = 0, class_ = 0, gender = 0, level = 0;

    size_t count(const std::string& table) const
    {
        auto found = rows.find(table);
        return found == rows.end() ? 0 : found->second.size();
    }
};

inline uint64_t number(const Value& value)
{
    return value.null ? 0 : std::strtoull(value.text.c_str(), nullptr, 10);
}

namespace detail {

// Enchantments and gems somebody has put in: three numbers for each place, and
// neither the temporary ones nor those that come with the item.
inline bool has_enchantment(const std::string& list)
{
    size_t place = 0;
    for (size_t start = 0; start < list.size() && place < 24; ++place) {
        size_t end = list.find(' ', start);
        if (end == std::string::npos)
            end = list.size();
        const size_t which = place / 3;
        if (place % 3 == 0 && which != 1 && which != 5 &&
            list.compare(start, end - start, "0") != 0)
            return true;
        start = end + 1;
    }
    return false;
}

// A list of whole numbers as the server writes it. A list of another length is
// ignored by the server without a word, so it is refused here.
inline void check_list(const Rows& rows, const char* table, const char* column,
                       size_t wanted)
{
    auto found = rows.find(table);
    if (found == rows.end())
        return;
    const size_t at = the_table(table).index(column);
    for (const Row& row : found->second) {
        const std::string& text = row[at].text;
        size_t count = 0;
        for (size_t i = 0; i < text.size();) {
            size_t end = text.find(' ', i);
            if (end == std::string::npos)
                end = text.size();
            const size_t digits = i + (text[i] == '-');
            if (end == digits || end - digits > 10 ||
                text.substr(digits, end - digits)
                        .find_first_not_of("0123456789") != std::string::npos)
                refuse("CHARACTER_VALUE_INVALID",
                       std::string(table) + "." + column);
            ++count;
            i = end + 1;
        }
        if (count && count != wanted)
            refuse("CHARACTER_LAYOUT_UNSUPPORTED", std::string(table) + "." + column);
    }
}

}  // namespace detail

// Rows of a server's own database that point to nothing, as its loader skips
// them too. A file from elsewhere is refused for the same thing.
inline size_t drop_lost_rows(Dump& dump)
{
    size_t count = 0;
    auto numbers = [&](const char* table, const char* column) {
        std::set<uint64_t> out;
        for (const Row& row : dump.tables[table])
            out.insert(number(row[the_table(table).index(column)]));
        return out;
    };
    auto keep = [&](const char* table, const char* column,
                    const std::set<uint64_t>& there, bool none) {
        std::vector<Row>& rows = dump.tables[table];
        const size_t at = the_table(table).index(column);
        const size_t before = rows.size();
        rows.erase(std::remove_if(rows.begin(), rows.end(), [&](const Row& row) {
            const uint64_t value = number(row[at]);
            return !(none && value == 0) && !there.count(value);
        }), rows.end());
        count += before - rows.size();
    };
    const auto items = numbers("item_instance", "guid");
    keep("character_inventory", "item", items, false);
    std::set<uint64_t> carried;
    for (const Row& row : dump.tables["character_inventory"])
        if (const uint64_t slot = number(row[2]); number(row[1]) == 0 &&
            ((slot >= 19 && slot < 23) || (slot >= 67 && slot < 74)))
            carried.insert(number(row[3]));
    keep("character_inventory", "bag", carried, true);
    keep("character_gifts", "item_guid", items, false);
    const auto pets = numbers("character_pet", "id");
    keep("character_pet_current", "pet_id", pets, false);
    keep("character_pet_declinedname", "id", pets, false);
    return count;
}

constexpr uint64_t kPlayerHigh = 0x070ULL << 52;
constexpr uint64_t kItemHigh = 0x400ULL << 52;
constexpr uint32_t kFlagGhost = 0x10;
constexpr uint32_t kVoidStorageOpened = 0x20000000;
// Helmet and cloak hidden, combat between players, no experience, no guild
// invitations, guild level shown, battle pets, void storage opened.
constexpr uint32_t kKeptPlayerFlags = 0x00000020 | 0x00000200 | 0x00000400 |
    0x00000800 | 0x00040000 | 0x01000000 | 0x02000000 | 0x08000000 | 0x10000000 |
    kVoidStorageOpened;
constexpr uint32_t kFirstLogin = 0x20;
constexpr uint32_t kAchievementGuild = 0x4000;
constexpr uint32_t kAchievementAccount = 0x20000;
constexpr uint32_t kCharacterSettings = 0xEA;       // PER_CHARACTER_CACHE_MASK

// Checks the whole and turns it into rows for this server. Without `known`
// nothing is compared with the content of the server; without `target` the
// numbers stay (an export).
inline Character adopt(const Dump& dump, const Known* known,
                       const Target* target, const Place* start)
{
    Character out;
    out.own = dump.own;
    out.rows = dump.tables;
    auto rows = [&](const char* table) -> std::vector<Row>& {
        return out.rows[table];
    };
    auto at = [](const char* table, const char* column) {
        return the_table(table).index(column);
    };
    auto note = [&](const char* code, size_t count = 1) {
        if (count)
            out.notes[code] += count;
    };
    auto has = [](const std::unordered_set<uint32_t>& set, uint64_t value) {
        return value <= 0xFFFFFFFFULL && set.count(static_cast<uint32_t>(value));
    };
    // Removes rows and says how many.
    auto drop = [&](const char* table, auto&& unwanted) {
        std::vector<Row>& list = rows(table);
        const size_t before = list.size();
        list.erase(std::remove_if(list.begin(), list.end(), unwanted), list.end());
        return before - list.size();
    };

    if (rows("characters").size() != 1)
        refuse("CHARACTER_FILE_INCOMPLETE", "characters");
    const Table& main = the_table("characters");
    auto field = [&](const char* column) -> Value& {
        return out.rows["characters"][0][main.index(column)];
    };
    const uint64_t self = number(field("guid"));
    if (self == 0)
        refuse("CHARACTER_VALUE_INVALID", "characters.guid");
    out.source_guid = static_cast<uint32_t>(self);
    out.source_name = field("name").text;
    out.race = static_cast<uint32_t>(number(field("race")));
    out.class_ = static_cast<uint32_t>(number(field("class")));
    out.gender = static_cast<uint32_t>(number(field("gender")));
    out.level = static_cast<uint32_t>(number(field("level")));
    if (out.race == 0 || out.class_ == 0 || out.gender > 1 || out.level == 0)
        refuse("CHARACTER_VALUE_INVALID", "characters.race");
    const uint64_t specs = number(field("speccount"));
    if (specs < 1 || specs > 2 || number(field("activespec")) >= specs)
        refuse("CHARACTER_VALUE_INVALID", "characters.speccount");
    if (number(field("money")) > kMaxMoney)
        refuse("CHARACTER_VALUE_INVALID", "characters.money");

    // The same meaning, not only the same number of columns.
    detail::check_list(out.rows, "characters", "taximask", 162);
    detail::check_list(out.rows, "characters", "exploredZones", 200);
    detail::check_list(out.rows, "characters", "knownTitles", 8);
    detail::check_list(out.rows, "characters", "equipmentCache", 46);
    detail::check_list(out.rows, "characters", "talentTree", 2);
    detail::check_list(out.rows, "item_instance", "enchantments", 39);
    detail::check_list(out.rows, "item_instance", "charges", 5);
    detail::check_list(out.rows, "character_pet", "abdata", 20);

    // Every row belongs to this one character, and no key comes twice.
    for (const Table& table : tables()) {
        auto found = out.rows.find(table.name);
        if (found == out.rows.end())
            continue;
        std::set<std::vector<std::string>> keys;
        for (const Row& row : found->second) {
            std::vector<std::string> key;
            for (size_t i : table.key)
                key.push_back(row[i].text);
            if (!keys.insert(std::move(key)).second)
                refuse("CHARACTER_ROW_TWICE", table.name);
            for (size_t i = 0; i < row.size(); ++i)
                if (table.columns[i].role == Role::Self && number(row[i]) != self)
                    refuse("CHARACTER_OWNER_MISMATCH", table.name);
        }
    }

    // What stays behind on purpose.
    note("MAIL_LEFT_OUT", rows("mail").size());
    rows("mail").clear();
    std::set<uint64_t> mailed;
    for (const Row& row : rows("mail_items"))
        mailed.insert(number(row[at("mail_items", "item_guid")]));
    rows("mail_items").clear();
    note("SETTINGS_LEFT_OUT",
         drop("character_account_data", [&](const Row& row) {
             const uint64_t type =
                 number(row[at("character_account_data", "type")]);
             return type > 7 || !((kCharacterSettings >> type) & 1);
         }));

    // Items: each has one place, and what holds others is worn as a bag.
    const size_t item_guid = at("item_instance", "guid");
    const size_t item_entry = at("item_instance", "itemEntry");
    std::set<uint64_t> items;
    std::set<uint64_t> strange;
    for (const Row& row : rows("item_instance")) {
        const uint64_t guid = number(row[item_guid]);
        if (guid == 0 || number(row[item_entry]) == 0 ||
            number(row[at("item_instance", "count")]) == 0)
            refuse("CHARACTER_VALUE_INVALID", "item_instance.guid");
        items.insert(guid);
        if (known && !has(known->items, number(row[item_entry])))
            strange.insert(guid);
    }
    const size_t in_bag = at("character_inventory", "bag");
    const size_t in_slot = at("character_inventory", "slot");
    const size_t in_item = at("character_inventory", "item");
    std::set<uint64_t> bags;
    std::set<uint64_t> carried;
    std::set<std::pair<uint64_t, uint64_t>> places;
    for (const Row& row : rows("character_inventory")) {
        const uint64_t bag = number(row[in_bag]);
        const uint64_t slot = number(row[in_slot]);
        if (slot >= (bag ? 36U : 86U))
            refuse("CHARACTER_VALUE_INVALID", "character_inventory.slot");
        if (!items.count(number(row[in_item])))
            refuse("CHARACTER_ITEM_MISSING", "character_inventory");
        if (!places.insert({bag, slot}).second)
            refuse("CHARACTER_ROW_TWICE", "character_inventory");
        if (bag)
            bags.insert(bag);
        else if ((slot >= 19 && slot < 23) || (slot >= 67 && slot < 74))
            carried.insert(number(row[in_item]));       // where bags are worn
    }
    for (uint64_t bag : bags)
        if (!carried.count(bag))
            refuse("CHARACTER_ITEM_MISSING", "character_inventory.bag");
    std::set<uint64_t> inside;
    std::set<uint64_t> worn;
    std::map<uint64_t, size_t> holds;
    for (const Row& row : rows("character_inventory")) {
        const uint64_t bag = number(row[in_bag]);
        const uint64_t item = number(row[in_item]);
        if (bag)
            ++holds[bag];
        else if (number(row[in_slot]) < 23)
            worn.insert(item);
        if (strange.count(bag) && !strange.count(item))
            inside.insert(item);
    }
    strange.insert(inside.begin(), inside.end());
    drop("character_inventory", [&](const Row& row) {
        return strange.count(number(row[in_item])) != 0;
    });
    std::set<uint64_t> kept;
    for (const Row& row : rows("character_inventory"))
        kept.insert(number(row[in_item]));
    note("ITEMS_UNKNOWN", strange.size() - inside.size());
    note("ITEMS_IN_UNKNOWN_BAG", inside.size());

    // Each of them by its number, so that nobody has to guess what is missing.
    std::set<uint64_t> wrapped;
    for (const Row& row : rows("character_gifts"))
        wrapped.insert(number(row[at("character_gifts", "item_guid")]));
    std::map<uint64_t, size_t> in_sets;
    for (const Row& row : rows("character_equipmentsets")) {
        const size_t first = at("character_equipmentsets", "item0");
        for (size_t i = first; i < first + 19; ++i)
            ++in_sets[number(row[i])];
    }
    for (const Row& row : rows("item_instance")) {
        const uint64_t guid = number(row[item_guid]);
        if (kept.count(guid))
            continue;
        const char* why = inside.count(guid) ? "in_unknown_bag" :
                          strange.count(guid) ? "unknown" :
                          mailed.count(guid) ? "mail" : "without_place";
        Omitted& one =
            out.omitted[{why, static_cast<uint32_t>(number(row[item_entry]))}];
        auto filled = [&](const char* column) {
            const Value& value = row[at("item_instance", column)];
            return !value.null && !value.text.empty() && value.text != "0";
        };
        ++one.stacks;
        one.count += number(row[at("item_instance", "count")]);
        one.worn += worn.count(guid);
        one.holds += holds.count(guid) ? holds[guid] : 0;
        one.enchanted += detail::has_enchantment(
            row[at("item_instance", "enchantments")].text);
        one.transmogrified += filled("transmogrifyId");
        one.reforged += filled("reforgeID");
        one.upgraded += filled("upgradeID");
        one.written += filled("text");
        one.wrapped += wrapped.count(guid);
        one.sets += in_sets.count(guid) ? in_sets[guid] : 0;
    }
    size_t loose = 0;
    drop("item_instance", [&](const Row& row) {
        const uint64_t guid = number(row[item_guid]);
        if (kept.count(guid))
            return false;
        if (!strange.count(guid) && !mailed.count(guid))
            ++loose;
        return true;
    });
    note("ITEMS_WITHOUT_PLACE", loose);
    for (const Row& row : rows("character_gifts"))
        if (!items.count(number(row[at("character_gifts", "item_guid")])))
            refuse("CHARACTER_ITEM_MISSING", "character_gifts");
    drop("character_gifts", [&](const Row& row) {
        return !kept.count(number(row[at("character_gifts", "item_guid")]));
    });
    if (known)
        note("ITEMS_UNKNOWN", drop("character_void_storage", [&](const Row& row) {
            const uint64_t entry =
                number(row[at("character_void_storage", "itemEntry")]);
            if (has(known->items, entry))
                return false;
            Omitted& one = out.omitted[{"unknown", static_cast<uint32_t>(entry)}];
            ++one.stacks;
            ++one.count;
            ++one.stored;
            return true;
        }));
    std::set<uint64_t> shelves;
    for (const Row& row : rows("character_void_storage")) {
        const uint64_t slot = number(row[at("character_void_storage", "slot")]);
        if (slot >= 80 || !shelves.insert(slot).second)
            refuse("CHARACTER_VALUE_INVALID", "character_void_storage.slot");
    }
    for (Row& row : rows("character_equipmentsets")) {
        const size_t first = at("character_equipmentsets", "item0");
        for (size_t i = first; i < first + 19; ++i)
            if (!kept.count(number(row[i])))
                row[i].text = "0";
    }

    // Companions in battle.
    std::set<uint64_t> pets;
    for (const Row& row : rows("character_pet")) {
        const uint64_t id = number(row[at("character_pet", "id")]);
        if (id == 0)
            refuse("CHARACTER_VALUE_INVALID", "character_pet.id");
        pets.insert(id);
    }
    for (const Table& table : tables())
        for (const Row& row : rows(table.name.c_str()))
            for (size_t i = 0; i < row.size(); ++i)
                if (table.columns[i].role == Role::Pet && !pets.count(number(row[i])))
                    refuse("CHARACTER_PET_MISSING", table.name);

    // Effects that are active: only those of the character itself, and only if
    // the file tells how strong they are.
    const uint64_t own_caster = kPlayerHigh | self;
    const bool strength = dump.own;
    auto auras = [&](const char* table, const char* effects, bool pet) {
        const size_t caster = at(table, "caster_guid");
        note("EFFECTS_LEFT_OUT", drop(table, [&](const Row& row) {
            const uint64_t from = number(row[caster]);
            if (!strength || (from != own_caster && !(pet && from == 0)))
                return true;
            return known && !has(known->spells, number(row[at(table, "spell")]));
        }));
        std::set<std::pair<uint64_t, uint64_t>> active;
        for (const Row& row : rows(table))
            if (!active.insert({number(row[at(table, "guid")]),
                                number(row[at(table, "slot")])}).second)
                refuse("CHARACTER_ROW_TWICE", table);
        drop(effects, [&](const Row& row) {
            return !active.count({number(row[at(effects, "guid")]),
                                  number(row[at(effects, "slot")])});
        });
    };
    auras("character_aura", "character_aura_effect", false);
    auras("pet_aura", "pet_aura_effect", true);

    if (known) {
        for (const char* table : {"character_spell", "character_talent",
                                  "character_spell_cooldown", "pet_spell",
                                  "pet_spell_cooldown"})
            note("SPELLS_UNKNOWN", drop(table, [&](const Row& row) {
                return !has(known->spells, number(row[at(table, "spell")]));
            }));
        for (const char* table : {"character_queststatus",
                                  "character_queststatus_rewarded",
                                  "character_queststatus_daily",
                                  "character_queststatus_weekly",
                                  "character_queststatus_monthly",
                                  "character_queststatus_seasonal"})
            note("QUESTS_UNKNOWN", drop(table, [&](const Row& row) {
                return !has(known->quests, number(row[at(table, "quest")]));
            }));
        const size_t achievement = at("character_achievement", "achievement");
        note("ACHIEVEMENTS_UNKNOWN",
             drop("character_achievement", [&](const Row& row) {
                 return !known->achievements.count(
                     static_cast<uint32_t>(number(row[achievement])));
             }));
        note("ACHIEVEMENTS_OF_ACCOUNT",
             drop("character_achievement", [&](const Row& row) {
                 return (known->achievements.at(
                             static_cast<uint32_t>(number(row[achievement]))) &
                         (kAchievementGuild | kAchievementAccount)) != 0;
             }));
    }

    // The character itself, freed from its old server and its administrators.
    auto set = [&](const char* column, const std::string& text) {
        Value& value = field(column);
        const bool changed = value.null || value.text != text;
        value = Value{false, text};
        return changed;
    };
    const uint64_t flags = number(field("playerFlags"));
    const uint64_t logins = number(field("at_login"));
    bool rights = (flags & (0x8 | 0x8000 | 0x80000 | 0x400000)) != 0;
    rights |= set("extra_flags", "0");
    rights |= (logins & ~static_cast<uint64_t>(kFirstLogin)) != 0;
    rights |= set("grantableLevels", "0");
    note("ADMIN_STATE_LEFT_OUT", rights);
    set("at_login", std::to_string(logins & kFirstLogin));
    // Without its mark the server does not read the void storage and empties it
    // the next time it saves the character.
    set("playerFlags", std::to_string(
        (flags & kKeptPlayerFlags) |
        (rows("character_void_storage").empty() ? 0 : kVoidStorageOpened)));
    for (const Column& column : main.columns)
        if (column.name.rfind("project_", 0) == 0 ||
            column.name.rfind("delete", 0) == 0)
            field(column.name.c_str()) = Value{true, ""};
    set("online", "0");
    set("latency", "0");

    // Not inside a dungeon, on a ship or in flight on a server that knows
    // nothing of it.
    Place home;
    bool has_home = false;
    if (!rows("character_homebind").empty()) {
        const Row& row = rows("character_homebind")[0];
        home.map = static_cast<uint32_t>(
            number(row[at("character_homebind", "mapId")]));
        home.zone = static_cast<uint32_t>(
            number(row[at("character_homebind", "zoneId")]));
        home.x = std::strtof(row[at("character_homebind", "posX")].text.c_str(),
                             nullptr);
        home.y = std::strtof(row[at("character_homebind", "posY")].text.c_str(),
                             nullptr);
        home.z = std::strtof(row[at("character_homebind", "posZ")].text.c_str(),
                             nullptr);
        has_home = !known || known->maps.count(home.map);
        if (!has_home)
            rows("character_homebind").clear();
    }
    if (!has_home && start) {
        home = *start;
        has_home = true;
    }
    const bool dead = (flags & kFlagGhost) || number(field("health")) == 0;
    const bool away = number(field("instance_id")) != 0 ||
        number(field("transguid")) != 0 || !field("taxi_path").text.empty() ||
        (known && !known->maps.count(
                      static_cast<uint32_t>(number(field("map")))));
    if ((dead || away) && has_home) {
        set("map", std::to_string(home.map));
        set("zone", std::to_string(home.zone));
        set("position_x", float_text(home.x));
        set("position_y", float_text(home.y));
        set("position_z", float_text(home.z));
        set("orientation", float_text(home.o));
        note("PLACED_AT_HOME");
    }
    if (dead) {
        set("health", "1");
        note("REVIVED");
    }
    set("death_expire_time", "0");
    set("instance_id", "0");
    set("transguid", "0");
    for (const char* column : {"trans_x", "trans_y", "trans_z", "trans_o"})
        set(column, "0");
    set("taxi_path", "");
    set("taxi_path_point", "0");
    if (target && target->now && number(field("logout_time")) > target->now)
        set("logout_time", std::to_string(target->now));

    // New numbers. Nothing may point to a stranger here.
    set("account", std::to_string(target ? target->account : 0));
    if (target) {
        set("slot", std::to_string(target->slot));
        if (set("name", target->name))
            note("DECLINED_NAME_LEFT_OUT",
                 drop("character_declinedname", [](const Row&) { return true; }));
    }
    std::map<uint64_t, uint64_t> new_items;
    std::map<uint64_t, uint64_t> new_pets;
    for (uint64_t guid : kept)
        new_items[guid] = target ? target->first_item + new_items.size() : guid;
    for (uint64_t id : pets)
        new_pets[id] = target ? target->first_pet + new_pets.size() : id;
    if (target && ((!kept.empty() && target->first_item + kept.size() > 0xFFFFFFF0ULL) ||
                   (!pets.empty() && target->first_pet + pets.size() > 0xFFFFFFF0ULL) ||
                   target->guid > 0x7FFFFFFFU || target->guid == 0))
        refuse("CHARACTER_NUMBERS_EXHAUSTED");
    const uint64_t new_self = target ? target->guid : self;
    size_t makers = 0;
    for (const Table& table : tables()) {
        uint64_t running = 0;
        for (Row& row : rows(table.name.c_str())) {
            for (size_t i = 0; i < row.size(); ++i) {
                const uint64_t old = number(row[i]);
                uint64_t made = old;
                switch (table.columns[i].role) {
                    case Role::Plain: continue;
                    case Role::Self: made = new_self; break;
                    case Role::Item: made = new_items.at(old); break;
                    case Role::ItemOrNone: made = old ? new_items.at(old) : 0; break;
                    case Role::Pet: made = new_pets.at(old); break;
                    case Role::SetNumber:
                        made = target ? target->first_set + running : old;
                        break;
                    case Role::VoidNumber:
                        made = target ? target->first_void + running : old;
                        break;
                    case Role::Creator:
                        made = old == self ? new_self : 0;
                        makers += old != 0 && old != self;
                        break;
                    case Role::Caster:
                        made = old ? kPlayerHigh | new_self : 0;
                        break;
                    case Role::CastItem: {
                        auto item = (old & ~0xFFFFFFFFULL) == kItemHigh ?
                                        new_items.find(old & 0xFFFFFFFFULL) :
                                        new_items.end();
                        made = item == new_items.end() ? 0 : kItemHigh | item->second;
                        break;
                    }
                }
                row[i] = Value{false, std::to_string(made)};
            }
            ++running;
        }
    }
    note("MAKERS_LEFT_OUT", makers);
    for (Row& row : rows("character_equipmentsets")) {
        const size_t first = at("character_equipmentsets", "item0");
        for (size_t i = first; i < first + 19; ++i)
            if (const uint64_t old = number(row[i]))
                row[i].text = std::to_string(new_items.at(old));
    }
    if (!dump.own)
        note("PARTS_NOT_IN_FILE");
    for (auto it = out.rows.begin(); it != out.rows.end();)
        it = it->second.empty() ? out.rows.erase(it) : std::next(it);
    return out;
}

// The tables of the client --------------------------------------------------

// A WDBC or WDB2 table, read as the server reads it: what follows the texts is
// of no interest, what is missing is an error.
class ClientTable {
public:
    explicit ClientTable(const std::string& file) : file_(file)
    {
        const bool second = file.compare(0, 4, "WDB2") == 0;
        if (file.size() < (second ? 32U : 20U) ||
            (!second && file.compare(0, 4, "WDBC") != 0))
            refuse("CHARACTER_GAME_TABLE_INVALID");
        count_ = word(4);
        fields_ = word(8);
        size_ = word(12);
        texts_ = word(16);
        start_ = 20;
        if (second) {
            start_ = 32;
            if (word(24) > 12880) {             // the build it was made for
                if (file.size() < 48)
                    refuse("CHARACTER_GAME_TABLE_INVALID");
                const uint32_t least = word(32);
                const uint32_t most = word(36);
                start_ = 48;
                if (most != 0) {
                    if (most < least)
                        refuse("CHARACTER_GAME_TABLE_INVALID");
                    start_ += (static_cast<uint64_t>(most) - least + 1) * 6;
                }
            }
        }
        if (count_ == 0 || count_ > 4 * 1024 * 1024 || size_ < 4 || size_ > 65536 ||
            start_ + count_ * size_ + texts_ > file.size())
            refuse("CHARACTER_GAME_TABLE_INVALID");
    }

    uint64_t count() const { return count_; }
    uint64_t fields() const { return fields_; }
    uint64_t size() const { return size_; }

    uint32_t value(uint64_t row, size_t column) const
    {
        if (row >= count_ || (column + 1) * 4 > size_)
            refuse("CHARACTER_GAME_TABLE_INVALID");
        return word(start_ + row * size_ + column * 4);
    }

    std::string text(uint64_t row, size_t column) const
    {
        const uint64_t at = value(row, column);
        const uint64_t first = start_ + count_ * size_;
        if (at >= texts_)
            return "";
        const std::string_view all(file_.data() + first, texts_);
        const size_t end = all.find('\0', at);
        return end == std::string_view::npos ? "" :
                                               std::string(all.substr(at, end - at));
    }

private:
    uint32_t word(uint64_t at) const
    {
        uint32_t value = 0;
        std::memcpy(&value, file_.data() + at, 4);
        return value;
    }

    const std::string& file_;
    uint64_t count_ = 0, fields_ = 0, size_ = 0, texts_ = 0, start_ = 0;
};

// Numbers in the first column, with one more column.
inline std::map<uint32_t, uint32_t> read_client_table(const std::string& file,
                                                      size_t extra_column = 0)
{
    const ClientTable table(file);
    std::map<uint32_t, uint32_t> out;
    for (uint64_t i = 0; i < table.count(); ++i)
        out.emplace(table.value(i, 0), table.value(i, extra_column));
    return out;
}

// The names of some items from Item-sparse.db2 (ItemSparseEntry::Name). A table
// of another shape has none.
inline std::map<uint32_t, std::string> read_item_names(
    const std::string& file, const std::set<uint32_t>& wanted)
{
    const ClientTable table(file);
    std::map<uint32_t, std::string> out;
    if (table.fields() != 134 || table.size() != 134 * 4)
        return out;
    for (uint64_t i = 0; i < table.count(); ++i)
        if (wanted.count(table.value(i, 0))) {
            std::string name = table.text(i, 100);
            std::vector<uint32_t> letters;
            if (!name.empty() && name.size() <= 200 && decode_utf8(name, letters))
                out.emplace(table.value(i, 0), std::move(name));
        }
    return out;
}

}  // namespace loa_character

#endif
