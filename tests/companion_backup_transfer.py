"""Host check for moving a backup to another device; run by
companion_backup_check.py. Two installations with their own passwords, ports
and paths, the real helpers and the real Linux MariaDB 11.8.10. Not Android
device evidence."""
import fcntl
import hashlib
import os
import shutil
import time
from pathlib import Path

NEWEST = "2026_01_01_00_world.sql"
PLAYER_ROWS = """
INSERT INTO auth.account (id, username, v, s) VALUES
 (501, 'OWNER', 'VERIFIER1', 'SALT1'), (502, 'FRIEND', 'VERIFIER2', 'SALT2'),
 (601, 'RNDBOT0', '', ''), (602, 'RNDBOT1', '', ''), (603, 'RNDBOT2', '', '');
INSERT INTO auth.account_access (id, gmlevel, RealmID) VALUES (501, 3, -1);
CREATE TABLE characters.characters (guid INT PRIMARY KEY, account INT NOT NULL,
 name VARCHAR(12) NOT NULL) ENGINE=InnoDB;
INSERT INTO characters.characters VALUES (1, 501, 'Ownerone'),
 (2, 501, 'Ownertwo'), (3, 502, 'Friendly'), (4, 601, 'Botone'),
 (5, 602, 'Bottwo');
CREATE TABLE world.updates (name VARCHAR(200) PRIMARY KEY, state VARCHAR(10));
INSERT INTO world.updates VALUES ('%s', 'RELEASED'),
 ('1999_old_and_gone.sql', 'ARCHIVED');
CREATE TABLE playerbots.kept (id INT PRIMARY KEY) ENGINE=MyISAM;
INSERT INTO playerbots.kept VALUES (7);
""" % NEWEST


class Device:
    def __init__(self, root, tools, port):
        self.root = root
        self.tools = tools
        self.port = port
        self.incoming = root / "incoming"

    def creds(self):
        return self.tools.init.parse_credentials(
            self.root / "config/db-credentials")

    def sql(self, text, user=None, password=None, data=None):
        """Runs SQL on a database directory of this device."""
        init, tools = self.tools.init, self.tools
        creds = self.creds()
        config = self.root / "run/test.cnf"
        config.write_text((self.root / "config/mariadb.cnf").read_text().replace(
            f"datadir={self.root / 'dbdata'}",
            f"datadir={data or self.root / 'dbdata'}"))
        client = self.root / "run/test-client.cnf"
        init.write_client_cnf(client, self.root / "run/db.sock",
                              user or "root",
                              password or creds["DB_ROOT_PASSWORD"])
        ready = self.root / "run/test-ready.cnf"
        init.write_client_cnf(ready, self.root / "run/db.sock", "root",
                              creds["DB_ROOT_PASSWORD"])
        proc = init.start_server(tools.engine, config, self.root / "log/test.log")
        try:
            init.wait_server(tools.client, ready, self.root / "run/db.sock", proc)
            return init.query(tools.client, client, text, timeout=60)
        finally:
            init.stop_server(proc)
            for path in (config, client, ready):
                path.unlink()

    def adopt(self, port=None):
        r, tools = self.root, self.tools
        return tools.run([
            str(tools.db), "adopt-transfer", "--config-dir", str(r / "config"),
            "--runtime-dir", str(tools.runtime), "--run-dir", str(r / "run"),
            "--tmp-dir", str(r / "tmp"), "--log-dir", str(r / "log"),
            "--socket", str(r / "run/db.sock"), "--mariadbd", str(tools.engine),
            "--mariadb-cli", str(tools.client), "--incoming-dir",
            str(self.incoming), "--world-port", str(port or self.port)],
            timeout=150)

    def backup_tool(self, command, *extra):
        r = self.root
        return self.tools.run([
            str(self.tools.backup), command, "--config-dir", str(r / "config"),
            "--db-data-dir", str(r / "dbdata"), "--run-dir", str(r / "run"),
            "--log-dir", str(r / "log"), *extra], timeout=60)

    def install(self):
        return self.backup_tool("install-transfer", "--incoming-dir",
                                str(self.incoming))

    def receive(self, database):
        """What the app leaves after it has unpacked and checked the ZIP."""
        shutil.rmtree(self.incoming, ignore_errors=True)
        shutil.copytree(database, self.incoming / "db", symlinks=True)
        private(self.incoming)
        write(self.incoming / "source", "format=loa-transfer-source/v1\n")


class Tools:
    pass


def write(path, text):
    path.write_text(text, encoding="utf-8")
    path.chmod(0o600)


