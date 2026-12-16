package org.hydrogen.domain.health;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.health.HealthAccessService.DeskAccess;
import org.hydrogen.domain.health.HealthAccessService.StudentHealthAccess;
import org.hydrogen.domain.health.HealthModels.*;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.health.ImmunizationCompliancePack;
import org.hydrogen.spi.health.ImmunizationCompliancePack.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * School Health &amp; Clinic Phase 1 service ({@code V017}/{@code V018}):
 * <ul>
 *   <li>Tier 1: Life-safety alerts &amp; Staff Action Cards (respecting {@code applies_to_host_schools});</li>
 *   <li>Tier 2A: State-neutral MCIR immunization compliance evaluation via {@link ImmunizationCompliancePack},
 *       CVX dose ledger, LHD-certified waiver tracking, MCIR CSV &amp; SRXF exports, 2-pass MCIR import
 *       &amp; reconciliation queue, and Kindergarten Vision/Hearing/KOHA screenings;</li>
 *   <li>Tier 3: Delegates encrypted nurse notes to {@link HealthClinicalNoteService}.</li>
 * </ul>
 */
public class HealthPhase1Service {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final Set<String> ALERT_CATEGORIES = Set.of(
            "severe_allergy", "asthma", "diabetes", "seizure", "cardiac",
            "bleeding_disorder", "mobility_safety", "other_safety");
    private static final Set<String> ALERT_SEVERITIES = Set.of("life_threatening", "high", "standard");
    private static final Set<String> SCREENING_TYPES = Set.of("vision", "hearing", "dental_koha", "scoliosis", "other");
    private static final Set<String> SCREENING_RESULTS = Set.of("pass", "fail", "referred", "waived", "pending");

    private final HealthAccessService access;
    private final HealthClinicalNoteService clinicalNotes;
    private final StateCompliancePack statePack;

    public HealthPhase1Service(
            HealthAccessService access,
            HealthClinicalNoteService clinicalNotes,
            StateCompliancePack statePack) {
        this.access = Objects.requireNonNull(access, "access");
        this.clinicalNotes = Objects.requireNonNull(clinicalNotes, "clinicalNotes");
        this.statePack = Objects.requireNonNull(statePack, "statePack");
    }

    // ---- Tier 1: Life-safety alerts ---------------------------------------------------------------------

    public List<SafetyAlert> listActiveAlertsForStudent(DataSource ds, long userId, long studentId) {
        StudentHealthAccess sa = access.studentAccessFor(ds, userId, studentId);
        if (!sa.canViewTier1()) {
            return List.of();
        }
        String sql = """
                SELECT id, student_id, school_id, alert_category, severity, chip_label, compact_chip_label,
                       action_summary, rescue_med_location, applies_to_host_schools, active, review_due_on
                FROM dbo.health_alerts
                WHERE student_id = ? AND active = 1
                """ + (sa.hostSchoolOnly() ? " AND applies_to_host_schools = 1" : "")
                + " ORDER BY CASE severity WHEN N'life_threatening' THEN 0 WHEN N'high' THEN 1 ELSE 2 END, id ASC";
        return JdbcClient.create(ds).sql(sql).param(studentId).query(HealthPhase1Service::mapAlert).list();
    }

    public long createAlert(DataSource ds, long userId, CreateAlertRequest req) {
        Objects.requireNonNull(req, "req");
        StudentHealthAccess sa = access.studentAccessFor(ds, userId, req.studentId());
        if (!sa.canManageTier1()) {
            throw new SecurityException("Not authorized to manage life-safety health alerts for student " + req.studentId());
        }
        String cat = requireIn(req.alertCategory(), ALERT_CATEGORIES, "Alert category");
        String sev = requireIn(req.severity(), ALERT_SEVERITIES, "Severity");
        String chip = requireTrim(req.chipLabel(), "Chip label", 60);
        String compact = trimOr(req.compactChipLabel(), chip.length() > 24 ? chip.substring(0, 24) : chip, 24);
        String summary = requireTrim(req.actionSummary(), "Staff action summary", 1000);
        String loc = trimToNull(req.rescueMedLocation(), 200);
        long schoolId = studentSchoolId(ds, req.studentId());

        try {
            return new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.health_alerts (
                            student_id, school_id, alert_category, severity, chip_label, compact_chip_label,
                            action_summary, rescue_med_location, applies_to_host_schools, active, review_due_on, created_by_user_id
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.studentId());
                    ps.setLong(2, schoolId);
                    ps.setString(3, cat);
                    ps.setString(4, sev);
                    ps.setString(5, chip);
                    ps.setString(6, compact);
                    ps.setString(7, summary);
                    setNullableString(ps, 8, loc);
                    ps.setBoolean(9, req.appliesToHostSchools());
                    setNullableDate(ps, 10, req.reviewDueOn());
                    ps.setLong(11, userId);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create health alert", e);
        }
    }

