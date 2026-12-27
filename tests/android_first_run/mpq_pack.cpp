// Packs a folder into an archive as the game uses them: mpq_pack ARCHIVE FOLDER
// Spoils the stored bytes of one file in it, nothing else: mpq_pack --damage ARCHIVE NAME
#include "StormLib.h"

#include <algorithm>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

int Damage(char const* path, char const* name)
{
    HANDLE archive = nullptr;
    HANDLE file = nullptr;
    ULONGLONG start = 0;
    DWORD stored = 0;
    if (!SFileOpenArchive(path, 0, MPQ_OPEN_READ_ONLY, &archive) ||
        !SFileOpenFileEx(archive, name, SFILE_OPEN_FROM_MPQ, &file) ||
        !SFileGetFileInfo(file, SFILE_INFO_POSITION, &start,
            sizeof(start)) ||
        !SFileGetFileInfo(file, SFILE_INFO_COMPRESSED_SIZE, &stored,
            sizeof(stored)) || stored < 24)
        return 6;
    SFileCloseFile(file);
    SFileCloseArchive(archive);
    std::fstream bytes(path, std::ios::in | std::ios::out | std::ios::binary);
    char part[8];
    bytes.seekg(std::streamoff(start + stored / 2));
    bytes.read(part, sizeof(part));
    for (char& byte : part)
        byte = char(~byte);
    bytes.seekp(std::streamoff(start + stored / 2));
    bytes.write(part, sizeof(part));
    return bytes.flush() ? 0 : 7;
}

int main(int argc, char** argv)
{
    namespace fs = std::filesystem;
    if (argc == 4 && std::string(argv[1]) == "--damage")
        return Damage(argv[2], argv[3]);
    if (argc != 3)
        return 2;
    HANDLE archive = nullptr;
    if (!SFileCreateArchive(argv[1],
            MPQ_CREATE_ARCHIVE_V4, 4096, &archive))
        return 3;
    std::vector<fs::path> files;
    for (auto const& entry : fs::recursive_directory_iterator(argv[2]))
        if (entry.is_regular_file())
            files.push_back(entry.path());
    std::sort(files.begin(), files.end());
    for (fs::path const& path : files)
    {
        std::ifstream in(path, std::ios::binary);
        std::vector<char> data((std::istreambuf_iterator<char>(in)), {});
        std::string name = path.lexically_relative(argv[2]).generic_string();
        std::replace(name.begin(), name.end(), '/', '\\');
        // NAME.ptch holds the raw bytes of an incremental update to NAME
        bool update = path.extension() == ".ptch";
        if (update)
            name.erase(name.size() - 5);
        HANDLE file = nullptr;
        if (!SFileCreateFile(archive, name.c_str(), 0, DWORD(data.size()), 0,
                update ? MPQ_FILE_PATCH_FILE : MPQ_FILE_COMPRESS, &file) ||
            !SFileWriteFile(file, data.data(), DWORD(data.size()),
                update ? 0 : MPQ_COMPRESSION_ZLIB) ||
            !SFileFinishFile(file))
        {
            std::fprintf(stderr, "%s: %u\n", name.c_str(),
                unsigned(GetLastError()));
            return 4;
        }
    }
    return SFileCloseArchive(archive) ? 0 : 5;
}
