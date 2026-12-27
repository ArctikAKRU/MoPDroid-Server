#!/usr/bin/env python3
import hashlib
import json
import os
import shlex
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path

HOOK_SOURCE = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <time.h>
#include <unistd.h>

static int (*real_flock)(int, int) = 0;
static int ready_triggered = 0;
static int contention_triggered = 0;
static int unlink_triggered = 0;

static int copy_env(const char* name, char* output, size_t capacity)
{
    const char* value = getenv(name);
    if (!value || !*value)
        return 0;
    size_t length = strlen(value);
    if (length + 1 > capacity)
        return 0;
    memcpy(output, value, length + 1);
    return 1;
}

static void clear_env(void)
{
    unsetenv("LD_PRELOAD");
    unsetenv("LOA_LEASE_INTERLEAVE_READY");
    unsetenv("LOA_LEASE_INTERLEAVE_GO");
    unsetenv("LOA_LEASE_INTERLEAVE_TIMEOUT");
    unsetenv("LOA_LEASE_INTERLEAVE_CONTENDED");
    unsetenv("LOA_LEASE_INTERLEAVE_PATH");
    unsetenv("LOA_UNLINK_INTERLEAVE_READY");
    unsetenv("LOA_UNLINK_INTERLEAVE_GO");
    unsetenv("LOA_UNLINK_INTERLEAVE_TIMEOUT");
    unsetenv("LOA_UNLINK_INTERLEAVE_PATH");
}

static int write_marker(const char* path, const char* text)
{
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0)
        return 0;
    size_t length = strlen(text);
    size_t written = 0;
    while (written < length) {
        ssize_t count = write(fd, text + written, length - written);
        if (count < 0 && errno == EINTR)
            continue;
        if (count <= 0) {
            close(fd);
            return 0;
        }
        written += (size_t)count;
    }
    return close(fd) == 0;
}

static int append_marker(const char* path, const char* text)
{
    int fd = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0)
        return 0;
    size_t length = strlen(text);
    size_t written = 0;
    while (written < length) {
        ssize_t count = write(fd, text + written, length - written);
        if (count < 0 && errno == EINTR)
            continue;
        if (count <= 0) {
            close(fd);
            return 0;
        }
        written += (size_t)count;
    }
    return close(fd) == 0;
}

static int resolve_at_path(int dirfd, const char* path, char* output,
                           size_t capacity)
{
    if (!path || !*path)
        return 0;
    if (path[0] == '/') {
        int length = snprintf(output, capacity, "%s", path);
        return length > 0 && (size_t)length < capacity;
    }
    char base[4096];
    if (dirfd == AT_FDCWD) {
        if (!getcwd(base, sizeof(base)))
            return 0;
    } else {
        char link_path[64];
        int link_length = snprintf(link_path, sizeof(link_path),
                                   "/proc/self/fd/%d", dirfd);
        if (link_length <= 0 || (size_t)link_length >= sizeof(link_path))
            return 0;
        ssize_t count = readlink(link_path, base, sizeof(base) - 1);
        if (count <= 0 || (size_t)count >= sizeof(base) - 1)
            return 0;
        base[count] = '\0';
    }
    int length = snprintf(output, capacity, "%s/%s", base, path);
    return length > 0 && (size_t)length < capacity;
}

static void pause_before_unlink(const char* resolved)
{
    const char* wanted = getenv("LOA_UNLINK_INTERLEAVE_PATH");
    if (!wanted || !*wanted || strcmp(wanted, resolved) != 0)
        return;
    int expected = 0;
    if (!__atomic_compare_exchange_n(&unlink_triggered, &expected, 1, 0,
                                     __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST))
        return;
    char ready[4096];
    char go[4096];
    char timeout[4096];
    if (!copy_env("LOA_UNLINK_INTERLEAVE_READY", ready, sizeof(ready)) ||
        !copy_env("LOA_UNLINK_INTERLEAVE_GO", go, sizeof(go)) ||
        !copy_env("LOA_UNLINK_INTERLEAVE_TIMEOUT", timeout,
                  sizeof(timeout)))
        return;
    if (!write_marker(ready, "ready\n"))
        _exit(97);
    clear_env();
    for (int attempt = 0; attempt < 400; ++attempt) {
        if (access(go, F_OK) == 0)
            return;
        struct timespec delay = {0, 50000000};
        nanosleep(&delay, 0);
    }
    if (!write_marker(timeout, "timeout\n"))
        _exit(97);
    _exit(98);
}