    public void deactivateAlert(DataSource ds, long userId, long studentId, long alertId) {
        StudentHealthAccess sa = access.studentAccessFor(ds, userId, studentId);
        if (!sa.canManageTier1()) {
            throw new SecurityException("Not authorized to deactivate health alert " + alertId);
        }
        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.health_alerts SET active = 0, updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND student_id = ?
                        """)) {
                    ps.setLong(1, alertId);
                    ps.setLong(2, studentId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to deactivate health alert", e);
        }
    }

    // ---- Tier 2A: Immunizations, Waivers, MCIR Dashboard, Export & Import -------------------------------

    public long addDose(DataSource ds, long userId, AddDoseRequest req) {
        Objects.requireNonNull(req, "req");
        StudentHealthAccess sa = access.studentAccessFor(ds, userId, req.studentId());
        if (!sa.canViewTier2A()) {
            throw new SecurityException("Not authorized to record immunization doses for student " + req.studentId());
        }
        if (req.administeredOn() == null) {
            throw new IllegalArgumentException("Administration date is required.");
        }
        String cvx = requireTrim(req.cvxCode(), "CVX code", 16);
        String group = requireTrim(req.vaccineGroup(), "Vaccine group", 32).toUpperCase(Locale.ROOT);
        String src = trimOr(req.source(), "provider_record", 24).toLowerCase(Locale.ROOT);

        try {
            long doseId = new ActorContextConnection(ds).callAs(userId, conn -> {
                long id;
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.health_immunization_doses (
                            student_id, cvx_code, vaccine_group, administered_on, dose_number,
                            disease_history_verified, source, provider_name, notes, created_by_user_id
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.studentId());
                    ps.setString(2, cvx);
                    ps.setString(3, group);
                    ps.setDate(4, Date.valueOf(req.administeredOn()));
                    if (req.doseNumber() == null) ps.setNull(5, Types.TINYINT);
                    else ps.setInt(5, req.doseNumber());
                    ps.setBoolean(6, req.diseaseHistoryVerified());
                    ps.setString(7, src);
                    setNullableString(ps, 8, trimToNull(req.providerName(), 200));
                    setNullableString(ps, 9, trimToNull(req.notes(), 500));
                    ps.setLong(10, userId);
                    id = readInsertedId(ps);
                }
                markLocalChangesDirty(conn, req.studentId());
                return id;
            });
            refreshStudentMcirStatus(ds, userId, req.studentId());
            return doseId;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record immunization dose", e);
        }
    }

    public long addWaiver(DataSource ds, long userId, AddWaiverRequest req) {
        Objects.requireNonNull(req, "req");
        StudentHealthAccess sa = access.studentAccessFor(ds, userId, req.studentId());
        if (!sa.canViewTier2A()) {
            throw new SecurityException("Not authorized to record immunization waivers for student " + req.studentId());
        }
        if (req.effectiveOn() == null) {
            throw new IllegalArgumentException("Waiver effective date is required.");
        }
        if (req.lhdCertified() && (req.lhdJurisdictionCode() == null || req.lhdJurisdictionCode().isBlank() || req.lhdCertifiedOn() == null)) {
            throw new IllegalArgumentException("LHD-certified waivers require jurisdiction code and certification date.");
        }
        String type = requireTrim(req.waiverType(), "Waiver type", 32).toLowerCase(Locale.ROOT);
        String milestone = trimOr(req.cohortMilestone(), "kindergarten", 24).toLowerCase(Locale.ROOT);
        List<String> groups = (req.exemptedGroups() == null || req.exemptedGroups().isEmpty())
                ? List.of("ALL")
                : req.exemptedGroups();
        String groupsJson = JSON.writeValueAsString(groups);
        long yearId = currentSchoolYear(ds).id();

        try {
            long id = new ActorContextConnection(ds).callAs(userId, conn -> {
                long wid;
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.health_immunization_waivers (
                            student_id, school_year_id, waiver_type, exempted_vaccine_groups_json,
                            lhd_certified, lhd_jurisdiction_code, lhd_certified_on, lhd_certificate_number,
                            physician_name, physician_license, is_permanent, effective_on, expires_on,
                            cohort_milestone, recorded_by_user_id
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.studentId());
                    ps.setLong(2, yearId);
                    ps.setString(3, type);
                    ps.setString(4, groupsJson);
                    ps.setBoolean(5, req.lhdCertified());
                    setNullableString(ps, 6, trimToNull(req.lhdJurisdictionCode(), 32));
                    setNullableDate(ps, 7, req.lhdCertifiedOn());
                    setNullableString(ps, 8, trimToNull(req.lhdCertificateNumber(), 80));
                    setNullableString(ps, 9, trimToNull(req.physicianName(), 200));
                    setNullableString(ps, 10, trimToNull(req.physicianLicense(), 64));
                    ps.setBoolean(11, req.permanent());
                    ps.setDate(12, Date.valueOf(req.effectiveOn()));
                    setNullableDate(ps, 13, req.expiresOn());
                    ps.setString(14, milestone);
                    ps.setLong(15, userId);
                    wid = readInsertedId(ps);
                }
                markLocalChangesDirty(conn, req.studentId());
                return wid;
            });
            refreshStudentMcirStatus(ds, userId, req.studentId());
            return id;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record immunization waiver", e);
        }
    }

    public McirDashboardView loadMcirDashboard(DataSource ds, long userId, Long schoolIdFilter, String cohortFilter) {
        DeskAccess desk = requireImmunizationAccess(ds, userId);
        if (schoolIdFilter != null && schoolIdFilter > 0 && !desk.allowsSchool(schoolIdFilter)) {
            throw new SecurityException("Not authorized to view MCIR compliance for school " + schoolIdFilter);
        }
        SchoolYearInfo year = currentSchoolYear(ds);
        ImmunizationCompliancePack immPack = requireImmPack();
        SettingsInfo settings = loadSettings(ds);

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT st.id, st.sis_id, st.first_name, st.last_name, st.birth_date, st.grade_level,
                       st.school_id, sc.name AS school_name,
                       (SELECT MIN(e.start_date) FROM dbo.enrollments e WHERE e.student_id = st.id) AS earliest_entry,
                       CASE WHEN EXISTS (
                           SELECT 1 FROM dbo.enrollments e2
                           WHERE e2.student_id = st.id AND e2.school_year_id < ?
                             AND UPPER(ISNULL(e2.grade_level, N'')) IN (N'DK', N'Y5', N'TK')
                       ) THEN 1 ELSE 0 END AS had_prior_dk,
                       (SELECT TOP (1) prev.mcir_status FROM dbo.health_mcir_statuses prev
                        WHERE prev.student_id = st.id AND prev.school_year_id < ?
                        ORDER BY prev.school_year_id DESC) AS prior_dk_status,
                       cur.mcir_status AS stored_status,
                       cur.status_source AS stored_source,
                       cur.provisional_next_due_on,
                       ISNULL(cur.local_changes_since_sync, 0) AS dirty
                FROM dbo.students AS st
                JOIN dbo.schools AS sc ON sc.id = st.school_id
                LEFT JOIN dbo.health_mcir_statuses AS cur ON cur.student_id = st.id AND cur.school_year_id = ?
                WHERE st.status = N'active'
                """);
        params.add(year.id());
        params.add(year.id());
        params.add(year.id());
        sql.append(schoolScopeClause("st.school_id", desk, params));
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND st.school_id = ?");
            params.add(schoolIdFilter);
        }
        sql.append(" ORDER BY sc.name, st.grade_level, st.last_name, st.first_name");

        record RawStu(long id, String sisId, String first, String last, LocalDate dob, String grade,
                      long schoolId, String schoolName, LocalDate earliestEntry, boolean hadPriorDk,
                      String priorDkStatus, String storedStatus, String storedSource,
                      LocalDate provDue, boolean dirty) {}

        List<RawStu> students = JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query((rs, n) -> {
                    Date dob = rs.getDate("birth_date");
                    Date ear = rs.getDate("earliest_entry");
                    Date pd = rs.getDate("provisional_next_due_on");
                    return new RawStu(
                            rs.getLong("id"), rs.getString("sis_id"), rs.getString("first_name"), rs.getString("last_name"),
                            dob != null ? dob.toLocalDate() : null, rs.getString("grade_level"),
                            rs.getLong("school_id"), rs.getString("school_name"),
                            ear != null ? ear.toLocalDate() : null, rs.getInt("had_prior_dk") == 1,
                            rs.getString("prior_dk_status"), rs.getString("stored_status"), rs.getString("stored_source"),
                            pd != null ? pd.toLocalDate() : null, rs.getBoolean("dirty"));
                }).list();

        List<String> reportableStatuses = new ArrayList<>();
        int dedupedCount = 0;
        List<McirStudentRow> rows = new ArrayList<>();
        LocalDate today = LocalDate.now();

        for (RawStu stu : students) {
            CohortClassification cohort = immPack.classifyStudent(new CohortInput(
                    stu.grade(), stu.earliestEntry(), year.startYear(), stu.hadPriorDk(), stu.priorDkStatus()));
            if (cohort == CohortClassification.DEDUP_PRIOR_DK_Y5) {
                dedupedCount++;
            }
            String authStatus = "mcir_import".equals(stu.storedSource()) ? stu.storedStatus() : null;
            LocalComplianceAssessment eval = immPack.evaluateLocally(new StudentImmunizationSnapshot(
                    stu.grade(), cohort, today, authStatus, stu.provDue(),
                    loadDosesForStudent(ds, stu.id()),
                    loadWaiversForStudent(ds, stu.id(), year.id()),
                    loadScreeningRecordsForStudent(ds, stu.id(), year.id()),
                    stu.dob()));

            if (cohort.isReportable()) {
                reportableStatuses.add(eval.effectiveStatus());
            }
            if (matchesCohortFilter(cohort, eval, cohortFilter)) {
                rows.add(new McirStudentRow(
                        stu.id(), stu.sisId(), stu.first(), stu.last(), stu.dob(), stu.grade(),
                        stu.schoolId(), stu.schoolName(), cohort.dbValue(), eval.effectiveStatus(),
                        eval.authoritativeUsed() ? "mcir_import" : "local_eval",
                        stu.provDue(), stu.dirty(), eval.flags(), eval.missingVaccineGroups(), eval.missingScreenings()));
            }
        }

        BuildingComplianceSummary summary = immPack.summarizeBuilding(
                reportableStatuses, dedupedCount, settings.nov1Bps(), settings.feb1Bps());
        List<ReconciliationExceptionRow> exceptions = listReconciliationExceptions(ds, desk, schoolIdFilter);

        return new McirDashboardView(
                year.name(), summary, immPack.deadlines(year.startYear()),
                settings.nov1Bps(), settings.feb1Bps(), List.copyOf(rows), exceptions);
    }

    public ExportedFeed exportMcirRoster(
            DataSource ds, long userId, Long schoolIdFilter, String formatId, String idField) {
        DeskAccess desk = requireImmunizationAccess(ds, userId);
        if (schoolIdFilter != null && schoolIdFilter > 0 && !desk.allowsSchool(schoolIdFilter)) {
            throw new SecurityException("Not authorized to export MCIR roster for school " + schoolIdFilter);
        }
        ImmunizationCompliancePack immPack = requireImmPack();
        SchoolYearInfo year = currentSchoolYear(ds);
        McirDashboardView dash = loadMcirDashboard(ds, userId, schoolIdFilter, "reportable");

        List<RegistryExportRow> exportRows = new ArrayList<>();
        JdbcClient jdbc = JdbcClient.create(ds);
        for (McirStudentRow r : dash.rows()) {
            var extra = jdbc.sql("""
                            SELECT st.state_student_id, st.middle_name, st.gender,
                                   sc.state_school_code,
                                   h.street_line_1, h.city, h.state_code, h.postal_code,
                                   (SELECT TOP (1) g.phone_mobile FROM dbo.student_guardians sg
                                    JOIN dbo.guardians g ON g.id = sg.guardian_id
                                    WHERE sg.student_id = st.id AND sg.ended_at IS NULL
                                    ORDER BY ISNULL(sg.emergency_priority, 99), sg.id) AS g_phone
                            FROM dbo.students AS st
                            JOIN dbo.schools AS sc ON sc.id = st.school_id
                            LEFT JOIN dbo.household_members hm ON hm.student_id = st.id
                            LEFT JOIN dbo.households h ON h.id = hm.household_id
                            WHERE st.id = ?
                            """)
                    .param(r.studentId())
                    .query((rs, n) -> new RegistryExportRow(
                            r.studentId(), r.sisId(), rs.getString("state_student_id"),
                            r.lastName(), r.firstName(), rs.getString("middle_name"),
                            r.birthDate(), rs.getString("gender"), r.gradeLevel(),
                            rs.getString("state_school_code"),
                            rs.getString("street_line_1"), rs.getString("city"),
                            rs.getString("state_code"), rs.getString("postal_code"),
                            rs.getString("g_phone")))
                    .list();
            if (!extra.isEmpty()) {
                exportRows.add(extra.getFirst());
            }
        }

        ExportedFeed feed = immPack.exportRoster(formatId, exportRows, Map.of("idField", idField == null ? "sis_id" : idField));
        if (feed.ok()) {
            recordMcirBatch(ds, userId, schoolIdFilter, year.id(), "export", formatId, feed.fileName(),
                    sha256Hex(feed.content()), feed.rowCount(), feed.rowCount(), 0);
        }
        return feed;
    }

    public ImportBatchSummary importMcirStatusFile(
            DataSource ds, long userId, Long schoolId, String fileName, byte[] content) {
        DeskAccess desk = requireImmunizationAccess(ds, userId);
        if (schoolId != null && schoolId > 0 && !desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized to import MCIR statuses for school " + schoolId);
        }
        ImmunizationCompliancePack immPack = requireImmPack();
        SchoolYearInfo year = currentSchoolYear(ds);
        RegistryImportResult parsed = immPack.parseImport("mcir_status_csv", content);

        JdbcClient jdbc = JdbcClient.create(ds);
        String sha = sha256Hex(content == null ? new byte[0] : content);
        long batchId = recordMcirBatch(ds, userId, schoolId, year.id(), "import", "mcir_status_csv",
                trimOr(fileName, "mcir-import.csv", 200), sha, parsed.rows().size(), 0, 0);

        int autoMatched = 0;
        int exceptions = 0;

        for (ImportedRegistryRow row : parsed.rows()) {
            List<Long> matches = matchStudentDeterministic(jdbc, desk, schoolId, row);
            String matchStatus;
            Long matchedStudentId = null;
            if (matches.size() == 1) {
                matchStatus = "auto_matched";
                matchedStudentId = matches.getFirst();
                autoMatched++;
                upsertAuthoritativeMcirStatus(ds, userId, matchedStudentId, year.id(), batchId,
                        row.rawRegistryId(), row.reportedStatus(), row.provisionalDueOn(), row.missingVaccines());
            } else if (matches.size() > 1) {
                matchStatus = "ambiguous";
                exceptions++;
            } else {
                matchStatus = "unmatched";
                exceptions++;
            }

            jdbc.sql("""
                            INSERT INTO dbo.health_mcir_batch_rows (
                                batch_id, line_number, raw_student_identifier, raw_mcir_id,
                                raw_last_name, raw_first_name, raw_birth_date, reported_status,
                                provisional_due_on, missing_vaccines_json, match_status, matched_student_id
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(batchId, row.lineNumber(), row.rawStudentIdentifier(), row.rawRegistryId(),
                            row.rawLastName(), row.rawFirstName(), row.rawBirthDate(), row.reportedStatus(),
                            row.provisionalDueOn(), JSON.writeValueAsString(row.missingVaccines()),
                            matchStatus, matchedStudentId)
                    .update();
        }

        jdbc.sql("UPDATE dbo.health_mcir_batches SET matched_count = ?, exception_count = ? WHERE id = ?")
                .params(autoMatched, exceptions, batchId).update();
        return new ImportBatchSummary(batchId, parsed.rows().size(), autoMatched, exceptions, parsed.parseErrors());
    }

    public void resolveReconciliationRow(DataSource ds, long userId, long batchRowId, String action, Long studentId) {
        DeskAccess desk = requireImmunizationAccess(ds, userId);
        JdbcClient jdbc = JdbcClient.create(ds);
        record RowInfo(long id, long batchId, long schoolYearId, String rawMcirId, String status, LocalDate provDue, String missingJson) {}
        RowInfo row = jdbc.sql("""
                        SELECT r.id, r.batch_id, b.school_year_id, r.raw_mcir_id, r.reported_status,
                               r.provisional_due_on, r.missing_vaccines_json
                        FROM dbo.health_mcir_batch_rows AS r
                        JOIN dbo.health_mcir_batches AS b ON b.id = r.batch_id
                        WHERE r.id = ?
                        """)
                .param(batchRowId)
                .query((rs, n) -> {
                    Date d = rs.getDate("provisional_due_on");
                    return new RowInfo(rs.getLong("id"), rs.getLong("batch_id"), rs.getLong("school_year_id"),
                            rs.getString("raw_mcir_id"), rs.getString("reported_status"),
                            d != null ? d.toLocalDate() : null, rs.getString("missing_vaccines_json"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("MCIR reconciliation row not found: " + batchRowId));

        if ("ignore".equalsIgnoreCase(action)) {
            jdbc.sql("UPDATE dbo.health_mcir_batch_rows SET match_status = N'ignored', resolved_by_user_id = ?, resolved_at = SYSUTCDATETIME() WHERE id = ?")
                    .params(userId, batchRowId).update();
            return;
        }
        if (studentId == null || studentId <= 0) {
            throw new IllegalArgumentException("Select a student to link.");
        }
        long stuSchool = studentSchoolId(ds, studentId);
        if (!desk.allowsSchool(stuSchool)) {
            throw new SecurityException("Not authorized to link reconciliation row to student " + studentId);
        }
        List<String> missing = row.missingJson() == null ? List.of() : JSON.readValue(row.missingJson(), STRING_LIST);
        upsertAuthoritativeMcirStatus(ds, userId, studentId, row.schoolYearId(), row.batchId(),
                row.rawMcirId(), row.status(), row.provDue(), missing);
        jdbc.sql("""
                        UPDATE dbo.health_mcir_batch_rows
                           SET match_status = N'manual_matched', matched_student_id = ?,
                               resolved_by_user_id = ?, resolved_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)
                .params(studentId, userId, batchRowId).update();
    }

    // ---- Tier 2A: Kindergarten Vision, Hearing & Dental (KOHA) Screenings -------------------------------

    public long recordScreening(DataSource ds, long userId, AddScreeningRequest req) {
        Objects.requireNonNull(req, "req");
        StudentHealthAccess sa = access.studentAccessFor(ds, userId, req.studentId());
        if (!sa.canViewTier2A()) {
            throw new SecurityException("Not authorized to record health screenings for student " + req.studentId());
        }
        String type = requireIn(req.screeningType(), SCREENING_TYPES, "Screening type");
        String result = requireIn(req.result(), SCREENING_RESULTS, "Screening result");
        String koha = trimToNull(req.kohaTreatmentClass(), 24);
        long schoolId = studentSchoolId(ds, req.studentId());
        long yearId = currentSchoolYear(ds).id();

        try {
            return new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.health_screenings (
                            student_id, school_id, school_year_id, screening_type, screened_on, result,
                            koha_treatment_class, provider_type, provider_name, notes, recorded_by_user_id
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.studentId());
                    ps.setLong(2, schoolId);
                    ps.setLong(3, yearId);
                    ps.setString(4, type);
                    setNullableDate(ps, 5, req.screenedOn());
                    ps.setString(6, result);
                    setNullableString(ps, 7, koha);
                    setNullableString(ps, 8, trimToNull(req.providerType(), 32));
                    setNullableString(ps, 9, trimToNull(req.providerName(), 200));
                    setNullableString(ps, 10, trimToNull(req.notes(), 500));
                    ps.setLong(11, userId);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record health screening", e);
        }
    }

    public List<ScreeningEntry> listScreenings(DataSource ds, long userId, Long schoolIdFilter, String typeFilter) {
        DeskAccess desk = access.deskAccessFor(ds, userId);
        if (!desk.moduleEnabled() || !desk.canManageScreenings()) {
            throw new SecurityException("Not authorized to view health screenings");
        }
        if (schoolIdFilter != null && schoolIdFilter > 0 && !desk.allowsSchool(schoolIdFilter)) {
            throw new SecurityException("Not authorized to view health screenings for school " + schoolIdFilter);
        }
        long yearId = currentSchoolYear(ds).id();
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT hs.id, hs.student_id, st.sis_id, st.first_name, st.last_name, st.grade_level,
                       sc.name AS school_name, hs.screening_type, hs.screened_on, hs.result,
                       hs.koha_treatment_class, hs.provider_type, hs.provider_name, hs.notes
                FROM dbo.health_screenings AS hs
                JOIN dbo.students AS st ON st.id = hs.student_id
                JOIN dbo.schools AS sc ON sc.id = hs.school_id
                WHERE hs.school_year_id = ?
                """);
        params.add(yearId);
        sql.append(schoolScopeClause("hs.school_id", desk, params));
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND hs.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (typeFilter != null && SCREENING_TYPES.contains(typeFilter)) {
            sql.append(" AND hs.screening_type = ?");
            params.add(typeFilter);
        }
        sql.append(" ORDER BY hs.created_at DESC, hs.id DESC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query(HealthPhase1Service::mapScreening).list();
    }

    // ---- Student Health Chart (Tier-filtered) -----------------------------------------------------------

    public Optional<StudentHealthChart> getStudentChart(DataSource ds, long userId, String districtSlug, long studentId) {
        StudentHealthAccess sa = access.studentAccessFor(ds, userId, studentId);
        if (!sa.canViewAny()) {
            throw new SecurityException("Not authorized to view health chart for student " + studentId);
        }
        record Stu(long id, String sisId, String first, String last, LocalDate dob, String grade, long schoolId, String schoolName) {}
        Optional<Stu> stuOpt = JdbcClient.create(ds)
                .sql("""
                        SELECT st.id, st.sis_id, st.first_name, st.last_name, st.birth_date, st.grade_level,
                               st.school_id, sc.name AS school_name
                        FROM dbo.students AS st
                        JOIN dbo.schools AS sc ON sc.id = st.school_id
                        WHERE st.id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    Date d = rs.getDate("birth_date");
                    return new Stu(rs.getLong("id"), rs.getString("sis_id"), rs.getString("first_name"),
                            rs.getString("last_name"), d != null ? d.toLocalDate() : null,
                            rs.getString("grade_level"), rs.getLong("school_id"), rs.getString("school_name"));
                })
                .optional();
        if (stuOpt.isEmpty()) {
            return Optional.empty();
        }
        Stu s = stuOpt.get();

        List<SafetyAlert> alerts = sa.canViewTier1() ? listActiveAlertsForStudent(ds, userId, studentId) : List.of();
        McirStudentRow mcir = null;
        List<ImmunizationDose> doses = List.of();
        List<ImmunizationWaiver> waivers = List.of();
        List<ScreeningEntry> screenings = List.of();
        if (sa.canViewTier2A()) {
            SchoolYearInfo year = currentSchoolYear(ds);
            doses = loadDoseDtos(ds, studentId);
            waivers = loadWaiverDtos(ds, studentId, year.id());
            screenings = JdbcClient.create(ds)
                    .sql("""
                            SELECT hs.id, hs.student_id, st.sis_id, st.first_name, st.last_name, st.grade_level,
                                   sc.name AS school_name, hs.screening_type, hs.screened_on, hs.result,
                                   hs.koha_treatment_class, hs.provider_type, hs.provider_name, hs.notes
                            FROM dbo.health_screenings AS hs
                            JOIN dbo.students AS st ON st.id = hs.student_id
                            JOIN dbo.schools AS sc ON sc.id = hs.school_id
                            WHERE hs.student_id = ? AND hs.school_year_id = ?
                            ORDER BY hs.screened_on DESC, hs.id DESC
                            """)
                    .params(studentId, year.id())
                    .query(HealthPhase1Service::mapScreening)
                    .list();
            mcir = evaluateSingleStudentMcir(ds, s.id(), s.sisId(), s.first(), s.last(), s.dob(), s.grade(), s.schoolId(), s.schoolName(), year);
        }
        List<DecryptedClinicalNote> notes = sa.canAccessTier3()
                ? clinicalNotes.listDecryptedNotes(ds, districtSlug, userId, studentId)
                : List.of();

        return Optional.of(new StudentHealthChart(
                s.id(), s.sisId(), s.first(), s.last(), s.grade(), s.schoolId(), s.schoolName(),
                sa, alerts, mcir, doses, waivers, screenings, notes));
    }

    // ---- Internal helpers -------------------------------------------------------------------------------

    private McirStudentRow evaluateSingleStudentMcir(
            DataSource ds, long studentId, String sisId, String first, String last, LocalDate dob,
            String grade, long schoolId, String schoolName, SchoolYearInfo year) {
        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate earliest = jdbc.sql("SELECT MIN(start_date) FROM dbo.enrollments WHERE student_id = ?")
                .param(studentId).query(LocalDate.class).optional().orElse(null);
        boolean priorDk = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.enrollments
                        WHERE student_id = ? AND school_year_id < ?
                          AND UPPER(ISNULL(grade_level, N'')) IN (N'DK', N'Y5', N'TK')
                        """).params(studentId, year.id()).query(Integer.class).single() > 0;
        String priorStatus = jdbc.sql("""
                        SELECT TOP (1) mcir_status FROM dbo.health_mcir_statuses
                        WHERE student_id = ? AND school_year_id < ? ORDER BY school_year_id DESC
                        """).params(studentId, year.id()).query(String.class).optional().orElse(null);

        record Stored(String status, String source, LocalDate provDue, boolean dirty) {}
        Stored stored = jdbc.sql("""
                        SELECT mcir_status, status_source, provisional_next_due_on, local_changes_since_sync
                        FROM dbo.health_mcir_statuses WHERE student_id = ? AND school_year_id = ?
                        """).params(studentId, year.id())
                .query((rs, n) -> {
                    Date pd = rs.getDate("provisional_next_due_on");
                    return new Stored(rs.getString("mcir_status"), rs.getString("status_source"),
                            pd != null ? pd.toLocalDate() : null, rs.getBoolean("local_changes_since_sync"));
                }).optional().orElse(new Stored(null, null, null, false));

        ImmunizationCompliancePack immPack = requireImmPack();
        CohortClassification cohort = immPack.classifyStudent(new CohortInput(grade, earliest, year.startYear(), priorDk, priorStatus));
        String auth = "mcir_import".equals(stored.source()) ? stored.status() : null;
        LocalComplianceAssessment eval = immPack.evaluateLocally(new StudentImmunizationSnapshot(
                grade, cohort, LocalDate.now(), auth, stored.provDue(),
                loadDosesForStudent(ds, studentId),
                loadWaiversForStudent(ds, studentId, year.id()),
                loadScreeningRecordsForStudent(ds, studentId, year.id()),
                dob));

        return new McirStudentRow(
                studentId, sisId, first, last, dob, grade, schoolId, schoolName, cohort.dbValue(),
                eval.effectiveStatus(), eval.authoritativeUsed() ? "mcir_import" : "local_eval",
                stored.provDue(), stored.dirty(), eval.flags(), eval.missingVaccineGroups(), eval.missingScreenings());
    }

    private void refreshStudentMcirStatus(DataSource ds, long userId, long studentId) {
        SchoolYearInfo year = currentSchoolYear(ds);
        JdbcClient jdbc = JdbcClient.create(ds);
        record S(String sisId, String first, String last, LocalDate dob, String grade, long schoolId, String schoolName) {}
        Optional<S> opt = jdbc.sql("""
                        SELECT st.sis_id, st.first_name, st.last_name, st.birth_date, st.grade_level, st.school_id, sc.name
                        FROM dbo.students st JOIN dbo.schools sc ON sc.id = st.school_id WHERE st.id = ?
                        """).param(studentId)
                .query((rs, n) -> {
                    Date d = rs.getDate("birth_date");
                    return new S(rs.getString(1), rs.getString(2), rs.getString(3),
                            d != null ? d.toLocalDate() : null, rs.getString(5), rs.getLong(6), rs.getString(7));
                }).optional();
        if (opt.isEmpty()) return;
        S s = opt.get();
        McirStudentRow row = evaluateSingleStudentMcir(ds, studentId, s.sisId(), s.first(), s.last(), s.dob(), s.grade(), s.schoolId(), s.schoolName(), year);
        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        MERGE dbo.health_mcir_statuses WITH (HOLDLOCK) AS tgt
                        USING (SELECT ? AS student_id, ? AS school_year_id) AS src
                           ON tgt.student_id = src.student_id AND tgt.school_year_id = src.school_year_id
                        WHEN MATCHED AND tgt.status_source <> N'mcir_import' THEN
                            UPDATE SET school_id = ?, reportable_cohort = ?, mcir_status = ?,
                                       missing_vaccines_json = ?, updated_at = SYSUTCDATETIME()
                        WHEN NOT MATCHED THEN
                            INSERT (student_id, school_id, school_year_id, reportable_cohort, mcir_status, status_source, missing_vaccines_json)
                            VALUES (?, ?, ?, ?, ?, N'local_eval', ?);
                        """)) {
                    String missingJson = JSON.writeValueAsString(row.missingVaccines());
                    ps.setLong(1, studentId);
                    ps.setLong(2, year.id());
                    ps.setLong(3, s.schoolId());
                    ps.setString(4, row.reportableCohort());
                    ps.setString(5, row.effectiveStatus());
                    ps.setString(6, missingJson);
                    ps.setLong(7, studentId);
                    ps.setLong(8, s.schoolId());
                    ps.setLong(9, year.id());
                    ps.setString(10, row.reportableCohort());
                    ps.setString(11, row.effectiveStatus());
                    ps.setString(12, missingJson);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to refresh MCIR status", e);
        }
    }

    private void upsertAuthoritativeMcirStatus(
            DataSource ds, long userId, long studentId, long schoolYearId, long batchId,
            String mcirStudentId, String reportedStatus, LocalDate provisionalDueOn, List<String> missingVaccines) {
        long schoolId = studentSchoolId(ds, studentId);
        SchoolYearInfo year = currentSchoolYear(ds);
        JdbcClient jdbc = JdbcClient.create(ds);
        String grade = jdbc.sql("SELECT grade_level FROM dbo.students WHERE id = ?")
                .param(studentId).query(String.class).optional().orElse("");
        LocalDate earliest = jdbc.sql("SELECT MIN(start_date) FROM dbo.enrollments WHERE student_id = ?")
                .param(studentId).query(LocalDate.class).optional().orElse(null);
        boolean hadPriorDk = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.enrollments
                        WHERE student_id = ? AND school_year_id < ?
                          AND UPPER(ISNULL(grade_level, N'')) IN (N'DK', N'Y5', N'TK')
                        """).params(studentId, schoolYearId).query(Integer.class).single() > 0;
        String priorDkStatus = jdbc.sql("""
                        SELECT TOP (1) mcir_status FROM dbo.health_mcir_statuses
                        WHERE student_id = ? AND school_year_id < ? ORDER BY school_year_id DESC
                        """).params(studentId, schoolYearId).query(String.class).optional().orElse(null);
        CohortClassification cohort = requireImmPack().classifyStudent(
                new CohortInput(grade, earliest, year.startYear(), hadPriorDk, priorDkStatus));
        String missingJson = JSON.writeValueAsString(missingVaccines == null ? List.of() : missingVaccines);

        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        MERGE dbo.health_mcir_statuses WITH (HOLDLOCK) AS tgt
                        USING (SELECT ? AS student_id, ? AS school_year_id) AS src
                           ON tgt.student_id = src.student_id AND tgt.school_year_id = src.school_year_id
                        WHEN MATCHED THEN
                            UPDATE SET school_id = ?, reportable_cohort = ?, mcir_student_id = COALESCE(?, tgt.mcir_student_id),
                                       mcir_status = ?, status_source = N'mcir_import',
                                       provisional_next_due_on = ?, missing_vaccines_json = ?,
                                       last_reconciled_batch_id = ?, last_reconciled_at = SYSUTCDATETIME(),
                                       local_changes_since_sync = 0, updated_at = SYSUTCDATETIME()
                        WHEN NOT MATCHED THEN
                            INSERT (student_id, school_id, school_year_id, reportable_cohort, mcir_student_id,
                                    mcir_status, status_source, provisional_next_due_on, missing_vaccines_json,
                                    last_reconciled_batch_id, last_reconciled_at, local_changes_since_sync)
                            VALUES (?, ?, ?, ?, ?, ?, N'mcir_import', ?, ?, ?, SYSUTCDATETIME(), 0);
                        """)) {
                    ps.setLong(1, studentId);
                    ps.setLong(2, schoolYearId);
                    ps.setLong(3, schoolId);
                    ps.setString(4, cohort.dbValue());
                    setNullableString(ps, 5, trimToNull(mcirStudentId, 64));
                    ps.setString(6, reportedStatus);
                    setNullableDate(ps, 7, provisionalDueOn);
                    ps.setString(8, missingJson);
                    ps.setLong(9, batchId);
                    ps.setLong(10, studentId);
                    ps.setLong(11, schoolId);
                    ps.setLong(12, schoolYearId);
                    ps.setString(13, cohort.dbValue());
                    setNullableString(ps, 14, trimToNull(mcirStudentId, 64));
                    ps.setString(15, reportedStatus);
                    setNullableDate(ps, 16, provisionalDueOn);
                    ps.setString(17, missingJson);
                    ps.setLong(18, batchId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to upsert authoritative MCIR status", e);
        }
    }

    private List<Long> matchStudentDeterministic(
            JdbcClient jdbc, DeskAccess desk, Long schoolId, ImportedRegistryRow row) {
        List<Object> params = new ArrayList<>();
        String scopeSql = schoolScopeClause("school_id", desk, params)
                + (schoolId != null && schoolId > 0 ? " AND school_id = ?" : "");
        if (schoolId != null && schoolId > 0) params.add(schoolId);

        // Pass 1: exact sis_id or state_student_id (+ optional DOB verification).
        if (row.rawStudentIdentifier() != null) {
            List<Object> p1 = new ArrayList<>();
            p1.add(row.rawStudentIdentifier());
            p1.add(row.rawStudentIdentifier());
            StringBuilder q = new StringBuilder("SELECT id FROM dbo.students WHERE (sis_id = ? OR state_student_id = ?)");
            if (row.rawBirthDate() != null) {
                q.append(" AND (birth_date IS NULL OR birth_date = ?)");
                p1.add(row.rawBirthDate());
            }
            q.append(scopeSql);
            p1.addAll(params);
            List<Long> found = jdbc.sql(q.toString()).params(p1).query(Long.class).list();
            if (!found.isEmpty()) return found;
        }
        // Pass 2: normalized last_name + first_name + exact birth_date.
        if (row.rawLastName() != null && row.rawFirstName() != null && row.rawBirthDate() != null) {
            List<Object> p2 = new ArrayList<>();
            p2.add(row.rawLastName());
            p2.add(row.rawFirstName());
            p2.add(row.rawBirthDate());
            p2.addAll(params);
            return jdbc.sql("SELECT id FROM dbo.students WHERE last_name = ? AND first_name = ? AND birth_date = ?" + scopeSql)
                    .params(p2).query(Long.class).list();
        }
        return List.of();
    }

    private List<ReconciliationExceptionRow> listReconciliationExceptions(
            DataSource ds, DeskAccess desk, Long schoolIdFilter) {
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (100) r.id, r.batch_id, r.line_number, r.raw_student_identifier,
                       r.raw_last_name, r.raw_first_name, r.raw_birth_date, r.reported_status,
                       r.provisional_due_on, r.match_status
                FROM dbo.health_mcir_batch_rows AS r
                JOIN dbo.health_mcir_batches AS b ON b.id = r.batch_id
                WHERE r.match_status IN (N'unmatched', N'ambiguous')
                """);
        if (!desk.districtWide()) {
            sql.append(" AND (b.school_id IS NULL");
            for (Long sid : desk.schoolIds()) {
                sql.append(" OR b.school_id = ?");
                params.add(sid);
            }
            sql.append(')');
        }
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND (b.school_id IS NULL OR b.school_id = ?)");
            params.add(schoolIdFilter);
        }
        sql.append(" ORDER BY r.id DESC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query((rs, n) -> {
            Date dob = rs.getDate("raw_birth_date");
            Date due = rs.getDate("provisional_due_on");
            return new ReconciliationExceptionRow(
                    rs.getLong("id"), rs.getLong("batch_id"), rs.getInt("line_number"),
                    rs.getString("raw_student_identifier"), rs.getString("raw_last_name"),
                    rs.getString("raw_first_name"), dob != null ? dob.toLocalDate() : null,
                    rs.getString("reported_status"), due != null ? due.toLocalDate() : null,
                    rs.getString("match_status"));
        }).list();
    }

    private static boolean matchesCohortFilter(CohortClassification cohort, LocalComplianceAssessment eval, String filter) {
        if (filter == null || filter.isBlank() || "reportable".equalsIgnoreCase(filter)) {
            return cohort.isReportable();
        }
        return switch (filter.toLowerCase(Locale.ROOT)) {
            case "all" -> true;
            case "kindergarten_entry", "k" -> cohort == CohortClassification.KINDERGARTEN_ENTRY;
            case "grade_7", "7" -> cohort == CohortClassification.GRADE_7;
            case "new_entrant_fall" -> cohort == CohortClassification.NEW_ENTRANT_FALL;
            case "new_entrant_winter" -> cohort == CohortClassification.NEW_ENTRANT_WINTER;
            case "provisional" -> cohort.isReportable() && "provisional".equals(eval.effectiveStatus());
            case "incomplete" -> cohort.isReportable() && "incomplete".equals(eval.effectiveStatus());
            case "non_compliant" -> cohort.isReportable()
                    && ("incomplete".equals(eval.effectiveStatus()) || "provisional".equals(eval.effectiveStatus()));
            case "uncertified_waivers" -> eval.flags().contains("UNCERTIFIED_WAIVER");
            default -> cohort.isReportable();
        };
    }

    private List<DoseRecord> loadDosesForStudent(DataSource ds, long studentId) {
        return JdbcClient.create(ds)
                .sql("SELECT cvx_code, vaccine_group, administered_on, disease_history_verified FROM dbo.health_immunization_doses WHERE student_id = ? AND voided_at IS NULL")
                .param(studentId)
                .query((rs, n) -> new DoseRecord(
                        rs.getString(1), rs.getString(2), rs.getDate(3).toLocalDate(), rs.getBoolean(4)))
                .list();
    }

    private List<ImmunizationDose> loadDoseDtos(DataSource ds, long studentId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, cvx_code, vaccine_group, administered_on, dose_number,
                               disease_history_verified, source, provider_name, notes
                        FROM dbo.health_immunization_doses
                        WHERE student_id = ? AND voided_at IS NULL
                        ORDER BY administered_on DESC, id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    int dn = rs.getInt("dose_number");
                    return new ImmunizationDose(
                            rs.getLong("id"), rs.getString("cvx_code"), rs.getString("vaccine_group"),
                            rs.getDate("administered_on").toLocalDate(), rs.wasNull() ? null : dn,
                            rs.getBoolean("disease_history_verified"), rs.getString("source"),
                            rs.getString("provider_name"), rs.getString("notes"));
                }).list();
    }

    private List<WaiverRecord> loadWaiversForStudent(DataSource ds, long studentId, long schoolYearId) {
        return loadWaiverDtos(ds, studentId, schoolYearId).stream().map(w -> new WaiverRecord(
                w.waiverType(), w.exemptedGroups(), w.lhdCertified(), w.lhdJurisdictionCode(),
                w.lhdCertifiedOn(), w.physicianName(), w.permanent(), w.effectiveOn(), w.expiresOn(),
                w.cohortMilestone())).toList();
    }

    private List<ImmunizationWaiver> loadWaiverDtos(DataSource ds, long studentId, long schoolYearId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, waiver_type, exempted_vaccine_groups_json, lhd_certified, lhd_jurisdiction_code,
                               lhd_certified_on, lhd_certificate_number, physician_name, physician_license,
                               is_permanent, effective_on, expires_on, cohort_milestone
                        FROM dbo.health_immunization_waivers
                        WHERE student_id = ? AND school_year_id = ? AND revoked_at IS NULL
                        ORDER BY id DESC
                        """)
                .params(studentId, schoolYearId)
                .query((rs, n) -> {
                    Date lhdDate = rs.getDate("lhd_certified_on");
                    Date exp = rs.getDate("expires_on");
                    List<String> groups = JSON.readValue(rs.getString("exempted_vaccine_groups_json"), STRING_LIST);
                    return new ImmunizationWaiver(
                            rs.getLong("id"), rs.getString("waiver_type"), groups,
                            rs.getBoolean("lhd_certified"), rs.getString("lhd_jurisdiction_code"),
                            lhdDate != null ? lhdDate.toLocalDate() : null, rs.getString("physician_name"),
                            rs.getBoolean("is_permanent"), rs.getDate("effective_on").toLocalDate(),
                            exp != null ? exp.toLocalDate() : null, rs.getString("cohort_milestone"),
                            rs.getString("physician_license"), rs.getString("lhd_certificate_number"));
                }).list();
    }

    private List<ScreeningRecord> loadScreeningRecordsForStudent(DataSource ds, long studentId, long schoolYearId) {
        return JdbcClient.create(ds)
                .sql("SELECT screening_type, screened_on, result, koha_treatment_class FROM dbo.health_screenings WHERE student_id = ? AND school_year_id = ?")
                .params(studentId, schoolYearId)
                .query((rs, n) -> {
                    Date d = rs.getDate("screened_on");
                    return new ScreeningRecord(rs.getString(1), d != null ? d.toLocalDate() : null, rs.getString(3), rs.getString(4));
                }).list();
    }

    private long recordMcirBatch(
            DataSource ds, long userId, Long schoolId, long yearId, String direction, String format,
            String fileName, String sha256, int rowCount, int matched, int exceptions) {
        try {
            return new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.health_mcir_batches (
                            school_id, school_year_id, direction, format_code, report_window,
                            file_name, file_sha256, row_count, matched_count, exception_count, created_by_user_id
                        )
                        VALUES (?, ?, ?, ?, N'ad_hoc', ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    if (schoolId == null || schoolId <= 0) ps.setNull(1, Types.BIGINT);
                    else ps.setLong(1, schoolId);
                    ps.setLong(2, yearId);
                    ps.setString(3, direction);
                    ps.setString(4, format);
                    ps.setString(5, fileName);
                    ps.setString(6, sha256);
                    ps.setInt(7, rowCount);
                    ps.setInt(8, matched);
                    ps.setInt(9, exceptions);
                    ps.setLong(10, userId);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to log MCIR batch", e);
        }
    }

    private static void markLocalChangesDirty(java.sql.Connection conn, long studentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE dbo.health_mcir_statuses SET local_changes_since_sync = 1, updated_at = SYSUTCDATETIME() WHERE student_id = ? AND status_source = N'mcir_import'")) {
            ps.setLong(1, studentId);
            ps.executeUpdate();
        }
    }

    private DeskAccess requireImmunizationAccess(DataSource ds, long userId) {
        DeskAccess desk = access.deskAccessFor(ds, userId);
        if (!desk.moduleEnabled() || !desk.canManageImmunizations()) {
            throw new SecurityException("Not authorized to access immunizations and MCIR compliance");
        }
        return desk;
    }

    private ImmunizationCompliancePack requireImmPack() {
        return statePack.immunizationPack()
                .orElseThrow(() -> new IllegalStateException("Active state compliance pack does not define immunization rules."));
    }

    private record SchoolYearInfo(long id, String name, int startYear) {}

    private static SchoolYearInfo currentSchoolYear(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id, name, YEAR(starts_on) AS start_yr FROM dbo.school_years ORDER BY is_current DESC, ends_on DESC, id DESC")
                .query((rs, n) -> new SchoolYearInfo(rs.getLong("id"), rs.getString("name"), rs.getInt("start_yr")))
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year configured."));
    }

    private record SettingsInfo(int nov1Bps, int feb1Bps) {}

    private static SettingsInfo loadSettings(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT mcir_nov1_threshold_bps, mcir_feb1_threshold_bps FROM dbo.health_district_settings WHERE id = 1")
                .query((rs, n) -> new SettingsInfo(rs.getInt(1), rs.getInt(2)))
                .optional()
                .orElse(new SettingsInfo(9000, 9500));
    }

    private static long studentSchoolId(DataSource ds, long studentId) {
        return JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
    }

    private static SafetyAlert mapAlert(ResultSet rs, int rowNum) throws SQLException {
        Date rev = rs.getDate("review_due_on");
        return new SafetyAlert(
                rs.getLong("id"), rs.getLong("student_id"), rs.getLong("school_id"),
                rs.getString("alert_category"), rs.getString("severity"),
                rs.getString("chip_label"), rs.getString("compact_chip_label"),
                rs.getString("action_summary"), rs.getString("rescue_med_location"),
                rs.getBoolean("applies_to_host_schools"), rs.getBoolean("active"),
                rev != null ? rev.toLocalDate() : null);
    }

    private static ScreeningEntry mapScreening(ResultSet rs, int rowNum) throws SQLException {
        Date scr = rs.getDate("screened_on");
        return new ScreeningEntry(
                rs.getLong("id"), rs.getLong("student_id"), rs.getString("sis_id"),
                rs.getString("first_name"), rs.getString("last_name"), rs.getString("grade_level"),
                rs.getString("school_name"), rs.getString("screening_type"),
                scr != null ? scr.toLocalDate() : null, rs.getString("result"),
                rs.getString("koha_treatment_class"), rs.getString("provider_type"),
                rs.getString("provider_name"), rs.getString("notes"));
    }

    private static String schoolScopeClause(String col, DeskAccess desk, List<Object> params) {
        if (desk.districtWide()) return "";
        if (desk.schoolIds().isEmpty()) return " AND 1 = 0";
        StringBuilder sb = new StringBuilder(" AND ").append(col).append(" IN (");
        int i = 0;
        for (Long sid : desk.schoolIds()) {
            if (i++ > 0) sb.append(", ");
            sb.append('?');
            params.add(sid);
        }
        sb.append(')');
        return sb.toString();
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) return rs.getLong(1);
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) ps.setNull(idx, Types.NVARCHAR);
        else ps.setString(idx, value);
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate value) throws SQLException {
        if (value == null) ps.setNull(idx, Types.DATE);
        else ps.setDate(idx, Date.valueOf(value));
    }

    private static String requireIn(String val, Set<String> allowed, String field) {
        String clean = val == null ? "" : val.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(clean)) {
            throw new IllegalArgumentException(field + " is invalid: " + val);
        }
        return clean;
    }

    private static String requireTrim(String raw, String field, int max) {
        String s = trimToNull(raw, max);
        if (s == null) throw new IllegalArgumentException(field + " is required.");
        return s;
    }

    private static String trimOr(String raw, String fallback, int max) {
        String s = trimToNull(raw, max);
        return s != null ? s : fallback;
    }

    private static String trimToNull(String raw, int max) {
        if (raw == null) return null;
        String t = raw.trim();
        if (t.isEmpty()) return null;
        return t.length() > max ? t.substring(0, max) : t;
    }
}
