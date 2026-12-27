// Synthetic Detour navmesh fixture for navpath route checks.
// Writes server-compatible .mmap/.mmtile files for single-tile, tile-boundary,
// multi-level, and missing-adjacent-tile route scenarios.
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <cstdint>
#include <string>
#include <sys/stat.h>

#include "DetourNavMesh.h"
#include "DetourNavMeshBuilder.h"

namespace {

const float GRID = 1600.0f / 3.0f;
const uint32_t MMAP_MAGIC = 0x4d4d4150;
const uint32_t MMAP_VERSION = 7;

struct MmapTileHeader {
    uint32_t mmapMagic;
    uint32_t dtVersion;
    uint32_t mmapVersion;
    uint32_t size;
    char usesLiquids;
    char padding[3];
};
static_assert(sizeof(MmapTileHeader) == 20, "MmapTileHeader layout");

bool write_file(const std::string& path, const void* data, size_t size) {
    FILE* f = std::fopen(path.c_str(), "wb");
    if (!f)
        return false;
    bool ok = std::fwrite(data, size, 1, f) == 1;
    std::fclose(f);
    return ok;
}

bool write_params(const std::string& dir, uint32_t mapId, float origZ,
                  int maxTiles, int maxPolys) {
    dtNavMeshParams nav;
    std::memset(&nav, 0, sizeof(nav));
    nav.tileWidth = GRID;
    nav.tileHeight = GRID;
    nav.orig[0] = 0.0f;
    nav.orig[1] = 0.0f;
    nav.orig[2] = origZ;
    nav.maxTiles = maxTiles;
    nav.maxPolys = maxPolys;
    char name[32];
    std::snprintf(name, sizeof(name), "/%04u.mmap", mapId);
    return write_file(dir + name, &nav, sizeof(nav));
}

bool write_tile(const std::string& dir, uint32_t mapId, int fileX, int fileY,
                int tileX, int tileY, float bminZ, float bmaxZ,
                const unsigned short* verts, int vertCount,
                const unsigned short* polys, int polyCount,
                unsigned short maxPolys) {
    unsigned short flags[8];
    unsigned char areas[8];
    for (int i = 0; i < polyCount && i < 8; ++i) {
        flags[i] = 1;
        areas[i] = 1;
    }
    dtNavMeshCreateParams params;
    std::memset(&params, 0, sizeof(params));
    params.verts = verts;
    params.vertCount = vertCount;
    params.polys = polys;
    params.polyFlags = flags;
    params.polyAreas = areas;
    params.polyCount = polyCount;
    params.nvp = 4;
    params.tileX = tileX;
    params.tileY = tileY;
    params.tileLayer = 0;
    params.bmin[0] = 0.0f;
    params.bmin[1] = 0.0f;
    params.bmin[2] = bminZ;
    params.bmax[0] = GRID;
    params.bmax[1] = 120.0f;
    params.bmax[2] = bmaxZ;
    params.walkableHeight = 10.0f;
    params.walkableRadius = 0.5f;
    params.walkableClimb = 10.0f;
    params.cs = 1.0f;
    params.ch = 1.0f;
    params.buildBvTree = true;

    unsigned char* data = nullptr;
    int dataSize = 0;
    if (!dtCreateNavMeshData(&params, &data, &dataSize) || !data || dataSize <= 0)
        return false;

    MmapTileHeader header;
    std::memset(&header, 0, sizeof(header));
    header.mmapMagic = MMAP_MAGIC;
    header.dtVersion = DT_NAVMESH_VERSION;
    header.mmapVersion = MMAP_VERSION;
    header.size = static_cast<uint32_t>(dataSize);
    header.usesLiquids = 1;

    char name[64];
    std::snprintf(name, sizeof(name), "/%04u_%02d_%02d.mmtile",
                  mapId, fileX, fileY);
    FILE* f = std::fopen((dir + name).c_str(), "wb");
    if (!f) {
        dtFree(data);
        return false;
    }
    bool ok = std::fwrite(&header, sizeof(header), 1, f) == 1 &&
              std::fwrite(data, static_cast<size_t>(dataSize), 1, f) == 1;
    std::fclose(f);
    dtFree(data);
    return ok;
}

} // namespace

