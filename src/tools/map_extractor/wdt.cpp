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

#include "wdt.h"
#include <cstring>

u_map_fcc MWMOMagic = { {'O', 'M', 'W', 'M'} };
u_map_fcc MPHDMagic = { {'D', 'H', 'P', 'M'} };
u_map_fcc MAINMagic = { {'N', 'I', 'A', 'M'} };

bool wdt_MWMO::prepareLoadedData()
{
    if (fcc != MWMOMagic.fcc)
        return false;
    return true;
}

bool wdt_MPHD::prepareLoadedData()
{
    if (fcc != MPHDMagic.fcc)
        return false;
    return true;
}

bool wdt_MAIN::prepareLoadedData()
{
    if (fcc != MAINMagic.fcc)
        return false;
    return true;
}

WDT_file::WDT_file()
{
    mphd = 0;
    main = 0;
    wmo  = 0;
}

WDT_file::~WDT_file()
{
    free();
}

void WDT_file::free()
{
    mphd = 0;
    main = 0;
    wmo  = 0;
    FileLoader::free();
}

bool WDT_file::prepareLoadedData()
{
    // Check parent
    if (!FileLoader::prepareLoadedData())
        return false;

    uint8* base = GetData();
    uint32 size = GetDataSize();
    if (version->size > size - 8)
        return false;
    uint32 offset = version->size + 8;
    if (size - offset < sizeof(wdt_MPHD))
        return false;
    std::memcpy(&mphd_storage, base + offset, sizeof(wdt_MPHD));
    mphd = &mphd_storage;
    if (!mphd->prepareLoadedData())
        return false;
    if (mphd->size < sizeof(wdt_MPHD) - 8 || mphd->size > size - offset - 8)
        return false;
    offset += mphd->size + 8;
    if (offset > size || size - offset < sizeof(wdt_MAIN))
        return false;
    std::memcpy(&main_storage, base + offset, sizeof(wdt_MAIN));
    main = &main_storage;
    if (!main->prepareLoadedData())
        return false;
    if (main->size < sizeof(wdt_MAIN) - 8 || main->size > size - offset - 8)
        return false;
    offset += main->size + 8;
    wmo = NULL;
    if (offset <= size && size - offset >= sizeof(wdt_MWMO))
    {
        std::memcpy(&wmo_storage, base + offset, sizeof(wdt_MWMO));
        if (wmo_storage.prepareLoadedData() &&
            wmo_storage.size <= size - offset - 8)
            wmo = &wmo_storage;
    }
    return true;
}
