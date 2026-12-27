package org.loa.companion.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fail-closed validation for an on-device original game folder.
 *
 * Name, locale, patch-chain, storage and MPQ-header checks are pure; one
 * bounded native probe reuses the extractor's own archive chain to read the
 * reported build and a patched entry. The route is ready only after both
 * layers agree and the private copy fingerprint is unchanged.
 */
public final class SourceValidation {
    public static final String FORMAT = "loa-extraction-source/v2";
    public static final String RULES_VERSION = "loa-source-rules/v2";
    public static final int CLIENT_BUILD = TerrainCoverage.TARGET_BUILD;
    public static final int CHAIN_HEAD =
            TerrainCoverage.REQUIRED_DATA_CHAIN_BUILD;
    public static final int MAX_ENTRIES = 20000;
    public static final int MAX_REL_LENGTH = 240;
    public static final int MAX_SOURCE_ROOT_BYTES = 96;
    public static final int HEADER_SCAN_BYTES = 4096;
    public static final int PROBE_MAX_BYTES = 8192;
    public static final long PROBE_TIMEOUT_MS = 120000L;

    public static final String OK = "OK";
    public static final String NO_DATA = "NO_DATA";
    public static final String UNSAFE_ENTRY = "UNSAFE_ENTRY";
    public static final String LIMIT = "LIMIT";
    public static final String CASE_CLASH = "CASE_CLASH";
    public static final String BAD_CASE = "BAD_CASE";
    public static final String MISSING_BASE = "MISSING_BASE";
    public static final String NO_LOCALE = "NO_LOCALE";
    public static final String PICK_LOCALE = "PICK_LOCALE";
    public static final String BAD_LOCALE = "BAD_LOCALE";
    public static final String MISSING_LOCALE = "MISSING_LOCALE";
    public static final String PATCH_UNKNOWN = "PATCH_UNKNOWN";
    public static final String TOO_NEW = "TOO_NEW";
    public static final String MISSING_UPDATE = "MISSING_UPDATE";
    public static final String BAD_HEADER = "BAD_HEADER";
    public static final String PATH_LONG = "PATH_LONG";
    public static final String LOW_SPACE = "LOW_SPACE";
    private static final Pattern LOW_SPACE_DETAIL =
            Pattern.compile("required=([0-9]{1,18}),free=([0-9]{1,18})");
    public static final String PROBE_FAIL = "PROBE_FAIL";
    public static final String BAD_BUILD = "BAD_BUILD";
    public static final String CHANGED = "CHANGED";
    public static final String UNVALIDATED = "UNVALIDATED";
    public static final String ROOT_AMBIGUOUS = "ROOT_AMBIGUOUS";

