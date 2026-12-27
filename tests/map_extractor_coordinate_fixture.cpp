#include "MapExtractionPaths.h"
#include "LoadStatus.h"
#include "MapInventoryFormat.h"
#include "MapInventoryFile.h"

#include <cstdio>
#include <cstring>
#include <filesystem>
#include <string>
#include <unistd.h>
#include <vector>

namespace
{
struct TestTempDir
{
    std::string path;

    ~TestTempDir()
    {
        if (!path.empty())
        {
            std::error_code error;
            std::filesystem::remove_all(path, error);
        }
    }
};

bool ReadSmallFile(std::string const& path, std::string& content)
{
    FILE* file = std::fopen(path.c_str(), "rb");
    if (!file)
        return false;
    char buffer[512];
    content.clear();
    for (;;)
    {
        size_t got = std::fread(buffer, 1, sizeof(buffer), file);
        content.append(buffer, got);
        if (got < sizeof(buffer))
            break;
    }
    bool ok = std::ferror(file) == 0;
    if (std::fclose(file) != 0)
        ok = false;
    return ok;
}

bool ExpectEqual(std::string const& actual, std::string const& expected)
{
    return actual == expected;
}

bool CheckTile(std::string const& mapName, uint32_t mapId, uint32_t x, uint32_t y,
               std::string const& expectedAdt, std::string const& expectedMap)
{
    char adt[512];
    char map[512];
    if (!FormatWorldMapAdtPath(adt, sizeof(adt), mapName.c_str(), x, y))
        return false;
    if (!FormatMapOutputPath(map, sizeof(map), "/tmp/data", mapId, y, x))
        return false;
    return ExpectEqual(adt, expectedAdt) && ExpectEqual(map, expectedMap);
}
}

