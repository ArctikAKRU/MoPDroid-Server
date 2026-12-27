#ifndef MAP_INVENTORY_FORMAT_H
#define MAP_INVENTORY_FORMAT_H

#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>

#include "MapExtractionPaths.h"

inline bool WriteMapInventoryStream(FILE* output, uint32_t mapId, bool present,
    std::vector<std::string> const& tiles)
{
    if (!output || (!present && !tiles.empty()) || tiles.size() > 4096)
        return false;
    char trailer[32];
    if (!FormatMapInventoryTrailer(trailer, sizeof(trailer),
            present ? tiles.size() : 0))
        return false;
    if (fprintf(output, "map %u %s\n", mapId, present ? "present" : "absent") < 0)
        return false;
    if (present)
    {
        for (std::string const& tile : tiles)
            if (fprintf(output, "maps/%s\n", tile.c_str()) < 0)
                return false;
    }
    if (fflush(output) != 0 || ferror(output) != 0)
        return false;
    if (fprintf(output, "%s\n", trailer) < 0)
        return false;
    return fflush(output) == 0 && ferror(output) == 0;
}

#endif
