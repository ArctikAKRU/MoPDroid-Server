/*
* This file is part of the Legends of Azeroth Pandaria Project. See THANKS file for Copyright information
*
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

#include "DBUpdater.h"
#include "BuiltInConfig.h"
#include "Config.h"
#include "DatabaseEnv.h"
#include "DatabaseLoader.h"
#include "GitRevision.h"
#include "Log.h"
#include "QueryResult.h"
#include "StartProcess.h"
#include "UpdateFetcher.h"
#include <boost/filesystem/directory.hpp>
#include <boost/filesystem/fstream.hpp>
#include <boost/filesystem/operations.hpp>
#include <boost/system/error_code.hpp>
#include <algorithm>
#include <cstring>
#include <ctime>
#include <fstream>
#include <iostream>
#include <vector>

#if !defined(_WIN32)
#include <cerrno>
#include <dirent.h>
#include <fcntl.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

namespace
{
#if !defined(_WIN32)
    class ScopedFd
    {
    public:
        explicit ScopedFd(int fd = -1) : _fd(fd) {}
        ~ScopedFd() { Reset(); }

        ScopedFd(ScopedFd const&) = delete;
        ScopedFd& operator=(ScopedFd const&) = delete;

        int Get() const { return _fd; }

        void Reset(int fd = -1)
        {
            if (_fd >= 0)
                ::close(_fd);
            _fd = fd;
        }

    private:
        int _fd;
    };

    bool TryLockExclusive(int fd)
    {
        int rc;
        do
            rc = ::flock(fd, LOCK_EX | LOCK_NB);
        while (rc == -1 && errno == EINTR);
        return rc == 0;
    }

    constexpr char const* s_updateTempPrefix = "tc-db-update-";
    constexpr char const* s_updateTempRegistryLock = ".tc-db-update-registry.lock";
    constexpr char const* s_updateTempOwnerLock = ".lock";
    constexpr std::time_t s_legacyUpdateTempAge = 300;

    ScopedFd OpenUpdateTempRegistryLock(boost::filesystem::path const& tempRoot)
    {
        boost::filesystem::path const lockPath = tempRoot / s_updateTempRegistryLock;
        int const fd = ::open(lockPath.c_str(), O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
        if (fd < 0)
            return ScopedFd();
        if (!TryLockExclusive(fd))
        {
            ::close(fd);
            return ScopedFd();
        }
        return ScopedFd(fd);
    }

    void CleanupStaleUpdateTempDirectories(boost::filesystem::path const& tempRoot)
    {
        DIR* dir = ::opendir(tempRoot.c_str());
        if (!dir)
            return;

        uid_t const ownUid = ::geteuid();
        std::time_t const now = std::time(nullptr);
        while (dirent* entry = ::readdir(dir))
        {
            if (std::strncmp(entry->d_name, s_updateTempPrefix, std::strlen(s_updateTempPrefix)) != 0)
                continue;

            boost::filesystem::path const candidate = tempRoot / entry->d_name;
            struct stat st;
            if (::lstat(candidate.c_str(), &st) != 0 || !S_ISDIR(st.st_mode) || st.st_uid != ownUid)
                continue;

            boost::filesystem::path const ownerLock = candidate / s_updateTempOwnerLock;
            int const fd = ::open(ownerLock.c_str(), O_RDWR | O_CLOEXEC | O_NOFOLLOW);
            if (fd < 0)
            {
                if (errno == ENOENT && st.st_mtime + s_legacyUpdateTempAge < now)
                {
                    boost::system::error_code ec;
                    boost::filesystem::remove_all(candidate, ec);
                }
                continue;
            }

            ScopedFd lockFd(fd);
            if (!TryLockExclusive(lockFd.Get()))
                continue;

            boost::system::error_code ec;
            boost::filesystem::remove_all(candidate, ec);
        }
        ::closedir(dir);
    }

    int LockUpdateTempDirectory(boost::filesystem::path const& tempDirectory)
    {
        boost::filesystem::path const lockPath = tempDirectory / s_updateTempOwnerLock;
        int const fd = ::open(lockPath.c_str(), O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
        if (fd < 0)
            return -1;
        if (!TryLockExclusive(fd))
        {
            ::close(fd);
            return -1;
        }
        return fd;
    }
#endif

    struct TemporaryDirectoryRemover
    {
        TemporaryDirectoryRemover() = default;
        ~TemporaryDirectoryRemover() { Clear(); }

        TemporaryDirectoryRemover(TemporaryDirectoryRemover const&) = delete;
        TemporaryDirectoryRemover& operator=(TemporaryDirectoryRemover const&) = delete;

        void Reset(boost::filesystem::path const& path)
        {
            Clear();
            _path = path;
        }

        void SetLockFd(int fd)
        {
#if !defined(_WIN32)
            if (_lockFd >= 0)
                ::close(_lockFd);
#endif
            _lockFd = fd;
        }

        void Clear()
        {
            if (!_path.empty())
            {
                boost::system::error_code ec;
                boost::filesystem::remove_all(_path, ec);
            }
#if !defined(_WIN32)
            if (_lockFd >= 0)
            {
                ::close(_lockFd);
                _lockFd = -1;
            }
#else
            _lockFd = -1;
#endif
            _path.clear();
        }

        boost::filesystem::path _path;
        int _lockFd = -1;
    };
}

std::string DBUpdaterUtil::GetCorrectedMySQLExecutable()
{
    if (!corrected_path().empty())
        return corrected_path();
    else
        return BuiltInConfig::GetMySQLExecutable();
}

bool DBUpdaterUtil::CheckExecutable()
{
    auto is_executable_file = [](boost::filesystem::path const& p) -> bool
    {
        boost::system::error_code ec;
        boost::filesystem::file_status st = boost::filesystem::status(p, ec);
        if (ec || !boost::filesystem::is_regular_file(st))
            return false;
#if !defined(_WIN32)
        boost::filesystem::perms const perm = st.permissions();
        if ((perm & (boost::filesystem::owner_exe | boost::filesystem::group_exe | boost::filesystem::others_exe)) == boost::filesystem::no_perms)
            return false;
#endif
        return true;
    };

    std::string const configured = GetCorrectedMySQLExecutable();
    boost::filesystem::path exe(configured);
    if (!is_executable_file(exe))
    {
        std::string const clients[] = { "mysql", "mariadb" };
        for (std::string const& client : clients)
        {
            exe = Trinity::SearchExecutableInPath(client);
            if (!exe.empty() && is_executable_file(exe))
                break;
        }
        if (!exe.empty() && is_executable_file(exe))
        {
            // Correct the path to the client binary (mysql or mariadb) discovered in PATH
            TC_LOG_INFO("sql.updates", "Using MySQL client '%s' found in PATH for configured '%s'.",
                absolute(exe).generic_string().c_str(), configured.c_str());
            corrected_path() = absolute(exe).generic_string();
            return true;
        }

        TC_LOG_FATAL("sql.updates", "Didn't find any executable MySQL binary at \'%s\' or in path, correct the path in the *.conf (\"MySQLExecutable\").",
            configured.c_str());

        return false;
    }
    return true;
}

std::string& DBUpdaterUtil::corrected_path()
{
    static std::string path;
    return path;
}

// Auth Database
template<>
std::string DBUpdater<LoginDatabaseConnection>::GetConfigEntry()
{
    return "Updates.Auth";
}

template<>
std::string DBUpdater<LoginDatabaseConnection>::GetTableName()
{
    return "Auth";
}

template<>
std::string DBUpdater<LoginDatabaseConnection>::GetBaseFile()
{
    return BuiltInConfig::GetSourceDirectory() +
        "/sql/base/auth.sql";
}

template<>
bool DBUpdater<LoginDatabaseConnection>::IsEnabled(uint32 const updateMask)
{
    // This way silences warnings under msvc
    return (updateMask & DatabaseLoader::DATABASE_LOGIN) ? true : false;
}

// World Database
template<>
std::string DBUpdater<WorldDatabaseConnection>::GetConfigEntry()
{
    return "Updates.World";
}

template<>
std::string DBUpdater<WorldDatabaseConnection>::GetTableName()
{
    return "World";
}

template<>
std::string DBUpdater<WorldDatabaseConnection>::GetBaseFile()
{
    return GitRevision::GetFullDatabase();
}

template<>
bool DBUpdater<WorldDatabaseConnection>::IsEnabled(uint32 const updateMask)
{
    // This way silences warnings under msvc
    return (updateMask & DatabaseLoader::DATABASE_WORLD) ? true : false;
}

template<>
BaseLocation DBUpdater<WorldDatabaseConnection>::GetBaseLocationType()
{
    return LOCATION_DOWNLOAD;
}

// Character Database
template<>
std::string DBUpdater<CharacterDatabaseConnection>::GetConfigEntry()
{
    return "Updates.Character";
}

template<>
std::string DBUpdater<CharacterDatabaseConnection>::GetTableName()
{
    return "Character";
}

template<>
std::string DBUpdater<CharacterDatabaseConnection>::GetBaseFile()
{
    return BuiltInConfig::GetSourceDirectory() +
        "/sql/base/characters.sql";
}

template<>
bool DBUpdater<CharacterDatabaseConnection>::IsEnabled(uint32 const updateMask)
{
    // This way silences warnings under msvc
    return (updateMask & DatabaseLoader::DATABASE_CHARACTER) ? true : false;
}

// Playerbots Database
template<>
std::string DBUpdater<PlayerbotsDatabaseConnection>::GetConfigEntry()
{
    return "Updates.Playerbots";
}

template<>
std::string DBUpdater<PlayerbotsDatabaseConnection>::GetTableName()
{
    return "Playerbots";
}

// The module's sql tree, as in AzerothCore: `$` in its updates_include paths is the module directory
template<>
std::string DBUpdater<PlayerbotsDatabaseConnection>::GetSourceDirectory()
{
    return BuiltInConfig::GetSourceDirectory() +
        "/modules/mod_playerbots";
}

// One file per table, all applied, as in AzerothCore
template<>
std::string DBUpdater<PlayerbotsDatabaseConnection>::GetBaseFile()
{
    return DBUpdater<PlayerbotsDatabaseConnection>::GetSourceDirectory() +
        "/data/sql/playerbots/base";
}

template<>
bool DBUpdater<PlayerbotsDatabaseConnection>::IsEnabled(uint32 const updateMask)
{
    // This way silences warnings under msvc
    return (updateMask & DatabaseLoader::DATABASE_PLAYERBOTS) ? true : false;
}

// All
template<class T>
std::string DBUpdater<T>::GetSourceDirectory()
{
    return BuiltInConfig::GetSourceDirectory();
}

template<class T>
BaseLocation DBUpdater<T>::GetBaseLocationType()
{
    return LOCATION_REPOSITORY;
}

template<class T>
bool DBUpdater<T>::Create(DatabaseWorkerPool<T>& pool)
{
    // Fail before asking for confirmation if the mysql client is unavailable
    if (!DBUpdaterUtil::CheckExecutable())
        return false;

    TC_LOG_INFO("sql.updates", "Database \"%s\" does not exist, do you want to create it? [yes (default) / no]: ",
        pool.GetConnectionInfo()->database.c_str());

    std::string answer;
    std::getline(std::cin, answer);
    if (!answer.empty() && !(answer.substr(0, 1) == "y"))
        return false;

    TC_LOG_INFO("sql.updates", "Creating database \"%s\"...", pool.GetConnectionInfo()->database.c_str());

    // Path of temp file
    static Path const temp("create_table.sql");

    // Create temporary query to use external MySQL CLi
    std::ofstream file(temp.generic_string());
    if (!file.is_open())
    {
        TC_LOG_FATAL("sql.updates", "Failed to create temporary query file \"%s\"!", temp.generic_string().c_str());
        return false;
    }

    file << "CREATE DATABASE `" << pool.GetConnectionInfo()->database << "` DEFAULT CHARACTER SET utf8 COLLATE utf8_general_ci;\n\n";

    file.close();

    try
    {
        DBUpdater<T>::ApplyFile(pool, pool.GetConnectionInfo()->host, pool.GetConnectionInfo()->user, pool.GetConnectionInfo()->password,
            pool.GetConnectionInfo()->port_or_socket, "", pool.GetConnectionInfo()->ssl, temp, false);
    }
    catch (UpdateException&)
    {
        TC_LOG_FATAL("sql.updates", "Failed to create database %s! Does the user (named in *.conf) have `CREATE`, `ALTER`, `DROP`, `INSERT` and `DELETE` privileges on the MySQL server?", pool.GetConnectionInfo()->database.c_str());
        boost::filesystem::remove(temp);
        return false;
    }

    TC_LOG_INFO("sql.updates", "Done.");
    boost::filesystem::remove(temp);
    return true;
}

template<class T>
bool DBUpdater<T>::Update(DatabaseWorkerPool<T>& pool)
{
    if (!DBUpdaterUtil::CheckExecutable())
        return false;

    TC_LOG_INFO("sql.updates", "Updating %s database...", DBUpdater<T>::GetTableName().c_str());

    Path const sourceDirectory(DBUpdater<T>::GetSourceDirectory());

    if (!is_directory(sourceDirectory))
    {
        TC_LOG_ERROR("sql.updates", "DBUpdater: The given source directory %s does not exist, change the path to the directory where your sql directory exists (for example c:\\source\\trinitycore). Shutting down.", sourceDirectory.generic_string().c_str());
        return false;
    }

    UpdateFetcher updateFetcher(sourceDirectory, [&](std::string const& query) { DBUpdater<T>::Apply(pool, query); },
        [&](Path const& file) { DBUpdater<T>::ApplyFile(pool, file); },
            [&](std::string const& query) -> QueryResult { return DBUpdater<T>::Retrieve(pool, query); });

    UpdateResult result;
    try
    {
        result = updateFetcher.Update(
            sConfigMgr->GetBoolDefault("Updates.Redundancy", true),
            sConfigMgr->GetBoolDefault("Updates.AllowRehash", true),
            sConfigMgr->GetBoolDefault("Updates.ArchivedRedundancy", false),
            sConfigMgr->GetIntDefault("Updates.CleanDeadRefMaxCount", 3));
    }
    catch (UpdateException&)
    {
        return false;
    }

    std::string const info = Trinity::StringFormat("Containing " SZFMTD " new and " SZFMTD " archived updates.",
        result.recent, result.archived);

    if (!result.updated)
        TC_LOG_INFO("sql.updates", ">> %s database is up-to-date! %s", DBUpdater<T>::GetTableName().c_str(), info.c_str());
    else
        TC_LOG_INFO("sql.updates", ">> Applied " SZFMTD " %s. %s", result.updated, result.updated == 1 ? "query" : "queries", info.c_str());

    return true;
}

template<class T>
bool DBUpdater<T>::Populate(DatabaseWorkerPool<T>& pool)
{
    {
        QueryResult const result = Retrieve(pool, "SHOW TABLES");
        if (result && (result->GetRowCount() > 0))
            return true;
    }

    if (!DBUpdaterUtil::CheckExecutable())
        return false;

    TC_LOG_INFO("sql.updates", "Database %s is empty, auto populating it...", DBUpdater<T>::GetTableName().c_str());

    std::string const p = DBUpdater<T>::GetBaseFile();
    if (p.empty())
    {
        TC_LOG_INFO("sql.updates", ">> No base file provided, skipped!");
        return true;
    }

    Path const base(p);
    if (!exists(base))
    {
        switch (DBUpdater<T>::GetBaseLocationType())
        {
            case LOCATION_REPOSITORY:
            {
                TC_LOG_ERROR("sql.updates", ">> Base file \"%s\" is missing. Try fixing it by cloning the source again.",
                    base.generic_string().c_str());

                break;
            }
            case LOCATION_DOWNLOAD:
            {
                std::string const filename = base.filename().generic_string();
                std::string const workdir = boost::filesystem::current_path().generic_string();
                TC_LOG_ERROR("sql.updates", ">> File \"%s\" is missing, download it from \"https://github.com/Legends-of-Azeroth/Legends-of-Azeroth-Pandaria-5.4.8/releases\"" \
                    " uncompress it and place the file \"%s\" in the directory \"%s\".", filename.c_str(), filename.c_str(), workdir.c_str());
                break;
            }
        }
        return false;
    }

    // A base directory has its *.sql files applied in filename order (AzerothCore's PopulateDatabase)
    std::vector<Path> files;
    if (is_directory(base))
    {
        for (boost::filesystem::directory_iterator itr(base), end; itr != end; ++itr)
            if (is_regular_file(itr->path()) && itr->path().extension() == ".sql")
                files.push_back(itr->path());

        if (files.empty())
        {
            TC_LOG_ERROR("sql.updates", ">> Base directory \"%s\" holds no *.sql files.", base.generic_string().c_str());
            return false;
        }

        std::sort(files.begin(), files.end());
    }
    else
        files.push_back(base);

    // Update database
    for (Path const& file : files)
    {
        TC_LOG_INFO("sql.updates", ">> Applying \'%s\'...", file.generic_string().c_str());
        try
        {
            ApplyFile(pool, file, false);
        }
        catch (UpdateException&)
        {
            return false;
        }
    }

    TC_LOG_INFO("sql.updates", ">> Done!");
    return true;
}

template<class T>
QueryResult DBUpdater<T>::Retrieve(DatabaseWorkerPool<T>& pool, std::string const& query)
{
    return pool.Query(query.c_str());
}

template<class T>
void DBUpdater<T>::Apply(DatabaseWorkerPool<T>& pool, std::string const& query)
{
    pool.DirectExecute(query.c_str());
}

template<class T>
void DBUpdater<T>::ApplyFile(DatabaseWorkerPool<T>& pool, Path const& path, bool wrapInTransaction)
{
    DBUpdater<T>::ApplyFile(pool, pool.GetConnectionInfo()->host, pool.GetConnectionInfo()->user, pool.GetConnectionInfo()->password,
        pool.GetConnectionInfo()->port_or_socket, pool.GetConnectionInfo()->database, pool.GetConnectionInfo()->ssl, path,
        wrapInTransaction);
}

template<class T>
void DBUpdater<T>::ApplyFile(DatabaseWorkerPool<T>& pool, std::string const& host, std::string const& user,
    std::string const& password, std::string const& port_or_socket, std::string const& database, std::string const& ssl,
    Path const& path, bool wrapInTransaction)
{
    std::vector<std::string> args;
    args.reserve(9);

    // CLI Client connection info
#ifdef _WIN32
    args.emplace_back("-h" + host);
#else
    // libmysql treats "." as a local socket marker; the CLI expects localhost
    // while the socket path is supplied separately below.
    args.emplace_back("-h" + (host == "." ? std::string("localhost") : host));
#endif
    args.emplace_back("-u" + user);

    if (!password.empty())
        args.emplace_back("-p" + password);

    // Check if we want to connect through ip or socket (Unix only)
#ifdef _WIN32

    if (host == ".")
        args.emplace_back("--protocol=PIPE");
    else
        args.emplace_back("-P" + port_or_socket);

#else

    if (!std::isdigit(port_or_socket[0]))
    {
        // We can't check if host == "." here, because it is named localhost if socket option is enabled
        args.emplace_back("-P0");
        args.emplace_back("--protocol=SOCKET");
        args.emplace_back("-S" + port_or_socket);
    }
    else
        // generic case
        args.emplace_back("-P" + port_or_socket);

#endif

    // Set the default charset to utf8
    args.emplace_back("--default-character-set=utf8mb4");

    // Set max allowed packet to 1 GB
    args.emplace_back("--max-allowed-packet=1GB");

#if !defined(MARIADB_VERSION_ID) && MYSQL_VERSION_ID >= 80000

    if (ssl == "ssl")
        args.emplace_back("--ssl-mode=REQUIRED");

#else

    if (ssl == "ssl")
        args.emplace_back("--ssl");

#endif

    // Feed SQL files through stdin so client errors propagate as non-zero exits.
    // Using SOURCE inside -e can report success even when a statement fails.
    // Base dumps and database creation stream their original file directly;
    // update files get a private transaction-wrapped copy so DML failures roll back.
    Path inputPath = path;
    TemporaryDirectoryRemover tempDirectoryRemover;

    if (wrapInTransaction)
    {
        boost::system::error_code ec;
        Path const tempRoot = boost::filesystem::temp_directory_path(ec);
        if (ec)
        {
            TC_LOG_FATAL("sql.updates", "Failed to locate temporary directory for applying \'%s\': %s",
                path.generic_string().c_str(), ec.message().c_str());
            throw UpdateException("update failed");
        }

#if !defined(_WIN32)
        ScopedFd registryLock = OpenUpdateTempRegistryLock(tempRoot);
        if (registryLock.Get() < 0)
        {
            TC_LOG_FATAL("sql.updates", "Failed to lock temporary directory registry for applying \'%s\'",
                path.generic_string().c_str());
            throw UpdateException("update failed");
        }
        CleanupStaleUpdateTempDirectories(tempRoot);
#endif

        Path const tempDirectory = tempRoot / boost::filesystem::unique_path("tc-db-update-%%%%-%%%%-%%%%-%%%%", ec);
        if (ec)
        {
            TC_LOG_FATAL("sql.updates", "Failed to create temporary directory name for applying \'%s\': %s",
                path.generic_string().c_str(), ec.message().c_str());
            throw UpdateException("update failed");
        }

        bool const created = boost::filesystem::create_directory(tempDirectory, ec);
        if (ec || !created)
        {
            TC_LOG_FATAL("sql.updates", "Failed to create temporary directory for applying \'%s\': %s",
                path.generic_string().c_str(), ec ? ec.message().c_str() : "path already exists");
            throw UpdateException("update failed");
        }

        tempDirectoryRemover.Reset(tempDirectory);

#if !defined(_WIN32)
        boost::filesystem::permissions(tempDirectory, boost::filesystem::owner_all, ec);
        if (ec)
        {
            TC_LOG_FATAL("sql.updates", "Failed to restrict temporary directory for applying \'%s\': %s",
                path.generic_string().c_str(), ec.message().c_str());
            throw UpdateException("update failed");
        }

        int const tempLockFd = LockUpdateTempDirectory(tempDirectory);
        if (tempLockFd < 0)
        {
            TC_LOG_FATAL("sql.updates", "Failed to lock temporary directory for applying \'%s\'",
                path.generic_string().c_str());
            throw UpdateException("update failed");
        }
        tempDirectoryRemover.SetLockFd(tempLockFd);
        registryLock.Reset();
#endif

        Path const tempFile = tempDirectory / "update.sql";
        inputPath = tempFile;

        boost::filesystem::ifstream in(path, std::ios::binary);
        if (!in.is_open())
        {
            TC_LOG_FATAL("sql.updates", "Failed to open the sql file \'%s\' for applying!",
                path.generic_string().c_str());
            throw UpdateException("update failed");
        }

        boost::filesystem::ofstream out(tempFile, std::ios::binary | std::ios::trunc);
        if (!out.is_open())
        {
            TC_LOG_FATAL("sql.updates", "Failed to open temporary sql file \'%s\' for writing!",
                tempFile.generic_string().c_str());
            throw UpdateException("update failed");
        }

        out << "BEGIN;\n";

        char buffer[64 * 1024];
        in.read(buffer, sizeof(buffer));
        std::streamsize charsRead = in.gcount();
        std::streamsize offset = 0;
        if (charsRead >= 3 &&
            static_cast<unsigned char>(buffer[0]) == 0xEF &&
            static_cast<unsigned char>(buffer[1]) == 0xBB &&
            static_cast<unsigned char>(buffer[2]) == 0xBF)
            offset = 3;

        if (charsRead > offset)
            out.write(buffer + offset, charsRead - offset);

        while (!in.eof() && in)
        {
            in.read(buffer, sizeof(buffer));
            charsRead = in.gcount();
            if (charsRead > 0)
                out.write(buffer, charsRead);
        }

        out << "\nDELIMITER ;\nCOMMIT;\n";
        out.flush();

        if (in.bad() || !out)
        {
            TC_LOG_FATAL("sql.updates", "Failed to prepare temporary sql file \'%s\' for applying \'%s\'!",
                tempFile.generic_string().c_str(), path.generic_string().c_str());
            throw UpdateException("update failed");
        }
    }

    // Database
    if (!database.empty())
        args.emplace_back(database);

    // Invokes a mysql process which doesn't leak credentials to logs
    int const ret = Trinity::StartProcess(DBUpdaterUtil::GetCorrectedMySQLExecutable(), args,
                                 "sql.updates", inputPath.string(), true);

    if (ret != EXIT_SUCCESS)
    {
        TC_LOG_FATAL("sql.updates", "Applying of file \'%s\' to database \'%s\' failed!" \
            " If you are a user, please pull the latest revision from the repository. "
            "Also make sure you have not applied any of the databases with your sql client. "
            "You cannot use auto-update system and import sql files from TrinityCore repository with your sql client. "
            "If you are a developer, please fix your sql query.",
            path.generic_string().c_str(), pool.GetConnectionInfo()->database.c_str());

        throw UpdateException("update failed");
    }
}

template class TC_DATABASE_API DBUpdater<LoginDatabaseConnection>;
template class TC_DATABASE_API DBUpdater<WorldDatabaseConnection>;
template class TC_DATABASE_API DBUpdater<CharacterDatabaseConnection>;
#ifdef PLAYERBOTS
template class TC_DATABASE_API DBUpdater<PlayerbotsDatabaseConnection>;
#endif
