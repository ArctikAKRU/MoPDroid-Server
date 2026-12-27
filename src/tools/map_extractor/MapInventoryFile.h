#ifndef MAP_INVENTORY_FILE_H
#define MAP_INVENTORY_FILE_H

#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>

#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <fcntl.h>
#include <io.h>
#include <sys/stat.h>
#include <windows.h>
#else
#include <fcntl.h>
#include <unistd.h>
#endif

#include "MapInventoryFormat.h"

inline int OpenMapInventoryTemp(char const* path)
{
#ifdef _WIN32
    return _open(path, _O_WRONLY | _O_CREAT | _O_EXCL | _O_BINARY,
        _S_IREAD | _S_IWRITE);
#else
    return ::open(path, O_WRONLY | O_CREAT | O_EXCL, 0666);
#endif
}

inline FILE* FdOpenMapInventoryTemp(int descriptor)
{
#ifdef _WIN32
    return _fdopen(descriptor, "wb");
#else
    return ::fdopen(descriptor, "wb");
#endif
}

inline void CloseMapInventoryFd(int descriptor)
{
#ifdef _WIN32
    _close(descriptor);
#else
    ::close(descriptor);
#endif
}

inline bool RenameMapInventoryTemp(char const* tempPath, char const* finalPath)
{
#ifdef _WIN32
    return MoveFileExA(tempPath, finalPath,
        MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH) != 0;
#else
    return std::rename(tempPath, finalPath) == 0;
#endif
}

inline void UnlinkMapInventoryTemp(char const* tempPath)
{
#ifdef _WIN32
    _unlink(tempPath);
#else
    ::unlink(tempPath);
#endif
}

inline bool WriteMapInventoryFile(char const* path, uint32_t mapId, bool present,
    std::vector<std::string> const& tiles)
{
    if (!path || path[0] == '\0')
        return false;
    std::string tempPath = std::string(path) + ".tmp";
    UnlinkMapInventoryTemp(tempPath.c_str());
    int descriptor = OpenMapInventoryTemp(tempPath.c_str());
    if (descriptor < 0)
        return false;
    FILE* output = FdOpenMapInventoryTemp(descriptor);
    if (!output)
    {
        CloseMapInventoryFd(descriptor);
        UnlinkMapInventoryTemp(tempPath.c_str());
        return false;
    }
    bool ok = WriteMapInventoryStream(output, mapId, present, tiles);
    if (std::fclose(output) != 0)
        ok = false;
    if (!ok)
    {
        UnlinkMapInventoryTemp(tempPath.c_str());
        return false;
    }
    if (!RenameMapInventoryTemp(tempPath.c_str(), path))
    {
        UnlinkMapInventoryTemp(tempPath.c_str());
        return false;
    }
    return true;
}

#endif