static int fd_matches_lease(int fd, const char* wanted)
{
    char link_path[64];
    char resolved[4096];
    int length = snprintf(link_path, sizeof(link_path), "/proc/self/fd/%d", fd);
    if (length <= 0 || (size_t)length >= sizeof(link_path))
        return 0;
    ssize_t count = readlink(link_path, resolved, sizeof(resolved) - 1);
    if (count <= 0 || (size_t)count >= sizeof(resolved) - 1)
        return 0;
    resolved[count] = '\0';
    return strcmp(resolved, wanted) == 0;
}

int flock(int fd, int operation)
{
    if (!real_flock) {
        real_flock = (int (*)(int, int))dlsym(RTLD_NEXT, "flock");
        if (!real_flock) {
            errno = ENOSYS;
            return -1;
        }
    }
    int result = real_flock(fd, operation);
    int saved_error = errno;
    if ((operation & LOCK_EX) == 0 || (operation & LOCK_UN) != 0) {
        errno = saved_error;
        return result;
    }
    if (result == 0) {
        char audit_path[4096];
        char audit_log[4096];
        if (copy_env("LOA_LEASE_AUDIT_PATH", audit_path,
                     sizeof(audit_path)) &&
            copy_env("LOA_LEASE_AUDIT_LOG", audit_log,
                     sizeof(audit_log)) &&
            fd_matches_lease(fd, audit_path)) {
            char record[64];
            int length = snprintf(record, sizeof(record), "lock pid=%ld\n",
                                  (long)getpid());
            if (length > 0 && (size_t)length < sizeof(record))
                (void)append_marker(audit_log, record);
        }
    }
    char wanted[4096];
    if (!copy_env("LOA_LEASE_INTERLEAVE_PATH", wanted, sizeof(wanted))) {
        errno = saved_error;
        return result;
    }
    if (result != 0) {
        if ((saved_error == EWOULDBLOCK || saved_error == EAGAIN) &&
            fd_matches_lease(fd, wanted)) {
            char contended[4096];
            if (copy_env("LOA_LEASE_INTERLEAVE_CONTENDED", contended,
                         sizeof(contended))) {
                if (__atomic_exchange_n(&contention_triggered, 1,
                                        __ATOMIC_SEQ_CST) == 0) {
                    char message[64];
                    snprintf(message, sizeof(message), "errno=%d\n",
                             saved_error);
                    if (!write_marker(contended, message))
                        _exit(97);
                    clear_env();
                }
            }
        }
        errno = saved_error;
        return result;
    }
    if (ready_triggered || !fd_matches_lease(fd, wanted)) {
        errno = saved_error;
        return result;
    }
    char ready[4096];
    char go[4096];
    char timeout[4096];
    if (!copy_env("LOA_LEASE_INTERLEAVE_READY", ready, sizeof(ready)) ||
        !copy_env("LOA_LEASE_INTERLEAVE_GO", go, sizeof(go)) ||
        !copy_env("LOA_LEASE_INTERLEAVE_TIMEOUT", timeout,
                  sizeof(timeout))) {
        errno = saved_error;
        return result;
    }
    if (__atomic_exchange_n(&ready_triggered, 1, __ATOMIC_SEQ_CST) != 0) {
        errno = saved_error;
        return result;
    }
    if (!write_marker(ready, "ready\n"))
        _exit(97);
    clear_env();
    for (int attempt = 0; attempt < 400; ++attempt) {
        if (access(go, F_OK) == 0) {
            errno = saved_error;
            return result;
        }
        struct timespec delay = {0, 50000000};
        nanosleep(&delay, 0);
    }
    if (!write_marker(timeout, "timeout\n"))
        _exit(97);
    _exit(98);
}

int unlink(const char* path)
{
    static int (*real_unlink)(const char*) = 0;
    if (!real_unlink) {
        real_unlink = (int (*)(const char*))dlsym(RTLD_NEXT, "unlink");
        if (!real_unlink) {
            errno = ENOSYS;
            return -1;
        }
    }
    char resolved[8192];
    int have_path = resolve_at_path(AT_FDCWD, path, resolved,
                                    sizeof(resolved));
    if (have_path)
        pause_before_unlink(resolved);
    return real_unlink(path);
}

