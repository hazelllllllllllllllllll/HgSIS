package org.hydrogen.migrate;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.hydrogen.spi.RosterImportProvider;

/**
 * Reads a OneRoster 1.1 or 1.2 CSV bulk directory into normalized {@link RosterRecord}s.
 *
 * <p>Settings:
 * <ul>
 *   <li>{@code baseDir} (required): the directory every import must stay inside, set by the operator. The
 *       provider refuses to run without it.</li>
 *   <li>{@code dir} (required): the directory holding the CSV files, relative to {@code baseDir}. Absolute, UNC,
 *       drive-letter and rooted paths and any {@code ..} segment are refused lexically, before the filesystem is
 *       touched (on some hosts, merely probing a UNC path sends the service account's credentials to that host).
 *       The real path (symlinks followed) must then stay inside {@code baseDir}.</li>
 *   <li>{@code maxRows} (optional): per-file row cap. It may only lower the built-in cap of
 *       {@link CsvReader.Limits#DEFAULT}, never raise it.</li>
 * </ul>
 *
 * <p>Each CSV file is opened without following symbolic links: a file that is a symlink, or is not a regular
 * file, is refused, and its real path must also lie inside {@code baseDir}. Where the filesystem reports link
 * counts ({@code unix:nlink}), a file with more than one hard link is refused too, since a hard link can reach
 * data outside {@code baseDir}. Swapping a directory inside {@code baseDir} for a link between the checks and the
 * open needs write access to {@code baseDir}; {@code baseDir} must therefore be writable only by the import
 * service account. Input is capped per file
 * ({@link CsvReader.Limits#maxTotalChars()}) and per fetch ({@link CsvReader.Budget#defaultRunChars()}).
 *
 * <p>Every file is optional ({@code orgs.csv}, {@code users.csv}, {@code roles.csv}, {@code courses.csv},
 * {@code classes.csv}, {@code enrollments.csv}, {@code demographics.csv}), but at least one must be present.
 * Columns are looked up by header name, so 1.1 and 1.2 layouts both work. In 1.2, user roles live in
 * {@code roles.csv}; when it is present it decides each user's role (a {@code primary} role wins), otherwise
 * the 1.1 {@code users.csv role} column is used.
 *
 * <p>Rows whose {@code status} is {@code tobedeleted} (any case) are dropped. Enrollments that point at a user or
 * class deleted in the same export are dropped too. The export is refused ({@link CutoverRefusedException} with
 * code {@code ROSTER_INTEGRITY}, listing file and line only) when a user has a blank or unrecognised role
 * ({@code UNKNOWN_ROLE}), or an enrollment names a user or class that is not in the export
 * ({@code DANGLING_USER}, {@code DANGLING_CLASS}), or a row in any file has a blank {@code sourcedId}, or a
 * {@code roles.csv} or {@code enrollments.csv} row has a blank {@code userSourcedId} or {@code classSourcedId}
 * ({@code MISSING_ID}). An {@code enrollments.csv} without {@code users.csv} or
 * {@code classes.csv} therefore refuses every enrollment, so no dangling enrollment reaches the host. Demographics are
 * merged into the matching student record. Every record keeps its {@code sourcedId} plus {@code sourceFile} and
 * {@code sourceLine} provenance. Kinds emitted: {@code school}, {@code course}, {@code section}, {@code student},
 * {@code staff}, {@code guardian}, {@code enrollment}.
 */
public final class OneRosterCsvProvider implements RosterImportProvider {

    public static final String PROVIDER_ID = "oneroster-csv";

    private static final List<String> KNOWN_FILES = List.of(
            "orgs.csv", "users.csv", "roles.csv", "courses.csv", "classes.csv", "enrollments.csv", "demographics.csv");

    private static final Set<String> STAFF_ROLES = Set.of(
            "teacher", "administrator", "aide", "proctor", "principal", "siteadministrator",
            "districtadministrator", "systemadministrator", "counselor");
    private static final Set<String> GUARDIAN_ROLES = Set.of("parent", "guardian", "relative");

