#include "StormLib.h"
#include "loadlib.h"
#include "wdt.h"
#include "adt.h"

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <utility>
#include <vector>

namespace
{
void AppendU32(std::vector<uint8_t>& out, uint32_t value)
{
    uint8_t bytes[4] = {
        static_cast<uint8_t>(value & 0xFF),
        static_cast<uint8_t>((value >> 8) & 0xFF),
        static_cast<uint8_t>((value >> 16) & 0xFF),
        static_cast<uint8_t>((value >> 24) & 0xFF)
    };
    out.insert(out.end(), bytes, bytes + 4);
}

void WriteU16At(std::vector<uint8_t>& out, size_t pos, uint16_t value)
{
    out[pos] = static_cast<uint8_t>(value & 0xFF);
    out[pos + 1] = static_cast<uint8_t>((value >> 8) & 0xFF);
}

void WriteU32At(std::vector<uint8_t>& out, size_t pos, uint32_t value)
{
    out[pos] = static_cast<uint8_t>(value & 0xFF);
    out[pos + 1] = static_cast<uint8_t>((value >> 8) & 0xFF);
    out[pos + 2] = static_cast<uint8_t>((value >> 16) & 0xFF);
    out[pos + 3] = static_cast<uint8_t>((value >> 24) & 0xFF);
}

void AppendMagic(std::vector<uint8_t>& out, char const* magic)
{
    out.insert(out.end(), magic, magic + 4);
}

std::vector<uint8_t> MakeMver(uint32_t version)
{
    std::vector<uint8_t> out;
    AppendMagic(out, "REVM");
    AppendU32(out, 4);
    AppendU32(out, version);
    return out;
}

std::vector<uint8_t> MakeValidWdt(bool withWmo)
{
    std::vector<uint8_t> out = MakeMver(FILE_FORMAT_VERSION);
    AppendMagic(out, "DHPM");
    AppendU32(out, static_cast<uint32_t>(sizeof(wdt_MPHD) - 8));
    out.resize(out.size() + sizeof(wdt_MPHD) - 8, 0);
    AppendMagic(out, "NIAM");
    AppendU32(out, static_cast<uint32_t>(sizeof(wdt_MAIN) - 8));
    out.resize(out.size() + sizeof(wdt_MAIN) - 8, 0);
    if (withWmo)
    {
        AppendMagic(out, "OMWM");
        AppendU32(out, 0);
    }
    return out;
}

std::vector<uint8_t> MakeAdt(int mcnkCount, bool tinyMcnt,
                             bool mcvt, bool badMcvtSize)
{
    std::vector<uint8_t> out = MakeMver(FILE_FORMAT_VERSION);
    AppendMagic(out, "RDHM");
    AppendU32(out, 64);
    out.resize(out.size() + 64, 0);
    for (int i = 0; i < mcnkCount; ++i)
    {
        AppendMagic(out, "KNCM");
        if (tinyMcnt && i == 0)
        {
            AppendU32(out, 8);
            out.resize(out.size() + 8, 0);
            continue;
        }
        if (mcvt && i == 0)
        {
            uint32_t chunkSize = static_cast<uint32_t>(
                (sizeof(adt_MCNK) - 8) + 8 + (sizeof(adt_MCVT) - 8));
            AppendU32(out, chunkSize);
            out.resize(out.size() + sizeof(adt_MCNK) - 8, 0);
            AppendMagic(out, "TVCM");
            AppendU32(out, static_cast<uint32_t>(
                badMcvtSize ? sizeof(adt_MCVT) - 9 : sizeof(adt_MCVT) - 8));
            out.resize(out.size() + sizeof(adt_MCVT) - 8, 0);
            continue;
        }
        AppendU32(out, static_cast<uint32_t>(sizeof(adt_MCNK) - 8));
        out.resize(out.size() + sizeof(adt_MCNK) - 8, 0);
    }
    return out;
}

std::vector<uint8_t> MakeValidAdt()
{
    return MakeAdt(256, false, false, false);
}

std::vector<uint8_t> MakeLiquidAdt(int mode)
{
    std::vector<uint8_t> out = MakeAdt(256, false, false, false);
    size_t mh2oStart = out.size();
    uint32 mh2oOffset =
        mode == 1 ? 0xFFFFFFu : static_cast<uint32>(mh2oStart - 20);
    WriteU32At(out, 12 + 48, mh2oOffset);
    if (mode == 1)
        return out;

    AppendMagic(out, "O2HM");
    AppendU32(out, 3096);
    size_t entriesStart = out.size();
    out.resize(out.size() + 3072, 0);
    size_t headerStart = out.size();
    out.resize(out.size() + 24, 0);
    uint32 offsData1 = mode == 2
        ? 0xFFFFFFu
        : static_cast<uint32>(headerStart - (mh2oStart + 8));
    WriteU32At(out, entriesStart, offsData1);
    WriteU32At(out, entriesStart + 4, 1);
    WriteU16At(out, headerStart, 0);
    WriteU16At(out, headerStart + 2, 2);
    out[headerStart + 12] = mode == 3 ? 4 : 0;
    out[headerStart + 13] = 0;
    out[headerStart + 14] = mode == 3 ? 5 : 8;
    out[headerStart + 15] = 8;
    return out;
}

std::vector<uint8_t> MakeBadMcinAdt()
{
    std::vector<uint8_t> out = MakeAdt(256, false, false, false);
    WriteU32At(out, 12 + 12, 0xFFFFFFu);
    return out;
}

bool AddFile(HANDLE archive, char const* name, std::vector<uint8_t> const& data,
             DWORD flags = 0)
{
    HANDLE file = nullptr;
    if (!SFileCreateFile(archive, name, 0, static_cast<DWORD>(data.size()),
            0, flags, &file))
        return false;
    if (!data.empty() && !SFileWriteFile(file, data.data(),
            static_cast<DWORD>(data.size()), 0))
        return false;
    return SFileFinishFile(file);
}

struct FixtureFile
{
    char const* name;
    std::vector<uint8_t> data;
    DWORD flags;
};

bool CreateArchive(std::string const& path,
                   std::vector<FixtureFile> const& files)
{
    HANDLE archive = nullptr;
    if (!SFileCreateArchive(path.c_str(), MPQ_CREATE_ARCHIVE_V1, 16, &archive))
        return false;
    for (auto const& item : files)
    {
        if (!AddFile(archive, item.name, item.data, item.flags))
        {
            SFileCloseArchive(archive);
            return false;
        }
    }
    return SFileCloseArchive(archive);
}

bool LoadWdtStatus(WDT_file& loader, HANDLE archive, char const* name,
                   bool expectedOk, FileLoadStatus expectedStatus)
{
    char path[128];
    std::snprintf(path, sizeof(path), "%s", name);
    bool ok = loader.loadFile(archive, path, false);
    return ok == expectedOk && loader.GetLoadStatus() == expectedStatus;
}

bool LoadAdtStatus(ADT_file& loader, HANDLE archive, char const* name,
                   bool expectedOk, FileLoadStatus expectedStatus)
{
    char path[128];
    std::snprintf(path, sizeof(path), "%s", name);
    bool ok = loader.loadFile(archive, path, false);
    return ok == expectedOk && loader.GetLoadStatus() == expectedStatus;
}
}

