package org.loa.companion.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class GameDataInspection {
    public static final int MAX_FINDINGS_PER_CATEGORY = 20;
    private static final int MAX_WALK_ENTRIES = 500000;
    private static final int MAX_REL_DEPTH = 32;
    private static final int MAX_ROOT_DEPTH = 3;
    private static final long MAX_ROOT_SCAN = 5000L;

    public enum Category {
        TABLES("Tables"),
        MAPS("Maps"),
        COLLISION("Collision (VMaps)"),
        MOVEMENT("Movement (MMaps)");

        public final String label;

        Category(String label) {
            this.label = label;
        }

        static Category fromRoot(String root) {
            if ("dbc".equals(root)) {
                return TABLES;
            }
            if ("maps".equals(root) || "cameras".equals(root)) {
                return MAPS;
            }
            if ("vmaps".equals(root)) {
                return COLLISION;
            }
            if ("mmaps".equals(root)) {
                return MOVEMENT;
            }
            return null;
        }
    }

    public enum State {
        READY("Ready"),
        MISSING("Missing"),
        DAMAGED("Damaged"),
        WRONG_VERSION("Wrong version"),
        NOT_CHECKED("Not checked");

        public final String label;

        State(String label) {
            this.label = label;
        }
    }

    public enum Reason {
        ABSENT("absent"),
        SHORT("truncated"),
        SIZE("size mismatch"),
        HEADER("invalid header"),
        VERSION("different content"),
        HASH("hash mismatch"),
        EXTRA("unexpected file"),
        UNSAFE("unsafe path or file type"),
        READ_ERROR("unreadable");

        public final String label;

        Reason(String label) {
            this.label = label;
        }
    }

    public static final class Finding {
        public final Category category;
        public final State state;
        public final Reason reason;
        public final String path;

        Finding(Category category, State state, Reason reason, String path) {
            this.category = category;
            this.state = state;
            this.reason = reason;
            this.path = path;
        }
    }

    public static final class FileStatus {
        public final String path;
        public final Category category;
        public final State state;
        public final Reason reason;

        FileStatus(String path, Category category, State state, Reason reason) {
            this.path = path;
            this.category = category;
            this.state = state;
            this.reason = reason;
        }
    }

    public static final class Row {
        public final Category category;
        public final State state;
        public final int expected;
        public final int ready;
        public final int missing;
        public final int damaged;
        public final int wrongVersion;
        public final int extra;
        public final int readErrors;
        public final List<Finding> findings;

        Row(Category category, State state, int expected, int ready,
            int missing, int damaged, int wrongVersion, int extra,
            int readErrors, List<Finding> findings) {
            this.category = category;
            this.state = state;
            this.expected = expected;
            this.ready = ready;
            this.missing = missing;
            this.damaged = damaged;
            this.wrongVersion = wrongVersion;
            this.extra = extra;
            this.readErrors = readErrors;
            this.findings = new ArrayList<>(findings);
        }
    }

    public static final class Report {
        public final State state;
        private final Map<Category, Row> rows;
        private final Map<String, FileStatus> files;
        private final List<Finding> findings;
        private final List<String> extraPaths;
        private final boolean readErrors;

        Report(State state, Map<Category, Row> rows,
               Map<String, FileStatus> files, List<Finding> findings,
               List<String> extraPaths, boolean readErrors) {
            this.state = state;
            this.rows = new LinkedHashMap<>(rows);
            this.files = new HashMap<>(files);
            this.findings = new ArrayList<>(findings);
            this.extraPaths = new ArrayList<>(extraPaths);
            this.readErrors = readErrors;
        }

        public List<Row> rows() {
            List<Row> out = new ArrayList<>();
            for (Category category : Category.values()) {
                Row row = rows.get(category);
                if (row != null) {
                    out.add(row);
                }
            }
            return out;
        }

        public Row row(Category category) {
            return category == null ? null : rows.get(category);
        }

        public FileStatus fileState(String path) {
            return path == null ? null : files.get(path);
        }

        public List<Finding> findings() {
            return new ArrayList<>(findings);
        }

        public List<String> extraPaths() {
            return new ArrayList<>(extraPaths);
        }

        public boolean hasReadErrors() {
            return readErrors;
        }

        public boolean ready() {
            return state == State.READY;
        }

        public String describe() {
            StringBuilder out = new StringBuilder();
            out.append("Game data check: ").append(state.label);
            for (Row row : rows()) {
                out.append("\n").append(row.category.label).append(": ")
                        .append(row.state.label).append(" (")
                        .append(row.ready).append("/").append(row.expected)
                        .append(" ready");
                if (row.missing > 0) {
                    out.append(", ").append(row.missing).append(" missing");
                }
                if (row.damaged > 0) {
                    out.append(", ").append(row.damaged).append(" damaged");
                }
                if (row.wrongVersion > 0) {
                    out.append(", ").append(row.wrongVersion)
                            .append(" wrong version");
                }
                if (row.extra > 0) {
                    out.append(", ").append(row.extra).append(" extra");
                }
                if (row.readErrors > 0) {
                    out.append(", ").append(row.readErrors)
                            .append(" unreadable");
                }
                out.append(")");
                for (Finding finding : row.findings) {
                    out.append("\n  - ").append(finding.state.label).append(": ")
                            .append(finding.path).append(" (")
                            .append(finding.reason.label).append(")");
                }
            }
            return out.toString();
        }
    }

    public static final class RootSearch {
        public final Path root;
        public final boolean ambiguous;
        public final List<Path> candidates;

        RootSearch(Path root, boolean ambiguous, List<Path> candidates) {
            this.root = root;
            this.ambiguous = ambiguous;
            this.candidates = new ArrayList<>(candidates);
        }
    }

    private GameDataInspection() {
    }

    public static Report inspect(Path dataDir, GameDataManifest.Stored manifest,
                                 boolean includeExtras)
            throws IOException {
        if (dataDir == null || manifest == null) {
            throw new IOException("GAME_DATA_INSPECT_ARGUMENT");
        }
        Path root = dataDir.toAbsolutePath().normalize();
        boolean rootExists = Files.exists(root, LinkOption.NOFOLLOW_LINKS);
        if (rootExists && (Files.isSymbolicLink(root) ||
                !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("GAME_DATA_UNSAFE");
        }
        Map<Category, int[]> counts = emptyCounts();
        Map<Category, List<Finding>> findings = emptyFindingLists();
        List<String> extraPaths = new ArrayList<>();
        Map<String, FileStatus> files = new HashMap<>();
        Set<String> expected = new HashSet<>();
        for (GameDataManifest.FileEntry entry : manifest.files()) {
            expected.add(entry.path);
            Category category = Category.fromRoot(rootPart(entry.path));
            if (category == null) {
                throw new IOException("GAME_DATA_INSPECT_ROOT");
            }
            int[] row = counts.get(category);
            row[0]++;
            FileProbe probe = rootExists ?
                    probeFile(root, entry) :
                    new FileProbe(State.MISSING, Reason.ABSENT);
            if (probe.state != State.READY) {
                addFinding(findings.get(category), category, probe.state,
                        probe.reason, entry.path);
                if (probe.state == State.MISSING) {
                    row[1]++;
                } else if (probe.state == State.WRONG_VERSION) {
                    row[3]++;
                } else if (probe.state == State.NOT_CHECKED) {
                    row[4]++;
                } else {
                    row[2]++;
                }
            } else {
                row[5]++;
            }
            files.put(entry.path, new FileStatus(entry.path, category,
                    probe.state, probe.reason));
        }
        if (includeExtras && rootExists) {
            scanExtras(root, expected, counts, findings, extraPaths);
        }
        Map<Category, Row> rows = new LinkedHashMap<>();
        List<Finding> allFindings = new ArrayList<>();
        State overall = State.READY;
        boolean readErrors = false;
        for (Category category : Category.values()) {
            int[] row = counts.get(category);
            if (row[4] > 0) {
                readErrors = true;
            }
            State rowState = rowState(row[1], row[2], row[3], row[4],
                    row[6]);
            if (worst(overall, rowState) == rowState) {
                overall = rowState;
            }
            Row built = new Row(category, rowState, row[0],
                    row[5], row[1], row[2], row[3],
                    row[6], row[4], findings.get(category));
            rows.put(category, built);
            allFindings.addAll(built.findings);
        }
        return new Report(overall, rows, files, allFindings, extraPaths,
                readErrors);
    }

    public static final class TreeRootSearch {
        public final String docId;
        public final String rel;
        public final boolean ambiguous;
        public final boolean hasDataFolder;
        public final boolean rootHasData;
        public final List<String> candidates;

        TreeRootSearch(String docId, String rel, boolean ambiguous,
                       boolean hasDataFolder, boolean rootHasData,
                       List<String> candidates) {
            this.docId = docId;
            this.rel = rel == null ? "" : rel;
            this.ambiguous = ambiguous;
            this.hasDataFolder = hasDataFolder;
            this.rootHasData = rootHasData;
            this.candidates = new ArrayList<>(candidates);
        }
    }

    private static final int MAX_TREE_ROOT_DEPTH = 3;
    private static final long MAX_TREE_ROOT_DIRS = 256L;
    private static final int MAX_TREE_ROOT_ROWS = 4096;
    private static final int MAX_TREE_ROOT_ROWS_PER_DIR = 1024;

    private static final class TreeCandidate {
        final String docId;
        final String rel;
        final int score;
        final boolean rootHasData;

        TreeCandidate(String docId, String rel, int score,
                      boolean rootHasData) {
            this.docId = docId;
            this.rel = rel;
            this.score = score;
            this.rootHasData = rootHasData;
        }
    }

    public static TreeRootSearch findDataRoot(SafImport.TreeSource source,
                                              String rootDocId)
            throws IOException {
        if (source == null || rootDocId == null) {
            throw new IOException("GAME_DATA_ROOT_ARGUMENT");
        }
        List<TreeCandidate> found = new ArrayList<>();
        boolean[] hasData = new boolean[]{false};
        long[] visited = new long[]{0L};
        Set<String> visitedIds = new HashSet<>();
        long[] rows = new long[]{0L};
        scanTreeRoots(source, rootDocId, "", 0, found, hasData, visited,
                visitedIds, rows);
        if (found.isEmpty()) {
            return new TreeRootSearch(null, "", false, hasData[0], false,
                    new ArrayList<>());
        }
        List<TreeCandidate> complete = new ArrayList<>();
        for (TreeCandidate candidate : found) {
            if (candidate.score == GameDataManifest.REQUIRED_ROOTS.length) {
                complete.add(candidate);
            }
        }
        List<TreeCandidate> best = complete;
        boolean ambiguous = false;
        if (complete.size() > 1) {
            ambiguous = true;
        } else if (complete.size() == 0) {
            best = found;
            ambiguous = found.size() > 1;
        }
        List<String> names = new ArrayList<>();
        for (TreeCandidate candidate : best) {
            names.add(candidate.rel.isEmpty() ? "." : candidate.rel);
        }
        if (ambiguous) {
            return new TreeRootSearch(null, "", true, hasData[0], false,
                    names);
        }
        TreeCandidate selected = best.get(0);
        return new TreeRootSearch(selected.docId, selected.rel, false,
                hasData[0], selected.rootHasData, names);
    }

    private static void scanTreeRoots(SafImport.TreeSource source,
                                      String docId, String rel, int depth,
                                      List<TreeCandidate> found,
                                      boolean[] hasData, long[] visited,
                                      Set<String> visitedIds, long[] rows)
            throws IOException {
        if (visited[0] >= MAX_TREE_ROOT_DIRS) {
            throw new IOException("GAME_DATA_ROOT_SCAN_LIMIT");
        }
        if (!visitedIds.add(docId)) {
            throw new IOException("IMPORT_QUERY_CYCLE");
        }
        visited[0]++;
        List<SafImport.Doc> docs = source.children(docId);
        if (docs == null) {
            throw new IOException("IMPORT_QUERY_FAILED");
        }
        if (docs.size() > MAX_TREE_ROOT_ROWS_PER_DIR) {
            throw new IOException("GAME_DATA_ROOT_SCAN_LIMIT");
        }
        rows[0] += docs.size();
        if (rows[0] > MAX_TREE_ROOT_ROWS) {
            throw new IOException("GAME_DATA_ROOT_SCAN_LIMIT");
        }
        Set<String> foundRoots = new HashSet<>();
        boolean rootHasData = false;
        List<SafImport.Doc> dirs = new ArrayList<>();
        List<SafImport.Doc> requiredDirs = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (SafImport.Doc doc : docs) {
            if (doc == null || doc.id == null) {
                throw new IOException("IMPORT_QUERY_FAILED");
            }
            String name = doc.name;
            if (name == null) {
                continue;
            }
            if (!names.add(name.toUpperCase(Locale.ROOT))) {
                throw new IOException("IMPORT_DUPLICATE_NAME");
            }
            boolean directory = SafImport.MIME_TYPE_DIRECTORY.equals(
                    doc.mime);
            if (name.equalsIgnoreCase("Data")) {
                if (directory) {
                    List<SafImport.Doc> dataDocs = source.children(doc.id);
                    if (dataDocs == null) {
                        throw new IOException("IMPORT_QUERY_FAILED");
                    }
                    if (dataDocs.size() > MAX_TREE_ROOT_ROWS_PER_DIR) {
                        throw new IOException("GAME_DATA_ROOT_SCAN_LIMIT");
                    }
                    rows[0] += dataDocs.size();
                    if (rows[0] > MAX_TREE_ROOT_ROWS) {
                        throw new IOException("GAME_DATA_ROOT_SCAN_LIMIT");
                    }
                    for (SafImport.Doc child : dataDocs) {
                        if (child == null || child.id == null) {
                            throw new IOException("IMPORT_QUERY_FAILED");
                        }
                        if (child.name != null &&
                                !SafImport.MIME_TYPE_DIRECTORY.equals(
                                        child.mime) &&
                                child.name.toLowerCase(Locale.ROOT)
                                        .endsWith(".mpq")) {
                            rootHasData = true;
                            hasData[0] = true;
                        }
                    }
                }
                continue;
            }
            if (!directory) {
                continue;
            }
            if (isRequiredRoot(name)) {
                if (foundRoots.add(name.toUpperCase(Locale.ROOT))) {
                    requiredDirs.add(doc);
                }
                continue;
            }
            if (validRootDirName(name)) {
                dirs.add(doc);
            }
        }
        int score = foundRoots.size();
        if (score > 0) {
            found.add(new TreeCandidate(docId, rel, score, rootHasData));
            if (score == GameDataManifest.REQUIRED_ROOTS.length) {
                return;
            }
        }
        if (depth >= MAX_TREE_ROOT_DEPTH) {
            return;
        }
        if (score == 1) {
            dirs.addAll(requiredDirs);
        }
        List<SafImport.Doc> sorted = new ArrayList<>();
        for (SafImport.Doc dir : dirs) {
            int insert = 0;
            while (insert < sorted.size() &&
                    sorted.get(insert).name.compareTo(dir.name) <= 0) {
                insert++;
            }
            sorted.add(insert, dir);
        }
        for (SafImport.Doc dir : sorted) {
            String childRel = rel.isEmpty() ? dir.name : rel + "/" + dir.name;
            scanTreeRoots(source, dir.id, childRel, depth + 1, found,
                    hasData, visited, visitedIds, rows);
        }
    }

    private static boolean validRootDirName(String name) {
        if (name.isEmpty() || name.length() > 255 ||
                ".".equals(name) || "..".equals(name) ||
                name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                return false;
            }
        }
        return true;
    }

    public static RootSearch findDataRoot(Path selected) throws IOException {
        if (selected == null) {
            throw new IOException("GAME_DATA_ROOT_ARGUMENT");
        }
        Path root = selected.toAbsolutePath().normalize();
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(root) ||
                !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("GAME_DATA_ROOT_UNSAFE");
        }
        List<ScoredRoot> found = new ArrayList<>();
        long[] visited = new long[]{0L};
        findRoots(root, root, 0, found, visited);
        List<Path> best = new ArrayList<>();
        int bestCount = 0;
        for (ScoredRoot candidate : found) {
            if (candidate.count > bestCount) {
                bestCount = candidate.count;
                best.clear();
                best.add(candidate.path);
            } else if (candidate.count == bestCount &&
                    !best.contains(candidate.path)) {
                best.add(candidate.path);
            }
        }
        if (best.isEmpty()) {
            return new RootSearch(null, false, best);
        }
        if (bestCount >= GameDataManifest.REQUIRED_ROOTS.length) {
            if (best.size() > 1) {
                return new RootSearch(null, true, best);
            }
            return new RootSearch(best.get(0), false, best);
        }
        if (best.size() > 1) {
            return new RootSearch(null, true, best);
        }
        return new RootSearch(best.get(0), false, best);
    }

    private static void findRoots(Path selected, Path dir, int depth,
                                  List<ScoredRoot> found, long[] visited)
            throws IOException {
        if (depth > MAX_ROOT_DEPTH || visited[0] >= MAX_ROOT_SCAN) {
            return;
        }
        visited[0]++;
        int count = 0;
        List<Path> directories = new ArrayList<>();
        try (java.util.stream.Stream<Path> stream = Files.list(dir)) {
            for (Path entry : (Iterable<Path>) stream::iterator) {
                BasicFileAttributes attrs;
                try {
                    attrs = Files.readAttributes(entry,
                            BasicFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS);
                } catch (NoSuchFileException exc) {
                    continue;
                } catch (IOException exc) {
                    throw new IOException("GAME_DATA_ROOT_UNREADABLE", exc);
                }
                if (attrs.isSymbolicLink()) {
                    continue;
                }
                String name = entry.getFileName().toString();
                if ("Data".equalsIgnoreCase(name)) {
                    continue;
                }
                if (!attrs.isDirectory()) {
                    continue;
                }
                if (isRequiredRoot(name)) {
                    count++;
                } else {
                    directories.add(entry);
                }
            }
        } catch (IOException exc) {
            if (exc instanceof java.nio.file.AccessDeniedException) {
                throw new IOException("GAME_DATA_ROOT_UNREADABLE", exc);
            }
            throw exc;
        }
        if (count > 0) {
            found.add(new ScoredRoot(dir, count));
        }
        if (count >= GameDataManifest.REQUIRED_ROOTS.length) {
            return;
        }
        List<Path> sorted = new ArrayList<>(directories);
        sorted.sort((a, b) -> a.toString().compareTo(b.toString()));
        for (Path child : sorted) {
            findRoots(selected, child, depth + 1, found, visited);
        }
    }

    private static final class ScoredRoot {
        final Path path;
        final int count;

        ScoredRoot(Path path, int count) {
            this.path = path;
            this.count = count;
        }
    }

    private static final class FileProbe {
        final State state;
        final Reason reason;

        FileProbe(State state, Reason reason) {
            this.state = state;
            this.reason = reason;
        }
    }

    private static FileProbe probeFile(Path root,
                                       GameDataManifest.FileEntry entry)
            throws IOException {
        String rel = entry.path;
        String[] parts = rel.split("/");
        if (parts.length == 0 || parts.length > MAX_REL_DEPTH) {
            return new FileProbe(State.DAMAGED, Reason.UNSAFE);
        }
        Path current = root;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                return new FileProbe(State.DAMAGED, Reason.UNSAFE);
            }
            current = current.resolve(part);
            BasicFileAttributes attrs;
            try {
                attrs = Files.readAttributes(current,
                        BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException exc) {
                return new FileProbe(State.MISSING, Reason.ABSENT);
            } catch (IOException exc) {
                return new FileProbe(State.NOT_CHECKED, Reason.READ_ERROR);
            }
            if (attrs.isSymbolicLink()) {
                return new FileProbe(State.DAMAGED, Reason.UNSAFE);
            }
            boolean last = i == parts.length - 1;
            if (!last) {
                if (!attrs.isDirectory()) {
                    return new FileProbe(State.DAMAGED, Reason.UNSAFE);
                }
            } else if (!attrs.isRegularFile()) {
                return new FileProbe(State.DAMAGED, Reason.UNSAFE);
            }
        }
        long size;
        try {
            size = Files.size(current);
        } catch (IOException exc) {
            return new FileProbe(State.NOT_CHECKED, Reason.READ_ERROR);
        }
        if (size != entry.size) {
            return new FileProbe(State.DAMAGED,
                    size < entry.size ? Reason.SHORT : Reason.SIZE);
        }
        String digest;
        try {
            digest = hashFile(current);
        } catch (IOException exc) {
            return new FileProbe(State.NOT_CHECKED, Reason.READ_ERROR);
        }
        if (!entry.sha256.equals(digest)) {
            String formatError = GameDataManifest.formatError(current, rel);
            if (!formatError.isEmpty() &&
                    !"READ_ERROR".equals(formatError) &&
                    !"UNSAFE".equals(formatError)) {
                return new FileProbe(State.DAMAGED, Reason.HEADER);
            }
            if ("READ_ERROR".equals(formatError)) {
                return new FileProbe(State.NOT_CHECKED, Reason.READ_ERROR);
            }
            if ("UNSAFE".equals(formatError)) {
                return new FileProbe(State.DAMAGED, Reason.UNSAFE);
            }
            return new FileProbe(State.WRONG_VERSION, Reason.HASH);
        }
        return new FileProbe(State.READY, null);
    }

    private static void scanExtras(Path root, Set<String> expected,
                                   Map<Category, int[]> counts,
                                   Map<Category, List<Finding>> findings,
                                   List<String> extraPaths)
            throws IOException {
        long[] seen = new long[]{0L};
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            Path base = root.resolve(rootName);
            if (!Files.exists(base, LinkOption.NOFOLLOW_LINKS) ||
                    Files.isSymbolicLink(base) ||
                    !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            Files.walkFileTree(base, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir,
                                                         BasicFileAttributes attrs)
                        throws IOException {
                    if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                        addExtra(root, rootName, dir, State.DAMAGED,
                                Reason.UNSAFE, counts, findings, extraPaths);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (++seen[0] > MAX_WALK_ENTRIES) {
                        throw new IOException("GAME_DATA_INSPECTION_LIMIT");
                    }
                    if (relative(root, dir).split("/").length > MAX_REL_DEPTH) {
                        throw new IOException("GAME_DATA_INSPECTION_LIMIT");
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file,
                                                 BasicFileAttributes attrs)
                        throws IOException {
                    if (++seen[0] > MAX_WALK_ENTRIES) {
                        throw new IOException("GAME_DATA_INSPECTION_LIMIT");
                    }
                    String rel = relative(root, file);
                    if (attrs.isSymbolicLink() || Files.isSymbolicLink(file)) {
                        addExtra(root, rootName, file, State.DAMAGED,
                                Reason.UNSAFE, counts, findings, extraPaths);
                        return FileVisitResult.CONTINUE;
                    }
                    if (!attrs.isRegularFile()) {
                        addExtra(root, rootName, file, State.DAMAGED,
                                Reason.UNSAFE, counts, findings, extraPaths);
                        return FileVisitResult.CONTINUE;
                    }
                    if (!expected.contains(rel)) {
                        addExtra(root, rootName, file, State.DAMAGED,
                                Reason.EXTRA, counts, findings, extraPaths);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc)
                        throws IOException {
                    addExtra(root, rootName, file, State.NOT_CHECKED,
                            Reason.READ_ERROR, counts, findings,
                            extraPaths);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    private static void addExtra(Path root, String rootName, Path path,
                                 State state, Reason reason,
                                 Map<Category, int[]> counts,
                                 Map<Category, List<Finding>> findings,
                                 List<String> extraPaths) {
        Category category = Category.fromRoot(rootName);
        if (category == null) {
            return;
        }
        String rel = relative(root, path);
        if (state == State.DAMAGED &&
                (reason == Reason.EXTRA || reason == Reason.UNSAFE)) {
            extraPaths.add(rel);
        }
        addFinding(findings.get(category), category, state, reason, rel);
        int[] row = counts.get(category);
        row[6]++;
        if (state == State.NOT_CHECKED) {
            row[4]++;
        } else if (reason != Reason.EXTRA) {
            row[2]++;
        }
    }

    private static void addFinding(List<Finding> out, Category category,
                                   State state, Reason reason, String path) {
        if (out.size() < MAX_FINDINGS_PER_CATEGORY) {
            out.add(new Finding(category, state, reason, path));
        }
    }

    private static Map<Category, int[]> emptyCounts() {
        Map<Category, int[]> out = new LinkedHashMap<>();
        for (Category category : Category.values()) {
            out.put(category, new int[7]);
        }
        return out;
    }

    private static Map<Category, List<Finding>> emptyFindingLists() {
        Map<Category, List<Finding>> out = new LinkedHashMap<>();
        for (Category category : Category.values()) {
            out.put(category, new ArrayList<>());
        }
        return out;
    }

    private static State rowState(int missing, int damaged, int wrongVersion,
                                  int readErrors, int extra) {
        if (readErrors > 0) {
            return State.NOT_CHECKED;
        }
        if (wrongVersion > 0) {
            return State.WRONG_VERSION;
        }
        if (damaged > 0 || extra > 0) {
            return State.DAMAGED;
        }
        if (missing > 0) {
            return State.MISSING;
        }
        return State.READY;
    }

    private static int rank(State state) {
        if (state == State.NOT_CHECKED) {
            return 4;
        }
        if (state == State.WRONG_VERSION) {
            return 3;
        }
        if (state == State.DAMAGED) {
            return 2;
        }
        if (state == State.MISSING) {
            return 1;
        }
        return 0;
    }

    private static State worst(State a, State b) {
        return rank(a) >= rank(b) ? a : b;
    }

    private static String hashFile(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exc) {
            throw new IOException("SHA256_UNAVAILABLE", exc);
        }
        ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
        try (FileChannel channel = FileChannel.open(file,
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            while (true) {
                buffer.clear();
                int read = channel.read(buffer);
                if (read < 0) {
                    break;
                }
                if (read > 0) {
                    buffer.flip();
                    digest.update(buffer);
                }
            }
        }
        byte[] result = digest.digest();
        char[] digits = "0123456789abcdef".toCharArray();
        char[] hex = new char[result.length * 2];
        for (int i = 0; i < result.length; i++) {
            int value = result[i] & 0xff;
            hex[i * 2] = digits[value >>> 4];
            hex[i * 2 + 1] = digits[value & 0x0f];
        }
        return new String(hex);
    }

    private static String relative(Path root, Path path) {
        Path rel = root.relativize(path);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < rel.getNameCount(); i++) {
            if (i > 0) {
                out.append('/');
            }
            out.append(rel.getName(i).toString());
        }
        return out.toString();
    }

    private static boolean isRequiredRoot(String name) {
        for (String root : GameDataManifest.REQUIRED_ROOTS) {
            if (root.equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static String rootPart(String rel) {
        int slash = rel.indexOf('/');
        return slash < 0 ? rel : rel.substring(0, slash);
    }
}