    private static final Map<String, String> ORG_FIELDS = fields(
            "sourcedId", "name", "type", "identifier", "parentSourcedId", "dateLastModified");
    private static final Map<String, String> COURSE_FIELDS = fields(
            "sourcedId", "title", "courseCode", "grades", "orgSourcedId", "schoolYearSourcedId", "subjects",
            "subjectCodes", "dateLastModified");
    private static final Map<String, String> CLASS_FIELDS = fields(
            "sourcedId", "title", "classCode", "classType", "location", "courseSourcedId", "schoolSourcedId",
            "termSourcedIds", "grades", "subjects", "periods", "dateLastModified");
    private static final Map<String, String> USER_FIELDS = fields(
            "sourcedId", "enabledUser", "orgSourcedIds", "primaryOrgSourcedId", "username", "userIds",
            "givenName", "familyName", "middleName", "preferredFirstName", "preferredGivenName",
            "preferredMiddleName", "preferredLastName", "preferredFamilyName", "identifier",
            "userMasterIdentifier", "email", "sms", "phone", "agentSourcedIds", "grades", "dateLastModified");
    private static final Map<String, String> ENROLLMENT_FIELDS = fields(
            "sourcedId", "classSourcedId", "schoolSourcedId", "userSourcedId", "role", "primary", "beginDate",
            "endDate", "dateLastModified");
    private static final Map<String, String> DEMOGRAPHIC_FIELDS = fields(
            "birthDate", "sex", "cityOfBirth", "stateOfBirthAbbreviation", "countryOfBirthCode",
            "publicSchoolResidenceStatus");

    /** Most integrity problems listed in a refusal message. */
    private static final int MAX_LISTED_PROBLEMS = 20;

    private static final Pattern DRIVE_PREFIX = Pattern.compile("^[A-Za-z]:");

    private final CsvReader.Limits defaultLimits;
    private final long maxRunChars;

    public OneRosterCsvProvider() {
        this(CsvReader.Limits.DEFAULT, CsvReader.Budget.defaultRunChars());
    }

    OneRosterCsvProvider(CsvReader.Limits limits, long maxRunChars) {
        this.defaultLimits = Objects.requireNonNull(limits, "limits");
        this.maxRunChars = maxRunChars;
    }

    @Override
    public String providerId() {
        return PROVIDER_ID;
    }

    /** The contained base directory and the import directory inside it, both real paths. */
    record Root(Path base, Path dir) {
    }

