package org.hydrogen.migrate;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.hydrogen.spi.RosterImportProvider;

/**
 * Reads a OneRoster 1.1 or 1.2 CSV bulk directory into normalized {@link RosterRecord}s.
 *
 * <p>Settings:
 * <ul>
 *   <li>{@code dir} (required): the directory holding the CSV files. Any {@code ..} segment is refused before
 *       the filesystem is touched.</li>
 *   <li>{@code baseDir} (optional): when set, {@code dir} is resolved against it and the real path (symlinks
 *       followed) must stay inside it.</li>
 *   <li>{@code maxRows} (optional): per-file row cap, default {@link CsvReader.Limits#DEFAULT}.</li>
 * </ul>
 *
 * <p>Every file is optional ({@code orgs.csv}, {@code users.csv}, {@code roles.csv}, {@code courses.csv},
 * {@code classes.csv}, {@code enrollments.csv}, {@code demographics.csv}), but at least one must be present.
 * Columns are looked up by header name, so 1.1 and 1.2 layouts both work. In 1.2, user roles live in
 * {@code roles.csv}; when it is present it decides each user's role (a {@code primary} role wins), otherwise
 * the 1.1 {@code users.csv role} column is used.
 *
 * <p>Rows whose {@code status} is {@code tobedeleted} (any case) are dropped. Enrollments that point at a user or
 * class deleted in the same export are dropped too, so no dangling enrollment reaches the host. Demographics are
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

    @Override
    public String providerId() {
        return PROVIDER_ID;
    }

    @Override
    public RosterSnapshot fetch(Map<String, String> settings) {
        Path dir = resolveDirectory(settings);
        CsvReader.Limits limits = limits(settings);

        boolean any = KNOWN_FILES.stream().anyMatch(f -> Files.isRegularFile(dir.resolve(f)));
        if (!any) {
            throw new IllegalArgumentException("oneroster-csv: no OneRoster CSV files found in the directory");
        }

        List<RosterRecord> out = new ArrayList<>();

        for (CsvReader.Row row : read(dir, "orgs.csv", limits)) {
            if (isDeleted(row)) {
                continue;
            }
            if ("school".equals(row.get("type").toLowerCase(Locale.ROOT))) {
                out.add(record("school", row, ORG_FIELDS, "orgs.csv"));
            }
        }
        for (CsvReader.Row row : read(dir, "courses.csv", limits)) {
            if (!isDeleted(row)) {
                out.add(record("course", row, COURSE_FIELDS, "courses.csv"));
            }
        }
        Set<String> deletedClasses = new HashSet<>();
        for (CsvReader.Row row : read(dir, "classes.csv", limits)) {
            if (isDeleted(row)) {
                deletedClasses.add(row.get("sourcedId"));
            } else {
                out.add(record("section", row, CLASS_FIELDS, "classes.csv"));
            }
        }

        Map<String, String[]> rolesByUser = rolesFromRolesFile(dir, limits);
        Map<String, Map<String, String>> demographics = new HashMap<>();
        for (CsvReader.Row row : read(dir, "demographics.csv", limits)) {
            if (!isDeleted(row)) {
                demographics.put(row.get("sourcedId"), copy(row, DEMOGRAPHIC_FIELDS));
            }
        }

        Set<String> deletedUsers = new HashSet<>();
        for (CsvReader.Row row : read(dir, "users.csv", limits)) {
            String id = row.get("sourcedId");
            if (isDeleted(row)) {
                deletedUsers.add(id);
                continue;
            }
            String[] fromRoles = rolesByUser.get(id);
            String role = (fromRoles != null ? fromRoles[0] : row.get("role")).toLowerCase(Locale.ROOT);
            String kind = kindForRole(role);
            if (kind == null) {
                continue;
            }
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
        }

        for (CsvReader.Row row : read(dir, "enrollments.csv", limits)) {
            if (isDeleted(row)
                    || deletedUsers.contains(row.get("userSourcedId"))
                    || deletedClasses.contains(row.get("classSourcedId"))) {
                continue;
            }
            out.add(record("enrollment", row, ENROLLMENT_FIELDS, "enrollments.csv"));
        }
        return new RosterSnapshot(out);
    }

    /** Returns userSourcedId -> {role, orgSourcedId}; a {@code primary} roleType beats any other. */
    private static Map<String, String[]> rolesFromRolesFile(Path dir, CsvReader.Limits limits) {
        Map<String, String[]> roles = new HashMap<>();
        Set<String> primary = new HashSet<>();
        for (CsvReader.Row row : read(dir, "roles.csv", limits)) {
            if (isDeleted(row)) {
                continue;
            }
            String user = row.get("userSourcedId");
            boolean isPrimary = "primary".equalsIgnoreCase(row.get("roleType"));
            if (!roles.containsKey(user) || (isPrimary && !primary.contains(user))) {
                roles.put(user, new String[] {row.get("role"), row.get("orgSourcedId")});
                if (isPrimary) {
                    primary.add(user);
                }
            }
        }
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

    static Path resolveDirectory(Map<String, String> settings) {
        String raw = settings.get("dir");
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("oneroster-csv: the 'dir' setting is required");
        }
        if (raw.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("oneroster-csv: 'dir' contains a NUL character");
        }
        for (String segment : raw.split("[/\\\\]")) {
            if (segment.equals("..")) {
                throw new IllegalArgumentException("oneroster-csv: 'dir' must not contain '..' path segments");
            }
        }
        try {
            String base = settings.get("baseDir");
            Path dir;
            if (base != null && !base.isBlank()) {
                Path baseReal = Path.of(base).toRealPath();
                dir = baseReal.resolve(raw).normalize();
                if (!Files.isDirectory(dir)) {
                    throw new IllegalArgumentException("oneroster-csv: 'dir' is not a directory");
                }
                Path real = dir.toRealPath();
                if (!real.startsWith(baseReal)) {
                    throw new IllegalArgumentException("oneroster-csv: 'dir' resolves outside 'baseDir'");
                }
                return real;
            }
            dir = Path.of(raw).normalize();
            if (!Files.isDirectory(dir)) {
                throw new IllegalArgumentException("oneroster-csv: 'dir' is not a directory");
            }
            return dir.toRealPath();
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("oneroster-csv: 'dir' is not a valid path");
        } catch (IOException e) {
            throw new IllegalArgumentException("oneroster-csv: 'dir' or 'baseDir' could not be resolved");
        }
    }

    private static CsvReader.Limits limits(Map<String, String> settings) {
        String max = settings.get("maxRows");
        if (max == null || max.isBlank()) {
            return CsvReader.Limits.DEFAULT;
        }
        try {
            CsvReader.Limits d = CsvReader.Limits.DEFAULT;
            return new CsvReader.Limits(Long.parseLong(max.trim()), d.maxRecordChars(), d.maxFields());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("oneroster-csv: 'maxRows' must be a whole number");
        }
    }

    private static List<CsvReader.Row> read(Path dir, String file, CsvReader.Limits limits) {
        Path p = dir.resolve(file);
        if (!Files.isRegularFile(p)) {
            return List.of();
        }
        try (InputStream in = Files.newInputStream(p);
                CsvReader reader = CsvReader.open(in, file, limits)) {
            return reader.readAll();
        } catch (IOException e) {
            throw new UncheckedIOException(file + ": could not be read", e);
        }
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
