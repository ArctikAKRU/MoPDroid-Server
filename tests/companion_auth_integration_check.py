#!/usr/bin/env python3
"""Host-side manual authentication and account-isolation checks.

Runs the native companion database helper's private MariaDB stack together
with the Linux authserver and the rmtest SRP6 login fixture. Exercises the
real socket-based database path, absence of default accounts or credentials,
explicit account creation and isolation, duplicate refusal, password changes,
deletion and explicit recovery across restarts. This is host-side functional
evidence, not Android device execution evidence.
"""
import argparse
import importlib.util
import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
INIT_CHECK = REPO / "tests/companion_db_init_check.py"
AUTHSERVER = Path("/work/build/linux-x64/src/server/authserver/authserver")
RMTEST_DIR = REPO / "contrib/android/rmtest"

PROBE_SOURCE = r'''
#include "rmtest_auth.hpp"

int main(int argc, char** argv)
{
    if (argc != 5)
        return 2;
    rm::AuthAttempt a = rm::auth_attempt(std::atoi(argv[1]), argv[2], argv[3],
                                         std::atoi(argv[4]));
    std::cout << "connected=" << (a.connected ? 1 : 0)
              << " challenge_ok=" << (a.challenge_ok ? 1 : 0)
              << " proof_ok=" << (a.proof_ok ? 1 : 0)
              << " result=" << int(a.result) << "\n";
    return 0;
}
'''


class CheckFailure(Exception):
    pass


def check(condition, message):
    if not condition:
        raise CheckFailure(message)


def emit(text):
    print(text, flush=True)


def load_module(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def compile_probe(output):
    compiler = shutil.which("g++") or shutil.which("c++")
    check(compiler is not None, "NO_CXX_COMPILER")
    source = output.with_suffix(".cpp")
    source.write_text(PROBE_SOURCE, encoding="utf-8")
    proc = subprocess.run([
        compiler, "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror",
        "-I", str(RMTEST_DIR), "-o", str(output), str(source), "-lz",
    ], capture_output=True, text=True, timeout=120)
    check(proc.returncode == 0,
          f"PROBE_COMPILE_FAILED {proc.stderr[-700:]}")


def free_loopback_port():
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]
    finally:
        sock.close()


def set_conf_value(text, key, value):
    pattern = re.compile(r"^" + re.escape(key) + r"\s*=.*$", re.MULTILINE)
    replacement = f"{key} = {value}"
    if pattern.search(text):
        return pattern.sub(replacement, text, count=1)
    return text.rstrip("\n") + "\n" + replacement + "\n"


def write_auth_config(generated, output, root, port):
    log_dir = root / "log/authserver"
    log_dir.mkdir(parents=True, exist_ok=True)
    text = generated.read_text(encoding="utf-8")
    for key, value in (
        ("LogsDir", f'"{log_dir}"'),
        ("RealmServerPort", str(port)),
        ("BindIP", '"127.0.0.1"'),
        ("PidFile", f'"{root}/run/authserver.pid"'),
        ("LoginDatabase.WorkerThreads", "2"),
        ("LoginDatabase.SynchThreads", "2"),
        ("Updates.EnableDatabases", "0"),
        ("Updates.AutoSetup", "0"),
        ("StrictVersionCheck", "0"),
        ("WrongPass.MaxCount", "0"),
    ):
        text = set_conf_value(text, key, value)
    output.write_text(text, encoding="utf-8")
    output.chmod(0o600)
    return output


def start_authserver(config, log_path):
    log = open(log_path, "ab")
    proc = subprocess.Popen(
        [str(AUTHSERVER), "-c", str(config)],
        stdout=log, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
        cwd=str(config.parent))
    log.close()
    return proc


def wait_authserver(port, proc, log_path, timeout=30):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if proc.poll() is not None:
            tail = log_path.read_text(encoding="utf-8", errors="replace")[-1200:]
            raise CheckFailure(
                f"AUTHSERVER_EXITED_EARLY rc={proc.returncode} {tail}")
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.5):
                return
        except OSError:
            time.sleep(0.15)
    tail = log_path.read_text(encoding="utf-8", errors="replace")[-1200:]
    raise CheckFailure(f"AUTHSERVER_NOT_READY {tail}")


