package org.hydrogen.domain.onboarding;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingValidationException;
import org.hydrogen.domain.onboarding.LegacyCsvParser.CsvRow;
import org.hydrogen.domain.onboarding.LegacyCsvParser.ParsedCsv;
import org.hydrogen.domain.onboarding.LegacyImportModels.ImportErrorRow;
import org.hydrogen.domain.onboarding.LegacyImportModels.ImportJobDetail;
import org.hydrogen.domain.onboarding.LegacyImportModels.ImportJobSummary;
import org.hydrogen.domain.onboarding.LegacyImportModels.ImportKind;
import org.hydrogen.domain.onboarding.LegacyImportModels.MappingProfileView;
import org.hydrogen.domain.onboarding.LegacyImportModels.TargetField;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure-JVM Legacy SIS Import Engine ({@code V049}):
 * <ul>
 *   <li>OneRoster 1.1/1.2 CSV Zip ingestion (orgs, academicSessions, users/roles/demographics,
 *       courses, classes, enrollments);</li>
 *   <li>Flexible Any-CSV upload with K-12/Michigan auto-guessed column mapping, interactive remapping,
 *       reusable consortium mapping profiles (JSON export/import), and live DB dry-run diff preview;</li>
 *   <li>Michigan CEPI MSDS XML student roster import with XXE protection;</li>
 *   <li>Idempotent, serialized atomic commit using {@link AppLockService} ({@code onboarding:import:commit}, 30s),
 *       {@link ActorContextConnection}, and {@code dbo.onboarding_external_ids} with natural-key fallback.</li>
 * </ul>
 *
 * <p><b>Zero Confidential Contamination:</b> Never writes to Tier-3 clinical notes,
 * {@code student_stability_cases}, {@code transport_confidential_arrangements}, or health records.
 */
@Service
public class LegacyImportService {

    private static final String COMMIT_LOCK_KEY = "onboarding:import:commit";
    private static final int COMMIT_LOCK_TIMEOUT_SECONDS = 30;
    private static final int RECENT_JOB_LIMIT = 50;
    private static final int SAMPLE_ROW_LIMIT = 3;
    private static final int MAX_STORED_ERRORS = 5_000;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final JsonMapper PRETTY_JSON = JsonMapper.builder()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();
    private static final TypeReference<List<String>> LIST_STRING = new TypeReference<>() {};
    private static final TypeReference<List<List<String>>> LIST_LIST_STRING = new TypeReference<>() {};
    private static final TypeReference<Map<String, String>> MAP_STRING_STRING = new TypeReference<>() {};

    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Pattern STATE_TWO_LETTER = Pattern.compile("^[A-Za-z]{2}$");
    private static final Pattern USER_ID_PAIR = Pattern.compile("\\{([^:}]+):([^}]+)\\}");
    private static final List<DateTimeFormatter> FLEX_DATE_FORMATS = List.of(
            DateTimeFormatter.ISO_LOCAL_DATE,
            DateTimeFormatter.ofPattern("M/d/yyyy"),
            DateTimeFormatter.ofPattern("MM/dd/yyyy"),
            DateTimeFormatter.ofPattern("yyyy/M/d"),
            DateTimeFormatter.ofPattern("M-d-yyyy"),
            DateTimeFormatter.ofPattern("MM-dd-yyyy"));

    private static final Set<String> ONEROSTER_STAFF_ROLES = Set.of(
            "teacher", "administrator", "aide", "proctor", "principal",
            "siteadministrator", "districtadministrator", "systemadministrator", "counselor");
    private static final Set<String> ONEROSTER_GUARDIAN_ROLES = Set.of("parent", "guardian", "relative");
    private static final Set<String> VALID_ENTITY_TYPES = Set.of(
            "lea_school", "unique_education_provider", "early_college");

    private final DistrictOnboardingService onboardingService;
    private final AppLockService locks;

    @Autowired
    public LegacyImportService(
            DistrictOnboardingService onboardingService,
            ObjectProvider<AppLockService> locksProvider) {
        this(
                onboardingService,
                locksProvider == null ? new AppLockService() : locksProvider.getIfAvailable(AppLockService::new));
    }

    public LegacyImportService(DistrictOnboardingService onboardingService) {
        this(onboardingService, new AppLockService());
    }

    public LegacyImportService(DistrictOnboardingService onboardingService, AppLockService locks) {
        this.onboardingService = Objects.requireNonNull(onboardingService, "onboardingService");
        this.locks = locks != null ? locks : new AppLockService();
    }

    // ---- Public Query & Metadata Methods ---------------------------------------------------------------

