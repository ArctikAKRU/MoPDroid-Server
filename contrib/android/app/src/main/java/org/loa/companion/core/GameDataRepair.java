package org.loa.companion.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class GameDataRepair {
    public static final String JOURNAL_NAME = "game-data-repair.conf";
    public static final String JOURNAL_FORMAT = "loa-game-data-repair/v1";
    private static final long MIN_RESERVE_BYTES = 16L * 1024L * 1024L;

    public interface Verifier {
        void verify(CompanionLayout layout,
                    GameDataManifest.Stored manifest) throws IOException;
    }

    public interface Cancel {
        void check() throws IOException;
    }

    public enum Kind {
        NONE,
        EXACT_FILES,
        COMPLETE_SOURCE,
        REGENERATE
    }

    public static final class Plan {
        public final Kind kind;
        public final String reason;
        public final Path sourceRoot;
        public final GameDataManifest.Stored manifest;
        public final GameDataInspection.Report staged;
        public final GameDataInspection.Report source;
        public final List<String> replacementPaths;
        public final List<String> quarantinePaths;
        public final List<String> rootDirs;
        public final List<String> sourceProblems;
        public final boolean markerNeedsPublish;
        public final int reused;
        public final long replacementBytes;

        Plan(Kind kind, String reason, Path sourceRoot,
             GameDataManifest.Stored manifest,
             GameDataInspection.Report staged,
             GameDataInspection.Report source,
             Collection<String> replacementPaths,
             Collection<String> quarantinePaths,
             Collection<String> rootDirs,
             List<String> sourceProblems, boolean markerNeedsPublish,
             int reused, long replacementBytes) {
            this.kind = kind;
            this.reason = reason;
            this.sourceRoot = sourceRoot;
            this.manifest = manifest;
            this.staged = staged;
            this.source = source;
            this.replacementPaths = new ArrayList<>(replacementPaths);
            this.quarantinePaths = new ArrayList<>(quarantinePaths);
            this.rootDirs = new ArrayList<>(rootDirs);
            this.sourceProblems = new ArrayList<>(sourceProblems);
            this.markerNeedsPublish = markerNeedsPublish;
            this.reused = reused;
            this.replacementBytes = replacementBytes;
        }

        public boolean canApply() {
            return kind == Kind.EXACT_FILES;
        }

        public boolean actionable(boolean journalPresent) {
            if (kind == Kind.EXACT_FILES) {
                return true;
            }
            return kind == Kind.NONE && "ALREADY_READY".equals(reason) &&
                    (journalPresent || markerNeedsPublish);
        }

        public String describe() {
            StringBuilder out = new StringBuilder();
            out.append("Repair plan: ").append(kind.name()).append(" (")
                    .append(reason).append(")");
            out.append("\nReuse verified files: ").append(reused);
            out.append("\nReplace: ").append(replacementPaths.size())
                    .append(" files");
            out.append("\nQuarantine damaged/extra: ")
                    .append(quarantinePaths.size()).append(" files");
            if (!rootDirs.isEmpty()) {
                out.append("\nRecreate root folders: ")
                        .append(rootDirs.size());
            }
            if (!sourceProblems.isEmpty()) {
                out.append("\nSource problems:");
                for (String problem : sourceProblems) {
                    out.append("\n  - ").append(problem);
                }
            }
            return out.toString();
        }
    }

    public static final class Result {
        public final boolean repaired;
        public final int replaced;
        public final int quarantined;
        public final int reused;
        public final String summary;

        Result(boolean repaired, int replaced, int quarantined, int reused,
               String summary) {
            this.repaired = repaired;
            this.replaced = replaced;
            this.quarantined = quarantined;
            this.reused = reused;
            this.summary = summary;
        }
    }

    private GameDataRepair() {
    }

    public static Plan plan(Path dataDir, Path manifestPath, Path sourceDir)
            throws IOException {
        if (dataDir == null || manifestPath == null) {
            throw new IOException("REPAIR_ARGUMENT");
        }
        GameDataManifest.Stored manifest = GameDataManifest.read(manifestPath);
        Path dataRoot = requireDataDir(dataDir, false);
        Path sourceRoot = sourceDir == null ? null :
                requireDataDir(sourceDir, true);
        if (sourceRoot != null && overlaps(dataRoot, sourceRoot)) {
            throw new IOException("REPAIR_OVERLAP");
        }
        boolean markerUnsafe = false;
        boolean markerNeedsPublish = true;
        Path markerPath = dataRoot.resolve(".loa-game-data-staged.json");
        try {
            BasicFileAttributes markerAttrs = Files.readAttributes(markerPath,
                    BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (markerAttrs.isSymbolicLink() ||
                    !markerAttrs.isRegularFile()) {
                markerUnsafe = true;
            } else if (Files.size(markerPath) <= 4096L) {
                String markerText = new String(Files.readAllBytes(markerPath),
                        StandardCharsets.UTF_8).trim();
                markerNeedsPublish =
                        !manifest.markerJson().equals(markerText);
            }
        } catch (NoSuchFileException exc) {
            markerNeedsPublish = true;
        } catch (IOException exc) {
            markerNeedsPublish = true;
        }
        GameDataInspection.Report staged =
                GameDataInspection.inspect(dataRoot, manifest, true);
        GameDataInspection.Report source = sourceRoot == null ? null :
                GameDataInspection.inspect(sourceRoot, manifest, false);
        boolean targetUnreadable = staged.hasReadErrors();
        boolean targetUnsafe = markerUnsafe;
        int reused = 0;
        long bytes = 0L;
        Set<String> replacements = new LinkedHashSet<>();
        Set<String> quarantines = new LinkedHashSet<>();
        Set<String> rootDirs = new LinkedHashSet<>();
        Set<String> unsafeRoots = new LinkedHashSet<>();
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            Path rootPath = dataRoot.resolve(rootName);
            BasicFileAttributes attrs;
            try {
                attrs = Files.readAttributes(rootPath,
                        BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException exc) {
                rootDirs.add(rootName);
                continue;
            } catch (IOException exc) {
                targetUnreadable = true;
                continue;
            }
            if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                if (attrs.isDirectory()) {
                    targetUnsafe = true;
                } else {
                    quarantines.add(rootName);
                    rootDirs.add(rootName);
                    unsafeRoots.add(rootName);
                }
            }
        }
        for (GameDataManifest.FileEntry entry : manifest.files()) {
            GameDataInspection.FileStatus state =
                    staged.fileState(entry.path);
            if (state == null) {
                targetUnreadable = true;
                continue;
            }
            if (state.state == GameDataInspection.State.READY) {
                reused++;
                continue;
            }
            if (state.state == GameDataInspection.State.NOT_CHECKED) {
                targetUnreadable = true;
                continue;
            }
            replacements.add(entry.path);
            bytes = checkedAdd(bytes, entry.size);
            String rootName = entry.path.indexOf('/') < 0 ? entry.path :
                    entry.path.substring(0, entry.path.indexOf('/'));
            if (!unsafeRoots.contains(rootName) &&
                    pathExists(dataRoot, entry.path)) {
                if (!movableTargetFile(dataRoot, entry.path)) {
                    targetUnsafe = true;
                } else {
                    quarantines.add(entry.path);
                }
            }
        }
        for (String extra : staged.extraPaths()) {
            if (!movableTargetFile(dataRoot, extra)) {
                targetUnsafe = true;
            } else {
                quarantines.add(extra);
            }
        }
        if (targetUnsafe) {
            return new Plan(Kind.REGENERATE, "TARGET_UNSAFE", sourceRoot,
                    manifest, staged, source, replacements, quarantines,
                    rootDirs, new ArrayList<>(), markerNeedsPublish, reused,
                    bytes);
        }
        if (targetUnreadable) {
            return new Plan(Kind.NONE, "TARGET_UNREADABLE", sourceRoot,
                    manifest, staged, source, replacements, quarantines,
                    rootDirs, new ArrayList<>(), markerNeedsPublish, reused,
                    bytes);
        }
        if (replacements.isEmpty() && quarantines.isEmpty() &&
                rootDirs.isEmpty()) {
            return new Plan(Kind.NONE, "ALREADY_READY", sourceRoot,
                    manifest, staged, source, replacements, quarantines,
                    rootDirs, new ArrayList<>(), markerNeedsPublish, reused,
                    bytes);
        }
        if (replacements.isEmpty()) {
            return new Plan(Kind.EXACT_FILES, "STRUCTURE_ONLY", sourceRoot,
                    manifest, staged, source, replacements, quarantines,
                    rootDirs, new ArrayList<>(), markerNeedsPublish, reused,
                    bytes);
        }
        if (source == null) {
            return new Plan(Kind.EXACT_FILES, "SOURCE_REQUIRED", null,
                    manifest, staged, null, replacements, quarantines,
                    rootDirs, new ArrayList<>(), markerNeedsPublish, reused,
                    bytes);
        }
        List<String> problems = new ArrayList<>();
        for (String path : replacements) {
            GameDataInspection.FileStatus state = source.fileState(path);
            if (state == null) {
                problems.add(path + " (missing)");
            } else if (state.state != GameDataInspection.State.READY) {
                problems.add(path + " (" +
                        state.state.label.toLowerCase() + ": " +
                        (state.reason == null ? "unavailable" :
                                state.reason.label) + ")");
            }
        }
        if (!problems.isEmpty()) {
            return new Plan(Kind.COMPLETE_SOURCE, "SOURCE_INCOMPATIBLE",
                    sourceRoot, manifest, staged, source, replacements,
                    quarantines, rootDirs, problems, markerNeedsPublish,
                    reused, bytes);
        }
        return new Plan(Kind.EXACT_FILES, "READY", sourceRoot, manifest,
                staged, source, replacements, quarantines, rootDirs,
                problems, markerNeedsPublish, reused, bytes);
    }

    public static Result repair(CompanionLayout layout, Path sourceDir,
                                Verifier verifier) throws IOException {
        return repair(layout, sourceDir, verifier, null);
    }

    public static Result repair(CompanionLayout layout, Path sourceDir,
                                Verifier verifier, Cancel cancel)
            throws IOException {
        if (layout == null || verifier == null) {
            throw new IOException("REPAIR_ARGUMENT");
        }
        layout.ensureLayout();
        requireJournalSafe(layout.gameRepairJournal());
        boolean hadJournal = Files.exists(layout.gameRepairJournal(),
                LinkOption.NOFOLLOW_LINKS);
        Plan initial = plan(layout.gameDataDir(), layout.gameManifest(),
                sourceDir);
        if (initial.kind == Kind.NONE && !initial.actionable(hadJournal)) {
            return new Result(false, 0, 0, initial.reused,
                    initial.reason);
        }
        try (ExtractionLock lock =
                     ExtractionLock.acquire(layout.extractionWorkDir())) {
            boolean journalNow = Files.exists(layout.gameRepairJournal(),
                    LinkOption.NOFOLLOW_LINKS);
            Plan plan = plan(layout.gameDataDir(), layout.gameManifest(),
                    sourceDir);
            if (plan.kind == Kind.NONE) {
                if (!plan.actionable(journalNow)) {
                    return new Result(false, 0, 0, plan.reused,
                            plan.reason);
                }
                checkCancel(cancel);
                verifier.verify(layout, plan.manifest);
                checkCancel(cancel);
                publishMarker(layout, plan.manifest);
                deleteJournal(layout);
                cleanupTree(layout.gameRepairWorkDir());
                String message = journalNow ?
                        "Recovered verified data after interrupted repair" :
                        "Verified game data and restored ready marker";
                return new Result(true, 0, 0, plan.reused, message);
            }
            if (!plan.canApply()) {
                throw new IOException("REPAIR_BLOCKED " + plan.reason +
                        (plan.sourceProblems.isEmpty() ? "" :
                                " " + plan.sourceProblems.get(0)));
            }
            long usable = ExtractionStorage.usableSpace(
                    layout.gameDataDir());
            ExtractionStorage.requireFree(usable, "repair");
            long reserve = Math.max(MIN_RESERVE_BYTES,
                    plan.replacementBytes / 10L);
            if (plan.replacementBytes >
                    Long.MAX_VALUE - reserve ||
                    usable < plan.replacementBytes + reserve) {
                throw new IOException("EXTRACTION_STORAGE_LOW stage=repair");
            }
            Path work = layout.gameRepairWorkDir();
            Path quarantine = layout.gameRepairQuarantineDir();
            preparePrivate(work);
            preparePrivate(quarantine);
            cleanupTree(work);
            cleanupTree(quarantine);
            boolean journalWritten = false;
            try {
                copyReplacements(plan, work, cancel);
                checkCancel(cancel);
                writeJournal(layout, plan);
                journalWritten = true;
                deleteMarker(layout.gameDataDir().resolve(
                        ".loa-game-data-staged.json"));
                quarantineTargets(plan, layout.gameDataDir(), quarantine);
                ensureRootDirs(plan, layout.gameDataDir());
                checkCancel(cancel);
                int moved = installReplacements(plan, layout.gameDataDir(),
                        work);
                checkCancel(cancel);
                verifier.verify(layout, plan.manifest);
                checkCancel(cancel);
                publishMarker(layout, plan.manifest);
                deleteJournal(layout);
                cleanupTree(work);
                String summary = "Game data repaired: " + moved +
                        " replaced, " + plan.reused + " verified files reused, " +
                        plan.quarantinePaths.size() + " quarantined";
                return new Result(true, moved,
                        plan.quarantinePaths.size(), plan.reused, summary);
            } finally {
                cleanupTree(work);
                if (!journalWritten) {
                    cleanupTree(quarantine);
                }
            }
        }
    }

    public static void cleanupEvidence(CompanionLayout layout)
            throws IOException {
        if (layout == null) {
            throw new IOException("REPAIR_ARGUMENT");
        }
        layout.ensureLayout();
        cleanupTree(layout.gameRepairWorkDir());
        cleanupTree(layout.gameRepairQuarantineDir());
    }

    private static void copyReplacements(Plan plan, Path work, Cancel cancel)
            throws IOException {
        for (String rel : plan.replacementPaths) {
            checkCancel(cancel);
            GameDataManifest.FileEntry entry = plan.manifest.entry(rel);
            if (entry == null) {
                throw new IOException("REPAIR_MANIFEST_ENTRY");
            }
            Path sourceFile = resolveExisting(plan.sourceRoot, rel);
            if (sourceFile == null ||
                    Files.isSymbolicLink(sourceFile) ||
                    !Files.isRegularFile(sourceFile,
                            LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("REPAIR_SOURCE_CHANGED " + rel);
            }
            Path out = resolveForCreate(work, rel);
            Path parent = out.getParent();
            if (parent == null) {
                throw new IOException("REPAIR_PATH_INVALID " + rel);
            }
            Files.createDirectories(parent);
            String digest = copyVerified(sourceFile, out, entry, cancel);
            if (!entry.sha256.equals(digest)) {
                throw new IOException("REPAIR_SOURCE_CHANGED " + rel);
            }
        }
    }

    private static String copyVerified(Path source, Path out,
                                       GameDataManifest.FileEntry entry,
                                       Cancel cancel) throws IOException {
        MessageDigest digest = sha256();
        ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
        long total = 0L;
        try (FileChannel in = FileChannel.open(source,
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             FileChannel target = FileChannel.open(out,
                     StandardOpenOption.CREATE_NEW,
                     StandardOpenOption.WRITE,
                     LinkOption.NOFOLLOW_LINKS)) {
            while (true) {
                checkCancel(cancel);
                buffer.clear();
                int read = in.read(buffer);
                if (read < 0) {
                    break;
                }
                if (read == 0) {
                    continue;
                }
                total += read;
                if (total > entry.size) {
                    throw new IOException("REPAIR_SOURCE_CHANGED " +
                            entry.path);
                }
                buffer.flip();
                ByteBuffer hashView = buffer.duplicate();
                digest.update(hashView);
                while (buffer.hasRemaining()) {
                    target.write(buffer);
                }
            }
            target.force(true);
        }
        FileModes.setMode(out, FileModes.MODE_0600);
        if (total != entry.size) {
            throw new IOException("REPAIR_SOURCE_CHANGED " + entry.path);
        }
        return hex(digest.digest());
    }

    private static void quarantineTargets(Plan plan, Path dataDir,
                                          Path quarantine)
            throws IOException {
        for (String rel : plan.quarantinePaths) {
            Path source = resolveAnyNoFollow(dataDir, rel);
            if (source == null) {
                continue;
            }
            if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isSymbolicLink(source)) {
                throw new IOException("REPAIR_TARGET_UNSAFE " + rel);
            }
            Path out = resolveForCreate(quarantine, rel);
            Path parent = out.getParent();
            if (parent == null) {
                throw new IOException("REPAIR_PATH_INVALID " + rel);
            }
            Files.createDirectories(parent);
            moveAtomic(source, out);
        }
    }

    private static void ensureRootDirs(Plan plan, Path dataDir)
            throws IOException {
        for (String root : plan.rootDirs) {
            Path path = resolveForCreate(dataDir, root);
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(path);
                FileModes.setMode(path, FileModes.MODE_0700);
                FileModes.fsyncDir(path.getParent());
            } else if (!Files.isDirectory(path,
                    LinkOption.NOFOLLOW_LINKS) ||
                    Files.isSymbolicLink(path)) {
                throw new IOException("REPAIR_ROOT_UNSAFE " + root);
            }
        }
    }

    private static int installReplacements(Plan plan, Path dataDir, Path work)
            throws IOException {
        int moved = 0;
        for (String rel : plan.replacementPaths) {
            Path source = resolveExisting(work, rel);
            if (source == null) {
                throw new IOException("REPAIR_WORK_MISSING " + rel);
            }
            Path target = resolveForCreate(dataDir, rel);
            Path parent = target.getParent();
            if (parent == null) {
                throw new IOException("REPAIR_PATH_INVALID " + rel);
            }
            Files.createDirectories(parent);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("REPAIR_TARGET_CONFLICT " + rel);
            }
            moveAtomic(source, target);
            moved++;
        }
        return moved;
    }

    private static void writeJournal(CompanionLayout layout, Plan plan)
            throws IOException {
        StringBuilder text = new StringBuilder();
        text.append("format=").append(JOURNAL_FORMAT).append('\n');
        text.append("manifest_sha256=").append(plan.manifest.sha256)
                .append('\n');
        text.append("replacements=").append(plan.replacementPaths.size())
                .append('\n');
        text.append("quarantined=").append(plan.quarantinePaths.size())
                .append('\n');
        FileModes.writeAtomic(layout.gameRepairJournal(), text.toString());
    }

    private static void publishMarker(CompanionLayout layout,
                                      GameDataManifest.Stored manifest)
            throws IOException {
        Path marker = layout.gameDataDir().resolve(
                ".loa-game-data-staged.json");
        FileModes.writeAtomic(marker, manifest.markerJson() + "\n");
    }

    private static void deleteMarker(Path marker) throws IOException {
        if (Files.isSymbolicLink(marker)) {
            throw new IOException("REPAIR_MARKER_UNSAFE");
        }
        if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("REPAIR_MARKER_UNSAFE");
            }
            Files.delete(marker);
            FileModes.fsyncDir(marker.getParent());
        }
    }

    private static void deleteJournal(CompanionLayout layout)
            throws IOException {
        Path journal = layout.gameRepairJournal();
        if (Files.isSymbolicLink(journal)) {
            throw new IOException("REPAIR_JOURNAL_UNSAFE");
        }
        if (Files.deleteIfExists(journal)) {
            FileModes.fsyncDir(journal.getParent());
        }
    }

    private static void requireJournalSafe(Path journal)
            throws IOException {
        if (Files.isSymbolicLink(journal)) {
            throw new IOException("REPAIR_JOURNAL_UNSAFE");
        }
        if (Files.exists(journal, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("REPAIR_JOURNAL_UNSAFE");
        }
    }

    private static Path requireDataDir(Path path, boolean mustExist)
            throws IOException {
        Path root = path.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(root)) {
            throw new IOException("REPAIR_DIR_UNSAFE");
        }
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("REPAIR_DIR_UNSAFE");
            }
        } else if (mustExist) {
            throw new IOException("REPAIR_SOURCE_MISSING");
        }
        return root;
    }

    private static boolean overlaps(Path a, Path b) {
        return a.startsWith(b) || b.startsWith(a);
    }

    private static boolean pathExists(Path root, String rel)
            throws IOException {
        return resolveAnyNoFollow(root, rel) != null;
    }

    private static boolean movableTargetFile(Path root, String rel)
            throws IOException {
        Path path = resolveAnyNoFollow(root, rel);
        if (path == null) {
            return true;
        }
        if (Files.isSymbolicLink(path)) {
            return true;
        }
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static Path resolveExisting(Path root, String rel)
            throws IOException {
        Path current = root;
        String[] parts = rel.split("/");
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].isEmpty() || ".".equals(parts[i]) ||
                    "..".equals(parts[i])) {
                throw new IOException("REPAIR_PATH_INVALID " + rel);
            }
            current = current.resolve(parts[i]);
            BasicFileAttributes attrs;
            try {
                attrs = Files.readAttributes(current,
                        BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException exc) {
                return null;
            } catch (IOException exc) {
                throw new IOException("REPAIR_READ_FAILED " + rel, exc);
            }
            if (attrs.isSymbolicLink()) {
                throw new IOException("REPAIR_SYMLINK_REJECTED " + rel);
            }
            boolean last = i == parts.length - 1;
            if (!last && !attrs.isDirectory()) {
                throw new IOException("REPAIR_PATH_INVALID " + rel);
            }
            if (last && !attrs.isRegularFile()) {
                return null;
            }
        }
        return current;
    }

    private static Path resolveAnyNoFollow(Path root, String rel)
            throws IOException {
        Path current = root;
        String[] parts = rel.split("/");
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].isEmpty() || ".".equals(parts[i]) ||
                    "..".equals(parts[i])) {
                throw new IOException("REPAIR_PATH_INVALID " + rel);
            }
            current = current.resolve(parts[i]);
            BasicFileAttributes attrs;
            try {
                attrs = Files.readAttributes(current,
                        BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException exc) {
                return null;
            } catch (IOException exc) {
                throw new IOException("REPAIR_READ_FAILED " + rel, exc);
            }
            if (attrs.isSymbolicLink()) {
                return current;
            }
            boolean last = i == parts.length - 1;
            if (!last && !attrs.isDirectory()) {
                return null;
            }
        }
        return current;
    }

    private static Path resolveForCreate(Path root, String rel)
            throws IOException {
        Path current = root.toAbsolutePath().normalize();
        String[] parts = rel.split("/");
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new IOException("REPAIR_PATH_INVALID " + rel);
            }
            current = current.resolve(part);
            if (!current.startsWith(root.toAbsolutePath().normalize())) {
                throw new IOException("REPAIR_PATH_INVALID " + rel);
            }
            if (Files.isSymbolicLink(current)) {
                throw new IOException("REPAIR_SYMLINK_REJECTED " + rel);
            }
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isDirectory(current,
                            LinkOption.NOFOLLOW_LINKS)) {
                if (part.equals(parts[parts.length - 1])) {
                    throw new IOException("REPAIR_TARGET_CONFLICT " + rel);
                }
                throw new IOException("REPAIR_PATH_INVALID " + rel);
            }
        }
        return current;
    }

    private static void preparePrivate(Path dir) throws IOException {
        FileModes.ensurePrivateDir(dir);
    }

    private static void cleanupTree(Path dir) throws IOException {
        if (dir == null) {
            return;
        }
        FileModes.requireNotSymlink(dir);
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("REPAIR_DIR_UNSAFE");
        }
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file,
                                             BasicFileAttributes attrs)
                    throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path sub, IOException exc)
                    throws IOException {
                if (exc != null) {
                    throw exc;
                }
                if (!sub.equals(dir)) {
                    Files.deleteIfExists(sub);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void moveAtomic(Path source, Path target)
            throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exc) {
            Files.move(source, target);
        }
        FileModes.fsyncDir(target.getParent());
    }

    private static void checkCancel(Cancel cancel) throws IOException {
        if (cancel != null) {
            cancel.check();
        }
    }

    private static long checkedAdd(long a, long b) throws IOException {
        if (b < 0 || a > Long.MAX_VALUE - b) {
            throw new IOException("REPAIR_SIZE_OVERFLOW");
        }
        return a + b;
    }

    private static MessageDigest sha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exc) {
            throw new IOException("SHA256_UNAVAILABLE", exc);
        }
    }

    private static String hex(byte[] digest) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[digest.length * 2];
        for (int i = 0; i < digest.length; i++) {
            int value = digest[i] & 0xff;
            out[i * 2] = digits[value >>> 4];
            out[i * 2 + 1] = digits[value & 0x0f];
        }
        return new String(out);
    }
}
