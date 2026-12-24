package org.hydrogen.domain.mtss;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.counseling.EwsCalculationService;
import org.hydrogen.domain.mtss.MtssSyncModels.EdFiInboundStatus;
import org.hydrogen.domain.mtss.MtssSyncModels.SyncHubDashboard;
import org.hydrogen.domain.mtss.MtssSyncModels.SyncPreviewResult;
import org.hydrogen.domain.mtss.MtssSyncModels.SyncProfileView;
import org.hydrogen.domain.mtss.MtssSyncModels.SyncRowIssue;
import org.hydrogen.domain.mtss.MtssSyncModels.SyncRunView;
import org.hydrogen.domain.mtss.MtssSyncModels.SyncSourceKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Universal Inbound Data Sync service for Hydrogen MTSS ({@code V097}).
 *
 * <p>Validates and imports vendor-neutral CSV exports from a host SIS (OneRoster rosters, daily
 * attendance, current grades, and behavior/discipline incidents) and universal assessment screeners
 * (NWEA MAP, i-Ready, Acadience/DIBELS, FastBridge, and generic assessment-warehouse CSVs) into the
 * district's existing shadow tables, logs every dry-run and committed run in
 * {@code dbo.mtss_sync_runs}, and optionally recalculates Early Warning (EWS) snapshots.
 */
@Service
public class MtssInboundSyncService {

    private static final Logger log = LoggerFactory.getLogger(MtssInboundSyncService.class);

    public static final int MAX_CSV_BYTES = 10 * 1024 * 1024;
    public static final int MAX_CSV_ROWS = 50_000;
    private static final int MAX_RECORDED_ISSUES = 100;
    private static final int MAX_PROFILE_NAME_LEN = 120;
    private static final int MAX_SOURCE_LABEL_LEN = 160;
    private static final BigDecimal MAX_SCALE_SCORE = new BigDecimal("9999999.99");
    private static final BigDecimal MIN_SCALE_SCORE = new BigDecimal("-9999999.99");
    private static final BigDecimal FULL_DAY_RATIO = new BigDecimal("1.0000");
    private static final BigDecimal HALF_DAY_RATIO = new BigDecimal("0.5000");
    private static final BigDecimal TARDY_RATIO = new BigDecimal("0.9583");
    private static final BigDecimal ZERO_RATIO = new BigDecimal("0.0000");

    private static final Set<String> RBG3_GRADES = Set.of("00", "K", "KG", "0K", "1", "01", "2", "02", "3", "03");

    private static final List<DateTimeFormatter> DATE_FORMATTERS = List.of(
            DateTimeFormatter.ISO_LOCAL_DATE,
            DateTimeFormatter.ofPattern("M/d/uuuu", Locale.US),
            DateTimeFormatter.ofPattern("MM/dd/uuuu", Locale.US),
            DateTimeFormatter.ofPattern("uuuu/M/d", Locale.US),
            DateTimeFormatter.ofPattern("M-d-uuuu", Locale.US));

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final EwsCalculationService ewsCalculationService;

    @Autowired
    public MtssInboundSyncService(ObjectProvider<EwsCalculationService> ewsProvider) {
        this(ewsProvider != null ? ewsProvider.getIfAvailable() : null);
    }

    public MtssInboundSyncService(EwsCalculationService ewsCalculationService) {
        this.ewsCalculationService = ewsCalculationService;
    }

    public MtssInboundSyncService() {
        this((EwsCalculationService) null);
    }

    // ---- Dashboard & Profile Management -----------------------------------------------------------------

    /** Loads the MTSS Inbound Data Sync Hub dashboard state for a district. */
    public SyncHubDashboard loadDashboard(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);

        List<SyncProfileView> profiles = jdbc.sql("""
                        SELECT id, profile_name, source_kind, mapping_json, active,
                               created_by_user_id, created_at, updated_at
                        FROM dbo.mtss_sync_profiles
                        ORDER BY active DESC, updated_at DESC, id DESC
                        """)
                .query((rs, n) -> new SyncProfileView(
                        rs.getLong("id"),
                        rs.getString("profile_name"),
                        SyncSourceKind.fromDbValue(rs.getString("source_kind"))
                                .orElse(SyncSourceKind.SCREENER_WAREHOUSE_CSV),
                        rs.getString("mapping_json"),
                        rs.getBoolean("active"),
                        rs.getLong("created_by_user_id"),
                        readInstant(rs, "created_at"),
                        readInstant(rs, "updated_at")))
                .list();

        List<SyncRunView> recentRuns = jdbc.sql("""
                        SELECT TOP (20)
                               r.id, r.profile_id, r.source_kind, r.source_label, r.dry_run, r.status,
                               r.rows_total, r.rows_matched, r.rows_upserted, r.rows_skipped,
                               r.summary_json, r.started_by_user_id,
                               COALESCE(u.display_name, N'System') COLLATE DATABASE_DEFAULT AS started_by_name,
                               r.started_at, r.finished_at
                        FROM dbo.mtss_sync_runs AS r
                        LEFT JOIN dbo.users AS u ON u.id = r.started_by_user_id
                        ORDER BY r.started_at DESC, r.id DESC
                        """)
                .query((rs, n) -> new SyncRunView(
                        rs.getLong("id"),
                        readNullableLong(rs, "profile_id"),
                        SyncSourceKind.fromDbValue(rs.getString("source_kind"))
                                .orElse(SyncSourceKind.SCREENER_WAREHOUSE_CSV),
                        rs.getString("source_label"),
                        rs.getBoolean("dry_run"),
                        rs.getString("status"),
                        rs.getInt("rows_total"),
                        rs.getInt("rows_matched"),
                        rs.getInt("rows_upserted"),
                        rs.getInt("rows_skipped"),
                        rs.getString("summary_json"),
                        rs.getLong("started_by_user_id"),
                        rs.getString("started_by_name"),
                        readInstant(rs, "started_at"),
                        readInstant(rs, "finished_at")))
                .list();