int main(int argc, char** argv)
{
    if (argc != 2)
        return 1;
    std::string const base = argv[1];
    std::string const archivePath = base + "/synthetic.mpq";
    std::string const patchPath = base + "/synthetic-patch.mpq";
    std::string const corruptPath = base + "/corrupt.mpq";
    std::string const missingPath = base + "/missing.mpq";

    std::vector<uint8_t> truncatedWdt = MakeMver(FILE_FORMAT_VERSION);
    truncatedWdt.resize(20, 0);

    std::vector<uint8_t> oversizedWdt = MakeMver(FILE_FORMAT_VERSION);
    AppendMagic(oversizedWdt, "DHPM");
    AppendU32(oversizedWdt, 0xFFFFFFFFu);
    oversizedWdt.resize(oversizedWdt.size() + 32, 0);

    std::vector<uint8_t> badMagicWdt = MakeValidWdt(false);
    badMagicWdt[12] = 'X';

    std::vector<uint8_t> wrongVersion = MakeMver(FILE_FORMAT_VERSION - 1);

    std::vector<uint8_t> badAdt = MakeMver(FILE_FORMAT_VERSION);
    AppendMagic(badAdt, "RDHM");
    AppendU32(badAdt, 0xFFFFFFFFu);
    std::vector<uint8_t> extraMcntAdt = MakeAdt(257, false, false, false);
    std::vector<uint8_t> tinyMcntAdt = MakeAdt(256, true, false, false);
    std::vector<uint8_t> validMcvtAdt = MakeAdt(256, false, true, false);
    std::vector<uint8_t> badMcvtAdt = MakeAdt(256, false, true, true);
    std::vector<uint8_t> validLiquidAdt = MakeLiquidAdt(0);
    std::vector<uint8_t> badLiquidOffsetAdt = MakeLiquidAdt(1);
    std::vector<uint8_t> badLiquidDataAdt = MakeLiquidAdt(2);
    std::vector<uint8_t> badLiquidExtentAdt = MakeLiquidAdt(3);
    std::vector<uint8_t> badMcinOffsetAdt = MakeBadMcinAdt();

    std::vector<uint8_t> garbage = {'n', 'o', 't', ' ', 'm', 'q', 'p'};

    bool ok = CreateArchive(archivePath, {
        {"valid.wdt", MakeValidWdt(true), 0},
        {"valid-no-wmo.wdt", MakeValidWdt(false), 0},
        {"truncated.wdt", truncatedWdt, 0},
        {"oversized.wdt", oversizedWdt, 0},
        {"bad-magic.wdt", badMagicWdt, 0},
        {"wrong-version.wdt", wrongVersion, 0},
        {"valid.adt", MakeValidAdt(), 0},
        {"bad.adt", badAdt, 0},
        {"extra-mcnk.adt", extraMcntAdt, 0},
        {"tiny-mcnk.adt", tinyMcntAdt, 0},
        {"valid-mcvt.adt", validMcvtAdt, 0},
        {"bad-mcvt-size.adt", badMcvtAdt, 0},
        {"valid-liquid.adt", validLiquidAdt, 0},
        {"bad-liquid-offset.adt", badLiquidOffsetAdt, 0},
        {"bad-liquid-data.adt", badLiquidDataAdt, 0},
        {"bad-liquid-extent.adt", badLiquidExtentAdt, 0},
        {"bad-mcin-offset.adt", badMcinOffsetAdt, 0},
        {"patched.wdt", garbage, 0}
    });
    if (!ok)
        return 10;

    ok = CreateArchive(patchPath, {
        {"patched.wdt", MakeValidWdt(false), 0},
        {"orphan.wdt", std::vector<uint8_t>(16, 0), MPQ_FILE_PATCH_FILE}
    });
    if (!ok)
        return 11;

    {
        FILE* corrupt = std::fopen(corruptPath.c_str(), "wb");
        if (!corrupt || std::fwrite(garbage.data(), 1, garbage.size(), corrupt) !=
                garbage.size() || std::fclose(corrupt) != 0)
            return 12;
    }

    HANDLE archive = nullptr;
    if (!SFileOpenArchive(archivePath.c_str(), 0, MPQ_OPEN_READ_ONLY, &archive))
        return 13;

    WDT_file wdt;
    if (!LoadWdtStatus(wdt, archive, "missing.wdt", false, FileLoadStatus::Missing))
        return 20;
    if (!LoadWdtStatus(wdt, archive, "valid.wdt", true, FileLoadStatus::Ok) ||
        !wdt.main || !wdt.mphd || !wdt.wmo)
        return 21;
    if (!LoadWdtStatus(wdt, archive, "valid-no-wmo.wdt", true, FileLoadStatus::Ok) ||
        !wdt.main || wdt.wmo)
        return 22;
    if (!LoadWdtStatus(wdt, archive, "truncated.wdt", false, FileLoadStatus::FormatError) ||
        wdt.main || wdt.GetData())
        return 23;
    if (!LoadWdtStatus(wdt, archive, "oversized.wdt", false, FileLoadStatus::FormatError))
        return 24;
    if (!LoadWdtStatus(wdt, archive, "bad-magic.wdt", false, FileLoadStatus::FormatError))
        return 25;
    if (!LoadWdtStatus(wdt, archive, "wrong-version.wdt", false, FileLoadStatus::FormatError))
        return 26;
    if (!LoadWdtStatus(wdt, archive, "patched.wdt", false, FileLoadStatus::FormatError))
        return 27;
    if (!LoadWdtStatus(wdt, archive, "missing.wdt", false, FileLoadStatus::Missing) ||
        wdt.main || wdt.GetData())
        return 28;

    ADT_file adt;
    if (!LoadAdtStatus(adt, archive, "valid.adt", true, FileLoadStatus::Ok) ||
        !adt.prepareLoadedData())
        return 30;
    if (!LoadAdtStatus(adt, archive, "bad.adt", false, FileLoadStatus::FormatError))
        return 31;
    if (!LoadAdtStatus(adt, archive, "missing.adt", false, FileLoadStatus::Missing))
        return 32;
    if (!LoadAdtStatus(adt, archive, "valid-mcvt.adt", true, FileLoadStatus::Ok))
        return 33;
    if (!LoadAdtStatus(adt, archive, "extra-mcnk.adt", false, FileLoadStatus::FormatError))
        return 34;
    if (!LoadAdtStatus(adt, archive, "tiny-mcnk.adt", false, FileLoadStatus::FormatError))
        return 35;
    if (!LoadAdtStatus(adt, archive, "bad-mcvt-size.adt", false, FileLoadStatus::FormatError))
        return 36;
    if (!LoadAdtStatus(adt, archive, "valid-liquid.adt", true, FileLoadStatus::Ok))
        return 60;
    if (!LoadAdtStatus(adt, archive, "bad-liquid-offset.adt", false, FileLoadStatus::FormatError))
        return 61;
    if (!LoadAdtStatus(adt, archive, "bad-liquid-data.adt", false, FileLoadStatus::FormatError))
        return 62;
    if (!LoadAdtStatus(adt, archive, "bad-liquid-extent.adt", false, FileLoadStatus::FormatError))
        return 63;
    if (!LoadAdtStatus(adt, archive, "bad-mcin-offset.adt", false, FileLoadStatus::FormatError))
        return 64;

    if (SFileOpenPatchArchive(archive, missingPath.c_str(), "", 0))
        return 40;
    if (GetLastError() != ERROR_FILE_NOT_FOUND)
        return 41;
    if (SFileOpenPatchArchive(archive, corruptPath.c_str(), "", 0))
        return 42;
    if (GetLastError() == ERROR_FILE_NOT_FOUND)
        return 43;

    if (!SFileOpenPatchArchive(archive, patchPath.c_str(), "", 0))
        return 44;
    if (!LoadWdtStatus(wdt, archive, "patched.wdt", true, FileLoadStatus::Ok) ||
        !wdt.main)
        return 45;
    if (!LoadWdtStatus(wdt, archive, "orphan.wdt", false, FileLoadStatus::OpenError))
        return 46;
    if (!LoadWdtStatus(wdt, archive, "missing.wdt", false, FileLoadStatus::Missing))
        return 47;
    {
        HANDLE orphan = nullptr;
        if (SFileOpenFileEx(archive, "orphan.wdt", SFILE_OPEN_PATCHED_FILE, &orphan) ||
            GetLastError() != ERROR_BASE_FILE_MISSING)
            return 48;
    }

    SFileCloseArchive(archive);

    HANDLE corruptArchive = nullptr;
    if (SFileOpenArchive(corruptPath.c_str(), 0, MPQ_OPEN_READ_ONLY, &corruptArchive))
        return 50;
    if (GetLastError() == ERROR_FILE_NOT_FOUND)
        return 51;

    HANDLE missingArchive = nullptr;
    if (SFileOpenArchive(missingPath.c_str(), 0, MPQ_OPEN_READ_ONLY, &missingArchive))
        return 52;
    if (GetLastError() != ERROR_FILE_NOT_FOUND)
        return 53;

    return 0;
}