    @Override
    public RosterSnapshot fetch(Map<String, String> settings) {
        Root root = resolveDirectory(settings);
        CsvReader.Limits limits = limits(settings);
        CsvReader.Budget budget = new CsvReader.Budget(maxRunChars);

        boolean any = false;
        for (String f : KNOWN_FILES) {
            any |= csvFile(root, f) != null;
        }
        if (!any) {
            throw new IllegalArgumentException("oneroster-csv: no OneRoster CSV files found in the directory");
        }

        List<RosterRecord> out = new ArrayList<>();
        ProblemCollector problems = new ProblemCollector(MAX_LISTED_PROBLEMS);

        forEachRow(root, "orgs.csv", limits, budget, row -> {
            if (missingId(row, "orgs.csv", problems, "sourcedId")) {
                return;
            }
            if (!isDeleted(row) && "school".equals(row.get("type").toLowerCase(Locale.ROOT))) {
                out.add(record("school", row, ORG_FIELDS, "orgs.csv"));
            }
        });
        forEachRow(root, "courses.csv", limits, budget, row -> {
            if (missingId(row, "courses.csv", problems, "sourcedId")) {
                return;
            }
            if (!isDeleted(row)) {
                out.add(record("course", row, COURSE_FIELDS, "courses.csv"));
            }
        });
        Set<String> deletedClasses = new HashSet<>();
        Set<String> classes = new HashSet<>();
        forEachRow(root, "classes.csv", limits, budget, row -> {
            if (missingId(row, "classes.csv", problems, "sourcedId")) {
                return;
            }
            if (isDeleted(row)) {
                deletedClasses.add(row.get("sourcedId"));
            } else {
                classes.add(row.get("sourcedId"));
                out.add(record("section", row, CLASS_FIELDS, "classes.csv"));
            }
        });

        Map<String, String[]> rolesByUser = rolesFromRolesFile(root, limits, budget, problems);
        Map<String, Map<String, String>> demographics = new HashMap<>();
        forEachRow(root, "demographics.csv", limits, budget, row -> {
            if (missingId(row, "demographics.csv", problems, "sourcedId")) {
                return;
            }
            if (!isDeleted(row)) {
                demographics.put(row.get("sourcedId"), copy(row, DEMOGRAPHIC_FIELDS));
            }
        });

        Set<String> deletedUsers = new HashSet<>();
        Set<String> users = new HashSet<>();
        forEachRow(root, "users.csv", limits, budget, row -> {
            if (missingId(row, "users.csv", problems, "sourcedId")) {
                return;
            }
            String id = row.get("sourcedId");
            if (isDeleted(row)) {
                deletedUsers.add(id);
                return;
            }
            String[] fromRoles = rolesByUser.get(id);
            String role = (fromRoles != null ? fromRoles[0] : row.get("role")).toLowerCase(Locale.ROOT);
            String kind = kindForRole(role);
            if (kind == null) {
                // The role text is vendor data and may be anything; report the line only.
                problems.add("users.csv line " + row.lineNumber() + " UNKNOWN_ROLE");
                return;
            }
            users.add(id);
            Map<String, String> f = copy(row, USER_FIELDS);
            f.put("role", role);
            if (fromRoles != null && !fromRoles[1].isEmpty()) {
                f.putIfAbsent("primaryOrgSourcedId", fromRoles[1]);
            }
            if (kind.equals("student")) {
                Map<String, String> demo = demographics.get(id);
                if (demo != null) {
                    f.putAll(demo);
                }
            }
            provenance(f, "users.csv", row);
            out.add(new RosterRecord(kind, f));
        });

        forEachRow(root, "enrollments.csv", limits, budget, row -> {
            if (missingId(row, "enrollments.csv", problems, "sourcedId", "userSourcedId", "classSourcedId")) {
                return;
            }
            String user = row.get("userSourcedId");
            String section = row.get("classSourcedId");
            if (isDeleted(row) || deletedUsers.contains(user) || deletedClasses.contains(section)) {
                return;
            }
            boolean ok = true;
            if (!users.contains(user)) {
                problems.add("enrollments.csv line " + row.lineNumber() + " DANGLING_USER");
                ok = false;
            }
            if (!classes.contains(section)) {
                problems.add("enrollments.csv line " + row.lineNumber() + " DANGLING_CLASS");
                ok = false;
            }
            if (ok) {
                out.add(record("enrollment", row, ENROLLMENT_FIELDS, "enrollments.csv"));
            }
        });

        if (!problems.isEmpty()) {
            String listed = String.join("; ", problems.listed());
            int extra = problems.total() - problems.listed().size();
            String more = extra > 0 ? "; and " + extra + " more" : "";
            throw new CutoverRefusedException("ROSTER_INTEGRITY", "oneroster-csv: export refused, "
                    + problems.total() + " integrity problem(s): " + listed + more);
        }
        return new RosterSnapshot(out);
    }

    /** Retains at most {@code maxListed} problem messages in memory while counting every violation. */
    private static final class ProblemCollector {
        private final int maxListed;
        private final List<String> listed = new ArrayList<>();
        private int total;

        ProblemCollector(int maxListed) {
            this.maxListed = maxListed;
        }

        void add(String message) {
            total++;
            if (listed.size() < maxListed) {
                listed.add(message);
            }
        }

        boolean isEmpty() {
            return total == 0;
        }

        int total() {
            return total;
        }

        List<String> listed() {
            return listed;
        }
    }

