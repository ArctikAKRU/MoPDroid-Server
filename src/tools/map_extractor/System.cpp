/*
 * Copyright (C) 2011-2016 Project SkyFire <http://www.projectskyfire.org/>
 * Copyright (C) 2008-2016 TrinityCore <http://www.trinitycore.org/>
 * Copyright (C) 2005-2016 MaNGOS <http://getmangos.com/>
 *
 * This program is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by the
 * Free Software Foundation; either version 3 of the License, or (at your
 * option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for
 * more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with this program. If not, see <http://www.gnu.org/licenses/>.
 */

#define _CRT_SECURE_NO_DEPRECATE

#include <stdio.h>
#include <deque>
#include <list>
#include <cstdlib>
#include <vector>
#include <algorithm>
#include <cctype>
#include <set>
#include <cstring>
#include <string>

#ifdef _WIN32
#include "direct.h"
#else
#include <sys/stat.h>
#include <unistd.h>
#define ERROR_PATH_NOT_FOUND ERROR_FILE_NOT_FOUND
#endif

#include "StormLib.h"
#include "../SourceProblem.h"
#include "dbcfile.h"

#include "adt.h"
#include "wdt.h"
#include "MapExtractionPaths.h"
#include "MapInventoryFormat.h"
#include "MapInventoryFile.h"
#include <fcntl.h>
#include <filesystem>

#if defined( __GNUC__ )
    #define _open   open
    #define _close close
    #ifndef O_BINARY
        #define O_BINARY 0
    #endif
#else
    #include <io.h>
#endif

#ifdef O_LARGEFILE
    #define OPEN_FLAGS (O_RDONLY | O_BINARY | O_LARGEFILE)
#else
    #define OPEN_FLAGS (O_RDONLY | O_BINARY)
#endif

HANDLE WorldMpq = NULL;
HANDLE LocaleMpq = NULL;

// Archives that make up LocaleMpq, in load order: the base archive, the locale archive, then every patch archive
std::vector<std::basic_string<TCHAR>> LocaleMpqChain;
// The same for WorldMpq
std::vector<std::basic_string<TCHAR>> WorldMpqChain;

SourceProblems Problems;

bool CONF_probeSource = false;
char const* CONF_probeLocale = nullptr;
bool CONF_probeQuiet = false;

#define QUIET_TPRINTF(...) do { if (!CONF_probeQuiet) _tprintf(__VA_ARGS__); } while (0)
#define QUIET_PRINTF(...) do { if (!CONF_probeQuiet) printf(__VA_ARGS__); } while (0)

// Extraction results, printed as a summary at the end
uint32 ExtractedFileCount = 0;
std::vector<std::string> FailedFiles;
std::vector<std::string> RecoveredFiles;

typedef struct
{
    char name[64];
    uint32 id;
} map_id;

map_id *map_ids;
uint16 *LiqType;
size_t LiqTypeSize = 0;
char output_path[128] = ".";
char input_path[128] = ".";

// **************************************************
// Extractor options
// **************************************************
enum Extract
{
    EXTRACT_MAP    = 1,
    EXTRACT_DBC    = 2,
    EXTRACT_CAMERA = 4
};

// Select data for extract
int   CONF_extract = EXTRACT_MAP | EXTRACT_DBC | EXTRACT_CAMERA;

// This option allow limit minimum height to some value (Allow save some memory)
bool  CONF_allow_height_limit = true;
float CONF_use_minHeight = -500.0f;

// This option allow use float to int conversion
bool  CONF_allow_float_to_int   = false;
float CONF_float_to_int8_limit  = 2.0f;      // Max accuracy = val/256
float CONF_float_to_int16_limit = 2048.0f;   // Max accuracy = val/65536
float CONF_flat_height_delta_limit = 0.005f; // If max - min less this value - surface is flat
float CONF_flat_liquid_delta_limit = 0.001f; // If max - min less this value - liquid surface is flat

uint32 CONF_TargetBuild = 18273;              // 5.4.8 18273 -- current build is 18414, but Blizz didnt rename the MPQ files

// List MPQ for extract maps from
char const* CONF_mpq_list[] =
{
    "world.MPQ",
    "model.MPQ",
    "misc.MPQ",
    "expansion1.MPQ",
    "expansion2.MPQ",
    "expansion3.MPQ",
    "expansion4.MPQ"
};

std::vector<uint32> CONF_map_filter;
std::string CONF_inventoryPath;

uint32 const Builds[] = {16016, 16048, 16057, 16309, 16357, 16516, 16650, 16844, 16965, 17116, 17266, 17325, 17345, 17538, 17645, 17688, 17898, 18273, 0};
//#define LAST_DBC_IN_DATA_BUILD 13623    // after this build mpqs with dbc are back to locale folder
#define NEW_BASE_SET_BUILD  15211

char const* Locales[] =
{
    "enGB", "enUS",
    "deDE", "esES",
    "frFR", "koKR",
    "zhCN", "zhTW",
    "enCN", "enTW",
    "esMX", "ruRU",
    "ptBR", "ptPT",
    "itIT",
};

TCHAR const* LocalesT[] =
{
    _T("enGB"), _T("enUS"),
    _T("deDE"), _T("esES"),
    _T("frFR"), _T("koKR"),
    _T("zhCN"), _T("zhTW"),
    _T("enCN"), _T("enTW"),
    _T("esMX"), _T("ruRU"),
    _T("ptBR"), _T("ptPT"),
    _T("itIT"),
};

#define LOCALES_COUNT 15

void CreateDir(std::filesystem::path const& path)
{
    namespace fs = std::filesystem;
    std::error_code error;
    if (fs::is_directory(path, error))
        return;

    // Also creates a missing output folder (-o) instead of aborting on an uncaught exception
    fs::create_directories(path, error);
    if (!fs::is_directory(path))
    {
        printf("Fatal error: unable to create directory '%s' (%s)\n", path.string().c_str(), error.message().c_str());
        exit(1);
    }
}

bool FileExists(TCHAR const* fileName)
{
    int fp = _open(fileName, OPEN_FLAGS);
    if(fp != -1)
    {
        _close(fp);
        return true;
    }

    return false;
}

void Usage(char const* prg)
{
    printf(
        "Usage:\n"\
        "%s -[var] [value]\n"\
        "-i set input path\n"\
        "-o set output path\n"\
        "-e extract only MAP(1)/DBC(2)/CAMERA(4) - standard: all(7)\n"\
        "-f height stored as int (less map size but lost some accuracy) 1 by default\n"\
        "-b target build (default %u)\n"\
        "-m comma-separated map IDs (default all)\n"\
        "-n write per-map WDT tile inventory to file (requires a single -m map and MAP extraction)\n"\
        "Example: %s -f 0 -i \"c:\\games\\game\"", prg, CONF_TargetBuild, prg);
    exit(1);
}

void HandleArgs(int argc, char* arg[])
{
    for (int c = 1; c < argc; ++c)
    {
        // i - input path
        // o - output path
        // e - extract only MAP(1)/DBC(2) - standard both(3)
        // f - use float to int conversion
        // h - limit minimum height
        // b - target client build
        // m - comma-separated map IDs to extract (all if omitted)
        if (arg[c][0] != '-')
            Usage(arg[0]);

        if (strcmp(arg[c], "--probe-source") == 0)
        {
            if (c + 1 < argc && arg[c + 1][0] != '\0')
            {
                CONF_probeSource = true;
                CONF_probeLocale = arg[++c];
                continue;
            }
            Usage(arg[0]);
        }

        switch (arg[c][1])
        {
            case 'i':
                if (c + 1 < argc &&
                    strlen(arg[c + 1]) < sizeof(input_path))
                    strcpy(input_path, arg[c++ + 1]);
                else
                    Usage(arg[0]);
                break;
            case 'o':
                if (c + 1 < argc &&
                    strlen(arg[c + 1]) < sizeof(output_path))
                    strcpy(output_path, arg[c++ + 1]);
                else
                    Usage(arg[0]);
                break;
            case 'f':
                if (c + 1 < argc)                            // all ok
                    CONF_allow_float_to_int = atoi(arg[c++ + 1])!=0;
                else
                    Usage(arg[0]);
                break;
            case 'e':
                if (c + 1 < argc)                            // all ok
                {
                    CONF_extract = atoi(arg[c++ + 1]);
                    if (!(CONF_extract > 0 && CONF_extract <= 7))
                        Usage(arg[0]);
                }
                else
                    Usage(arg[0]);
                break;
            case 'b':
                if (c + 1 < argc)                            // all ok
                    CONF_TargetBuild = atoi(arg[c++ + 1]);
                else
                    Usage(arg[0]);
                break;
            case 'm':
                if (c + 1 < argc)
                {
                    if (!CONF_map_filter.empty() ||
                        !ParseMapIdList(arg[c + 1], CONF_map_filter))
                        Usage(arg[0]);
                    ++c;
                }
                else
                    Usage(arg[0]);
                break;
            case 'n':
                if (c + 1 < argc && arg[c + 1][0] != '\0')
                    CONF_inventoryPath = arg[c + 1], ++c;
                else
                    Usage(arg[0]);
                break;
            default:
                Usage(arg[0]);
        }
    }
    if (!CONF_inventoryPath.empty())
    {
        if ((CONF_extract & EXTRACT_MAP) == 0 ||
            CONF_map_filter.size() != 1)
            Usage(arg[0]);
    }
}

