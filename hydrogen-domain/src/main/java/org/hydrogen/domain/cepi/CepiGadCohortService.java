package org.hydrogen.domain.cepi;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.cepi.mi.CepiGradeCodes;
import org.hydrogen.cepi.mi.gad.GadCohortRecord;
import org.hydrogen.cepi.mi.gad.GadExitStatusCodes;
import org.hydrogen.cepi.mi.gad.GadSubmission;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.cepi.CepiCompletenessModels.GadCohortRowView;
import org.springframework.stereotype.Service;

/**
 * Domain service for Michigan CEPI Graduation &amp; Dropout (GAD) 4/5/6-year cohort derivation,
 * transfer/exemption documentation verification, and {@link GadSubmission} assembly ({@code V083}).
 *
 * <p>Privacy invariant: reads only structured enrollment, grade, exit status, and cohort verification
 * fields. Household income, confidential narratives, and Tier-3 ciphertext are never accessed.
 */
@Service
public class CepiGadCohortService {

    private static final Set<String> HIGH_SCHOOL_GRADE_CODES = Set.of("09", "10", "11", "12", "14");

    public CepiGadCohortService() {}

    /**
     * Lists persisted GAD cohort rows for a school year, optionally filtered to a single graduation cohort year.
     */
    public List<GadCohortRowView> listCohorts(DataSource ds, long schoolYearId, Integer cohortYearFilter) {
        Objects.requireNonNull(ds, "ds");
        if (schoolYearId <= 0) {
            throw new IllegalArgumentException("schoolYearId must be positive.");
        }

        StringBuilder sql = new StringBuilder("""
                SELECT
                    g.id,
                    g.school_year_id,
                    g.student_id,
                    s.first_name,
                    s.last_name,
                    s.sis_id,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS resolved_uic,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(eem.entity_code)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(sch.state_school_code)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS building_code,
                    sch.name AS school_name,
                    COALESCE(enr.grade_level COLLATE DATABASE_DEFAULT, s.grade_level COLLATE DATABASE_DEFAULT) AS grade_level,
                    g.cohort_year,
                    g.first_ninth_grade_date,
                    g.cepi_exit_status_code,
                    g.cohort_outcome,
                    g.transfer_evidence_ref,
                    g.verified,
                    vu.display_name AS verified_by_name,
                    g.verified_at,
                    g.notes,
                    g.updated_at
                FROM dbo.cepi_gad_cohorts AS g
                JOIN dbo.students AS s ON s.id = g.student_id
                OUTER APPLY (
                    SELECT TOP (1) e.school_id, e.grade_level
                    FROM dbo.enrollments AS e
                    WHERE e.student_id = s.id
                      AND e.school_year_id = g.school_year_id
                    ORDER BY e.is_primary DESC, e.start_date DESC, e.id DESC
                ) AS enr
                JOIN dbo.schools AS sch ON sch.id = COALESCE(enr.school_id, s.school_id)
                OUTER APPLY (
                    SELECT TOP (1) ee.entity_code
                    FROM dbo.cepi_eem_entities AS ee
                    WHERE ee.school_id = sch.id AND ee.active = 1
                    ORDER BY ee.id ASC
                ) AS eem
                LEFT JOIN dbo.users AS vu ON vu.id = g.verified_by_user_id
                WHERE g.school_year_id = ?
                  AND s.merged_into_student_id IS NULL
                """);
        if (cohortYearFilter != null) {
            sql.append(" AND g.cohort_year = ? ");
        }
        sql.append(" ORDER BY g.cohort_year ASC, s.last_name ASC, s.first_name ASC, g.id ASC ");

        List<GadCohortRowView> rows = new ArrayList<>();
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setLong(1, schoolYearId);
            if (cohortYearFilter != null) {
                ps.setInt(2, cohortYearFilter);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(mapCohortRow(rs));
                }
            }
            return rows;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list CEPI GAD cohorts.", e);
        }
    }

    /**
     * Derives and synchronizes 4/5/6-year GAD cohort rows from high-school enrollments for {@code schoolYearId}.
     * Existing rows that have already been verified by an auditor preserve their verified outcome, exit code,
     * and documentation reference.
     */
    public int syncCohortsFromEnrollments(DataSource ds, long actorUserId, long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            throw new IllegalArgumentException("actorUserId must be positive.");
        }
        if (schoolYearId <= 0) {
            throw new IllegalArgumentException("schoolYearId must be positive.");
        }

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                SchoolYearBounds year = loadSchoolYearBounds(conn, schoolYearId);
                if (year == null) {
                    throw new IllegalArgumentException("School year not found: " + schoolYearId);
                }
                int schoolYearEndYear = year.endsOn() != null
                        ? year.endsOn().getYear()
                        : LocalDate.now(ZoneOffset.UTC).getYear();

                Map<Long, LocalDate> firstNinthByStudent = loadFirstNinthGradeDates(conn);
                Map<Long, ExistingCohort> existingByStudent = loadExistingCohorts(conn, schoolYearId);

                String enrollmentSql = """
                        SELECT
                            s.id AS student_id,
                            COALESCE(e.grade_level COLLATE DATABASE_DEFAULT, s.grade_level COLLATE DATABASE_DEFAULT) AS grade_level,
                            e.start_date,
                            e.end_date,
                            e.exit_code
                        FROM dbo.students AS s
                        LEFT JOIN dbo.enrollments AS e
                          ON e.student_id = s.id
                         AND e.school_year_id = ?
                        WHERE s.merged_into_student_id IS NULL
                          AND (e.id IS NOT NULL OR s.status COLLATE DATABASE_DEFAULT = N'active')
                        ORDER BY s.id ASC, e.is_primary DESC, e.start_date DESC, e.id DESC
                        """;

                Map<Long, CandidateEnrollment> candidates = new LinkedHashMap<>();
                try (PreparedStatement ps = conn.prepareStatement(enrollmentSql)) {
                    ps.setLong(1, schoolYearId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            long studentId = rs.getLong("student_id");
                            if (candidates.containsKey(studentId)) {
                                continue;
                            }
                            String normalizedGrade = CepiGradeCodes.normalize(rs.getString("grade_level"));
                            LocalDate firstNinth = firstNinthByStudent.get(studentId);
                            boolean isHighSchool = (normalizedGrade != null
                                    && HIGH_SCHOOL_GRADE_CODES.contains(normalizedGrade))
                                    || firstNinth != null;
                            if (!isHighSchool) {
                                continue;
                            }
                            LocalDate startDate = toLocalDate(rs.getDate("start_date"));
                            LocalDate endDate = toLocalDate(rs.getDate("end_date"));
                            String exitCode = trimToNull(rs.getString("exit_code"));
                            if (firstNinth == null && "09".equals(normalizedGrade)) {
                                firstNinth = startDate != null ? startDate : year.startsOn();
                            }
                            candidates.put(studentId, new CandidateEnrollment(
                                    studentId, normalizedGrade, firstNinth, endDate, exitCode));
                        }
                    }
                }

                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    int synced = 0;
                    for (CandidateEnrollment cand : candidates.values()) {
                        int cohortYear = deriveCohortYear(cand.firstNinthGradeDate(), cand.gradeCode(), schoolYearEndYear);
                        String exitCode = truncate(cand.exitCode(), 8);
                        String derivedOutcome = deriveOutcomeFromExitCode(exitCode);

                        ExistingCohort existing = existingByStudent.get(cand.studentId());
                        if (existing == null) {
                            try (PreparedStatement ins = conn.prepareStatement("""
                                    INSERT INTO dbo.cepi_gad_cohorts
                                        (school_year_id, student_id, cohort_year, first_ninth_grade_date,
                                         cepi_exit_status_code, cohort_outcome, verified, updated_at)
                                    VALUES (?, ?, ?, ?, ?, ?, 0, SYSUTCDATETIME())
                                    """)) {
                                ins.setLong(1, schoolYearId);
                                ins.setLong(2, cand.studentId());
                                ins.setShort(3, (short) cohortYear);
                                setNullableDate(ins, 4, cand.firstNinthGradeDate());
                                setNullableString(ins, 5, exitCode);
                                ins.setString(6, derivedOutcome);
                                ins.executeUpdate();
                                synced++;
                            }
                        } else if (!existing.verified()) {
                            LocalDate effectiveFirstNinth = cand.firstNinthGradeDate() != null
                                    ? cand.firstNinthGradeDate()
                                    : existing.firstNinthGradeDate();
                            try (PreparedStatement upd = conn.prepareStatement("""
                                    UPDATE dbo.cepi_gad_cohorts
                                    SET cohort_year = ?,
                                        first_ninth_grade_date = ?,
                                        cepi_exit_status_code = ?,
                                        cohort_outcome = ?,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)) {
                                upd.setShort(1, (short) cohortYear);
                                setNullableDate(upd, 2, effectiveFirstNinth);
                                setNullableString(upd, 3, exitCode);
                                upd.setString(4, derivedOutcome);
                                upd.setLong(5, existing.id());
                                upd.executeUpdate();
                                synced++;
                            }
                        } else if (existing.firstNinthGradeDate() == null && cand.firstNinthGradeDate() != null) {
                            try (PreparedStatement upd = conn.prepareStatement("""
                                    UPDATE dbo.cepi_gad_cohorts
                                    SET first_ninth_grade_date = ?,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)) {
                                setNullableDate(upd, 1, cand.firstNinthGradeDate());
                                upd.setLong(2, existing.id());
                                upd.executeUpdate();
                            }
                        }
                    }
                    conn.commit();
                    return synced;
                } catch (Throwable t) {
                    try {
                        conn.rollback();
                    } catch (SQLException rollbackEx) {
                        t.addSuppressed(rollbackEx);
                    }
                    throw t;
                } finally {
                    conn.setAutoCommit(prevAuto);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to synchronize CEPI GAD cohorts from enrollments.", e);
        }
    }

    /**
     * Updates a GAD cohort row's exit status code, outcome, transfer/exemption evidence reference, and
     * auditor verification flag. Enforces Michigan CEPI documentation requirements whenever marking a
     * {@code transfer_verified} or {@code exempt} cohort outcome as verified.
     */
    public GadCohortRowView updateCohortOutcome(
            DataSource ds,
            long actorUserId,
            long cohortRowId,
            String exitStatusCode,
            String outcome,
            String transferEvidenceRef,
            boolean verified,
            String notes) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            throw new IllegalArgumentException("actorUserId must be positive.");
        }
        if (cohortRowId <= 0) {
            throw new IllegalArgumentException("cohortRowId must be positive.");
        }
        String cleanOutcome = trimToNull(outcome);
        if (cleanOutcome == null || !CepiCompletenessModels.VALID_GAD_OUTCOMES.contains(cleanOutcome.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Unsupported GAD cohort outcome: " + outcome);
        }
        String normalizedOutcome = cleanOutcome.toLowerCase(Locale.ROOT);
        String cleanExitCode = truncate(trimToNull(exitStatusCode), 8);
        String cleanEvidence = truncate(trimToNull(transferEvidenceRef), 240);
        String cleanNotes = truncate(trimToNull(notes), 500);

        if (verified
                && (CepiCompletenessModels.GAD_OUTCOME_TRANSFER_VERIFIED.equals(normalizedOutcome)
                        || CepiCompletenessModels.GAD_OUTCOME_EXEMPT.equals(normalizedOutcome))
                && cleanEvidence == null) {
            throw new IllegalArgumentException(
                    "Transfer or exemption documentation reference is required before verifying outcome '"
                            + normalizedOutcome + "'.");
        }

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                String sql = verified
                        ? """
                                UPDATE dbo.cepi_gad_cohorts
                                SET cepi_exit_status_code = ?,
                                    cohort_outcome = ?,
                                    transfer_evidence_ref = ?,
                                    verified = 1,
                                    verified_by_user_id = ?,
                                    verified_at = SYSUTCDATETIME(),
                                    notes = ?,
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """
                        : """
                                UPDATE dbo.cepi_gad_cohorts
                                SET cepi_exit_status_code = ?,
                                    cohort_outcome = ?,
                                    transfer_evidence_ref = ?,
                                    verified = 0,
                                    verified_by_user_id = NULL,
                                    verified_at = NULL,
                                    notes = ?,
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """;
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    setNullableString(ps, 1, cleanExitCode);
                    ps.setString(2, normalizedOutcome);
                    setNullableString(ps, 3, cleanEvidence);
                    if (verified) {
                        ps.setLong(4, actorUserId);
                        setNullableString(ps, 5, cleanNotes);
                        ps.setLong(6, cohortRowId);
                    } else {
                        setNullableString(ps, 4, cleanNotes);
                        ps.setLong(5, cohortRowId);
                    }
                    int updated = ps.executeUpdate();
                    if (updated == 0) {
                        throw new IllegalArgumentException("GAD cohort row not found: " + cohortRowId);
                    }
                }
            });

            return loadCohortRowById(ds, cohortRowId);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update CEPI GAD cohort outcome.", e);
        }
    }

    /**
     * Assembles a {@link GadSubmission} for the given {@code schoolYearId} using the district's active
     * EEM code and school year calendar.
     */
    public GadSubmission assembleGadSubmission(DataSource ds, long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        if (schoolYearId <= 0) {
            throw new IllegalArgumentException("schoolYearId must be positive.");
        }
        try (Connection conn = ds.getConnection()) {
            SchoolYearBounds year = loadSchoolYearBounds(conn, schoolYearId);
            if (year == null) {
                throw new IllegalArgumentException("School year not found: " + schoolYearId);
            }
            String districtCode = resolveDistrictCode(conn);
            String cepiSchoolYear = formatCepiSchoolYear(year);
            return assembleGadSubmission(conn, schoolYearId, districtCode, cepiSchoolYear);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to assemble CEPI GAD submission.", e);
        }
    }

    /**
     * Assembles a {@link GadSubmission} directly on an existing JDBC {@link Connection}.
     */
    public GadSubmission assembleGadSubmission(
            Connection conn, long schoolYearId, String districtCode, String schoolYear) throws SQLException {
        List<GadAssembledRow> rows = loadAssembledGadRows(conn, schoolYearId);
        List<GadCohortRecord> records = rows.stream().map(GadAssembledRow::record).toList();
        return new GadSubmission(districtCode, schoolYear, records);
    }

    /** Package-private loader providing both {@link GadCohortRecord}s and entity metadata for workbench validation. */
    List<GadAssembledRow> loadAssembledGadRows(Connection conn, long schoolYearId) throws SQLException {
        String sql = """
                SELECT
                    g.id AS cohort_row_id,
                    g.student_id,
                    s.first_name,
                    s.last_name,
                    s.sis_id,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS resolved_uic,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(eem.entity_code)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(sch.state_school_code)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS building_code,
                    COALESCE(enr.grade_level COLLATE DATABASE_DEFAULT, s.grade_level COLLATE DATABASE_DEFAULT) AS grade_level,
                    enr.end_date AS exit_date,
                    g.cohort_year,
                    g.cepi_exit_status_code,
                    g.cohort_outcome,
                    g.transfer_evidence_ref,
                    g.verified
                FROM dbo.cepi_gad_cohorts AS g
                JOIN dbo.students AS s ON s.id = g.student_id
                OUTER APPLY (
                    SELECT TOP (1) e.school_id, e.grade_level, e.end_date
                    FROM dbo.enrollments AS e
                    WHERE e.student_id = s.id
                      AND e.school_year_id = g.school_year_id
                    ORDER BY e.is_primary DESC, e.start_date DESC, e.id DESC
                ) AS enr
                JOIN dbo.schools AS sch ON sch.id = COALESCE(enr.school_id, s.school_id)
                OUTER APPLY (
                    SELECT TOP (1) ee.entity_code
                    FROM dbo.cepi_eem_entities AS ee
                    WHERE ee.school_id = sch.id AND ee.active = 1
                    ORDER BY ee.id ASC
                ) AS eem
                WHERE g.school_year_id = ?
                  AND s.merged_into_student_id IS NULL
                ORDER BY g.cohort_year ASC, s.last_name ASC, s.first_name ASC, g.student_id ASC
                """;
        List<GadAssembledRow> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, schoolYearId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long studentId = rs.getLong("student_id");
                    String uic = trimToNull(rs.getString("resolved_uic"));
                    String localId = rs.getString("sis_id");
                    String buildingCode = trimToNull(rs.getString("building_code"));
                    String gradeCode = CepiGradeCodes.normalize(rs.getString("grade_level"));
                    int cohortYear = rs.getShort("cohort_year");
                    String exitStatusCode = trimToNull(rs.getString("cepi_exit_status_code"));
                    LocalDate exitDate = toLocalDate(rs.getDate("exit_date"));
                    String outcome = rs.getString("cohort_outcome");
                    String effectiveExitStatusCode = exitStatusCode != null
                            ? exitStatusCode
                            : defaultExitCodeForOutcome(outcome);
                    String transferEvidenceRef = trimToNull(rs.getString("transfer_evidence_ref"));
                    boolean verified = rs.getBoolean("verified");

                    GadCohortRecord rec = new GadCohortRecord(
                            uic,
                            localId,
                            buildingCode,
                            cohortYear,
                            effectiveExitStatusCode,
                            exitDate,
                            outcome);
                    String studentLabel = formatName(rs.getString("first_name"), rs.getString("last_name"))
                            + " (" + localId + ")";
                    result.add(new GadAssembledRow(
                            studentId, studentLabel, gradeCode, transferEvidenceRef, verified, rec));
                }
            }
        }
        return result;
    }

    // ---- Cohort Derivation Helpers ----------------------------------------------------------------------

    static int deriveCohortYear(LocalDate firstNinthGradeDate, String normalizedGradeCode, int schoolYearEndYear) {
        if (firstNinthGradeDate != null) {
            return firstNinthGradeDate.getMonthValue() >= 7
                    ? firstNinthGradeDate.getYear() + 4
                    : firstNinthGradeDate.getYear() + 3;
        }
        if (normalizedGradeCode == null) {
            return schoolYearEndYear;
        }
        return switch (normalizedGradeCode) {
            case "09" -> schoolYearEndYear + 3;
            case "10" -> schoolYearEndYear + 2;
            case "11" -> schoolYearEndYear + 1;
            case "12", "14" -> schoolYearEndYear;
            default -> schoolYearEndYear;
        };
    }

    static String deriveOutcomeFromExitCode(String exitStatusCode) {
        String clean = trimToNull(exitStatusCode);
        if (clean == null) {
            return CepiCompletenessModels.GAD_OUTCOME_ON_TRACK;
        }
        String padded = clean.length() == 1 && Character.isDigit(clean.charAt(0)) ? "0" + clean : clean;
        String mapped = GadExitStatusCodes.defaultOutcomeFor(padded);
        return mapped != null ? mapped : CepiCompletenessModels.GAD_OUTCOME_ON_TRACK;
    }

    static String defaultExitCodeForOutcome(String outcome) {
        if (outcome == null) {
            return GadExitStatusCodes.CONTINUING_SAME_DISTRICT;
        }
        return switch (outcome.trim().toLowerCase(Locale.ROOT)) {
            case CepiCompletenessModels.GAD_OUTCOME_GRADUATED -> GadExitStatusCodes.GRADUATED_DIPLOMA;
            case CepiCompletenessModels.GAD_OUTCOME_GED_OR_OTHER -> GadExitStatusCodes.COMPLETED_GED;
            case CepiCompletenessModels.GAD_OUTCOME_TRANSFER_VERIFIED -> GadExitStatusCodes.TRANSFER_PUBLIC_IN_STATE;
            case CepiCompletenessModels.GAD_OUTCOME_EXEMPT -> GadExitStatusCodes.DECEASED;
            case CepiCompletenessModels.GAD_OUTCOME_DROPOUT -> GadExitStatusCodes.DROPOUT;
            default -> GadExitStatusCodes.CONTINUING_SAME_DISTRICT;
        };
    }

    // ---- Internal DB Helpers ----------------------------------------------------------------------------

    private GadCohortRowView loadCohortRowById(DataSource ds, long cohortRowId) throws SQLException {
        String sql = """
                SELECT
                    g.id,
                    g.school_year_id,
                    g.student_id,
                    s.first_name,
                    s.last_name,
                    s.sis_id,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS resolved_uic,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(eem.entity_code)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(sch.state_school_code)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS building_code,
                    sch.name AS school_name,
                    COALESCE(enr.grade_level COLLATE DATABASE_DEFAULT, s.grade_level COLLATE DATABASE_DEFAULT) AS grade_level,
                    g.cohort_year,
                    g.first_ninth_grade_date,
                    g.cepi_exit_status_code,
                    g.cohort_outcome,
                    g.transfer_evidence_ref,
                    g.verified,
                    vu.display_name AS verified_by_name,
                    g.verified_at,
                    g.notes,
                    g.updated_at
                FROM dbo.cepi_gad_cohorts AS g
                JOIN dbo.students AS s ON s.id = g.student_id
                OUTER APPLY (
                    SELECT TOP (1) e.school_id, e.grade_level
                    FROM dbo.enrollments AS e
                    WHERE e.student_id = s.id
                      AND e.school_year_id = g.school_year_id
                    ORDER BY e.is_primary DESC, e.start_date DESC, e.id DESC
                ) AS enr
                JOIN dbo.schools AS sch ON sch.id = COALESCE(enr.school_id, s.school_id)
                OUTER APPLY (
                    SELECT TOP (1) ee.entity_code
                    FROM dbo.cepi_eem_entities AS ee
                    WHERE ee.school_id = sch.id AND ee.active = 1
                    ORDER BY ee.id ASC
                ) AS eem
                LEFT JOIN dbo.users AS vu ON vu.id = g.verified_by_user_id
                WHERE g.id = ?
                """;
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, cohortRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("GAD cohort row not found: " + cohortRowId);
                }
                return mapCohortRow(rs);
            }
        }
    }

    private Map<Long, LocalDate> loadFirstNinthGradeDates(Connection conn) throws SQLException {
        String sql = """
                SELECT e.student_id, MIN(e.start_date) AS first_ninth_date
                FROM dbo.enrollments AS e
                WHERE LTRIM(RTRIM(e.grade_level)) COLLATE DATABASE_DEFAULT IN (N'9', N'09')
                GROUP BY e.student_id
                """;
        Map<Long, LocalDate> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                LocalDate dt = toLocalDate(rs.getDate("first_ninth_date"));
                if (dt != null) {
                    map.put(rs.getLong("student_id"), dt);
                }
            }
        }
        return map;
    }

    private Map<Long, ExistingCohort> loadExistingCohorts(Connection conn, long schoolYearId) throws SQLException {
        Map<Long, ExistingCohort> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, student_id, first_ninth_grade_date, verified
                FROM dbo.cepi_gad_cohorts
                WHERE school_year_id = ?
                """)) {
            ps.setLong(1, schoolYearId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    map.put(rs.getLong("student_id"), new ExistingCohort(
                            rs.getLong("id"),
                            toLocalDate(rs.getDate("first_ninth_grade_date")),
                            rs.getBoolean("verified")));
                }
            }
        }
        return map;
    }

    private SchoolYearBounds loadSchoolYearBounds(Connection conn, long schoolYearId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, name, starts_on, ends_on FROM dbo.school_years WHERE id = ?")) {
            ps.setLong(1, schoolYearId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new SchoolYearBounds(
                        rs.getLong("id"),
                        rs.getString("name"),
                        toLocalDate(rs.getDate("starts_on")),
                        toLocalDate(rs.getDate("ends_on")));
            }
        }
    }

    private String resolveDistrictCode(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) entity_code
                FROM dbo.cepi_eem_entities
                WHERE active = 1
                  AND entity_type COLLATE DATABASE_DEFAULT IN (N'lea_district', N'psa_district', N'isd')
                ORDER BY CASE entity_type WHEN N'lea_district' THEN 1 WHEN N'psa_district' THEN 2 ELSE 3 END, id ASC
                """);
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                String code = trimToNull(rs.getString("entity_code"));
                if (code != null) {
                    return code;
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TOP (1) state_district_code FROM dbo.districts ORDER BY id ASC");
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                String code = trimToNull(rs.getString("state_district_code"));
                return code == null ? "" : code;
            }
        }
        return "";
    }

    private static GadCohortRowView mapCohortRow(ResultSet rs) throws SQLException {
        return new GadCohortRowView(
                rs.getLong("id"),
                rs.getLong("school_year_id"),
                rs.getLong("student_id"),
                formatName(rs.getString("first_name"), rs.getString("last_name")),
                rs.getString("sis_id"),
                trimToNull(rs.getString("resolved_uic")),
                trimToNull(rs.getString("building_code")),
                rs.getString("school_name"),
                trimToNull(rs.getString("grade_level")),
                rs.getShort("cohort_year"),
                toLocalDate(rs.getDate("first_ninth_grade_date")),
                trimToNull(rs.getString("cepi_exit_status_code")),
                rs.getString("cohort_outcome"),
                trimToNull(rs.getString("transfer_evidence_ref")),
                rs.getBoolean("verified"),
                rs.getString("verified_by_name"),
                toInstant(rs.getTimestamp("verified_at")),
                rs.getString("notes"),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static String formatCepiSchoolYear(SchoolYearBounds year) {
        if (year.startsOn() != null && year.endsOn() != null) {
            return year.startsOn().getYear() + "-" + year.endsOn().getYear();
        }
        return year.name();
    }

    private static String formatName(String first, String last) {
        String f = trimToNull(first);
        String l = trimToNull(last);
        if (f == null && l == null) {
            return "Unknown";
        }
        if (f == null) {
            return l;
        }
        if (l == null) {
            return f;
        }
        return f + " " + l;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, value);
        }
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.DATE);
        } else {
            ps.setDate(idx, Date.valueOf(value));
        }
    }

    private static LocalDate toLocalDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    // ---- Internal Records -------------------------------------------------------------------------------

    private record SchoolYearBounds(long id, String name, LocalDate startsOn, LocalDate endsOn) {}

    private record ExistingCohort(long id, LocalDate firstNinthGradeDate, boolean verified) {}

    private record CandidateEnrollment(
            long studentId,
            String gradeCode,
            LocalDate firstNinthGradeDate,
            LocalDate endDate,
            String exitCode) {}

    record GadAssembledRow(
            long studentId,
            String studentLabel,
            String gradeCode,
            String transferEvidenceRef,
            boolean verified,
            GadCohortRecord record) {}
}
