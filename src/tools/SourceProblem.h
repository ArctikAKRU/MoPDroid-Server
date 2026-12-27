/*
 * This program is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by the
 * Free Software Foundation; either version 2 of the License, or (at your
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

#ifndef SOURCE_PROBLEM_H
#define SOURCE_PROBLEM_H

#include "StormLib.h"

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <set>
#include <string>
#include <vector>

#ifndef _WIN32
// StormLib.h leaves this out if PLATFORM_WINDOWS is defined, which the server's own headers do on every platform
extern "C" int GetLastError();
#endif

// Says which part of the game folder an extractor cannot use, one line for each:
//   SOURCE_PROBLEM v1 kind=K error=N archives=A,B file=F
// The Android app reads these lines, so the format is fixed. The name of the file comes last, it can hold spaces.
class SourceProblems
{
public:
    // Paths of archives are shown without this start, with the prefix instead
    void SetRoot(std::string const& root, std::string const& prefix)
    {
        _root = root;
        _prefix = prefix;
    }

    // Keep the lines back until Release()
    void Hold() { _held = true; }

    void Release()
    {
        _held = false;
        for (std::string const& line : _lines)
            printf("%s\n", line.c_str());
    }

    size_t Count() const { return _seen.size(); }

    // An archive that is needed and cannot be opened
    void Archive(std::string const& path, unsigned error)
    {
        char const* kind = error == ERROR_FILE_NOT_FOUND ? "archive_missing" :
            IsAccessError(error) ? "archive_unreadable" : "archive_damaged";
        Add(kind, error, Relative(path), "");
    }

    // A needed file that none of the archives has
    void Missing(std::string const& archives, char const* name)
    {
        Add("file_missing", ERROR_FILE_NOT_FOUND, archives.empty() ? "" : Relative(archives), name);
    }

    // A needed file that cannot be used: finds out why. The error of the caller counts if the file can be read now.
    void Explain(HANDLE patched, std::vector<std::string> const& chain, char const* name, unsigned error = 0)
    {
        HANDLE file = NULL;
        if (SFileOpenFileEx(patched, name, SFILE_OPEN_PATCHED_FILE, &file))
        {
            if (unsigned now = ReadAll(file))
                error = now;
            SFileCloseFile(file);
        }
        else if ((error = GetLastError()) == ERROR_FILE_NOT_FOUND)
        {
            Missing("", name);
            return;
        }
        File(chain, name, error);
    }

    // The archives whose own version of the file cannot be read, whatever the others have
    std::vector<std::string> Damaged(std::vector<std::string> const& chain, char const* name, unsigned& error,
        std::vector<std::string>* holders = nullptr) const
    {
        std::vector<std::string> damaged;
        for (std::string const& path : chain)
        {
            HANDLE archive = NULL;
            if (!SFileOpenArchive(path.c_str(), 0, MPQ_OPEN_READ_ONLY, &archive))
                continue;
            HANDLE file = NULL;
            if (SFileOpenFileEx(archive, name, SFILE_OPEN_FROM_MPQ, &file))
            {
                if (holders)
                    holders->push_back(Relative(path));
                if (unsigned own = ReadAll(file))
                {
                    damaged.push_back(Relative(path));
                    error = own;
                }
                SFileCloseFile(file);
            }
            SFileCloseArchive(archive);
        }
        return damaged;
    }

    // The list of names in an archive, given as Damaged() returns it
    void List(std::string const& archive, unsigned error)
    {
        Add(IsAccessError(error) ? "file_unreadable" : "file_damaged", error, archive, LISTFILE_NAME, archive + LISTFILE_NAME);
    }

    // A file that is there and cannot be read, or that has unexpected contents (error 0). Each archive is asked for its
    // own version of the file, so an archive is only blamed for data that is damaged in itself.
    void File(std::vector<std::string> const& chain, char const* name, unsigned error)
    {
        std::vector<std::string> holders;
        std::vector<std::string> damaged;
        // Opening all archives again takes time; the first few files tell enough
        if (_traced < 8 && !_seen.count(name))
        {
            ++_traced;
            damaged = Damaged(chain, name, error, &holders);
        }
        if (!damaged.empty())
            Add(IsAccessError(error) ? "file_unreadable" : "file_damaged", error, Join(damaged), name);
        else if (!error)
            Add("file_malformed", error, Join(holders), name);
        else if (holders.size() > 1 || error == ERROR_BASE_FILE_MISSING)
            Add("file_mismatch", error, Join(holders), name);           // each is fine, together they are not
        else
            Add(IsAccessError(error) ? "file_unreadable" : "file_damaged", error, Join(holders), name);
    }

private:
    static bool IsAccessError(unsigned error)
    {
        return error == EACCES || error == EPERM || error == EIO || error == ENOMEM || error == EMFILE || error == ENFILE;
    }

    // 0 or the error of reading the file from start to end
    static unsigned ReadAll(HANDLE file)
    {
        std::vector<char> buffer(0x10000);
        for (;;)
        {
            DWORD read = 0;
            if (!SFileReadFile(file, buffer.data(), DWORD(buffer.size()), &read, NULL))
            {
                unsigned error = GetLastError();
                return error == ERROR_HANDLE_EOF ? 0 : error;
            }
            if (!read)
                return 0;
        }
    }

    std::string Relative(std::string const& path) const
    {
        std::string name = !path.compare(0, _root.size(), _root) ? path.substr(_root.size()) : path;
        name.erase(0, std::min(name.find_first_not_of('/'), name.size()));
        return _prefix + name;
    }

    // The newest archives are the most likely ones, so they come first
    static std::string Join(std::vector<std::string> const& names)
    {
        std::string all;
        for (size_t i = names.size(); i > 0 && names.size() - i < 4; --i)
            all += (all.empty() ? "" : ",") + names[i - 1];
        return all;
    }

    // Every archive and file is told once, the key is what it is known by
    void Add(char const* kind, unsigned error, std::string const& archives, std::string const& name,
        std::string const& key = "")
    {
        if (!_seen.insert(!key.empty() ? key : name.empty() ? archives : name).second)
            return;

        std::string shown = name.substr(0, 200);
        for (char& c : shown)
            c = c == '\\' ? '/' : c < ' ' || c > '~' ? '?' : c;
        std::string line = "SOURCE_PROBLEM v1 kind=" + std::string(kind) + " error=" + std::to_string(error) +
            " archives=" + archives + " file=" + shown;
        if (_held)
            _lines.push_back(line);
        else
            printf("\n%s\n", line.c_str());                            // progress may be in the current line
    }

    std::string _root;
    std::string _prefix;
    std::set<std::string> _seen;
    std::vector<std::string> _lines;
    size_t _traced = 0;
    bool _held = false;
};

#endif