bool ReadComponentBuild(int locale, uint32* outBuild, std::string* outError)
{
    if (outBuild == nullptr || outError == nullptr)
        return false;
    *outBuild = 0;
    outError->clear();
    std::string filename = std::string("component.wow-") + Locales[locale] + ".txt";
    HANDLE dbcFile = NULL;
    if (!SFileOpenFileEx(LocaleMpq, filename.c_str(), SFILE_OPEN_PATCHED_FILE, &dbcFile))
    {
        *outError = "component_missing";
        return false;
    }
    DWORD highSize = 0;
    DWORD fileSize = SFileGetFileSize(dbcFile, &highSize);
    if (fileSize == SFILE_INVALID_SIZE || highSize != 0 || fileSize == 0 ||
        fileSize > 64u * 1024u)
    {
        SFileCloseFile(dbcFile);
        *outError = "component_size";
        return false;
    }
    std::string text(fileSize, '\0');
    DWORD readBytes = 0;
    bool readOk = SFileReadFile(dbcFile, &text[0], fileSize, &readBytes, NULL) != 0;
    SFileCloseFile(dbcFile);
    if (!readOk || readBytes != fileSize)
    {
        *outError = "component_read";
        return false;
    }
    static char const* const KEY = "version=\"";
    size_t const keyLength = strlen(KEY);
    size_t pos = 0;
    bool found = false;
    uint32 parsed = 0;
    while ((pos = text.find(KEY, pos)) != std::string::npos)
    {
        size_t valueStart = pos + keyLength;
        size_t valueEnd = text.find('"', valueStart);
        if (valueEnd == std::string::npos || valueEnd <= valueStart ||
            valueEnd - valueStart > 6)
        {
            *outError = "component_format";
            return false;
        }
        uint32 value = 0;
        for (size_t i = valueStart; i < valueEnd; ++i)
        {
            unsigned char ch = static_cast<unsigned char>(text[i]);
            if (!std::isdigit(ch))
            {
                *outError = "component_format";
                return false;
            }
            value = value * 10u + static_cast<uint32>(ch - '0');
        }
        if (value == 0 || (found && value != parsed))
        {
            *outError = "component_ambiguous";
            return false;
        }
        found = true;
        parsed = value;
        pos = valueEnd + 1;
    }
    if (!found)
    {
        *outError = "component_format";
        return false;
    }
    *outBuild = parsed;
    return true;
}

uint32 ReadBuild(int locale)
{
    uint32 build = 0;
    std::string error;
    if (!ReadComponentBuild(locale, &build, &error))
    {
        std::string filename = std::string("component.wow-") + Locales[locale] + ".txt";
        printf("Fatal error: Invalid %s file format (%s)!\n", filename.c_str(), error.c_str());
        Problems.Explain(LocaleMpq, LocaleMpqChain, filename.c_str());
        exit(1);
    }
    return build;
}

uint32 ReadMapDBC()
{
    printf("Read Map.dbc file... ");

    HANDLE dbcFile;
    if (!SFileOpenFileEx(LocaleMpq, "DBFilesClient\\Map.dbc", SFILE_OPEN_PATCHED_FILE, &dbcFile))
    {
        printf("Fatal error: Cannot find Map.dbc in archive!\n");
        Problems.Explain(LocaleMpq, LocaleMpqChain, "DBFilesClient\\Map.dbc");
        exit(1);
    }

    DBCFile dbc(dbcFile);
    if (!dbc.open())
    {
        printf("Fatal error: Invalid Map.dbc file format!\n");
        Problems.Explain(LocaleMpq, LocaleMpqChain, "DBFilesClient\\Map.dbc");
        exit(1);
    }

    size_t map_count = dbc.getRecordCount();
    map_ids = new map_id[map_count];
    for(uint32 x = 0; x < map_count; ++x)
    {
        map_ids[x].id = dbc.getRecord(x).getUInt(0);
        snprintf(map_ids[x].name, sizeof(map_ids[x].name), "%s", dbc.getRecord(x).getString(1));
    }

    SFileCloseFile(dbcFile);
    printf("Done! (%u maps loaded)\n", uint32(map_count));
    return map_count;
}

void ReadLiquidTypeTableDBC()
{
    printf("Read LiquidType.dbc file...");

    HANDLE dbcFile;
    if (!SFileOpenFileEx(LocaleMpq, "DBFilesClient\\LiquidType.dbc", SFILE_OPEN_PATCHED_FILE, &dbcFile))
    {
        printf("Fatal error: Cannot find LiquidType.dbc in archive!\n");
        Problems.Explain(LocaleMpq, LocaleMpqChain, "DBFilesClient\\LiquidType.dbc");
        exit(1);
    }

    DBCFile dbc(dbcFile);
    if (!dbc.open())
    {
        printf("Fatal error: Invalid LiquidType.dbc file format!\n");
        Problems.Explain(LocaleMpq, LocaleMpqChain, "DBFilesClient\\LiquidType.dbc");
        exit(1);
    }

    size_t LiqType_count = dbc.getRecordCount();
    size_t LiqType_maxid = dbc.getMaxId();
    LiqType = new uint16[LiqType_maxid + 1];
    LiqTypeSize = LiqType_maxid + 1;
    memset(LiqType, 0xff, (LiqType_maxid + 1) * sizeof(uint16));

    for (uint32 x = 0; x < LiqType_count; ++x)
        LiqType[dbc.getRecord(x).getUInt(0)] = dbc.getRecord(x).getUInt(3);

    SFileCloseFile(dbcFile);
    printf("Done! (%zu LiqTypes loaded)\n", LiqType_count);
}

//
// Adt file convertor function and data
//

// Map file format data
static char const* MAP_MAGIC         = "MAPS";
static uint32 const MAP_VERSION_MAGIC = 10;
static char const* MAP_AREA_MAGIC    = "AREA";
static char const* MAP_HEIGHT_MAGIC  = "MHGT";
static char const* MAP_LIQUID_MAGIC  = "MLIQ";

struct map_fileheader
{
    uint32 mapMagic;
    uint32 versionMagic;
    uint32 buildMagic;
    uint32 areaMapOffset;
    uint32 areaMapSize;
    uint32 heightMapOffset;
    uint32 heightMapSize;
    uint32 liquidMapOffset;
    uint32 liquidMapSize;
    uint32 holesOffset;
    uint32 holesSize;
};

#define MAP_AREA_NO_AREA      0x0001

struct map_areaHeader
{
    uint32 fourcc;
    uint16 flags;
    uint16 gridArea;
};

#define MAP_HEIGHT_NO_HEIGHT            0x0001
#define MAP_HEIGHT_AS_INT16             0x0002
#define MAP_HEIGHT_AS_INT8              0x0004
#define MAP_HEIGHT_HAS_FLIGHT_BOUNDS    0x0008

struct map_heightHeader
{
    uint32 fourcc;
    uint32 flags;
    float  gridHeight;
    float  gridMaxHeight;
};

#define MAP_LIQUID_TYPE_NO_WATER    0x00
#define MAP_LIQUID_TYPE_WATER       0x01
#define MAP_LIQUID_TYPE_OCEAN       0x02
#define MAP_LIQUID_TYPE_MAGMA       0x04
#define MAP_LIQUID_TYPE_SLIME       0x08

#define MAP_LIQUID_TYPE_DARK_WATER  0x10
#define MAP_LIQUID_TYPE_WMO_WATER   0x20


#define MAP_LIQUID_NO_TYPE    0x0001
#define MAP_LIQUID_NO_HEIGHT  0x0002

struct map_liquidHeader
{
    uint32 fourcc;
    uint16 flags;
    uint16 liquidType;
    uint8  offsetX;
    uint8  offsetY;
    uint8  width;
    uint8  height;
    float  liquidLevel;
};

float selectUInt8StepStore(float maxDiff)
{
    return 255 / maxDiff;
}

float selectUInt16StepStore(float maxDiff)
{
    return 65535 / maxDiff;
}
// Temporary grid data store
uint16 area_ids[ADT_CELLS_PER_GRID][ADT_CELLS_PER_GRID];

float V8[ADT_GRID_SIZE][ADT_GRID_SIZE];
float V9[ADT_GRID_SIZE+1][ADT_GRID_SIZE+1];
uint16 uint16_V8[ADT_GRID_SIZE][ADT_GRID_SIZE];
uint16 uint16_V9[ADT_GRID_SIZE+1][ADT_GRID_SIZE+1];
uint8  uint8_V8[ADT_GRID_SIZE][ADT_GRID_SIZE];
uint8  uint8_V9[ADT_GRID_SIZE+1][ADT_GRID_SIZE+1];

uint16 liquid_entry[ADT_CELLS_PER_GRID][ADT_CELLS_PER_GRID];
uint8 liquid_flags[ADT_CELLS_PER_GRID][ADT_CELLS_PER_GRID];
bool  liquid_show[ADT_GRID_SIZE][ADT_GRID_SIZE];
float liquid_height[ADT_GRID_SIZE+1][ADT_GRID_SIZE+1];

int16 flight_box_max[3][3];
int16 flight_box_min[3][3];