def stop_authserver(proc, timeout=20):
    if proc.poll() is not None:
        check(proc.returncode == 0,
              f"AUTHSERVER_EARLY_FAILURE rc={proc.returncode}")
        return
    proc.terminate()
    try:
        rc = proc.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait(timeout=5)
        raise CheckFailure("AUTHSERVER_STOP_TIMEOUT")
    check(rc == 0, f"AUTHSERVER_NONGRACEFUL_STOP rc={rc}")


def probe(probe_bin, port, account, password, timeout_ms=8000):
    proc = subprocess.run(
        [str(probe_bin), str(port), account, password, str(timeout_ms)],
        capture_output=True, text=True, timeout=20)
    check(proc.returncode == 0,
          f"AUTH_PROBE_FAILED rc={proc.returncode} {proc.stderr[-300:]}")
    fields = dict(token.split("=", 1) for token in proc.stdout.strip().split())
    check(set(fields) == {"connected", "challenge_ok", "proof_ok", "result"},
          f"AUTH_PROBE_OUTPUT {proc.stdout!r}")
    return {k: int(v) for k, v in fields.items()}


def require_login(probe_bin, port, account, password, label):
    result = probe(probe_bin, port, account, password)
    check(result["connected"] == 1 and result["challenge_ok"] == 1 and
          result["proof_ok"] == 1 and result["result"] == 0,
          f"{label}_LOGIN_FAILED {result}")
    return result


def require_login_rejected(probe_bin, port, account, password, label):
    result = probe(probe_bin, port, account, password)
    check(result["connected"] == 1 and result["proof_ok"] == 0 and
          result["result"] != 0, f"{label}_LOGIN_NOT_REJECTED {result}")
    return result


def query_ok(client, cnf, sql, label):
    proc = subprocess.run([
        str(client), f"--defaults-file={cnf}", "-N", "-B",
    ], input=sql, capture_output=True, text=True, timeout=30)
    check(proc.returncode == 0,
          f"{label}_QUERY_FAILED {proc.stderr[-400:]}")
    return proc.stdout