int unlinkat(int dirfd, const char* path, int flags)
{
    static int (*real_unlinkat)(int, const char*, int) = 0;
    if (!real_unlinkat) {
        real_unlinkat = (int (*)(int, const char*, int))dlsym(
            RTLD_NEXT, "unlinkat");
        if (!real_unlinkat) {
            errno = ENOSYS;
            return -1;
        }
    }
    char resolved[8192];
    int have_path = resolve_at_path(dirfd, path, resolved, sizeof(resolved));
    if (have_path)
        pause_before_unlink(resolved);
    return real_unlinkat(dirfd, path, flags);
}
"""

ENGINE_GATE_SOURCE = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

static int target_cache = -1;
static int unlink_triggered = 0;

static int copy_env(const char* name, char* output, size_t capacity)
{
    const char* value = getenv(name);
    if (!value || !*value)
        return 0;
    size_t length = strlen(value);
    if (length + 1 > capacity)
        return 0;
    memcpy(output, value, length + 1);
    return 1;
}

static int write_file(const char* path, const char* text)
{
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0)
        return 0;
    size_t length = strlen(text);
    size_t written = 0;
    while (written < length) {
        ssize_t count = write(fd, text + written, length - written);
        if (count < 0 && errno == EINTR)
            continue;
        if (count <= 0) {
            close(fd);
            return 0;
        }
        written += (size_t)count;
    }
    return close(fd) == 0;
}

static int wait_for_go(const char* go, int attempts)
{
    for (int attempt = 0; attempt < attempts; ++attempt) {
        if (access(go, F_OK) == 0)
            return 1;
        struct timespec delay = {0, 50000000};
        nanosleep(&delay, 0);
    }
    return 0;
}

static int target_match(void)
{
    const char* wanted = getenv("LOA_ENGINE_GATE_MATCH");
    if (!wanted || !*wanted)
        return 0;
    int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0)
        return 0;
    char buffer[65536];
    size_t total = 0;
    while (total < sizeof(buffer)) {
        ssize_t count = read(fd, buffer + total, sizeof(buffer) - total);
        if (count < 0 && errno == EINTR)
            continue;
        if (count <= 0)
            break;
        total += (size_t)count;
    }
    close(fd);
    size_t wanted_length = strlen(wanted);
    size_t start = 0;
    while (start < total) {
        size_t end = start;
        while (end < total && buffer[end] != '\0')
            ++end;
        size_t length = end - start;
        if (length == wanted_length &&
            memcmp(buffer + start, wanted, length) == 0)
            return 1;
        start = end + 1;
    }
    return 0;
}

static int target_process(void)
{
    if (target_cache < 0)
        target_cache = target_match();
    return target_cache;
}

static void sanitize_phase(const char* input, char* output, size_t capacity)
{
    size_t written = 0;
    if (!input || !*input)
        input = "engine";
    for (size_t index = 0; input[index] != '\0' && written + 1 < capacity;
         ++index) {
        char ch = input[index];
        int safe = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') ||
                   (ch >= '0' && ch <= '9') || ch == '_' || ch == '-';
        output[written++] = safe ? ch : '_';
    }
    output[written] = '\0';
}

static void append_launch_record(void)
{
    const char* marker = getenv("LOA_ENGINE_GATE_LAUNCH_MARKER");
    if (!marker || !*marker)
        return;
    char phase[64];
    sanitize_phase(getenv("LOA_ENGINE_GATE_PHASE"), phase, sizeof(phase));
    char line[256];
    int length = snprintf(
        line, sizeof(line),
        "{\"kind\":\"engine\",\"pid\":%ld,\"phase\":\"%s\"}\n",
        (long)getpid(), phase);
    if (length <= 0 || (size_t)length >= sizeof(line))
        return;
    int fd = open(marker, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0)
        return;
    size_t offset = 0;
    while (offset < (size_t)length) {
        ssize_t count = write(fd, line + offset, (size_t)length - offset);
        if (count < 0 && errno == EINTR)
            continue;
        if (count <= 0)
            break;
        offset += (size_t)count;
    }
    close(fd);
}

static int resolve_at_path(int dirfd, const char* path, char* output,
                           size_t capacity)
{
    if (!path || !*path)
        return 0;
    if (path[0] == '/') {
        int length = snprintf(output, capacity, "%s", path);
        return length > 0 && (size_t)length < capacity;
    }
    char base[4096];
    if (dirfd == AT_FDCWD) {
        if (!getcwd(base, sizeof(base)))
            return 0;
    } else {
        char link_path[64];
        int link_length = snprintf(link_path, sizeof(link_path),
                                   "/proc/self/fd/%d", dirfd);
        if (link_length <= 0 || (size_t)link_length >= sizeof(link_path))
            return 0;
        ssize_t count = readlink(link_path, base, sizeof(base) - 1);
        if (count <= 0 || (size_t)count >= sizeof(base) - 1)
            return 0;
        base[count] = '\0';
    }
    int length = snprintf(output, capacity, "%s/%s", base, path);
    return length > 0 && (size_t)length < capacity;
}

static void pause_after_unlink(const char* resolved)
{
    const char* wanted = getenv("LOA_ENGINE_GATE_UNLINK_PATH");
    if (!wanted || !*wanted || strcmp(wanted, resolved) != 0)
        return;
    int expected = 0;
    if (!__atomic_compare_exchange_n(&unlink_triggered, &expected, 1, 0,
                                     __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST))
        return;
    char ready[4096];
    char go[4096];
    char timeout[4096];
    if (!copy_env("LOA_ENGINE_GATE_UNLINK_READY", ready, sizeof(ready)) ||
        !copy_env("LOA_ENGINE_GATE_UNLINK_GO", go, sizeof(go)) ||
        !copy_env("LOA_ENGINE_GATE_UNLINK_TIMEOUT", timeout,
                  sizeof(timeout)))
        return;
    const char* ignore_term =
        getenv("LOA_ENGINE_GATE_UNLINK_IGNORE_TERM");
    if (ignore_term && strcmp(ignore_term, "1") == 0)
        signal(SIGTERM, SIG_IGN);
    if (!write_file(ready, "ready\n"))
        _exit(97);
    if (!wait_for_go(go, 300)) {
        if (*timeout)
            (void)write_file(timeout, "timeout\n");
        _exit(98);
    }
}

__attribute__((constructor)) static void engine_gate_constructor(void)
{
    if (!target_process())
        return;
    append_launch_record();
    const char* ready = getenv("LOA_ENGINE_GATE_PAUSE_READY");
    if (!ready || !*ready)
        return;
    const char* ignore_term = getenv("LOA_ENGINE_GATE_PAUSE_IGNORE_TERM");
    if (ignore_term && strcmp(ignore_term, "1") == 0)
        signal(SIGTERM, SIG_IGN);
    char go[4096];
    char timeout[4096];
    if (!copy_env("LOA_ENGINE_GATE_PAUSE_GO", go, sizeof(go)) ||
        !copy_env("LOA_ENGINE_GATE_PAUSE_TIMEOUT", timeout,
                  sizeof(timeout)))
        return;
    if (!write_file(ready, "ready\n"))
        _exit(97);
    if (!wait_for_go(go, 300)) {
        (void)write_file(timeout, "timeout\n");
        _exit(98);
    }
    const char* action = getenv("LOA_ENGINE_GATE_PAUSE_ACTION");
    if (action && strcmp(action, "exit") == 0)
        _exit(0);
}

int unlink(const char* path)
{
    static int (*real_unlink)(const char*) = 0;
    if (!real_unlink) {
        real_unlink = (int (*)(const char*))dlsym(RTLD_NEXT, "unlink");
        if (!real_unlink) {
            errno = ENOSYS;
            return -1;
        }
    }
    char resolved[8192];
    int have_path = resolve_at_path(AT_FDCWD, path, resolved,
                                    sizeof(resolved));
    int result = real_unlink(path);
    int saved_error = errno;
    if (result == 0 && have_path && target_process())
        pause_after_unlink(resolved);
    errno = saved_error;
    return result;
}

int unlinkat(int dirfd, const char* path, int flags)
{
    static int (*real_unlinkat)(int, const char*, int) = 0;
    if (!real_unlinkat) {
        real_unlinkat = (int (*)(int, const char*, int))dlsym(
            RTLD_NEXT, "unlinkat");
        if (!real_unlinkat) {
            errno = ENOSYS;
            return -1;
        }
    }
    char resolved[8192];
    int have_path = resolve_at_path(dirfd, path, resolved, sizeof(resolved));
    int result = real_unlinkat(dirfd, path, flags);
    int saved_error = errno;
    if (result == 0 && have_path && target_process())
        pause_after_unlink(resolved);
    errno = saved_error;
    return result;
}
"""