bool ConvertADT(char *filename, char *filename2, int /*cell_y*/, int /*cell_x*/, uint32 build)
{
    ADT_file adt;
    remove(filename2);

    if (!adt.loadFile(WorldMpq, filename))
    {
        // The map says that this tile exists. A server without it has a hole there, so nothing is left out quietly:
        // a complete client has every tile its maps list (all 9691 of the enGB original), each one readable.
        FailedFiles.push_back(filename);
        Problems.Explain(WorldMpq, WorldMpqChain, filename,
            adt.GetLoadStatus() == FileLoadStatus::FormatError ? 0 : adt.GetLoadError());
        return false;
    }

    memset(liquid_show, 0, sizeof(liquid_show));
    memset(liquid_flags, 0, sizeof(liquid_flags));
    memset(liquid_entry, 0, sizeof(liquid_entry));

    // Prepare map header
    map_fileheader map;
    map.mapMagic = *reinterpret_cast<uint32 const*>(MAP_MAGIC);
    map.versionMagic = MAP_VERSION_MAGIC;
    map.buildMagic = build;

    // Get area flags data
    for (int i = 0; i < ADT_CELLS_PER_GRID; ++i)
        for (int j = 0; j < ADT_CELLS_PER_GRID; ++j)
            area_ids[i][j] = adt.cells[i][j]->areaid;

    //============================================
    // Try pack area data
    //============================================
    bool fullAreaData = false;
    uint32 areaId = area_ids[0][0];
    for (int y = 0; y < ADT_CELLS_PER_GRID; y++)
    {
        for (int x = 0; x < ADT_CELLS_PER_GRID; x++)
        {
            if (area_ids[y][x] != areaId)
            {
                fullAreaData = true;
                break;
            }
        }
    }

    map.areaMapOffset = sizeof(map);
    map.areaMapSize   = sizeof(map_areaHeader);

    map_areaHeader areaHeader;
    areaHeader.fourcc = *(uint32 const*)MAP_AREA_MAGIC;
    areaHeader.flags = 0;
    if (fullAreaData)
    {
        areaHeader.gridArea = 0;
        map.areaMapSize += sizeof(area_ids);
    }
    else
    {
        areaHeader.flags |= MAP_AREA_NO_AREA;
        areaHeader.gridArea = static_cast<uint16>(areaId);
    }

    //
    // Get Height map from grid
    //
    for (int i = 0; i < ADT_CELLS_PER_GRID; i++)
    {
        for (int j = 0; j < ADT_CELLS_PER_GRID; j++)
        {
            adt_MCNK * cell = adt.cells[i][j];
            if (!cell)
                continue;
            // Height values for triangles stored in order:
            // 1     2     3     4     5     6     7     8     9
            //    10    11    12    13    14    15    16    17
            // 18    19    20    21    22    23    24    25    26
            //    27    28    29    30    31    32    33    34
            // . . . . . . . .
            // For better get height values merge it to V9 and V8 map
            // V9 height map:
            // 1     2     3     4     5     6     7     8     9
            // 18    19    20    21    22    23    24    25    26
            // . . . . . . . .
            // V8 height map:
            //    10    11    12    13    14    15    16    17
            //    27    28    29    30    31    32    33    34
            // . . . . . . . .

            // Set map height as grid height
            for (int y = 0; y <= ADT_CELL_SIZE; y++)
            {
                int cy = i * ADT_CELL_SIZE + y;
                for (int x = 0; x <= ADT_CELL_SIZE; x++)
                {
                    int cx = j * ADT_CELL_SIZE + x;
                    V9[cy][cx] = cell->ypos;
                }
            }
            for (int y = 0; y < ADT_CELL_SIZE; y++)
            {
                int cy = i * ADT_CELL_SIZE + y;
                for (int x = 0; x < ADT_CELL_SIZE; x++)
                {
                    int cx = j * ADT_CELL_SIZE + x;
                    V8[cy][cx]=cell->ypos;
                }
            }

            // Get custom height
            adt_MCVT *v = adt.cellsMcvt[i][j];
            if (!v)
                continue;

            // get V9 height map
            for (int y = 0; y <= ADT_CELL_SIZE; y++)
            {
                int cy = i * ADT_CELL_SIZE + y;
                for (int x = 0; x <= ADT_CELL_SIZE; x++)
                {
                    int cx = j * ADT_CELL_SIZE + x;
                    V9[cy][cx] += v->height_map[y * (ADT_CELL_SIZE * 2 + 1) + x];
                }
            }
            // get V8 height map
            for (int y = 0; y < ADT_CELL_SIZE; y++)
            {
                int cy = i * ADT_CELL_SIZE + y;
                for (int x = 0; x < ADT_CELL_SIZE; x++)
                {
                    int cx = j * ADT_CELL_SIZE + x;
                    V8[cy][cx] += v->height_map[y * (ADT_CELL_SIZE * 2 + 1) + ADT_CELL_SIZE + 1 + x];
                }
            }
        }
    }
    //============================================
    // Try pack height data
    //============================================
    float maxHeight = -20000;
    float minHeight =  20000;
    for (int y = 0; y < ADT_GRID_SIZE; y++)
    {
        for(int x = 0; x < ADT_GRID_SIZE; x++)
        {
            float h = V8[y][x];
            if (maxHeight < h) maxHeight = h;
            if (minHeight > h) minHeight = h;
        }
    }
    for (int y = 0; y <= ADT_GRID_SIZE; y++)
    {
        for (int x = 0; x <= ADT_GRID_SIZE; x++)
        {
            float h = V9[y][x];
            if (maxHeight < h) maxHeight = h;
            if (minHeight > h) minHeight = h;
        }
    }

    // Check for allow limit minimum height (not store height in deep ochean - allow save some memory)
    if (CONF_allow_height_limit && minHeight < CONF_use_minHeight)
    {
        for (int y = 0; y < ADT_GRID_SIZE; y++)
            for (int x = 0; x < ADT_GRID_SIZE; x++)
                if (V8[y][x] < CONF_use_minHeight)
                    V8[y][x] = CONF_use_minHeight;
        for (int y = 0; y <= ADT_GRID_SIZE; y++)
            for (int x = 0; x <= ADT_GRID_SIZE; x++)
                if (V9[y][x] < CONF_use_minHeight)
                    V9[y][x] = CONF_use_minHeight;
        if (minHeight < CONF_use_minHeight)
            minHeight = CONF_use_minHeight;
        if (maxHeight < CONF_use_minHeight)
            maxHeight = CONF_use_minHeight;
    }

    bool hasFlightBox = false;
    if (adt_MFBO* mfbo = adt.a_grid->getMFBO())
    {
        memcpy(flight_box_max, &mfbo->max, sizeof(flight_box_max));
        memcpy(flight_box_min, &mfbo->min, sizeof(flight_box_min));
        hasFlightBox = true;
    }

    map.heightMapOffset = map.areaMapOffset + map.areaMapSize;
    map.heightMapSize = sizeof(map_heightHeader);

    map_heightHeader heightHeader;
    heightHeader.fourcc = *(uint32 const*)MAP_HEIGHT_MAGIC;
    heightHeader.flags = 0;
    heightHeader.gridHeight    = minHeight;
    heightHeader.gridMaxHeight = maxHeight;

    if (maxHeight == minHeight)
        heightHeader.flags |= MAP_HEIGHT_NO_HEIGHT;

    // Not need store if flat surface
    if (CONF_allow_float_to_int && (maxHeight - minHeight) < CONF_flat_height_delta_limit)
        heightHeader.flags |= MAP_HEIGHT_NO_HEIGHT;

    if (hasFlightBox)
    {
        heightHeader.flags |= MAP_HEIGHT_HAS_FLIGHT_BOUNDS;
        map.heightMapSize += sizeof(flight_box_max) + sizeof(flight_box_min);
    }

    // Try store as packed in uint16 or uint8 values
    if (!(heightHeader.flags & MAP_HEIGHT_NO_HEIGHT))
    {
        float step = 0;
        // Try Store as uint values
        if (CONF_allow_float_to_int)
        {
            float diff = maxHeight - minHeight;
            if (diff < CONF_float_to_int8_limit)      // As uint8 (max accuracy = CONF_float_to_int8_limit/256)
            {
                heightHeader.flags |= MAP_HEIGHT_AS_INT8;
                step = selectUInt8StepStore(diff);
            }
            else if (diff < CONF_float_to_int16_limit)  // As uint16 (max accuracy = CONF_float_to_int16_limit/65536)
            {
                heightHeader.flags |= MAP_HEIGHT_AS_INT16;
                step = selectUInt16StepStore(diff);
            }
        }

        // Pack it to int values if need
        if (heightHeader.flags & MAP_HEIGHT_AS_INT8)
        {
            for (int y = 0; y < ADT_GRID_SIZE; y++)
                for(int x = 0; x < ADT_GRID_SIZE; x++)
                    uint8_V8[y][x] = uint8((V8[y][x] - minHeight) * step + 0.5f);
            for (int y = 0; y <= ADT_GRID_SIZE; y++)
                for(int x = 0; x <= ADT_GRID_SIZE; x++)
                    uint8_V9[y][x] = uint8((V9[y][x] - minHeight) * step + 0.5f);
            map.heightMapSize += sizeof(uint8_V9) + sizeof(uint8_V8);
        }
        else if (heightHeader.flags & MAP_HEIGHT_AS_INT16)
        {
            for (int y = 0; y < ADT_GRID_SIZE; y++)
                for(int x = 0; x < ADT_GRID_SIZE; x++)
                    uint16_V8[y][x] = uint16((V8[y][x] - minHeight) * step + 0.5f);
            for (int y = 0; y <= ADT_GRID_SIZE; y++)
                for(int x = 0; x <= ADT_GRID_SIZE; x++)
                    uint16_V9[y][x] = uint16((V9[y][x] - minHeight) * step + 0.5f);
            map.heightMapSize += sizeof(uint16_V9) + sizeof(uint16_V8);
        }
        else
            map.heightMapSize += sizeof(V9) + sizeof(V8);
    }

    // Get from MCLQ chunk (old)
    for (int i = 0; i < ADT_CELLS_PER_GRID; i++)
    {
        for(int j = 0; j < ADT_CELLS_PER_GRID; j++)
        {
            adt_MCNK *cell = adt.cells[i][j];
            if (!cell)
                continue;

            adt_MCLQ *liquid = cell->getMCLQ();
            int count = 0;
            if (!liquid || cell->sizeMCLQ <= 8)
                continue;

            for (int y = 0; y < ADT_CELL_SIZE; y++)
            {
                int cy = i * ADT_CELL_SIZE + y;
                for (int x = 0; x < ADT_CELL_SIZE; x++)
                {
                    int cx = j * ADT_CELL_SIZE + x;
                    if (liquid->flags[y][x] != 0x0F)
                    {
                        liquid_show[cy][cx] = true;
                        if (liquid->flags[y][x] & (1 << 7))
                            liquid_flags[i][j] |= MAP_LIQUID_TYPE_DARK_WATER;
                        ++count;
                    }
                }
            }

            uint32 c_flag = cell->flags;
            if (c_flag & (1 << 2))
            {
                liquid_entry[i][j] = 1;
                liquid_flags[i][j] |= MAP_LIQUID_TYPE_WATER;            // water
            }
            if (c_flag & (1 << 3))
            {
                liquid_entry[i][j] = 2;
                liquid_flags[i][j] |= MAP_LIQUID_TYPE_OCEAN;            // ocean
            }
            if (c_flag & (1 << 4))
            {
                liquid_entry[i][j] = 3;
                liquid_flags[i][j] |= MAP_LIQUID_TYPE_MAGMA;            // magma/slime
            }

            if (!count && liquid_flags[i][j])
                fprintf(stderr, "Wrong liquid detect in MCLQ chunk");

            for (int y = 0; y <= ADT_CELL_SIZE; y++)
            {
                int cy = i * ADT_CELL_SIZE + y;
                for (int x = 0; x <= ADT_CELL_SIZE; x++)
                {
                    int cx = j * ADT_CELL_SIZE + x;
                    liquid_height[cy][cx] = liquid->liquid[y][x].height;
                }
            }
        }
    }

    // Get liquid map for grid (in WOTLK used MH2O chunk)
    adt_MH2O * h2o = adt.a_grid->getMH2O();
    if (h2o)
    {
        for (int i = 0; i < ADT_CELLS_PER_GRID; i++)
        {
            for(int j = 0; j < ADT_CELLS_PER_GRID; j++)
            {
                adt_liquid_header *h = h2o->getLiquidData(i,j);
                if (!h)
                    continue;

                int count = 0;
                uint64 show = h2o->getLiquidShowMap(h);
                for (int y = 0; y < h->height; y++)
                {
                    int cy = i * ADT_CELL_SIZE + y + h->yOffset;
                    for (int x = 0; x < h->width; x++)
                    {
                        int cx = j * ADT_CELL_SIZE + x + h->xOffset;
                        if (show & 1)
                        {
                            liquid_show[cy][cx] = true;
                            ++count;
                        }
                        show >>= 1;
                    }
                }

                bool knownLiquidType =
                    LiqType && h->liquidType < LiqTypeSize;
                liquid_entry[i][j] = knownLiquidType ? h->liquidType : 0;
                if (!knownLiquidType)
                {
                    printf("\nCan't find Liquid type %u for map %s\nchunk %d,%d\n", h->liquidType, filename, i, j);
                }
                else
                {
                    switch (LiqType[h->liquidType])
                    {
                        case LIQUID_TYPE_WATER: liquid_flags[i][j] |= MAP_LIQUID_TYPE_WATER; break;
                        case LIQUID_TYPE_OCEAN: liquid_flags[i][j] |= MAP_LIQUID_TYPE_OCEAN; break;
                        case LIQUID_TYPE_MAGMA: liquid_flags[i][j] |= MAP_LIQUID_TYPE_MAGMA; break;
                        case LIQUID_TYPE_SLIME: liquid_flags[i][j] |= MAP_LIQUID_TYPE_SLIME; break;
                        default:
                            printf("\nCan't find Liquid type %u for map %s\nchunk %d,%d\n", h->liquidType, filename, i, j);
                            break;
                    }
                    // Dark water detect
                    if (LiqType[h->liquidType] == LIQUID_TYPE_OCEAN)
                    {
                        uint8* lm = h2o->getLiquidLightMap(h);
                        if (!lm)
                            liquid_flags[i][j] |= MAP_LIQUID_TYPE_DARK_WATER;
                    }
                }

                if (!count && liquid_flags[i][j])
                    printf("Wrong liquid detect in MH2O chunk");

                float* height = h2o->getLiquidHeightMap(h);
                int pos = 0;
                for (int y = 0; y <= h->height; y++)
                {
                    int cy = i * ADT_CELL_SIZE + y + h->yOffset;
                    for (int x = 0; x <= h->width; x++)
                    {
                        int cx = j * ADT_CELL_SIZE + x + h->xOffset;

                        if (height)
                            liquid_height[cy][cx] = height[pos];
                        else
                            liquid_height[cy][cx] = h->heightLevel1;

                        pos++;
                    }
                }
            }
        }
    }

    //============================================
    // Pack liquid data
    //============================================
    uint8 type = liquid_flags[0][0];
    bool fullType = false;
    for (int y = 0; y < ADT_CELLS_PER_GRID; y++)
    {
        for (int x = 0; x < ADT_CELLS_PER_GRID; x++)
        {
            if (liquid_flags[y][x] != type)
            {
                fullType = true;
                y = ADT_CELLS_PER_GRID;
                break;
            }
        }
    }

    map_liquidHeader liquidHeader;

    // no water data (if all grid have 0 liquid type)
    if (type == 0 && !fullType)
    {
        // No liquid data
        map.liquidMapOffset = 0;
        map.liquidMapSize   = 0;
    }
    else
    {
        int minX = 255, minY = 255;
        int maxX = 0, maxY = 0;
        maxHeight = -20000;
        minHeight = 20000;
        for (int y = 0; y < ADT_GRID_SIZE; y++)
        {
            for (int x = 0; x < ADT_GRID_SIZE; x++)
            {
                if (liquid_show[y][x])
                {
                    if (minX > x) minX = x;
                    if (maxX < x) maxX = x;
                    if (minY > y) minY = y;
                    if (maxY < y) maxY = y;
                    float h = liquid_height[y][x];
                    if (maxHeight < h) maxHeight = h;
                    if (minHeight > h) minHeight = h;
                }
                else
                    liquid_height[y][x] = CONF_use_minHeight;
            }
        }

        bool liquidHasHoles = false;
        for (int y = minY; y <= maxY && !liquidHasHoles; ++y)
            for (int x = minX; x <= maxX && !liquidHasHoles; ++x)
                if (!liquid_show[y][x])
                    liquidHasHoles = true;

        map.liquidMapOffset = map.heightMapOffset + map.heightMapSize;
        map.liquidMapSize = sizeof(map_liquidHeader);
        liquidHeader.fourcc = *(uint32 const*)MAP_LIQUID_MAGIC;
        liquidHeader.flags = 0;
        liquidHeader.liquidType = 0;
        liquidHeader.offsetX = minX;
        liquidHeader.offsetY = minY;
        liquidHeader.width   = maxX - minX + 1 + 1;
        liquidHeader.height  = maxY - minY + 1 + 1;
        liquidHeader.liquidLevel = minHeight;

        if (maxHeight == minHeight && !liquidHasHoles)
            liquidHeader.flags |= MAP_LIQUID_NO_HEIGHT;

        // Not need store if flat surface
        if (CONF_allow_float_to_int && (maxHeight - minHeight) < CONF_flat_liquid_delta_limit)
            liquidHeader.flags |= MAP_LIQUID_NO_HEIGHT;

        if (!fullType)
            liquidHeader.flags |= MAP_LIQUID_NO_TYPE;

        if (liquidHeader.flags & MAP_LIQUID_NO_TYPE)
            liquidHeader.liquidType = type;
        else
            map.liquidMapSize += sizeof(liquid_entry) + sizeof(liquid_flags);

        if (!(liquidHeader.flags & MAP_LIQUID_NO_HEIGHT))
            map.liquidMapSize += sizeof(float) * liquidHeader.width * liquidHeader.height;
    }

    // map hole info
    uint16 holes[ADT_CELLS_PER_GRID][ADT_CELLS_PER_GRID];

    if (map.liquidMapOffset)
        map.holesOffset = map.liquidMapOffset + map.liquidMapSize;
    else
        map.holesOffset = map.heightMapOffset + map.heightMapSize;

    memset(holes, 0, sizeof(holes));
    bool hasHoles = false;
    uint32 highResHoleChunks = 0;

    for (int i = 0; i < ADT_CELLS_PER_GRID; ++i)
    {
        for (int j = 0; j < ADT_CELLS_PER_GRID; ++j)
        {
            adt_MCNK * cell = adt.cells[i][j];
            if (!cell)
                continue;

            uint16 cellHoles = static_cast<uint16>(cell->holes);

            // 5.3+ "high-resolution holes" (MCNK flag 0x10000): Blizzard reuses the 8 bytes that
            // otherwise hold offsMCVT/offsMCNR as a 64-bit hole mask (one byte per row, one bit
            // per column). Mirrors TrinityCore master src/tools/map_extractor/System.cpp:449-461
            // (TransformToHighRes) and :632-643 (union_5_3_0.HighResHoles overlaying offsMCVT/
            // offsMCNR); adt.h there declares `uint8 HighResHoles[8]` unioned with those two
            // uint32 offsets, exactly where this fork's adt_MCNK still has them as plain fields.
            // We do the inverse of TransformToHighRes: fold each 2x2 block of high-res bits (hi
            // row i, column j) into the matching low-res bit (i/2, j/2) with OR, instead of
            // expanding a low-res bit into a 2x2 high-res block. This keeps the on-disk .map
            // format (16-bit low-res holes) and the server's GridMap reader unchanged; it just
            // stops discarding the high-res data. OR punches a whole 8.3yd low-res square where
            // Blizzard may have only cut a 4.2yd high-res one (see mmaps-pipeline.md P1/P1b).
            if (cell->flags & 0x10000)
            {
                uint8 const* hiResHoles = reinterpret_cast<uint8 const*>(&cell->offsMCVT);
                for (int hi = 0; hi < 8; ++hi)
                {
                    for (int hj = 0; hj < 8; ++hj)
                    {
                        if ((hiResHoles[hi] >> hj) & 1)
                            cellHoles |= static_cast<uint16>(1 << ((hi / 2) * 4 + (hj / 2)));
                    }
                }
                ++highResHoleChunks;
            }

            holes[i][j] = cellHoles;
            if (!hasHoles && cellHoles != 0)
                hasHoles = true;
        }
    }

    if (highResHoleChunks)
        printf("  High-res holes (MCNK flag 0x10000): %u chunk(s) folded into low-res holes -> %s\n", highResHoleChunks, filename2);

    if (hasHoles)
        map.holesSize = sizeof(holes);
    else
        map.holesSize = 0;

    // Ok all data prepared - store it
    FILE* output = fopen(filename2, "wb");
    if (!output)
    {
        printf("Can't create the output file '%s'\n", filename2);
        return false;
    }
    fwrite(&map, sizeof(map), 1, output);
    // Store area data
    fwrite(&areaHeader, sizeof(areaHeader), 1, output);
    if (!(areaHeader.flags & MAP_AREA_NO_AREA))
        fwrite(reinterpret_cast<const char*>(area_ids), sizeof(area_ids), 1, output);

    // Store height data
    fwrite(&heightHeader, sizeof(heightHeader), 1, output);
    if (!(heightHeader.flags & MAP_HEIGHT_NO_HEIGHT))
    {
        if (heightHeader.flags & MAP_HEIGHT_AS_INT16)
        {
            fwrite(uint16_V9, sizeof(uint16_V9), 1, output);
            fwrite(uint16_V8, sizeof(uint16_V8), 1, output);
        }
        else if (heightHeader.flags & MAP_HEIGHT_AS_INT8)
        {
            fwrite(uint8_V9, sizeof(uint8_V9), 1, output);
            fwrite(uint8_V8, sizeof(uint8_V8), 1, output);
        }
        else
        {
            fwrite(V9, sizeof(V9), 1, output);
            fwrite(V8, sizeof(V8), 1, output);
        }
    }

    if (heightHeader.flags & MAP_HEIGHT_HAS_FLIGHT_BOUNDS)
    {
        fwrite(reinterpret_cast<char*>(flight_box_max), sizeof(flight_box_max), 1, output);
        fwrite(reinterpret_cast<char*>(flight_box_min), sizeof(flight_box_min), 1, output);
    }

    // Store liquid data if need
    if (map.liquidMapOffset)
    {
        fwrite(&liquidHeader, sizeof(liquidHeader), 1, output);
        if (!(liquidHeader.flags & MAP_LIQUID_NO_TYPE))
        {
            fwrite(liquid_entry, sizeof(liquid_entry), 1, output);
            fwrite(liquid_flags, sizeof(liquid_flags), 1, output);
        }

        if (!(liquidHeader.flags & MAP_LIQUID_NO_HEIGHT))
        {
            for (int y = 0; y < liquidHeader.height; y++)
                fwrite(&liquid_height[y + liquidHeader.offsetY][liquidHeader.offsetX], sizeof(float), liquidHeader.width, output);
        }
    }

    // store hole data
    if (hasHoles)
        fwrite(holes, map.holesSize, 1, output);

    fclose(output);

    return true;
}

