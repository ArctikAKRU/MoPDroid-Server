package org.loa.companion.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Process-wide exclusive lease for resumable extraction writer state. */
public final class ExtractionLock implements AutoCloseable {
    public interface Child {
        boolean isAlive();
        boolean waitFor(long timeout, TimeUnit unit)
                throws InterruptedException;
        void destroy();
        void destroyForcibly();
    }

    private static final Map<Path, ExtractionLock> HELD = new HashMap<>();

    private final Path lockPath;
    private final Object state = new Object();
    private FileChannel channel;
    private FileLock lock;
    private volatile boolean retained;
    private boolean released;

    private ExtractionLock(Path lockPath) {
        this.lockPath = lockPath;
    }

    public boolean covers(Path workDir) {
        if (workDir == null || workDir.getFileName() == null) {
            return false;
        }
        Path normalized = workDir.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        Path name = normalized.getFileName();
        if (parent == null || name == null) {
            return false;
        }
        return lockPath.equals(
                parent.resolve(name.toString() + ".lock"));
    }

    public static boolean held(Path workDir) {
        if (workDir == null || workDir.getFileName() == null) {
            return false;
        }
        Path normalized = workDir.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        Path name = normalized.getFileName();
        if (parent == null || name == null) {
            return false;
        }
        Path lockPath = parent.resolve(name.toString() + ".lock");
        synchronized (HELD) {
            return HELD.containsKey(lockPath);
        }
    }

    public static ExtractionLock acquire(Path workDir) throws IOException {
        if (workDir == null || workDir.getFileName() == null) {
            throw new IOException("EXTRACTION_LOCK_ARGUMENT");
        }
        Path normalized = workDir.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        Path name = normalized.getFileName();
        if (parent == null || name == null ||
                Files.isSymbolicLink(parent) ||
                !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_LOCK_UNSAFE");
        }
        Path lockPath = parent.resolve(name.toString() + ".lock");
        FileModes.requireNotSymlink(lockPath);
        if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isRegularFile(lockPath,
                        LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_LOCK_UNSAFE");
        }
        synchronized (HELD) {
            ExtractionLock existing = HELD.get(lockPath);
            if (existing != null) {
                throw busyError(existing, null);
            }
            ExtractionLock lease = new ExtractionLock(lockPath);
            HELD.put(lockPath, lease);
            try {
                lease.open();
                return lease;
            } catch (IOException | RuntimeException | Error exc) {
                lease.releaseInternal();
                throw exc;
            }
        }
    }

    private void open() throws IOException {
        FileChannel opened = FileChannel.open(lockPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        channel = opened;
        FileModes.setMode(lockPath, FileModes.MODE_0600);
        FileLock acquired;
        try {
            acquired = opened.tryLock();
        } catch (OverlappingFileLockException exc) {
            throw new IOException("EXTRACTION_ALREADY_RUNNING", exc);
        } catch (IOException exc) {
            throw new IOException("EXTRACTION_LOCK_FAILED", exc);
        }
        if (acquired == null) {
            throw new IOException("EXTRACTION_ALREADY_RUNNING");
        }
        lock = acquired;
    }

    private static IOException busyError(ExtractionLock owner,
                                         Throwable cause) {
        if (owner != null && owner.retained) {
            return new IOException("EXTRACTION_CHILD_NOT_REAPED", cause);
        }
        return new IOException("EXTRACTION_ALREADY_RUNNING", cause);
    }

    public void retainUntilExited(Child child) throws IOException {
        if (child == null) {
            throw new IOException("EXTRACTION_CHILD_NOT_REAPED");
        }
        synchronized (state) {
            if (retained) {
                return;
            }
            if (released) {
                throw new IOException("EXTRACTION_CHILD_NOT_REAPED");
            }
            retained = true;
        }
        try {
            Thread reaper = new Thread(() -> reap(child),
                    "extraction-lease-reaper");
            reaper.setDaemon(true);
            reaper.start();
        } catch (RuntimeException | Error exc) {
            throw new IOException("EXTRACTION_CHILD_NOT_REAPED", exc);
        }
    }

    private void reap(Child child) {
        boolean interrupted = false;
        long pause = 200L;
        while (true) {
            try {
                if (!child.isAlive()) {
                    break;
                }
                boolean exited = child.waitFor(pause,
                        TimeUnit.MILLISECONDS);
                if (!exited && child.isAlive()) {
                    child.destroyForcibly();
                }
            } catch (InterruptedException exc) {
                interrupted = true;
            } catch (RuntimeException exc) {
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException interruptedAgain) {
                    interrupted = true;
                }
            }
            pause = Math.min(pause * 2L, 5000L);
        }
        finishRetained();
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void finishRetained() {
        releaseInternal();
    }

    @Override
    public void close() {
        synchronized (state) {
            if (retained) {
                return;
            }
        }
        releaseInternal();
    }

    private void releaseInternal() {
        synchronized (HELD) {
            synchronized (state) {
                if (released) {
                    return;
                }
                released = true;
                retained = false;
            }
            try {
                if (lock != null && lock.isValid()) {
                    lock.release();
                }
            } catch (IOException ignored) {
            }
            try {
                if (channel != null) {
                    channel.close();
                }
            } catch (IOException ignored) {
            }
            HELD.remove(lockPath, this);
        }
    }
}