UNLINK_PROBE_SOURCE = r"""
#include <fcntl.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char** argv)
{
    if (argc < 3)
        return 2;
    if (strcmp(argv[1], "unlink") == 0)
        return unlink(argv[2]) == 0 ? 0 : 1;
    if (strcmp(argv[1], "unlinkat_cwd") == 0)
        return unlinkat(AT_FDCWD, argv[2], 0) == 0 ? 0 : 1;
    if (strcmp(argv[1], "unlinkat_dirfd") == 0 && argc >= 4) {
        int fd = open(argv[2], O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        if (fd < 0)
            return 3;
        int result = unlinkat(fd, argv[3], 0);
        close(fd);
        return result == 0 ? 0 : 1;
    }
    return 2;
}
"""


def _compiler():
    return shutil.which("cc") or shutil.which("gcc") or shutil.which("clang")


def _compile_shared(directory, source_text, stem):
    directory = Path(directory)
    directory.mkdir(parents=True, exist_ok=True)
    compiler = _compiler()
    if compiler is None:
        return None, "NO_C_COMPILER"
    source = directory / f"{stem}.c"
    output = directory / f"{stem}.so"
    source.write_text(source_text, encoding="utf-8")
    try:
        proc = subprocess.run([
            compiler, "-shared", "-fPIC", "-O2", "-Wall", "-Wextra", "-Werror",
            "-o", str(output), str(source), "-ldl",
        ], capture_output=True, text=True, timeout=60)
    except subprocess.TimeoutExpired:
        return None, f"{stem.upper()}_COMPILE_TIMEOUT"
    if proc.returncode != 0:
        return None, proc.stderr[-800:]
    return output, ""


