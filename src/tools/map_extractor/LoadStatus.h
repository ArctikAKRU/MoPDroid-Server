#ifndef MAP_EXTRACTION_LOAD_STATUS_H
#define MAP_EXTRACTION_LOAD_STATUS_H

#include <cstdint>

enum class FileLoadStatus
{
    Ok,
    Missing,
    OpenError,
    ReadError,
    FormatError
};

inline FileLoadStatus ClassifyFileLoad(bool opened, bool missing, bool sizeOk,
    bool readOk, uint32_t readBytes, uint32_t size, bool parsed)
{
    if (!opened)
        return missing ? FileLoadStatus::Missing : FileLoadStatus::OpenError;
    if (!sizeOk || !readOk || readBytes != size)
        return FileLoadStatus::ReadError;
    return parsed ? FileLoadStatus::Ok : FileLoadStatus::FormatError;
}

#endif
