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
 
#include "model.h"
#include "dbcfile.h"
#include "adtfile.h"
#include "vmapexport.h"
#include "VMapDefinitions.h"
#include <algorithm>
#include <stdio.h>
#include <string>
#include <utility>
#include <vector>

bool ExtractSingleModel(std::string& fname)
{
    if (fname.length() < 4)
        return false;    

    std::string extension = fname.substr(fname.length() - 4, 4);
    if (extension == ".mdx" || extension == ".MDX" || extension == ".mdl" || extension == ".MDL")
    {
        // replace .mdx -> .m2
        fname.erase(fname.length()-2,2);
        fname.append("2");
    }    

    std::string originalName = fname;

    char* name = GetPlainName((char*)fname.c_str());
    FixNameCase(name, strlen(name));
    FixNameSpaces(name, strlen(name));

    std::string output(szWorkDirWmo);
    output += "/";
    output += name;

    if (FileExists(output.c_str()))
        return true;

    Model mdl(originalName);
    if (!mdl.open())
        return false;

    return mdl.ConvertToVMAPModel(output.c_str());
}

typedef std::vector<std::pair<uint32, std::string>> DisplayRows;

// The table the map extractor wrote: it has every update of the client, the one in misc.MPQ has none
static bool ReadDisplayTable(char const* table, DisplayRows& rows)
{
    FILE* file = fopen(table, "rb");
    if (!file)
        return false;

    char magic[4];
    uint32 head[4];                                             // rows, fields, bytes of a row, bytes of all strings
    bool ok = fread(magic, 1, 4, file) == 4 && !memcmp(magic, "WDBC", 4) && fread(head, sizeof(uint32), 4, file) == 4 &&
        head[1] >= 2 && head[1] <= 256 && head[2] == head[1] * 4 && head[0] <= 0x1000000 && head[3] && head[3] <= 0x10000000;
    std::vector<uint32> cells;
    std::vector<char> strings;
    if (ok)
    {
        cells.resize(size_t(head[0]) * head[1]);
        strings.resize(head[3]);
        ok = fread(cells.data(), sizeof(uint32), cells.size(), file) == cells.size() &&
            fread(strings.data(), 1, strings.size(), file) == strings.size() && !strings.back();
    }
    fclose(file);

    for (size_t row = 0; ok && row < head[0]; ++row)
    {
        uint32 name = cells[row * head[1] + 1];
        ok = name < strings.size();
        if (ok)
            rows.emplace_back(cells[row * head[1]], &strings[name]);
    }
    return ok;
}

static bool ReadArchivedDisplayTable(char const* input_path, DisplayRows& rows)
{
    HANDLE archive;
    std::string name = std::string(input_path) + "misc.MPQ";
    if (!SFileOpenArchive(name.c_str(), 0, MPQ_OPEN_READ_ONLY, &archive))
        return false;

    bool ok;
    {
        DBCFile dbc(archive, "DBFilesClient\\GameObjectDisplayInfo.dbc");
        ok = dbc.open();
        if (ok)
            for (DBCFile::Iterator it = dbc.begin(); it != dbc.end(); ++it)
                rows.emplace_back(it->getUInt(0), it->getString(1));
    }
    SFileCloseArchive(archive);
    return ok;
}

void ExtractGameobjectModels(char const* input_path, char const* table)
{
    printf("Extracting GameObject models...");
    DisplayRows rows;
    if (!(*table ? ReadDisplayTable(table, rows) : ReadArchivedDisplayTable(input_path, rows)))
    {
        printf("Fatal error: Invalid GameObjectDisplayInfo.dbc file format!\n");
        exit(1);
    }

    std::string basepath = szWorkDirWmo;
    basepath += "/";
    std::string path;

    std::string modelListPath = basepath + "temp_gameobject_models";
    FILE* model_list = fopen(modelListPath.c_str(), "wb");
    if (!model_list)
    {
        printf("Fatal error: Could not open file %s\n", modelListPath.c_str());
        exit(1);
    }

    fwrite(VMAP::RAW_VMAP_MAGIC, 1, 8, model_list);

    for (std::pair<uint32, std::string> const& row : rows)
    {
        path = row.second;

        if (path.length() < 4)
            continue;

        FixNameCase((char*)path.c_str(), path.size());
        char * name = GetPlainName((char*)path.c_str());
        FixNameSpaces(name, strlen(name));

        char * ch_ext = GetExtension(name);
        if (!ch_ext)
            continue;

        strToLower(ch_ext);

        bool result = false;
        uint8 isWmo = 0;
        if (!strcmp(ch_ext, ".wmo"))
        {
            isWmo = 1;
            result = ExtractSingleWmo(path);
        }
        else if (!strcmp(ch_ext, ".mdl"))   // TODO: extract .mdl files, if needed
            continue;
        else //if (!strcmp(ch_ext, ".mdx") || !strcmp(ch_ext, ".m2"))
            result = ExtractSingleModel(path);

        if (result)
        {
            uint32 displayId = row.first;
            uint32 path_length = strlen(name);
            fwrite(&displayId, sizeof(uint32), 1, model_list);
            fwrite(&isWmo, sizeof(uint8), 1, model_list);
            fwrite(&path_length, sizeof(uint32), 1, model_list);
            fwrite(name, sizeof(char), path_length, model_list);
        }
    }

    CloseWritten(model_list, modelListPath.c_str());

    printf("Done!\n");
}