bool WriteMapInventory(uint32 mapId, bool present, std::vector<std::string> const& tiles)
{
    if (CONF_inventoryPath.empty())
        return true;

    if (!WriteMapInventoryFile(CONF_inventoryPath.c_str(), mapId, present, tiles))
    {
        printf("Failed to write the inventory file '%s'\n", CONF_inventoryPath.c_str());
        FailedFiles.push_back(CONF_inventoryPath);
        return false;
    }
    return true;
}

void ExtractMapsFromMpq(uint32 build)
{
    char mpq_filename[1024];
    char output_filename[1024];
    char mpq_map_name[1024];

    printf("Extracting maps...\n");
    if (!CONF_inventoryPath.empty())
        remove(CONF_inventoryPath.c_str());

    uint32 map_count = ReadMapDBC();

    ReadLiquidTypeTableDBC();

    std::string path = output_path;
    path += "/maps/";
    CreateDir(path);

    bool inventoryMapFound = false;
    printf("Convert map files\n");
    for (uint32 z = 0; z < map_count; ++z)
    {
        if (!IsMapSelected(map_ids[z].id, CONF_map_filter))
            continue;
        inventoryMapFound = true;
        printf("Extract %s (%d/%u)                  \n", map_ids[z].name, z+1, map_count);
        // Loadup map grid data
        if (!FormatWorldMapWdtPath(mpq_map_name, sizeof(mpq_map_name), map_ids[z].name))
        {
            printf("Skipping map %u: WDT path truncated for %s\n", map_ids[z].id, map_ids[z].name);
            WriteMapInventory(map_ids[z].id, false, {});
            FailedFiles.push_back(map_ids[z].name);
            continue;
        }
        WDT_file wdt;
        if (!wdt.loadFile(WorldMpq, mpq_map_name, false))
        {
            FileLoadStatus status = wdt.GetLoadStatus();
            if (status == FileLoadStatus::Missing)
            {
                WriteMapInventory(map_ids[z].id, false, {});
                continue;
            }
            printf("Failed to load WDT %s (status %u, error %u)\n",
                mpq_map_name, uint32(status), uint32(wdt.GetLoadError()));
            FailedFiles.push_back(mpq_map_name);
            Problems.Explain(WorldMpq, WorldMpqChain, mpq_map_name,
                status == FileLoadStatus::FormatError ? 0 : wdt.GetLoadError());
            continue;
        }

        std::vector<std::string> inventoryTiles;
        for (uint32 y = 0; y < WDT_MAP_SIZE; ++y)
        {
            for (uint32 x = 0; x < WDT_MAP_SIZE; ++x)
            {
                if (!IsWdtTileActive(wdt.main->adt_list[y][x].flag))
                    continue;

                if (!FormatWorldMapAdtPath(mpq_filename, sizeof(mpq_filename), map_ids[z].name, x, y) ||
                    !FormatMapOutputPath(output_filename, sizeof(output_filename), output_path, map_ids[z].id, y, x))
                {
                    printf("Skipping map %u tile %u,%u: path truncated for %s\n", map_ids[z].id, x, y, map_ids[z].name);
                    FailedFiles.push_back(map_ids[z].name);
                    continue;
                }
                if (ConvertADT(mpq_filename, output_filename, y, x, build))
                {
                    char tile_name[32];
                    if (FormatMapTileName(tile_name, sizeof(tile_name),
                            map_ids[z].id, y, x))
                        inventoryTiles.push_back(tile_name);
                }
            }

            // draw progress bar
            printf("Processing........................%d%%\r", (100 * (y+1)) / WDT_MAP_SIZE);
        }
        WriteMapInventory(map_ids[z].id, true, inventoryTiles);
    }

    if (!CONF_inventoryPath.empty() && !inventoryMapFound && CONF_map_filter.size() == 1)
    {
        printf("Requested map %u not found in Map.dbc\n", CONF_map_filter[0]);
        FailedFiles.push_back("Map.dbc:" + std::to_string(CONF_map_filter[0]));
    }

    printf("\n");
    delete [] map_ids;
}

