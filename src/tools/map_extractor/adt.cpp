/*
 * Copyright (C) 2005-2013 MaNGOS <http://www.getmangos.com/>
 * Copyright (C) 2008-2013 Trinity <http://www.trinitycore.org/>
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA 02111-1307 USA
 */

#define _CRT_SECURE_NO_DEPRECATE

#include "adt.h"
#include <cstdint>
#include <cstring>

namespace
{
bool FitsRange(uint64_t total, uint64_t offset, uint64_t need)
{
    return offset <= total && need <= total - offset;
}
}

bool ADT_file::validateLoadedOffsets()
{
    uint8* base = GetData();
    uint32 dataSize = GetDataSize();
    uint32 mhdrOffset = 8 + version->size;
    adt_MHDR const* grid = a_grid;
    uint64_t fieldsBase = static_cast<uint64_t>(mhdrOffset) + 8;
    if (fieldsBase > dataSize)
        return false;

    if (grid->offsMCIN)
    {
        uint64_t mcinPos = fieldsBase + grid->offsMCIN;
        if (!FitsRange(dataSize, mcinPos, sizeof(adt_MCIN)))
            return false;
        adt_MCIN mcin;
        std::memcpy(&mcin, base + mcinPos, sizeof(mcin));
        for (int i = 0; i < ADT_CELLS_PER_GRID; ++i)
        {
            for (int j = 0; j < ADT_CELLS_PER_GRID; ++j)
            {
                uint32 offsMCNK = mcin.cells[i][j].offsMCNK;
                if (!offsMCNK)
                    continue;
                int64_t target = static_cast<int64_t>(mcinPos) +
                                 static_cast<int64_t>(offsMCNK) - 84;
                if (target < 0 ||
                    !FitsRange(dataSize, static_cast<uint64_t>(target),
                               sizeof(adt_MCNK)))
                    return false;
                adt_MCNK cell;
                std::memcpy(&cell, base + target, sizeof(cell));
                if (cell.offsMCVT)
                {
                    uint64_t mcvtPos = static_cast<uint64_t>(target) +
                                       cell.offsMCVT;
                    if (!FitsRange(dataSize, mcvtPos, sizeof(adt_MCVT)))
                        return false;
                }
                if (cell.offsMCLQ)
                {
                    uint64_t mclqPos = static_cast<uint64_t>(target) +
                                       cell.offsMCLQ;
                    uint64_t need = cell.sizeMCLQ > 8 ? sizeof(adt_MCLQ) : 4;
                    if (!FitsRange(dataSize, mclqPos, need))
                        return false;
                }
            }
        }
    }

    if ((grid->flags & 1) && grid->offsMFBO)
    {
        uint64_t mfboPos = fieldsBase + grid->offsMFBO;
        if (!FitsRange(dataSize, mfboPos, sizeof(adt_MFBO)))
            return false;
    }

    if (grid->offsMH2O)
    {
        uint64_t h2oPos = fieldsBase + grid->offsMH2O;
        if (!FitsRange(dataSize, h2oPos, sizeof(adt_MH2O)))
            return false;
        adt_MH2O h2o;
        std::memcpy(&h2o, base + h2oPos, sizeof(h2o));
        for (int i = 0; i < ADT_CELLS_PER_GRID; ++i)
        {
            for (int j = 0; j < ADT_CELLS_PER_GRID; ++j)
            {
                adt_MH2O::adt_LIQUID const& entry = h2o.liquid[i][j];
                if (!entry.used || !entry.offsData1)
                    continue;
                uint64_t headerPos = h2oPos + 8 + entry.offsData1;
                if (!FitsRange(dataSize, headerPos,
                               sizeof(adt_liquid_header)))
                    return false;
                adt_liquid_header header;
                std::memcpy(&header, base + headerPos, sizeof(header));
                uint32 width = header.width;
                uint32 height = header.height;
                if (width > ADT_CELL_SIZE || height > ADT_CELL_SIZE ||
                    header.xOffset + width > ADT_CELL_SIZE ||
                    header.yOffset + height > ADT_CELL_SIZE)
                    return false;
                if (header.offsData2a &&
                    !FitsRange(dataSize, h2oPos + 8 + header.offsData2a,
                               sizeof(uint64_t)))
                    return false;
                if (header.offsData2b)
                {
                    uint64_t data2 = h2oPos + 8 + header.offsData2b;
                    uint64_t samples =
                        static_cast<uint64_t>(width + 1) * (height + 1);
                    bool noHeight =
                        (header.formatFlags & ADT_LIQUID_HEADER_NO_HIGHT) != 0;
                    bool fullLight =
                        (header.formatFlags & ADT_LIQUID_HEADER_FULL_LIGHT) != 0;
                    if (!noHeight && !FitsRange(dataSize, data2,
                                                samples * sizeof(float)))
                        return false;
                    if (!fullLight)
                    {
                        uint64_t lightPos =
                            data2 + (noHeight ? 0 : samples * sizeof(float));
                        if (!FitsRange(dataSize, lightPos, 1))
                            return false;
                    }
                }
            }
        }
    }

    return true;
}

// Helper
int holetab_h[4] = {0x1111, 0x2222, 0x4444, 0x8888};
int holetab_v[4] = {0x000F, 0x00F0, 0x0F00, 0xF000};

u_map_fcc MHDRMagic = { {'R','D','H','M'} };
u_map_fcc MCINMagic = { {'N','I','C','M'} };
u_map_fcc MH2OMagic = { {'O','2','H','M'} };
u_map_fcc MCNKMagic = { {'K','N','C','M'} };
u_map_fcc MCVTMagic = { {'T','V','C','M'} };
u_map_fcc MCLQMagic = { {'Q','L','C','M'} };
u_map_fcc MFBOMagic = { { 'O','B','F','M' } };