    public List<ImportJobSummary> listRecentJobs(DataSource ds, long actorUserId) {
        onboardingService.requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);
        return db.sql("""
                        SELECT TOP (?)
                               id, import_kind, file_name, status,
                               total_rows, create_count, update_count, skip_count, error_count,
                               created_at, committed_at
                        FROM dbo.onboarding_import_jobs
                        ORDER BY created_at DESC, id DESC
                        """)
                .param(RECENT_JOB_LIMIT)
                .query((rs, n) -> new ImportJobSummary(
                        rs.getLong("id"),
                        ImportKind.fromDbValue(rs.getString("import_kind")),
                        rs.getString("file_name"),
                        rs.getString("status"),
                        rs.getInt("total_rows"),
                        rs.getInt("create_count"),
                        rs.getInt("update_count"),
                        rs.getInt("skip_count"),
                        rs.getInt("error_count"),
                        readInstant(rs.getObject("created_at", LocalDateTime.class)),
                        readInstant(rs.getObject("committed_at", LocalDateTime.class))))
                .list();
    }

    public List<MappingProfileView> listProfiles(DataSource ds, long actorUserId, ImportKind kind) {
        onboardingService.requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);
        if (kind == null) {
            return db.sql("""
                            SELECT id, profile_name, import_kind, column_map_json, updated_at
                            FROM dbo.onboarding_mapping_profiles
                            ORDER BY import_kind ASC, profile_name ASC
                            """)
                    .query((rs, n) -> mapProfileRow(
                            rs.getLong("id"),
                            rs.getString("profile_name"),
                            rs.getString("import_kind"),
                            rs.getString("column_map_json"),
                            rs.getObject("updated_at", LocalDateTime.class)))
                    .list();
        }
        return db.sql("""
                        SELECT id, profile_name, import_kind, column_map_json, updated_at
                        FROM dbo.onboarding_mapping_profiles
                        WHERE import_kind = ?
                        ORDER BY profile_name ASC
                        """)
                .param(kind.dbValue())
                .query((rs, n) -> mapProfileRow(
                        rs.getLong("id"),
                        rs.getString("profile_name"),
                        rs.getString("import_kind"),
                        rs.getString("column_map_json"),
                        rs.getObject("updated_at", LocalDateTime.class)))
                .list();
    }

    public ImportJobDetail getJob(DataSource ds, long actorUserId, long jobId) {
        onboardingService.requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);
        return loadJobDetail(db, jobId);
    }

    public List<TargetField> targetFieldsFor(ImportKind kind) {
        Objects.requireNonNull(kind, "kind");
        return switch (kind) {
            case CSV_SCHOOLS -> List.of(
                    new TargetField("external_id", "External ID", false, "Source system building identifier for idempotent updates"),
                    new TargetField("name", "Building Name", true, "School, academy, or program name"),
                    new TargetField("state_school_code", "State Building Code", false, "State entity / Michigan 5-digit EEM building code"),
                    new TargetField("entity_type", "Entity Type", false, "lea_school, unique_education_provider, or early_college"),
                    new TargetField("active", "Active", false, "true or false (defaults to true)"));
            case CSV_STAFF -> List.of(
                    new TargetField("external_id", "External ID", false, "Source system staff identifier for idempotent updates"),
                    new TargetField("email", "Work Email", true, "District email address (unique staff login key)"),
                    new TargetField("first_name", "First Name", true, "Legal first name"),
                    new TargetField("last_name", "Last Name", true, "Legal last name"),
                    new TargetField("middle_name", "Middle Name", false, "Legal middle name"),
                    new TargetField("pic", "State Staff ID / PIC", false, "State educator ID (6-digit Michigan PIC)"),
                    new TargetField("employee_number", "Employee Number", false, "Local HR / payroll employee number"),
                    new TargetField("role_key", "Role", false, "teacher, school_admin, district_admin, registrar, counselor, etc."),
                    new TargetField("school_code", "Primary Building", false, "State building code or exact building name"),
                    new TargetField("job_title", "Job Title", false, "Role title shown in the staff directory"),
                    new TargetField("phone", "Phone", false, "Staff contact phone number"),
                    new TargetField("room_number", "Room / Homeroom", false, "Primary classroom or desk room number"),
                    new TargetField("hire_date", "Hire Date", false, "YYYY-MM-DD or MM/DD/YYYY"),
                    new TargetField("fte", "FTE", false, "0.00 to 2.00 (defaults to 1.00)"));
            case CSV_STUDENTS -> List.of(
                    new TargetField("external_id", "External ID", false, "Source system student identifier for idempotent updates"),
                    new TargetField("sis_id", "Local Student ID", true, "District student number (unique local identifier)"),
                    new TargetField("state_id", "State ID / UIC", false, "State student identifier (10-digit Michigan UIC)"),
                    new TargetField("first_name", "First Name", true, "Legal first name"),
                    new TargetField("middle_name", "Middle Name", false, "Legal middle name"),
                    new TargetField("last_name", "Last Name", true, "Legal last name"),
                    new TargetField("preferred_first_name", "Preferred First Name", false, "Preferred / chosen first name"),
                    new TargetField("birth_date", "Date of Birth", false, "YYYY-MM-DD or MM/DD/YYYY"),
                    new TargetField("gender", "Gender", false, "Student gender code"),
                    new TargetField("grade_level", "Grade Level", true, "PK, KG, 01-12, 14, or 20"),
                    new TargetField("school_code", "Building / Track", false, "State building code or exact school name"),
                    new TargetField("entry_date", "Enrollment Entry Date", false, "YYYY-MM-DD (defaults to active school year start)"),
                    new TargetField("exit_date", "Enrollment Exit Date", false, "Optional exit date if withdrawn"),
                    new TargetField("entry_code", "State Entry Code", false, "Optional state enrollment entry code"),
                    new TargetField("exit_code", "State Exit Code", false, "Optional state withdrawal exit code"),
                    new TargetField("fte", "FTE", false, "0.00 to 1.00 (defaults to 1.00)"),
                    new TargetField("graduation_cohort_year", "Graduation Cohort", false, "4-digit expected graduation year"),
                    new TargetField("homeroom", "Homeroom", false, "Optional homeroom code"),
                    new TargetField("status", "Status", false, "active, inactive, or withdrawn (defaults to active)"));
            case CSV_GUARDIANS -> List.of(
                    new TargetField("external_id", "External ID", false, "Source system guardian identifier"),
                    new TargetField("student_sis_id", "Student Local ID", true, "Student Local ID or State ID to link"),
                    new TargetField("first_name", "First Name", true, "Guardian first name"),
                    new TargetField("last_name", "Last Name", true, "Guardian last name"),
                    new TargetField("email", "Email", false, "Guardian email address"),
                    new TargetField("phone_mobile", "Mobile Phone", false, "Mobile / SMS phone number"),
                    new TargetField("phone_home", "Home Phone", false, "Home phone number"),
                    new TargetField("phone_work", "Work Phone", false, "Work phone number"),
                    new TargetField("relationship", "Relationship", false, "Mother, Father, Guardian, etc."),
                    new TargetField("lives_with", "Lives With Student", false, "true or false"),
                    new TargetField("educational_rights", "Educational Rights", false, "true or false"),
                    new TargetField("emergency_priority", "Contact Priority", false, "1 to 20 (1 is called first)"),
                    new TargetField("preferred_language", "Preferred Language", false, "Primary home language"),
                    new TargetField("street_line_1", "Street Address", false, "Household street address line 1"),
                    new TargetField("street_line_2", "Address Line 2", false, "Apartment or unit"),
                    new TargetField("city", "City", false, "Household city"),
                    new TargetField("state_code", "State", false, "2-letter state code (e.g. MI)"),
                    new TargetField("postal_code", "Postal / ZIP Code", false, "Household postal code"));
            case CSV_SCHEDULES -> List.of(
                    new TargetField("external_id", "External ID", false, "Source system section or schedule identifier"),
                    new TargetField("school_code", "Building / Track", false, "State building code or exact school name"),
                    new TargetField("course_code", "Course Code", true, "Catalog course code (e.g. MTH101)"),
                    new TargetField("course_title", "Course Title", false, "Course title (defaults to course code if blank)"),
                    new TargetField("department", "Department", false, "Subject area / department"),
                    new TargetField("credits", "Credits", false, "Numeric credits (defaults to 1.00)"),
                    new TargetField("section_number", "Section Number", true, "Section code or number (e.g. 01)"),
                    new TargetField("term_code", "Term", false, "Term code or name (e.g. S1 or Fall)"),
                    new TargetField("period_code", "Bell Period", false, "Period code or number (e.g. 1, P1, HR)"),
                    new TargetField("room", "Room", false, "Classroom number"),
                    new TargetField("teacher_email", "Teacher Email", false, "Primary teacher email or external ID"),
                    new TargetField("student_sis_id", "Student Local ID", false, "Student Local ID to enroll in this section"),
                    new TargetField("start_date", "Schedule Start Date", false, "YYYY-MM-DD (defaults to term/year start)"),
                    new TargetField("end_date", "Schedule End Date", false, "Optional drop/completion date"));
            case ONEROSTER_ZIP, MSDS_XML -> List.of();
        };
    }

    public String generateCsvTemplate(ImportKind kind) {
        Objects.requireNonNull(kind, "kind");
        return switch (kind) {
            case CSV_SCHOOLS -> String.join("\n",
                    LegacyCsvParser.formatCsvRow(List.of("External ID", "Building Name", "State Building Code", "Entity Type", "Active")),
                    LegacyCsvParser.formatCsvRow(List.of("SCH-101", "Northview High School", "04101", "lea_school", "true"))) + "\n";
            case CSV_STAFF -> String.join("\n",
                    LegacyCsvParser.formatCsvRow(List.of(
                            "External ID", "Email", "First Name", "Last Name", "Middle Name",
                            "PIC", "Employee Number", "Role", "Building Code", "Job Title", "Phone", "Room", "Hire Date", "FTE")),
                    LegacyCsvParser.formatCsvRow(List.of(
                            "STF-201", "j.rivera@district.edu", "Jordan", "Rivera", "M",
                            "654321", "E-1042", "teacher", "04101", "Mathematics Teacher", "517-555-0142", "204", "2024-08-20", "1.00"))) + "\n";
            case CSV_STUDENTS -> String.join("\n",
                    LegacyCsvParser.formatCsvRow(List.of(
                            "External ID", "Student Number", "UIC", "First Name", "Middle Name", "Last Name",
                            "Preferred First Name", "Date of Birth", "Gender", "Grade Level", "Building Code",
                            "Entry Date", "Entry Code", "FTE", "Graduation Cohort", "Status")),
                    LegacyCsvParser.formatCsvRow(List.of(
                            "STU-9001", "100452", "1234567890", "Maya", "Elena", "Chen",
                            "Maya", "2011-04-18", "F", "09", "04101",
                            "2026-08-31", "01", "1.00", "2030", "active"))) + "\n";
            case CSV_GUARDIANS -> String.join("\n",
                    LegacyCsvParser.formatCsvRow(List.of(
                            "External ID", "Student Number", "First Name", "Last Name", "Email",
                            "Mobile Phone", "Home Phone", "Relationship", "Lives With", "Educational Rights",
                            "Contact Priority", "Preferred Language", "Street Address", "City", "State", "Postal Code")),
                    LegacyCsvParser.formatCsvRow(List.of(
                            "GRD-5001", "100452", "Lin", "Chen", "lin.chen@example.org",
                            "517-555-0199", "", "Mother", "true", "true",
                            "1", "English", "412 Maple Street", "Lansing", "MI", "48912"))) + "\n";
            case CSV_SCHEDULES -> String.join("\n",
                    LegacyCsvParser.formatCsvRow(List.of(
                            "External ID", "Building Code", "Course Code", "Course Title", "Department", "Credits",
                            "Section Number", "Term", "Period", "Room", "Teacher Email", "Student Number", "Start Date")),
                    LegacyCsvParser.formatCsvRow(List.of(
                            "SEC-101-01", "04101", "MTH101", "Algebra I", "Mathematics", "1.00",
                            "01", "S1", "1", "204", "j.rivera@district.edu", "100452", "2026-08-31"))) + "\n";
            case ONEROSTER_ZIP -> String.join("\n",
                    LegacyCsvParser.formatCsvRow(List.of("sourcedId", "status", "dateLastModified", "name", "type", "identifier")),
                    LegacyCsvParser.formatCsvRow(List.of("org-hs-1", "active", "2026-08-01", "Northview High School", "school", "04101"))) + "\n";
            case MSDS_XML -> String.join("\n",
                    LegacyCsvParser.formatCsvRow(List.of("UIC", "LocalStudentId", "FirstName", "LastName", "DateOfBirth", "Gender", "SchoolFacilityNumber", "GradeOrSetting", "EnrollmentDate")),
                    LegacyCsvParser.formatCsvRow(List.of("1234567890", "100452", "Maya", "Chen", "2011-04-18", "F", "04101", "09", "2026-08-31"))) + "\n";
        };
    }

    public String exportErrorsCsv(DataSource ds, long actorUserId, long jobId) {
        onboardingService.requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);
        ensureJobExists(db, jobId);
        List<ImportErrorRow> errors = loadErrors(db, jobId);
        StringBuilder sb = new StringBuilder();
        sb.append(LegacyCsvParser.formatCsvRow(List.of("source_file", "row_number", "severity", "field_name", "message")))
                .append('\n');
        for (ImportErrorRow err : errors) {
            sb.append(LegacyCsvParser.formatCsvRow(List.of(
                    LegacyCsvParser.safeExportCell(err.sourceFile()),
                    Integer.toString(err.rowNumber()),
                    LegacyCsvParser.safeExportCell(err.severity()),
                    LegacyCsvParser.safeExportCell(err.fieldName() == null ? "" : err.fieldName()),
                    LegacyCsvParser.safeExportCell(err.message())))).append('\n');
        }
        return sb.toString();
    }

    public String exportProfileJson(DataSource ds, long actorUserId, long profileId) {
        onboardingService.requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);
        MappingProfileView profile = db.sql("""
                        SELECT id, profile_name, import_kind, column_map_json, updated_at
                        FROM dbo.onboarding_mapping_profiles
                        WHERE id = ?
                        """)
                .param(profileId)
                .query((rs, n) -> mapProfileRow(
                        rs.getLong("id"),
                        rs.getString("profile_name"),
                        rs.getString("import_kind"),
                        rs.getString("column_map_json"),
                        rs.getObject("updated_at", LocalDateTime.class)))
                .optional()
                .orElseThrow(() -> new OnboardingValidationException("Mapping profile not found: #" + profileId));

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("schemaVersion", 1);
        envelope.put("profileName", profile.profileName());
        envelope.put("importKind", profile.kind().dbValue());
        envelope.put("columnMap", profile.columnMap());
        return PRETTY_JSON.writeValueAsString(envelope);
    }

    public MappingProfileView importProfileJson(DataSource ds, long actorUserId, String json) {
        onboardingService.requireAccess(ds, actorUserId);
        if (json == null || json.isBlank()) {
            throw new OnboardingValidationException("Mapping profile JSON payload is empty.");
        }
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (RuntimeException ex) {
            throw new OnboardingValidationException("Mapping profile file is not valid JSON.");
        }
        if (root == null || !root.isObject()) {
            throw new OnboardingValidationException("Mapping profile JSON must be an object.");
        }
        String rawName = textNode(root, "profileName", "profile_name", "name");
        String rawKind = textNode(root, "importKind", "import_kind", "kind");
        if (rawName == null || rawName.isBlank()) {
            throw new OnboardingValidationException("Mapping profile JSON is missing 'profileName'.");
        }
        if (rawName.length() > 120) {
            throw new OnboardingValidationException("Mapping profile name must be 120 characters or fewer.");
        }
        ImportKind kind;
        try {
            kind = ImportKind.fromDbValue(rawKind);
        } catch (IllegalArgumentException ex) {
            throw new OnboardingValidationException("Mapping profile JSON has an invalid 'importKind': " + rawKind);
        }
        JsonNode mapNode = root.has("columnMap") ? root.get("columnMap") : root.get("column_map");
        if (mapNode == null || !mapNode.isObject()) {
            throw new OnboardingValidationException("Mapping profile JSON is missing a 'columnMap' object.");
        }
        Set<String> allowedTargets = targetFieldKeySet(kind);
        Map<String, String> parsedMap = new LinkedHashMap<>();
        mapNode.properties().forEach(entry -> {
            String src = clean(entry.getKey());
            String dst = entry.getValue() != null && entry.getValue().isString()
                    ? clean(entry.getValue().asString())
                    : null;
            if (src != null && dst != null) {
                if (allowedTargets.isEmpty() || allowedTargets.contains(dst)) {
                    parsedMap.put(src, dst);
                }
            }
        });
        if (parsedMap.isEmpty()) {
            throw new OnboardingValidationException("Mapping profile JSON must map at least one valid column.");
        }

        return audited(ds, actorUserId, () -> {
            JdbcClient db = JdbcClient.create(ds);
            long id = upsertMappingProfile(db, actorUserId, kind, rawName, parsedMap);
            return loadProfileById(db, id);
        });
    }

    // ---- Upload & Inspect ------------------------------------------------------------------------------

    public long uploadAndInspect(
            DataSource ds,
            long actorUserId,
            ImportKind kind,
            String fileName,
            byte[] bytes,
            Long profileId) {
        onboardingService.requireAccess(ds, actorUserId);
        Objects.requireNonNull(kind, "kind");
        if (bytes == null || bytes.length == 0) {
            throw new OnboardingValidationException("Uploaded file is empty.");
        }
        String safeName = truncate(clean(fileName) != null ? clean(fileName) : kind.dbValue(), 260);
        String sha256 = sha256Hex(bytes);

        if (kind.isCsvKind()) {
            return uploadCsvAndInspect(ds, actorUserId, kind, safeName, sha256, bytes, profileId);
        }
        if (kind == ImportKind.ONEROSTER_ZIP) {
            return uploadOneRosterZipAndDryRun(ds, actorUserId, safeName, sha256, bytes);
        }
        if (kind == ImportKind.MSDS_XML) {
            return uploadMsdsXmlAndDryRun(ds, actorUserId, safeName, sha256, bytes);
        }
        throw new OnboardingValidationException("Unsupported import kind: " + kind);
    }

    private long uploadCsvAndInspect(
            DataSource ds,
            long actorUserId,
            ImportKind kind,
            String fileName,
            String sha256,
            byte[] bytes,
            Long profileId) {
        ParsedCsv csv;
        try {
            csv = LegacyCsvParser.parseCsv(bytes, fileName);
        } catch (IllegalArgumentException ex) {
            throw new OnboardingValidationException(ex.getMessage());
        }

        JdbcClient readDb = JdbcClient.create(ds);
        Map<String, String> profileOverride = null;
        Long validatedProfileId = null;
        if (profileId != null && profileId > 0) {
            MappingProfileView profile = loadProfileById(readDb, profileId);
            if (profile.kind() != kind) {
                throw new OnboardingValidationException(
                        "Saved mapping profile '" + profile.profileName() + "' is for "
                                + profile.kind().displayLabel() + ", not " + kind.displayLabel() + ".");
            }
            profileOverride = profile.columnMap();
            validatedProfileId = profile.id();
        }

        Map<String, String> columnMap = guessColumnMap(kind, csv.headers(), profileOverride);
        List<List<String>> sampleRows = csv.sampleRows(SAMPLE_ROW_LIMIT);

        List<CsvStoredRow> rawRows = new ArrayList<>(csv.rows().size());
        for (CsvRow r : csv.rows()) {
            rawRows.add(new CsvStoredRow(r.lineNumber(), r.cells()));
        }
        CsvJobPayload payload = new CsvJobPayload(csv.headers(), rawRows, null);

        Long finalProfileId = validatedProfileId;
        return audited(ds, actorUserId, () -> {
            JdbcClient db = JdbcClient.create(ds);
            return insertId(db, """
                    INSERT INTO dbo.onboarding_import_jobs (
                        import_kind, mapping_profile_id, file_name, file_sha256, status,
                        total_rows, create_count, update_count, skip_count, error_count,
                        raw_headers_json, sample_rows_json, column_map_json, staged_payload_json, summary_json,
                        created_by_user_id
                    ) VALUES (?, ?, ?, ?, N'mapping', ?, 0, 0, 0, 0, ?, ?, ?, ?, ?, ?)
                    """,
                    kind.dbValue(),
                    bigint(finalProfileId),
                    fileName,
                    sha256,
                    rawRows.size(),
                    writeJson(csv.headers()),
                    writeJson(sampleRows),
                    writeJson(columnMap),
                    writeJson(payload),
                    writeJson(Map.of("entityBreakdown", Map.of())),
                    actorUserId);
        });
    }

    // ---- Interactive Column Mapping & Dry-Run ----------------------------------------------------------

    public ImportJobDetail applyMappingAndDryRun(
            DataSource ds,
            long actorUserId,
            long jobId,
            Map<String, String> rawColumnMap,
            String saveProfileName) {
        onboardingService.requireAccess(ds, actorUserId);
        JdbcClient readDb = JdbcClient.create(ds);
        JobRecord job = loadJobRecord(readDb, jobId);
        if (!job.kind().isCsvKind()) {
            throw new OnboardingValidationException("Column mapping only applies to CSV import jobs.");
        }
        if ("committed".equalsIgnoreCase(job.status()) || "discarded".equalsIgnoreCase(job.status())) {
            throw new OnboardingValidationException(
                    "Import job #" + jobId + " is already " + job.status() + " and cannot be remapped.");
        }
        if (job.stagedPayloadJson() == null || job.stagedPayloadJson().isBlank()) {
            throw new OnboardingValidationException("Import job #" + jobId + " has no staged CSV rows.");
        }

        CsvJobPayload existingPayload = JSON.readValue(job.stagedPayloadJson(), CsvJobPayload.class);
        List<String> headers = existingPayload.rawHeaders() == null ? List.of() : existingPayload.rawHeaders();
        List<CsvStoredRow> rawRows = existingPayload.rawRows() == null ? List.of() : existingPayload.rawRows();

        Map<String, String> normalizedMap = normalizeSubmittedColumnMap(job.kind(), headers, rawColumnMap);
        validateRequiredFieldsMapped(job.kind(), normalizedMap);

        DryRunResult dryRun = dryRunCsv(readDb, job.kind(), job.fileName(), headers, rawRows, normalizedMap);
        CsvJobPayload updatedPayload = new CsvJobPayload(headers, rawRows, dryRun.bundle());
        Map<String, Object> summaryDoc = new LinkedHashMap<>();
        summaryDoc.put("entityBreakdown", dryRun.entityBreakdown());

        String profileNameToSave = clean(saveProfileName);
        if (profileNameToSave != null && profileNameToSave.length() > 120) {
            throw new OnboardingValidationException("Mapping profile name must be 120 characters or fewer.");
        }

        return audited(ds, actorUserId, () -> {
            JdbcClient db = JdbcClient.create(ds);
            Long savedProfileId = job.mappingProfileId();
            if (profileNameToSave != null) {
                savedProfileId = upsertMappingProfile(db, actorUserId, job.kind(), profileNameToSave, normalizedMap);
            }
            db.sql("DELETE FROM dbo.onboarding_import_errors WHERE job_id = ?").param(jobId).update();
            insertErrors(db, jobId, dryRun.errors());
            db.sql("""
                    UPDATE dbo.onboarding_import_jobs
                    SET mapping_profile_id = ?,
                        status = N'staged',
                        total_rows = ?,
                        create_count = ?,
                        update_count = ?,
                        skip_count = ?,
                        error_count = ?,
                        column_map_json = ?,
                        staged_payload_json = ?,
                        summary_json = ?
                    WHERE id = ?
                    """)
                    .params(
                            bigint(savedProfileId),
                            dryRun.totalRows(),
                            dryRun.createCount(),
                            dryRun.updateCount(),
                            dryRun.skipCount(),
                            dryRun.errorCount(),
                            writeJson(normalizedMap),
                            writeJson(updatedPayload),
                            writeJson(summaryDoc),
                            jobId)
                    .update();
            return loadJobDetail(db, jobId);
        });
    }

    // ---- OneRoster 1.1/1.2 Zip Upload & Immediate Dry-Run ----------------------------------------------

    private long uploadOneRosterZipAndDryRun(
            DataSource ds,
            long actorUserId,
            String fileName,
            String sha256,
            byte[] bytes) {
        Map<String, byte[]> entries = LegacyCsvParser.extractSafeZip(bytes);
        Set<String> recognized = Set.of(
                "orgs.csv", "academicsessions.csv", "users.csv", "roles.csv",
                "demographics.csv", "courses.csv", "classes.csv", "enrollments.csv");
        boolean hasAny = entries.keySet().stream().anyMatch(recognized::contains);
        if (!hasAny) {
            throw new OnboardingValidationException(
                    "Zip archive does not contain any OneRoster CSV files (orgs.csv, academicSessions.csv, users.csv, courses.csv, classes.csv, enrollments.csv).");
        }

        JdbcClient readDb = JdbcClient.create(ds);
        DryRunResult dryRun = dryRunOneRoster(readDb, entries);
        Map<String, Object> summaryDoc = new LinkedHashMap<>();
        summaryDoc.put("entityBreakdown", dryRun.entityBreakdown());

        return audited(ds, actorUserId, () -> {
            JdbcClient db = JdbcClient.create(ds);
            long jobId = insertId(db, """
                    INSERT INTO dbo.onboarding_import_jobs (
                        import_kind, mapping_profile_id, file_name, file_sha256, status,
                        total_rows, create_count, update_count, skip_count, error_count,
                        raw_headers_json, sample_rows_json, column_map_json, staged_payload_json, summary_json,
                        created_by_user_id
                    ) VALUES (?, NULL, ?, ?, N'staged', ?, ?, ?, ?, ?, N'[]', N'[]', N'{}', ?, ?, ?)
                    """,
                    ImportKind.ONEROSTER_ZIP.dbValue(),
                    fileName,
                    sha256,
                    dryRun.totalRows(),
                    dryRun.createCount(),
                    dryRun.updateCount(),
                    dryRun.skipCount(),
                    dryRun.errorCount(),
                    writeJson(dryRun.bundle()),
                    writeJson(summaryDoc),
                    actorUserId);
            insertErrors(db, jobId, dryRun.errors());
            return jobId;
        });
    }

    // ---- Michigan CEPI MSDS XML Upload & Immediate Dry-Run ---------------------------------------------

    private long uploadMsdsXmlAndDryRun(
            DataSource ds,
            long actorUserId,
            String fileName,
            String sha256,
            byte[] bytes) {
        Document doc = LegacyCsvParser.parseXmlSecure(bytes);
        Element root = doc.getDocumentElement();
        if (root == null) {
            throw new OnboardingValidationException("MSDS XML file has no root element.");
        }
        String rootName = LegacyCsvParser.localNameOf(root);
        if (!rootName.equalsIgnoreCase("GeneralCollection")
                && !rootName.equalsIgnoreCase("GeneralCollectionGroup")
                && !rootName.equalsIgnoreCase("StudentRecordMaintenance")
                && !rootName.equalsIgnoreCase("StudentRecordMaintenanceGroup")
                && !rootName.equalsIgnoreCase("EarlyChildhood")
                && !rootName.equalsIgnoreCase("EarlyChildhoodGroup")
                && !rootName.equalsIgnoreCase("MsdsSubmission")
                && !rootName.equalsIgnoreCase("MSDS")) {
            throw new OnboardingValidationException(
                    "Unrecognized MSDS XML root element <" + rootName
                            + ">. Expected <GeneralCollection>, <GeneralCollectionGroup>, <StudentRecordMaintenance>, or <StudentRecordMaintenanceGroup>.");
        }

        JdbcClient readDb = JdbcClient.create(ds);
        DryRunResult dryRun = dryRunMsdsXml(readDb, fileName, root);
        Map<String, Object> summaryDoc = new LinkedHashMap<>();
        summaryDoc.put("entityBreakdown", dryRun.entityBreakdown());

        return audited(ds, actorUserId, () -> {
            JdbcClient db = JdbcClient.create(ds);
            long jobId = insertId(db, """
                    INSERT INTO dbo.onboarding_import_jobs (
                        import_kind, mapping_profile_id, file_name, file_sha256, status,
                        total_rows, create_count, update_count, skip_count, error_count,
                        raw_headers_json, sample_rows_json, column_map_json, staged_payload_json, summary_json,
                        created_by_user_id
                    ) VALUES (?, NULL, ?, ?, N'staged', ?, ?, ?, ?, ?, N'[]', N'[]', N'{}', ?, ?, ?)
                    """,
                    ImportKind.MSDS_XML.dbValue(),
                    fileName,
                    sha256,
                    dryRun.totalRows(),
                    dryRun.createCount(),
                    dryRun.updateCount(),
                    dryRun.skipCount(),
                    dryRun.errorCount(),
                    writeJson(dryRun.bundle()),
                    writeJson(summaryDoc),
                    actorUserId);
            insertErrors(db, jobId, dryRun.errors());
            return jobId;
        });
    }

    // ---- Atomic Serialized Commit & Discard ------------------------------------------------------------

    public ImportJobSummary commitJob(DataSource ds, long actorUserId, long jobId) {
        onboardingService.requireAccess(ds, actorUserId);
        return locks.withTransactionLock(ds, COMMIT_LOCK_KEY, COMMIT_LOCK_TIMEOUT_SECONDS, lockedJdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn ->
                        commitJobLocked(lockedJdbc, actorUserId, jobId));
            } catch (SQLException e) {
                throw new UncategorizedSQLException("Committing onboarding import job #" + jobId, null, e);
            }
        });
    }

    public void discardJob(DataSource ds, long actorUserId, long jobId) {
        onboardingService.requireAccess(ds, actorUserId);
        audited(ds, actorUserId, () -> {
            JdbcClient db = JdbcClient.create(ds);
            JobRecord job = loadJobRecord(db, jobId);
            if ("committed".equalsIgnoreCase(job.status())) {
                throw new OnboardingValidationException("Committed import job #" + jobId + " cannot be discarded.");
            }
            if ("discarded".equalsIgnoreCase(job.status())) {
                return null;
            }
            db.sql("""
                    UPDATE dbo.onboarding_import_jobs
                    SET status = N'discarded',
                        staged_payload_json = NULL
                    WHERE id = ?
                    """)
                    .param(jobId)
                    .update();
            return null;
        });
    }

    // ---- Dry-Run Engines -------------------------------------------------------------------------------

    private DryRunResult dryRunCsv(
            JdbcClient db,
            ImportKind kind,
            String sourceFile,
            List<String> headers,
            List<CsvStoredRow> rawRows,
            Map<String, String> columnMap) {
        // Build targetFieldKey -> columnIndex
        Map<String, Integer> headerIndexByNorm = new HashMap<>();
        for (int i = 0; i < headers.size(); i++) {
            headerIndexByNorm.put(LegacyCsvParser.normalizeHeaderKey(headers.get(i)), i);
        }
        Map<String, Integer> targetColIdx = new HashMap<>();
        for (var entry : columnMap.entrySet()) {
            Integer idx = headerIndexByNorm.get(LegacyCsvParser.normalizeHeaderKey(entry.getKey()));
            if (idx != null && entry.getValue() != null && !entry.getValue().isBlank()) {
                targetColIdx.put(entry.getValue(), idx);
            }
        }

        LookupCache cache = LookupCache.load(db);
        List<ImportErrorRow> errors = new ArrayList<>();
        StagedBundleBuilder bundle = new StagedBundleBuilder();
        int createCount = 0;
        int updateCount = 0;
        int skipCount = 0;
        int errorRows = 0;

        for (CsvStoredRow row : rawRows) {
            int lineNum = row.lineNumber();
            Map<String, String> vals = extractMappedValues(row.cells(), targetColIdx);
            int errorsBefore = errors.size();

            switch (kind) {
                case CSV_SCHOOLS -> {
                    String extId = clean(vals.get("external_id"));
                    String name = clean(vals.get("name"));
                    String stateCode = clean(vals.get("state_school_code"));
                    String entityType = normalizeEntityType(clean(vals.get("entity_type")), sourceFile, lineNum, errors);
                    boolean active = parseBoolean(clean(vals.get("active")), true);
                    if (name == null) {
                        addError(errors, sourceFile, lineNum, "error", "name", "Building Name is required.");
                    }
                    if (stateCode != null && stateCode.length() > 20) {
                        addError(errors, sourceFile, lineNum, "error", "state_school_code", "State Building Code exceeds 20 characters.");
                    }
                    if (errors.size() > errorsBefore) {
                        errorRows++;
                        continue;
                    }
                    String effectiveExt = extId != null ? extId : (stateCode != null ? "code:" + stateCode : "name:" + name.toLowerCase(Locale.ROOT));
                    boolean exists = cache.hasSchool(effectiveExt, stateCode, name);
                    bundle.schools.add(new StagedSchool(effectiveExt, truncate(name, 200), stateCode, entityType, active));
                    cache.registerStagedSchool(effectiveExt, stateCode, name);
                    if (exists) {
                        updateCount++;
                    } else {
                        createCount++;
                    }
                }
                case CSV_STAFF -> {
                    String extId = clean(vals.get("external_id"));
                    String email = clean(vals.get("email"));
                    String firstName = clean(vals.get("first_name"));
                    String lastName = clean(vals.get("last_name"));
                    String middleName = clean(vals.get("middle_name"));
                    String pic = clean(vals.get("pic"));
                    String empNo = clean(vals.get("employee_number"));
                    String roleRaw = clean(vals.get("role_key"));
                    String schoolCode = clean(vals.get("school_code"));
                    String jobTitle = clean(vals.get("job_title"));
                    String phone = clean(vals.get("phone"));
                    String room = clean(vals.get("room_number"));
                    LocalDate hireDate = parseDateField(clean(vals.get("hire_date")), sourceFile, lineNum, "hire_date", errors);
                    BigDecimal fte = parseDecimalField(clean(vals.get("fte")), BigDecimal.ONE, BigDecimal.ZERO, new BigDecimal("2.00"),
                            sourceFile, lineNum, "fte", errors);

                    if (email == null) {
                        addError(errors, sourceFile, lineNum, "error", "email", "Work Email is required.");
                    } else if (!EMAIL_PATTERN.matcher(email).matches()) {
                        addError(errors, sourceFile, lineNum, "error", "email", "Work Email is not a valid email address.");
                    }
                    if (firstName == null) {
                        addError(errors, sourceFile, lineNum, "error", "first_name", "First Name is required.");
                    }
                    if (lastName == null) {
                        addError(errors, sourceFile, lineNum, "error", "last_name", "Last Name is required.");
                    }
                    String roleKey = normalizeRoleKey(roleRaw);
                    if (roleRaw != null && roleKey == null) {
                        addError(errors, sourceFile, lineNum, "warning", "role_key",
                                "Unrecognized role '" + roleRaw + "'; defaulting to 'teacher'.");
                        roleKey = "teacher";
                    }
                    if (schoolCode != null && !cache.hasSchool(schoolCode, schoolCode, schoolCode)) {
                        addError(errors, sourceFile, lineNum, "warning", "school_code",
                                "Building '" + schoolCode + "' not found; staff will be imported without a primary building.");
                        schoolCode = null;
                    }
                    if (errors.size() > errorsBefore && hasErrorSince(errors, errorsBefore)) {
                        errorRows++;
                        continue;
                    }
                    String effectiveExt = extId != null ? extId : "email:" + email.toLowerCase(Locale.ROOT);
                    boolean exists = cache.hasStaff(effectiveExt, email, pic);
                    bundle.staff.add(new StagedStaff(
                            effectiveExt,
                            truncate(email.toLowerCase(Locale.ROOT), 320),
                            truncate(firstName, 100),
                            truncate(middleName, 100),
                            truncate(lastName, 100),
                            truncate(pic, 16),
                            truncate(empNo, 40),
                            roleKey != null ? roleKey : "teacher",
                            schoolCode,
                            truncate(jobTitle, 120),
                            truncate(phone, 30),
                            truncate(room, 40),
                            hireDate == null ? null : hireDate.toString(),
                            fte.toPlainString()));
                    cache.registerStagedStaff(effectiveExt, email, pic);
                    if (exists) {
                        updateCount++;
                    } else {
                        createCount++;
                    }
                }
                case CSV_STUDENTS -> {
                    String extId = clean(vals.get("external_id"));
                    String sisId = clean(vals.get("sis_id"));
                    String stateId = clean(vals.get("state_id"));
                    String firstName = clean(vals.get("first_name"));
                    String middleName = clean(vals.get("middle_name"));
                    String lastName = clean(vals.get("last_name"));
                    String preferredFirst = clean(vals.get("preferred_first_name"));
                    LocalDate birthDate = parseDateField(clean(vals.get("birth_date")), sourceFile, lineNum, "birth_date", errors);
                    String gender = normalizeGender(clean(vals.get("gender")));
                    String gradeLevel = normalizeGradeLevel(clean(vals.get("grade_level")));
                    String schoolCode = clean(vals.get("school_code"));
                    LocalDate entryDate = parseDateField(clean(vals.get("entry_date")), sourceFile, lineNum, "entry_date", errors);
                    LocalDate exitDate = parseDateField(clean(vals.get("exit_date")), sourceFile, lineNum, "exit_date", errors);
                    String entryCode = clean(vals.get("entry_code"));
                    String exitCode = clean(vals.get("exit_code"));
                    BigDecimal fte = parseDecimalField(clean(vals.get("fte")), BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE,
                            sourceFile, lineNum, "fte", errors);
                    Integer cohort = parseYearField(clean(vals.get("graduation_cohort_year")), sourceFile, lineNum, "graduation_cohort_year", errors);
                    String status = normalizeStudentStatus(clean(vals.get("status")));

                    if (sisId == null) {
                        addError(errors, sourceFile, lineNum, "error", "sis_id", "Local Student ID is required.");
                    } else if (sisId.length() > 32) {
                        addError(errors, sourceFile, lineNum, "error", "sis_id", "Local Student ID exceeds 32 characters.");
                    }
                    if (firstName == null) {
                        addError(errors, sourceFile, lineNum, "error", "first_name", "First Name is required.");
                    }
                    if (lastName == null) {
                        addError(errors, sourceFile, lineNum, "error", "last_name", "Last Name is required.");
                    }
                    if (gradeLevel == null) {
                        addError(errors, sourceFile, lineNum, "error", "grade_level", "Grade Level is required.");
                    }
                    if (entryDate != null && exitDate != null && exitDate.isBefore(entryDate)) {
                        addError(errors, sourceFile, lineNum, "error", "exit_date", "Exit Date cannot be before Entry Date.");
                    }
                    if (schoolCode == null) {
                        if (cache.soleSchoolCodeOrName() == null) {
                            addError(errors, sourceFile, lineNum, "error", "school_code",
                                    "Building / Track is required when the district does not have a single active school.");
                        }
                    } else if (!cache.hasSchool(schoolCode, schoolCode, schoolCode)) {
                        addError(errors, sourceFile, lineNum, "error", "school_code",
                                "Building '" + schoolCode + "' does not match any existing school code or name.");
                    }

                    if (hasErrorSince(errors, errorsBefore)) {
                        errorRows++;
                        continue;
                    }
                    String effectiveExt = extId != null ? extId : "sis:" + sisId;
                    boolean exists = cache.hasStudent(effectiveExt, sisId, stateId);
                    bundle.students.add(new StagedStudent(
                            effectiveExt,
                            sisId,
                            truncate(stateId, 32),
                            truncate(firstName, 100),
                            truncate(middleName, 100),
                            truncate(lastName, 100),
                            truncate(preferredFirst, 100),
                            birthDate == null ? null : birthDate.toString(),
                            truncate(gender, 20),
                            truncate(gradeLevel, 10),
                            schoolCode,
                            entryDate == null ? null : entryDate.toString(),
                            exitDate == null ? null : exitDate.toString(),
                            truncate(entryCode, 10),
                            truncate(exitCode, 10),
                            fte.toPlainString(),
                            cohort,
                            status));
                    cache.registerStagedStudent(effectiveExt, sisId, stateId);
                    if (exists) {
                        updateCount++;
                    } else {
                        createCount++;
                    }
                }
                case CSV_GUARDIANS -> {
                    String extId = clean(vals.get("external_id"));
                    String studentKey = clean(vals.get("student_sis_id"));
                    String firstName = clean(vals.get("first_name"));
                    String lastName = clean(vals.get("last_name"));
                    String email = clean(vals.get("email"));
                    String phoneMobile = clean(vals.get("phone_mobile"));
                    String phoneHome = clean(vals.get("phone_home"));
                    String phoneWork = clean(vals.get("phone_work"));
                    String relationship = clean(vals.get("relationship"));
                    boolean livesWith = parseBoolean(clean(vals.get("lives_with")), false);
                    Boolean edRights = parseOptionalBoolean(clean(vals.get("educational_rights")));
                    Integer priority = parseIntRange(clean(vals.get("emergency_priority")), 1, 20,
                            sourceFile, lineNum, "emergency_priority", errors);
                    String language = clean(vals.get("preferred_language"));
                    String street1 = clean(vals.get("street_line_1"));
                    String street2 = clean(vals.get("street_line_2"));
                    String city = clean(vals.get("city"));
                    String stateCode = clean(vals.get("state_code"));
                    String postalCode = clean(vals.get("postal_code"));

                    if (studentKey == null) {
                        addError(errors, sourceFile, lineNum, "error", "student_sis_id", "Student Local ID is required.");
                    } else if (!cache.hasStudent(studentKey, studentKey, studentKey)) {
                        addError(errors, sourceFile, lineNum, "error", "student_sis_id",
                                "Student '" + studentKey + "' was not found. Import students before guardians.");
                    }
                    if (firstName == null) {
                        addError(errors, sourceFile, lineNum, "error", "first_name", "Guardian First Name is required.");
                    }
                    if (lastName == null) {
                        addError(errors, sourceFile, lineNum, "error", "last_name", "Guardian Last Name is required.");
                    }
                    if (email != null && !EMAIL_PATTERN.matcher(email).matches()) {
                        addError(errors, sourceFile, lineNum, "error", "email", "Guardian Email is not a valid email address.");
                    }
                    if (stateCode != null && !STATE_TWO_LETTER.matcher(stateCode).matches()) {
                        addError(errors, sourceFile, lineNum, "error", "state_code", "State must be a 2-letter code (e.g. MI).");
                    }
                    if (hasErrorSince(errors, errorsBefore)) {
                        errorRows++;
                        continue;
                    }
                    String effectiveExt = extId != null
                            ? extId
                            : (email != null
                                    ? "email:" + email.toLowerCase(Locale.ROOT)
                                    : "grd:" + firstName.toLowerCase(Locale.ROOT) + ":" + lastName.toLowerCase(Locale.ROOT)
                                            + ":" + (phoneMobile != null ? phoneMobile : studentKey));
                    boolean exists = cache.hasGuardian(effectiveExt, email);
                    bundle.guardians.add(new StagedGuardian(
                            effectiveExt,
                            List.of(studentKey),
                            truncate(firstName, 100),
                            truncate(lastName, 100),
                            email == null ? null : truncate(email.toLowerCase(Locale.ROOT), 320),
                            truncate(phoneMobile, 30),
                            truncate(phoneHome, 30),
                            truncate(phoneWork, 30),
                            truncate(relationship != null ? relationship : "Guardian", 50),
                            livesWith,
                            edRights,
                            priority,
                            truncate(language, 50),
                            truncate(street1, 200),
                            truncate(street2, 200),
                            truncate(city, 100),
                            stateCode == null ? null : stateCode.toUpperCase(Locale.ROOT),
                            truncate(postalCode, 10)));
                    cache.registerStagedGuardian(effectiveExt, email);
                    if (exists) {
                        updateCount++;
                    } else {
                        createCount++;
                    }
                }
                case CSV_SCHEDULES -> {
                    String extId = clean(vals.get("external_id"));
                    String schoolCode = clean(vals.get("school_code"));
                    String courseCode = clean(vals.get("course_code"));
                    String courseTitle = clean(vals.get("course_title"));
                    String department = clean(vals.get("department"));
                    BigDecimal credits = parseDecimalField(clean(vals.get("credits")), BigDecimal.ONE, BigDecimal.ZERO, new BigDecimal("20.00"),
                            sourceFile, lineNum, "credits", errors);
                    String sectionNumber = clean(vals.get("section_number"));
                    String termCode = clean(vals.get("term_code"));
                    String periodCode = clean(vals.get("period_code"));
                    String room = clean(vals.get("room"));
                    String teacherRef = clean(vals.get("teacher_email"));
                    String studentRef = clean(vals.get("student_sis_id"));
                    LocalDate startDate = parseDateField(clean(vals.get("start_date")), sourceFile, lineNum, "start_date", errors);
                    LocalDate endDate = parseDateField(clean(vals.get("end_date")), sourceFile, lineNum, "end_date", errors);

                    if (courseCode == null) {
                        addError(errors, sourceFile, lineNum, "error", "course_code", "Course Code is required.");
                    }
                    if (sectionNumber == null) {
                        addError(errors, sourceFile, lineNum, "error", "section_number", "Section Number is required.");
                    }
                    if (schoolCode == null) {
                        if (cache.soleSchoolCodeOrName() == null) {
                            addError(errors, sourceFile, lineNum, "error", "school_code",
                                    "Building / Track is required when the district has multiple schools.");
                        }
                    } else if (!cache.hasSchool(schoolCode, schoolCode, schoolCode)) {
                        addError(errors, sourceFile, lineNum, "error", "school_code",
                                "Building '" + schoolCode + "' does not match any existing school.");
                    }
                    if (studentRef != null && !cache.hasStudent(studentRef, studentRef, studentRef)) {
                        addError(errors, sourceFile, lineNum, "error", "student_sis_id",
                                "Student '" + studentRef + "' was not found.");
                    }
                    if (teacherRef != null && !cache.hasStaff(teacherRef, teacherRef, teacherRef)) {
                        addError(errors, sourceFile, lineNum, "warning", "teacher_email",
                                "Teacher '" + teacherRef + "' not found; section will be created without a teacher assignment.");
                        teacherRef = null;
                    }
                    if (startDate != null && endDate != null && endDate.isBefore(startDate)) {
                        addError(errors, sourceFile, lineNum, "error", "end_date", "Schedule End Date cannot be before Start Date.");
                    }
                    if (hasErrorSince(errors, errorsBefore)) {
                        errorRows++;
                        continue;
                    }

                    String courseExt = "course:" + courseCode.toLowerCase(Locale.ROOT);
                    String sectionExt = extId != null
                            ? extId
                            : "sec:" + (schoolCode != null ? schoolCode : "default") + ":" + courseCode + ":" + sectionNumber;

                    if (cache.registerStagedCourseIfNew(courseExt, courseCode)) {
                        bundle.courses.add(new StagedCourse(
                                courseExt,
                                schoolCode,
                                truncate(courseCode, 40),
                                truncate(courseTitle != null ? courseTitle : courseCode, 160),
                                truncate(department, 64),
                                credits.toPlainString()));
                    }
                    boolean sectionExists = cache.hasSection(sectionExt, courseCode, sectionNumber);
                    if (cache.registerStagedSectionIfNew(sectionExt, courseCode, sectionNumber)) {
                        bundle.sections.add(new StagedSection(
                                sectionExt,
                                schoolCode,
                                courseExt,
                                courseCode,
                                truncate(sectionNumber, 24),
                                termCode,
                                truncate(periodCode, 20),
                                truncate(room, 40)));
                    }
                    if (teacherRef != null) {
                        String stExt = "st:" + sectionExt + ":" + teacherRef.toLowerCase(Locale.ROOT);
                        if (cache.registerStagedLinkIfNew(stExt)) {
                            bundle.sectionTeachers.add(new StagedSectionTeacher(
                                    stExt, sectionExt, teacherRef, "primary",
                                    startDate == null ? null : startDate.toString(),
                                    endDate == null ? null : endDate.toString()));
                        }
                    }
                    if (studentRef != null) {
                        String schedExt = "sched:" + sectionExt + ":" + studentRef.toLowerCase(Locale.ROOT);
                        boolean schedExists = cache.hasSchedule(schedExt);
                        if (cache.registerStagedLinkIfNew(schedExt)) {
                            bundle.studentSchedules.add(new StagedStudentSchedule(
                                    schedExt, sectionExt, studentRef,
                                    startDate == null ? null : startDate.toString(),
                                    endDate == null ? null : endDate.toString()));
                        }
                        if (schedExists) {
                            updateCount++;
                        } else {
                            createCount++;
                        }
                    } else if (sectionExists) {
                        updateCount++;
                    } else {
                        createCount++;
                    }
                }
                default -> skipCount++;
            }
        }

        return new DryRunResult(
                rawRows.size(),
                createCount,
                updateCount,
                skipCount,
                errorRows,
                errors,
                bundle.toBundle(),
                bundle.entityBreakdown());
    }

    private DryRunResult dryRunOneRoster(JdbcClient db, Map<String, byte[]> entries) {
        LookupCache cache = LookupCache.load(db);
        List<ImportErrorRow> errors = new ArrayList<>();
        StagedBundleBuilder bundle = new StagedBundleBuilder();
        int totalRows = 0;
        int createCount = 0;
        int updateCount = 0;
        int skipCount = 0;
        int errorRows = 0;

        // 1. orgs.csv
        if (entries.containsKey("orgs.csv")) {
            ParsedCsv orgs = LegacyCsvParser.parseCsv(entries.get("orgs.csv"), "orgs.csv");
            List<Map<String, String>> rows = orgs.toHeaderMaps();
            for (int i = 0; i < rows.size(); i++) {
                totalRows++;
                int line = orgs.rows().get(i).lineNumber();
                Map<String, String> r = rows.get(i);
                if (isOneRosterDeleted(r)) {
                    skipCount++;
                    continue;
                }
                String extId = clean(r.get("sourcedid"));
                String name = clean(r.get("name"));
                String type = clean(r.get("type"));
                String identifier = clean(r.get("identifier"));
                if (extId == null || name == null) {
                    addError(errors, "orgs.csv", line, "error", "sourcedId", "sourcedId and name are required.");
                    errorRows++;
                    continue;
                }
                if (type != null && !type.equalsIgnoreCase("school")) {
                    // District/national/state org rows are skipped cleanly.
                    skipCount++;
                    continue;
                }
                boolean exists = cache.hasSchool(extId, identifier, name);
                bundle.schools.add(new StagedSchool(
                        truncate(extId, 160),
                        truncate(name, 200),
                        truncate(identifier, 20),
                        "lea_school",
                        true));
                cache.registerStagedSchool(extId, identifier, name);
                if (exists) {
                    updateCount++;
                } else {
                    createCount++;
                }
            }
        }

        // 2. academicSessions.csv
        if (entries.containsKey("academicsessions.csv")) {
            ParsedCsv sessions = LegacyCsvParser.parseCsv(entries.get("academicsessions.csv"), "academicSessions.csv");
            List<Map<String, String>> rows = sessions.toHeaderMaps();
            // First pass: schoolYear rows
            for (int i = 0; i < rows.size(); i++) {
                Map<String, String> r = rows.get(i);
                int line = sessions.rows().get(i).lineNumber();
                String type = clean(r.get("type"));
                if (type == null || !type.equalsIgnoreCase("schoolyear")) {
                    continue;
                }
                totalRows++;
                if (isOneRosterDeleted(r)) {
                    skipCount++;
                    continue;
                }
                String extId = clean(r.get("sourcedid"));
                String title = clean(r.get("title"));
                LocalDate start = parseDateField(clean(r.get("startdate")), "academicSessions.csv", line, "startDate", errors);
                LocalDate end = parseDateField(clean(r.get("enddate")), "academicSessions.csv", line, "endDate", errors);
                if (extId == null || title == null || start == null || end == null || !end.isAfter(start)) {
                    addError(errors, "academicSessions.csv", line, "error", "schoolYear",
                            "schoolYear requires sourcedId, title, startDate, and endDate after startDate.");
                    errorRows++;
                    continue;
                }
                String yearName = normalizeSchoolYearName(title, start, end);
                boolean exists = cache.hasSchoolYear(extId, yearName);
                bundle.schoolYears.add(new StagedSchoolYear(truncate(extId, 160), yearName, start.toString(), end.toString()));
                cache.registerStagedSchoolYear(extId, yearName);
                if (exists) {
                    updateCount++;
                } else {
                    createCount++;
                }
            }
            // Second pass: term / semester / gradingPeriod rows
            for (int i = 0; i < rows.size(); i++) {
                Map<String, String> r = rows.get(i);
                int line = sessions.rows().get(i).lineNumber();
                String type = clean(r.get("type"));
                if (type != null && type.equalsIgnoreCase("schoolyear")) {
                    continue;
                }
                totalRows++;
                if (isOneRosterDeleted(r)) {
                    skipCount++;
                    continue;
                }
                String extId = clean(r.get("sourcedid"));
                String title = clean(r.get("title"));
                String parentExt = clean(r.get("parentsourcedid"));
                LocalDate start = parseDateField(clean(r.get("startdate")), "academicSessions.csv", line, "startDate", errors);
                LocalDate end = parseDateField(clean(r.get("enddate")), "academicSessions.csv", line, "endDate", errors);
                if (extId == null || title == null || start == null || end == null || end.isBefore(start)) {
                    addError(errors, "academicSessions.csv", line, "error", "term",
                            "Term session requires sourcedId, title, startDate, and endDate on or after startDate.");
                    errorRows++;
                    continue;
                }
                String termKind = mapOneRosterTermKind(type, title);
                String termCode = deriveTermCode(title, extId);
                boolean exists = cache.hasTerm(extId, title, termCode);
                bundle.terms.add(new StagedTerm(
                        truncate(extId, 160),
                        truncate(parentExt, 160),
                        truncate(title, 100),
                        truncate(termCode, 20),
                        termKind,
                        start.toString(),
                        end.toString()));
                cache.registerStagedTerm(extId, title, termCode);
                if (exists) {
                    updateCount++;
                } else {
                    createCount++;
                }
            }
        }

        // 3. Optional roles.csv (OneRoster 1.2) and demographics.csv
        Map<String, String[]> rolesByUser = new HashMap<>();
        if (entries.containsKey("roles.csv")) {
            ParsedCsv rolesCsv = LegacyCsvParser.parseCsv(entries.get("roles.csv"), "roles.csv");
            Set<String> primaryUsers = new HashSet<>();
            for (Map<String, String> r : rolesCsv.toHeaderMaps()) {
                if (isOneRosterDeleted(r)) {
                    continue;
                }
                String userId = clean(r.get("usersourcedid"));
                String role = clean(r.get("role"));
                String orgId = clean(r.get("orgsourcedid"));
                boolean isPrimary = "primary".equalsIgnoreCase(clean(r.get("roletype")));
                if (userId != null && role != null) {
                    if (!rolesByUser.containsKey(userId) || (isPrimary && !primaryUsers.contains(userId))) {
                        rolesByUser.put(userId, new String[] {role, orgId});
                        if (isPrimary) {
                            primaryUsers.add(userId);
                        }
                    }
                }
            }
        }
        Map<String, Map<String, String>> demographicsByUser = new HashMap<>();
        if (entries.containsKey("demographics.csv")) {
            ParsedCsv demoCsv = LegacyCsvParser.parseCsv(entries.get("demographics.csv"), "demographics.csv");
            for (Map<String, String> r : demoCsv.toHeaderMaps()) {
                if (isOneRosterDeleted(r)) {
                    continue;
                }
                String userId = clean(r.get("sourcedid"));
                if (userId != null) {
                    demographicsByUser.put(userId, r);
                }
            }
        }

        // Pre-scan enrollments.csv to infer school for students lacking orgSourcedIds
        Map<String, String> inferredSchoolByUser = new HashMap<>();
        if (entries.containsKey("enrollments.csv")) {
            ParsedCsv enrPreview = LegacyCsvParser.parseCsv(entries.get("enrollments.csv"), "enrollments.csv");
            for (Map<String, String> r : enrPreview.toHeaderMaps()) {
                if (isOneRosterDeleted(r)) {
                    continue;
                }
                String uid = clean(r.get("usersourcedid"));
                String sid = clean(r.get("schoolsourcedid"));
                if (uid != null && sid != null) {
                    inferredSchoolByUser.putIfAbsent(uid, sid);
                }
            }
        }

        // 4. users.csv (staff, students, guardians)
        Map<String, List<String>> guardianToStudents = new LinkedHashMap<>();
        List<Map<String, String>> deferredGuardians = new ArrayList<>();
        List<Integer> deferredGuardianLines = new ArrayList<>();
        Set<String> studentExtIdsInZip = new HashSet<>();

        if (entries.containsKey("users.csv")) {
            ParsedCsv users = LegacyCsvParser.parseCsv(entries.get("users.csv"), "users.csv");
            List<Map<String, String>> rows = users.toHeaderMaps();
            for (int i = 0; i < rows.size(); i++) {
                totalRows++;
                int line = users.rows().get(i).lineNumber();
                Map<String, String> r = rows.get(i);
                if (isOneRosterDeleted(r)) {
                    skipCount++;
                    continue;
                }
                String extId = clean(r.get("sourcedid"));
                if (extId == null) {
                    addError(errors, "users.csv", line, "error", "sourcedId", "sourcedId is required.");
                    errorRows++;
                    continue;
                }
                String[] role12 = rolesByUser.get(extId);
                String rawRole = role12 != null && role12[0] != null ? role12[0] : clean(r.get("role"));
                String roleLower = rawRole == null ? "" : rawRole.toLowerCase(Locale.ROOT);
                String primaryOrg = resolveOneRosterOrgRef(
                        cache,
                        clean(r.get("primaryorgsourcedid")),
                        role12 != null ? role12[1] : null,
                        clean(r.get("orgsourcedids")),
                        inferredSchoolByUser.get(extId));

                String firstName = firstNonBlank(clean(r.get("givenname")), clean(r.get("firstname")));
                String lastName = firstNonBlank(clean(r.get("familyname")), clean(r.get("lastname")));
                String middleName = clean(r.get("middlename"));
                String preferredFirst = firstNonBlank(clean(r.get("preferredfirstname")), clean(r.get("preferredgivenname")));
                String identifier = clean(r.get("identifier"));
                String email = clean(r.get("email"));
                String phone = firstNonBlank(clean(r.get("sms")), clean(r.get("phone")));

                if (firstName == null || lastName == null) {
                    addError(errors, "users.csv", line, "error", "givenName", "givenName and familyName are required.");
                    errorRows++;
                    continue;
                }

                if ("student".equals(roleLower)) {
                    String sisId = firstNonBlank(identifier, clean(r.get("username")), extId);
                    String stateId = extractOneRosterStateId(clean(r.get("userids")), clean(r.get("usermasteridentifier")));
                    Map<String, String> demo = demographicsByUser.get(extId);
                    LocalDate birthDate = demo == null
                            ? null
                            : parseDateField(clean(demo.get("birthdate")), "demographics.csv", line, "birthDate", errors);
                    String gender = demo == null ? null : normalizeGender(clean(demo.get("sex")));
                    String grade = normalizeGradeLevel(firstCsvToken(clean(r.get("grades"))));
                    if (grade == null) {
                        grade = "09";
                    }
                    if (primaryOrg == null && cache.soleSchoolCodeOrName() == null) {
                        addError(errors, "users.csv", line, "error", "orgSourcedIds",
                                "Student '" + extId + "' could not be matched to a school.");
                        errorRows++;
                        continue;
                    }
                    if (primaryOrg != null && !cache.hasSchool(primaryOrg, primaryOrg, primaryOrg)) {
                        addError(errors, "users.csv", line, "error", "orgSourcedIds",
                                "Student '" + extId + "' references unknown school '" + primaryOrg + "'.");
                        errorRows++;
                        continue;
                    }
                    for (String agentId : splitListTokens(clean(r.get("agentsourcedids")))) {
                        guardianToStudents.computeIfAbsent(agentId, k -> new ArrayList<>()).add(extId);
                    }
                    boolean exists = cache.hasStudent(extId, sisId, stateId);
                    bundle.students.add(new StagedStudent(
                            truncate(extId, 160),
                            truncate(sisId, 32),
                            truncate(stateId, 32),
                            truncate(firstName, 100),
                            truncate(middleName, 100),
                            truncate(lastName, 100),
                            truncate(preferredFirst, 100),
                            birthDate == null ? null : birthDate.toString(),
                            truncate(gender, 20),
                            truncate(grade, 10),
                            primaryOrg,
                            null,
                            null,
                            null,
                            null,
                            "1.00",
                            null,
                            "active"));
                    cache.registerStagedStudent(extId, sisId, stateId);
                    studentExtIdsInZip.add(extId);
                    if (exists) {
                        updateCount++;
                    } else {
                        createCount++;
                    }
                } else if (ONEROSTER_STAFF_ROLES.contains(roleLower)) {
                    String staffEmail = email != null
                            ? email.toLowerCase(Locale.ROOT)
                            : (clean(r.get("username")) != null && EMAIL_PATTERN.matcher(clean(r.get("username"))).matches()
                                    ? clean(r.get("username")).toLowerCase(Locale.ROOT)
                                    : null);
                    if (staffEmail == null || !EMAIL_PATTERN.matcher(staffEmail).matches()) {
                        addError(errors, "users.csv", line, "error", "email",
                                "Staff user '" + extId + "' requires a valid email address.");
                        errorRows++;
                        continue;
                    }
                    String mappedRole = mapOneRosterStaffRole(roleLower);
                    String pic = extractOneRosterPic(clean(r.get("userids")));
                    String schoolRef = (primaryOrg != null && cache.hasSchool(primaryOrg, primaryOrg, primaryOrg))
                            ? primaryOrg
                            : null;
                    boolean exists = cache.hasStaff(extId, staffEmail, pic);
                    bundle.staff.add(new StagedStaff(
                            truncate(extId, 160),
                            truncate(staffEmail, 320),
                            truncate(firstName, 100),
                            truncate(middleName, 100),
                            truncate(lastName, 100),
                            truncate(pic, 16),
                            truncate(identifier, 40),
                            mappedRole,
                            schoolRef,
                            null,
                            truncate(phone, 30),
                            null,
                            null,
                            "1.00"));
                    cache.registerStagedStaff(extId, staffEmail, pic);
                    if (exists) {
                        updateCount++;
                    } else {
                        createCount++;
                    }
                } else if (ONEROSTER_GUARDIAN_ROLES.contains(roleLower)) {
                    deferredGuardians.add(r);
                    deferredGuardianLines.add(line);
                } else {
                    addError(errors, "users.csv", line, "error", "role",
                            "Unsupported OneRoster user role: '" + (rawRole == null ? "" : rawRole) + "'.");
                    errorRows++;
                }
            }
        }

        // Resolve guardians after all students are registered
        for (int i = 0; i < deferredGuardians.size(); i++) {
            Map<String, String> r = deferredGuardians.get(i);
            int line = deferredGuardianLines.get(i);
            String extId = clean(r.get("sourcedid"));
            String firstName = firstNonBlank(clean(r.get("givenname")), clean(r.get("firstname")));
            String lastName = firstNonBlank(clean(r.get("familyname")), clean(r.get("lastname")));
            String email = clean(r.get("email"));
            if (email != null && !EMAIL_PATTERN.matcher(email).matches()) {
                addError(errors, "users.csv", line, "warning", "email", "Guardian email is malformed and was skipped.");
                email = null;
            }
            Set<String> linkedStudents = new LinkedHashSet<>();
            for (String agentId : splitListTokens(clean(r.get("agentsourcedids")))) {
                if (studentExtIdsInZip.contains(agentId) || cache.hasStudent(agentId, agentId, agentId)) {
                    linkedStudents.add(agentId);
                }
            }
            List<String> reverseLinks = guardianToStudents.get(extId);
            if (reverseLinks != null) {
                linkedStudents.addAll(reverseLinks);
            }
            boolean exists = cache.hasGuardian(extId, email);
            bundle.guardians.add(new StagedGuardian(
                    truncate(extId, 160),
                    List.copyOf(linkedStudents),
                    truncate(firstName, 100),
                    truncate(lastName, 100),
                    email == null ? null : truncate(email.toLowerCase(Locale.ROOT), 320),
                    truncate(clean(r.get("sms")), 30),
                    truncate(clean(r.get("phone")), 30),
                    null,
                    "Guardian",
                    false,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null));
            cache.registerStagedGuardian(extId, email);
            if (exists) {
                updateCount++;
            } else {
                createCount++;
            }
        }

        // 5. courses.csv
        if (entries.containsKey("courses.csv")) {
            ParsedCsv courses = LegacyCsvParser.parseCsv(entries.get("courses.csv"), "courses.csv");
            List<Map<String, String>> rows = courses.toHeaderMaps();
            for (int i = 0; i < rows.size(); i++) {
                totalRows++;
                int line = courses.rows().get(i).lineNumber();
                Map<String, String> r = rows.get(i);
                if (isOneRosterDeleted(r)) {
                    skipCount++;
                    continue;
                }
                String extId = clean(r.get("sourcedid"));
                String title = clean(r.get("title"));
                String code = firstNonBlank(clean(r.get("coursecode")), extId);
                String orgId = clean(r.get("orgsourcedid"));
                String dept = firstCsvToken(clean(r.get("subjects")));
                if (extId == null || title == null) {
                    addError(errors, "courses.csv", line, "error", "sourcedId", "sourcedId and title are required.");
                    errorRows++;
                    continue;
                }
                String schoolRef = (orgId != null && cache.hasSchool(orgId, orgId, orgId)) ? orgId : null;
                boolean exists = cache.hasCourse(extId, code);
                bundle.courses.add(new StagedCourse(
                        truncate(extId, 160),
                        schoolRef,
                        truncate(code, 40),
                        truncate(title, 160),
                        truncate(dept, 64),
                        "1.00"));
                cache.registerStagedCourseIfNew(extId, code);
                if (exists) {
                    updateCount++;
                } else {
                    createCount++;
                }
            }
        }

        // 6. classes.csv
        if (entries.containsKey("classes.csv")) {
            ParsedCsv classes = LegacyCsvParser.parseCsv(entries.get("classes.csv"), "classes.csv");
            List<Map<String, String>> rows = classes.toHeaderMaps();
            for (int i = 0; i < rows.size(); i++) {
                totalRows++;
                int line = classes.rows().get(i).lineNumber();
                Map<String, String> r = rows.get(i);
                if (isOneRosterDeleted(r)) {
                    skipCount++;
                    continue;
                }
                String extId = clean(r.get("sourcedid"));
                String courseExt = clean(r.get("coursesourcedid"));
                String schoolExt = clean(r.get("schoolsourcedid"));
                String termExt = firstCsvToken(clean(r.get("termsourcedids")));
                String sectionNum = firstNonBlank(clean(r.get("classcode")), extId);
                String room = clean(r.get("location"));
                String period = firstCsvToken(clean(r.get("periods")));

                if (extId == null || courseExt == null) {
                    addError(errors, "classes.csv", line, "error", "sourcedId", "sourcedId and courseSourcedId are required.");
                    errorRows++;
                    continue;
                }
                if (!cache.hasCourse(courseExt, courseExt)) {
                    addError(errors, "classes.csv", line, "error", "courseSourcedId",
                            "Class '" + extId + "' references unknown course '" + courseExt + "'.");
                    errorRows++;
                    continue;
                }
                if (schoolExt == null && cache.soleSchoolCodeOrName() == null) {
                    addError(errors, "classes.csv", line, "error", "schoolSourcedId",
                            "Class '" + extId + "' requires schoolSourcedId.");
                    errorRows++;
                    continue;
                }
                if (schoolExt != null && !cache.hasSchool(schoolExt, schoolExt, schoolExt)) {
                    addError(errors, "classes.csv", line, "error", "schoolSourcedId",
                            "Class '" + extId + "' references unknown school '" + schoolExt + "'.");
                    errorRows++;
                    continue;
                }
                boolean exists = cache.hasSection(extId, courseExt, sectionNum);
                bundle.sections.add(new StagedSection(
                        truncate(extId, 160),
                        schoolExt,
                        truncate(courseExt, 160),
                        courseExt,
                        truncate(sectionNum, 24),
                        termExt,
                        truncate(period, 20),
                        truncate(room, 40)));
                cache.registerStagedSectionIfNew(extId, courseExt, sectionNum);
                if (exists) {
                    updateCount++;
                } else {
                    createCount++;
                }
            }
        }

        // 7. enrollments.csv
        if (entries.containsKey("enrollments.csv")) {
            ParsedCsv enr = LegacyCsvParser.parseCsv(entries.get("enrollments.csv"), "enrollments.csv");
            List<Map<String, String>> rows = enr.toHeaderMaps();
            for (int i = 0; i < rows.size(); i++) {
                totalRows++;
                int line = enr.rows().get(i).lineNumber();
                Map<String, String> r = rows.get(i);
                if (isOneRosterDeleted(r)) {
                    skipCount++;
                    continue;
                }
                String extId = clean(r.get("sourcedid"));
                String classExt = clean(r.get("classsourcedid"));
                String userExt = clean(r.get("usersourcedid"));
                String role = clean(r.get("role"));
                String roleLower = role == null ? "" : role.toLowerCase(Locale.ROOT);
                boolean isPrimary = parseBoolean(clean(r.get("primary")), true);
                LocalDate begin = parseDateField(clean(r.get("begindate")), "enrollments.csv", line, "beginDate", errors);
                LocalDate end = parseDateField(clean(r.get("enddate")), "enrollments.csv", line, "endDate", errors);

                if (extId == null || classExt == null || userExt == null) {
                    addError(errors, "enrollments.csv", line, "error", "sourcedId",
                            "sourcedId, classSourcedId, and userSourcedId are required.");
                    errorRows++;
                    continue;
                }
                if (!cache.hasSection(classExt, classExt, classExt)) {
                    addError(errors, "enrollments.csv", line, "error", "classSourcedId",
                            "Enrollment '" + extId + "' references unknown class '" + classExt + "'.");
                    errorRows++;
                    continue;
                }
                if (begin != null && end != null && end.isBefore(begin)) {
                    addError(errors, "enrollments.csv", line, "error", "endDate", "endDate cannot be before beginDate.");
                    errorRows++;
                    continue;
                }

                if ("teacher".equals(roleLower) || "aide".equals(roleLower) || "proctor".equals(roleLower)) {
                    if (!cache.hasStaff(userExt, userExt, userExt)) {
                        addError(errors, "enrollments.csv", line, "error", "userSourcedId",
                                "Teacher enrollment '" + extId + "' references unknown staff user '" + userExt + "'.");
                        errorRows++;
                        continue;
                    }
                    String teacherRole = "aide".equals(roleLower) ? "aide" : (isPrimary ? "primary" : "co_teacher");
                    boolean exists = cache.hasSectionTeacher(extId);
                    bundle.sectionTeachers.add(new StagedSectionTeacher(
                            truncate(extId, 160),
                            classExt,
                            userExt,
                            teacherRole,
                            begin == null ? null : begin.toString(),
                            end == null ? null : end.toString()));
                    if (exists) {
                        updateCount++;
                    } else {
                        createCount++;
                    }
                } else if ("student".equals(roleLower)) {
                    if (!cache.hasStudent(userExt, userExt, userExt)) {
                        addError(errors, "enrollments.csv", line, "error", "userSourcedId",
                                "Student enrollment '" + extId + "' references unknown student '" + userExt + "'.");
                        errorRows++;
                        continue;
                    }
                    boolean exists = cache.hasSchedule(extId);
                    bundle.studentSchedules.add(new StagedStudentSchedule(
                            truncate(extId, 160),
                            classExt,
                            userExt,
                            begin == null ? null : begin.toString(),
                            end == null ? null : end.toString()));
                    if (exists) {
                        updateCount++;
                    } else {
                        createCount++;
                    }
                } else {
                    skipCount++;
                }
            }
        }

        return new DryRunResult(
                totalRows,
                createCount,
                updateCount,
                skipCount,
                errorRows,
                errors,
                bundle.toBundle(),
                bundle.entityBreakdown());
    }

    private DryRunResult dryRunMsdsXml(JdbcClient db, String fileName, Element root) {
        LookupCache cache = LookupCache.load(db);
        List<ImportErrorRow> errors = new ArrayList<>();
        StagedBundleBuilder bundle = new StagedBundleBuilder();
        int createCount = 0;
        int updateCount = 0;
        int skipCount = 0;
        int errorRows = 0;

        List<Element> studentEls = LegacyCsvParser.descendantElements(
                root, "StudentRecord", "Student", "StudentRecordMaintenance", "GeneralCollection");
        if (studentEls.isEmpty()) {
            throw new OnboardingValidationException(
                    "MSDS XML contains no <StudentRecord>, <StudentRecordMaintenance>, or <GeneralCollection> elements.");
        }

        Set<String> autoProvisionedSchools = new HashSet<>();
        for (int idx = 0; idx < studentEls.size(); idx++) {
            int rowNum = idx + 1;
            Element studentEl = studentEls.get(idx);
            int errorsBefore = errors.size();

            Element personal = LegacyCsvParser.childElement(studentEl, "PersonalCore", "Personal");
            Element schoolDemo = LegacyCsvParser.childElement(studentEl, "SchoolDemographics", "SchoolDemographic");
            Element enrollment = LegacyCsvParser.childElement(studentEl, "Enrollment");
            Element membership = LegacyCsvParser.childElement(studentEl, "Membership");

            // Intentionally NEVER reads <SpecialEducation>, <ProgramIndicators>, health, or stability nodes.
            String uic = firstNonBlank(
                    LegacyCsvParser.childText(personal, "UIC", "StateStudentId"),
                    LegacyCsvParser.childText(studentEl, "UIC"));
            String localId = firstNonBlank(
                    LegacyCsvParser.childText(personal, "LocalStudentId", "LocalID", "StudentId", "DistrictStudentId"),
                    LegacyCsvParser.childText(schoolDemo, "StudentIdNumber", "LocalStudentId", "DistrictStudentId"),
                    uic);
            String firstName = firstNonBlank(
                    LegacyCsvParser.childText(personal, "FirstName", "LegalFirstName"),
                    LegacyCsvParser.childText(studentEl, "FirstName"));
            String middleName = LegacyCsvParser.childText(personal, "MiddleName", "LegalMiddleName");
            String lastName = firstNonBlank(
                    LegacyCsvParser.childText(personal, "LastName", "LegalLastName"),
                    LegacyCsvParser.childText(studentEl, "LastName"));
            LocalDate birthDate = parseDateField(
                    LegacyCsvParser.childText(personal, "DateOfBirth", "DOB", "BirthDate"),
                    fileName, rowNum, "DateOfBirth", errors);
            String gender = normalizeGender(LegacyCsvParser.childText(personal, "Gender", "Sex"));

            String facilityCode = firstNonBlank(
                    LegacyCsvParser.childText(schoolDemo, "SchoolFacilityNumber", "FacilityCode", "BuildingCode", "SchoolCode"),
                    LegacyCsvParser.childText(studentEl, "SchoolFacilityNumber", "FacilityCode"));
            String gradeLevel = normalizeGradeLevel(firstNonBlank(
                    LegacyCsvParser.childText(schoolDemo, "GradeOrSetting", "GradeLevel", "Grade"),
                    LegacyCsvParser.childText(studentEl, "GradeOrSetting", "GradeLevel")));

            LocalDate entryDate = parseDateField(
                    LegacyCsvParser.childText(enrollment, "EnrollmentDate", "EntryDate", "StartDate"),
                    fileName, rowNum, "EnrollmentDate", errors);
            String entryCode = LegacyCsvParser.childText(enrollment, "EntryCode");
            LocalDate exitDate = parseDateField(
                    LegacyCsvParser.childText(enrollment, "ExitDate", "EndDate"),
                    fileName, rowNum, "ExitDate", errors);
            String exitCode = LegacyCsvParser.childText(enrollment, "ExitStatus", "ExitCode");
            BigDecimal fte = parseDecimalField(
                    LegacyCsvParser.childText(membership, "FTE"),
                    BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE, fileName, rowNum, "FTE", errors);

            if (localId == null) {
                addError(errors, fileName, rowNum, "error", "UIC", "Student record requires a UIC or LocalStudentId.");
            }
            if (firstName == null) {
                addError(errors, fileName, rowNum, "error", "FirstName", "FirstName is required in PersonalCore.");
            }
            if (lastName == null) {
                addError(errors, fileName, rowNum, "error", "LastName", "LastName is required in PersonalCore.");
            }
            if (gradeLevel == null) {
                addError(errors, fileName, rowNum, "error", "GradeOrSetting", "GradeOrSetting is required in SchoolDemographics.");
            }
            if (entryDate != null && exitDate != null && exitDate.isBefore(entryDate)) {
                addError(errors, fileName, rowNum, "error", "ExitDate", "ExitDate cannot be before EnrollmentDate.");
            }
            if (facilityCode == null && cache.soleSchoolCodeOrName() == null) {
                addError(errors, fileName, rowNum, "error", "SchoolFacilityNumber",
                        "SchoolFacilityNumber is required when no single default school exists.");
            }

            if (hasErrorSince(errors, errorsBefore)) {
                errorRows++;
                continue;
            }

            // If facilityCode is provided and does not exist yet in dbo.schools, stage a building record cleanly.
            if (facilityCode != null
                    && !cache.hasSchool(facilityCode, facilityCode, facilityCode)
                    && autoProvisionedSchools.add(facilityCode.toLowerCase(Locale.ROOT))) {
                String schExt = "msds:school:" + facilityCode;
                bundle.schools.add(new StagedSchool(
                        schExt,
                        "School " + facilityCode,
                        truncate(facilityCode, 20),
                        "lea_school",
                        true));
                cache.registerStagedSchool(schExt, facilityCode, "School " + facilityCode);
                createCount++;
            }

            String effectiveExt = uic != null ? "msds:uic:" + uic : "msds:local:" + localId;
            boolean exists = cache.hasStudent(effectiveExt, localId, uic);
            String status = (exitDate != null) ? "withdrawn" : "active";
            bundle.students.add(new StagedStudent(
                    truncate(effectiveExt, 160),
                    truncate(localId, 32),
                    truncate(uic, 32),
                    truncate(firstName, 100),
                    truncate(middleName, 100),
                    truncate(lastName, 100),
                    null,
                    birthDate == null ? null : birthDate.toString(),
                    truncate(gender, 20),
                    truncate(gradeLevel, 10),
                    facilityCode,
                    entryDate == null ? null : entryDate.toString(),
                    exitDate == null ? null : exitDate.toString(),
                    truncate(entryCode, 10),
                    truncate(exitCode, 10),
                    fte.toPlainString(),
                    null,
                    status));
            cache.registerStagedStudent(effectiveExt, localId, uic);
            if (exists) {
                updateCount++;
            } else {
                createCount++;
            }
        }

        return new DryRunResult(
                studentEls.size(),
                createCount,
                updateCount,
                skipCount,
                errorRows,
                errors,
                bundle.toBundle(),
                bundle.entityBreakdown());
    }

    // ---- Atomic Commit Implementation ------------------------------------------------------------------

    private ImportJobSummary commitJobLocked(JdbcClient db, long actorUserId, long jobId) {
        JobRecord job = loadJobRecord(db, jobId);
        if (!"staged".equalsIgnoreCase(job.status())) {
            throw new OnboardingValidationException(
                    "Import job #" + jobId + " must be in 'staged' status before committing (current status: " + job.status() + ").");
        }
        int validToCommit = job.createCount() + job.updateCount();
        if (validToCommit <= 0) {
            throw new OnboardingValidationException(
                    "Import job #" + jobId + " has 0 valid rows to commit. Fix errors or upload a valid file first.");
        }
        if (job.stagedPayloadJson() == null || job.stagedPayloadJson().isBlank()) {
            throw new OnboardingValidationException("Import job #" + jobId + " has no staged payload.");
        }

        StagedBundle bundle;
        if (job.kind().isCsvKind()) {
            CsvJobPayload payload = JSON.readValue(job.stagedPayloadJson(), CsvJobPayload.class);
            bundle = payload.stagedBundle();
        } else {
            bundle = JSON.readValue(job.stagedPayloadJson(), StagedBundle.class);
        }
        if (bundle == null || bundle.isEmpty()) {
            throw new OnboardingValidationException("Import job #" + jobId + " has no staged rows to commit.");
        }

        long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new OnboardingValidationException("No district row exists in this database."));

        CommitContext ctx = new CommitContext(db, districtId, actorUserId);

        // 1. Schools
        for (StagedSchool school : bundle.schools()) {
            ctx.upsertSchool(school);
        }
        // 2. School Years
        for (StagedSchoolYear sy : bundle.schoolYears()) {
            ctx.upsertSchoolYear(sy);
        }
        // 3. Terms
        for (StagedTerm term : bundle.terms()) {
            ctx.upsertTerm(term);
        }
        // 4. Staff (users + staff_profiles + user_role_assignments + user_school_scopes)
        for (StagedStaff staff : bundle.staff()) {
            ctx.upsertStaff(staff);
        }
        // 5. Students + primary enrollments
        for (StagedStudent student : bundle.students()) {
            ctx.upsertStudentAndEnrollment(student);
        }
        // 6. Guardians + households + household_members + student_guardians
        for (StagedGuardian guardian : bundle.guardians()) {
            ctx.upsertGuardian(guardian);
        }
        // 7. Courses
        for (StagedCourse course : bundle.courses()) {
            ctx.upsertCourse(course);
        }
        // 8. Sections (+ bell_periods)
        for (StagedSection section : bundle.sections()) {
            ctx.upsertSection(section);
        }
        // 9. Section Teachers
        for (StagedSectionTeacher st : bundle.sectionTeachers()) {
            ctx.upsertSectionTeacher(st);
        }
        // 10. Student Schedules
        for (StagedStudentSchedule sched : bundle.studentSchedules()) {
            ctx.upsertStudentSchedule(sched);
        }

        db.sql("""
                UPDATE dbo.onboarding_import_jobs
                SET status = N'committed',
                    committed_by_user_id = ?,
                    committed_at = SYSUTCDATETIME()
                WHERE id = ?
                """)
                .params(actorUserId, jobId)
                .update();

        return loadJobDetail(db, jobId).summary();
    }

    /** Stateful, idempotent upsert coordinator running inside a single locked SQL Server transaction. */
    private static final class CommitContext {
        private final JdbcClient db;
        private final long districtId;
        private final long actorUserId;
        private final Map<String, Long> roleIdsByKey = new HashMap<>();
        private final Map<String, Long> schoolIdsByRef = new HashMap<>();
        private final Map<String, Long> schoolYearIdsByRef = new HashMap<>();
        private final Map<String, Long> termIdsByRef = new HashMap<>();
        private final Map<String, Long> staffIdsByRef = new HashMap<>();
        private final Map<String, Long> studentIdsByRef = new HashMap<>();
        private final Map<String, Long> courseIdsByRef = new HashMap<>();
        private final Map<String, Long> sectionIdsByRef = new HashMap<>();
        private Long currentSchoolYearId;
        private LocalDate currentSchoolYearStart;

        CommitContext(JdbcClient db, long districtId, long actorUserId) {
            this.db = db;
            this.districtId = districtId;
            this.actorUserId = actorUserId;
            db.sql("SELECT id, role_key FROM dbo.roles")
                    .query((rs, n) -> {
                        roleIdsByKey.put(rs.getString("role_key").toLowerCase(Locale.ROOT), rs.getLong("id"));
                        return null;
                    })
                    .list();
            refreshCurrentSchoolYear();
        }

        private void refreshCurrentSchoolYear() {
            db.sql("SELECT TOP (1) id, starts_on FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                    .query((rs, n) -> {
                        currentSchoolYearId = rs.getLong("id");
                        Date d = rs.getDate("starts_on");
                        currentSchoolYearStart = d == null ? null : d.toLocalDate();
                        return null;
                    })
                    .list();
        }

        private Long lookupExternalId(String entityType, String externalId) {
            if (externalId == null || externalId.isBlank()) {
                return null;
            }
            return db.sql("SELECT internal_id FROM dbo.onboarding_external_ids WHERE entity_type = ? AND external_id = ?")
                    .params(entityType, truncate(externalId, 160))
                    .query(Long.class)
                    .optional()
                    .orElse(null);
        }

        private void recordExternalId(String entityType, String externalId, long internalId) {
            if (externalId == null || externalId.isBlank()) {
                return;
            }
            String key = truncate(externalId, 160);
            int updated = db.sql("""
                            UPDATE dbo.onboarding_external_ids
                            SET internal_id = ?, updated_at = SYSUTCDATETIME()
                            WHERE entity_type = ? AND external_id = ?
                            """)
                    .params(internalId, entityType, key)
                    .update();
            if (updated == 0) {
                db.sql("""
                        INSERT INTO dbo.onboarding_external_ids (entity_type, external_id, internal_id)
                        VALUES (?, ?, ?)
                        """)
                        .params(entityType, key, internalId)
                        .update();
            }
        }

        long upsertSchool(StagedSchool s) {
            Long id = lookupExternalId("school", s.externalId());
            if (id == null && s.stateSchoolCode() != null) {
                id = db.sql("SELECT TOP (1) id FROM dbo.schools WHERE state_school_code = ?")
                        .param(s.stateSchoolCode()).query(Long.class).optional().orElse(null);
            }
            if (id == null) {
                id = db.sql("SELECT TOP (1) id FROM dbo.schools WHERE district_id = ? AND name = ?")
                        .params(districtId, s.name()).query(Long.class).optional().orElse(null);
            }

            if (id != null) {
                // Only update state_school_code if null or not held by another school
                String safeCode = s.stateSchoolCode();
                if (safeCode != null) {
                    Long holder = db.sql("SELECT TOP (1) id FROM dbo.schools WHERE state_school_code = ? AND id <> ?")
                            .params(safeCode, id).query(Long.class).optional().orElse(null);
                    if (holder != null) {
                        safeCode = null;
                    }
                }
                db.sql("""
                        UPDATE dbo.schools
                        SET name = ?,
                            state_school_code = COALESCE(?, state_school_code),
                            entity_type = ?,
                            active = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(s.name(), text(safeCode), s.entityType(), s.active() ? 1 : 0, id)
                        .update();
            } else {
                id = insertId(db, """
                        INSERT INTO dbo.schools (district_id, name, state_school_code, entity_type, active)
                        VALUES (?, ?, ?, ?, ?)
                        """,
                        districtId, s.name(), text(s.stateSchoolCode()), s.entityType(), s.active() ? 1 : 0);
            }
            recordExternalId("school", s.externalId(), id);
            registerSchoolRef(s.externalId(), id);
            registerSchoolRef(s.stateSchoolCode(), id);
            registerSchoolRef(s.name(), id);
            return id;
        }

        private void registerSchoolRef(String ref, long id) {
            if (ref != null && !ref.isBlank()) {
                schoolIdsByRef.put(ref.trim().toLowerCase(Locale.ROOT), id);
            }
        }

        Long resolveSchoolId(String ref) {
            if (ref != null && !ref.isBlank()) {
                String norm = ref.trim().toLowerCase(Locale.ROOT);
                Long cached = schoolIdsByRef.get(norm);
                if (cached != null) {
                    return cached;
                }
                Long id = lookupExternalId("school", ref.trim());
                if (id == null) {
                    id = db.sql("SELECT TOP (1) id FROM dbo.schools WHERE state_school_code = ?")
                            .param(ref.trim()).query(Long.class).optional().orElse(null);
                }
                if (id == null) {
                    id = db.sql("SELECT TOP (1) id FROM dbo.schools WHERE name = ?")
                            .param(ref.trim()).query(Long.class).optional().orElse(null);
                }
                if (id != null) {
                    schoolIdsByRef.put(norm, id);
                    return id;
                }
                return null;
            }
            List<Long> active = db.sql("SELECT TOP (2) id FROM dbo.schools WHERE active = 1 ORDER BY id")
                    .query(Long.class).list();
            return active.size() == 1 ? active.get(0) : null;
        }

        long upsertSchoolYear(StagedSchoolYear sy) {
            LocalDate start = LocalDate.parse(sy.startsOn());
            LocalDate end = LocalDate.parse(sy.endsOn());
            Long id = lookupExternalId("school_year", sy.externalId());
            if (id == null) {
                id = db.sql("SELECT TOP (1) id FROM dbo.school_years WHERE name = ?")
                        .param(sy.name()).query(Long.class).optional().orElse(null);
            }
            if (id != null) {
                db.sql("""
                        UPDATE dbo.school_years
                        SET starts_on = ?, ends_on = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(Date.valueOf(start), Date.valueOf(end), id)
                        .update();
            } else {
                Long existingCurrent = db.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1")
                        .query(Long.class).optional().orElse(null);
                int makeCurrent = existingCurrent == null ? 1 : 0;
                id = insertId(db, """
                        INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                        VALUES (?, ?, ?, ?)
                        """,
                        sy.name(), Date.valueOf(start), Date.valueOf(end), makeCurrent);
            }
            recordExternalId("school_year", sy.externalId(), id);
            schoolYearIdsByRef.put(sy.externalId().toLowerCase(Locale.ROOT), id);
            schoolYearIdsByRef.put(sy.name().toLowerCase(Locale.ROOT), id);
            refreshCurrentSchoolYear();
            return id;
        }

        Long resolveSchoolYearId(String ref) {
            if (ref != null && !ref.isBlank()) {
                Long cached = schoolYearIdsByRef.get(ref.trim().toLowerCase(Locale.ROOT));
                if (cached != null) {
                    return cached;
                }
                Long id = lookupExternalId("school_year", ref.trim());
                if (id == null) {
                    id = db.sql("SELECT TOP (1) id FROM dbo.school_years WHERE name = ?")
                            .param(ref.trim()).query(Long.class).optional().orElse(null);
                }
                if (id != null) {
                    schoolYearIdsByRef.put(ref.trim().toLowerCase(Locale.ROOT), id);
                    return id;
                }
            }
            if (currentSchoolYearId == null) {
                // Auto-create a default school year only when committing schedules/terms into a blank DB
                LocalDate today = LocalDate.now(ZoneOffset.UTC);
                int startYr = today.getMonthValue() >= 7 ? today.getYear() : today.getYear() - 1;
                String yrName = startYr + "-" + String.format("%02d", (startYr + 1) % 100);
                LocalDate startsOn = LocalDate.of(startYr, 7, 1);
                LocalDate endsOn = LocalDate.of(startYr + 1, 6, 30);
                currentSchoolYearId = insertId(db, """
                        INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                        VALUES (?, ?, ?, 1)
                        """,
                        yrName, Date.valueOf(startsOn), Date.valueOf(endsOn));
                currentSchoolYearStart = startsOn;
            }
            return currentSchoolYearId;
        }

        long upsertTerm(StagedTerm t) {
            long yearId = resolveSchoolYearId(t.schoolYearExternalId());
            LocalDate start = LocalDate.parse(t.startsOn());
            LocalDate end = LocalDate.parse(t.endsOn());
            Long id = lookupExternalId("term", t.externalId());
            if (id == null) {
                id = db.sql("SELECT TOP (1) id FROM dbo.terms WHERE school_year_id = ? AND (name = ? OR code = ?)")
                        .params(yearId, t.name(), t.code()).query(Long.class).optional().orElse(null);
            }
            if (id != null) {
                db.sql("""
                        UPDATE dbo.terms
                        SET name = ?, code = COALESCE(?, code), term_kind = ?,
                            starts_on = ?, ends_on = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(t.name(), text(t.code()), t.termKind(), Date.valueOf(start), Date.valueOf(end), id)
                        .update();
            } else {
                id = insertId(db, """
                        INSERT INTO dbo.terms (school_year_id, school_id, name, code, term_kind, starts_on, ends_on, is_current)
                        VALUES (?, NULL, ?, ?, ?, ?, ?, 0)
                        """,
                        yearId, t.name(), text(t.code()), t.termKind(), Date.valueOf(start), Date.valueOf(end));
            }
            recordExternalId("term", t.externalId(), id);
            termIdsByRef.put(t.externalId().toLowerCase(Locale.ROOT), id);
            termIdsByRef.put(t.name().toLowerCase(Locale.ROOT), id);
            if (t.code() != null) {
                termIdsByRef.put(t.code().toLowerCase(Locale.ROOT), id);
            }
            return id;
        }

        Long resolveTermId(long yearId, String ref) {
            if (ref == null || ref.isBlank()) {
                return db.sql("SELECT TOP (1) id FROM dbo.terms WHERE school_year_id = ? ORDER BY is_current DESC, starts_on ASC, id ASC")
                        .param(yearId).query(Long.class).optional().orElse(null);
            }
            String norm = ref.trim().toLowerCase(Locale.ROOT);
            Long cached = termIdsByRef.get(norm);
            if (cached != null) {
                return cached;
            }
            Long id = lookupExternalId("term", ref.trim());
            if (id == null) {
                id = db.sql("SELECT TOP (1) id FROM dbo.terms WHERE school_year_id = ? AND (code = ? OR name = ?)")
                        .params(yearId, ref.trim(), ref.trim()).query(Long.class).optional().orElse(null);
            }
            if (id != null) {
                termIdsByRef.put(norm, id);
            }
            return id;
        }

        long upsertStaff(StagedStaff s) {
            Long userId = lookupExternalId("staff", s.externalId());
            if (userId == null) {
                userId = db.sql("SELECT TOP (1) id FROM dbo.users WHERE email = ?")
                        .param(s.email()).query(Long.class).optional().orElse(null);
            }
            if (userId == null && s.pic() != null) {
                userId = db.sql("SELECT TOP (1) id FROM dbo.users WHERE state_staff_id = ?")
                        .param(s.pic()).query(Long.class).optional().orElse(null);
            }

            String displayName = truncate((s.firstName() + " " + s.lastName()).trim(), 200);
            String safePic = s.pic();
            if (safePic != null) {
                Long holder = db.sql("SELECT TOP (1) id FROM dbo.users WHERE state_staff_id = ? AND id <> ?")
                        .params(safePic, userId == null ? -1L : userId).query(Long.class).optional().orElse(null);
                if (holder != null) {
                    safePic = null;
                }
            }

            if (userId != null) {
                db.sql("""
                        UPDATE dbo.users
                        SET display_name = ?,
                            state_staff_id = COALESCE(?, state_staff_id),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(displayName, text(safePic), userId)
                        .update();
            } else {
                userId = insertId(db, """
                        INSERT INTO dbo.users (email, display_name, status, state_staff_id)
                        VALUES (?, ?, N'active', ?)
                        """,
                        s.email(), displayName, text(safePic));
            }

            Long schoolId = resolveSchoolId(s.schoolRef());
            String safeEmpNo = s.employeeNumber();
            if (safeEmpNo != null) {
                Long holder = db.sql("SELECT TOP (1) user_id FROM dbo.staff_profiles WHERE employee_number = ? AND user_id <> ?")
                        .params(safeEmpNo, userId).query(Long.class).optional().orElse(null);
                if (holder != null) {
                    safeEmpNo = null;
                }
            }
            String safeProfilePic = safePic;
            if (safeProfilePic != null) {
                Long holder = db.sql("SELECT TOP (1) user_id FROM dbo.staff_profiles WHERE pic = ? AND user_id <> ?")
                        .params(safeProfilePic, userId).query(Long.class).optional().orElse(null);
                if (holder != null) {
                    safeProfilePic = null;
                }
            }
            LocalDate hireDate = s.hireDate() == null ? null : LocalDate.parse(s.hireDate());
            BigDecimal fte = new BigDecimal(s.fte());

            Long profileId = db.sql("SELECT id FROM dbo.staff_profiles WHERE user_id = ?")
                    .param(userId).query(Long.class).optional().orElse(null);
            if (profileId != null) {
                db.sql("""
                        UPDATE dbo.staff_profiles
                        SET pic = COALESCE(?, pic),
                            employee_number = COALESCE(?, employee_number),
                            legal_first_name = ?,
                            legal_middle_name = COALESCE(?, legal_middle_name),
                            legal_last_name = ?,
                            hire_date = COALESCE(?, hire_date),
                            primary_school_id = COALESCE(?, primary_school_id),
                            fte = ?,
                            job_title = COALESCE(?, job_title),
                            phone = COALESCE(?, phone),
                            room_number = COALESCE(?, room_number),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(
                                text(safeProfilePic),
                                text(safeEmpNo),
                                s.firstName(),
                                text(s.middleName()),
                                s.lastName(),
                                date(hireDate),
                                bigint(schoolId),
                                fte,
                                text(s.jobTitle()),
                                text(s.phone()),
                                text(s.roomNumber()),
                                profileId)
                        .update();
            } else {
                db.sql("""
                        INSERT INTO dbo.staff_profiles (
                            user_id, pic, employee_number, legal_first_name, legal_middle_name, legal_last_name,
                            hire_date, employment_status, primary_school_id, fte, job_title, phone, room_number
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, N'active', ?, ?, ?, ?, ?)
                        """)
                        .params(
                                userId,
                                text(safeProfilePic),
                                text(safeEmpNo),
                                s.firstName(),
                                text(s.middleName()),
                                s.lastName(),
                                date(hireDate),
                                bigint(schoolId),
                                fte,
                                text(s.jobTitle()),
                                text(s.phone()),
                                text(s.roomNumber()))
                        .update();
            }

            // Ensure role assignment (idempotent on unique active index)
            Long roleId = roleIdsByKey.getOrDefault(
                    s.roleKey() == null ? "teacher" : s.roleKey().toLowerCase(Locale.ROOT),
                    roleIdsByKey.get("teacher"));
            if (roleId != null) {
                Long roleSchoolId = "district_admin".equalsIgnoreCase(s.roleKey()) || "data_admin".equalsIgnoreCase(s.roleKey())
                        ? null
                        : schoolId;
                Long existingAssign = roleSchoolId == null
                        ? db.sql("SELECT TOP (1) id FROM dbo.user_role_assignments WHERE user_id = ? AND role_id = ? AND school_id IS NULL AND active = 1")
                                .params(userId, roleId).query(Long.class).optional().orElse(null)
                        : db.sql("SELECT TOP (1) id FROM dbo.user_role_assignments WHERE user_id = ? AND role_id = ? AND school_id = ? AND active = 1")
                                .params(userId, roleId, roleSchoolId).query(Long.class).optional().orElse(null);
                if (existingAssign == null) {
                    db.sql("""
                            INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active, from_sync, created_by_user_id)
                            VALUES (?, ?, ?, 1, 0, ?)
                            """)
                            .params(userId, roleId, bigint(roleSchoolId), actorUserId)
                            .update();
                }
            }

            recordExternalId("staff", s.externalId(), userId);
            staffIdsByRef.put(s.externalId().toLowerCase(Locale.ROOT), userId);
            staffIdsByRef.put(s.email().toLowerCase(Locale.ROOT), userId);
            if (safePic != null) {
                staffIdsByRef.put(safePic.toLowerCase(Locale.ROOT), userId);
            }
            return userId;
        }

        Long resolveStaffId(String ref) {
            if (ref == null || ref.isBlank()) {
                return null;
            }
            String norm = ref.trim().toLowerCase(Locale.ROOT);
            Long cached = staffIdsByRef.get(norm);
            if (cached != null) {
                return cached;
            }
            Long id = lookupExternalId("staff", ref.trim());
            if (id == null) {
                id = db.sql("SELECT TOP (1) id FROM dbo.users WHERE email = ?")
                        .param(ref.trim()).query(Long.class).optional().orElse(null);
            }
            if (id == null) {
                id = db.sql("SELECT TOP (1) id FROM dbo.users WHERE state_staff_id = ?")
                        .param(ref.trim()).query(Long.class).optional().orElse(null);
            }
            if (id != null) {
                staffIdsByRef.put(norm, id);
            }
            return id;
        }

        long upsertStudentAndEnrollment(StagedStudent s) {
            Long schoolId = resolveSchoolId(s.schoolRef());
            if (schoolId == null) {
                throw new OnboardingValidationException(
                        "Cannot commit student '" + s.sisId() + "': unable to resolve school '" + s.schoolRef() + "'.");
            }
            Long studentId = lookupExternalId("student", s.externalId());
            if (studentId == null) {
                studentId = db.sql("SELECT TOP (1) id FROM dbo.students WHERE sis_id = ?")
                        .param(s.sisId()).query(Long.class).optional().orElse(null);
            }
            if (studentId == null && s.stateStudentId() != null) {
                studentId = db.sql("SELECT TOP (1) id FROM dbo.students WHERE state_student_id = ? OR uic = ?")
                        .params(s.stateStudentId(), truncate(s.stateStudentId(), 10))
                        .query(Long.class).optional().orElse(null);
            }

            String safeStateId = s.stateStudentId();
            if (safeStateId != null) {
                Long holder = db.sql("SELECT TOP (1) id FROM dbo.students WHERE state_student_id = ? AND id <> ?")
                        .params(safeStateId, studentId == null ? -1L : studentId).query(Long.class).optional().orElse(null);
                if (holder != null) {
                    safeStateId = null;
                }
            }
            String safeUic = (safeStateId != null && safeStateId.length() <= 10) ? safeStateId : null;
            if (safeUic != null) {
                Long holder = db.sql("SELECT TOP (1) id FROM dbo.students WHERE uic = ? AND id <> ?")
                        .params(safeUic, studentId == null ? -1L : studentId).query(Long.class).optional().orElse(null);
                if (holder != null) {
                    safeUic = null;
                }
            }

            LocalDate birthDate = s.birthDate() == null ? null : LocalDate.parse(s.birthDate());
            if (studentId != null) {
                db.sql("""
                        UPDATE dbo.students
                        SET school_id = ?,
                            state_student_id = COALESCE(?, state_student_id),
                            uic = COALESCE(?, uic),
                            first_name = ?,
                            middle_name = COALESCE(?, middle_name),
                            last_name = ?,
                            preferred_first_name = COALESCE(?, preferred_first_name),
                            birth_date = COALESCE(?, birth_date),
                            gender = COALESCE(?, gender),
                            grade_level = ?,
                            graduation_cohort_year = COALESCE(?, graduation_cohort_year),
                            status = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(
                                schoolId,
                                text(safeStateId),
                                text(safeUic),
                                s.firstName(),
                                text(s.middleName()),
                                s.lastName(),
                                text(s.preferredFirstName()),
                                date(birthDate),
                                text(s.gender()),
                                s.gradeLevel(),
                                integer(s.graduationCohortYear()),
                                s.status(),
                                studentId)
                        .update();
            } else {
                studentId = insertId(db, """
                        INSERT INTO dbo.students (
                            school_id, sis_id, uic, state_student_id, first_name, middle_name, last_name,
                            preferred_first_name, birth_date, gender, grade_level, graduation_cohort_year, status
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        schoolId,
                        s.sisId(),
                        text(safeUic),
                        text(safeStateId),
                        s.firstName(),
                        text(s.middleName()),
                        s.lastName(),
                        text(s.preferredFirstName()),
                        date(birthDate),
                        text(s.gender()),
                        s.gradeLevel(),
                        integer(s.graduationCohortYear()),
                        s.status());
            }

            recordExternalId("student", s.externalId(), studentId);
            studentIdsByRef.put(s.externalId().toLowerCase(Locale.ROOT), studentId);
            studentIdsByRef.put(s.sisId().toLowerCase(Locale.ROOT), studentId);
            if (safeStateId != null) {
                studentIdsByRef.put(safeStateId.toLowerCase(Locale.ROOT), studentId);
            }

            // Upsert primary enrollment for active/current school year (respecting ux_enrollments_one_open_primary & FTE guard)
            Long yearId = resolveSchoolYearId(null);
            LocalDate startDate = s.entryDate() != null
                    ? LocalDate.parse(s.entryDate())
                    : (currentSchoolYearStart != null ? currentSchoolYearStart : LocalDate.now(ZoneOffset.UTC));
            LocalDate endDate = s.exitDate() != null ? LocalDate.parse(s.exitDate()) : null;
            if (endDate != null && endDate.isBefore(startDate)) {
                startDate = endDate;
            }
            BigDecimal fte = new BigDecimal(s.fte());
            String enrStatus = endDate != null ? "withdrawn" : "active";
            String enrExtId = "enr:" + s.externalId() + ":" + yearId;

            Long enrId = lookupExternalId("enrollment", enrExtId);
            if (enrId == null) {
                enrId = db.sql("""
                                SELECT TOP (1) id FROM dbo.enrollments
                                WHERE student_id = ? AND school_year_id = ? AND is_primary = 1 AND end_date IS NULL
                                ORDER BY id ASC
                                """)
                        .params(studentId, yearId).query(Long.class).optional().orElse(null);
            }
            if (enrId != null) {
                db.sql("""
                        UPDATE dbo.enrollments
                        SET school_id = ?,
                            grade_level = ?,
                            start_date = ?,
                            end_date = ?,
                            status = ?,
                            fte = ?,
                            entry_code = COALESCE(?, entry_code),
                            exit_code = COALESCE(?, exit_code),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(
                                schoolId,
                                s.gradeLevel(),
                                Date.valueOf(startDate),
                                date(endDate),
                                enrStatus,
                                fte,
                                text(s.entryCode()),
                                text(s.exitCode()),
                                enrId)
                        .update();
            } else {
                enrId = insertId(db, """
                        INSERT INTO dbo.enrollments (
                            student_id, school_id, school_year_id, grade_level,
                            start_date, end_date, status, is_primary, enrollment_role, fte, entry_code, exit_code
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, 1, N'home', ?, ?, ?)
                        """,
                        studentId,
                        schoolId,
                        yearId,
                        s.gradeLevel(),
                        Date.valueOf(startDate),
                        date(endDate),
                        enrStatus,
                        fte,
                        text(s.entryCode()),
                        text(s.exitCode()));
            }
            recordExternalId("enrollment", enrExtId, enrId);
            return studentId;
        }

        Long resolveStudentId(String ref) {
            if (ref == null || ref.isBlank()) {
                return null;
            }
            String norm = ref.trim().toLowerCase(Locale.ROOT);
            Long cached = studentIdsByRef.get(norm);
            if (cached != null) {
                return cached;
            }
            Long id = lookupExternalId("student", ref.trim());
            if (id == null) {
                id = db.sql("SELECT TOP (1) id FROM dbo.students WHERE sis_id = ?")
                        .param(ref.trim()).query(Long.class).optional().orElse(null);
            }
            if (id == null) {
                id = db.sql("SELECT TOP (1) id FROM dbo.students WHERE state_student_id = ? OR uic = ?")
                        .params(ref.trim(), truncate(ref.trim(), 10)).query(Long.class).optional().orElse(null);
            }
            if (id != null) {
                studentIdsByRef.put(norm, id);
            }
            return id;
        }

        long upsertGuardian(StagedGuardian g) {
            Long guardianId = lookupExternalId("guardian", g.externalId());
            if (guardianId == null && g.email() != null) {
                guardianId = db.sql("SELECT TOP (1) id FROM dbo.guardians WHERE email = ?")
                        .param(g.email()).query(Long.class).optional().orElse(null);
            }
            if (guardianId == null && g.phoneMobile() != null) {
                guardianId = db.sql("SELECT TOP (1) id FROM dbo.guardians WHERE first_name = ? AND last_name = ? AND phone_mobile = ?")
                        .params(g.firstName(), g.lastName(), g.phoneMobile()).query(Long.class).optional().orElse(null);
            }

            if (guardianId != null) {
                db.sql("""
                        UPDATE dbo.guardians
                        SET first_name = ?,
                            last_name = ?,
                            email = COALESCE(?, email),
                            phone_mobile = COALESCE(?, phone_mobile),
                            phone_home = COALESCE(?, phone_home),
                            phone_work = COALESCE(?, phone_work),
                            preferred_language = COALESCE(?, preferred_language),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(
                                g.firstName(),
                                g.lastName(),
                                text(g.email()),
                                text(g.phoneMobile()),
                                text(g.phoneHome()),
                                text(g.phoneWork()),
                                text(g.preferredLanguage()),
                                guardianId)
                        .update();
            } else {
                guardianId = insertId(db, """
                        INSERT INTO dbo.guardians (
                            first_name, last_name, email, phone_mobile, phone_home, phone_work,
                            preferred_phone_kind, preferred_language, interpreter_needed
                        ) VALUES (?, ?, ?, ?, ?, ?, N'mobile', ?, 0)
                        """,
                        g.firstName(),
                        g.lastName(),
                        text(g.email()),
                        text(g.phoneMobile()),
                        text(g.phoneHome()),
                        text(g.phoneWork()),
                        text(g.preferredLanguage()));
            }
            recordExternalId("guardian", g.externalId(), guardianId);

            // Optional household upsert
            Long householdId = null;
            if (g.streetLine1() != null || g.city() != null || g.postalCode() != null) {
                householdId = db.sql("SELECT TOP (1) household_id FROM dbo.household_members WHERE guardian_id = ? ORDER BY id ASC")
                        .param(guardianId).query(Long.class).optional().orElse(null);
                if (householdId == null && g.streetLine1() != null && g.postalCode() != null) {
                    householdId = db.sql("SELECT TOP (1) id FROM dbo.households WHERE street_line_1 = ? AND postal_code = ?")
                            .params(g.streetLine1(), g.postalCode()).query(Long.class).optional().orElse(null);
                }
                if (householdId != null) {
                    db.sql("""
                            UPDATE dbo.households
                            SET street_line_1 = COALESCE(?, street_line_1),
                                street_line_2 = COALESCE(?, street_line_2),
                                city = COALESCE(?, city),
                                state_code = COALESCE(?, state_code),
                                postal_code = COALESCE(?, postal_code),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(
                                    text(g.streetLine1()),
                                    text(g.streetLine2()),
                                    text(g.city()),
                                    text(g.stateCode()),
                                    text(g.postalCode()),
                                    householdId)
                            .update();
                } else {
                    householdId = insertId(db, """
                            INSERT INTO dbo.households (street_line_1, street_line_2, city, state_code, postal_code)
                            VALUES (?, ?, ?, ?, ?)
                            """,
                            text(g.streetLine1()),
                            text(g.streetLine2()),
                            text(g.city()),
                            text(g.stateCode()),
                            text(g.postalCode()));
                }
                ensureHouseholdGuardianMember(householdId, guardianId);
            }

            // Link to each referenced student
            for (String studentRef : g.studentRefs()) {
                Long studentId = resolveStudentId(studentRef);
                if (studentId == null) {
                    continue;
                }
                Long linkId = db.sql("SELECT TOP (1) id FROM dbo.student_guardians WHERE student_id = ? AND guardian_id = ? AND ended_at IS NULL")
                        .params(studentId, guardianId).query(Long.class).optional().orElse(null);
                if (linkId != null) {
                    db.sql("""
                            UPDATE dbo.student_guardians
                            SET relationship = COALESCE(?, relationship),
                                educational_rights = COALESCE(?, educational_rights),
                                lives_with = ?,
                                emergency_priority = COALESCE(?, emergency_priority),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(
                                    text(g.relationship()),
                                    bool(g.educationalRights()),
                                    g.livesWith() ? 1 : 0,
                                    integer(g.emergencyPriority()),
                                    linkId)
                            .update();
                } else {
                    db.sql("""
                            INSERT INTO dbo.student_guardians (
                                student_id, guardian_id, relationship, educational_rights, lives_with, emergency_priority
                            ) VALUES (?, ?, ?, ?, ?, ?)
                            """)
                            .params(
                                    studentId,
                                    guardianId,
                                    text(g.relationship()),
                                    bool(g.educationalRights()),
                                    g.livesWith() ? 1 : 0,
                                    integer(g.emergencyPriority()))
                            .update();
                }
                if (householdId != null && g.livesWith()) {
                    ensureHouseholdStudentMember(householdId, studentId);
                }
            }
            return guardianId;
        }

        private void ensureHouseholdGuardianMember(long householdId, long guardianId) {
            Long exists = db.sql("SELECT COUNT(*) FROM dbo.household_members WHERE household_id = ? AND guardian_id = ?")
                    .params(householdId, guardianId).query(Long.class).single();
            if (exists == null || exists == 0) {
                db.sql("INSERT INTO dbo.household_members (household_id, guardian_id) VALUES (?, ?)")
                        .params(householdId, guardianId).update();
            }
        }

        private void ensureHouseholdStudentMember(long householdId, long studentId) {
            Long exists = db.sql("SELECT COUNT(*) FROM dbo.household_members WHERE household_id = ? AND student_id = ?")
                    .params(householdId, studentId).query(Long.class).single();
            if (exists == null || exists == 0) {
                db.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)")
                        .params(householdId, studentId).update();
            }
        }

        long upsertCourse(StagedCourse c) {
            Long schoolId = c.schoolRef() == null ? null : resolveSchoolId(c.schoolRef());
            Long id = lookupExternalId("course", c.externalId());
            if (id == null) {
                id = schoolId == null
                        ? db.sql("SELECT TOP (1) id FROM dbo.courses WHERE district_id = ? AND school_id IS NULL AND course_code = ?")
                                .params(districtId, c.courseCode()).query(Long.class).optional().orElse(null)
                        : db.sql("SELECT TOP (1) id FROM dbo.courses WHERE district_id = ? AND (school_id = ? OR school_id IS NULL) AND course_code = ? ORDER BY CASE WHEN school_id = ? THEN 0 ELSE 1 END")
                                .params(districtId, schoolId, c.courseCode(), schoolId).query(Long.class).optional().orElse(null);
            }
            BigDecimal credits = new BigDecimal(c.credits());
            if (id != null) {
                db.sql("""
                        UPDATE dbo.courses
                        SET title = ?,
                            department = COALESCE(?, department),
                            credits = ?,
                            active = 1,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(c.title(), text(c.department()), credits, id)
                        .update();
            } else {
                id = insertId(db, """
                        INSERT INTO dbo.courses (district_id, school_id, course_code, title, department, credits, active)
                        VALUES (?, ?, ?, ?, ?, ?, 1)
                        """,
                        districtId, bigint(schoolId), c.courseCode(), c.title(), text(c.department()), credits);
            }
            recordExternalId("course", c.externalId(), id);
            courseIdsByRef.put(c.externalId().toLowerCase(Locale.ROOT), id);
            courseIdsByRef.put(c.courseCode().toLowerCase(Locale.ROOT), id);
            return id;
        }

        Long resolveCourseId(String extRef, String codeRef) {
            for (String candidate : new String[] {extRef, codeRef}) {
                if (candidate == null || candidate.isBlank()) {
                    continue;
                }
                Long cached = courseIdsByRef.get(candidate.trim().toLowerCase(Locale.ROOT));
                if (cached != null) {
                    return cached;
                }
                Long id = lookupExternalId("course", candidate.trim());
                if (id == null) {
                    id = db.sql("SELECT TOP (1) id FROM dbo.courses WHERE district_id = ? AND course_code = ? ORDER BY id ASC")
                            .params(districtId, candidate.trim()).query(Long.class).optional().orElse(null);
                }
                if (id != null) {
                    courseIdsByRef.put(candidate.trim().toLowerCase(Locale.ROOT), id);
                    return id;
                }
            }
            return null;
        }

        long upsertSection(StagedSection s) {
            long yearId = resolveSchoolYearId(null);
            Long schoolId = resolveSchoolId(s.schoolRef());
            if (schoolId == null) {
                throw new OnboardingValidationException(
                        "Cannot commit section '" + s.sectionNumber() + "': unable to resolve school.");
            }
            Long courseId = resolveCourseId(s.courseExternalId(), s.courseCode());
            if (courseId == null) {
                throw new OnboardingValidationException(
                        "Cannot commit section '" + s.sectionNumber() + "': course '" + s.courseCode() + "' not found.");
            }
            Long termId = resolveTermId(yearId, s.termRef());
            Long bellPeriodId = ensureBellPeriod(schoolId, yearId, s.periodCode());

            Long id = lookupExternalId("section", s.externalId());
            if (id == null) {
                id = db.sql("""
                                SELECT TOP (1) id FROM dbo.sections
                                WHERE school_year_id = ? AND school_id = ? AND course_id = ? AND section_number = ?
                                ORDER BY id ASC
                                """)
                        .params(yearId, schoolId, courseId, s.sectionNumber())
                        .query(Long.class).optional().orElse(null);
            }
            if (id != null) {
                db.sql("""
                        UPDATE dbo.sections
                        SET term_id = COALESCE(?, term_id),
                            bell_period_id = COALESCE(?, bell_period_id),
                            room = COALESCE(?, room),
                            active = 1,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(bigint(termId), bigint(bellPeriodId), text(s.room()), id)
                        .update();
            } else {
                id = insertId(db, """
                        INSERT INTO dbo.sections (
                            school_year_id, term_id, school_id, course_id, section_number, bell_period_id, room, active
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, 1)
                        """,
                        yearId, bigint(termId), schoolId, courseId, s.sectionNumber(), bigint(bellPeriodId), text(s.room()));
            }
            recordExternalId("section", s.externalId(), id);
            sectionIdsByRef.put(s.externalId().toLowerCase(Locale.ROOT), id);
            return id;
        }

        private Long ensureBellPeriod(long schoolId, long yearId, String rawPeriodCode) {
            if (rawPeriodCode == null || rawPeriodCode.isBlank()) {
                return null;
            }
            String code = truncate(rawPeriodCode.trim(), 20);
            Long existing = db.sql("""
                            SELECT TOP (1) bp.id
                            FROM dbo.bell_periods AS bp
                            JOIN dbo.bell_schedules AS bs ON bs.id = bp.bell_schedule_id
                            WHERE bs.school_id = ? AND bs.school_year_id = ? AND bs.active = 1
                              AND (bp.code = ? OR CAST(bp.period_number AS NVARCHAR(20)) = ? OR bp.name = ?)
                            ORDER BY bs.is_default DESC, bp.sort_order ASC
                            """)
                    .params(schoolId, yearId, code, code, code)
                    .query(Long.class).optional().orElse(null);
            if (existing != null) {
                return existing;
            }
            // Ensure default bell schedule exists
            Long scheduleId = db.sql("""
                            SELECT TOP (1) id FROM dbo.bell_schedules
                            WHERE school_id = ? AND school_year_id = ? AND active = 1
                            ORDER BY is_default DESC, id ASC
                            """)
                    .params(schoolId, yearId).query(Long.class).optional().orElse(null);
            if (scheduleId == null) {
                scheduleId = insertId(db, """
                        INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active)
                        VALUES (?, ?, N'Standard', N'regular', 1, 1)
                        """,
                        schoolId, yearId);
            }
            int nextSort = db.sql("SELECT ISNULL(MAX(sort_order), 0) + 10 FROM dbo.bell_periods WHERE bell_schedule_id = ?")
                    .param(scheduleId).query(Integer.class).single();
            int periodNum = parseDigitsOrDefault(code, nextSort / 10);
            int slotIndex = Math.max(0, Math.min(12, (nextSort / 10) - 1));
            LocalTime startsAt = LocalTime.of(8, 0).plusMinutes(slotIndex * 55L);
            LocalTime endsAt = startsAt.plusMinutes(50);
            boolean isHr = code.equalsIgnoreCase("HR") || code.equalsIgnoreCase("HOMEROOM");

            return insertId(db, """
                    INSERT INTO dbo.bell_periods (
                        bell_schedule_id, period_number, code, name, starts_at, ends_at,
                        instructional_minutes, is_homeroom, is_attendance_period, sort_order
                    ) VALUES (?, ?, ?, ?, ?, ?, 50, ?, 1, ?)
                    """,
                    scheduleId,
                    periodNum,
                    code,
                    isHr ? "Homeroom" : "Period " + code,
                    Time.valueOf(startsAt),
                    Time.valueOf(endsAt),
                    isHr ? 1 : 0,
                    nextSort);
        }

        Long resolveSectionId(String ref) {
            if (ref == null || ref.isBlank()) {
                return null;
            }
            Long cached = sectionIdsByRef.get(ref.trim().toLowerCase(Locale.ROOT));
            if (cached != null) {
                return cached;
            }
            Long id = lookupExternalId("section", ref.trim());
            if (id != null) {
                sectionIdsByRef.put(ref.trim().toLowerCase(Locale.ROOT), id);
            }
            return id;
        }

        void upsertSectionTeacher(StagedSectionTeacher st) {
            Long sectionId = resolveSectionId(st.sectionExternalId());
            Long userId = resolveStaffId(st.staffRef());
            if (sectionId == null || userId == null) {
                return;
            }
            String role = st.teacherRole() != null ? st.teacherRole() : "primary";
            LocalDate startsOn = st.startsOn() == null ? null : LocalDate.parse(st.startsOn());
            LocalDate endsOn = st.endsOn() == null ? null : LocalDate.parse(st.endsOn());
            Long id = lookupExternalId("section_teacher", st.externalId());
            if (id == null) {
                id = db.sql("""
                                SELECT TOP (1) id FROM dbo.section_teachers
                                WHERE section_id = ? AND user_id = ? AND teacher_role = ? AND active = 1
                                """)
                        .params(sectionId, userId, role).query(Long.class).optional().orElse(null);
            }
            if (id != null) {
                db.sql("""
                        UPDATE dbo.section_teachers
                        SET starts_on = COALESCE(?, starts_on),
                            ends_on = COALESCE(?, ends_on),
                            active = 1,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(date(startsOn), date(endsOn), id)
                        .update();
            } else {
                id = insertId(db, """
                        INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, ends_on, active)
                        VALUES (?, ?, ?, ?, ?, 1)
                        """,
                        sectionId, userId, role, date(startsOn), date(endsOn));
            }
            recordExternalId("section_teacher", st.externalId(), id);
        }

        void upsertStudentSchedule(StagedStudentSchedule sched) {
            Long sectionId = resolveSectionId(sched.sectionExternalId());
            Long studentId = resolveStudentId(sched.studentRef());
            if (sectionId == null || studentId == null) {
                return;
            }
            LocalDate startDate = sched.startDate() != null
                    ? LocalDate.parse(sched.startDate())
                    : (currentSchoolYearStart != null ? currentSchoolYearStart : LocalDate.now(ZoneOffset.UTC));
            LocalDate endDate = sched.endDate() != null ? LocalDate.parse(sched.endDate()) : null;
            if (endDate != null && endDate.isBefore(startDate)) {
                startDate = endDate;
            }
            Long enrollmentId = db.sql("""
                            SELECT TOP (1) id FROM dbo.enrollments
                            WHERE student_id = ? AND end_date IS NULL
                            ORDER BY is_primary DESC, id DESC
                            """)
                    .param(studentId).query(Long.class).optional().orElse(null);

            Long id = lookupExternalId("student_schedule", sched.externalId());
            if (id == null) {
                id = db.sql("""
                                SELECT TOP (1) id FROM dbo.student_schedules
                                WHERE student_id = ? AND section_id = ? AND status = N'active'
                                """)
                        .params(studentId, sectionId).query(Long.class).optional().orElse(null);
            }
            if (id != null) {
                db.sql("""
                        UPDATE dbo.student_schedules
                        SET enrollment_id = COALESCE(?, enrollment_id),
                            start_date = ?,
                            end_date = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(bigint(enrollmentId), Date.valueOf(startDate), date(endDate), id)
                        .update();
            } else {
                id = insertId(db, """
                        INSERT INTO dbo.student_schedules (student_id, section_id, enrollment_id, start_date, end_date, status)
                        VALUES (?, ?, ?, ?, ?, N'active')
                        """,
                        studentId, sectionId, bigint(enrollmentId), Date.valueOf(startDate), date(endDate));
            }
            recordExternalId("student_schedule", sched.externalId(), id);
        }
    }

    // ---- Auto-Guess Column Mapping Engine --------------------------------------------------------------

    private Map<String, String> guessColumnMap(
            ImportKind kind,
            List<String> headers,
            Map<String, String> profileOverride) {
        Set<String> allowedTargets = targetFieldKeySet(kind);
        Map<String, String> result = new LinkedHashMap<>();
        Set<String> usedTargets = new HashSet<>();

        // 1. Apply saved profile override first (matching headers case-insensitively)
        if (profileOverride != null && !profileOverride.isEmpty()) {
            Map<String, String> normOverride = new HashMap<>();
            for (var entry : profileOverride.entrySet()) {
                normOverride.put(compactAlias(entry.getKey()), entry.getValue());
            }
            for (String header : headers) {
                String exact = profileOverride.get(header);
                String target = exact != null ? exact : normOverride.get(compactAlias(header));
                if (target != null && allowedTargets.contains(target) && usedTargets.add(target)) {
                    result.put(header, target);
                }
            }
        }

        // 2. Auto-guess remaining unmapped headers using rich K-12 & Michigan aliases
        Map<String, String> aliases = aliasesFor(kind);
        for (String header : headers) {
            if (result.containsKey(header)) {
                continue;
            }
            String compact = compactAlias(header);
            String guessed = aliases.get(compact);
            if (guessed == null && allowedTargets.contains(header.trim().toLowerCase(Locale.ROOT))) {
                guessed = header.trim().toLowerCase(Locale.ROOT);
            }
            if (guessed != null && allowedTargets.contains(guessed) && usedTargets.add(guessed)) {
                result.put(header, guessed);
            }
        }
        return result;
    }

    private Map<String, String> normalizeSubmittedColumnMap(
            ImportKind kind,
            List<String> headers,
            Map<String, String> submitted) {
        if (submitted == null || submitted.isEmpty()) {
            return Map.of();
        }
        Set<String> allowedTargets = targetFieldKeySet(kind);
        Map<String, String> canonicalHeaderByNorm = new HashMap<>();
        for (String h : headers) {
            canonicalHeaderByNorm.put(LegacyCsvParser.normalizeHeaderKey(h), h);
        }

        Map<String, String> normalized = new LinkedHashMap<>();
        Set<String> assignedTargets = new HashSet<>();
        for (var entry : submitted.entrySet()) {
            String k = clean(entry.getKey());
            String v = clean(entry.getValue());
            if (k == null || v == null) {
                continue;
            }
            String headerMatch = canonicalHeaderByNorm.get(LegacyCsvParser.normalizeHeaderKey(k));
            if (headerMatch != null && allowedTargets.contains(v)) {
                if (!assignedTargets.add(v)) {
                    throw new OnboardingValidationException("Target field '" + v + "' is mapped to more than one column.");
                }
                normalized.put(headerMatch, v);
                continue;
            }
            // Also accept reversed orientation (targetKey -> sourceHeader) gracefully
            String reverseHeader = canonicalHeaderByNorm.get(LegacyCsvParser.normalizeHeaderKey(v));
            if (allowedTargets.contains(k) && reverseHeader != null) {
                if (!assignedTargets.add(k)) {
                    throw new OnboardingValidationException("Target field '" + k + "' is mapped to more than one column.");
                }
                normalized.put(reverseHeader, k);
            }
        }
        return normalized;
    }

    private void validateRequiredFieldsMapped(ImportKind kind, Map<String, String> columnMap) {
        Set<String> mappedTargets = new HashSet<>(columnMap.values());
        List<String> missing = new ArrayList<>();
        for (TargetField tf : targetFieldsFor(kind)) {
            if (tf.required() && !mappedTargets.contains(tf.key())) {
                missing.add(tf.label());
            }
        }
        if (!missing.isEmpty()) {
            throw new OnboardingValidationException(
                    "Map all required Hydrogen fields before running dry-run preview: " + String.join(", ", missing) + ".");
        }
    }

    private static Map<String, String> aliasesFor(ImportKind kind) {
        Map<String, String> m = new HashMap<>();
        putAliases(m, "external_id", "externalid", "sourcedid", "sourceid", "legacyid", "importid", "recordid");
        switch (kind) {
            case CSV_SCHOOLS -> {
                putAliases(m, "name", "name", "schoolname", "buildingname", "building", "school", "sitename", "trackname", "campusname");
                putAliases(m, "state_school_code", "stateschoolcode", "schoolcode", "buildingcode", "eemcode", "facilitycode", "schoolfacilitynumber", "statecode", "sitecode", "code");
                putAliases(m, "entity_type", "entitytype", "schooltype", "type", "orgtype");
                putAliases(m, "active", "active", "isactive", "enabled", "status");
            }
            case CSV_STAFF -> {
                putAliases(m, "email", "email", "emailaddress", "workemail", "staffemail", "mail");
                putAliases(m, "first_name", "firstname", "first", "givenname", "legalfirstname", "fname", "stafffirstname");
                putAliases(m, "last_name", "lastname", "last", "familyname", "surname", "legallastname", "lname", "stafflastname");
                putAliases(m, "middle_name", "middlename", "middle", "mi", "middleinitial", "legalmiddlename");
                putAliases(m, "pic", "pic", "statestaffid", "staffstateid", "michiganpic", "personnelid", "educatorid", "repcode");
                putAliases(m, "employee_number", "employeenumber", "empno", "empid", "staffid", "staffnumber", "badge");
                putAliases(m, "role_key", "role", "rolekey", "staffrole", "usertype", "accessrole");
                putAliases(m, "school_code", "schoolcode", "buildingcode", "building", "track", "school", "schoolname", "buildingname", "primaryschool", "primarybuilding", "site");
                putAliases(m, "job_title", "jobtitle", "title", "position", "positiontitle");
                putAliases(m, "phone", "phone", "phonenumber", "workphone", "telephone");
                putAliases(m, "room_number", "room", "roomnumber", "homeroom", "classroom");
                putAliases(m, "hire_date", "hiredate", "startdate", "datehired");
                putAliases(m, "fte", "fte", "stafffte");
            }
            case CSV_STUDENTS -> {
                putAliases(m, "sis_id", "sisid", "studentnumber", "studentid", "localid", "localstudentid", "studentno", "districtstudentid", "idnumber", "stuno");
                putAliases(m, "state_id", "stateid", "uic", "statestudentid", "michiganuic", "cepiuic", "stateidentifier", "statecode");
                putAliases(m, "first_name", "firstname", "first", "givenname", "legalfirstname", "fname", "studentfirstname");
                putAliases(m, "middle_name", "middlename", "middle", "mi", "middleinitial", "legalmiddlename");
                putAliases(m, "last_name", "lastname", "last", "familyname", "surname", "legallastname", "lname", "studentlastname");
                putAliases(m, "preferred_first_name", "preferredfirstname", "preferredname", "nickname", "goesby", "preferredgivenname");
                putAliases(m, "birth_date", "birthdate", "dob", "dateofbirth", "birthday");
                putAliases(m, "gender", "gender", "sex");
                putAliases(m, "grade_level", "grade", "gradelevel", "gradecode", "gradeorsetting", "currgrade", "yr");
                putAliases(m, "school_code", "schoolcode", "buildingcode", "building", "track", "school", "schoolname", "buildingname", "facilitycode", "schoolfacilitynumber", "eemcode", "site");
                putAliases(m, "entry_date", "entrydate", "enrollmentdate", "startdate", "enrolldate", "begindate");
                putAliases(m, "exit_date", "exitdate", "enddate", "withdrawdate", "withdrawaldate");
                putAliases(m, "entry_code", "entrycode", "enrollmentcode", "enrollcode");
                putAliases(m, "exit_code", "exitcode", "exitstatus", "withdrawcode");
                putAliases(m, "fte", "fte", "enrollmentfte");
                putAliases(m, "graduation_cohort_year", "graduationcohortyear", "graduationcohort", "gradyear", "graduationyear", "cohort", "classof");
                putAliases(m, "homeroom", "homeroom", "hr", "advisory", "homeroomteacher");
                putAliases(m, "status", "status", "enrollstatus", "enrollmentstatus", "studentstatus");
            }
            case CSV_GUARDIANS -> {
                putAliases(m, "student_sis_id", "studentsisid", "studentnumber", "studentid", "localid", "localstudentid", "studentlocalid", "studentcode", "uic");
                putAliases(m, "first_name", "firstname", "first", "givenname", "fname", "guardianfirstname", "parentfirstname", "contactfirstname");
                putAliases(m, "last_name", "lastname", "last", "familyname", "lname", "guardianlastname", "parentlastname", "contactlastname");
                putAliases(m, "email", "email", "emailaddress", "guardianemail", "parentemail", "contactemail");
                putAliases(m, "phone_mobile", "phonemobile", "mobilephone", "mobile", "cell", "cellphone", "sms", "phone", "primaryphone");
                putAliases(m, "phone_home", "phonehome", "homephone");
                putAliases(m, "phone_work", "phonework", "workphone");
                putAliases(m, "relationship", "relationship", "relation", "guardianrelationship", "parenttype");
                putAliases(m, "lives_with", "liveswith", "liveswithstudent", "custodial", "samehousehold");
                putAliases(m, "educational_rights", "educationalrights", "edrights", "hasrights", "legalguardian");
                putAliases(m, "emergency_priority", "emergencypriority", "contactpriority", "priority", "callorder");
                putAliases(m, "preferred_language", "preferredlanguage", "homelanguage", "language");
                putAliases(m, "street_line_1", "streetline1", "street1", "street", "address", "address1", "streetaddress", "mailingaddress");
                putAliases(m, "street_line_2", "streetline2", "street2", "address2", "apt", "unit");
                putAliases(m, "city", "city", "town");
                putAliases(m, "state_code", "state", "statecode", "st");
                putAliases(m, "postal_code", "postalcode", "zip", "zipcode", "postal");
            }
            case CSV_SCHEDULES -> {
                putAliases(m, "school_code", "schoolcode", "buildingcode", "building", "track", "school", "schoolname", "buildingname", "site");
                putAliases(m, "course_code", "coursecode", "courseno", "coursenumber", "courseid", "course");
                putAliases(m, "course_title", "coursetitle", "coursename", "title", "description");
                putAliases(m, "department", "department", "subject", "dept", "subjectarea");
                putAliases(m, "credits", "credits", "credit", "credithours");
                putAliases(m, "section_number", "sectionnumber", "sectionno", "section", "sectioncode", "classcode", "sec");
                putAliases(m, "term_code", "termcode", "term", "termname", "semester", "markingperiod");
                putAliases(m, "period_code", "periodcode", "period", "bellperiod", "hour", "block", "expression");
                putAliases(m, "room", "room", "roomnumber", "location", "classroom");
                putAliases(m, "teacher_email", "teacheremail", "instructoremail", "staffemail", "teacher", "instructor", "teacherid");
                putAliases(m, "student_sis_id", "studentsisid", "studentnumber", "studentid", "localid", "localstudentid", "studentlocalid");
                putAliases(m, "start_date", "startdate", "begindate", "dateenrolled", "schedulestartdate");
                putAliases(m, "end_date", "enddate", "dropdate", "dateleft", "scheduleenddate");
            }
            default -> {
                // Self-describing formats
            }
        }
        return m;
    }

    private static void putAliases(Map<String, String> target, String key, String... aliases) {
        for (String alias : aliases) {
            target.put(alias, key);
        }
    }

    private static String compactAlias(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (Character.isLetterOrDigit(ch)) {
                sb.append(Character.toLowerCase(ch));
            }
        }
        return sb.toString();
    }

    private Set<String> targetFieldKeySet(ImportKind kind) {
        Set<String> keys = new LinkedHashSet<>();
        for (TargetField tf : targetFieldsFor(kind)) {
            keys.add(tf.key());
        }
        return keys;
    }

    // ---- Database Persistence Helpers ------------------------------------------------------------------

    private long upsertMappingProfile(
            JdbcClient db,
            long actorUserId,
            ImportKind kind,
            String profileName,
            Map<String, String> columnMap) {
        String mapJson = writeJson(columnMap);
        Long existing = db.sql("""
                        SELECT id FROM dbo.onboarding_mapping_profiles
                        WHERE import_kind = ? AND profile_name = ?
                        """)
                .params(kind.dbValue(), profileName)
                .query(Long.class)
                .optional()
                .orElse(null);
        if (existing != null) {
            db.sql("""
                    UPDATE dbo.onboarding_mapping_profiles
                    SET column_map_json = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)
                    .params(mapJson, existing)
                    .update();
            return existing;
        }
        return insertId(db, """
                INSERT INTO dbo.onboarding_mapping_profiles (profile_name, import_kind, column_map_json, created_by_user_id)
                VALUES (?, ?, ?, ?)
                """,
                profileName, kind.dbValue(), mapJson, actorUserId);
    }

    private MappingProfileView loadProfileById(JdbcClient db, long profileId) {
        return db.sql("""
                        SELECT id, profile_name, import_kind, column_map_json, updated_at
                        FROM dbo.onboarding_mapping_profiles
                        WHERE id = ?
                        """)
                .param(profileId)
                .query((rs, n) -> mapProfileRow(
                        rs.getLong("id"),
                        rs.getString("profile_name"),
                        rs.getString("import_kind"),
                        rs.getString("column_map_json"),
                        rs.getObject("updated_at", LocalDateTime.class)))
                .optional()
                .orElseThrow(() -> new OnboardingValidationException("Mapping profile not found: #" + profileId));
    }

    private void insertErrors(JdbcClient db, long jobId, List<ImportErrorRow> errors) {
        int limit = Math.min(errors.size(), MAX_STORED_ERRORS);
        for (int i = 0; i < limit; i++) {
            ImportErrorRow err = errors.get(i);
            db.sql("""
                    INSERT INTO dbo.onboarding_import_errors (job_id, source_file, row_number, severity, field_name, message)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """)
                    .params(
                            jobId,
                            truncate(err.sourceFile() == null ? "upload" : err.sourceFile(), 120),
                            err.rowNumber(),
                            "warning".equalsIgnoreCase(err.severity()) ? "warning" : "error",
                            text(truncate(err.fieldName(), 80)),
                            truncate(err.message(), 400))
                    .update();
        }
    }

    private void ensureJobExists(JdbcClient db, long jobId) {
        Long count = db.sql("SELECT COUNT(*) FROM dbo.onboarding_import_jobs WHERE id = ?")
                .param(jobId).query(Long.class).single();
        if (count == null || count == 0) {
            throw new OnboardingValidationException("Import job not found: #" + jobId);
        }
    }

    private JobRecord loadJobRecord(JdbcClient db, long jobId) {
        return db.sql("""
                        SELECT id, import_kind, mapping_profile_id, file_name, status,
                               total_rows, create_count, update_count, skip_count, error_count,
                               raw_headers_json, sample_rows_json, column_map_json,
                               staged_payload_json, summary_json, created_at, committed_at
                        FROM dbo.onboarding_import_jobs
                        WHERE id = ?
                        """)
                .param(jobId)
                .query((rs, n) -> {
                    Long mpId = rs.getObject("mapping_profile_id") == null ? null : rs.getLong("mapping_profile_id");
                    return new JobRecord(
                            rs.getLong("id"),
                            ImportKind.fromDbValue(rs.getString("import_kind")),
                            mpId,
                            rs.getString("file_name"),
                            rs.getString("status"),
                            rs.getInt("total_rows"),
                            rs.getInt("create_count"),
                            rs.getInt("update_count"),
                            rs.getInt("skip_count"),
                            rs.getInt("error_count"),
                            rs.getString("raw_headers_json"),
                            rs.getString("sample_rows_json"),
                            rs.getString("column_map_json"),
                            rs.getString("staged_payload_json"),
                            rs.getString("summary_json"),
                            readInstant(rs.getObject("created_at", LocalDateTime.class)),
                            readInstant(rs.getObject("committed_at", LocalDateTime.class)));
                })
                .optional()
                .orElseThrow(() -> new OnboardingValidationException("Import job not found: #" + jobId));
    }

    private ImportJobDetail loadJobDetail(JdbcClient db, long jobId) {
        JobRecord rec = loadJobRecord(db, jobId);
        ImportJobSummary summary = new ImportJobSummary(
                rec.id(),
                rec.kind(),
                rec.fileName(),
                rec.status(),
                rec.totalRows(),
                rec.createCount(),
                rec.updateCount(),
                rec.skipCount(),
                rec.errorCount(),
                rec.createdAt(),
                rec.committedAt());
        List<String> headers = readJsonOrDefault(rec.rawHeadersJson(), LIST_STRING, List.of());
        List<List<String>> samples = readJsonOrDefault(rec.sampleRowsJson(), LIST_LIST_STRING, List.of());
        Map<String, String> columnMap = readJsonOrDefault(rec.columnMapJson(), MAP_STRING_STRING, Map.of());
        List<ImportErrorRow> errors = loadErrors(db, jobId);
        Map<String, Integer> breakdown = extractBreakdown(rec.summaryJson());

        return new ImportJobDetail(
                summary,
                headers,
                samples,
                columnMap,
                targetFieldsFor(rec.kind()),
                errors,
                breakdown);
    }

    private List<ImportErrorRow> loadErrors(JdbcClient db, long jobId) {
        return db.sql("""
                        SELECT source_file, row_number, severity, field_name, message
                        FROM dbo.onboarding_import_errors
                        WHERE job_id = ?
                        ORDER BY row_number ASC, id ASC
                        """)
                .param(jobId)
                .query((rs, n) -> new ImportErrorRow(
                        rs.getString("source_file"),
                        rs.getInt("row_number"),
                        rs.getString("severity"),
                        rs.getString("field_name"),
                        rs.getString("message")))
                .list();
    }

    private static Map<String, Integer> extractBreakdown(String summaryJson) {
        if (summaryJson == null || summaryJson.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode root = JSON.readTree(summaryJson);
            JsonNode bd = root == null ? null : root.get("entityBreakdown");
            if (bd == null || !bd.isObject()) {
                return Map.of();
            }
            Map<String, Integer> out = new LinkedHashMap<>();
            bd.properties().forEach(e -> {
                if (e.getValue() != null && e.getValue().isNumber()) {
                    out.put(e.getKey(), e.getValue().asInt());
                }
            });
            return Collections.unmodifiableMap(out);
        } catch (RuntimeException ex) {
            return Map.of();
        }
    }

    private static MappingProfileView mapProfileRow(
            long id,
            String name,
            String kindDb,
            String mapJson,
            LocalDateTime updatedAt) {
        return new MappingProfileView(
                id,
                name,
                ImportKind.fromDbValue(kindDb),
                readJsonOrDefault(mapJson, MAP_STRING_STRING, Map.of()),
                readInstant(updatedAt));
    }

    // ---- Lookup Cache for Dry-Run Diffs ----------------------------------------------------------------

    private static final class LookupCache {
        private final Map<String, Set<String>> externalIds = new HashMap<>();
        private final Set<String> schoolCodes = new HashSet<>();
        private final Set<String> schoolNames = new HashSet<>();
        private final List<String> activeSchoolRefs = new ArrayList<>();
        private final Set<String> schoolYearNames = new HashSet<>();
        private final Set<String> termKeys = new HashSet<>();
        private final Set<String> staffEmails = new HashSet<>();
        private final Set<String> staffPics = new HashSet<>();
        private final Set<String> studentSisIds = new HashSet<>();
        private final Set<String> studentStateIds = new HashSet<>();
        private final Set<String> guardianEmails = new HashSet<>();
        private final Set<String> courseCodes = new HashSet<>();
        private final Set<String> sectionKeys = new HashSet<>();
        private final Set<String> stagedLinks = new HashSet<>();

        static LookupCache load(JdbcClient db) {
            LookupCache c = new LookupCache();
            db.sql("SELECT entity_type, external_id FROM dbo.onboarding_external_ids")
                    .query((rs, n) -> {
                        c.addExternal(rs.getString("entity_type"), rs.getString("external_id"));
                        return null;
                    }).list();
            db.sql("SELECT name, state_school_code, active FROM dbo.schools")
                    .query((rs, n) -> {
                        String name = rs.getString("name");
                        String code = rs.getString("state_school_code");
                        if (name != null) {
                            c.schoolNames.add(name.trim().toLowerCase(Locale.ROOT));
                        }
                        if (code != null) {
                            c.schoolCodes.add(code.trim().toLowerCase(Locale.ROOT));
                        }
                        if (rs.getBoolean("active")) {
                            c.activeSchoolRefs.add(code != null ? code : name);
                        }
                        return null;
                    }).list();
            db.sql("SELECT name FROM dbo.school_years")
                    .query((rs, n) -> {
                        String name = rs.getString("name");
                        if (name != null) {
                            c.schoolYearNames.add(name.trim().toLowerCase(Locale.ROOT));
                        }
                        return null;
                    }).list();
            db.sql("SELECT name, code FROM dbo.terms")
                    .query((rs, n) -> {
                        String name = rs.getString("name");
                        String code = rs.getString("code");
                        if (name != null) {
                            c.termKeys.add(name.trim().toLowerCase(Locale.ROOT));
                        }
                        if (code != null) {
                            c.termKeys.add(code.trim().toLowerCase(Locale.ROOT));
                        }
                        return null;
                    }).list();
            db.sql("SELECT email, state_staff_id FROM dbo.users")
                    .query((rs, n) -> {
                        String email = rs.getString("email");
                        String pic = rs.getString("state_staff_id");
                        if (email != null) {
                            c.staffEmails.add(email.trim().toLowerCase(Locale.ROOT));
                        }
                        if (pic != null) {
                            c.staffPics.add(pic.trim().toLowerCase(Locale.ROOT));
                        }
                        return null;
                    }).list();
            db.sql("SELECT sis_id, state_student_id, uic FROM dbo.students")
                    .query((rs, n) -> {
                        String sis = rs.getString("sis_id");
                        String stateId = rs.getString("state_student_id");
                        String uic = rs.getString("uic");
                        if (sis != null) {
                            c.studentSisIds.add(sis.trim().toLowerCase(Locale.ROOT));
                        }
                        if (stateId != null) {
                            c.studentStateIds.add(stateId.trim().toLowerCase(Locale.ROOT));
                        }
                        if (uic != null) {
                            c.studentStateIds.add(uic.trim().toLowerCase(Locale.ROOT));
                        }
                        return null;
                    }).list();
            db.sql("SELECT email FROM dbo.guardians WHERE email IS NOT NULL")
                    .query((rs, n) -> {
                        String email = rs.getString("email");
                        if (email != null) {
                            c.guardianEmails.add(email.trim().toLowerCase(Locale.ROOT));
                        }
                        return null;
                    }).list();
            db.sql("SELECT course_code FROM dbo.courses")
                    .query((rs, n) -> {
                        String code = rs.getString("course_code");
                        if (code != null) {
                            c.courseCodes.add(code.trim().toLowerCase(Locale.ROOT));
                        }
                        return null;
                    }).list();
            db.sql("SELECT c.course_code, s.section_number FROM dbo.sections AS s JOIN dbo.courses AS c ON c.id = s.course_id")
                    .query((rs, n) -> {
                        String key = (rs.getString("course_code") + "::" + rs.getString("section_number")).toLowerCase(Locale.ROOT);
                        c.sectionKeys.add(key);
                        return null;
                    }).list();
            return c;
        }

        private void addExternal(String type, String extId) {
            if (type != null && extId != null) {
                externalIds.computeIfAbsent(type.toLowerCase(Locale.ROOT), k -> new HashSet<>())
                        .add(extId.trim().toLowerCase(Locale.ROOT));
            }
        }

        private boolean hasExternal(String type, String extId) {
            if (extId == null || extId.isBlank()) {
                return false;
            }
            Set<String> set = externalIds.get(type.toLowerCase(Locale.ROOT));
            return set != null && set.contains(extId.trim().toLowerCase(Locale.ROOT));
        }

        String soleSchoolCodeOrName() {
            return activeSchoolRefs.size() == 1 ? activeSchoolRefs.get(0) : null;
        }

        boolean hasSchool(String extId, String code, String name) {
            return hasExternal("school", extId)
                    || (code != null && schoolCodes.contains(code.trim().toLowerCase(Locale.ROOT)))
                    || (name != null && schoolNames.contains(name.trim().toLowerCase(Locale.ROOT)));
        }

        void registerStagedSchool(String extId, String code, String name) {
            addExternal("school", extId);
            if (code != null) {
                schoolCodes.add(code.trim().toLowerCase(Locale.ROOT));
            }
            if (name != null) {
                schoolNames.add(name.trim().toLowerCase(Locale.ROOT));
            }
            if (activeSchoolRefs.isEmpty()) {
                activeSchoolRefs.add(code != null ? code : name);
            }
        }

        boolean hasSchoolYear(String extId, String name) {
            return hasExternal("school_year", extId)
                    || (name != null && schoolYearNames.contains(name.trim().toLowerCase(Locale.ROOT)));
        }

        void registerStagedSchoolYear(String extId, String name) {
            addExternal("school_year", extId);
            if (name != null) {
                schoolYearNames.add(name.trim().toLowerCase(Locale.ROOT));
            }
        }

        boolean hasTerm(String extId, String name, String code) {
            return hasExternal("term", extId)
                    || (name != null && termKeys.contains(name.trim().toLowerCase(Locale.ROOT)))
                    || (code != null && termKeys.contains(code.trim().toLowerCase(Locale.ROOT)));
        }

        void registerStagedTerm(String extId, String name, String code) {
            addExternal("term", extId);
            if (name != null) {
                termKeys.add(name.trim().toLowerCase(Locale.ROOT));
            }
            if (code != null) {
                termKeys.add(code.trim().toLowerCase(Locale.ROOT));
            }
        }

        boolean hasStaff(String extId, String email, String pic) {
            return hasExternal("staff", extId)
                    || (email != null && staffEmails.contains(email.trim().toLowerCase(Locale.ROOT)))
                    || (pic != null && staffPics.contains(pic.trim().toLowerCase(Locale.ROOT)));
        }

        void registerStagedStaff(String extId, String email, String pic) {
            addExternal("staff", extId);
            if (email != null) {
                staffEmails.add(email.trim().toLowerCase(Locale.ROOT));
            }
            if (pic != null) {
                staffPics.add(pic.trim().toLowerCase(Locale.ROOT));
            }
        }

        boolean hasStudent(String extId, String sisId, String stateId) {
            return hasExternal("student", extId)
                    || (sisId != null && studentSisIds.contains(sisId.trim().toLowerCase(Locale.ROOT)))
                    || (stateId != null && studentStateIds.contains(stateId.trim().toLowerCase(Locale.ROOT)));
        }

        void registerStagedStudent(String extId, String sisId, String stateId) {
            addExternal("student", extId);
            if (sisId != null) {
                studentSisIds.add(sisId.trim().toLowerCase(Locale.ROOT));
            }
            if (stateId != null) {
                studentStateIds.add(stateId.trim().toLowerCase(Locale.ROOT));
            }
        }

        boolean hasGuardian(String extId, String email) {
            return hasExternal("guardian", extId)
                    || (email != null && guardianEmails.contains(email.trim().toLowerCase(Locale.ROOT)));
        }

        void registerStagedGuardian(String extId, String email) {
            addExternal("guardian", extId);
            if (email != null) {
                guardianEmails.add(email.trim().toLowerCase(Locale.ROOT));
            }
        }

        boolean hasCourse(String extId, String code) {
            return hasExternal("course", extId)
                    || (code != null && courseCodes.contains(code.trim().toLowerCase(Locale.ROOT)));
        }

        boolean registerStagedCourseIfNew(String extId, String code) {
            boolean isNew = stagedLinks.add("course::" + extId.toLowerCase(Locale.ROOT));
            addExternal("course", extId);
            if (code != null) {
                courseCodes.add(code.trim().toLowerCase(Locale.ROOT));
            }
            return isNew;
        }

        boolean hasSection(String extId, String courseCode, String sectionNumber) {
            return hasExternal("section", extId)
                    || (courseCode != null && sectionNumber != null
                            && sectionKeys.contains((courseCode + "::" + sectionNumber).toLowerCase(Locale.ROOT)));
        }

        boolean registerStagedSectionIfNew(String extId, String courseCode, String sectionNumber) {
            boolean isNew = stagedLinks.add("section::" + extId.toLowerCase(Locale.ROOT));
            addExternal("section", extId);
            if (courseCode != null && sectionNumber != null) {
                sectionKeys.add((courseCode + "::" + sectionNumber).toLowerCase(Locale.ROOT));
            }
            return isNew;
        }

        boolean hasSectionTeacher(String extId) {
            return hasExternal("section_teacher", extId);
        }

        boolean hasSchedule(String extId) {
            return hasExternal("student_schedule", extId);
        }

        boolean registerStagedLinkIfNew(String key) {
            return stagedLinks.add(key.toLowerCase(Locale.ROOT));
        }
    }

    // ---- Internal Staged Payload Records ---------------------------------------------------------------

    private record JobRecord(
            long id,
            ImportKind kind,
            Long mappingProfileId,
            String fileName,
            String status,
            int totalRows,
            int createCount,
            int updateCount,
            int skipCount,
            int errorCount,
            String rawHeadersJson,
            String sampleRowsJson,
            String columnMapJson,
            String stagedPayloadJson,
            String summaryJson,
            Instant createdAt,
            Instant committedAt) {}

    private record DryRunResult(
            int totalRows,
            int createCount,
            int updateCount,
            int skipCount,
            int errorCount,
            List<ImportErrorRow> errors,
            StagedBundle bundle,
            Map<String, Integer> entityBreakdown) {}

    record CsvStoredRow(int lineNumber, List<String> cells) {}

    record CsvJobPayload(List<String> rawHeaders, List<CsvStoredRow> rawRows, StagedBundle stagedBundle) {}

    record StagedSchool(String externalId, String name, String stateSchoolCode, String entityType, boolean active) {}

    record StagedSchoolYear(String externalId, String name, String startsOn, String endsOn) {}

    record StagedTerm(
            String externalId,
            String schoolYearExternalId,
            String name,
            String code,
            String termKind,
            String startsOn,
            String endsOn) {}

    record StagedStaff(
            String externalId,
            String email,
            String firstName,
            String middleName,
            String lastName,
            String pic,
            String employeeNumber,
            String roleKey,
            String schoolRef,
            String jobTitle,
            String phone,
            String roomNumber,
            String hireDate,
            String fte) {}

    record StagedStudent(
            String externalId,
            String sisId,
            String stateStudentId,
            String firstName,
            String middleName,
            String lastName,
            String preferredFirstName,
            String birthDate,
            String gender,
            String gradeLevel,
            String schoolRef,
            String entryDate,
            String exitDate,
            String entryCode,
            String exitCode,
            String fte,
            Integer graduationCohortYear,
            String status) {}

    record StagedGuardian(
            String externalId,
            List<String> studentRefs,
            String firstName,
            String lastName,
            String email,
            String phoneMobile,
            String phoneHome,
            String phoneWork,
            String relationship,
            boolean livesWith,
            Boolean educationalRights,
            Integer emergencyPriority,
            String preferredLanguage,
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode) {}

    record StagedCourse(
            String externalId,
            String schoolRef,
            String courseCode,
            String title,
            String department,
            String credits) {}

    record StagedSection(
            String externalId,
            String schoolRef,
            String courseExternalId,
            String courseCode,
            String sectionNumber,
            String termRef,
            String periodCode,
            String room) {}

    record StagedSectionTeacher(
            String externalId,
            String sectionExternalId,
            String staffRef,
            String teacherRole,
            String startsOn,
            String endsOn) {}

    record StagedStudentSchedule(
            String externalId,
            String sectionExternalId,
            String studentRef,
            String startDate,
            String endDate) {}

    record StagedBundle(
            List<StagedSchool> schools,
            List<StagedSchoolYear> schoolYears,
            List<StagedTerm> terms,
            List<StagedStaff> staff,
            List<StagedStudent> students,
            List<StagedGuardian> guardians,
            List<StagedCourse> courses,
            List<StagedSection> sections,
            List<StagedSectionTeacher> sectionTeachers,
            List<StagedStudentSchedule> studentSchedules) {

        StagedBundle {
            schools = schools == null ? List.of() : List.copyOf(schools);
            schoolYears = schoolYears == null ? List.of() : List.copyOf(schoolYears);
            terms = terms == null ? List.of() : List.copyOf(terms);
            staff = staff == null ? List.of() : List.copyOf(staff);
            students = students == null ? List.of() : List.copyOf(students);
            guardians = guardians == null ? List.of() : List.copyOf(guardians);
            courses = courses == null ? List.of() : List.copyOf(courses);
            sections = sections == null ? List.of() : List.copyOf(sections);
            sectionTeachers = sectionTeachers == null ? List.of() : List.copyOf(sectionTeachers);
            studentSchedules = studentSchedules == null ? List.of() : List.copyOf(studentSchedules);
        }

        boolean isEmpty() {
            return schools.isEmpty() && schoolYears.isEmpty() && terms.isEmpty()
                    && staff.isEmpty() && students.isEmpty() && guardians.isEmpty()
                    && courses.isEmpty() && sections.isEmpty() && sectionTeachers.isEmpty()
                    && studentSchedules.isEmpty();
        }
    }

    private static final class StagedBundleBuilder {
        final List<StagedSchool> schools = new ArrayList<>();
        final List<StagedSchoolYear> schoolYears = new ArrayList<>();
        final List<StagedTerm> terms = new ArrayList<>();
        final List<StagedStaff> staff = new ArrayList<>();
        final List<StagedStudent> students = new ArrayList<>();
        final List<StagedGuardian> guardians = new ArrayList<>();
        final List<StagedCourse> courses = new ArrayList<>();
        final List<StagedSection> sections = new ArrayList<>();
        final List<StagedSectionTeacher> sectionTeachers = new ArrayList<>();
        final List<StagedStudentSchedule> studentSchedules = new ArrayList<>();

        StagedBundle toBundle() {
            return new StagedBundle(
                    schools, schoolYears, terms, staff, students,
                    guardians, courses, sections, sectionTeachers, studentSchedules);
        }

        Map<String, Integer> entityBreakdown() {
            Map<String, Integer> m = new LinkedHashMap<>();
            if (!schools.isEmpty()) m.put("Schools", schools.size());
            if (!schoolYears.isEmpty()) m.put("School Years", schoolYears.size());
            if (!terms.isEmpty()) m.put("Terms", terms.size());
            if (!staff.isEmpty()) m.put("Staff", staff.size());
            if (!students.isEmpty()) m.put("Students", students.size());
            if (!guardians.isEmpty()) m.put("Guardians", guardians.size());
            if (!courses.isEmpty()) m.put("Courses", courses.size());
            if (!sections.isEmpty()) m.put("Sections", sections.size());
            if (!sectionTeachers.isEmpty()) m.put("Teacher Assignments", sectionTeachers.size());
            if (!studentSchedules.isEmpty()) m.put("Student Schedules", studentSchedules.size());
            return Collections.unmodifiableMap(m);
        }
    }

    // ---- Parsing, Formatting & SQL Utility Helpers -----------------------------------------------------

    private static Map<String, String> extractMappedValues(List<String> cells, Map<String, Integer> targetColIdx) {
        Map<String, String> out = new HashMap<>();
        for (var entry : targetColIdx.entrySet()) {
            int idx = entry.getValue();
            if (idx >= 0 && idx < cells.size()) {
                String v = cells.get(idx);
                if (v != null && !v.isBlank()) {
                    out.put(entry.getKey(), v.trim());
                }
            }
        }
        return out;
    }

    private static void addError(
            List<ImportErrorRow> errors,
            String sourceFile,
            int rowNumber,
            String severity,
            String fieldName,
            String message) {
        errors.add(new ImportErrorRow(sourceFile, rowNumber, severity, fieldName, message));
    }

    private static boolean hasErrorSince(List<ImportErrorRow> errors, int startIdx) {
        for (int i = startIdx; i < errors.size(); i++) {
            if ("error".equalsIgnoreCase(errors.get(i).severity())) {
                return true;
            }
        }
        return false;
    }

    private static LocalDate parseDateField(
            String raw,
            String sourceFile,
            int rowNumber,
            String fieldName,
            List<ImportErrorRow> errors) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        for (DateTimeFormatter fmt : FLEX_DATE_FORMATS) {
            try {
                return LocalDate.parse(trimmed, fmt);
            } catch (DateTimeParseException ignored) {
                // try next pattern
            }
        }
        addError(errors, sourceFile, rowNumber, "error", fieldName,
                "Invalid date '" + truncate(trimmed, 40) + "' (expected YYYY-MM-DD or MM/DD/YYYY).");
        return null;
    }

    private static BigDecimal parseDecimalField(
            String raw,
            BigDecimal defaultVal,
            BigDecimal min,
            BigDecimal max,
            String sourceFile,
            int rowNumber,
            String fieldName,
            List<ImportErrorRow> errors) {
        if (raw == null || raw.isBlank()) {
            return defaultVal;
        }
        try {
            BigDecimal val = new BigDecimal(raw.trim());
            if (val.compareTo(min) < 0 || val.compareTo(max) > 0) {
                addError(errors, sourceFile, rowNumber, "error", fieldName,
                        fieldName + " must be between " + min + " and " + max + ".");
                return defaultVal;
            }
            return val;
        } catch (NumberFormatException ex) {
            addError(errors, sourceFile, rowNumber, "error", fieldName,
                    "Invalid decimal value '" + truncate(raw, 40) + "'.");
            return defaultVal;
        }
    }

    private static Integer parseIntRange(
            String raw,
            int min,
            int max,
            String sourceFile,
            int rowNumber,
            String fieldName,
            List<ImportErrorRow> errors) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            int val = Integer.parseInt(raw.trim());
            if (val < min || val > max) {
                addError(errors, sourceFile, rowNumber, "error", fieldName,
                        fieldName + " must be between " + min + " and " + max + ".");
                return null;
            }
            return val;
        } catch (NumberFormatException ex) {
            addError(errors, sourceFile, rowNumber, "error", fieldName,
                    "Invalid whole number '" + truncate(raw, 40) + "'.");
            return null;
        }
    }

    private static Integer parseYearField(
            String raw,
            String sourceFile,
            int rowNumber,
            String fieldName,
            List<ImportErrorRow> errors) {
        return parseIntRange(raw, 1900, 2200, sourceFile, rowNumber, fieldName, errors);
    }

    private static boolean parseBoolean(String raw, boolean defaultVal) {
        if (raw == null || raw.isBlank()) {
            return defaultVal;
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (lower.equals("true") || lower.equals("1") || lower.equals("yes") || lower.equals("y")) {
            return true;
        }
        if (lower.equals("false") || lower.equals("0") || lower.equals("no") || lower.equals("n")) {
            return false;
        }
        return defaultVal;
    }

    private static Boolean parseOptionalBoolean(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parseBoolean(raw, false);
    }

    private static String normalizeEntityType(
            String raw,
            String sourceFile,
            int rowNumber,
            List<ImportErrorRow> errors) {
        if (raw == null || raw.isBlank()) {
            return "lea_school";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT).replace(' ', '_').replace('-', '_');
        if (VALID_ENTITY_TYPES.contains(norm)) {
            return norm;
        }
        if (norm.contains("early") || norm.contains("college")) {
            return "early_college";
        }
        if (norm.contains("career") || norm.contains("tech") || norm.contains("uep") || norm.contains("provider")) {
            return "unique_education_provider";
        }
        addError(errors, sourceFile, rowNumber, "warning", "entity_type",
                "Unrecognized entity type '" + raw + "'; defaulting to 'lea_school'.");
        return "lea_school";
    }

    private static String normalizeGradeLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String clean = raw.trim().toUpperCase(Locale.ROOT);
        if (clean.equals("K") || clean.equals("KG") || clean.equals("KINDERGARTEN") || clean.equals("00")) {
            return "KG";
        }
        if (clean.equals("PK") || clean.equals("PRE-K") || clean.equals("PREK") || clean.equals("ECSE")) {
            return "PK";
        }
        if (clean.length() == 1 && Character.isDigit(clean.charAt(0))) {
            return "0" + clean;
        }
        return truncate(clean, 10);
    }

    private static String normalizeGender(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if (u.equals("FEMALE") || u.equals("F")) return "F";
        if (u.equals("MALE") || u.equals("M")) return "M";
        if (u.equals("NONBINARY") || u.equals("NON-BINARY") || u.equals("X")) return "X";
        return truncate(raw.trim(), 20);
    }

    private static String normalizeStudentStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return "active";
        }
        String l = raw.trim().toLowerCase(Locale.ROOT);
        if (l.startsWith("withdr") || l.equals("exited")) return "withdrawn";
        if (l.startsWith("inact") || l.equals("0") || l.equals("false")) return "inactive";
        return "active";
    }

    private static String normalizeRoleKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String compact = compactAlias(raw);
        return switch (compact) {
            case "teacher", "instructor", "educator", "aide", "proctor" -> "teacher";
            case "schooladmin", "principal", "assistantprincipal", "siteadministrator", "administrator" -> "school_admin";
            case "districtadmin", "superintendent", "districtadministrator", "systemadministrator" -> "district_admin";
            case "dataadmin", "datamanager", "itadmin" -> "data_admin";
            case "registrar", "enrollmentclerk" -> "registrar";
            case "counselor", "schoolcounselor", "guidancecounselor" -> "counselor";
            case "attendanceclerk", "attendance" -> "attendance_clerk";
            case "casemanager", "iepmanager" -> "case_manager";
            case "speddirector", "specialeddirector" -> "sped_director";
            case "pupilaccountant", "pupilaccounting" -> "pupil_accountant";
            default -> null;
        };
    }

    private static String mapOneRosterStaffRole(String roleLower) {
        return switch (roleLower) {
            case "districtadministrator", "systemadministrator" -> "district_admin";
            case "administrator", "principal", "siteadministrator" -> "school_admin";
            case "counselor" -> "counselor";
            default -> "teacher";
        };
    }

    private static boolean isOneRosterDeleted(Map<String, String> row) {
        return "tobedeleted".equalsIgnoreCase(clean(row.get("status")));
    }

    private static String extractOneRosterStateId(String userIds, String masterId) {
        if (userIds != null) {
            Matcher m = USER_ID_PAIR.matcher(userIds);
            while (m.find()) {
                String k = m.group(1).trim().toLowerCase(Locale.ROOT);
                String v = m.group(2).trim();
                if (!v.isEmpty() && (k.equals("uic") || k.equals("state") || k.equals("stateid") || k.equals("statestudentid"))) {
                    return v;
                }
            }
        }
        return masterId;
    }

    private static String extractOneRosterPic(String userIds) {
        if (userIds != null) {
            Matcher m = USER_ID_PAIR.matcher(userIds);
            while (m.find()) {
                String k = m.group(1).trim().toLowerCase(Locale.ROOT);
                String v = m.group(2).trim();
                if (!v.isEmpty() && (k.equals("pic") || k.equals("statestaffid") || k.equals("staffstateid"))) {
                    return v;
                }
            }
        }
        return null;
    }

    private static String normalizeSchoolYearName(String title, LocalDate start, LocalDate end) {
        String candidate = clean(title);
        if (candidate != null && candidate.length() <= 20) {
            return candidate;
        }
        return start.getYear() + "-" + String.format("%02d", end.getYear() % 100);
    }

    private static String mapOneRosterTermKind(String type, String title) {
        String combined = ((type == null ? "" : type) + " " + (title == null ? "" : title)).toLowerCase(Locale.ROOT);
        if (combined.contains("trimester") || combined.contains("tri")) return "trimester";
        if (combined.contains("quarter") || combined.contains("q1") || combined.contains("q2")
                || combined.contains("q3") || combined.contains("q4") || combined.contains("gradingperiod")) return "quarter";
        if (combined.contains("year") || combined.contains("full")) return "year";
        return "semester";
    }

    private static String deriveTermCode(String title, String extId) {
        String t = title == null ? "" : title.trim();
        if (t.length() <= 10 && !t.contains(" ")) {
            return t.toUpperCase(Locale.ROOT);
        }
        String lower = t.toLowerCase(Locale.ROOT);
        if (lower.contains("fall") || lower.contains("semester 1")) return "S1";
        if (lower.contains("spring") || lower.contains("semester 2")) return "S2";
        if (lower.contains("quarter 1")) return "Q1";
        if (lower.contains("quarter 2")) return "Q2";
        if (lower.contains("quarter 3")) return "Q3";
        if (lower.contains("quarter 4")) return "Q4";
        return truncate(extId != null ? extId : t, 20);
    }

    private static List<String> splitListTokens(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : raw.split("[,;|]")) {
            String t = part.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    private static String firstCsvToken(String raw) {
        List<String> tokens = splitListTokens(raw);
        return tokens.isEmpty() ? null : tokens.get(0);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    private static int parseDigitsOrDefault(String raw, int fallback) {
        if (raw == null) {
            return fallback;
        }
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            if (Character.isDigit(raw.charAt(i))) {
                digits.append(raw.charAt(i));
            }
        }
        if (digits.isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(digits.toString());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static String textNode(JsonNode obj, String... keys) {
        for (String key : keys) {
            JsonNode n = obj.get(key);
            if (n != null && n.isString()) {
                String v = clean(n.asString());
                if (v != null) {
                    return v;
                }
            }
        }
        return null;
    }

    private static String resolveOneRosterOrgRef(
            LookupCache cache,
            String primaryOrg,
            String roleOrg,
            String orgSourcedIds,
            String inferredSchool) {
        for (String candidate : new String[] {primaryOrg, roleOrg}) {
            if (candidate != null && cache.hasSchool(candidate, candidate, candidate)) {
                return candidate;
            }
        }
        for (String token : splitListTokens(orgSourcedIds)) {
            if (cache.hasSchool(token, token, token)) {
                return token;
            }
        }
        if (inferredSchool != null && cache.hasSchool(inferredSchool, inferredSchool, inferredSchool)) {
            return inferredSchool;
        }
        return firstNonBlank(primaryOrg, roleOrg, firstCsvToken(orgSourcedIds), inferredSchool);
    }

    private static String clean(String value) {
        if (value == null) {
            return null;
        }
        String t = value.trim();
        return t.isEmpty() ? null : t;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable.", e);
        }
    }

    private static Instant readInstant(LocalDateTime ldt) {
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    private static String writeJson(Object obj) {
        return JSON.writeValueAsString(obj);
    }

    private static <T> T readJsonOrDefault(String json, TypeReference<T> ref, T fallback) {
        if (json == null || json.isBlank()) {
            return fallback;
        }
        try {
            T val = JSON.readValue(json, ref);
            return val == null ? fallback : val;
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    private static long insertId(JdbcClient jdbc, String insertSql, Object... params) {
        return jdbc.sql(insertSql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(params)
                .query(Long.class)
                .single();
    }

    private static <T> T audited(DataSource ds, long actorUserId, Supplier<T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> audited(ds, actorUserId, work));
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Running onboarding import operation as actor " + actorUserId, null, e);
        }
    }

    private static Object text(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object date(LocalDate value) {
        return value == null ? new SqlParameterValue(Types.DATE, null) : Date.valueOf(value);
    }

    private static Object bigint(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Object integer(Integer value) {
        return value == null ? new SqlParameterValue(Types.INTEGER, null) : value;
    }

    private static Object bool(Boolean value) {
        return value == null ? new SqlParameterValue(Types.BIT, null) : (value ? 1 : 0);
    }
}