// Reads a whole file from an archive. Returns false with the StormLib error when the read fails,
// e.g. ERROR_FILE_CORRUPT when a patch in the file's chain does not apply to the version below it.
bool ReadArchivedFile(HANDLE fileInArchive, std::vector<char>& data, DWORD& error)
{
    data.clear();
    error = 0;

    char buffer[0x10000];
    for (;;)
    {
        DWORD readBytes = 0;
        bool ok = SFileReadFile(fileInArchive, buffer, sizeof(buffer), &readBytes, NULL);
        if (readBytes > 0)
            data.insert(data.end(), buffer, buffer + readBytes);

        if (!ok)
        {
            DWORD lastError = GetLastError();
            if (lastError == ERROR_HANDLE_EOF)
                return true;

            error = lastError;
            return false;
        }

        if (readBytes == 0)
            return true;
    }
}

bool WriteOutputFile(char const* filename, std::vector<char> const& data)
{
    FILE* output = fopen(filename, "wb");
    if (!output)
    {
        printf("Can't create the output file '%s'\n", filename);
        return false;
    }

    bool ok = data.empty() || fwrite(data.data(), 1, data.size(), output) == data.size();
    if (fclose(output) != 0)
        ok = false;

    if (!ok)
    {
        printf("Can't write the output file '%s'\n", filename);
        remove(filename);
    }

    return ok;
}

// Extracts an opened archive file. A failed read never leaves an output file behind.
bool ExtractFile(HANDLE fileInArchive, char const* filename)
{
    std::vector<char> data;
    DWORD error = 0;
    if (!ReadArchivedFile(fileInArchive, data, error))
    {
        printf("Error: cannot read the archived data for '%s' (error %u)\n", filename, uint32(error));
        FailedFiles.push_back(filename);
        return false;
    }

    if (!WriteOutputFile(filename, data))
    {
        FailedFiles.push_back(filename);
        return false;
    }

    ++ExtractedFileCount;
    return true;
}

// Reads a file through the base archive, the locale archive and the given LocaleMpqChain entries only
bool ReadThroughPartialChain(char const* archivedName, std::vector<size_t> const& patches, std::vector<char>& data)
{
    HANDLE mpq = NULL;
    if (LocaleMpqChain.size() < 2 || !SFileOpenArchive(LocaleMpqChain[0].c_str(), 0, MPQ_OPEN_READ_ONLY, &mpq))
        return false;

    bool ok = SFileOpenPatchArchive(mpq, LocaleMpqChain[1].c_str(), "", 0);
    for (size_t i = 0; ok && i < patches.size(); ++i)
        ok = SFileOpenPatchArchive(mpq, LocaleMpqChain[patches[i]].c_str(), "", 0);

    HANDLE file = NULL;
    if (ok && SFileOpenFileEx(mpq, archivedName, SFILE_OPEN_PATCHED_FILE, &file))
    {
        DWORD error = 0;
        ok = ReadArchivedFile(file, data, error);
        SFileCloseFile(file);
    }
    else
        ok = false;

    SFileCloseArchive(mpq);
    return ok;
}

// Called when the patched read of a locale file fails. Rebuilds the file's patch chain one archive at a time,
// in load order, and leaves out every archive whose version of the file does not apply to the result so far.
// The outcome is the newest version of the file that the client's archives can produce.
bool RecoverFromBrokenPatchChain(char const* archivedName, std::vector<char>& data)
{
    // Only the patch archives that hold their own version of this file matter
    std::vector<size_t> holders;
    for (size_t i = 2; i < LocaleMpqChain.size(); ++i)
    {
        HANDLE mpq = NULL;
        if (!SFileOpenArchive(LocaleMpqChain[i].c_str(), 0, MPQ_OPEN_READ_ONLY, &mpq))
            continue;

        if (SFileHasFile(mpq, archivedName))
            holders.push_back(i);

        SFileCloseArchive(mpq);
    }

    std::vector<size_t> applied;
    bool found = ReadThroughPartialChain(archivedName, applied, data);
    for (size_t holder : holders)
    {
        std::vector<size_t> trial = applied;
        trial.push_back(holder);

        std::vector<char> trialData;
        if (ReadThroughPartialChain(archivedName, trial, trialData))
        {
            applied.swap(trial);
            data.swap(trialData);
            found = true;
        }
        else
            _tprintf(_T("  skipped %s: its version of the file does not apply\n"), LocaleMpqChain[holder].c_str());
    }

    return found;
}