def update_srp6_password(client, root_cnf, account, password, module):
    salt = os.urandom(32)
    salt_db_hex = salt[::-1].hex()
    verifier = module.expected_srp6(account, password, salt_db_hex)
    query_ok(
        client, root_cnf,
        f"UPDATE auth.account SET sha_pass_hash='', v='{verifier}', "
        f"s='{salt_db_hex}' WHERE username='{account.upper()}';\n",
        "PASSWORD_CHANGE")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--report")
    args = parser.parse_args()
    lines = []

    def emit_line(text):
        lines.append(text)
        emit(text)

    init_module = load_module(INIT_CHECK, "companion_db_init_check")
    check(AUTHSERVER.is_file() and os.access(AUTHSERVER, os.X_OK),
          "AUTHSERVER_BINARY_MISSING")
    client = init_module.DEFAULT_CLIENT
    engine = init_module.DEFAULT_ENGINE
    auth_port = free_loopback_port()

    with tempfile.TemporaryDirectory(prefix="companion-auth-integration-") as tmp:
        root = Path(tmp)
        db_binary = root / "companion_db"
        probe_bin = root / "auth_probe"
        init_module.compile_host(db_binary)
        compile_probe(probe_bin)
        runtime = init_module.make_runtime_fixture(
            root, init_module.DEFAULT_LINUX_BUILD)
        stack = root / "stack"
        stack.mkdir()
        init_cmd = init_module.init_args(
            db_binary, runtime, stack, engine=engine, client=client)
        init_cmd += ["--auth-port", str(auth_port), "--world-port", "48085"]
        init_proc = init_module.run_capture(init_cmd, timeout=150)
        check(init_proc.returncode == 0 and
              "COMPANION_DB_INIT_OK" in init_proc.stdout,
              f"INIT_FAILED rc={init_proc.returncode} {init_proc.stderr[-400:]}")
        emit_line("AUTH_INTEGRATION_STEP init=pass")

        config_dir = stack / "config"
        sock = str(stack / "run/db.sock")
        creds = init_module.parse_credentials(config_dir / "db-credentials")
        root_cnf = stack / "run/root.cnf"
        app_cnf = stack / "run/app.cnf"
        init_module.write_client_cnf(root_cnf, sock, "root", creds["DB_ROOT_PASSWORD"])
        init_module.write_client_cnf(app_cnf, sock, creds["DB_USER"],
                                     creds["DB_PASSWORD"])
        auth_config = write_auth_config(
            config_dir / "authserver.conf", stack / "run/authserver.conf",
            stack, auth_port)
        auth_log = stack / "log/authserver-integration.log"

        db_proc = None
        auth_proc = None
        try:
            db_proc = init_module.start_server(
                engine, config_dir / "mariadb.cnf", stack / "log/auth-db.log")
            init_module.wait_server(client, app_cnf, sock, db_proc)
            auth_proc = start_authserver(auth_config, auth_log)
            wait_authserver(auth_port, auth_proc, auth_log)

            require_login_rejected(probe_bin, auth_port, "admin", "admin",
                                   "FRESH_NO_DEFAULT_ADMIN")
            require_login_rejected(probe_bin, auth_port, "player_one", "x",
                                   "FRESH_NO_DEFAULT_PLAYER")

            created = init_module.run_capture(
                init_module.account_args(db_binary, stack, client, "Player_One"),
                timeout=25, input_text=" a!?\n")
            check(created.returncode == 0 and
                  "COMPANION_DB_ACCOUNT_OK username=PLAYER_ONE id=" in
                  created.stdout,
                  f"PLAYER_CREATE_FAILED {created.stderr}")
            player_id = created.stdout.strip().rsplit("id=", 1)[1]
            require_login(probe_bin, auth_port, "player_one", " a!?",
                          "PLAYER_EXACT_SPACE_PASSWORD")
            require_login_rejected(probe_bin, auth_port, "player_one", "a!?",
                                   "PLAYER_TRIMMED_PASSWORD")
            require_login_rejected(probe_bin, auth_port, "player_one", "wrong",
                                   "PLAYER_WRONG_PASSWORD")

            access = query_ok(
                client, app_cnf,
                "SELECT a.username, aa.gmlevel, aa.RealmID "
                "FROM auth.account a LEFT JOIN auth.account_access aa "
                "ON aa.id=a.id ORDER BY a.username;\n", "ACCESS_ISOLATION")
            rows = [line.split("\t") for line in access.strip().splitlines()]
            check(rows == [["PLAYER_ONE", "NULL", "NULL"]],
                  f"ACCESS_ISOLATION_ROWS {rows}")
            player_access = query_ok(
                client, app_cnf,
                f"SELECT COUNT(*) FROM auth.account_access WHERE id={player_id};\n",
                "PLAYER_ACCESS")
            check(player_access.strip() == "0",
                  f"PLAYER_HAS_GM_ACCESS {player_access!r}")

            before_dup = query_ok(
                client, root_cnf,
                "SELECT v, s FROM auth.account WHERE username='PLAYER_ONE';\n",
                "DUPLICATE_BEFORE")
            duplicate = init_module.run_capture(
                init_module.account_args(db_binary, stack, client, "player_one"),
                timeout=25, input_text="different\n")
            check(duplicate.returncode != 0 and
                  "COMPANION_DB_ACCOUNT_FAIL code=ACCOUNT_EXISTS" in
                  duplicate.stderr,
                  f"DUPLICATE_NOT_REJECTED {duplicate.stderr}")
            after_dup = query_ok(
                client, root_cnf,
                "SELECT v, s FROM auth.account WHERE username='PLAYER_ONE';\n",
                "DUPLICATE_AFTER")
            check(after_dup == before_dup, "DUPLICATE_CHANGED_CREDENTIALS")

            update_srp6_password(client, root_cnf, "PLAYER_ONE",
                                 "New Pass! 2", init_module)
            require_login_rejected(probe_bin, auth_port, "player_one", " a!?",
                                   "PLAYER_OLD_PASSWORD")
            require_login(probe_bin, auth_port, "player_one", "New Pass! 2",
                          "PLAYER_CHANGED_PASSWORD")

            stop_authserver(auth_proc)
            auth_proc = start_authserver(auth_config, auth_log)
            wait_authserver(auth_port, auth_proc, auth_log)
            require_login_rejected(probe_bin, auth_port, "player_one", " a!?",
                                   "PLAYER_OLD_AFTER_RESTART")
            require_login(probe_bin, auth_port, "player_one", "New Pass! 2",
                          "PLAYER_CHANGED_AFTER_RESTART")
            require_login_rejected(probe_bin, auth_port, "admin", "admin",
                                   "DEFAULT_ADMIN_ABSENT_AFTER_RESTART")
            emit_line("AUTH_INTEGRATION_STEP credentials=pass")

            stop_authserver(auth_proc)
            auth_proc = None
            query_ok(client, root_cnf,
                     "DELETE FROM auth.account WHERE username='PLAYER_ONE';\n",
                     "PLAYER_DELETE")
            check(query_ok(client, root_cnf,
                           "SELECT COUNT(*) FROM auth.account "
                           "WHERE username='PLAYER_ONE';\n",
                           "PLAYER_DELETE_CHECK").strip() == "0",
                  "PLAYER_STILL_PRESENT_AFTER_DELETE")
            auth_proc = start_authserver(auth_config, auth_log)
            wait_authserver(auth_port, auth_proc, auth_log)
            require_login_rejected(probe_bin, auth_port, "player_one",
                                   "New Pass! 2", "DELETED_PLAYER")
            require_login_rejected(probe_bin, auth_port, "admin", "admin",
                                   "DEFAULT_ADMIN_ABSENT_AFTER_DELETE")

            recreated = init_module.run_capture(
                init_module.account_args(db_binary, stack, client,
                                         "Recovered_User"),
                timeout=25, input_text="Recovered! 9\n")
            check(recreated.returncode == 0 and
                  "COMPANION_DB_ACCOUNT_OK username=RECOVERED_USER id=" in
                  recreated.stdout,
                  f"RECOVERED_CREATE_FAILED {recreated.stderr}")
            recovered_id = recreated.stdout.strip().rsplit("id=", 1)[1]
            check(recovered_id.isdigit() and int(recovered_id) > 0,
                  "RECOVERED_ID_INVALID")
            require_login(probe_bin, auth_port, "recovered_user",
                          "Recovered! 9", "EXPLICIT_RECREATED_ACCOUNT")
            emit_line("AUTH_INTEGRATION_STEP explicit_recovery=pass")

            stop_authserver(auth_proc)
            auth_proc = None
            init_module.stop_server(db_proc)
            db_proc = None
            rerun = init_module.run_capture(init_cmd, timeout=60)
            check(rerun.returncode != 0 and
                  "DB_ALREADY_INITIALIZED" in rerun.stderr,
                  f"RERUN_NOT_REJECTED {rerun.stderr}")
            db_proc = init_module.start_server(
                engine, config_dir / "mariadb.cnf", stack / "log/auth-db2.log")
            init_module.wait_server(client, app_cnf, sock, db_proc)
            accounts = query_ok(
                client, root_cnf,
                "SELECT username FROM auth.account ORDER BY username;\n",
                "PERSISTENCE_ACCOUNTS")
            check(accounts.strip() == "RECOVERED_USER",
                  f"PERSISTENCE_ACCOUNTS_UNEXPECTED {accounts!r}")
            check(query_ok(client, root_cnf,
                           "SELECT COUNT(*) FROM auth.account "
                           "WHERE username='ADMIN';\n",
                           "PERSISTENCE_NO_DEFAULT").strip() == "0",
                  "DEFAULT_ADMIN_RECREATED")
            auth_proc = start_authserver(auth_config, auth_log)
            wait_authserver(auth_port, auth_proc, auth_log)
            require_login(probe_bin, auth_port, "recovered_user",
                          "Recovered! 9", "RECOVERED_AFTER_RESTART")
            require_login_rejected(probe_bin, auth_port, "player_one",
                                   "New Pass! 2", "DELETED_PLAYER_AFTER_RESTART")
            emit_line("AUTH_INTEGRATION_STEP persistence=pass")

        finally:
            if auth_proc is not None:
                try:
                    stop_authserver(auth_proc)
                except Exception:
                    auth_proc.kill()
            if db_proc is not None:
                try:
                    init_module.stop_server(db_proc)
                except Exception:
                    db_proc.kill()

        emit_line("AUTH_INTEGRATION_STEP account_isolation=pass")
        emit_line("AUTH_INTEGRATION_STEP explicit_account_recovery=pass")
        emit_line("COMPANION_AUTH_INTEGRATION_CHECK_PASS host_only=yes "
                  "auth=linux_srp6 db=private_mariadb_socket")
        if args.report:
            Path(args.report).write_text("\n".join(lines) + "\n")
        return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except CheckFailure as exc:
        emit(f"COMPANION_AUTH_INTEGRATION_CHECK_FAIL: {exc}")
        sys.exit(1)