def private(root):
    for path in [root, *root.rglob("*")]:
        if not path.is_symlink():
            path.chmod(0o700 if path.is_dir() else 0o600)


def tree(root):
    out = {}
    for path in sorted(root.rglob("*")):
        rel = str(path.relative_to(root))
        out[rel] = "dir" if path.is_dir() else hashlib.sha256(
            path.read_bytes()).hexdigest()
    return out


def run(backup_check, init_module, root, backup, db, runtime, engine, client):
    check, emit = backup_check.check, backup_check.emit
    tools = Tools()
    tools.init, tools.backup, tools.db = init_module, backup, db
    tools.engine, tools.client = engine, client
    tools.run, tools.runtime = backup_check.run_capture, runtime
    (runtime / "sql/updates/world").mkdir(parents=True)
    (runtime / "modules").mkdir()
    write(runtime / "sql/updates/world" / NEWEST, "SELECT 1;\n")

    def refused(proc, code, what):
        check(proc.returncode == 1 and f"code={code}" in proc.stderr,
              f"TRANSFER_{what} expected={code} rc={proc.returncode} "
              f"out={proc.stdout[-200:]!r} err={proc.stderr[-300:]!r}")

    def accepted(proc, text, what):
        check(proc.returncode == 0 and text in proc.stdout,
              f"TRANSFER_{what} rc={proc.returncode} "
              f"out={proc.stdout[-200:]!r} err={proc.stderr[-300:]!r}")

    def device(name, auth_port, world_port):
        base = root / name
        base.mkdir()
        args = init_module.init_args(db, runtime, base, engine=engine,
                                     client=client)
        proc = tools.run(args + ["--auth-port", str(auth_port),
                                 "--world-port", str(world_port)], timeout=150)
        check(proc.returncode == 0, f"TRANSFER_INIT {proc.stderr[-300:]}")
        return Device(base, tools, world_port)

    old, new = device("old-phone", 3724, 8085), device("new-phone", 14724, 19085)
    done = old.sql(PLAYER_ROWS)
    check(done.returncode == 0, f"TRANSFER_ROWS {done.stderr[-300:]}")
    accepted(old.backup_tool("backup", "--backup-dir", str(root / "moved")),
             "COMPANION_BACKUP_OK", "BACKUP")
    source = root / "moved/db"
    theirs, ours = old.creds(), new.creds()
    write(new.root / "config/game-data-manifest.json", "game data of the new phone\n")
    done = new.sql("INSERT INTO auth.account (id, username, v, s) VALUES "
                   "(501, 'REPLACED', 'X', 'Y');")
    check(done.returncode == 0, "TRANSFER_NEW_ROWS")
    config, live = tree(new.root / "config"), tree(new.root / "dbdata")

    refused(new.adopt(), "TRANSFER_MISSING", "NOTHING_THERE")
    refused(new.install(), "TRANSFER_MISSING", "INSTALL_NOTHING")
    new.receive(source)
    (new.incoming / "source").unlink()
    refused(new.adopt(), "TRANSFER_MISSING", "HALF_UNPACKED")
    new.receive(source)
    refused(new.install(), "TRANSFER_MISSING", "INSTALL_UNPREPARED")

    def spoil(what, code, change=None, sql=None):
        new.receive(source)
        if sql:
            result = old.sql(sql, data=new.incoming / "db")
            check(result.returncode == 0, f"TRANSFER_{what} {result.stderr[-200:]}")
        if change:
            change(new.incoming / "db")
        write(new.incoming / "ready", "left from an earlier run\n")
        refused(new.adopt(), code, what)
        check(not (new.incoming / "ready").exists(), f"TRANSFER_{what}_READY")
        refused(new.install(), "TRANSFER_MISSING", what + "_INSTALL")

    def unfinished(data):
        (data / ".loa-world-import").mkdir(mode=0o700)
        write(data / ".loa-world-import/state",
              "format=loa-world-import/v1\nstate=in_progress\nsql_sha256=" +
              "a" * 64 + "\nsql_size=10\nprefix_len=0\nexpected_tables=1\n"
              "chunks=1\nchunk_0=0:10\n")

    spoil("LINK", "TRANSFER_UNSAFE_FILE",
          lambda data: (data / "world/link").symlink_to("/etc/passwd"))
    spoil("ISL", "TRANSFER_UNSAFE_FILE",
          lambda data: write(data / "world/x.isl", "/tmp/x.ibd"))
    spoil("TRIGGER", "TRANSFER_UNSAFE_FILE", sql="CREATE TRIGGER auth.t BEFORE "
          "INSERT ON auth.account FOR EACH ROW SET NEW.username='X';")
    spoil("ENGINE", "TRANSFER_ENGINE_VERSION",
          lambda data: write(data / "mariadb_upgrade_info", "12.0.1-MariaDB"))
    spoil("NOT_INIT", "TRANSFER_ENGINE_VERSION",
          lambda data: (data / ".loa-init-complete").unlink())
    spoil("UNFINISHED_WORLD", "TRANSFER_WORLD_UNFINISHED", unfinished)
    spoil("DAMAGED", "TRANSFER_DATABASE_UNUSABLE",
          lambda data: write(data / "ibdata1", "not a database"))
    for what, sql in {
            "EVENT": "CREATE EVENT world.e ON SCHEDULE EVERY 1 DAY DO SELECT 1",
            "PROCEDURE": "CREATE PROCEDURE world.p() SELECT 1",
            "PLUGIN": "INSERT INTO mysql.plugin VALUES ('x', 'x.so')",
            "VIEW": "CREATE SQL SECURITY DEFINER VIEW auth.v AS SELECT 1",
            "DATABASE": "CREATE DATABASE other",
            "NO_ACCOUNTS": "DROP TABLE auth.account"}.items():
        spoil(what, "TRANSFER_CONTENT_UNEXPECTED", sql=sql)
    spoil("NEWER", "TRANSFER_NEWER_VERSION", sql="INSERT INTO world.updates "
          "VALUES ('2027_01_01_00_world.sql', 'RELEASED')")
    check(tree(new.root / "config") == config and
          tree(new.root / "dbdata") == live, "TRANSFER_REFUSAL_CHANGED_LIVE")
    emit("transfer_refusals_leave_live_data=ok host_only=yes")

    # A foreign administrator of the engine must not come along.
    new.receive(source)
    done = old.sql("CREATE USER 'spy'@'%' IDENTIFIED BY 'spy';"
                   "GRANT ALL ON *.* TO 'spy'@'%' WITH GRANT OPTION;"
                   "CREATE ROLE spyrole; GRANT ALL ON auth.* TO 'root'@'localhost'",
                   data=new.incoming / "db")
    check(done.returncode == 0, f"TRANSFER_SPY {done.stderr[-200:]}")
    accepted(new.adopt(), "COMPANION_DB_TRANSFER_OK accounts=2 characters=3 "
             "bot_accounts=3", "ADOPT")
    first = (new.incoming / "ready").read_text()
    accepted(new.adopt(), "accounts=2 characters=3", "ADOPT_AGAIN")
    check((new.incoming / "ready").read_text() == first, "TRANSFER_READY_DIFFERS")
    check(tree(new.root / "config") == config and
          tree(new.root / "dbdata") == live, "TRANSFER_ADOPT_CHANGED_LIVE")

    # Prepared for another port or other passwords: not installed.
    accepted(new.adopt(port=19999), "COMPANION_DB_TRANSFER_OK", "OTHER_PORT")
    refused(new.install(), "TRANSFER_STALE", "PORT")
    accepted(new.adopt(), "COMPANION_DB_TRANSFER_OK", "ADOPT_PORT")
    ready = new.incoming / "ready"
    write(ready, ready.read_text().replace("credentials_sha256=", "credentials_sha256=0"))
    refused(new.install(), "TRANSFER_STALE", "PASSWORDS")
    write(ready, first)
    lease = new.root / "run/.mariadb.lease"
    with lease.open("r+b") as handle:
        fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        refused(new.install(), "RUNTIME_ACTIVE", "INSTALL_IN_USE")
        refused(new.adopt(), "DB_ALREADY_RUNNING", "ADOPT_IN_USE")
        fcntl.flock(handle.fileno(), fcntl.LOCK_UN)
    accepted(new.adopt(), "COMPANION_DB_TRANSFER_OK", "ADOPT_FREE")

    # Killed right after the exchange began, at each step.
    journal = new.root / "run/.restore-journal"
    names = {"staged_db": ".dbdata.restore.staged", "old_db": ".dbdata.restore.old",
             "staged_cfg": ".config.restore.staged", "old_cfg": ".config.restore.old"}
    at = {key: new.root / name for key, name in names.items()}
    for phase, moves in {
            "prepared": [], "db_old_moved": [("dbdata", "old_db")],
            "cfg_old_moved": [("dbdata", "old_db"), ("config", "old_cfg")],
            "db_new_installed": [("dbdata", "old_db"), ("config", "old_cfg"),
                                 ("staged_db", "dbdata")]}.items():
        at["staged_db"].mkdir(mode=0o700)
        at["staged_cfg"].mkdir(mode=0o700)
        for src, dst in moves:
            os.rename(at.get(src, new.root / src), at.get(dst, new.root / dst))
        write(journal, "format=loa-restore-journal/v1\n" + f"phase={phase}\n" +
              f"target_db={new.root / 'dbdata'}\ntarget_cfg={new.root / 'config'}\n" +
              "".join(f"{key}={path}\n" for key, path in at.items()))
        accepted(new.backup_tool("recover"), "state=rolled_back", "RECOVER_" + phase)
        check(tree(new.root / "config") == config and tree(new.root / "dbdata")
              == live and not journal.exists() and
              not any(path.exists() for path in at.values()),
              f"TRANSFER_RECOVER_{phase}")
    accepted(new.backup_tool("recover"), "state=none", "RECOVER_NOTHING")
    emit("transfer_prepare_stale_and_kill_points=ok host_only=yes")

    accepted(new.backup_tool("backup", "--backup-dir", str(root / "before")),
             "COMPANION_BACKUP_OK", "SAFETY_BACKUP")
    accepted(new.install(), "COMPANION_TRANSFER_OK", "INSTALL")
    check(tree(new.root / "config") == config, "TRANSFER_CONFIG_CHANGED")
    check(not new.incoming.exists() and not journal.exists() and
          not any(path.exists() for path in at.values()), "TRANSFER_LEFTOVERS")
    rows = new.sql("SELECT GROUP_CONCAT(username ORDER BY id) FROM auth.account;"
                   "SELECT v, s FROM auth.account WHERE id=501;"
                   "SELECT id, gmlevel FROM auth.account_access;"
                   "SELECT GROUP_CONCAT(name ORDER BY guid) FROM characters.characters;"
                   "SELECT id FROM playerbots.kept;"
                   "SELECT port, address FROM auth.realmlist WHERE id=1;"
                   "SELECT COUNT(*) > 0 FROM auth.vw_rbac;",
                   user=ours["DB_USER"], password=ours["DB_PASSWORD"])
    check(rows.returncode == 0 and rows.stdout.splitlines() == [
        "OWNER,FRIEND,RNDBOT0,RNDBOT1,RNDBOT2", "VERIFIER1\tSALT1", "501\t3",
        "Ownerone,Ownertwo,Friendly,Botone,Bottwo", "7", "19085\t127.0.0.1", "1"],
        f"TRANSFER_ROWS_DIFFER {rows.stdout!r} {rows.stderr[-200:]!r}")
    for user, password in ((theirs["DB_USER"], theirs["DB_PASSWORD"]),
                           ("root", theirs["DB_ROOT_PASSWORD"]), ("spy", "spy")):
        check(new.sql("SELECT 1;", user=user, password=password).returncode != 0,
              "TRANSFER_FOREIGN_LOGIN")
    grants = [new_device.sql(
        f"SHOW GRANTS FOR '{creds['DB_USER']}'@'localhost';"
        "SHOW GRANTS FOR 'root'@'localhost';").stdout.replace(
        creds["DB_USER"], "USER") for new_device, creds in ((old, theirs), (new, ours))]
    grants = [[line.split(" IDENTIFIED")[0] for line in text.splitlines()]
              for text in grants]
    check(grants[0] == grants[1] and len(grants[0]) >= 6, f"TRANSFER_GRANTS {grants}")
    denied = new.sql("CREATE DATABASE no;", user=ours["DB_USER"],
                     password=ours["DB_PASSWORD"])
    check(denied.returncode != 0, "TRANSFER_OVERPRIVILEGED")
    for path in list((new.root / "log").iterdir()) + list((new.root / "config").iterdir()):
        if path.name == "test.log":
            continue  # the refused logins above
        text = path.read_text(errors="replace")
        check(not any(value in text for value in theirs.values()),
              f"TRANSFER_FOREIGN_SECRET {path.name}")
        if path.parent.name == "log":
            check(ours["DB_PASSWORD"] not in text and
                  ours["DB_ROOT_PASSWORD"] not in text, "TRANSFER_OWN_SECRET")

    # The way back is an ordinary restore of the backup made before.
    accepted(new.backup_tool("restore", "--backup-dir", str(root / "before")),
             "COMPANION_RESTORE_OK", "WAY_BACK")
    back = new.sql("SELECT GROUP_CONCAT(username) FROM auth.account;")
    check(back.stdout.strip() == "REPLACED" and
          tree(new.root / "config") == config, "TRANSFER_WAY_BACK")
    emit("transfer_accounts_characters_passwords_and_way_back=ok host_only=yes")