// Extracts a DBC/DB2 file from LocaleMpq to the output folder
bool ExtractLocaleFile(char const* archivedName, std::string const& outputFile)
{
    HANDLE file = NULL;
    if (!SFileOpenFileEx(LocaleMpq, archivedName, SFILE_OPEN_PATCHED_FILE, &file))
    {
        printf("Unable to open file %s in the archive (error %u)\n", archivedName, uint32(GetLastError()));
        Problems.Explain(LocaleMpq, LocaleMpqChain, archivedName);
        FailedFiles.push_back(outputFile);
        return false;
    }

    std::vector<char> data;
    DWORD error = 0;
    bool ok = ReadArchivedFile(file, data, error);
    SFileCloseFile(file);

    if (!ok)
    {
        printf("Warning: %s cannot be read through the client's patch chain (error %u), recovering the newest readable version\n", archivedName, uint32(error));
        // Archives that do not fit together have a newest readable version. A damaged one has to be replaced: the older
        // version would silently miss what the newer one holds.
        unsigned damage = error;
        if (!Problems.Damaged(LocaleMpqChain, archivedName, damage).empty() ||
            !RecoverFromBrokenPatchChain(archivedName, data))
        {
            printf("Error: %s could not be recovered, '%s' was not written\n", archivedName, outputFile.c_str());
            Problems.File(LocaleMpqChain, archivedName, error);
            FailedFiles.push_back(outputFile);
            return false;
        }

        printf("  recovered %s: %u bytes\n", archivedName, uint32(data.size()));
        RecoveredFiles.push_back(outputFile);
    }

    if (!WriteOutputFile(outputFile.c_str(), data))
    {
        FailedFiles.push_back(outputFile);
        return false;
    }

    ++ExtractedFileCount;
    return true;
}

void PrintExtractionSummary()
{
    printf("\nSummary: %u DBC/DB2/camera files extracted, %u failed, %u recovered from an older patch level\n",
        ExtractedFileCount, uint32(FailedFiles.size()), uint32(RecoveredFiles.size()));
    for (std::string const& file : FailedFiles)
        printf("  failed: %s\n", file.c_str());
    for (std::string const& file : RecoveredFiles)
        printf("  recovered (older version, check your client's patch archives): %s\n", file.c_str());
}

void ExtractDBCFiles(int l, bool basicLocale)
{
    printf("Extracting dbc files...\n");

    SFILE_FIND_DATA foundFile;
    memset(&foundFile, 0, sizeof(foundFile));
    HANDLE listFile = SFileFindFirstFile(LocaleMpq, "DBFilesClient\\*dbc", &foundFile, NULL);
    uint32 count = 0;
    if (listFile)
    {
        std::string outputPath = output_path;
        outputPath += "/dbc/";

        CreateDir(outputPath);
        if (!basicLocale)
        {
            outputPath += Locales[l];
            outputPath += "/";
            CreateDir(outputPath);
        }

        std::string filename;

        do
        {
            filename = foundFile.cFileName;
            size_t path_sper_pos_found = filename.rfind('\\');
            if (path_sper_pos_found != std::string::npos)
            {
                filename = outputPath + filename.substr(path_sper_pos_found + 1);
                if (ExtractLocaleFile(foundFile.cFileName, filename))
                    ++count;
            }
        } while (SFileFindNextFile(listFile, &foundFile));

        SFileFindClose(listFile);
    }

    printf("Extracted %u DBC files\n\n", count);
}

void ExtractCameraFiles(int locale, bool basicLocale)
{
    printf("Extracting camera files...\n");
    HANDLE dbcFile;
    if (!SFileOpenFileEx(LocaleMpq, "DBFilesClient\\CinematicCamera.dbc", SFILE_OPEN_PATCHED_FILE, &dbcFile))
    {
        printf("Fatal error: Cannot find CinematicCamera.dbc in archive!\n");
        Problems.Explain(LocaleMpq, LocaleMpqChain, "DBFilesClient\\CinematicCamera.dbc");
        exit(1);
    }

    DBCFile camdbc(dbcFile);

    if (!camdbc.open())
    {
        printf("Unable to open CinematicCamera.dbc. Camera extract aborted.\n");
        Problems.Explain(LocaleMpq, LocaleMpqChain, "DBFilesClient\\CinematicCamera.dbc");
        FailedFiles.push_back("CinematicCamera.dbc");
        return;
    }

    // get camera file list from DBC
    std::vector<std::string> camerafiles;
    size_t cam_count = camdbc.getRecordCount();

    for (size_t i = 0; i < cam_count; ++i)
    {
        std::string camFile(camdbc.getRecord(i).getString(1));
        size_t loc = camFile.find(".mdx");
        if (loc != std::string::npos)
            camFile.replace(loc, 4, ".m2");
        camerafiles.push_back(std::string(camFile));
    }
    SFileCloseFile(dbcFile);

    std::string path = output_path;
    path += "/cameras/";
    CreateDir(path);
    if (!basicLocale)
    {
        path += Locales[locale];
        path += "/";
        CreateDir(path);
    }

    // extract M2s
    uint32 count = 0;
    for (std::string thisFile : camerafiles)
    {
        std::string filename = path;
        std::string camerasFolder = "Cameras\\";
        HANDLE dbcFile = NULL;
        filename += (thisFile.c_str() + camerasFolder.length());

        if (FileExists(filename.c_str()))
            continue;

        if (!SFileOpenFileEx(WorldMpq, thisFile.c_str(), SFILE_OPEN_PATCHED_FILE, &dbcFile))
        {
            DWORD error = GetLastError();
            printf("Unable to open file %s in the archive\n", thisFile.c_str());
            if (error != ERROR_FILE_NOT_FOUND)
            {
                Problems.Explain(WorldMpq, WorldMpqChain, thisFile.c_str(), error);
                FailedFiles.push_back(thisFile);
            }
            continue;
        }

        // dbc has mixed case names, standardize on lower case
        std::transform(filename.begin(), filename.end(), filename.begin(), ::tolower);

        if (ExtractFile(dbcFile, filename.c_str()))
            ++count;
        else
            Problems.Explain(WorldMpq, WorldMpqChain, thisFile.c_str());

        SFileCloseFile(dbcFile);
    }
    printf("Extracted %u camera files\n", count);
}

void ExtractDB2Files(int l, bool /*basicLocale*/)
{
    printf("Extracting db2 files...\n");

    SFILE_FIND_DATA foundFile;
    memset(&foundFile, 0, sizeof(foundFile));
    HANDLE listFile = SFileFindFirstFile(LocaleMpq, "DBFilesClient\\*db2", &foundFile, NULL);
    uint32 count = 0;
    if (listFile)
    {
        // The worldserver reads DB2 files from dbc/<locale>/ for every locale, the main one included
        std::string outputPath = output_path;
        outputPath += "/dbc/";
        outputPath += Locales[l];
        outputPath += "/";
        CreateDir(outputPath);

        std::string filename;

        do
        {
            filename = foundFile.cFileName;
            size_t path_sper_pos_found = filename.rfind('\\');
            if (path_sper_pos_found != std::string::npos)
            {
                filename = outputPath + filename.substr(path_sper_pos_found + 1);
                if (ExtractLocaleFile(foundFile.cFileName, filename))
                    ++count;
            }
        } while (SFileFindNextFile(listFile, &foundFile));

        SFileFindClose(listFile);
    }

    printf("Extracted %u DB2 files\n\n", count);
}

