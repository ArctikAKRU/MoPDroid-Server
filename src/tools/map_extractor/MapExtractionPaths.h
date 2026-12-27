#ifndef MAP_EXTRACTION_PATHS_H
#define MAP_EXTRACTION_PATHS_H

#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>

inline bool IsWdtTileActive(uint32_t flag)
{
    return (flag & 0x1u) != 0;
}

inline bool FormattedPathFits(int written, size_t size)
{
    return written >= 0 && static_cast<size_t>(written) < size;
}

inline bool FormatWorldMapWdtPath(char* output, size_t size, char const* mapName)
{
    if (!output || size == 0 || !mapName)
        return false;
    return FormattedPathFits(std::snprintf(output, size, "World\\Maps\\%s\\%s.wdt", mapName, mapName), size);
}

inline bool FormatWorldMapAdtPath(char* output, size_t size, char const* mapName, uint32_t adtX, uint32_t adtY)
{
    if (!output || size == 0 || !mapName)
        return false;
    return FormattedPathFits(std::snprintf(output, size, "World\\Maps\\%s\\%s_%u_%u.adt", mapName, mapName, adtX, adtY), size);
}

inline bool FormatMapOutputPath(char* output, size_t size, char const* outputRoot, uint32_t mapId, uint32_t wdtY, uint32_t wdtX)
{
    if (!output || size == 0 || !outputRoot)
        return false;
    return FormattedPathFits(std::snprintf(output, size, "%s/maps/%04u_%02u_%02u.map", outputRoot, mapId, wdtY, wdtX), size);
}

inline bool FormatMapTileName(char* output, size_t size, uint32_t mapId, uint32_t wdtY, uint32_t wdtX)
{
    if (!output || size == 0)
        return false;
    return FormattedPathFits(std::snprintf(output, size, "%04u_%02u_%02u.map", mapId, wdtY, wdtX), size);
}

inline bool FormatMapInventoryTrailer(char* output, size_t size, size_t tileCount)
{
    if (!output || size == 0 || tileCount > 0xffffffffull)
        return false;
    return FormattedPathFits(std::snprintf(output, size, "end %u", static_cast<uint32_t>(tileCount)), size);
}

inline bool ParseMapIdList(std::string const& text, std::vector<uint32_t>& ids)
{
    if (text.empty())
        return false;
    size_t pos = 0;
    while (pos <= text.size())
    {
        size_t end = text.find(',', pos);
        if (end == std::string::npos)
            end = text.size();
        if (end == pos || end - pos > 10)
            return false;
        uint64_t value = 0;
        for (size_t i = pos; i < end; ++i)
        {
            if (text[i] < '0' || text[i] > '9')
                return false;
            value = value * 10 + static_cast<uint64_t>(text[i] - '0');
            if (value > 0xffffffffull)
                return false;
        }
        ids.push_back(static_cast<uint32_t>(value));
        if (end == text.size())
            break;
        pos = end + 1;
    }
    return !ids.empty();
}

inline bool IsMapSelected(uint32_t mapId, std::vector<uint32_t> const& filter)
{
    if (filter.empty())
        return true;
    for (uint32_t id : filter)
        if (id == mapId)
            return true;
    return false;
}

#endif
