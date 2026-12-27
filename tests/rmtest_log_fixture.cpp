#include "rmtest_log.hpp"
#include <cassert>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <iostream>
#include <map>
#include <sstream>
#include <string>
#include <sys/stat.h>
#include <unistd.h>

using namespace rm;

static void write_all(const std::string& path, const std::string& data)
{
    int fd = ::open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    assert(fd >= 0);
    size_t done = 0;
    while (done < data.size()) {
        ssize_t n = ::write(fd, data.data() + done, data.size() - done);
        assert(n > 0);
        done += static_cast<size_t>(n);
    }
    ::close(fd);
}

int main()
{
    char tmpl[] = "/tmp/rmtest-log-check.XXXXXX";
    char* dir_raw = ::mkdtemp(tmpl);
    assert(dir_raw != nullptr);
    std::string dir(dir_raw);
    std::string server = dir + "/Server.log";
    std::string console = dir + "/worldserver.out";
    const std::string needle = "logged in - Active spec tab:";

    write_all(server, "old run\n" + needle + "\n");
    write_all(console, "old run\n" + needle + "\n");
    assert(file_contains_from(server, needle, 0));
    LogWindow sw, cw;
    std::string err;
    assert(prepare_log_window(server, sw, err));
    assert(prepare_log_window(console, cw, err));
    assert(file_size_or_zero(server) == 0);
    assert(file_size_or_zero(console) == 0);
    assert(!scan_log_window(sw, needle));
    assert(!scan_log_window(cw, needle));

    write_all(console, "console only\n" + needle + "\n");
    assert(!scan_log_window(sw, needle));
    assert(scan_log_window(cw, needle));

    write_all(server, "old prefix " + needle + "\n");
    sw.offset = file_size_or_zero(server);
    write_all(console, "fresh run\n");
    assert(!scan_log_window(sw, needle));
    write_all(server, "old prefix " + needle + "\nnew run\n" + needle + "\n");
    assert(scan_log_window(sw, needle));

    write_all(server, std::string(4096, 'a'));
    sw.offset = file_size_or_zero(server);
    ::unlink(server.c_str());
    write_all(server, "new inode " + needle + "\n");
    assert(scan_log_window(sw, needle));

    write_all(server, std::string(4096, 'b'));
    sw.offset = 4096;
    int fd = ::open(server.c_str(), O_WRONLY | O_TRUNC | O_CLOEXEC);
    assert(fd >= 0);
    const std::string rotated = "truncated " + needle + "\n";
    assert(::write(fd, rotated.data(), rotated.size()) == static_cast<ssize_t>(rotated.size()));
    ::close(fd);
    assert(scan_log_window(sw, needle));

    auto t0 = std::chrono::steady_clock::now();
    assert(wait_file_contains(server, needle, 0, 0));
    std::string missing = dir + "/missing";
    assert(!wait_file_contains(missing, needle, 0, 0));
    auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - t0).count();
    assert(elapsed < 500);

    PlayerbotDiag d;
    d.bot_log = true;
    d.bot_db = false;
    d.enabled_yes = true;
    d.module_disabled = false;
    d.creating_accounts = true;
    d.account_created = false;
    d.creating_characters = true;
    d.character_failed = true;
    d.no_unused_names = false;
    d.account_create_failed = true;
    d.not_enough_accounts = false;
    d.new_bots_advisory = true;
    d.login_logged = true;
    d.server_log_nonempty = true;
    d.world_out_nonempty = false;
    d.world_initialized = true;
    d.playerbots_log = true;
    d.loading_config = true;
    d.initializing_ai = true;
    d.rnd_accounts = 7;
    d.add_events = -1;
    d.char_count = 3;
    std::string line = format_playerbot_diag(d);
    assert(!line.empty() && line.back() == '\n');
    std::istringstream in(line);
    std::string tag, label;
    assert(in >> tag >> label);
    assert(tag == "RM_DETAIL" && label == "playerbots");
    std::map<std::string, std::string> fields;
    std::string tok;
    while (in >> tok) {
        size_t eq = tok.find('=');
        assert(eq != std::string::npos);
        fields[tok.substr(0, eq)] = tok.substr(eq + 1);
    }
    assert(fields.size() == 22);
    assert(fields["bot_log"] == "1");
    assert(fields["bot_db"] == "0");
    assert(fields["enabled_yes"] == "1");
    assert(fields["module_disabled"] == "0");
    assert(fields["character_failed"] == "1");
    assert(fields["account_create_failed"] == "1");
    assert(fields["new_bots_advisory"] == "1");
    assert(fields["login_logged"] == "1");
    assert(fields["server_log_nonempty"] == "1");
    assert(fields["world_out_nonempty"] == "0");
    assert(fields["rnd_accounts"] == "7");
    assert(fields["add_events"] == "-1");
    assert(fields["char_count"] == "3");

    std::string link = dir + "/link.log";
    assert(::symlink(server.c_str(), link.c_str()) == 0);
    LogWindow lw;
    std::string link_err;
    assert(!prepare_log_window(link, lw, link_err));

    ::unlink(server.c_str());
    ::unlink(console.c_str());
    ::unlink(link.c_str());
    ::rmdir(dir.c_str());
    std::cout << "RMTEST_LOG_FIXTURE_PASS\n";
    return 0;
}