bool LoadLocaleMPQFile(int locale)
{
    TCHAR buff[512];
    char const* prefix = "";

    memset(buff, 0, sizeof(buff));
    _stprintf(buff, _T("%s/Data/misc.MPQ"), input_path);
    if (!SFileOpenArchive(buff, 0, MPQ_OPEN_READ_ONLY, &LocaleMpq))
    {
        DWORD error = GetLastError();
        if (error != ERROR_PATH_NOT_FOUND)
        {
            QUIET_TPRINTF(_T("\nLoading %s locale MPQs\n"), LocalesT[locale]);
            QUIET_TPRINTF(_T("Cannot open archive %s (error %u)\n"), buff, uint32(error));
        }
        Problems.Archive(buff, error);
        return false;
    }

    LocaleMpqChain.clear();
    LocaleMpqChain.push_back(buff);

    memset(buff, 0, sizeof(buff));
    _stprintf(buff, _T("%s/Data/%s/locale-%s.MPQ"), input_path, LocalesT[locale], LocalesT[locale]);
    if (!SFileOpenPatchArchive(LocaleMpq, buff, prefix, 0))
    {
        DWORD error = GetLastError();
        if (error != ERROR_FILE_NOT_FOUND)
            QUIET_TPRINTF(_T("Cannot open archive %s (error %u)\n"), buff, uint32(error));
        // Most languages are not there, that is normal unless the app asks for one
        if (error != ERROR_FILE_NOT_FOUND || CONF_probeSource)
            Problems.Archive(buff, error);
        SFileCloseArchive(LocaleMpq);
        LocaleMpq = NULL;
        LocaleMpqChain.clear();
        return false;
    }

    LocaleMpqChain.push_back(buff);
    QUIET_TPRINTF(_T("\nLoading %s locale MPQs\n"), LocalesT[locale]);

    for (int i = 0; Builds[i] && Builds[i] <= CONF_TargetBuild; ++i)
    {
        memset(buff, 0, sizeof(buff));
        prefix = "";
        _stprintf(buff, _T("%s/Data/wow-update-base-%u.MPQ"), input_path, Builds[i]);

        if (!SFileOpenPatchArchive(LocaleMpq, buff, prefix, 0))
        {
            DWORD error = GetLastError();
            if (error != ERROR_PATH_NOT_FOUND && error != ERROR_FILE_NOT_FOUND)
            {
                QUIET_TPRINTF(_T("Cannot open patch archive %s (error %u)\n"), buff, uint32(error));
                Problems.Archive(buff, error);
                SFileCloseArchive(LocaleMpq);
                LocaleMpq = NULL;
                LocaleMpqChain.clear();
                return false;
            }
            QUIET_TPRINTF(_T("Not found %s\n"), buff);
            continue;
        }
        else
        {
            LocaleMpqChain.push_back(buff);
            QUIET_TPRINTF(_T("Loaded %s\n"), buff);
        }
    }

    for (int i = 0; Builds[i] && Builds[i] <= CONF_TargetBuild; ++i)
    {
        memset(buff, 0, sizeof(buff));
        prefix = "";
        _stprintf(buff, _T("%s/Data/%s/wow-update-%s-%u.MPQ"), input_path, LocalesT[locale], LocalesT[locale], Builds[i]);

        if (!SFileOpenPatchArchive(LocaleMpq, buff, prefix, 0))
        {
            DWORD error = GetLastError();
            if (error != ERROR_FILE_NOT_FOUND && error != ERROR_PATH_NOT_FOUND)
            {
                QUIET_TPRINTF(_T("Cannot open patch archive %s (error %u)\n"), buff, uint32(error));
                Problems.Archive(buff, error);
                SFileCloseArchive(LocaleMpq);
                LocaleMpq = NULL;
                LocaleMpqChain.clear();
                return false;
            }
            QUIET_TPRINTF(_T("Not found %s\n"), buff);
            continue;
        }
        else
        {
            LocaleMpqChain.push_back(buff);
            QUIET_TPRINTF(_T("Loaded %s\n"), buff);
        }
    }

    for (int i = 0; Builds[i] && Builds[i] <= CONF_TargetBuild; ++i)
    {
        memset(buff, 0, sizeof(buff));
        prefix = "";
        _stprintf(buff, _T("%s/Data/Cache/patch-base-%u.MPQ"), input_path, Builds[i]);

        if (!SFileOpenPatchArchive(LocaleMpq, buff, prefix, 0))
        {
            DWORD error = GetLastError();
            if (error != ERROR_FILE_NOT_FOUND && error != ERROR_PATH_NOT_FOUND)
            {
                QUIET_TPRINTF(_T("Cannot open patch archive %s (error %u)\n"), buff, uint32(error));
                Problems.Archive(buff, error);
                SFileCloseArchive(LocaleMpq);
                LocaleMpq = NULL;
                LocaleMpqChain.clear();
                return false;
            }
            QUIET_TPRINTF(_T("Not found %s\n"), buff);
            continue;
        }
        else
        {
            LocaleMpqChain.push_back(buff);
            QUIET_TPRINTF(_T("Loaded %s\n"), buff);
        }
    }

    for (int i = 0; Builds[i] && Builds[i] <= CONF_TargetBuild; ++i)
    {
        // Load cached locales
        memset(buff, 0, sizeof(buff));
        prefix = "";
        _stprintf(buff, _T("%s/Data/Cache/%s/patch-%s-%u.MPQ"), input_path, LocalesT[locale], LocalesT[locale], Builds[i]);

        if (!SFileOpenPatchArchive(LocaleMpq, buff, prefix, 0))
        {
            DWORD error = GetLastError();
            if (error != ERROR_FILE_NOT_FOUND && error != ERROR_PATH_NOT_FOUND)
            {
                QUIET_TPRINTF(_T("Cannot open patch archive %s (error %u)\n"), buff, uint32(error));
                Problems.Archive(buff, error);
                SFileCloseArchive(LocaleMpq);
                LocaleMpq = NULL;
                LocaleMpqChain.clear();
                return false;
            }
            QUIET_TPRINTF(_T("Not found %s\n"), buff);
            continue;
        }
        else
        {
            LocaleMpqChain.push_back(buff);
            QUIET_TPRINTF(_T("Loaded %s\n"), buff);
        }
    }

    QUIET_PRINTF("\n");
    return true;
}

bool LoadCommonMPQFiles(uint32 build)
{
    TCHAR filename[512];
    _stprintf(filename, _T("%s/Data/world.MPQ"), input_path);
    QUIET_TPRINTF(_T("Loading common MPQ files\n"));
    WorldMpqChain.clear();
    if (!SFileOpenArchive(filename, 0, MPQ_OPEN_READ_ONLY, &WorldMpq))
    {
        DWORD error = GetLastError();
        QUIET_TPRINTF(_T("Cannot open archive %s (error %u)\n"), filename, uint32(error));
        Problems.Archive(filename, error);
        WorldMpq = NULL;
        return false;
    }
    WorldMpqChain.push_back(filename);
    QUIET_TPRINTF(_T("Loaded %s\n"), filename);

    int count = sizeof(CONF_mpq_list) / sizeof(char*);
    for (int i = 1; i < count; ++i)
    {
        if (build < NEW_BASE_SET_BUILD)   // 4.3.2 and higher MPQ
            continue;

        _stprintf(filename, _T("%s/Data/%s"), input_path, CONF_mpq_list[i]);
        if (!SFileOpenPatchArchive(WorldMpq, filename, "", 0))
        {
            DWORD error = GetLastError();
            QUIET_TPRINTF(_T("Cannot open archive %s (error %u)\n"), filename, uint32(error));
            Problems.Archive(filename, error);
            SFileCloseArchive(WorldMpq);
            WorldMpq = NULL;
            return false;
        }
        WorldMpqChain.push_back(filename);
        QUIET_TPRINTF(_T("Loaded %s\n"), filename);

    }

    char const* prefix = NULL;
    for (int i = 0; Builds[i] && Builds[i] <= CONF_TargetBuild; ++i)
    {
        memset(filename, 0, sizeof(filename));
        prefix = "";
        _stprintf(filename, _T("%s/Data/wow-update-base-%u.MPQ"), input_path, Builds[i]);

        if (!SFileOpenPatchArchive(WorldMpq, filename, prefix, 0))
        {
            DWORD error = GetLastError();
            if (error != ERROR_PATH_NOT_FOUND && error != ERROR_FILE_NOT_FOUND)
            {
                QUIET_TPRINTF(_T("Cannot open patch archive %s (error %u)\n"), filename, uint32(error));
                Problems.Archive(filename, error);
                SFileCloseArchive(WorldMpq);
                WorldMpq = NULL;
                return false;
            }
            QUIET_TPRINTF(_T("Not found %s\n"), filename);
            continue;
        }
        WorldMpqChain.push_back(filename);
        QUIET_TPRINTF(_T("Loaded %s\n"), filename);

    }

    for (int i = 0; Builds[i] && Builds[i] <= CONF_TargetBuild; ++i)
    {
        memset(filename, 0, sizeof(filename));
        prefix = "";
        _stprintf(filename, _T("%s/Data/Cache/patch-base-%u.MPQ"), input_path, Builds[i]);

        if (!SFileOpenPatchArchive(WorldMpq, filename, prefix, 0))
        {
            DWORD error = GetLastError();
            if (error != ERROR_PATH_NOT_FOUND && error != ERROR_FILE_NOT_FOUND)
            {
                QUIET_TPRINTF(_T("Cannot open patch archive %s (error %u)\n"), filename, uint32(error));
                Problems.Archive(filename, error);
                SFileCloseArchive(WorldMpq);
                WorldMpq = NULL;
                return false;
            }
            QUIET_TPRINTF(_T("Not found %s\n"), filename);
            continue;
        }
        WorldMpqChain.push_back(filename);
        QUIET_TPRINTF(_T("Loaded %s\n"), filename);
    }

    QUIET_PRINTF("\n");
    return true;
}

bool CheckMapDbcCanary()
{
    HANDLE dbcFile = NULL;
    if (!SFileOpenFileEx(LocaleMpq, "DBFilesClient\\Map.dbc",
                         SFILE_OPEN_PATCHED_FILE, &dbcFile))
        return false;
    unsigned char header[20];
    DWORD readBytes = 0;
    bool ok = SFileReadFile(dbcFile, header, sizeof(header), &readBytes, NULL) != 0 &&
              readBytes == sizeof(header);
    if (ok)
    {
        ok = header[0] == 'W' && header[1] == 'D' && header[2] == 'B' &&
             header[3] == 'C';
        if (ok)
        {
            uint32 fields[4];
            for (int i = 0; i < 4; ++i)
            {
                size_t offset = 4 + static_cast<size_t>(i) * 4;
                fields[i] = static_cast<uint32>(header[offset]) |
                            (static_cast<uint32>(header[offset + 1]) << 8) |
                            (static_cast<uint32>(header[offset + 2]) << 16) |
                            (static_cast<uint32>(header[offset + 3]) << 24);
            }
            uint32 recordCount = fields[0];
            uint32 fieldCount = fields[1];
            uint32 recordSize = fields[2];
            uint32 stringSize = fields[3];
            if (recordCount == 0 || fieldCount == 0 || fieldCount > 1024 ||
                fieldCount > 0xFFFFFFFFu / 4u ||
                fieldCount * 4u != recordSize)
            {
                ok = false;
            }
            else
            {
                uint64 expected =
                    static_cast<uint64>(20) +
                    static_cast<uint64>(recordCount) * recordSize +
                    stringSize;
                DWORD highSize = 0;
                DWORD fileSize = SFileGetFileSize(dbcFile, &highSize);
                ok = fileSize != SFILE_INVALID_SIZE && highSize == 0 &&
                     fileSize <= 64u * 1024u * 1024u &&
                     expected == static_cast<uint64>(fileSize);
                if (ok && fileSize > sizeof(header))
                {
                    std::vector<char> rest(fileSize - sizeof(header));
                    ok = SFileReadFile(dbcFile, rest.data(), DWORD(rest.size()), &readBytes, NULL) &&
                         readBytes == rest.size();
                }
            }
        }
    }
    SFileCloseFile(dbcFile);
    return ok;
}