int main(int argc, char** argv) {
    if (argc != 2) {
        std::fprintf(stderr, "usage: navpath_fixture <data-dir>\n");
        return 2;
    }
    std::string out = argv[1];
    std::string dir = out + "/mmaps";
    if (mkdir(out.c_str(), 0755) != 0 && errno != EEXIST) {
        std::fprintf(stderr, "mkdir failed: %s\n", out.c_str());
        return 2;
    }
    if (mkdir(dir.c_str(), 0755) != 0 && errno != EEXIST) {
        std::fprintf(stderr, "mkdir failed: %s\n", dir.c_str());
        return 2;
    }

    // Map 9001: asymmetric sloped single tile plus disconnected island.
    if (!write_params(dir, 9001, 1000.0f, 4, 8))
        return 3;
    const unsigned short verts9001[8 * 3] = {
        100, 35, 100,
        300, 45, 100,
        300, 60, 250,
        100, 50, 250,
        380, 72, 330,
        440, 75, 330,
        440, 81, 390,
        380, 78, 390,
    };
    const unsigned short polys9001[2 * 4 * 2] = {
        0, 1, 2, 3,
        0xffff, 0xffff, 0xffff, 0xffff,
        4, 5, 6, 7,
        0xffff, 0xffff, 0xffff, 0xffff,
    };
    if (!write_tile(dir, 9001, 29, 31, 0, 0, 1000.0f, 1000.0f + GRID,
                    verts9001, 8, polys9001, 2, 8))
        return 4;

    // Map 9002: two connected tiles crossing the x=1600 tile boundary.
    // Detour origin 2*GRID puts the tileY=0/1 seam at x=1600, matching the
    // navpath grid boundary between files 9002_29_31 and 9002_28_31.
    if (!write_params(dir, 9002, 2.0f * GRID, 8, 16))
        return 3;
    const unsigned short verts9002a[4 * 3] = {
        100, 65, 334,
        300, 75, 334,
        300, 95, 534,
        100, 85, 534,
    };
    const unsigned short polys9002a[1 * 4 * 2] = {
        0, 1, 2, 3,
        0xffff, 0xffff, 0x8001, 0xffff,
    };
    if (!write_tile(dir, 9002, 29, 31, 0, 0, 1066.0f, 1600.0f,
                    verts9002a, 4, polys9002a, 1, 8))
        return 4;
    const unsigned short verts9002b[4 * 3] = {
        100, 85, 0,
        300, 95, 0,
        300, 105, 100,
        100, 95, 100,
    };
    const unsigned short polys9002b[1 * 4 * 2] = {
        0, 1, 2, 3,
        0x8003, 0xffff, 0xffff, 0xffff,
    };
    if (!write_tile(dir, 9002, 28, 31, 0, 1, 1600.0f, 1600.0f + GRID,
                    verts9002b, 4, polys9002b, 1, 8))
        return 4;

    // Map 9003: dungeon-style multi-level single tile with lower floor, ramp,
    // and upper floor at z=10 and z=50.
    if (!write_params(dir, 9003, 1000.0f, 4, 8))
        return 3;
    const unsigned short verts9003[8 * 3] = {
        100, 10, 100,
        300, 10, 100,
        300, 10, 200,
        100, 10, 200,
        100, 50, 300,
        300, 50, 300,
        300, 50, 400,
        100, 50, 400,
    };
    const unsigned short polys9003[3 * 4 * 2] = {
        0, 1, 2, 3,
        0xffff, 0xffff, 1, 0xffff,
        3, 2, 5, 4,
        0, 0xffff, 2, 0xffff,
        4, 5, 6, 7,
        1, 0xffff, 0xffff, 0xffff,
    };
    if (!write_tile(dir, 9003, 29, 31, 0, 0, 1000.0f, 1000.0f + GRID,
                    verts9003, 8, polys9003, 3, 8))
        return 4;

    // Map 9004: one present tile beside an absent adjacent tile, proving
    // routes into a skipped/replay-filtered neighbor fail closed.
    if (!write_params(dir, 9004, 2.0f * GRID, 4, 8))
        return 3;
    const unsigned short verts9004[4 * 3] = {
        100, 65, 334,
        300, 75, 334,
        300, 85, 434,
        100, 75, 434,
    };
    const unsigned short polys9004[1 * 4 * 2] = {
        0, 1, 2, 3,
        0xffff, 0xffff, 0xffff, 0xffff,
    };
    if (!write_tile(dir, 9004, 29, 31, 0, 0, 1066.0f, 1600.0f,
                    verts9004, 4, polys9004, 1, 8))
        return 4;

    return 0;
}