        int activeStudents = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.students
                        WHERE status COLLATE DATABASE_DEFAULT = N'active'
                        """)
                .query(Integer.class)
                .optional()
                .orElse(0);

        long totalRuns = jdbc.sql("SELECT COUNT(*) FROM dbo.mtss_sync_runs")
                .query(Long.class)
                .optional()
                .orElse(0L);

        EdFiInboundStatus edFiStatus = inspectEdFiInboundStatus(jdbc);

        return new SyncHubDashboard(profiles, recentRuns, edFiStatus, activeStudents, totalRuns);
    }

    /** Creates or updates a named mapping profile in {@code dbo.mtss_sync_profiles}. */
    public SyncProfileView saveProfile(
            DataSource ds,
            long actorUserId,
            String profileName,
            SyncSourceKind kind,
            String mappingJson) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(kind, "kind");
        if (actorUserId <= 0) {
            throw new IllegalArgumentException("A signed-in user is required to save a sync profile.");
        }
        String cleanName = trimToNull(profileName, MAX_PROFILE_NAME_LEN);
        if (cleanName == null) {
            throw new IllegalArgumentException("Enter a profile name.");
        }
        String cleanJson = normalizeMappingJson(mappingJson);

        try {
            long profileId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.mtss_sync_profiles (
                            profile_name, source_kind, mapping_json, active, created_by_user_id
                        ) VALUES (?, ?, ?, 1, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, cleanName);
                    ps.setString(2, kind.dbValue());
                    ps.setString(3, cleanJson);
                    ps.setLong(4, actorUserId);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Failed to obtain generated sync profile id.");
                        }
                        return keys.getLong(1);
                    }
                }
            });

            return JdbcClient.create(ds)
                    .sql("""
                            SELECT id, profile_name, source_kind, mapping_json, active,
                                   created_by_user_id, created_at, updated_at
                            FROM dbo.mtss_sync_profiles
                            WHERE id = ?
                            """)
                    .param(profileId)
                    .query((rs, n) -> new SyncProfileView(
                            rs.getLong("id"),
                            rs.getString("profile_name"),
                            SyncSourceKind.fromDbValue(rs.getString("source_kind")).orElse(kind),
                            rs.getString("mapping_json"),
                            rs.getBoolean("active"),
                            rs.getLong("created_by_user_id"),
                            readInstant(rs, "created_at"),
                            readInstant(rs, "updated_at")))
                    .single();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save MTSS sync profile.", e);
        }
    }

    /** Returns a downloadable RFC-4180 CSV template with header row and one synthetic example row. */
    public String sampleCsvFor(SyncSourceKind kind) {
        Objects.requireNonNull(kind, "kind");
        if (!kind.isCsvImportable() || kind.sampleHeaders().isBlank()) {
            throw new IllegalArgumentException("No CSV template is available for " + kind.label() + ".");
        }
        return kind.sampleHeaders() + "\r\n" + kind.sampleRow() + "\r\n";
    }

    /** Triggers Early Warning System (EWS) snapshot recalculation across active schools. */
    public int recalculateEwsForDistrict(DataSource ds, long actorUserId, Long schoolIdOverride) {
        Objects.requireNonNull(ds, "ds");
        if (ewsCalculationService == null) {
            return 0;
        }
        try {
            return ewsCalculationService.refreshSchoolSnapshots(ds, actorUserId, schoolIdOverride, null);
        } catch (SecurityException ex) {
            // Actor was already authorized for mtss.sync_manage; fall back to system batch mode.
            log.debug("Falling back to system batch EWS refresh for user {}: {}", actorUserId, ex.getMessage());
            return ewsCalculationService.refreshSchoolSnapshots(ds, 0L, schoolIdOverride, null);
        }
    }

    // ---- CSV Import & Dry-Run Validation ----------------------------------------------------------------

    /**
     * Parses, validates, and (when {@code dryRun} is {@code false}) imports a host-SIS or universal
     * screener CSV file, records an audit row in {@code dbo.mtss_sync_runs}, and optionally refreshes
     * Early Warning (EWS) snapshots for affected schools.
     */
    public SyncPreviewResult runCsvImport(
            DataSource ds,
            long actorUserId,
            SyncSourceKind kind,
            String filename,
            InputStream csvStream,
            boolean dryRun,
            boolean recalculateEws,
            Long schoolIdOverride) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(csvStream, "csvStream");
        if (actorUserId <= 0) {
            throw new IllegalArgumentException("A signed-in user is required to run an inbound sync.");
        }
        if (!kind.isCsvImportable()) {
            throw new IllegalArgumentException(
                    kind.label() + " runs through the MiDataHub / Ed-Fi connector rather than CSV upload.");
        }

        String csvText = readBoundedUtf8(csvStream);
        List<List<String>> parsedRows = parseRfc4180Csv(csvText);
        if (parsedRows.isEmpty()) {
            throw new IllegalArgumentException("The uploaded CSV file is empty.");
        }

        List<String> rawHeaders = parsedRows.get(0);
        Map<String, Integer> headerIndex = buildNormalizedHeaderIndex(rawHeaders);
        if (headerIndex.isEmpty()) {
            throw new IllegalArgumentException("The uploaded CSV file does not contain column headers.");
        }

        int dataRowCount = Math.max(0, parsedRows.size() - 1);
        if (dataRowCount > MAX_CSV_ROWS) {
            throw new IllegalArgumentException(
                    "CSV exceeds the " + MAX_CSV_ROWS + "-row safety limit (" + dataRowCount + " rows found).");
        }

        String sourceLabel = sanitizeSourceLabel(filename, kind.label());
        JdbcClient jdbc = JdbcClient.create(ds);

        SchoolYearRef currentYear = loadCurrentSchoolYear(jdbc);
        SchoolDirectoryLookup schoolLookup = loadSchools(jdbc);
        if (schoolIdOverride != null && !schoolLookup.containsId(schoolIdOverride)) {
            throw new IllegalArgumentException("Selected building was not found or is inactive.");
        }
        StudentLookup studentLookup = loadStudents(jdbc);

        List<SyncRowIssue> issues = new ArrayList<>();
        List<RosterRow> rosterRows = new ArrayList<>();
        List<AttendanceRow> attendanceRows = new ArrayList<>();
        List<ScreenerRow> screenerRows = new ArrayList<>();
        List<DisciplineRow> disciplineRows = new ArrayList<>();
        List<GradeRow> gradeRows = new ArrayList<>();
        Set<Long> affectedSchoolIds = new LinkedHashSet<>();

        int totalRows = 0;
        int matchedRows = 0;
        int skippedRows = 0;

        for (int i = 1; i < parsedRows.size(); i++) {
            List<String> row = parsedRows.get(i);
            if (isBlankRow(row)) {
                continue;
            }
            totalRows++;
            int csvRowNumber = i + 1;

            switch (kind) {
                case ROSTER_ONEROSTER -> {
                    String identifier = firstPresent(row, headerIndex,
                            "sourcedid", "sourced_id", "sis_id", "student_number", "identifier", "student_id", "local_id");
                    String firstName = firstPresent(row, headerIndex, "givenname", "given_name", "first_name", "firstname");
                    String lastName = firstPresent(row, headerIndex, "familyname", "family_name", "last_name", "lastname");
                    String rawGrades = firstPresent(row, headerIndex, "grades", "grade", "grade_level");
                    String rawSchool = firstPresent(row, headerIndex,
                            "schoolcode", "school_code", "orgsourcedids", "org_sourced_ids", "school_name", "school_id");
                    String rawStatus = firstPresent(row, headerIndex, "status");

                    if (identifier == null || identifier.length() > 32) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Missing or invalid sourcedId / sis_id (max 32 chars).");
                        continue;
                    }
                    if (firstName == null || lastName == null) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Both givenName (first name) and familyName (last name) are required.");
                        continue;
                    }
                    Long targetSchoolId = schoolLookup.resolve(rawSchool, schoolIdOverride);
                    if (targetSchoolId == null) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Could not match a building; choose a default building or verify schoolCode.");
                        continue;
                    }
                    String gradeLevel = normalizeGradeLevel(rawGrades);
                    String status = normalizeRosterStatus(rawStatus);
                    StudentRef existing = studentLookup.find(identifier);
                    if (existing != null) {
                        matchedRows++;
                    }
                    affectedSchoolIds.add(targetSchoolId);
                    rosterRows.add(new RosterRow(
                            existing != null ? existing.id() : null,
                            identifier,
                            truncate(firstName, 100),
                            truncate(lastName, 100),
                            gradeLevel,
                            targetSchoolId,
                            status));
                }
                case SIS_ATTENDANCE_CSV -> {
                    String identifier = extractStudentIdentifier(row, headerIndex);
                    StudentRef student = studentLookup.find(identifier);
                    if (student == null) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Student not found by sis_id / sourcedId.");
                        continue;
                    }
                    LocalDate date = parseFlexibleDate(firstPresent(row, headerIndex,
                            "attendance_date", "date", "event_date", "calendar_date"));
                    if (date == null) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Missing or invalid attendance_date.");
                        continue;
                    }
                    DailyAttendanceMapping mapped = mapDailyAttendanceStatus(firstPresent(row, headerIndex,
                            "status_code", "daily_status", "status", "attendance_code", "code"));
                    if (mapped == null) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Unrecognized attendance status_code.");
                        continue;
                    }
                    long homeSchoolId = schoolIdOverride != null ? schoolIdOverride : student.schoolId();
                    matchedRows++;
                    affectedSchoolIds.add(homeSchoolId);
                    attendanceRows.add(new AttendanceRow(student.id(), homeSchoolId, date, mapped));
                }
                case SCREENER_NWEA, SCREENER_IREADY, SCREENER_ACADIENCE, SCREENER_FASTBRIDGE, SCREENER_WAREHOUSE_CSV -> {
                    String identifier = extractStudentIdentifier(row, headerIndex);
                    StudentRef student = studentLookup.find(identifier);
                    if (student == null) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Student not found by sis_id / sourcedId.");
                        continue;
                    }
                    LocalDate testDate = parseFlexibleDate(firstPresent(row, headerIndex,
                            "test_date", "administered_on", "date", "assessment_date"));
                    if (testDate == null) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Missing or invalid test_date.");
                        continue;
                    }
                    String assessmentName = firstPresent(row, headerIndex, "assessment_name", "assessment", "test_name");
                    String subject = firstPresent(row, headerIndex,
                            "subject", "subject_area", "measure", "subtest", "domain", "discipline");
                    if (subject == null) {
                        if (kind == SyncSourceKind.SCREENER_ACADIENCE) {
                            subject = "Reading Composite";
                        } else {
                            skippedRows++;
                            addIssue(issues, csvRowNumber, identifier, "Missing subject / measure / subtest.");
                            continue;
                        }
                    }
                    subject = truncate(subject, 64);

                    String rawScore = firstPresent(row, headerIndex,
                            "rit_score", "scale_score", "composite_score", "score", "raw_score");
                    BigDecimal scaleScore;
                    try {
                        scaleScore = parseOptionalDecimal(rawScore, MIN_SCALE_SCORE, MAX_SCALE_SCORE);
                    } catch (IllegalArgumentException ex) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Invalid numeric score: " + rawScore);
                        continue;
                    }

                    String rawPct = firstPresent(row, headerIndex, "percentile", "national_percentile", "npr", "pct");
                    Integer percentile;
                    try {
                        percentile = parseOptionalPercentile(rawPct);
                    } catch (IllegalArgumentException ex) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Percentile must be between 1 and 99.");
                        continue;
                    }

                    String rawBand = firstPresent(row, headerIndex,
                            "proficiency_band", "proficiency_level", "proficiency",
                            "placement", "benchmark_status", "risk_level", "performance_level");
                    String proficiencyLevel = normalizeProficiency(rawBand, percentile);
                    String familyDb = resolveAssessmentFamily(kind, assessmentName);
                    String windowDb = resolveAdminWindow(
                            firstPresent(row, headerIndex, "administration_window", "window", "term"), testDate);
                    String gradeTested = resolveGradeTested(
                            firstPresent(row, headerIndex, "grade_tested", "grade", "grade_level"),
                            student.gradeLevel());
                    boolean rbg3Flagged = isRbg3Flagged(gradeTested, subject, proficiencyLevel, percentile);
                    String notes = buildScreenerNotes(kind, assessmentName, rawBand,
                            firstPresent(row, headerIndex, "notes", "comment"));
                    long schoolId = schoolIdOverride != null ? schoolIdOverride : student.schoolId();

                    matchedRows++;
                    affectedSchoolIds.add(schoolId);
                    screenerRows.add(new ScreenerRow(
                            student.id(),
                            schoolId,
                            currentYear != null ? currentYear.id() : null,
                            familyDb,
                            subject,
                            windowDb,
                            testDate,
                            gradeTested,
                            scaleScore,
                            percentile,
                            proficiencyLevel,
                            rbg3Flagged,
                            notes));
                }
                case SIS_DISCIPLINE_CSV -> {
                    String identifier = extractStudentIdentifier(row, headerIndex);
                    StudentRef student = studentLookup.find(identifier);
                    if (student == null) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Student not found by sis_id / sourcedId.");
                        continue;
                    }
                    LocalDate incidentDate = parseFlexibleDate(firstPresent(row, headerIndex,
                            "incident_date", "occurred_on", "date"));
                    if (incidentDate == null) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Missing or invalid incident_date.");
                        continue;
                    }
                    String rawCategory = firstPresent(row, headerIndex,
                            "category", "behavior_code", "behavior", "offense", "incident_type");
                    String behaviorCode = mapBehaviorCode(rawCategory);
                    String severity = mapSeverity(firstPresent(row, headerIndex, "severity", "level"));
                    String locationCode = mapLocationCode(firstPresent(row, headerIndex, "location", "location_code"));
                    String rawIncidentNum = firstPresent(row, headerIndex, "incident_number", "incident_id", "external_id");
                    String summary = firstPresent(row, headerIndex, "summary", "description", "notes");
                    if (summary == null) {
                        summary = "Imported host SIS behavior incident (" + (rawCategory != null ? rawCategory : behaviorCode) + ").";
                    }
                    long schoolId = schoolIdOverride != null ? schoolIdOverride : student.schoolId();
                    String incidentNumber = buildIncidentNumber(rawIncidentNum, student.id(), incidentDate, behaviorCode, severity, csvRowNumber);

                    matchedRows++;
                    affectedSchoolIds.add(schoolId);
                    disciplineRows.add(new DisciplineRow(
                            student.id(),
                            schoolId,
                            incidentNumber,
                            incidentDate,
                            locationCode,
                            behaviorCode,
                            severity,
                            truncate(summary, 1000)));
                }
                case SIS_GRADES_CSV -> {
                    String identifier = extractStudentIdentifier(row, headerIndex);
                    StudentRef student = studentLookup.find(identifier);
                    if (student == null) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Student not found by sis_id / sourcedId.");
                        continue;
                    }
                    String courseCode = firstPresent(row, headerIndex, "course_code", "course", "class_code", "course_name");
                    if (courseCode == null) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Missing course_code.");
                        continue;
                    }
                    String rawPercent = firstPresent(row, headerIndex, "percent_score", "percentage", "percent", "score");
                    String letterGrade = firstPresent(row, headerIndex, "letter_grade", "grade", "mark");
                    BigDecimal percentScore;
                    try {
                        percentScore = parseOptionalDecimal(rawPercent, BigDecimal.ZERO, new BigDecimal("999.999"));
                    } catch (IllegalArgumentException ex) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Invalid percent_score: " + rawPercent);
                        continue;
                    }
                    if (percentScore == null && letterGrade == null) {
                        skippedRows++;
                        addIssue(issues, csvRowNumber, identifier, "Provide percent_score or letter_grade.");
                        continue;
                    }
                    long schoolId = schoolIdOverride != null ? schoolIdOverride : student.schoolId();
                    matchedRows++;
                    affectedSchoolIds.add(schoolId);
                    gradeRows.add(new GradeRow(
                            student.id(),
                            schoolId,
                            truncate(courseCode, 40),
                            percentScore != null ? percentScore.setScale(3, RoundingMode.HALF_UP) : null,
                            letterGrade != null ? truncate(letterGrade.toUpperCase(Locale.ROOT), 10) : null));
                }
                case EDFI_INBOUND -> {
                    // Handled above before loop.
                }
            }
        }

        final int finalTotalRows = totalRows;
        final int finalMatchedRows = matchedRows;
        final int finalSkippedRows = skippedRows;

        CommitOutcome commitOutcome;
        try {
            commitOutcome = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    int upserted = 0;
                    int gradeFailingCount = 0;
                    int gradeUnlinkedSections = 0;

                    if (!dryRun) {
                        switch (kind) {
                            case ROSTER_ONEROSTER -> {
                                for (RosterRow rr : rosterRows) {
                                    upsertRosterStudent(conn, rr, currentYear);
                                    upserted++;
                                }
                            }
                            case SIS_ATTENDANCE_CSV -> {
                                for (AttendanceRow ar : attendanceRows) {
                                    upsertDailyAttendance(conn, ar);
                                    upserted++;
                                }
                            }
                            case SCREENER_NWEA, SCREENER_IREADY, SCREENER_ACADIENCE,
                                    SCREENER_FASTBRIDGE, SCREENER_WAREHOUSE_CSV -> {
                                for (ScreenerRow sr : screenerRows) {
                                    upsertStudentAssessment(conn, sr, actorUserId);
                                    upserted++;
                                }
                            }
                            case SIS_DISCIPLINE_CSV -> {
                                if (currentYear != null) {
                                    for (DisciplineRow dr : disciplineRows) {
                                        upsertDisciplineIncident(conn, dr, currentYear.id(), actorUserId);
                                        upserted++;
                                    }
                                }
                            }
                            case SIS_GRADES_CSV -> {
                                GradeCommitStats stats = upsertTermMarksWhenLinked(conn, gradeRows, currentYear, actorUserId);
                                upserted = stats.upserted();
                                gradeFailingCount = stats.failingRows();
                                gradeUnlinkedSections = stats.unlinkedRows();
                            }
                            case EDFI_INBOUND -> {
                                // Handled above.
                            }
                        }
                    } else if (kind == SyncSourceKind.SIS_GRADES_CSV) {
                        for (GradeRow gr : gradeRows) {
                            if (isFailingGrade(gr.percentScore(), gr.letterGrade())) {
                                gradeFailingCount++;
                            }
                        }
                    }

                    String summaryJson = buildSummaryJson(
                            kind,
                            dryRun,
                            finalTotalRows,
                            finalMatchedRows,
                            upserted,
                            finalSkippedRows,
                            gradeFailingCount,
                            gradeUnlinkedSections,
                            issues);

                    long runId = insertSyncRun(
                            conn,
                            kind,
                            sourceLabel,
                            dryRun,
                            dryRun ? "previewed" : "completed",
                            finalTotalRows,
                            finalMatchedRows,
                            upserted,
                            finalSkippedRows,
                            summaryJson,
                            actorUserId);

                    conn.commit();
                    return new CommitOutcome(runId, upserted);
                } catch (Throwable t) {
                    rollbackQuietly(conn, t);
                    if (t instanceof SQLException sqle) {
                        throw sqle;
                    }
                    if (t instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new IllegalStateException("Failed to execute MTSS inbound CSV sync.", t);
                } finally {
                    restoreAutoCommitQuietly(conn, prevAuto);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to execute MTSS inbound CSV sync.", e);
        }

        boolean ewsRecalculated = false;
        if (!dryRun && recalculateEws && ewsCalculationService != null && commitOutcome.upserted() > 0) {
            try {
                if (schoolIdOverride != null) {
                    recalculateEwsForDistrict(ds, actorUserId, schoolIdOverride);
                } else if (!affectedSchoolIds.isEmpty()) {
                    for (Long sid : affectedSchoolIds) {
                        recalculateEwsForDistrict(ds, actorUserId, sid);
                    }
                } else {
                    recalculateEwsForDistrict(ds, actorUserId, null);
                }
                ewsRecalculated = true;
            } catch (Exception ex) {
                log.warn("Post-sync EWS recalculation skipped after sync run {}: {}", commitOutcome.runId(), ex.getMessage());
            }
        }

        return new SyncPreviewResult(
                commitOutcome.runId(),
                kind,
                sourceLabel,
                dryRun,
                finalTotalRows,
                finalMatchedRows,
                commitOutcome.upserted(),
                finalSkippedRows,
                issues,
                ewsRecalculated);
    }

    // ---- Database Upsert Helpers ------------------------------------------------------------------------

    private static void upsertRosterStudent(Connection conn, RosterRow row, SchoolYearRef currentYear) throws SQLException {
        Long resolvedId = row.existingStudentId();
        if (resolvedId == null) {
            try (PreparedStatement find = conn.prepareStatement("""
                    SELECT id
                    FROM dbo.students
                    WHERE sis_id COLLATE DATABASE_DEFAULT = ?
                    """)) {
                find.setString(1, row.sisId());
                try (ResultSet rs = find.executeQuery()) {
                    if (rs.next()) {
                        resolvedId = rs.getLong("id");
                    }
                }
            }
        }
        long studentId;
        if (resolvedId != null) {
            studentId = resolvedId;
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.students
                    SET school_id = ?,
                        first_name = ?,
                        last_name = ?,
                        grade_level = COALESCE(?, grade_level),
                        status = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, row.schoolId());
                upd.setString(2, row.firstName());
                upd.setString(3, row.lastName());
                setNullableString(upd, 4, row.gradeLevel());
                upd.setString(5, row.status());
                upd.setLong(6, studentId);
                upd.executeUpdate();
            }
        } else {
            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.students (
                        school_id, sis_id, first_name, last_name, grade_level, status
                    ) VALUES (?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ins.setLong(1, row.schoolId());
                ins.setString(2, row.sisId());
                ins.setString(3, row.firstName());
                ins.setString(4, row.lastName());
                setNullableString(ins, 5, row.gradeLevel());
                ins.setString(6, row.status());
                ins.executeUpdate();
                try (ResultSet keys = ins.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Failed to retrieve inserted student id.");
                    }
                    studentId = keys.getLong(1);
                }
            }
        }

        if (currentYear != null && "active".equals(row.status())) {
            boolean hasOpenPrimary = false;
            try (PreparedStatement chk = conn.prepareStatement("""
                    SELECT TOP (1) id
                    FROM dbo.enrollments
                    WHERE student_id = ?
                      AND school_year_id = ?
                      AND is_primary = 1
                      AND end_date IS NULL
                    """)) {
                chk.setLong(1, studentId);
                chk.setLong(2, currentYear.id());
                try (ResultSet rs = chk.executeQuery()) {
                    hasOpenPrimary = rs.next();
                }
            }
            if (!hasOpenPrimary) {
                LocalDate startDate = currentYear.startsOn() != null
                        ? currentYear.startsOn()
                        : LocalDate.now(ZoneOffset.UTC);
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.enrollments (
                            student_id, school_id, school_year_id, grade_level,
                            start_date, status, is_primary, enrollment_role, fte
                        ) VALUES (?, ?, ?, ?, ?, N'active', 1, N'home', 1.00)
                        """)) {
                    ins.setLong(1, studentId);
                    ins.setLong(2, row.schoolId());
                    ins.setLong(3, currentYear.id());
                    setNullableString(ins, 4, row.gradeLevel());
                    ins.setDate(5, Date.valueOf(startDate));
                    ins.executeUpdate();
                }
            }
        }
    }

    private static void upsertDailyAttendance(Connection conn, AttendanceRow row) throws SQLException {
        Long existingId = null;
        try (PreparedStatement find = conn.prepareStatement("""
                SELECT id
                FROM dbo.daily_attendances
                WHERE student_id = ?
                  AND attendance_date = ?
                """)) {
            find.setLong(1, row.studentId());
            find.setDate(2, Date.valueOf(row.attendanceDate()));
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    existingId = rs.getLong("id");
                }
            }
        }

        if (existingId != null) {
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.daily_attendances
                    SET home_school_id = ?,
                        daily_status = ?,
                        minutes_present = ?,
                        minutes_scheduled = ?,
                        attendance_ratio = ?,
                        computed_at = SYSUTCDATETIME(),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, row.homeSchoolId());
                upd.setString(2, row.mapping().dailyStatus());
                upd.setInt(3, row.mapping().minutesPresent());
                upd.setInt(4, row.mapping().minutesScheduled());
                upd.setBigDecimal(5, row.mapping().ratio());
                upd.setLong(6, existingId);
                upd.executeUpdate();
            }
            return;
        }

        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO dbo.daily_attendances (
                    student_id, home_school_id, attendance_date, daily_status,
                    minutes_present, minutes_scheduled, attendance_ratio, clerk_override
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 0)
                """)) {
            ins.setLong(1, row.studentId());
            ins.setLong(2, row.homeSchoolId());
            ins.setDate(3, Date.valueOf(row.attendanceDate()));
            ins.setString(4, row.mapping().dailyStatus());
            ins.setInt(5, row.mapping().minutesPresent());
            ins.setInt(6, row.mapping().minutesScheduled());
            ins.setBigDecimal(7, row.mapping().ratio());
            ins.executeUpdate();
        }
    }

    private static void upsertStudentAssessment(Connection conn, ScreenerRow row, long actorUserId) throws SQLException {
        Long existingId = null;
        try (PreparedStatement find = conn.prepareStatement("""
                SELECT id
                FROM dbo.student_assessments
                WHERE student_id = ?
                  AND assessment_family COLLATE DATABASE_DEFAULT = ?
                  AND subject_area COLLATE DATABASE_DEFAULT = ?
                  AND administration_window COLLATE DATABASE_DEFAULT = ?
                  AND administered_on = ?
                """)) {
            find.setLong(1, row.studentId());
            find.setString(2, row.assessmentFamily());
            find.setString(3, row.subjectArea());
            find.setString(4, row.administrationWindow());
            find.setDate(5, Date.valueOf(row.administeredOn()));
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    existingId = rs.getLong("id");
                }
            }
        }

        if (existingId != null) {
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.student_assessments
                    SET school_id = ?,
                        school_year_id = ?,
                        grade_tested = ?,
                        scale_score = ?,
                        percentile = ?,
                        proficiency_level = ?,
                        rbg3_flagged = ?,
                        notes = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, row.schoolId());
                setNullableLong(upd, 2, row.schoolYearId());
                upd.setString(3, row.gradeTested());
                setNullableDecimal(upd, 4, row.scaleScore());
                setNullableInt(upd, 5, row.percentile());
                upd.setString(6, row.proficiencyLevel());
                upd.setBoolean(7, row.rbg3Flagged());
                setNullableString(upd, 8, row.notes());
                upd.setLong(9, existingId);
                upd.executeUpdate();
            }
            return;
        }

        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO dbo.student_assessments (
                    student_id, school_id, school_year_id,
                    assessment_family, subject_area, administration_window, administered_on,
                    grade_tested, scale_score, percentile, proficiency_level,
                    rbg3_flagged, notes, created_by_user_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ins.setLong(1, row.studentId());
            ins.setLong(2, row.schoolId());
            setNullableLong(ins, 3, row.schoolYearId());
            ins.setString(4, row.assessmentFamily());
            ins.setString(5, row.subjectArea());
            ins.setString(6, row.administrationWindow());
            ins.setDate(7, Date.valueOf(row.administeredOn()));
            ins.setString(8, row.gradeTested());
            setNullableDecimal(ins, 9, row.scaleScore());
            setNullableInt(ins, 10, row.percentile());
            ins.setString(11, row.proficiencyLevel());
            ins.setBoolean(12, row.rbg3Flagged());
            setNullableString(ins, 13, row.notes());
            ins.setLong(14, actorUserId);
            ins.executeUpdate();
        }
    }

    private static void upsertDisciplineIncident(
            Connection conn, DisciplineRow row, long schoolYearId, long actorUserId) throws SQLException {
        Long incidentId = null;
        try (PreparedStatement find = conn.prepareStatement("""
                SELECT id
                FROM dbo.discipline_incidents
                WHERE incident_number COLLATE DATABASE_DEFAULT = ?
                """)) {
            find.setString(1, row.incidentNumber());
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    incidentId = rs.getLong("id");
                }
            }
        }

        if (incidentId != null) {
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.discipline_incidents
                    SET behavior_code = ?,
                        severity = ?,
                        location_code = ?,
                        summary = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setString(1, row.behaviorCode());
                upd.setString(2, row.severity());
                upd.setString(3, row.locationCode());
                upd.setString(4, row.summary());
                upd.setLong(5, incidentId);
                upd.executeUpdate();
            }
        } else {
            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.discipline_incidents (
                        school_id, school_year_id, incident_number, occurred_on,
                        location_code, behavior_code, severity, status, summary, reported_by_user_id
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, N'closed', ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ins.setLong(1, row.schoolId());
                ins.setLong(2, schoolYearId);
                ins.setString(3, row.incidentNumber());
                ins.setDate(4, Date.valueOf(row.occurredOn()));
                ins.setString(5, row.locationCode());
                ins.setString(6, row.behaviorCode());
                ins.setString(7, row.severity());
                ins.setString(8, row.summary());
                ins.setLong(9, actorUserId);
                ins.executeUpdate();
                try (ResultSet keys = ins.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Failed to retrieve generated incident id.");
                    }
                    incidentId = keys.getLong(1);
                }
            }
        }

        boolean participantExists = false;
        try (PreparedStatement chk = conn.prepareStatement("""
                SELECT id
                FROM dbo.discipline_participants
                WHERE incident_id = ? AND student_id = ?
                """)) {
            chk.setLong(1, incidentId);
            chk.setLong(2, row.studentId());
            try (ResultSet rs = chk.executeQuery()) {
                participantExists = rs.next();
            }
        }
        if (!participantExists) {
            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.discipline_participants (
                        incident_id, student_id, role
                    ) VALUES (?, ?, N'offender')
                    """)) {
                ins.setLong(1, incidentId);
                ins.setLong(2, row.studentId());
                ins.executeUpdate();
            }
        }
    }

    private static GradeCommitStats upsertTermMarksWhenLinked(
            Connection conn, List<GradeRow> rows, SchoolYearRef currentYear, long actorUserId) throws SQLException {
        if (rows.isEmpty()) {
            return new GradeCommitStats(0, 0, 0);
        }
        int failing = 0;
        for (GradeRow r : rows) {
            if (isFailingGrade(r.percentScore(), r.letterGrade())) {
                failing++;
            }
        }
        if (currentYear == null) {
            return new GradeCommitStats(0, failing, rows.size());
        }

        Map<Long, Long> gradingPeriodBySchool = new HashMap<>();
        Map<String, Long> sectionBySchoolCourse = new HashMap<>();
        int upserted = 0;
        int unlinked = 0;

        for (GradeRow row : rows) {
            Long gpId = gradingPeriodBySchool.computeIfAbsent(row.schoolId(), sid -> {
                try {
                    return findGradingPeriodId(conn, currentYear.id(), sid);
                } catch (SQLException e) {
                    return null;
                }
            });
            if (gpId == null) {
                unlinked++;
                continue;
            }
            String secKey = row.schoolId() + "|" + row.courseCode().toLowerCase(Locale.ROOT);
            Long sectionId = sectionBySchoolCourse.computeIfAbsent(secKey, k -> {
                try {
                    return findSectionId(conn, currentYear.id(), row.schoolId(), row.courseCode());
                } catch (SQLException e) {
                    return null;
                }
            });
            if (sectionId == null) {
                unlinked++;
                continue;
            }

            BigDecimal gpaPoints = estimateGpaPoints(row.letterGrade(), row.percentScore());
            Long existingId = null;
            try (PreparedStatement find = conn.prepareStatement("""
                    SELECT id
                    FROM dbo.term_marks
                    WHERE student_id = ?
                      AND section_id = ?
                      AND grading_period_id = ?
                    """)) {
                find.setLong(1, row.studentId());
                find.setLong(2, sectionId);
                find.setLong(3, gpId);
                try (ResultSet rs = find.executeQuery()) {
                    if (rs.next()) {
                        existingId = rs.getLong("id");
                    }
                }
            }

            if (existingId != null) {
                try (PreparedStatement upd = conn.prepareStatement("""
                        UPDATE dbo.term_marks
                        SET percentage = ?,
                            letter_grade = ?,
                            gpa_points = ?,
                            status = N'posted',
                            posted_by_user_id = ?,
                            posted_at = SYSUTCDATETIME(),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    setNullableDecimal(upd, 1, row.percentScore());
                    setNullableString(upd, 2, row.letterGrade());
                    setNullableDecimal(upd, 3, gpaPoints);
                    upd.setLong(4, actorUserId);
                    upd.setLong(5, existingId);
                    upd.executeUpdate();
                }
            } else {
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.term_marks (
                            student_id, section_id, grading_period_id, school_year_id, school_id,
                            percentage, letter_grade, gpa_points, status, posted_by_user_id, posted_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'posted', ?, SYSUTCDATETIME())
                        """)) {
                    ins.setLong(1, row.studentId());
                    ins.setLong(2, sectionId);
                    ins.setLong(3, gpId);
                    ins.setLong(4, currentYear.id());
                    ins.setLong(5, row.schoolId());
                    setNullableDecimal(ins, 6, row.percentScore());
                    setNullableString(ins, 7, row.letterGrade());
                    setNullableDecimal(ins, 8, gpaPoints);
                    ins.setLong(9, actorUserId);
                    ins.executeUpdate();
                }
            }
            upserted++;
        }
        return new GradeCommitStats(upserted, failing, unlinked);
    }

    private static Long findGradingPeriodId(Connection conn, long schoolYearId, long schoolId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.grading_periods
                WHERE school_year_id = ?
                  AND (school_id = ? OR school_id IS NULL)
                ORDER BY CASE WHEN school_id = ? THEN 0 ELSE 1 END,
                         CASE WHEN status = N'open' THEN 0 ELSE 1 END,
                         ends_on DESC, id DESC
                """)) {
            ps.setLong(1, schoolYearId);
            ps.setLong(2, schoolId);
            ps.setLong(3, schoolId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("id") : null;
            }
        }
    }

    private static Long findSectionId(Connection conn, long schoolYearId, long schoolId, String courseCode) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) sec.id
                FROM dbo.sections AS sec
                JOIN dbo.courses AS c ON c.id = sec.course_id
                WHERE sec.school_year_id = ?
                  AND sec.school_id = ?
                  AND sec.active = 1
                  AND c.course_code COLLATE DATABASE_DEFAULT = ?
                ORDER BY sec.id ASC
                """)) {
            ps.setLong(1, schoolYearId);
            ps.setLong(2, schoolId);
            ps.setString(3, courseCode);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("id") : null;
            }
        }
    }

    private static long insertSyncRun(
            Connection conn,
            SyncSourceKind kind,
            String sourceLabel,
            boolean dryRun,
            String status,
            int rowsTotal,
            int rowsMatched,
            int rowsUpserted,
            int rowsSkipped,
            String summaryJson,
            long actorUserId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.mtss_sync_runs (
                    profile_id, source_kind, source_label, dry_run, status,
                    rows_total, rows_matched, rows_upserted, rows_skipped,
                    summary_json, started_by_user_id, started_at, finished_at
                ) VALUES (NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME(), SYSUTCDATETIME())
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, kind.dbValue());
            ps.setString(2, sourceLabel);
            ps.setBoolean(3, dryRun);
            ps.setString(4, status);
            ps.setInt(5, rowsTotal);
            ps.setInt(6, rowsMatched);
            ps.setInt(7, rowsUpserted);
            ps.setInt(8, rowsSkipped);
            ps.setString(9, summaryJson);
            ps.setLong(10, actorUserId);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new IllegalStateException("Failed to retrieve generated sync run id.");
                }
                return keys.getLong(1);
            }
        }
    }

    // ---- Ed-Fi / MiDataHub Readiness Inspection ---------------------------------------------------------

    private static EdFiInboundStatus inspectEdFiInboundStatus(JdbcClient jdbc) {
        try {
            Boolean hasSettings = jdbc.sql(
                            "SELECT CASE WHEN OBJECT_ID(N'dbo.midatahub_settings', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                    .query(Boolean.class)
                    .optional()
                    .orElse(false);
            if (Boolean.TRUE.equals(hasSettings)) {
                var row = jdbc.sql("""
                                SELECT TOP (1) enabled, api_mode, api_base_url, lea_code, last_test_status
                                FROM dbo.midatahub_settings
                                WHERE id = 1
                                """)
                        .query((rs, n) -> new EdFiSettingsRow(
                                rs.getBoolean("enabled"),
                                rs.getString("api_mode"),
                                rs.getString("api_base_url"),
                                rs.getString("lea_code"),
                                rs.getString("last_test_status")))
                        .optional()
                        .orElse(null);
                if (row != null && row.enabled()) {
                    String summary = (row.apiBaseUrl() != null && !row.apiBaseUrl().isBlank())
                            ? row.apiBaseUrl().trim()
                            : ("sandbox".equalsIgnoreCase(row.apiMode()) ? "Sandbox Ed-Fi ODS" : "Ed-Fi ODS/API v7");
                    if (row.leaCode() != null && !row.leaCode().isBlank()) {
                        summary = summary + " · LEA " + row.leaCode().trim();
                    }
                    return new EdFiInboundStatus(true, "Connected", summary);
                }
                if (row != null && row.apiBaseUrl() != null && !row.apiBaseUrl().isBlank()) {
                    return new EdFiInboundStatus(false, "Saved (disabled)", row.apiBaseUrl().trim());
                }
            }
        } catch (Exception ex) {
            log.debug("Could not read dbo.midatahub_settings: {}", ex.getMessage());
        }

        try {
            Boolean hasConnections = jdbc.sql(
                            "SELECT CASE WHEN OBJECT_ID(N'dbo.midatahub_connections', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                    .query(Boolean.class)
                    .optional()
                    .orElse(false);
            if (Boolean.TRUE.equals(hasConnections)) {
                Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.midatahub_connections")
                        .query(Integer.class)
                        .optional()
                        .orElse(0);
                if (count != null && count > 0) {
                    return new EdFiInboundStatus(true, "Connected", count + " MiDataHub connection(s) configured");
                }
            }
        } catch (Exception ex) {
            log.debug("Could not read dbo.midatahub_connections: {}", ex.getMessage());
        }

        return new EdFiInboundStatus(
                false,
                "Not configured",
                "Configure Ed-Fi OAuth credentials under MiDataHub Integrations.");
    }

    // ---- Reference Data Lookups -------------------------------------------------------------------------

    private static SchoolYearRef loadCurrentSchoolYear(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT TOP (1) id, starts_on, ends_on
                        FROM dbo.school_years
                        ORDER BY is_current DESC, ends_on DESC, id DESC
                        """)
                .query((rs, n) -> new SchoolYearRef(
                        rs.getLong("id"),
                        readLocalDate(rs, "starts_on"),
                        readLocalDate(rs, "ends_on")))
                .optional()
                .orElse(null);
    }

    private static SchoolDirectoryLookup loadSchools(JdbcClient jdbc) {
        List<SchoolRow> list = jdbc.sql("""
                        SELECT id, name, state_school_code, edlink_id
                        FROM dbo.schools
                        WHERE active = 1
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> new SchoolRow(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("state_school_code"),
                        rs.getString("edlink_id")))
                .list();
        return new SchoolDirectoryLookup(list);
    }

    private static StudentLookup loadStudents(JdbcClient jdbc) {
        List<StudentRef> list = jdbc.sql("""
                        SELECT id, sis_id, state_student_id, uic, edlink_id, school_id, grade_level
                        FROM dbo.students
                        """)
                .query((rs, n) -> new StudentRef(
                        rs.getLong("id"),
                        rs.getString("sis_id"),
                        rs.getString("state_student_id"),
                        rs.getString("uic"),
                        rs.getString("edlink_id"),
                        rs.getLong("school_id"),
                        rs.getString("grade_level")))
                .list();
        return new StudentLookup(list);
    }

    // ---- RFC-4180 CSV Parsing & Field Normalizers -------------------------------------------------------

    static String readBoundedUtf8(InputStream in) {
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = stream.read(buf)) >= 0) {
                total += n;
                if (total > MAX_CSV_BYTES) {
                    throw new IllegalArgumentException("CSV file exceeds the 10 MB upload limit.");
                }
                out.write(buf, 0, n);
            }
            String text = out.toString(StandardCharsets.UTF_8);
            if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
                text = text.substring(1);
            }
            return text;
        } catch (IOException e) {
            throw new IllegalArgumentException("Could not read the uploaded CSV file.", e);
        }
    }

    static List<List<String>> parseRfc4180Csv(String content) {
        List<List<String>> rows = new ArrayList<>();
        if (content == null || content.isEmpty()) {
            return rows;
        }
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        int len = content.length();

        for (int i = 0; i < len; i++) {
            char c = content.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < len && content.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(c);
                }
            } else {
                if (c == '"' && field.isEmpty()) {
                    inQuotes = true;
                } else if (c == ',') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                } else if (c == '\r') {
                    if (i + 1 < len && content.charAt(i + 1) == '\n') {
                        i++;
                    }
                    currentRow.add(field.toString());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else if (c == '\n') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else {
                    field.append(c);
                }
            }
        }
        if (!field.isEmpty() || !currentRow.isEmpty()) {
            currentRow.add(field.toString());
            rows.add(currentRow);
        }
        return rows;
    }

    private static Map<String, Integer> buildNormalizedHeaderIndex(List<String> headers) {
        Map<String, Integer> map = new LinkedHashMap<>();
        for (int i = 0; i < headers.size(); i++) {
            String raw = headers.get(i);
            if (raw == null) {
                continue;
            }
            if (i == 0 && !raw.isEmpty() && raw.charAt(0) == '\uFEFF') {
                raw = raw.substring(1);
            }
            String norm = raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_")
                    .replaceAll("^_+|_+$", "");
            if (!norm.isEmpty()) {
                map.putIfAbsent(norm, i);
                String compact = norm.replace("_", "");
                if (!compact.isEmpty()) {
                    map.putIfAbsent(compact, i);
                }
            }
        }
        return map;
    }

    private static boolean isBlankRow(List<String> row) {
        for (String cell : row) {
            if (cell != null && !cell.isBlank()) {
                return false;
            }
        }
        return true;
    }

    private static String firstPresent(List<String> row, Map<String, Integer> headerIndex, String... candidates) {
        for (String key : candidates) {
            Integer idx = headerIndex.get(key);
            if (idx != null && idx >= 0 && idx < row.size()) {
                String val = row.get(idx);
                if (val != null && !val.isBlank()) {
                    return val.trim();
                }
            }
        }
        return null;
    }

    private static String extractStudentIdentifier(List<String> row, Map<String, Integer> headerIndex) {
        return firstPresent(row, headerIndex,
                "sis_id", "sisid", "student_number", "studentnumber",
                "sourcedid", "sourced_id", "student_id", "studentid",
                "local_id", "localid", "state_student_id", "uic");
    }

    private static LocalDate parseFlexibleDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        int spaceIdx = trimmed.indexOf(' ');
        if (spaceIdx > 0) {
            trimmed = trimmed.substring(0, spaceIdx);
        }
        int tIdx = trimmed.indexOf('T');
        if (tIdx > 0) {
            trimmed = trimmed.substring(0, tIdx);
        }
        for (DateTimeFormatter fmt : DATE_FORMATTERS) {
            try {
                return LocalDate.parse(trimmed, fmt);
            } catch (DateTimeParseException ignored) {
                // Try next format.
            }
        }
        return null;
    }

    private static BigDecimal parseOptionalDecimal(String raw, BigDecimal min, BigDecimal max) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String clean = raw.trim().replace("%", "").replace(",", "");
        try {
            BigDecimal val = new BigDecimal(clean);
            if (val.compareTo(min) < 0 || val.compareTo(max) > 0) {
                throw new IllegalArgumentException("Out of range: " + raw);
            }
            return val.setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid number: " + raw, e);
        }
    }

    private static Integer parseOptionalPercentile(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String clean = raw.trim().replace("%", "");
        try {
            BigDecimal val = new BigDecimal(clean).setScale(0, RoundingMode.HALF_UP);
            int pct = val.intValueExact();
            if (pct < 1 || pct > 99) {
                throw new IllegalArgumentException("Percentile out of range (1-99): " + raw);
            }
            return pct;
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException("Invalid percentile: " + raw, e);
        }
    }

    private static DailyAttendanceMapping mapDailyAttendanceStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s-]+", "_");
        return switch (norm) {
            case "p", "present", "in", "sr", "school_related", "iss" ->
                    new DailyAttendanceMapping("present", 360, 360, FULL_DAY_RATIO);
            case "hd", "half", "half_day", "half_day_present" ->
                    new DailyAttendanceMapping("half_day_present", 180, 360, HALF_DAY_RATIO);
            case "e", "ea", "excused", "absent_excused", "excused_absence" ->
                    new DailyAttendanceMapping("absent_excused", 0, 360, ZERO_RATIO);
            case "a", "u", "ua", "absent", "unexcused", "absent_unexcused", "unexcused_absence", "oss" ->
                    new DailyAttendanceMapping("absent_unexcused", 0, 360, ZERO_RATIO);
            case "t", "te", "tardy", "tardy_excused", "late" ->
                    new DailyAttendanceMapping("tardy", 345, 360, TARDY_RATIO);
            case "ns", "not_in_session", "holiday", "no_school" ->
                    new DailyAttendanceMapping("not_in_session", 0, 0, ZERO_RATIO);
            default -> null;
        };
    }

    private static String resolveAssessmentFamily(SyncSourceKind kind, String assessmentName) {
        return switch (kind) {
            case SCREENER_NWEA -> "nwea_map";
            case SCREENER_IREADY -> "i_ready";
            case SCREENER_ACADIENCE -> "dibels";
            case SCREENER_FASTBRIDGE -> "local_benchmark";
            case SCREENER_WAREHOUSE_CSV -> {
                if (assessmentName == null || assessmentName.isBlank()) {
                    yield "local_benchmark";
                }
                String lower = assessmentName.toLowerCase(Locale.ROOT);
                if (lower.contains("m-step") || lower.contains("mstep")) {
                    yield "m_step";
                }
                if (lower.contains("nwea") || lower.contains("map")) {
                    yield "nwea_map";
                }
                if (lower.contains("i-ready") || lower.contains("iready")) {
                    yield "i_ready";
                }
                if (lower.contains("dibels") || lower.contains("acadience")) {
                    yield "dibels";
                }
                if (lower.contains("wida")) {
                    yield "wida_access";
                }
                if (lower.contains("psat") || lower.contains("sat")) {
                    yield "psat_sat";
                }
                if (lower.contains("mi-access") || lower.contains("miaccess")) {
                    yield "mi_access";
                }
                yield "local_benchmark";
            }
            default -> "local_benchmark";
        };
    }

    private static String resolveAdminWindow(String rawWindow, LocalDate testDate) {
        if (rawWindow != null && !rawWindow.isBlank()) {
            String lower = rawWindow.trim().toLowerCase(Locale.ROOT);
            if (lower.contains("fall") || lower.contains("boy") || lower.equals("f")) {
                return "fall";
            }
            if (lower.contains("winter") || lower.contains("moy") || lower.equals("w")) {
                return "winter";
            }
            if (lower.contains("spring") || lower.contains("eoy") || lower.equals("s")) {
                return "spring";
            }
            if (lower.contains("sum")) {
                return "summative";
            }
        }
        int month = testDate.getMonthValue();
        if (month >= 8 && month <= 11) {
            return "fall";
        }
        if (month == 12 || month <= 2) {
            return "winter";
        }
        return "spring";
    }

    private static String normalizeProficiency(String rawBand, Integer percentile) {
        if (rawBand != null && !rawBand.isBlank()) {
            String lower = rawBand.trim().toLowerCase(Locale.ROOT);
            if (lower.contains("well below")
                    || lower.contains("two or more")
                    || lower.contains("2 or more")
                    || lower.contains("high risk")
                    || lower.contains("not proficient")
                    || lower.contains("not_proficient")
                    || lower.contains("urgent")
                    || lower.contains("intensive")
                    || lower.contains("below basic")
                    || lower.contains("tier 3")
                    || lower.equals("1")
                    || lower.equals("red")) {
                return "not_proficient";
            }
            if (lower.contains("partially")
                    || lower.contains("approaching")
                    || lower.contains("some risk")
                    || lower.contains("below benchmark")
                    || lower.contains("one grade")
                    || lower.contains("1 grade")
                    || lower.contains("developing")
                    || lower.contains("strategic")
                    || lower.contains("tier 2")
                    || lower.equals("2")
                    || lower.equals("yellow")) {
                return "partially_proficient";
            }
            if (lower.contains("advanced")
                    || lower.contains("exceed")
                    || lower.contains("above benchmark")
                    || lower.contains("above grade")
                    || lower.contains("high achievement")
                    || lower.equals("4")) {
                return "advanced";
            }
            if (lower.contains("proficient")
                    || lower.contains("at benchmark")
                    || lower.contains("on grade")
                    || lower.contains("low risk")
                    || lower.contains("core")
                    || lower.contains("meets")
                    || lower.contains("tier 1")
                    || lower.equals("3")
                    || lower.equals("green")) {
                return "proficient";
            }
        }
        if (percentile != null) {
            if (percentile >= 75) {
                return "advanced";
            }
            if (percentile >= 40) {
                return "proficient";
            }
            if (percentile >= 25) {
                return "partially_proficient";
            }
            return "not_proficient";
        }
        return "partially_proficient";
    }

    private static boolean isRbg3Flagged(
            String gradeTested, String subjectArea, String proficiencyLevel, Integer percentile) {
        if (gradeTested == null || subjectArea == null) {
            return false;
        }
        if (!RBG3_GRADES.contains(gradeTested.trim().toUpperCase(Locale.ROOT))) {
            return false;
        }
        String normSub = subjectArea.trim().toLowerCase(Locale.ROOT);
        boolean isReading = normSub.contains("read")
                || normSub.equals("ela")
                || normSub.startsWith("ela ")
                || normSub.contains("literacy")
                || normSub.contains("phonics")
                || normSub.contains("dibels")
                || normSub.contains("orf")
                || normSub.contains("dyslexia");
        if (!isReading) {
            return false;
        }
        return "not_proficient".equals(proficiencyLevel) || (percentile != null && percentile <= 25);
    }

    private static String resolveGradeTested(String csvGrade, String studentGrade) {
        String normalized = normalizeGradeLevel(csvGrade);
        if (normalized != null) {
            return normalized;
        }
        String fallback = normalizeGradeLevel(studentGrade);
        return fallback != null ? fallback : "UNK";
    }

    private static String normalizeGradeLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String first = raw.split(",")[0].trim().toUpperCase(Locale.ROOT);
        if (first.isEmpty()) {
            return null;
        }
        if ("K".equals(first) || "0K".equals(first)) {
            return "KG";
        }
        if (first.length() == 1 && Character.isDigit(first.charAt(0))) {
            return "0" + first;
        }
        return truncate(first, 10);
    }

    private static String normalizeRosterStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return "active";
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if ("tobedeleted".equals(lower) || "inactive".equals(lower) || "withdrawn".equals(lower)) {
            return "inactive";
        }
        return "active";
    }

    private static String mapBehaviorCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "other";
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s-]+", "_");
        return switch (lower) {
            case "physical_aggression", "aggression", "assault" -> "physical_aggression";
            case "fighting", "fight" -> "fighting";
            case "bullying_harassment", "bullying", "harassment" -> "bullying_harassment";
            case "disruption", "classroom_disruption", "disruptive" -> "disruption";
            case "insubordination", "defiance", "disrespect" -> "insubordination";
            case "truancy_skipping", "truancy", "skipping", "tardy" -> "truancy_skipping";
            case "vandalism", "property_damage" -> "vandalism";
            case "theft", "stealing" -> "theft";
            case "substance_alcohol", "alcohol" -> "substance_alcohol";
            case "substance_tobacco_vape", "tobacco", "vape", "vaping" -> "substance_tobacco_vape";
            case "substance_drugs", "drugs", "substance" -> "substance_drugs";
            case "weapon_non_firearm", "weapon" -> "weapon_non_firearm";
            case "weapon_firearm", "firearm" -> "weapon_firearm";
            case "technology_misuse", "technology", "tech" -> "technology_misuse";
            default -> "other";
        };
    }

    private static String mapSeverity(String raw) {
        if (raw == null || raw.isBlank()) {
            return "minor";
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s-]+", "_");
        if (lower.contains("safety") || lower.contains("critical") || lower.contains("severe")) {
            return "safety_critical";
        }
        if (lower.contains("major") || lower.contains("high") || lower.contains("referral")) {
            return "major";
        }
        return "minor";
    }

    private static String mapLocationCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "other";
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s-]+", "_");
        return switch (lower) {
            case "classroom", "hallway", "cafeteria", "bus", "playground", "gym", "off_campus", "online", "other" -> lower;
            default -> "other";
        };
    }

    private static String buildIncidentNumber(
            String rawNumber, long studentId, LocalDate occurredOn, String behavior, String severity, int rowNum) {
        if (rawNumber != null && !rawNumber.isBlank()) {
            return truncate(rawNumber.trim(), 32);
        }
        String seed = studentId + "|" + occurredOn + "|" + behavior + "|" + severity + "|" + rowNum;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
            String hex = HexFormat.of().formatHex(digest).substring(0, 14).toUpperCase(Locale.ROOT);
            return "SYNC-" + hex;
        } catch (NoSuchAlgorithmException e) {
            return truncate("SYNC-" + studentId + "-" + occurredOn + "-" + rowNum, 32);
        }
    }

    private static boolean isFailingGrade(BigDecimal percent, String letter) {
        if (percent != null && percent.compareTo(new BigDecimal("60.000")) < 0) {
            return true;
        }
        if (letter != null && !letter.isBlank()) {
            String upper = letter.trim().toUpperCase(Locale.ROOT);
            return "F".equals(upper) || "E".equals(upper) || "NC".equals(upper) || "U".equals(upper);
        }
        return false;
    }

    private static BigDecimal estimateGpaPoints(String letter, BigDecimal percent) {
        if (letter != null && !letter.isBlank()) {
            String upper = letter.trim().toUpperCase(Locale.ROOT);
            if (upper.startsWith("A")) {
                return new BigDecimal("4.000");
            }
            if (upper.startsWith("B")) {
                return new BigDecimal("3.000");
            }
            if (upper.startsWith("C")) {
                return new BigDecimal("2.000");
            }
            if (upper.startsWith("D")) {
                return new BigDecimal("1.000");
            }
            if ("F".equals(upper) || "E".equals(upper) || "NC".equals(upper)) {
                return new BigDecimal("0.000");
            }
        }
        if (percent != null) {
            if (percent.compareTo(new BigDecimal("90")) >= 0) {
                return new BigDecimal("4.000");
            }
            if (percent.compareTo(new BigDecimal("80")) >= 0) {
                return new BigDecimal("3.000");
            }
            if (percent.compareTo(new BigDecimal("70")) >= 0) {
                return new BigDecimal("2.000");
            }
            if (percent.compareTo(new BigDecimal("60")) >= 0) {
                return new BigDecimal("1.000");
            }
            return new BigDecimal("0.000");
        }
        return null;
    }

    private static String buildScreenerNotes(
            SyncSourceKind kind, String assessmentName, String rawBand, String rawNotes) {
        StringBuilder sb = new StringBuilder();
        sb.append("Synced via ").append(kind.label());
        if (assessmentName != null && !assessmentName.isBlank()) {
            sb.append(" · ").append(assessmentName);
        }
        if (rawBand != null && !rawBand.isBlank()) {
            sb.append(" · Band: ").append(rawBand);
        }
        if (rawNotes != null && !rawNotes.isBlank()) {
            sb.append(" · ").append(rawNotes);
        }
        return truncate(sb.toString(), 500);
    }

    private static String buildSummaryJson(
            SyncSourceKind kind,
            boolean dryRun,
            int totalRows,
            int matchedRows,
            int upsertedRows,
            int skippedRows,
            int failingGrades,
            int unlinkedGradeSections,
            List<SyncRowIssue> issues) {
        ObjectNode root = JSON.createObjectNode();
        root.put("sourceKind", kind.dbValue());
        root.put("dryRun", dryRun);
        root.put("rowsTotal", totalRows);
        root.put("rowsMatched", matchedRows);
        root.put("rowsUpserted", upsertedRows);
        root.put("rowsSkipped", skippedRows);
        if (kind == SyncSourceKind.SIS_GRADES_CSV) {
            root.put("failingGradesDetected", failingGrades);
            root.put("unlinkedCourseRows", unlinkedGradeSections);
        }
        ArrayNode arr = root.putArray("issues");
        for (SyncRowIssue issue : issues) {
            ObjectNode n = arr.addObject();
            n.put("row", issue.rowNumber());
            n.put("identifier", issue.identifier() == null ? "" : issue.identifier());
            n.put("message", issue.message());
        }
        return JSON.writeValueAsString(root);
    }

    private static String normalizeMappingJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return "{}";
        }
        String trimmed = raw.trim();
        try {
            JSON.readTree(trimmed);
            return trimmed;
        } catch (Exception e) {
            throw new IllegalArgumentException("Column mapping must be valid JSON (e.g. {\"sis_id\":\"StudentNumber\"}).");
        }
    }

    private static String sanitizeSourceLabel(String filename, String fallback) {
        if (filename == null || filename.isBlank()) {
            return truncate(fallback, MAX_SOURCE_LABEL_LEN);
        }
        String cleaned = filename.replace('\\', '/');
        int slash = cleaned.lastIndexOf('/');
        if (slash >= 0) {
            cleaned = cleaned.substring(slash + 1);
        }
        cleaned = cleaned.trim();
        return cleaned.isEmpty() ? truncate(fallback, MAX_SOURCE_LABEL_LEN) : truncate(cleaned, MAX_SOURCE_LABEL_LEN);
    }

    private static void addIssue(List<SyncRowIssue> issues, int rowNumber, String identifier, String message) {
        if (issues.size() < MAX_RECORDED_ISSUES) {
            issues.add(new SyncRowIssue(rowNumber, identifier == null ? "" : identifier, message));
        }
    }

    private static String trimToNull(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return truncate(trimmed, maxLen);
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private static Instant readInstant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }

    private static LocalDate readLocalDate(ResultSet rs, String column) throws SQLException {
        Date d = rs.getDate(column);
        return d == null ? null : d.toLocalDate();
    }

    private static Long readNullableLong(ResultSet rs, String column) throws SQLException {
        long val = rs.getLong(column);
        return rs.wasNull() ? null : val;
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    private static void setNullableInt(PreparedStatement ps, int index, Integer value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.INTEGER);
        } else {
            ps.setInt(index, value);
        }
    }

    private static void setNullableDecimal(PreparedStatement ps, int index, BigDecimal value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.DECIMAL);
        } else {
            ps.setBigDecimal(index, value);
        }
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static void rollbackQuietly(Connection conn, Throwable failure) {
        try {
            conn.rollback();
        } catch (SQLException rollbackEx) {
            failure.addSuppressed(rollbackEx);
        }
    }

    private static void restoreAutoCommitQuietly(Connection conn, boolean prevAuto) {
        try {
            conn.setAutoCommit(prevAuto);
        } catch (SQLException ignored) {
            // Connection release will handle pool state.
        }
    }

    // ---- Internal Value Records -------------------------------------------------------------------------

    private record SchoolYearRef(long id, LocalDate startsOn, LocalDate endsOn) {}

    private record SchoolRow(long id, String name, String stateCode, String edlinkId) {}

    private static final class SchoolDirectoryLookup {
        private final List<SchoolRow> schools;
        private final Map<Long, SchoolRow> byId = new HashMap<>();
        private final Map<String, Long> byCode = new HashMap<>();
        private final Map<String, Long> byName = new HashMap<>();

        SchoolDirectoryLookup(List<SchoolRow> schools) {
            this.schools = schools;
            for (SchoolRow s : schools) {
                byId.put(s.id(), s);
                if (s.stateCode() != null && !s.stateCode().isBlank()) {
                    byCode.put(s.stateCode().trim().toLowerCase(Locale.ROOT), s.id());
                }
                if (s.edlinkId() != null && !s.edlinkId().isBlank()) {
                    byCode.put(s.edlinkId().trim().toLowerCase(Locale.ROOT), s.id());
                }
                if (s.name() != null && !s.name().isBlank()) {
                    byName.put(s.name().trim().toLowerCase(Locale.ROOT), s.id());
                }
            }
        }

        boolean containsId(long id) {
            return byId.containsKey(id);
        }

        Long resolve(String rawSchool, Long schoolIdOverride) {
            if (schoolIdOverride != null && byId.containsKey(schoolIdOverride)) {
                return schoolIdOverride;
            }
            if (rawSchool != null && !rawSchool.isBlank()) {
                String first = rawSchool.split(",")[0].trim();
                try {
                    long parsedId = Long.parseLong(first);
                    if (byId.containsKey(parsedId)) {
                        return parsedId;
                    }
                } catch (NumberFormatException ignored) {
                    // Not numeric; look up by code or name.
                }
                String lower = first.toLowerCase(Locale.ROOT);
                Long matched = byCode.get(lower);
                if (matched != null) {
                    return matched;
                }
                matched = byName.get(lower);
                if (matched != null) {
                    return matched;
                }
            }
            return schools.isEmpty() ? null : schools.get(0).id();
        }
    }

    private record StudentRef(
            long id,
            String sisId,
            String stateStudentId,
            String uic,
            String edlinkId,
            long schoolId,
            String gradeLevel) {}

    private static final class StudentLookup {
        private final Map<String, StudentRef> byKey = new HashMap<>();

        StudentLookup(List<StudentRef> students) {
            for (StudentRef s : students) {
                putKey(s.sisId(), s);
                putKey(s.stateStudentId(), s);
                putKey(s.uic(), s);
                putKey(s.edlinkId(), s);
            }
        }

        private void putKey(String key, StudentRef ref) {
            if (key != null && !key.isBlank()) {
                byKey.putIfAbsent(key.trim().toLowerCase(Locale.ROOT), ref);
            }
        }

        StudentRef find(String identifier) {
            if (identifier == null || identifier.isBlank()) {
                return null;
            }
            return byKey.get(identifier.trim().toLowerCase(Locale.ROOT));
        }
    }

    private record EdFiSettingsRow(
            boolean enabled, String apiMode, String apiBaseUrl, String leaCode, String lastTestStatus) {}

    private record DailyAttendanceMapping(
            String dailyStatus, int minutesPresent, int minutesScheduled, BigDecimal ratio) {}

    private record RosterRow(
            Long existingStudentId,
            String sisId,
            String firstName,
            String lastName,
            String gradeLevel,
            long schoolId,
            String status) {}

    private record AttendanceRow(
            long studentId, long homeSchoolId, LocalDate attendanceDate, DailyAttendanceMapping mapping) {}

    private record ScreenerRow(
            long studentId,
            long schoolId,
            Long schoolYearId,
            String assessmentFamily,
            String subjectArea,
            String administrationWindow,
            LocalDate administeredOn,
            String gradeTested,
            BigDecimal scaleScore,
            Integer percentile,
            String proficiencyLevel,
            boolean rbg3Flagged,
            String notes) {}

    private record DisciplineRow(
            long studentId,
            long schoolId,
            String incidentNumber,
            LocalDate occurredOn,
            String locationCode,
            String behaviorCode,
            String severity,
            String summary) {}

    private record GradeRow(
            long studentId,
            long schoolId,
            String courseCode,
            BigDecimal percentScore,
            String letterGrade) {}

    private record GradeCommitStats(int upserted, int failingRows, int unlinkedRows) {}

    private record CommitOutcome(long runId, int upserted) {}
}