    private static final List<Integer> PATCH_LIST = Collections.unmodifiableList(
            Arrays.asList(16016, 16048, 16057, 16309, 16357, 16516, 16650,
                    16844, 16965, 17116, 17266, 17325, 17345, 17538, 17645,
                    17688, 17898, 18273));
    private static final Set<Integer> PATCH_SET =
            Collections.unmodifiableSet(new LinkedHashSet<>(PATCH_LIST));
    private static final List<String> LOCALE_LIST =
            Collections.unmodifiableList(Arrays.asList(
                    "enGB", "enUS", "deDE", "esES", "frFR", "koKR",
                    "zhCN", "zhTW", "enCN", "enTW", "esMX", "ruRU"));
    private static final Set<String> LOCALE_SET =
            Collections.unmodifiableSet(new LinkedHashSet<>(LOCALE_LIST));
    private static final List<String> BASE_LIST =
            Collections.unmodifiableList(Arrays.asList(
                    "world.MPQ", "model.MPQ", "misc.MPQ",
                    "expansion1.MPQ", "expansion2.MPQ", "expansion3.MPQ",
                    "expansion4.MPQ"));
    private static final Set<Integer> REPORTED_BUILDS =
            Collections.unmodifiableSet(new LinkedHashSet<>(
                    Collections.singletonList(CHAIN_HEAD)));
    private static final Pattern LOCALE_SHAPE =
            Pattern.compile("[A-Za-z]{2}[A-Za-z]{2}");
    private static final Pattern PROBE_LINE = Pattern.compile(
            "^COMPANION_SOURCE_PROBE v1 status=([a-z_]{1,32}) " +
                    "locale=([A-Za-z-]{1,8}) build=([0-9]{1,6}) " +
                    "opened=([0-9]{1,6}) canary=(ok|no)$");
    private static final Pattern BASE_PATCH = Pattern.compile(
            "^Data/wow-update-base-([0-9]{1,9})\\.MPQ$");
    private static final Pattern CACHE_PATCH = Pattern.compile(
            "^Data/Cache/patch-base-([0-9]{1,9})\\.MPQ$");
    private static final Pattern CANONICAL_POSITIVE =
            Pattern.compile("[1-9][0-9]{0,5}");
    private static final Set<String> SOURCE_STATE_KEYS =
            Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
                    "format", "locale", "build", "target", "fingerprint",
                    "opened", "rules")));

    private SourceValidation() {
    }

    public static List<Integer> patchBuilds() {
        return PATCH_LIST;
    }

    public static List<String> supportedLocales() {
        return LOCALE_LIST;
    }

    public static List<String> baseArchives() {
        return BASE_LIST;
    }

    public static final class Entry {
        public final String rel;
        public final long size;
        public final boolean directory;
        public final boolean regular;
        public final boolean link;
        public final byte[] head;

        public Entry(String rel, long size, boolean directory,
                     boolean regular, boolean link, byte[] head) {
            this.rel = rel;
            this.size = size;
            this.directory = directory;
            this.regular = regular;
            this.link = link;
            this.head = head == null ? null : Arrays.copyOf(head, head.length);
        }

        public static Entry dir(String rel) {
            return new Entry(rel, 0L, true, false, false, null);
        }

        public static Entry file(String rel, long size, byte[] head) {
            return new Entry(rel, size, false, true, false, head);
        }
    }

    public static final class Plan {
        public final String locale;
        public final List<String> archives;
        public final List<String> patchArchives;
        public final long sourceBytes;
        public final int expectedOpened;
        public final List<String> warnings;

        Plan(String locale, List<String> archives,
             List<String> patchArchives, long sourceBytes,
             int expectedOpened, List<String> warnings) {
            this.locale = locale;
            this.archives = Collections.unmodifiableList(
                    new ArrayList<>(archives));
            this.patchArchives = Collections.unmodifiableList(
                    new ArrayList<>(patchArchives));
            this.sourceBytes = sourceBytes;
            this.expectedOpened = expectedOpened;
            this.warnings = Collections.unmodifiableList(
                    new ArrayList<>(warnings));
        }

        /**
         * The most that generating takes up at one time: just before the new
         * set goes live there are the copied game files, the generated set
         * and its verified copy. Then the first two are removed.
         */
        public long requiredFreeBytes() {
            return sourceBytes + 2L * ExtractionStorage.GENERATED_SET_BYTES +
                    ExtractionStorage.MIN_FREE_BYTES;
        }

        /** The same, less what an interrupted run has left for this one. */
        public long requiredFreeBytes(long presentBytes) {
            return Math.max(ExtractionStorage.MIN_FREE_BYTES,
                    requiredFreeBytes() - Math.max(0L, presentBytes));
        }

        public String summary(long freeBytes, long presentBytes) {
            StringBuilder out = new StringBuilder();
            out.append("Client target: ").append(CLIENT_BUILD)
                    .append(" (expected data chain ").append(CHAIN_HEAD)
                    .append(")")
                    .append("\nLocale: ").append(locale)
                    .append("\nArchives to copy: ")
                    .append(archives.size())
                    .append(" (").append(patchArchives.size())
                    .append(" patch archives)");
            out.append("\nSource copy: ")
                    .append(ExtractionProgress.formatBytes(sourceBytes));
            out.append("\nMinimum free to start: ")
                    .append(ExtractionProgress.formatBytes(
                            requiredFreeBytes(presentBytes)))
                    .append(presentBytes > 0L ?
                            " (part of the work is already there)" :
                            " (source copy, about " +
                            ExtractionProgress.formatBytes(2L *
                                    ExtractionStorage.GENERATED_SET_BYTES) +
                            " for the generated data and its verified copy, " +
                            ExtractionProgress.formatBytes(
                                    ExtractionStorage.MIN_FREE_BYTES) +
                            " safety reserve)");
            if (freeBytes >= 0L) {
                out.append("\nFree space now: ")
                        .append(ExtractionProgress.formatBytes(freeBytes));
            }
            out.append("\nAbout ").append(ExtractionProgress.formatBytes(
                            ExtractionStorage.GENERATED_SET_BYTES))
                    .append(" stay in use afterwards; the rest is freed. " +
                    "Free space is checked again during extraction and " +
                    "before staging; if it runs low, free space and retry " +
                    "while keeping completed work.");
            out.append("\nOne-time extraction; use a charger and keep the " +
                    "phone cool. It runs in the background and resumes " +
                    "after interruption.");
            for (String warning : warnings) {
                out.append("\nNote: ").append(warning);
            }
            return out.toString();
        }
    }

    public static final class Result {
        public final String code;
        public final String detail;
        public final Plan plan;
        public final int dataChainBuild;
        public final String fingerprint;
        public final List<String> localeOptions;

        Result(String code, String detail, Plan plan, int dataChainBuild,
               String fingerprint, List<String> localeOptions) {
            this.code = code == null ? "" : code;
            this.detail = detail == null ? "" : detail;
            this.plan = plan;
            this.dataChainBuild = dataChainBuild;
            this.fingerprint = fingerprint == null ? "" : fingerprint;
            this.localeOptions = localeOptions == null ?
                    Collections.emptyList() :
                    Collections.unmodifiableList(
                            new ArrayList<>(localeOptions));
        }

        public boolean ok() {
            return OK.equals(code) && plan != null &&
                    dataChainBuild == CHAIN_HEAD &&
                    fingerprint.matches("[0-9a-f]{64}");
        }

        public String reason() {
            if (ok()) {
                return "OK";
            }
            StringBuilder out = new StringBuilder(
                    "EXTRACTION_SOURCE_VALIDATION_FAILED status=")
                    .append(code);
            if (!detail.isEmpty()) {
                out.append(" detail=").append(detail);
            }
            return out.toString();
        }

        public String describe() {
            if (!ok()) {
                return userMessage();
            }
            StringBuilder out = new StringBuilder();
            out.append("Validated original MoP 5.4.8 folder");
            out.append("\nClient target: ").append(CLIENT_BUILD)
                    .append("\nVerified data chain: ").append(dataChainBuild)
                    .append("\nLocale: ").append(plan.locale)
                    .append("\nPatch archives: ")
                    .append(plan.patchArchives.size())
                    .append("\nSource copy: ")
                    .append(ExtractionProgress.formatBytes(
                            plan.sourceBytes));
            return out.toString();
        }

        public String userMessage() {
            if (OK.equals(code)) {
                return "";
            }
            if (NO_DATA.equals(code)) {
                return "Choose the folder that contains Data (the folder " +
                        "with world.MPQ and the locale folders), or its " +
                        "parent folder.";
            }
            if (ROOT_AMBIGUOUS.equals(code)) {
                return "The selected folder contains more than one game " +
                        "folder. Select the one folder that contains Data.";
            }
            if (PICK_LOCALE.equals(code)) {
                return "Several languages were found. Choose one language " +
                        "to extract.";
            }
            if (BAD_LOCALE.equals(code)) {
                return "This language is not supported by the on-phone " +
                        "extractors. Supported: " +
                        String.join(", ", LOCALE_LIST) + ".";
            }
            if (NO_LOCALE.equals(code) || MISSING_LOCALE.equals(code)) {
                return "The Data folder is missing its locale archive " +
                        "(for example Data/enUS/locale-enUS.MPQ). Repair the " +
                        "game folder and try again.";
            }
            if (MISSING_BASE.equals(code)) {
                return "A required game archive is missing (" +
                        (detail.isEmpty() ? "MPQ" : detail) +
                        "). Repair the game folder and try again.";
            }
            if (MISSING_UPDATE.equals(code)) {
                return "This game folder is incomplete. Missing update " +
                        "files: " + detail + ". Without them maps and game " +
                        "tables are outdated or have gaps. Use a complete " +
                        "5.4.8 game folder.";
            }
            if (PATCH_UNKNOWN.equals(code)) {
                return "An unrecognized patch archive was found (" +
                        (detail.isEmpty() ? "patch" : detail) +
                        "). Use an unmodified MoP 5.4.8 folder.";
            }
            if (TOO_NEW.equals(code)) {
                return "This folder has a patch archive newer than the MoP " +
                        "5.4.8 data chain (build 18273). Use the original " +
                        "5.4.8 (client build 18414) game folder.";
            }
            if (BAD_CASE.equals(code)) {
                return "A game file uses unexpected capitalisation (" +
                        (detail.isEmpty() ? "file" : detail) +
                        "). Restore canonical names from the original " +
                        "folder.";
            }
            if (CASE_CLASH.equals(code)) {
                return "Files differing only by letter case were found (" +
                        (detail.isEmpty() ? "file" : detail) +
                        "). Keep one canonical copy.";
            }
            if (UNSAFE_ENTRY.equals(code)) {
                return "The selected folder contains a link, special file " +
                        "or unsafe path. Select a normal folder with regular " +
                        "files only.";
            }
            if (LIMIT.equals(code)) {
                return "The selected folder has too many files to inspect " +
                        "safely. Select the folder that contains Data.";
            }
            if (BAD_HEADER.equals(code)) {
                return "A game archive is damaged or incomplete (" +
                        (detail.isEmpty() ? "MPQ" : detail) +
                        "). Repair or copy the game folder again.";
            }
            if (PATH_LONG.equals(code)) {
                return "The app-private path is too long for the bundled " +
                        "extractors. Use the standard app storage location.";
            }
            if (LOW_SPACE.equals(code)) {
                return "Not enough free storage to generate the game data" +
                        lowSpaceNumbers(detail) + ". Most of it is freed " +
                        "again at the end. Free space and try again; " +
                        "originals were not changed.";
            }
            if (BAD_BUILD.equals(code)) {
                return "The data files report build " +
                        (detail.isEmpty() ? "unknown" : detail) +
                        ", but this extractor requires the MoP 5.4.8 " +
                        "data chain (18273); the client target (18414) " +
                        "and data-chain build are different. Use an " +
                        "unmodified original MoP 5.4.8 folder.";
            }
            if (CHANGED.equals(code)) {
                return "Game files changed while they were being checked. " +
                        "Close other apps using the folder and try again.";
            }
            if (PROBE_FAIL.equals(code)) {
                SourceProblem problem = SourceProblem.in(detail);
                if (problem != null) {
                    return problem.text();
                }
                return "The archive chain could not be read by the bundled " +
                        "extractor (" +
                        (detail.isEmpty() ? "probe failed" : detail) +
                        "). Repair the game folder and try again.";
            }
            if (UNVALIDATED.equals(code)) {
                return "The imported game folder was not validated. Select " +
                        "the original folder and prepare it again.";
            }
            return "The original game folder could not be validated (" +
                    code + "). Check the files and try again.";
        }
    }

    public static final class TreeScan {
        public final List<Entry> entries;
        private final Map<String, String> docIds;
        private final Map<String, Long> modifieds;
        public final String rootRel;
        public final String code;
        public final String detail;

        TreeScan(List<Entry> entries, Map<String, String> docIds) {
            this(entries, docIds, Collections.emptyMap(), "", OK, "");
        }

        TreeScan(List<Entry> entries, Map<String, String> docIds,
                 String rootRel, String code, String detail) {
            this(entries, docIds, Collections.emptyMap(), rootRel, code,
                    detail);
        }

        TreeScan(List<Entry> entries, Map<String, String> docIds,
                 Map<String, Long> modifieds, String rootRel, String code,
                 String detail) {
            this.entries = Collections.unmodifiableList(
                    new ArrayList<>(entries));
            this.docIds = Collections.unmodifiableMap(
                    new LinkedHashMap<>(docIds));
            this.modifieds = Collections.unmodifiableMap(
                    new LinkedHashMap<>(modifieds));
            this.rootRel = rootRel == null ? "" : rootRel;
            this.code = code == null ? OK : code;
            this.detail = detail == null ? "" : detail;
        }

        public String docId(String rel) {
            return docIds.get(rel);
        }

        public long modified(String rel) {
            Long value = modifieds.get(rel);
            return value == null ? -1L : value.longValue();
        }

        public Entry entry(String rel) {
            for (Entry entry : entries) {
                if (entry.rel.equals(rel)) {
                    return entry;
                }
            }
            return null;
        }
    }

    public static boolean selectionUnchanged(TreeScan before, TreeScan after,
                                             List<String> archives) {
        return selectionUnchanged(before, after, archives,
                Collections.emptyMap());
    }

    public static boolean selectionUnchanged(TreeScan before, TreeScan after,
                                             List<String> archives,
                                             Map<String, Long> copiedSizes) {
        if (before == null || after == null || archives == null ||
                !before.code.equals(after.code) ||
                !before.rootRel.equals(after.rootRel)) {
            return false;
        }
        for (String rel : archives) {
            Entry first = before.entry(rel);
            Entry second = after.entry(rel);
            if (first == null || second == null ||
                    first.directory != second.directory ||
                    first.regular != second.regular ||
                    first.link != second.link) {
                return false;
            }
            boolean firstKnown = first.size >= 0L;
            boolean secondKnown = second.size >= 0L;
            if (firstKnown != secondKnown) {
                Long copied = copiedSizes == null ? null :
                        copiedSizes.get(rel);
                if (firstKnown || copied == null ||
                        copied.longValue() != second.size) {
                    return false;
                }
            } else if (firstKnown && first.size != second.size) {
                return false;
            }
            String firstId = before.docId(rel);
            String secondId = after.docId(rel);
            if (firstId == null || !firstId.equals(secondId)) {
                return false;
            }
            long firstMod = before.modified(rel);
            long secondMod = after.modified(rel);
            if (firstMod > 0L && secondMod > 0L &&
                    firstMod != secondMod) {
                return false;
            }
            if (first.head == null) {
                if (second.head != null) {
                    return false;
                }
            } else if (second.head == null ||
                    !Arrays.equals(first.head, second.head)) {
                return false;
            }
        }
        return true;
    }

    public static Result preflight(TreeScan scan, String chosenLocale) {
        if (scan == null) {
            return fail(NO_DATA, "", null);
        }
        if (!OK.equals(scan.code)) {
            return fail(scan.code, scan.detail, null);
        }
        return preflight(scan.entries, chosenLocale);
    }

    public static final class Probe {
        public final String status;
        public final String locale;
        public final int build;
        public final int opened;
        public final boolean canaryOk;
        /** The first bad file that the extractor names, or null. */
        final SourceProblem problem;

        Probe(String status, String locale, int build, int opened,
              boolean canaryOk) {
            this(status, locale, build, opened, canaryOk, null);
        }

        Probe(String status, String locale, int build, int opened,
              boolean canaryOk, SourceProblem problem) {
            this.problem = problem;
            this.status = status == null ? "" : status;
            this.locale = locale == null ? "" : locale;
            this.build = build;
            this.opened = opened;
            this.canaryOk = canaryOk;
        }

        public boolean ok() {
            return "ok".equals(status) && canaryOk && build > 0;
        }
    }

    public static final class Verification {
        public final String locale;
        public final int dataChainBuild;
        public final String fingerprint;

        Verification(String locale, int dataChainBuild,
                     String fingerprint) {
            this.locale = locale;
            this.dataChainBuild = dataChainBuild;
            this.fingerprint = fingerprint;
        }
    }

    private static final class Stored {
        final String locale;
        final int dataChainBuild;
        final String fingerprint;
        final int opened;
        final String rules;

        Stored(String locale, int dataChainBuild, String fingerprint,
               int opened, String rules) {
            this.locale = locale;
            this.dataChainBuild = dataChainBuild;
            this.fingerprint = fingerprint;
            this.opened = opened;
            this.rules = rules;
        }
    }

    public static Result preflight(List<Entry> entries, String chosenLocale) {
        List<Entry> items = entries == null ?
                Collections.emptyList() : entries;
        if (items.size() > MAX_ENTRIES) {
            return fail(LIMIT, "too many entries", null);
        }
        Map<String, Entry> exact = new LinkedHashMap<>();
        Map<String, String> folded = new LinkedHashMap<>();
        for (Entry entry : items) {
            if (entry == null || entry.rel == null) {
                return fail(UNSAFE_ENTRY, "missing entry", null);
            }
            String rel = entry.rel;
            if (rel.isEmpty() || rel.length() > MAX_REL_LENGTH ||
                    rel.startsWith("/") || rel.endsWith("/") ||
                    rel.indexOf('\\') >= 0 || rel.indexOf('\0') >= 0 ||
                    hasUnsafeSegment(rel)) {
                return fail(UNSAFE_ENTRY, "unsafe name", null);
            }
            if (entry.link) {
                return fail(UNSAFE_ENTRY, rel, null);
            }
            if (!entry.directory && (!entry.regular || entry.size < 0L)) {
                return fail(UNSAFE_ENTRY, rel, null);
            }
            if (exact.put(rel, entry) != null) {
                return fail(CASE_CLASH, rel, null);
            }
            String lower = rel.toLowerCase(Locale.ROOT);
            String previous = folded.put(lower, rel);
            if (previous != null && !previous.equals(rel)) {
                return fail(CASE_CLASH, rel, null);
            }
        }
        if (!hasData(items)) {
            return fail(NO_DATA, "", null);
        }
        for (Entry entry : items) {
            if (entry.rel.equalsIgnoreCase("Data")) {
                if (!entry.rel.equals("Data")) {
                    return fail(BAD_CASE, entry.rel, null);
                }
            } else if (entry.rel.length() > 5 &&
                    entry.rel.regionMatches(true, 0, "Data/", 0, 5) &&
                    !entry.rel.startsWith("Data/")) {
                return fail(BAD_CASE, "Data", null);
            }
        }

        LocaleChoice choice = chooseLocale(items, chosenLocale);
        if (choice.failure != null) {
            return choice.failure;
        }
        String locale = choice.locale;

        List<String> archives = new ArrayList<>();
        Map<String, Entry> planned = new LinkedHashMap<>();
        for (String base : BASE_LIST) {
            String rel = "Data/" + base;
            Entry entry = exact.get(rel);
            if (entry == null) {
                String actual = folded.get(rel.toLowerCase(Locale.ROOT));
                if (actual != null) {
                    return fail(BAD_CASE, rel, null);
                }
                return fail(MISSING_BASE, base, null);
            }
            if (entry.directory || !entry.regular) {
                return fail(UNSAFE_ENTRY, rel, null);
            }
            archives.add(rel);
            planned.put(rel, entry);
        }
        String localeBase = "Data/" + locale + "/locale-" + locale + ".MPQ";
        Entry localeEntry = exact.get(localeBase);
        if (localeEntry == null) {
            String actual = folded.get(localeBase.toLowerCase(Locale.ROOT));
            if (actual != null) {
                return fail(BAD_CASE, localeBase, null);
            }
            return fail(MISSING_LOCALE, locale, null);
        }
        archives.add(localeBase);
        planned.put(localeBase, localeEntry);

        List<String> warnings = new ArrayList<>();
        Set<String> patchNames = new TreeSet<>();
        List<String> patchArchives = new ArrayList<>();
        String dataRoot = "Data/";
        String localePrefix = "Data/" + locale + "/";
        String cacheRoot = "Data/Cache/";
        String cacheLocalePrefix = "Data/Cache/" + locale + "/";
        for (Entry entry : items) {
            if (entry.directory) {
                continue;
            }
            String rel = entry.rel;
            if (!rel.startsWith(dataRoot)) {
                continue;
            }
            if (planned.containsKey(rel)) {
                continue;
            }
            boolean patchShape = false;
            Integer patchBuild = null;
            if (rel.startsWith(localePrefix)) {
                String name = rel.substring(localePrefix.length());
                if (name.indexOf('/') < 0) {
                    String localPatch = "wow-update-" + locale + "-";
                    if (name.startsWith(localPatch) &&
                            name.endsWith(".MPQ")) {
                        patchShape = true;
                        patchBuild = parseBuild(name.substring(
                                localPatch.length(), name.length() - 4));
                    } else if (name.toLowerCase(Locale.ROOT).startsWith(
                            localPatch.toLowerCase(Locale.ROOT)) &&
                            name.toLowerCase(Locale.ROOT).endsWith(".mpq")) {
                        return fail(BAD_CASE, rel, null);
                    } else {
                        addWarning(warnings, "ignored " + name);
                    }
                }
            } else if (rel.startsWith(cacheLocalePrefix)) {
                String name = rel.substring(cacheLocalePrefix.length());
                if (name.indexOf('/') < 0) {
                    String localPatch = "patch-" + locale + "-";
                    if (name.startsWith(localPatch) &&
                            name.endsWith(".MPQ")) {
                        patchShape = true;
                        patchBuild = parseBuild(name.substring(
                                localPatch.length(), name.length() - 4));
                    } else if (name.toLowerCase(Locale.ROOT).startsWith(
                            localPatch.toLowerCase(Locale.ROOT)) &&
                            name.toLowerCase(Locale.ROOT).endsWith(".mpq")) {
                        return fail(BAD_CASE, rel, null);
                    } else {
                        addWarning(warnings, "ignored " + name);
                    }
                }
            } else if (rel.startsWith(cacheRoot)) {
                String name = rel.substring(cacheRoot.length());
                if (name.indexOf('/') < 0) {
                    Matcher match = CACHE_PATCH.matcher(rel);
                    if (match.matches()) {
                        patchShape = true;
                        patchBuild = parseBuild(match.group(1));
                    } else if (name.toLowerCase(Locale.ROOT).startsWith(
                            "patch-base-") &&
                            name.toLowerCase(Locale.ROOT).endsWith(".mpq")) {
                        return fail(BAD_CASE, rel, null);
                    } else {
                        addWarning(warnings, "ignored " + name);
                    }
                }
            } else if (rel.startsWith(dataRoot)) {
                String name = rel.substring(dataRoot.length());
                if (name.indexOf('/') < 0) {
                    Matcher match = BASE_PATCH.matcher(rel);
                    if (match.matches()) {
                        patchShape = true;
                        patchBuild = parseBuild(match.group(1));
                    } else if (name.toLowerCase(Locale.ROOT).startsWith(
                            "wow-update-base-") &&
                            name.toLowerCase(Locale.ROOT).endsWith(".mpq")) {
                        return fail(BAD_CASE, rel, null);
                    } else if (!name.equalsIgnoreCase("Cache")) {
                        addWarning(warnings, "ignored " + name);
                    }
                }
            }
            if (!patchShape) {
                continue;
            }
            if (patchBuild == null) {
                return fail(PATCH_UNKNOWN, rel, null);
            }
            if (patchBuild > CHAIN_HEAD) {
                return fail(TOO_NEW, String.valueOf(patchBuild), null);
            }
            if (!PATCH_SET.contains(patchBuild)) {
                return fail(PATCH_UNKNOWN, rel, null);
            }
            if (!patchNames.add(rel)) {
                return fail(CASE_CLASH, rel, null);
            }
            Entry patchEntry = exact.get(rel);
            if (patchEntry == null || patchEntry.directory ||
                    !patchEntry.regular) {
                return fail(UNSAFE_ENTRY, rel, null);
            }
            patchArchives.add(rel);
            planned.put(rel, patchEntry);
        }
        // A gap in the updates is no error for the extractors, they take the
        // older file. Both originals seen so far have every update, even those
        // without contents. Not Data/Cache: the client fills that itself.
        List<String> missing = new ArrayList<>();
        for (int build : PATCH_LIST) {
            for (String name : Arrays.asList(
                    dataRoot + "wow-update-base-" + build + ".MPQ",
                    localePrefix + "wow-update-" + locale + "-" + build +
                            ".MPQ")) {
                if (!patchNames.contains(name)) {
                    missing.add(name);
                }
            }
        }
        if (!missing.isEmpty()) {
            return fail(MISSING_UPDATE, missing.size() + " of " +
                    2 * PATCH_LIST.size() + ", " + String.join(", ",
                    missing.subList(0, Math.min(2, missing.size()))) +
                    (missing.size() > 2 ? " and others" : ""), null);
        }
        Collections.sort(patchArchives);
        archives.addAll(patchArchives);

        long sourceBytes = 0L;
        for (String rel : archives) {
            Entry entry = planned.get(rel);
            if (entry == null || !validMpqHeader(entry.head, entry.size)) {
                return fail(BAD_HEADER, rel, null);
            }
            if (entry.size > Long.MAX_VALUE - sourceBytes) {
                return fail(LIMIT, "source size", null);
            }
            sourceBytes += entry.size;
        }
        Plan plan = new Plan(locale, archives, patchArchives, sourceBytes,
                8 + patchArchives.size(), warnings);
        return new Result(OK, "", plan, 0, "", Collections.emptyList());
    }

    private static final class LocaleChoice {
        final String locale;
        final Result failure;

        LocaleChoice(String locale, Result failure) {
            this.locale = locale;
            this.failure = failure;
        }
    }

    private static LocaleChoice chooseLocale(List<Entry> items,
                                             String chosenLocale) {
        if (chosenLocale != null && !chosenLocale.isEmpty()) {
            if (!LOCALE_SET.contains(chosenLocale)) {
                return new LocaleChoice(null,
                        fail(BAD_LOCALE, chosenLocale, null));
            }
            String expected = "Data/" + chosenLocale + "/locale-" +
                    chosenLocale + ".MPQ";
            boolean exact = false;
            boolean folded = false;
            for (Entry entry : items) {
                if (entry.directory) {
                    continue;
                }
                if (entry.rel.equals(expected)) {
                    exact = true;
                } else if (entry.rel.equalsIgnoreCase(expected)) {
                    folded = true;
                }
            }
            if (exact) {
                return new LocaleChoice(chosenLocale, null);
            }
            if (folded) {
                return new LocaleChoice(null, fail(BAD_CASE, expected, null));
            }
            return new LocaleChoice(null,
                    fail(MISSING_LOCALE, chosenLocale, null));
        }
        List<String> found = new ArrayList<>();
        List<String> badCase = new ArrayList<>();
        List<String> unsupported = new ArrayList<>();
        for (String locale : LOCALE_LIST) {
            String expected = "Data/" + locale + "/locale-" + locale + ".MPQ";
            boolean exact = false;
            boolean folded = false;
            for (Entry entry : items) {
                if (entry.directory) {
                    continue;
                }
                if (entry.rel.equals(expected)) {
                    exact = true;
                    break;
                }
                if (entry.rel.equalsIgnoreCase(expected)) {
                    folded = true;
                }
            }
            if (exact) {
                found.add(locale);
            } else if (folded) {
                badCase.add(locale);
            }
        }
        if (found.size() > 1) {
            return new LocaleChoice(null,
                    fail(PICK_LOCALE, "", found));
        }
        if (found.size() == 1) {
            if (!badCase.isEmpty()) {
                return new LocaleChoice(null,
                        fail(BAD_CASE, "Data/" + badCase.get(0) + "/locale-" +
                                badCase.get(0) + ".MPQ", null));
            }
            return new LocaleChoice(found.get(0), null);
        }
        if (!badCase.isEmpty()) {
            return new LocaleChoice(null,
                    fail(BAD_CASE, "Data/" + badCase.get(0) + "/locale-" +
                            badCase.get(0) + ".MPQ", null));
        }
        for (Entry entry : items) {
            if (entry.directory) {
                continue;
            }
            String[] parts = entry.rel.split("/");
            if (parts.length == 3 && parts[0].equals("Data") &&
                    LOCALE_SHAPE.matcher(parts[1]).matches() &&
                    parts[2].equalsIgnoreCase(
                            "locale-" + parts[1] + ".MPQ") &&
                    !LOCALE_SET.contains(parts[1]) &&
                    !unsupported.contains(parts[1])) {
                unsupported.add(parts[1]);
            }
        }
        if (!unsupported.isEmpty()) {
            Collections.sort(unsupported);
            return new LocaleChoice(null,
                    fail(BAD_LOCALE, String.join(",", unsupported), null));
        }
        return new LocaleChoice(null, fail(NO_LOCALE, "", null));
    }

    private static boolean hasData(List<Entry> entries) {
        for (Entry entry : entries) {
            String rel = entry.rel;
            if (rel.equalsIgnoreCase("Data") ||
                    (rel.length() > 5 &&
                     rel.regionMatches(true, 0, "Data/", 0, 5))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasUnsafeSegment(String rel) {
        String[] parts = rel.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part) ||
                    part.length() > 255) {
                return true;
            }
            for (int i = 0; i < part.length(); i++) {
                char ch = part.charAt(i);
                if (ch < 0x20 || ch == 0x7f) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Integer parseBuild(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 9) {
            return null;
        }
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch < '0' || ch > '9') {
                return null;
            }
        }
        long value = Long.parseLong(raw);
        if (value <= 0L || value > Integer.MAX_VALUE ||
                !raw.equals(String.valueOf(value))) {
            return null;
        }
        return (int) value;
    }

    private static void addWarning(List<String> warnings, String text) {
        if (warnings.size() >= 8) {
            return;
        }
        if (text.length() > 80) {
            text = text.substring(0, 80);
        }
        warnings.add(text);
    }

    private static Result fail(String code, String detail,
                               List<String> localeOptions) {
        return new Result(code, detail, null, 0, "",
                localeOptions == null ?
                        Collections.emptyList() : localeOptions);
    }

    public static boolean validMpqHeader(byte[] head, long fileSize) {
        if (head == null || fileSize < 32L || head.length < 32) {
            return false;
        }
        int scanLimit = Math.min(head.length, HEADER_SCAN_BYTES);
        boolean followedUserData = false;
        int pos = 0;
        while (pos + 32 <= scanLimit && pos <= HEADER_SCAN_BYTES - 32) {
            if (pos + 32 > fileSize) {
                break;
            }
            if (magicAt(head, pos, 0x1A51504D)) {
                return validHeaderAt(head, pos, fileSize);
            }
            if (!followedUserData &&
                    magicAt(head, pos, 0x1B51504D) &&
                    pos + 16 <= head.length) {
                followedUserData = true;
                long headerOffs = u32(head, pos + 8);
                long headerPos = pos + headerOffs;
                if (headerOffs > 0) {
                    if (headerPos > HEADER_SCAN_BYTES - 32 ||
                            headerPos + 32 > head.length ||
                            headerPos + 32 > fileSize) {
                        return false;
                    }
                    pos = (int) headerPos;
                    continue;
                }
            }
            pos += 512;
        }
        return false;
    }

    private static boolean validHeaderAt(byte[] head, int pos, long fileSize) {
        if (pos < 0 || pos + 32 > head.length || pos + 32 > fileSize) {
            return false;
        }
        long headerSize = u32(head, pos + 4);
        long archiveSize32 = u32(head, pos + 8);
        long formatVersion = u16(head, pos + 12);
        long sectorShift = u16(head, pos + 14);
        long hashPos = u32(head, pos + 16);
        long blockPos = u32(head, pos + 20);
        long hashCount = u32(head, pos + 24);
        long blockCount = u32(head, pos + 28);
        long available = fileSize - pos;
        if (formatVersion > 3L || sectorShift > 10L ||
                headerSize < 32L || headerSize > HEADER_SCAN_BYTES ||
                headerSize > available ||
                hashCount <= 0L || blockCount <= 0L ||
                hashCount > (1L << 20) || blockCount > (1L << 24) ||
                (hashCount & (hashCount - 1L)) != 0L) {
            return false;
        }
        long minimumHeader = formatVersion == 0L ? 32L :
                formatVersion == 1L ? 44L :
                        formatVersion == 2L ? 44L : 208L;
        if (headerSize < minimumHeader) {
            return false;
        }
        long hashPos64 = hashPos;
        long blockPos64 = blockPos;
        long hiBlockPos64 = 0L;
        if (formatVersion >= 1L) {
            if (headerSize < 44L || pos + 44L > head.length ||
                    pos + 44L > fileSize) {
                return false;
            }
            hiBlockPos64 = u64(head, pos + 32);
            long hashHi = u16(head, pos + 40);
            long blockHi = u16(head, pos + 42);
            hashPos64 = (hashHi << 32) | hashPos;
            blockPos64 = (blockHi << 32) | blockPos;
        }
        long hashExpanded = hashCount * 16L;
        long blockExpanded = blockCount * 16L;
        long hashStored;
        long blockStored;
        long hiBlockStored = 0L;
        long hetPos64 = 0L;
        long betPos64 = 0L;
        long hetStored = 0L;
        long betStored = 0L;
        long archiveBound;
        boolean wrappedArchive = false;
        if (formatVersion == 0L) {
            archiveBound = available;
            hashStored = hashExpanded;
            blockStored = blockExpanded;
            hiBlockPos64 = 0L;
        } else if (formatVersion >= 3L) {
            if (headerSize < 208L || pos + 208L > head.length ||
                    pos + 208L > fileSize) {
                return false;
            }
            archiveBound = u64(head, pos + 44);
            if (archiveBound <= 0L || archiveBound > available) {
                return false;
            }
            betPos64 = u64(head, pos + 52);
            hetPos64 = u64(head, pos + 60);
            hashStored = u64(head, pos + 68);
            blockStored = u64(head, pos + 76);
            hiBlockStored = u64(head, pos + 84);
            hetStored = u64(head, pos + 92);
            betStored = u64(head, pos + 100);
        } else if (formatVersion == 2L && headerSize >= 68L) {
            if (pos + 68L > head.length || pos + 68L > fileSize) {
                return false;
            }
            archiveBound = u64(head, pos + 44);
            if (archiveBound <= 0L || archiveBound > available) {
                return false;
            }
            betPos64 = u64(head, pos + 52);
            hetPos64 = u64(head, pos + 60);
            if ((hetPos64 == 0L) != (betPos64 == 0L)) {
                return false;
            }
            if (!tablePair(hetPos64, betPos64, hashPos64, archiveBound)) {
                return false;
            }
            if (hetPos64 != 0L) {
                hetStored = betPos64 - hetPos64;
                betStored = hashPos64 - betPos64;
            }
            hashStored = blockPos64 - hashPos64;
            if (hiBlockPos64 != 0L) {
                if (hiBlockPos64 <= blockPos64) {
                    return false;
                }
                blockStored = hiBlockPos64 - blockPos64;
                hiBlockStored = archiveBound - hiBlockPos64;
            } else {
                blockStored = archiveBound - blockPos64;
            }
        } else {
            archiveBound = archiveSize32;
            if (archiveBound <= 0L || archiveBound > available ||
                    archiveBound < blockPos64) {
                if (available >= (1L << 32)) {
                    archiveBound = available;
                    wrappedArchive = true;
                } else {
                    return false;
                }
            }
            hashStored = blockPos64 - hashPos64;
            if (hiBlockPos64 != 0L) {
                if (hiBlockPos64 <= blockPos64) {
                    return false;
                }
                blockStored = hiBlockPos64 - blockPos64;
                hiBlockStored = archiveBound - hiBlockPos64;
            } else {
                long gap = archiveBound - blockPos64;
                blockStored = wrappedArchive ?
                        Math.min(gap, blockExpanded) : gap;
            }
        }
        if (hashStored <= 0L || hashStored > hashExpanded ||
                blockStored <= 0L || blockStored > blockExpanded ||
                hashPos64 < headerSize || blockPos64 < headerSize ||
                !fits(archiveBound, hashPos64, hashStored) ||
                !fits(archiveBound, blockPos64, blockStored)) {
            return false;
        }
        long hiExpected = blockCount * 2L;
        if (hiBlockPos64 != 0L) {
            if (hiBlockStored != hiExpected ||
                    hiBlockPos64 < headerSize ||
                    !fits(archiveBound, hiBlockPos64, hiExpected)) {
                return false;
            }
        } else if (hiBlockStored != 0L) {
            return false;
        }
        if (formatVersion >= 3L) {
            if ((hetPos64 == 0L) != (betPos64 == 0L)) {
                return false;
            }
            if (hetPos64 == 0L) {
                if (hetStored != 0L || betStored != 0L) {
                    return false;
                }
            } else if (hetStored <= 12L || betStored <= 12L ||
                    hetPos64 < headerSize || betPos64 < headerSize ||
                    !fits(archiveBound, hetPos64, hetStored) ||
                    !fits(archiveBound, betPos64, betStored)) {
                return false;
            }
        } else if (formatVersion == 2L && headerSize >= 68L &&
                hetPos64 != 0L) {
            if (hetStored <= 12L || betStored <= 12L ||
                    hetPos64 < headerSize || betPos64 < headerSize ||
                    !fits(archiveBound, hetPos64, hetStored) ||
                    !fits(archiveBound, betPos64, betStored)) {
                return false;
            }
        }
        long[] positions = new long[5];
        long[] sizes = new long[5];
        int count = 0;
        positions[count] = hashPos64;
        sizes[count++] = hashStored;
        positions[count] = blockPos64;
        sizes[count++] = blockStored;
        if (hiBlockPos64 != 0L) {
            positions[count] = hiBlockPos64;
            sizes[count++] = hiExpected;
        }
        if (hetPos64 != 0L) {
            positions[count] = hetPos64;
            sizes[count++] = hetStored;
            positions[count] = betPos64;
            sizes[count++] = betStored;
        }
        for (int i = 0; i < count; i++) {
            for (int j = i + 1; j < count; j++) {
                if (overlaps(positions[i], sizes[i], positions[j], sizes[j])) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean tablePair(long hetPos64, long betPos64,
                                     long hashPos64, long bound) {
        if (hetPos64 == 0L && betPos64 == 0L) {
            return true;
        }
        if (hetPos64 <= 0L || betPos64 <= 0L ||
                hetPos64 >= betPos64 || betPos64 >= hashPos64 ||
                hashPos64 > bound) {
            return false;
        }
        return true;
    }

    private static boolean overlaps(long aPos, long aSize,
                                    long bPos, long bSize) {
        return aSize > 0L && bSize > 0L &&
                aPos < bPos + bSize && bPos < aPos + aSize;
    }

    private static boolean fits(long available, long offset, long length) {
        return offset >= 0L && length >= 0L && offset <= available &&
                length <= available - offset;
    }

    private static boolean magicAt(byte[] data, int pos, int magic) {
        return (data[pos] & 0xFF) == (magic & 0xFF) &&
                (data[pos + 1] & 0xFF) == ((magic >>> 8) & 0xFF) &&
                (data[pos + 2] & 0xFF) == ((magic >>> 16) & 0xFF) &&
                (data[pos + 3] & 0xFF) == ((magic >>> 24) & 0xFF);
    }

    private static long u16(byte[] data, int pos) {
        return (data[pos] & 0xFFL) | ((data[pos + 1] & 0xFFL) << 8);
    }

    private static long u32(byte[] data, int pos) {
        return (data[pos] & 0xFFL) |
                ((data[pos + 1] & 0xFFL) << 8) |
                ((data[pos + 2] & 0xFFL) << 16) |
                ((data[pos + 3] & 0xFFL) << 24);
    }

    private static long u64(byte[] data, int pos) {
        return u32(data, pos) | (u32(data, pos + 4) << 32);
    }

    public static Result validatePrivateRoot(Path root, String locale)
            throws IOException {
        if (root == null) {
            return fail(UNSAFE_ENTRY, "root", null);
        }
        String pathText = root.toAbsolutePath().normalize().toString();
        if (pathText.getBytes(StandardCharsets.UTF_8).length >
                MAX_SOURCE_ROOT_BYTES) {
            return fail(PATH_LONG, "", null);
        }
        if (Files.isSymbolicLink(root) ||
                !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return fail(UNSAFE_ENTRY, "root", null);
        }
        List<Entry> entries = listFilesystem(root);
        return preflight(entries, locale);
    }

    public static List<Entry> listFilesystem(Path root) throws IOException {
        List<Entry> entries = new ArrayList<>();
        Path data = root.resolve("Data");
        if (Files.isSymbolicLink(data)) {
            entries.add(new Entry("Data", 0L, true, false, true, null));
            return entries;
        }
        if (!Files.exists(data, LinkOption.NOFOLLOW_LINKS)) {
            return entries;
        }
        if (!Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) {
            entries.add(new Entry("Data", 0L, false, true, false, null));
            return entries;
        }
        Files.walkFileTree(data, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir,
                                                     BasicFileAttributes attrs)
                    throws IOException {
                String rel = relative(root, dir);
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                    entries.add(new Entry(rel, 0L, true, false, true, null));
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (entries.size() >= MAX_ENTRIES) {
                    throw new IOException("SOURCE_LIMIT");
                }
                entries.add(Entry.dir(rel));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file,
                                             BasicFileAttributes attrs)
                    throws IOException {
                String rel = relative(root, file);
                if (entries.size() >= MAX_ENTRIES) {
                    throw new IOException("SOURCE_LIMIT");
                }
                boolean link = attrs.isSymbolicLink() ||
                        Files.isSymbolicLink(file);
                if (link || !attrs.isRegularFile()) {
                    entries.add(new Entry(rel, attrs.size(), false, false,
                            link, null));
                    return FileVisitResult.CONTINUE;
                }
                byte[] head = null;
                if (rel.toLowerCase(Locale.ROOT).endsWith(".mpq")) {
                    head = readHead(file, HEADER_SCAN_BYTES);
                }
                entries.add(Entry.file(rel, attrs.size(), head));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file,
                                                   IOException exc)
                    throws IOException {
                throw exc;
            }
        });
        return entries;
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

    public static final int MAX_TREE_DEPTH = 8;
    public static final int MAX_TREE_ROOT_DEPTH = 3;
    public static final int MAX_TREE_ROOT_DIRS = 256;
    public static final int MAX_TREE_ROOT_ROWS = 4096;
    public static final int MAX_TREE_ROOT_ROWS_PER_DIR = 1024;

    public static TreeScan scanTree(SafImport.TreeSource source,
                                    String rootDocId) throws IOException {
        if (source == null || rootDocId == null) {
            throw new IOException("IMPORT_ARGUMENT_NULL");
        }
        List<TreeRootCandidate> candidates = new ArrayList<>();
        long[] visited = new long[]{0L};
        Set<String> visitedIds = new HashSet<>();
        long[] rows = new long[]{0L};
        List<SafImport.Doc> directDocs = source.children(rootDocId);
        if (directDocs == null) {
            throw new IOException("IMPORT_QUERY_FAILED");
        }
        List<String> direct = findDirectData(directDocs);
        if (direct == null) {
            throw new IOException("IMPORT_QUERY_FAILED");
        }
        TreeRootChoice choice;
        if (!direct.isEmpty()) {
            choice = new TreeRootChoice(rootDocId, "");
        } else {
            scanTreeRoots(source, rootDocId, "", 0, candidates, visited,
                    visitedIds, rows);
            if (candidates.isEmpty()) {
                return new TreeScan(Collections.emptyList(),
                        Collections.emptyMap());
            }
            TreeRootCandidate selected = selectCandidate(candidates);
            if (selected == null) {
                List<TreeRootCandidate> complete = new ArrayList<>();
                List<TreeRootCandidate> partial = new ArrayList<>();
                for (TreeRootCandidate candidate : candidates) {
                    if (candidate.score == BASE_LIST.size()) {
                        complete.add(candidate);
                    } else {
                        partial.add(candidate);
                    }
                }
                List<TreeRootCandidate> ambiguous =
                        complete.size() > 1 ? complete : partial;
                StringBuilder rels = new StringBuilder();
                List<String> names = new ArrayList<>();
                for (TreeRootCandidate candidate : ambiguous) {
                    names.add(candidate.rel.isEmpty() ? "." :
                            candidate.rel);
                }
                Collections.sort(names);
                for (int i = 0; i < names.size() &&
                        rels.length() < 240; i++) {
                    if (i > 0) {
                        rels.append(", ");
                    }
                    rels.append(names.get(i));
                }
                return new TreeScan(Collections.emptyList(),
                        Collections.emptyMap(), "", ROOT_AMBIGUOUS,
                        rels.toString());
            }
            choice = new TreeRootChoice(selected.docId, selected.rel);
        }
        List<Entry> entries = new ArrayList<>();
        Map<String, String> docIds = new LinkedHashMap<>();
        Map<String, Long> modifieds = new LinkedHashMap<>();
        List<SafImport.Doc> roots = source.children(choice.docId);
        if (roots == null) {
            throw new IOException("IMPORT_QUERY_FAILED");
        }
        for (SafImport.Doc doc : roots) {
            if (doc == null || doc.id == null) {
                throw new IOException("IMPORT_QUERY_FAILED");
            }
            if (entries.size() >= MAX_ENTRIES) {
                throw new IOException("SOURCE_LIMIT");
            }
            String name = doc.name;
            if (name == null || !name.equalsIgnoreCase("Data")) {
                continue;
            }
            if (!validTreeName(name)) {
                entries.add(new Entry(name, 0L, false, false, true, null));
                continue;
            }
            if (SafImport.MIME_TYPE_DIRECTORY.equals(doc.mime)) {
                entries.add(Entry.dir(name));
                scanTreeDirectory(source, doc.id, name, 1, entries,
                        docIds, modifieds);
            } else {
                entries.add(treeFileEntry(source, doc, name));
                docIds.put(name, doc.id);
                putModified(modifieds, name, doc);
            }
        }
        return new TreeScan(entries, docIds, modifieds, choice.rel, OK, "");
    }

    private static final class TreeRootCandidate {
        final String docId;
        final String rel;
        final int score;

        TreeRootCandidate(String docId, String rel, int score) {
            this.docId = docId;
            this.rel = rel;
            this.score = score;
        }
    }

    private static final class TreeRootChoice {
        final String docId;
        final String rel;

        TreeRootChoice(String docId, String rel) {
            this.docId = docId;
            this.rel = rel;
        }
    }

    private static List<String> findDirectData(List<SafImport.Doc> docs)
            throws IOException {
        if (docs == null) {
            return null;
        }
        List<String> names = new ArrayList<>();
        for (SafImport.Doc doc : docs) {
            if (doc == null || doc.id == null) {
                throw new IOException("IMPORT_QUERY_FAILED");
            }
            if (doc.name != null && doc.name.equalsIgnoreCase("Data")) {
                names.add(doc.name);
            }
        }
        return names;
    }

    private static TreeRootCandidate selectCandidate(
            List<TreeRootCandidate> candidates) {
        List<TreeRootCandidate> complete = new ArrayList<>();
        int full = BASE_LIST.size();
        for (TreeRootCandidate candidate : candidates) {
            if (candidate.score == full) {
                complete.add(candidate);
            }
        }
        if (complete.size() == 1) {
            return complete.get(0);
        }
        if (complete.size() > 1) {
            return null;
        }
        return candidates.size() == 1 ? candidates.get(0) : null;
    }

    private static void scanTreeRoots(SafImport.TreeSource source,
                                      String docId, String rel, int depth,
                                      List<TreeRootCandidate> candidates,
                                      long[] visited, Set<String> visitedIds,
                                      long[] rows)
            throws IOException {
        if (visited[0] >= MAX_TREE_ROOT_DIRS) {
            throw new IOException("SOURCE_LIMIT");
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
            throw new IOException("SOURCE_LIMIT");
        }
        rows[0] += docs.size();
        if (rows[0] > MAX_TREE_ROOT_ROWS) {
            throw new IOException("SOURCE_LIMIT");
        }
        SafImport.Doc dataDir = null;
        boolean dataChild = false;
        List<SafImport.Doc> dirs = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (SafImport.Doc doc : docs) {
            if (doc == null || doc.id == null) {
                throw new IOException("IMPORT_QUERY_FAILED");
            }
            String name = doc.name;
            if (name == null) {
                continue;
            }
            String folded = name.toUpperCase(Locale.ROOT);
            if (!names.add(folded)) {
                throw new IOException("IMPORT_DUPLICATE_NAME");
            }
            boolean directory = SafImport.MIME_TYPE_DIRECTORY.equals(
                    doc.mime);
            if (name.equalsIgnoreCase("Data")) {
                dataChild = true;
                if (directory) {
                    dataDir = doc;
                }
                continue;
            }
            if (!directory || !validRootDirName(name)) {
                continue;
            }
            dirs.add(doc);
        }
        if (dataChild && dataDir != null) {
            List<SafImport.Doc> dataDocs = source.children(dataDir.id);
            if (dataDocs == null) {
                throw new IOException("IMPORT_QUERY_FAILED");
            }
            if (dataDocs.size() > MAX_TREE_ROOT_ROWS_PER_DIR) {
                throw new IOException("SOURCE_LIMIT");
            }
            rows[0] += dataDocs.size();
            if (rows[0] > MAX_TREE_ROOT_ROWS) {
                throw new IOException("SOURCE_LIMIT");
            }
            Set<String> seen = new HashSet<>();
            for (SafImport.Doc child : dataDocs) {
                if (child == null || child.id == null) {
                    throw new IOException("IMPORT_QUERY_FAILED");
                }
                if (child.name == null ||
                        SafImport.MIME_TYPE_DIRECTORY.equals(child.mime) ||
                        child.size == 0L || !isBaseArchive(child.name)) {
                    continue;
                }
                seen.add(child.name.toUpperCase(Locale.ROOT));
            }
            int score = seen.size();
            if (score > 0) {
                candidates.add(new TreeRootCandidate(docId, rel, score));
            }
        }
        if (depth >= MAX_TREE_ROOT_DEPTH) {
            return;
        }
        List<SafImport.Doc> sorted = new ArrayList<>();
        for (SafImport.Doc dir : dirs) {
            String name = dir.name;
            int insert = 0;
            while (insert < sorted.size() &&
                    sorted.get(insert).name.compareTo(name) <= 0) {
                insert++;
            }
            sorted.add(insert, dir);
        }
        for (SafImport.Doc dir : sorted) {
            String childRel = rel.isEmpty() ? dir.name : rel + "/" + dir.name;
            scanTreeRoots(source, dir.id, childRel, depth + 1, candidates,
                    visited, visitedIds, rows);
        }
    }

    private static boolean isBaseArchive(String name) {
        for (String base : BASE_LIST) {
            if (base.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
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

    private static void scanTreeDirectory(SafImport.TreeSource source,
                                          String docId, String rel,
                                          int depth, List<Entry> entries,
                                          Map<String, String> docIds,
                                          Map<String, Long> modifieds)
            throws IOException {
        if (depth > MAX_TREE_DEPTH) {
            throw new IOException("SOURCE_LIMIT");
        }
        List<SafImport.Doc> docs = source.children(docId);
        if (docs == null) {
            throw new IOException("IMPORT_QUERY_FAILED");
        }
        for (SafImport.Doc doc : docs) {
            if (doc == null || doc.id == null) {
                throw new IOException("IMPORT_QUERY_FAILED");
            }
            if (entries.size() >= MAX_ENTRIES) {
                throw new IOException("SOURCE_LIMIT");
            }
            String name = doc.name;
            if (!validTreeName(name)) {
                entries.add(new Entry(rel + "/" + (name == null ? "" :
                        name), 0L, false, false, true, null));
                continue;
            }
            String childRel = rel + "/" + name;
            if (SafImport.MIME_TYPE_DIRECTORY.equals(doc.mime)) {
                entries.add(Entry.dir(childRel));
                scanTreeDirectory(source, doc.id, childRel, depth + 1,
                        entries, docIds, modifieds);
            } else {
                entries.add(treeFileEntry(source, doc, childRel));
                docIds.put(childRel, doc.id);
                putModified(modifieds, childRel, doc);
            }
        }
    }

    private static void putModified(Map<String, Long> modifieds,
                                    String rel, SafImport.Doc doc) {
        if (doc.lastModified > 0L) {
            modifieds.put(rel, doc.lastModified);
        }
    }

    private static Entry treeFileEntry(SafImport.TreeSource source,
                                       SafImport.Doc doc, String rel)
            throws IOException {
        byte[] head = null;
        if (doc.name != null && doc.name.toLowerCase(Locale.ROOT)
                .endsWith(".mpq")) {
            head = readTreeHead(source, doc.id, HEADER_SCAN_BYTES);
        }
        long size = doc.size < 0L ? -1L : doc.size;
        return new Entry(rel, size, false, true, false, head);
    }

    private static boolean validTreeName(String name) {
        if (name == null || name.isEmpty() || name.length() > 255 ||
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

    private static byte[] readTreeHead(SafImport.TreeSource source,
                                       String docId, int limit)
            throws IOException {
        InputStream opened = source.open(docId);
        if (opened == null) {
            throw new IOException("IMPORT_OPEN_FAILED");
        }
        try (InputStream in = opened) {
            return readHead(in, limit);
        }
    }

    public static byte[] readHead(Path file, int limit) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return readHead(in, limit);
        }
    }

    private static byte[] readHead(InputStream in, int limit)
            throws IOException {
        int max = Math.max(0, Math.min(limit, HEADER_SCAN_BYTES));
        byte[] buffer = new byte[max];
        int read = 0;
        while (read < max) {
            int count = in.read(buffer, read, max - read);
            if (count < 0) {
                break;
            }
            if (count == 0) {
                continue;
            }
            read += count;
        }
        return Arrays.copyOf(buffer, read);
    }

    private static String lowSpaceNumbers(String detail) {
        Matcher numbers = LOW_SPACE_DETAIL.matcher(detail);
        if (!numbers.matches()) {
            return "";
        }
        return ": " + ExtractionProgress.formatBytes(
                        Long.parseLong(numbers.group(1))) +
                " needed while it runs, " + ExtractionProgress.formatBytes(
                        Long.parseLong(numbers.group(2))) + " free";
    }

    /** What an interrupted run has left in the folders this one goes on in. */
    public static long presentBytes(CompanionLayout layout) {
        long present = 0L;
        for (Path dir : new Path[]{layout.gameImportDir(),
                layout.extractionOutputDir(), layout.gameDataStagingDir()}) {
            try {
                present += ExtractionStorage.treeBytes(dir);
            } catch (IOException exc) {
                // Not counted: at worst more free space is asked for.
            }
        }
        return present;
    }

    public static Result requireSpace(Result pre, long freeBytes,
                                      long presentBytes) {
        if (pre == null) {
            return fail(UNVALIDATED, "preflight", null);
        }
        if (!OK.equals(pre.code) || pre.plan == null) {
            return pre;
        }
        if (freeBytes >= 0L &&
                freeBytes < pre.plan.requiredFreeBytes(presentBytes)) {
            return new Result(LOW_SPACE, "required=" +
                    pre.plan.requiredFreeBytes(presentBytes) + ",free=" +
                    freeBytes,
                    pre.plan, 0, "", Collections.emptyList());
        }
        return pre;
    }

    public static Probe parseProbe(String stdout, int exitCode,
                                   boolean timedOut) {
        if (timedOut || stdout == null) {
            return new Probe("timeout", "-", 0, 0, false);
        }
        String text = stdout.replace("\r\n", "\n").trim();
        if (text.length() > PROBE_MAX_BYTES) {
            return new Probe("invalid_output", "-", 0, 0, false);
        }
        String[] lines = text.split("\n", -1);
        SourceProblem problem = null;
        for (int i = 1; i < lines.length; i++) {
            SourceProblem next = SourceProblem.parse(lines[i]);
            if (next == null) {
                return new Probe("invalid_output", "-", 0, 0, false);
            }
            problem = problem == null ? next : problem;
        }
        Matcher match = PROBE_LINE.matcher(lines[0]);
        if (!match.matches()) {
            return new Probe(exitCode == 0 ? "invalid_output" : "probe_failed",
                    "-", 0, 0, false);
        }
        if ((exitCode != 0 || problem != null) &&
                "ok".equals(match.group(1))) {
            return new Probe("probe_failed", match.group(2), 0, 0, false);
        }
        int build;
        int opened;
        try {
            build = Integer.parseInt(match.group(3));
            opened = Integer.parseInt(match.group(4));
        } catch (NumberFormatException exc) {
            return new Probe("invalid_output", "-", 0, 0, false);
        }
        return new Probe(match.group(1), match.group(2), build, opened,
                "ok".equals(match.group(5)), problem);
    }

    public static Result decide(Result pre, Probe probe) {
        if (pre == null || !OK.equals(pre.code) || pre.plan == null) {
            return pre == null ? fail(UNVALIDATED, "preflight", null) : pre;
        }
        if (probe == null || !probe.ok()) {
            return new Result(PROBE_FAIL,
                    probe == null ? "no probe" : probe.status +
                            (probe.problem == null ? "" :
                                    " " + probe.problem.detail()),
                    pre.plan, 0, "", Collections.emptyList());
        }
        if (!pre.plan.locale.equals(probe.locale)) {
            return new Result(PROBE_FAIL, "locale_mismatch", pre.plan, 0,
                    "", Collections.emptyList());
        }
        if (probe.opened != pre.plan.expectedOpened) {
            return new Result(PROBE_FAIL,
                    "opened_mismatch " + probe.opened + "/" +
                            pre.plan.expectedOpened,
                    pre.plan, 0, "", Collections.emptyList());
        }
        if (!REPORTED_BUILDS.contains(probe.build)) {
            return new Result(BAD_BUILD, String.valueOf(probe.build),
                    pre.plan, 0, "", Collections.emptyList());
        }
        return new Result(OK, "", pre.plan, probe.build, "",
                Collections.emptyList());
    }

    public static Probe runProbe(Path mapExtractor, Path sourceRoot,
                                 String locale) throws IOException {
        HelperRunner.requireExecutable(mapExtractor, "MAP_EXTRACTOR");
        if (sourceRoot == null || locale == null ||
                !LOCALE_SET.contains(locale)) {
            return new Probe("bad_locale", "-", 0, 0, false);
        }
        Path root = sourceRoot.toAbsolutePath().normalize();
        if (root.toString().getBytes(StandardCharsets.UTF_8).length >
                MAX_SOURCE_ROOT_BYTES) {
            return new Probe("path_long", "-", 0, 0, false);
        }
        List<String> argv = new ArrayList<>();
        argv.add(mapExtractor.toAbsolutePath().normalize().toString());
        argv.add("-i");
        argv.add(root.toString());
        argv.add("--probe-source");
        argv.add(locale);
        Map<String, String> env = new LinkedHashMap<>(System.getenv());
        env.remove("LD_PRELOAD");
        env.remove("COMPANION_BACKEND_CONFIG");
        HelperRunner.Result result = HelperRunner.runProcess(argv, env,
                Duration.ofMillis(PROBE_TIMEOUT_MS));
        return parseProbe(result.stdout, result.exitCode, result.timedOut);
    }

    public static Result verifyPrivateSource(Path root, Path mapExtractor,
                                             String locale) throws IOException {
        Result pre = validatePrivateRoot(root, locale);
        if (!OK.equals(pre.code)) {
            return pre;
        }
        String first = ExtractionEngine.sourceFingerprint(root);
        Probe probe = runProbe(mapExtractor, root, locale);
        Result decided = decide(pre, probe);
        if (!OK.equals(decided.code)) {
            return decided;
        }
        String second = ExtractionEngine.sourceFingerprint(root);
        if (!first.equals(second)) {
            return new Result(CHANGED, "", pre.plan, 0, "",
                    Collections.emptyList());
        }
        return new Result(OK, "", pre.plan, decided.dataChainBuild, second,
                Collections.emptyList());
    }

    public static void persist(Path path, Result verified) throws IOException {
        if (path == null || verified == null || !verified.ok()) {
            throw new IOException("SOURCE_RESULT_INVALID");
        }
        String text = "format=" + FORMAT + "\n" +
                "locale=" + verified.plan.locale + "\n" +
                "build=" + verified.dataChainBuild + "\n" +
                "target=" + CLIENT_BUILD + "\n" +
                "fingerprint=" + verified.fingerprint + "\n" +
                "opened=" + verified.plan.expectedOpened + "\n" +
                "rules=" + RULES_VERSION + "\n";
        FileModes.writeAtomic(path, text.getBytes(StandardCharsets.UTF_8));
    }

    public static boolean hasPersisted(Path path) {
        try {
            return readPersisted(path) != null;
        } catch (IOException exc) {
            return false;
        }
    }

    public static void clearPersisted(Path path) {
        try {
            if (path != null && !Files.isSymbolicLink(path)) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
        }
    }

    private static Stored readPersisted(Path path) throws IOException {
        if (path == null || Files.isSymbolicLink(path) ||
                (Files.exists(path, LinkOption.NOFOLLOW_LINKS) &&
                        (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                                Files.size(path) > 4096L))) {
            throw new IOException("SOURCE_STATE_UNSAFE");
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        Map<String, String> fields = new LinkedHashMap<>();
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        for (String line : lines) {
            int eq = line.indexOf('=');
            if (eq <= 0) {
                throw new IOException("SOURCE_STATE_INVALID");
            }
            String key = line.substring(0, eq);
            if (fields.containsKey(key)) {
                throw new IOException("SOURCE_STATE_INVALID");
            }
            fields.put(key, line.substring(eq + 1));
        }
        if (!fields.keySet().equals(SOURCE_STATE_KEYS) ||
                !FORMAT.equals(fields.get("format")) ||
                !RULES_VERSION.equals(fields.get("rules"))) {
            throw new IOException("SOURCE_STATE_INVALID");
        }
        String locale = fields.get("locale");
        String fingerprint = fields.get("fingerprint");
        String buildText = fields.get("build");
        String targetText = fields.get("target");
        String openedText = fields.get("opened");
        if (locale == null || !LOCALE_SET.contains(locale) ||
                fingerprint == null ||
                !fingerprint.matches("[0-9a-f]{64}")) {
            throw new IOException("SOURCE_STATE_INVALID");
        }
        if (buildText == null || targetText == null || openedText == null ||
                !CANONICAL_POSITIVE.matcher(buildText).matches() ||
                !CANONICAL_POSITIVE.matcher(targetText).matches() ||
                !CANONICAL_POSITIVE.matcher(openedText).matches()) {
            throw new IOException("SOURCE_STATE_INVALID");
        }
        int dataChainBuild;
        int target;
        int opened;
        try {
            dataChainBuild = Integer.parseInt(buildText);
            target = Integer.parseInt(targetText);
            opened = Integer.parseInt(openedText);
        } catch (RuntimeException exc) {
            throw new IOException("SOURCE_STATE_INVALID", exc);
        }
        if (!REPORTED_BUILDS.contains(dataChainBuild) ||
                target != CLIENT_BUILD || opened < 8) {
            throw new IOException("SOURCE_STATE_INVALID");
        }
        return new Stored(locale, dataChainBuild, fingerprint, opened,
                RULES_VERSION);
    }

    public static String persistedSummary(Path path) {
        try {
            Stored stored = readPersisted(path);
            if (stored == null) {
                return "";
            }
            return "Validated source: data chain=" + stored.dataChainBuild +
                    " (client target " + CLIENT_BUILD + ")" +
                    " locale=" + stored.locale;
        } catch (IOException exc) {
            return "";
        }
    }

    public static boolean matchesPersisted(Path path, Result verified) {
        if (verified == null || !verified.ok()) {
            return false;
        }
        try {
            Stored stored = readPersisted(path);
            return stored != null &&
                    stored.locale.equals(verified.plan.locale) &&
                    stored.dataChainBuild == verified.dataChainBuild &&
                    stored.fingerprint.equals(verified.fingerprint) &&
                    stored.opened == verified.plan.expectedOpened;
        } catch (IOException exc) {
            return false;
        }
    }

    public static Verification verifyForExtraction(CompanionLayout layout,
                                                   Path mapExtractor)
            throws IOException {
        if (layout == null || mapExtractor == null) {
            throw new IOException("EXTRACTION_SOURCE_UNVALIDATED");
        }
        Stored stored;
        try {
            stored = readPersisted(layout.extractionSourceFile());
        } catch (IOException exc) {
            throw new IOException("EXTRACTION_SOURCE_UNVALIDATED", exc);
        }
        if (stored == null) {
            throw new IOException("EXTRACTION_SOURCE_UNVALIDATED");
        }
        Result verified = verifyPrivateSource(layout.gameImportDir(),
                mapExtractor, stored.locale);
        if (!OK.equals(verified.code)) {
            throw new IOException(verified.reason());
        }
        if (!stored.locale.equals(verified.plan.locale) ||
                stored.dataChainBuild != verified.dataChainBuild ||
                stored.opened != verified.plan.expectedOpened ||
                !stored.fingerprint.equals(verified.fingerprint)) {
            throw new IOException("EXTRACTION_SOURCE_CHANGED");
        }
        return new Verification(stored.locale, stored.dataChainBuild,
                stored.fingerprint);
    }
}
