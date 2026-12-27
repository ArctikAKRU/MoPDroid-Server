#include "StormLib.h"

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <string>
#include <vector>

namespace
{
bool AddFile(HANDLE archive, char const* name, std::vector<uint8_t> const& data)
{
    HANDLE file = nullptr;
    if (!SFileCreateFile(archive, name, 0, static_cast<DWORD>(data.size()),
            0, 0, &file))
        return false;
    if (!data.empty() && !SFileWriteFile(file, data.data(),
            static_cast<DWORD>(data.size()), 0))
        return false;
    return SFileFinishFile(file);
}

bool WriteArchive(std::filesystem::path const& path,
                  std::vector<std::pair<char const*, std::vector<uint8_t>>> const& files)
{
    std::filesystem::create_directories(path.parent_path());
    HANDLE archive = nullptr;
    if (!SFileCreateArchive(path.string().c_str(), MPQ_CREATE_ARCHIVE_V1, 16,
            &archive))
        return false;
    for (auto const& item : files)
    {
        if (!AddFile(archive, item.first, item.second))
        {
            SFileCloseArchive(archive);
            return false;
        }
    }
    return SFileCloseArchive(archive) != 0;
}

std::vector<uint8_t> ComponentBytes()
{
    std::string text = "component test fixture\nversion=\"18273\"\n";
    return std::vector<uint8_t>(text.begin(), text.end());
}

void Append(std::vector<uint8_t>& out, char const* text, size_t size)
{
    out.insert(out.end(), text, text + size);
}

void AppendNumber(std::vector<uint8_t>& out, uint32_t value)
{
    for (int shift = 0; shift < 32; shift += 8)
        out.push_back(static_cast<uint8_t>(value >> shift));
}

// A table with one record: the number 1, the name and as many zeros as asked for
std::vector<uint8_t> TableBytes(char const* magic, uint32_t zeros)
{
    std::vector<uint8_t> out;
    Append(out, magic, 4);
    for (uint32_t value : {1u, 2 + zeros, (2 + zeros) * 4, 6u, 1u, 1u})
        AppendNumber(out, value);
    out.resize(out.size() + zeros * 4, 0);
    Append(out, "\0Test", 6);
    return out;
}

// The grid of a map without terrain
std::vector<uint8_t> GridBytes()
{
    std::vector<uint8_t> out;
    Append(out, "REVM", 4);
    AppendNumber(out, 4);
    AppendNumber(out, 18);
    Append(out, "DHPM", 4);
    AppendNumber(out, 32);
    out.resize(out.size() + 32, 0);
    Append(out, "NIAM", 4);
    AppendNumber(out, 64 * 64 * 8);
    out.resize(out.size() + 64 * 64 * 8, 0);
    return out;
}

bool WriteTree(std::filesystem::path const& root, bool withPatch,
               bool validMap, bool includeExpansion4)
{
    char const* required[] = {
        "world.MPQ", "model.MPQ", "misc.MPQ", "expansion1.MPQ",
        "expansion2.MPQ", "expansion3.MPQ", "expansion4.MPQ"
    };
    for (char const* name : required)
    {
        if (!includeExpansion4 && std::strcmp(name, "expansion4.MPQ") == 0)
            continue;
        std::vector<std::pair<char const*, std::vector<uint8_t>>> files;
        if (std::strcmp(name, "world.MPQ") == 0)
            files.push_back({"World\\Maps\\Test\\Test.wdt", GridBytes()});
        if (std::strcmp(name, "misc.MPQ") == 0)
            files.push_back({"DBFilesClient\\LiquidType.dbc",
                TableBytes("WDBC", 2)});
        if (!WriteArchive(root / "Data" / name, files))
            return false;
    }
    std::vector<std::pair<char const*, std::vector<uint8_t>>> localeFiles = {
        {"component.wow-enUS.txt", ComponentBytes()},
        {"DBFilesClient\\Map.dbc", TableBytes(validMap ? "WDBC" : "XDBC", 0)},
    };
    if (!WriteArchive(root / "Data" / "enUS" / "locale-enUS.MPQ",
            localeFiles))
        return false;
    if (withPatch)
    {
        if (!WriteArchive(root / "Data" / "enUS" /
                "wow-update-enUS-18273.MPQ",
                {{"component.wow-enUS.txt", ComponentBytes()}}))
            return false;
    }
    return true;
}
}

int main(int argc, char** argv)
{
    if (argc != 3)
        return 1;
    std::filesystem::path const base = argv[1];
    std::string const variant = argv[2];
    if (variant == "good")
        return WriteTree(base / "good", true, true, true) ? 0 : 10;
    if (variant == "bad-canary")
        return WriteTree(base / "bad-canary", false, false, true) ? 0 : 11;
    if (variant == "missing-common")
        return WriteTree(base / "missing-common", false, true, false) ? 0 : 12;
    return 2;
}