int main()
{
    char wdt[512];
    if (!FormatWorldMapWdtPath(wdt, sizeof(wdt), "NewRaceStartZone"))
        return 1;
    if (!ExpectEqual(wdt, "World\\Maps\\NewRaceStartZone\\NewRaceStartZone.wdt"))
        return 1;

    std::string longName(4096, 'x');
    char truncated[64];
    if (FormatWorldMapWdtPath(truncated, sizeof(truncated), longName.c_str()))
        return 7;
    if (FormatWorldMapAdtPath(truncated, sizeof(truncated), longName.c_str(), 1, 2))
        return 8;
    std::string longRoot(4096, 'r');
    if (FormatMapOutputPath(truncated, sizeof(truncated), longRoot.c_str(), 860, 2, 1))
        return 9;
    if (FormatWorldMapWdtPath(truncated, 4, "NewRaceStartZone"))
        return 10;
    if (FormatWorldMapWdtPath(nullptr, sizeof(truncated), "NewRaceStartZone"))
        return 11;

    char tileName[32];
    if (!FormatMapTileName(tileName, sizeof(tileName), 860, 29, 25) ||
        !ExpectEqual(tileName, "0860_29_25.map"))
        return 15;
    char tinyTile[8];
    if (FormatMapTileName(tinyTile, sizeof(tinyTile), 860, 29, 25))
        return 16;
    if (FormatMapTileName(nullptr, sizeof(tileName), 860, 29, 25) ||
        FormatMapTileName(tileName, 0, 860, 29, 25))
        return 17;

    char trailer[16];
    char tinyTrailer[6];
    if (!FormatMapInventoryTrailer(trailer, sizeof(trailer), 100) ||
        !ExpectEqual(trailer, "end 100"))
        return 18;
    if (!FormatMapInventoryTrailer(tinyTrailer, sizeof(tinyTrailer), 0) ||
        !ExpectEqual(tinyTrailer, "end 0"))
        return 19;
    if (FormatMapInventoryTrailer(tinyTrailer, 5, 0) ||
        FormatMapInventoryTrailer(nullptr, sizeof(trailer), 0) ||
        FormatMapInventoryTrailer(trailer, 0, 0) ||
        FormatMapInventoryTrailer(trailer, sizeof(trailer),
            static_cast<size_t>(0x100000000ull)))
        return 20;

    if (ClassifyFileLoad(false, true, false, false, 0, 0, false) !=
            FileLoadStatus::Missing ||
        ClassifyFileLoad(false, false, false, false, 0, 0, false) !=
            FileLoadStatus::OpenError ||
        ClassifyFileLoad(true, false, false, false, 0, 0, false) !=
            FileLoadStatus::ReadError ||
        ClassifyFileLoad(true, false, true, true, 3, 4, true) !=
            FileLoadStatus::ReadError ||
        ClassifyFileLoad(true, false, true, true, 4, 4, false) !=
            FileLoadStatus::FormatError ||
        ClassifyFileLoad(true, false, true, true, 4, 4, true) !=
            FileLoadStatus::Ok)
        return 21;

    {
        struct WriterCase
        {
            uint32_t mapId;
            bool present;
            std::vector<std::string> tiles;
            char const* expected;
        };
        WriterCase cases[] = {
            {862, false, {}, "map 862 absent\nend 0\n"},
            {860, true, {}, "map 860 present\nend 0\n"},
            {860, true, {"0860_29_25.map", "0860_29_26.map"},
                "map 860 present\nmaps/0860_29_25.map\n"
                "maps/0860_29_26.map\nend 2\n"}};
        for (WriterCase const& item : cases)
        {
            FILE* file = std::tmpfile();
            if (!file)
                return 22;
            bool written = WriteMapInventoryStream(file, item.mapId,
                item.present, item.tiles);
            if (!written || fflush(file) != 0 ||
                std::fseek(file, 0, SEEK_SET) != 0)
            {
                std::fclose(file);
                return 23;
            }
            char buffer[256];
            size_t got = std::fread(buffer, 1, sizeof(buffer), file);
            std::fclose(file);
            if (got != std::strlen(item.expected) ||
                std::memcmp(buffer, item.expected, got) != 0)
                return 24;
        }
        FILE* full = std::fopen("/dev/full", "wb");
        if (full)
        {
            bool written = WriteMapInventoryStream(full, 860, true,
                {"0860_29_25.map"});
            int closeResult = std::fclose(full);
            if (written && closeResult == 0)
                return 25;
        }
        FILE* invalid = std::tmpfile();
        if (!invalid)
            return 26;
        bool badAbsent = WriteMapInventoryStream(invalid, 862, false,
            {"0860_29_25.map"});
        std::vector<std::string> tooMany(4097, "0860_29_25.map");
        bool badCount = WriteMapInventoryStream(invalid, 860, true, tooMany);
        std::vector<std::string> maxTiles(4096, "0860_29_25.map");
        std::fseek(invalid, 0, SEEK_SET);
        bool maxCount = WriteMapInventoryStream(invalid, 860, true, maxTiles);
        std::fclose(invalid);
        if (badAbsent || badCount || !maxCount)
            return 26;
    }
    {
        struct CookieState
        {
            size_t accepted;
            size_t failAfter;
        };
        CookieState state = {0, 0};
        auto writeCookie = [](void* cookie, char const* buffer, size_t size) -> ssize_t
        {
            CookieState* state = static_cast<CookieState*>(cookie);
            if (state->accepted >= state->failAfter)
                return -1;
            size_t room = state->failAfter - state->accepted;
            size_t count = size < room ? size : room;
            (void)buffer;
            state->accepted += count;
            return static_cast<ssize_t>(count);
        };
        cookie_io_functions_t functions = {};
        functions.write = writeCookie;
        FILE* cookie = fopencookie(&state, "w", functions);
        if (!cookie)
            return 27;
        state.failAfter = std::strlen(
            "map 860 present\nmaps/0860_29_25.map\n");
        bool written = WriteMapInventoryStream(cookie, 860, true,
            {"0860_29_25.map"});
        int closeResult = std::fclose(cookie);
        if (written && closeResult == 0)
            return 27;
    }
    {
        char pattern[] = "/tmp/map-inventory-file.XXXXXX";
        char* root = mkdtemp(pattern);
        if (!root)
            return 28;
        TestTempDir temp;
        temp.path = root;
        std::string const finalPath = temp.path + "/inventory.txt";
        std::string const tempPath = finalPath + ".tmp";
        std::string content;
        if (!WriteMapInventoryFile(finalPath.c_str(), 860, true,
                {"0860_29_25.map"}) ||
            !ReadSmallFile(finalPath, content) ||
            !ExpectEqual(content,
                "map 860 present\nmaps/0860_29_25.map\nend 1\n") ||
            std::fopen(tempPath.c_str(), "rb") != nullptr)
            return 29;
        FILE* stale = std::fopen(tempPath.c_str(), "wb");
        if (!stale || std::fputs("stale", stale) < 0 ||
            std::fclose(stale) != 0)
            return 30;
        if (!WriteMapInventoryFile(finalPath.c_str(), 862, false, {}) ||
            !ReadSmallFile(finalPath, content) ||
            !ExpectEqual(content, "map 862 absent\nend 0\n") ||
            std::fopen(tempPath.c_str(), "rb") != nullptr)
            return 31;
        if (WriteMapInventoryFile(finalPath.c_str(), 862, false,
                {"0860_29_25.map"}) ||
            !ReadSmallFile(finalPath, content) ||
            !ExpectEqual(content, "map 862 absent\nend 0\n") ||
            std::fopen(tempPath.c_str(), "rb") != nullptr)
            return 32;
        std::string const blockedPath = temp.path + "/blocked";
        if (!std::filesystem::create_directory(blockedPath))
            return 33;
        if (WriteMapInventoryFile(blockedPath.c_str(), 860, true,
                {"0860_29_25.map"}) ||
            std::fopen((blockedPath + ".tmp").c_str(), "rb") != nullptr)
            return 34;
        std::string const collidePath = temp.path + "/collide";
        if (!std::filesystem::create_directory(collidePath + ".tmp"))
            return 35;
        if (WriteMapInventoryFile(collidePath.c_str(), 860, true,
                {"0860_29_25.map"}) ||
            !std::filesystem::is_directory(collidePath + ".tmp"))
            return 36;
        if (WriteMapInventoryFile((temp.path + "/missing/inventory.txt").c_str(),
                860, true, {"0860_29_25.map"}))
            return 37;
    }

    {
        std::vector<uint32_t> ids;
        if (!ParseMapIdList("860,1,723", ids) || ids.size() != 3 || ids[0] != 860 ||
            ids[1] != 1 || ids[2] != 723)
            return 12;
        if (ParseMapIdList("", ids) || ParseMapIdList("860,", ids) ||
            ParseMapIdList(",860", ids) || ParseMapIdList("860,x", ids) ||
            ParseMapIdList("4294967296", ids))
            return 13;
        if (!IsMapSelected(860, {}) || IsMapSelected(860, {1, 723}) ||
            !IsMapSelected(860, {1, 860}))
            return 14;
    }

    uint32_t map860Flags[64][64] = {};
    map860Flags[29][25] = 0x1;
    if (!IsWdtTileActive(map860Flags[29][25]) || IsWdtTileActive(map860Flags[25][29]))
        return 2;
    if (!CheckTile("NewRaceStartZone", 860, 25, 29,
                   "World\\Maps\\NewRaceStartZone\\NewRaceStartZone_25_29.adt",
                   "/tmp/data/maps/0860_29_25.map"))
        return 3;

    uint32_t swappedFlags[64][64] = {};
    swappedFlags[12][34] = 0x1;
    uint32_t activeCount = 0;
    for (uint32_t y = 0; y < 64; ++y)
    {
        for (uint32_t x = 0; x < 64; ++x)
        {
            if (!IsWdtTileActive(swappedFlags[y][x]))
                continue;
            ++activeCount;
            if (y != 12 || x != 34)
                return 4;
            if (!CheckTile("SwappedAxesFixture", 999, x, y,
                           "World\\Maps\\SwappedAxesFixture\\SwappedAxesFixture_34_12.adt",
                           "/tmp/data/maps/0999_12_34.map"))
                return 5;
        }
    }
    if (activeCount != 1)
        return 6;
    return 0;
}
