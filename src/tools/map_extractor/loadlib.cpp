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

#include "loadlib.h"
#include <cstdio>
#include <cstring>

u_map_fcc MverMagic = { {'R','E','V','M'} };

FileLoader::FileLoader()
{
    data = 0;
    data_size = 0;
    load_error = 0;
    load_status = FileLoadStatus::Ok;
    version = 0;
}

FileLoader::~FileLoader()
{
    free();
}

bool FileLoader::loadFile(HANDLE mpq, char* filename, bool log)
{
    free();
    load_error = 0;
    load_status = FileLoadStatus::OpenError;
    HANDLE file;
    if (!SFileOpenFileEx(mpq, filename, SFILE_OPEN_PATCHED_FILE, &file))
    {
        load_error = GetLastError();
        load_status = ClassifyFileLoad(false,
            load_error == ERROR_FILE_NOT_FOUND, false, false, 0, 0, false);
        if (log)
            printf("No such file %s\n", filename);
        return false;
    }

    DWORD sizeHigh = 0;
    data_size = SFileGetFileSize(file, &sizeHigh);
    if (data_size == SFILE_INVALID_SIZE || sizeHigh != 0 ||
        data_size > 64u * 1024u * 1024u)
    {
        load_error = ERROR_FILE_CORRUPT;
        load_status = ClassifyFileLoad(true, false, false, false, 0, 0, false);
        if (log)
            printf("Error loading %s\n", filename);
        SFileCloseFile(file);
        free();
        return false;
    }
    data = new uint8[data_size];
    if (!data)
    {
        load_error = ERROR_NOT_ENOUGH_MEMORY;
        load_status = ClassifyFileLoad(true, false, true, false, 0, data_size, false);
        if (log)
            printf("Error loading %s\n", filename);
        SFileCloseFile(file);
        free();
        return false;
    }
    DWORD readBytes = 0;
    bool readOk = SFileReadFile(file, data, data_size, &readBytes, NULL);
    uint32 readError = readOk ? 0 : GetLastError();
    bool parsed = readOk && readBytes == data_size && prepareLoadedData();
    load_status = ClassifyFileLoad(true, false, true, readOk, readBytes, data_size, parsed);
    if (load_status == FileLoadStatus::Ok)
    {
        SFileCloseFile(file);
        return true;
    }
    load_error = readError ? readError : ERROR_FILE_CORRUPT;
    if (log)
        printf("Error loading %s\n", filename);
    SFileCloseFile(file);
    free();
    return false;
}

bool FileLoader::prepareLoadedData()
{
    if (!data || data_size < sizeof(file_MVER))
        return false;
    std::memcpy(&versionData, data, sizeof(file_MVER));
    version = &versionData;
    if (version->fcc != MverMagic.fcc)
        return false;
    if (version->ver != FILE_FORMAT_VERSION)
        return false;
    return true;
}

void FileLoader::free()
{
    if (data) delete[] data;
    data = 0;
    data_size = 0;
    version = 0;
}