// The first tables that the VMap extractor needs, which takes them from misc.MPQ alone
bool CheckLiquidTable()
{
    static char const* const NAME = "DBFilesClient\\LiquidType.dbc";
    std::vector<std::string> const base(1, LocaleMpqChain[0]);
    HANDLE archive = NULL;
    if (!SFileOpenArchive(base[0].c_str(), 0, MPQ_OPEN_READ_ONLY, &archive))
    {
        Problems.Archive(base[0], GetLastError());
        return false;
    }
    bool ok = false;
    HANDLE file = NULL;
    if (SFileOpenFileEx(archive, NAME, SFILE_OPEN_PATCHED_FILE, &file))
    {
        DBCFile dbc(file);
        ok = dbc.open() && dbc.getRecordCount() && dbc.getFieldCount() > 3;
        if (!ok)
            Problems.Explain(archive, base, NAME);
        SFileCloseFile(file);
    }
    else if (GetLastError() == ERROR_FILE_NOT_FOUND)
        Problems.Missing(base[0], NAME);
    else
        Problems.Explain(archive, base, NAME, GetLastError());
    SFileCloseArchive(archive);
    return ok;
}

// The tables to extract are found by the lists of names in the archives. A list that cannot be read would leave out
// tables without any other sign.
bool CheckNameLists()
{
    unsigned error = 0;
    std::vector<std::string> const damaged = Problems.Damaged(LocaleMpqChain, LISTFILE_NAME, error);
    for (std::string const& archive : damaged)
        Problems.List(archive, error);
    return damaged.empty();
}

// Reads the grid of every map and one terrain tile of each. That goes through all archives with terrain within seconds,
// while the extraction would come to the same fault after a long time.
bool CheckTerrainSample()
{
    HANDLE file = NULL;
    if (!SFileOpenFileEx(LocaleMpq, "DBFilesClient\\Map.dbc", SFILE_OPEN_PATCHED_FILE, &file))
        return false;
    DBCFile dbc(file);
    bool ok = dbc.open() && dbc.getFieldCount() > 1;
    if (!ok)
        Problems.Explain(LocaleMpq, LocaleMpqChain, "DBFilesClient\\Map.dbc");
    bool found = false;
    for (size_t i = 0; ok && i < dbc.getRecordCount(); ++i)
    {
        char const* map = dbc.getRecord(i).getString(1);
        char name[1024];
        WDT_file wdt;
        if (!FormatWorldMapWdtPath(name, sizeof(name), map))
            continue;
        if (!wdt.loadFile(WorldMpq, name, false))
        {
            // Some maps of the table never got a grid
            if (wdt.GetLoadStatus() == FileLoadStatus::Missing)
                continue;
            Problems.Explain(WorldMpq, WorldMpqChain, name,
                wdt.GetLoadStatus() == FileLoadStatus::FormatError ? 0 : wdt.GetLoadError());
            ok = false;
            break;
        }
        found = true;
        for (uint32 tile = 0; tile < WDT_MAP_SIZE * WDT_MAP_SIZE; ++tile)
        {
            uint32 const y = tile / WDT_MAP_SIZE, x = tile % WDT_MAP_SIZE;
            if (!IsWdtTileActive(wdt.main->adt_list[y][x].flag))
                continue;
            ADT_file adt;
            ok = FormatWorldMapAdtPath(name, sizeof(name), map, x, y) && adt.loadFile(WorldMpq, name, false);
            if (!ok)
                Problems.Explain(WorldMpq, WorldMpqChain, name,
                    adt.GetLoadStatus() == FileLoadStatus::FormatError ? 0 : adt.GetLoadError());
            break;
        }
    }
    SFileCloseFile(file);
    if (ok && !found)
        Problems.Missing("", "World\\Maps");
    return ok && found;
}

// How many different archives are open
uint32 CountOpened()
{
    std::set<std::string> opened(LocaleMpqChain.begin(), LocaleMpqChain.end());
    opened.insert(WorldMpqChain.begin(), WorldMpqChain.end());
    return uint32(opened.size());
}

// One line with the result, then one SOURCE_PROBLEM line for each part of the folder that cannot be used
int ProbeResult(char const* status, char const* locale, uint32 build, uint32 opened, bool canary)
{
    printf("COMPANION_SOURCE_PROBE v1 status=%s locale=%s build=%u opened=%u canary=%s\n",
        status, locale, build, opened, canary ? "ok" : "no");
    Problems.Release();
    if (WorldMpq != NULL)
        SFileCloseArchive(WorldMpq);
    if (LocaleMpq != NULL)
        SFileCloseArchive(LocaleMpq);
    WorldMpq = LocaleMpq = NULL;
    return strcmp(status, "ok") == 0 ? 0 : 1;
}

int RunSourceProbe()
{
    CONF_probeQuiet = true;
    Problems.Hold();
    int locale = -1;
    if (CONF_probeLocale != nullptr)
    {
        for (int i = 0; i < LOCALES_COUNT; ++i)
        {
            if (strcmp(Locales[i], CONF_probeLocale) == 0)
            {
                locale = i;
                break;
            }
        }
    }
    if (locale < 0)
        return ProbeResult("bad_locale", "-", 0, 0, false);
    if (!LoadLocaleMPQFile(locale))
        return ProbeResult("open_failed", Locales[locale], 0, 0, false);
    uint32 build = 0;
    std::string error;
    if (!ReadComponentBuild(locale, &build, &error))
    {
        std::string const name = std::string("component.wow-") + Locales[locale] + ".txt";
        Problems.Explain(LocaleMpq, LocaleMpqChain, name.c_str());
        return ProbeResult("bad_component", Locales[locale], 0, 0, false);
    }
    if (!LoadCommonMPQFiles(build))
        return ProbeResult("open_failed", Locales[locale], build, 0, false);
    uint32 const opened = CountOpened();
    if (!CheckMapDbcCanary())
    {
        Problems.Explain(LocaleMpq, LocaleMpqChain, "DBFilesClient\\Map.dbc");
        return ProbeResult("bad_canary", Locales[locale], build, opened, false);
    }
    // An older chain is refused by its number, whatever else is wrong with it
    char const* status = build != CONF_TargetBuild ? "ok" : !CheckLiquidTable() ? "bad_table" :
        !CheckNameLists() ? "bad_list" : !CheckTerrainSample() ? "bad_world" : "ok";
    return ProbeResult(status, Locales[locale], build, opened, true);
}

int main(int argc, char * arg[])
{
    // Unbuffered, so a log redirected to a file keeps every line even if the tool stops early
    setvbuf(stdout, NULL, _IONBF, 0);

    HandleArgs(argc, arg);
    Problems.SetRoot(input_path, "");
    if (CONF_probeSource)
        return RunSourceProbe();

    printf("Map & DBC Extractor\n");
    printf("===================\n");

    int FirstLocale = -1;
    uint32 build = 0;

    for (int i = 0; i < LOCALES_COUNT; ++i)
    {
        //Open MPQs
        if (!LoadLocaleMPQFile(i))
        {
            if (GetLastError() != ERROR_PATH_NOT_FOUND)
                printf("Unable to load %s locale archives!\n", Locales[i]);
            continue;
        }

        printf("Detected locale: %s\n", Locales[i]);
        if ((CONF_extract & EXTRACT_DBC) == 0)
        {
            FirstLocale = i;
            build = ReadBuild(i);
            if (build > CONF_TargetBuild)
            {
                printf("Base locale-%s.MPQ has build higher than target build (%u > %u), nothing extracted!\n", Locales[i], build, CONF_TargetBuild);
                return 1;
            }

            printf("Detected client build: %u\n", build);
            printf("\n");
            break;
        }

        //Extract DBC files
        uint32 tempBuild = ReadBuild(i);
        printf("Detected client build %u for locale %s\n", tempBuild, Locales[i]);
        if (tempBuild > CONF_TargetBuild)
        {
            SFileCloseArchive(LocaleMpq);
            printf("Base locale-%s.MPQ has build higher than target build (%u > %u), nothing extracted!\n", Locales[i], tempBuild, CONF_TargetBuild);
            continue;
        }

        printf("\n");
        if (!CheckNameLists())
            FailedFiles.push_back(LISTFILE_NAME);
        ExtractDBCFiles(i, FirstLocale < 0);
        ExtractDB2Files(i, FirstLocale < 0);

        if (FirstLocale < 0)
        {
            FirstLocale = i;
            build = tempBuild;
        }

        //Close MPQs
        SFileCloseArchive(LocaleMpq);
    }

    if (FirstLocale < 0)
    {
        printf("No locales detected\n");
        return 1;
    }

    if (CONF_extract & EXTRACT_CAMERA)
    {
        printf("Using locale: %s\n", Locales[FirstLocale]);

        // Open MPQs
        if (!LoadLocaleMPQFile(FirstLocale))
        {
            printf("Failed to load locale archives\n");
            return 1;
        }
        if (!LoadCommonMPQFiles(build))
        {
            printf("Failed to load required common MPQ archives\n");
            if (LocaleMpq)
                SFileCloseArchive(LocaleMpq);
            return 1;
        }

        // Extract cameras
        ExtractCameraFiles(FirstLocale, true);

        // Close MPQs
        SFileCloseArchive(WorldMpq);
        SFileCloseArchive(LocaleMpq);
    }

    if (CONF_extract & EXTRACT_MAP)
    {
        printf("Using locale: %s\n", Locales[FirstLocale]);

        // Open MPQs
        if (!LoadLocaleMPQFile(FirstLocale))
        {
            printf("Failed to load locale archives\n");
            return 1;
        }
        if (!LoadCommonMPQFiles(build))
        {
            printf("Failed to load required common MPQ archives\n");
            if (LocaleMpq)
                SFileCloseArchive(LocaleMpq);
            return 1;
        }

        // Extract maps
        ExtractMapsFromMpq(build);

        // Close MPQs
        SFileCloseArchive(WorldMpq);
        SFileCloseArchive(LocaleMpq);
    }

    PrintExtractionSummary();
    return FailedFiles.empty() ? 0 : 1;
}