bool isHole(int holes, int i, int j)
{
    int testi = i / 2;
    int testj = j / 4;
    if(testi > 3) testi = 3;
    if(testj > 3) testj = 3;
    return (holes & holetab_h[testi] & holetab_v[testj]) != 0;
}

//
// Adt file loader class
//
ADT_file::ADT_file()
{
    a_grid = 0;
}

ADT_file::~ADT_file()
{
    free();
}

void ADT_file::free()
{
    a_grid = 0;
    FileLoader::free();
}

//
// Adt file check function
//
bool ADT_file::prepareLoadedData()
{
    // Check parent
    if (!FileLoader::prepareLoadedData())
        return false;

    // Check and prepare MHDR
    uint32 dataSize = GetDataSize();
    if (version->size > dataSize - 8)
        return false;
    uint32 mhdrOffset = 8 + version->size;
    if (dataSize - mhdrOffset < sizeof(adt_MHDR))
        return false;
    a_grid = (adt_MHDR*)(GetData() + mhdrOffset);
    if (!validateLoadedOffsets())
        return false;
    if (!a_grid->prepareLoadedData())
        return false;

    // funny offsets calculations because there is no mapping for them and they have variable lengths
    uint8* gridBase = (uint8*)a_grid;
    uint8* end = GetData() + dataSize;
    if (a_grid->size > (uint32)(end - (gridBase + 8)))
        return false;
    uint8* ptr = gridBase + a_grid->size + 8;
    uint32 mcnk_count = 0;
    memset(cells, 0, ADT_CELLS_PER_GRID * ADT_CELLS_PER_GRID * sizeof(adt_MCNK*));
    memset(cellsMcvt, 0, ADT_CELLS_PER_GRID * ADT_CELLS_PER_GRID * sizeof(adt_MCVT*));

    while (ptr < end)
    {
        if ((size_t)(end - ptr) < 8)
            return false;
        uint32 header;
        uint32 size;
        std::memcpy(&header, ptr, sizeof(header));
        std::memcpy(&size, ptr + 4, sizeof(size));
        if (size > (uint32)(end - (ptr + 8)))
            return false;
        if (header == MCNKMagic.fcc)
        {
            if (mcnk_count >= ADT_CELLS_PER_GRID * ADT_CELLS_PER_GRID ||
                size < sizeof(adt_MCNK) - 8)
                return false;
            cells[mcnk_count / ADT_CELLS_PER_GRID][mcnk_count % ADT_CELLS_PER_GRID] = (adt_MCNK*)ptr;
            size_t chunkSize = sizeof(adt_MCNK);

            // Fill sub chunk
            while (chunkSize < size)
            {
                uint32 subHeader;
                uint32 subSize;
                std::memcpy(&subHeader, ptr + chunkSize, sizeof(subHeader));
                std::memcpy(&subSize, ptr + chunkSize + 4, sizeof(subSize));
                if (subSize > size - chunkSize)
                    return false;

                if (subHeader == MCVTMagic.fcc)
                {
                    if (subSize != sizeof(adt_MCVT) - 8)
                        return false;
                    cellsMcvt[(mcnk_count) / ADT_CELLS_PER_GRID][(mcnk_count) % ADT_CELLS_PER_GRID] = (adt_MCVT*)(ptr + chunkSize);
                    break;
                }

                chunkSize += subSize + 8;
            }

            ++mcnk_count;
        }

        // move to next chunk
        ptr += size + 8;
    }

    if (mcnk_count != ADT_CELLS_PER_GRID * ADT_CELLS_PER_GRID)
        return false;

    return true;
}

bool adt_MHDR::prepareLoadedData()
{
    if (fcc != MHDRMagic.fcc)
        return false;

    if (size != sizeof(adt_MHDR) - 8)
        return false;

    // Check and prepare MCIN
    if (offsMCIN && !getMCIN()->prepareLoadedData())
        return false;

    // Check and prepare MH2O
    if (offsMH2O && !getMH2O()->prepareLoadedData())
        return false;

    return true;
}

bool adt_MCIN::prepareLoadedData()
{
    if (fcc != MCINMagic.fcc)
        return false;

    // Check cells data
    for (int i = 0; i < ADT_CELLS_PER_GRID; i++)
        for (int j = 0; j < ADT_CELLS_PER_GRID; j++)
            if (cells[i][j].offsMCNK && !getMCNK(i, j)->prepareLoadedData())
                return false;

    return true;
}

bool adt_MH2O::prepareLoadedData()
{
    if (fcc != MH2OMagic.fcc)
        return false;

    // Check liquid data
//    for (int i=0; i<ADT_CELLS_PER_GRID;i++)
//        for (int j=0; j<ADT_CELLS_PER_GRID;j++)

    return true;
}

bool adt_MCNK::prepareLoadedData()
{
    if (fcc != MCNKMagic.fcc)
        return false;

    // Check height map
    if (offsMCVT && !getMCVT()->prepareLoadedData())
        return false;
    // Check liquid data
    if (offsMCLQ && !getMCLQ()->prepareLoadedData())
        return false;

    return true;
}

bool adt_MCVT::prepareLoadedData()
{
    if (fcc != MCVTMagic.fcc)
        return false;

    if (size != sizeof(adt_MCVT)-8)
        return false;

    return true;
}

bool adt_MCLQ::prepareLoadedData()
{
    if (fcc != MCLQMagic.fcc)
        return false;

    return true;
}

bool adt_MFBO::prepareLoadedData()
{
    return fcc == MFBOMagic.fcc;
}