def build_hook(directory):
    return _compile_shared(directory, HOOK_SOURCE, "lease_interleave_hook")


def build_engine_gate(directory):
    return _compile_shared(directory, ENGINE_GATE_SOURCE, "engine_gate_hook")


def build_unlink_probe(directory):
    directory = Path(directory)
    directory.mkdir(parents=True, exist_ok=True)
    compiler = _compiler()
    if compiler is None:
        return None, "NO_C_COMPILER"
    source = directory / "unlink_probe.c"
    output = directory / "unlink_probe"
    source.write_text(UNLINK_PROBE_SOURCE, encoding="utf-8")
    try:
        proc = subprocess.run([
            compiler, "-O2", "-Wall", "-Wextra", "-Werror",
            "-o", str(output), str(source),
        ], capture_output=True, text=True, timeout=60)
    except subprocess.TimeoutExpired:
        return None, "UNLINK_PROBE_COMPILE_TIMEOUT"
    if proc.returncode != 0:
        return None, proc.stderr[-800:]
    return output, ""


def wait_marker(path, timeout=15, proc=None):
    path = Path(path)
    deadline = time.time() + timeout
    while time.time() < deadline:
        if path.exists():
            return True
        if proc is not None and proc.poll() is not None:
            return path.exists()
        time.sleep(0.05)
    return path.exists()


def path_metadata_snapshot(root):
    root = Path(root)
    if not root.exists():
        return ()
    entries = []
    for dirpath, dirnames, filenames in os.walk(root):
        for name in dirnames + filenames:
            entry = Path(dirpath) / name
            try:
                info = os.lstat(entry)
            except FileNotFoundError:
                continue
            entries.append((str(entry.relative_to(root)), info.st_mode,
                            info.st_size, info.st_mtime_ns))
    return tuple(sorted(entries))


def reap_process(proc, timeout=10):
    try:
        os.killpg(proc.pid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError):
        pass
    try:
        return proc.communicate(timeout=timeout)
    except subprocess.TimeoutExpired:
        for stream in (proc.stdin, proc.stdout, proc.stderr):
            if stream is not None:
                try:
                    stream.close()
                except OSError:
                    pass
        try:
            proc.kill()
        except ProcessLookupError:
            pass
        try:
            proc.wait(timeout=min(3, max(1, timeout)))
        except subprocess.TimeoutExpired:
            pass
        return None, None


def build_engine_wrapper(directory, engine, name="engine-wrapper.sh"):
    directory = Path(directory)
    directory.mkdir(parents=True, exist_ok=True)
    wrapper = directory / name
    python = shlex.quote(sys.executable)
    script = (
        "#!/bin/sh\n"
        'if [ -n "${LOA_TEST_ENGINE_MARKER:-}" ]; then\n'
        '    printf "engine\\n" >> "$LOA_TEST_ENGINE_MARKER"\n'
        f'    {python} - "$LOA_TEST_ENGINE_MARKER" '
        '"${LOA_TEST_ENGINE_PHASE:-engine}" "$$" "$@" <<\'PYWRAP\'\n'
        "import json, sys\n"
        "marker, phase, pid = sys.argv[1], sys.argv[2], int(sys.argv[3])\n"
        "args = sys.argv[4:]\n"
        "with open(marker, 'a', encoding='utf-8') as handle:\n"
        "    handle.write(json.dumps({'kind': 'wrapper', 'pid': pid, "
        "'phase': phase, 'args': args}, separators=(',', ':')) + '\\n')\n"
        "PYWRAP\n"
        "fi\n"
        f'exec {shlex.quote(str(engine))} "$@"\n'
    )
    wrapper.write_text(script, encoding="utf-8")
    wrapper.chmod(0o755)
    return wrapper