    /** Returns userSourcedId -> {role, orgSourcedId}; a {@code primary} roleType beats any other. */
    private static Map<String, String[]> rolesFromRolesFile(Root root, CsvReader.Limits limits,
            CsvReader.Budget budget, ProblemCollector problems) {
        Map<String, String[]> roles = new HashMap<>();
        Set<String> primary = new HashSet<>();
        forEachRow(root, "roles.csv", limits, budget, row -> {
            if (missingId(row, "roles.csv", problems, "sourcedId", "userSourcedId") || isDeleted(row)) {
                return;
            }
            String user = row.get("userSourcedId");
            boolean isPrimary = "primary".equalsIgnoreCase(row.get("roleType"));
            if (!roles.containsKey(user) || (isPrimary && !primary.contains(user))) {
                roles.put(user, new String[] {row.get("role"), row.get("orgSourcedId")});
                if (isPrimary) {
                    primary.add(user);
                }
            }
        });
        return roles;
    }

    private static String kindForRole(String role) {
        if (role.equals("student")) {
            return "student";
        }
        if (STAFF_ROLES.contains(role)) {
            return "staff";
        }
        if (GUARDIAN_ROLES.contains(role)) {
            return "guardian";
        }
        return null;
    }

    static Root resolveDirectory(Map<String, String> settings) {
        String raw = settings.get("dir");
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("oneroster-csv: the 'dir' setting is required");
        }
        String base = settings.get("baseDir");
        if (base == null || base.isBlank()) {
            throw new IllegalArgumentException("oneroster-csv: the 'baseDir' setting is required");
        }
        if (raw.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("oneroster-csv: 'dir' contains a NUL character");
        }
        // Lexical checks first: nothing below may reach the filesystem with an attacker-chosen root. Leading
        // separators and drive prefixes are refused on every OS, because on Linux and macOS a UNC string such as
        // \\host\share is a plain relative file name and Path would not flag it.
        String trimmed = raw.strip();
        if (trimmed.startsWith("/") || trimmed.startsWith("\\") || DRIVE_PREFIX.matcher(trimmed).find()) {
            throw new IllegalArgumentException("oneroster-csv: 'dir' must be a path relative to 'baseDir'");
        }
        for (String segment : raw.split("[/\\\\]")) {
            if (segment.strip().equals("..")) {
                throw new IllegalArgumentException("oneroster-csv: 'dir' must not contain '..' path segments");
            }
        }
        Path rel;
        try {
            rel = Path.of(raw);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("oneroster-csv: 'dir' is not a valid path");
        }
        if (rel.isAbsolute() || rel.getRoot() != null) {
            throw new IllegalArgumentException("oneroster-csv: 'dir' must be a path relative to 'baseDir'");
        }
        try {
            Path baseReal = Path.of(base).toRealPath();
            Path dir = baseReal.resolve(rel).normalize();
            if (!dir.startsWith(baseReal)) {
                throw new IllegalArgumentException("oneroster-csv: 'dir' resolves outside 'baseDir'");
            }
            if (!Files.isDirectory(dir)) {
                throw new IllegalArgumentException("oneroster-csv: 'dir' is not a directory");
            }
            Path real = dir.toRealPath();
            if (!real.startsWith(baseReal)) {
                throw new IllegalArgumentException("oneroster-csv: 'dir' resolves outside 'baseDir'");
            }
            return new Root(baseReal, real);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("oneroster-csv: 'dir' or 'baseDir' is not a valid path");
        } catch (IOException e) {
            throw new IllegalArgumentException("oneroster-csv: 'dir' or 'baseDir' could not be resolved");
        }
    }

    private CsvReader.Limits limits(Map<String, String> settings) {
        String max = settings.get("maxRows");
        if (max == null || max.isBlank()) {
            return defaultLimits;
        }
        long rows;
        try {
            rows = Long.parseLong(max.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("oneroster-csv: 'maxRows' must be a whole number");
        }
        if (rows < 1) {
            throw new IllegalArgumentException("oneroster-csv: 'maxRows' must be positive");
        }
        if (rows > defaultLimits.maxRows()) {
            throw new IllegalArgumentException("oneroster-csv: 'maxRows' may only lower the built-in cap of "
                    + defaultLimits.maxRows());
        }
        return new CsvReader.Limits(rows, defaultLimits.maxRecordChars(), defaultLimits.maxFields(),
                defaultLimits.maxTotalChars());
    }

    /**
     * The file, or {@code null} when it does not exist. Never follows a symbolic link: a link, or anything that
     * is not a regular file, is refused, and the real path must stay inside the base directory.
     */
    private static Path csvFile(Root root, String file) {
        Path p = root.dir().resolve(file);
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (Files.isSymbolicLink(p)) {
            throw new IllegalArgumentException("oneroster-csv: " + file + " is a symbolic link; links are not followed");
        }
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("oneroster-csv: " + file + " is not a regular file");
        }
        if (linkCount(p) > 1) {
            throw new IllegalArgumentException("oneroster-csv: " + file + " has more than one hard link; refused");
        }
        try {
            if (!p.toRealPath().startsWith(root.base())) {
                throw new IllegalArgumentException("oneroster-csv: " + file + " resolves outside 'baseDir'");
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("oneroster-csv: " + file + " could not be resolved");
        }
        return p;
    }

    /** The file's hard link count, or 1 where the filesystem does not report one. */
    private static long linkCount(Path p) {
        try {
            Object n = Files.getAttribute(p, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
            return n instanceof Number num ? num.longValue() : 1;
        } catch (UnsupportedOperationException | IllegalArgumentException e) {
            return 1;
        } catch (IOException e) {
            throw new IllegalArgumentException("oneroster-csv: a CSV file could not be inspected");
        }
    }

    /** Streams the rows of {@code file}, if present, opening it with {@link LinkOption#NOFOLLOW_LINKS}. */
    private static void forEachRow(Root root, String file, CsvReader.Limits limits, CsvReader.Budget budget,
            Consumer<CsvReader.Row> action) {
        Path p = csvFile(root, file);
        if (p == null) {
            return;
        }
        // NOFOLLOW_LINKS on open also closes the window between the checks above and this call: a file swapped
        // for a link in between fails to open instead of being read.
        try (InputStream in = Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS);
                CsvReader reader = CsvReader.open(in, file, limits, budget)) {
            for (CsvReader.Row row = reader.next(); row != null; row = reader.next()) {
                action.accept(row);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("oneroster-csv: " + file + " could not be read", e);
        }
    }

    /**
     * Records one {@code MISSING_ID} problem when any of {@code columns} is blank; a blank id would let a row slip
     * past every reference check. Deleted rows are included: without an id nobody can tell what was deleted.
     */
    private static boolean missingId(CsvReader.Row row, String file, ProblemCollector problems, String... columns) {
        for (String c : columns) {
            if (row.get(c).isEmpty()) {
                problems.add(file + " line " + row.lineNumber() + " MISSING_ID");
                return true;
            }
        }
        return false;
    }

    private static boolean isDeleted(CsvReader.Row row) {
        return "tobedeleted".equalsIgnoreCase(row.get("status"));
    }

    private static RosterRecord record(String kind, CsvReader.Row row, Map<String, String> spec, String file) {
        Map<String, String> f = copy(row, spec);
        provenance(f, file, row);
        return new RosterRecord(kind, f);
    }

    private static void provenance(Map<String, String> f, String file, CsvReader.Row row) {
        f.put("sourceProvider", PROVIDER_ID);
        f.put("sourceFile", file);
        f.put("sourceLine", Long.toString(row.lineNumber()));
    }

    /** Copies the non-empty columns named in {@code spec} (lower-case header -> camelCase key). */
    private static Map<String, String> copy(CsvReader.Row row, Map<String, String> spec) {
        Map<String, String> f = new LinkedHashMap<>();
        spec.forEach((header, key) -> {
            String v = row.get(header);
            if (!v.isEmpty()) {
                f.put(key, v);
            }
        });
        return f;
    }

    private static Map<String, String> fields(String... camelNames) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String n : camelNames) {
            m.put(n.toLowerCase(Locale.ROOT), n);
        }
        return java.util.Collections.unmodifiableMap(m);
    }
}