def read_text_lines(path):
    try:
        return Path(path).read_text(encoding="utf-8").splitlines()
    except OSError:
        return []


def marker_has_line(path, expected):
    return expected in read_text_lines(path)


def marker_records(path):
    records = []
    try:
        lines = Path(path).read_text(encoding="utf-8").splitlines()
    except OSError:
        return records
    for line in lines:
        if not line.startswith("{"):
            continue
        try:
            value = json.loads(line)
        except json.JSONDecodeError:
            continue
        if isinstance(value, dict):
            records.append(value)
    return records


def wrapper_records(path, phase=None):
    return [record for record in marker_records(path)
            if record.get("kind") == "wrapper" and
            (phase is None or record.get("phase") == phase)]


def engine_launch_records(path, phase=None):
    return [record for record in marker_records(path)
            if record.get("kind") == "engine" and
            (phase is None or record.get("phase") == phase)]


def source_revision(repo):
    override = os.environ.get("LOA_SOURCE_REVISION")
    if override:
        return override
    try:
        proc = subprocess.run(
            ["git", "-C", str(repo), "rev-parse", "HEAD"],
            capture_output=True, text=True, timeout=10)
    except (OSError, subprocess.TimeoutExpired):
        return "unknown"
    if proc.returncode != 0:
        return "unknown"
    return proc.stdout.strip() or "unknown"


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        while True:
            chunk = handle.read(1024 * 1024)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def _proc_cmdline(pid):
    try:
        raw = Path(f"/proc/{pid}/cmdline").read_bytes()
    except OSError:
        return []
    return [part.decode("utf-8", "replace") for part in raw.split(b"\0") if part]


def _proc_owned_alive(pid):
    if pid == os.getpid():
        return False
    try:
        info = os.stat(f"/proc/{pid}")
    except OSError:
        return False
    if info.st_uid != os.geteuid():
        return False
    try:
        stat_text = Path(f"/proc/{pid}/stat").read_text(
            encoding="utf-8", errors="replace")
        end = stat_text.rfind(")")
        fields = stat_text[end + 1:].split() if end >= 0 else []
        if fields and fields[0] == "Z":
            return False
    except OSError:
        return False
    return True


def _arg_uses_path(arg, path_text):
    return (arg == path_text or arg.startswith(path_text + "/") or
            ("=" + path_text + "/") in arg)


def fixture_processes(root):
    root_text = str(root)
    matches = []
    for entry in Path("/proc").iterdir():
        if not entry.name.isdigit():
            continue
        pid = int(entry.name)
        if not _proc_owned_alive(pid):
            continue
        cmdline = _proc_cmdline(pid)
        if any(_arg_uses_path(arg, root_text) for arg in cmdline):
            matches.append((pid, cmdline))
    return matches


def wait_no_fixture_processes(root, timeout=10, settle=0.0):
    deadline = time.time() + timeout
    quiet_since = None
    while True:
        matches = fixture_processes(root)
        if not matches:
            if settle <= 0:
                return []
            if quiet_since is None:
                quiet_since = time.time()
            elif time.time() - quiet_since >= settle:
                return []
        else:
            quiet_since = None
        if time.time() >= deadline:
            return matches
        time.sleep(0.05)


def describe_fixture_processes(matches):
    if not matches:
        return "none"
    pid, cmdline = matches[0]
    detail = " ".join(cmdline[:5])[:240]
    return f"count={len(matches)} pid={pid} cmd={detail!r}"


def kill_fixture_processes(root, timeout=5):
    matches = fixture_processes(root)
    for pid, _ in matches:
        try:
            os.kill(pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
    deadline = time.time() + timeout
    while time.time() < deadline and fixture_processes(root):
        time.sleep(0.05)
    for pid, _ in fixture_processes(root):
        try:
            os.kill(pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
    deadline = time.time() + 2
    while time.time() < deadline and fixture_processes(root):
        time.sleep(0.05)
    return fixture_processes(root)
