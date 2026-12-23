package org.hydrogen.domain.migration;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.domain.migration.MigrationModels.AppliedKeyEntry;
import org.hydrogen.domain.migration.MigrationModels.LoadRowOutcome;
import org.hydrogen.domain.migration.MigrationModels.StagedRowRecord;
import org.hydrogen.migrate.historical.DisciplineHealthAssessmentSpecs;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.hydrogen.migrate.historical.HistoricalRowSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Historical ETL loader covering both {@link HistoricalDomain#HEALTH_IMMUNIZATION}
 * ({@code dbo.health_immunization_doses} + {@code dbo.health_immunization_waivers}, {@code V017}/{@code V070})
 * and {@link HistoricalDomain#HEALTH_ALERT} (Tier-1 life-safety {@code dbo.health_alerts},
 * {@code V017}/{@code V022}/{@code V026}).
 *
 * <p><b>Tier-3 Clinical Note Boundary:</b> This loader NEVER writes to {@code dbo.health_clinical_notes} and
 * defensively rejects any payload carrying a banned clinical-note, diagnosis, or chart column.
 */
public class HistoricalHealthEtlLoader implements HistoricalDomainLoader {

    public static final String TABLE_IMMUNIZATION_DOSES = "dbo.health_immunization_doses";
    public static final String TABLE_IMMUNIZATION_WAIVERS = "dbo.health_immunization_waivers";
    public static final String TABLE_HEALTH_ALERTS = "dbo.health_alerts";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HistoricalDomain domain;
    private final HistoricalRowSpec rowSpec;

    private HistoricalHealthEtlLoader(HistoricalDomain domain, HistoricalRowSpec rowSpec) {
        this.domain = Objects.requireNonNull(domain, "domain");
        this.rowSpec = Objects.requireNonNull(rowSpec, "rowSpec");
    }

    /** Creates the loader for {@link HistoricalDomain#HEALTH_IMMUNIZATION}. */
    public static HistoricalHealthEtlLoader immunizationLoader() {
        return new HistoricalHealthEtlLoader(
                HistoricalDomain.HEALTH_IMMUNIZATION,
                DisciplineHealthAssessmentSpecs.healthImmunizationSpec());
    }

    /** Creates the loader for {@link HistoricalDomain#HEALTH_ALERT}. */
    public static HistoricalHealthEtlLoader alertLoader() {
        return new HistoricalHealthEtlLoader(
                HistoricalDomain.HEALTH_ALERT,
                DisciplineHealthAssessmentSpecs.healthAlertSpec());
    }

    /** Returns both health domain loaders (immunizations/waivers and Tier-1 life-safety alerts). */
    public static List<HistoricalDomainLoader> allLoaders() {
        return List.of(immunizationLoader(), alertLoader());
    }

    @Override
    public HistoricalDomain domain() {
        return domain;
    }

    @Override
    public HistoricalRowSpec rowSpec() {
        return rowSpec;
    }

    @Override
    public LoadRowOutcome applyRow(
            Connection conn,
            long actorUserId,
            long batchId,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(row, "row");
        Objects.requireNonNull(recorder, "recorder");

        guardNoTier3ClinicalColumns(row);

        if (domain == HistoricalDomain.HEALTH_IMMUNIZATION) {
            String recordType = row.field("record_type").toLowerCase(Locale.ROOT);
            return switch (recordType) {
                case "dose" -> applyImmunizationDose(conn, actorUserId, row, recorder);
                case "waiver" -> applyImmunizationWaiver(conn, actorUserId, row, recorder);
                default -> throw new IllegalStateException(
                        "Unsupported immunization record_type on staged row line " + row.sourceLine());
            };
        }

        if (domain == HistoricalDomain.HEALTH_ALERT) {
            return applyHealthAlert(conn, actorUserId, row, recorder);
        }

        throw new IllegalStateException("Unsupported health migration domain: " + domain.code());
    }

    @Override
    public void rollbackAppliedKey(Connection conn, long actorUserId, AppliedKeyEntry key) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(key, "key");

        if (domain == HistoricalDomain.HEALTH_IMMUNIZATION) {
            switch (key.targetTable()) {
                case TABLE_IMMUNIZATION_DOSES -> rollbackImmunizationDose(conn, key);
                case TABLE_IMMUNIZATION_WAIVERS -> rollbackImmunizationWaiver(conn, key);
                default -> throw new IllegalArgumentException(
                        "Unsupported target table for health immunization rollback: " + key.targetTable());
            }
            return;
        }

        if (domain == HistoricalDomain.HEALTH_ALERT) {
            if (!TABLE_HEALTH_ALERTS.equals(key.targetTable())) {
                throw new IllegalArgumentException(
                        "Unsupported target table for health alert rollback: " + key.targetTable());
            }
            rollbackHealthAlert(conn, key);
            return;
        }

        throw new IllegalStateException("Unsupported health migration domain: " + domain.code());
    }

    // ---- 1. Immunization Doses (dbo.health_immunization_doses) -----------------------------------------

    private LoadRowOutcome applyImmunizationDose(
            Connection conn,
            long actorUserId,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException {
        StudentRef student = resolveStudent(conn, row);
        String cvxCode = row.field("cvx_code").toUpperCase(Locale.ROOT);
        String vaccineGroup = row.field("vaccine_group").toUpperCase(Locale.ROOT);
        LocalDate administeredOn = parseRequiredDate(row, "administered_on");
        Integer doseNumber = parseOptionalInt(row.field("dose_number"));
        boolean diseaseHistoryVerified = parseBoolDefault(row.field("disease_history_verified"), false);
        String source = row.field("source").isEmpty()
                ? "transfer_record"
                : row.field("source").toLowerCase(Locale.ROOT);
        String providerName = emptyToNull(row.field("provider_name"));
        String lotNumber = emptyToNull(row.field("lot_number"));
        String notes = emptyToNull(row.field("notes"));

        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id, vaccine_group, dose_number, disease_history_verified,
                       source, provider_name, lot_number, notes
                FROM dbo.health_immunization_doses
                WHERE student_id = ?
                  AND cvx_code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND administered_on = ?
                  AND voided_at IS NULL
                ORDER BY id ASC
                """)) {
            ps.setLong(1, student.studentId());
            ps.setString(2, cvxCode);
            ps.setDate(3, Date.valueOf(administeredOn));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long id = rs.getLong("id");
                    String priorGroup = rs.getString("vaccine_group");
                    Integer priorDoseNum = readNullableInt(rs, "dose_number");
                    boolean priorDisease = rs.getBoolean("disease_history_verified");
                    String priorSource = rs.getString("source");
                    String priorProvider = rs.getString("provider_name");
                    String priorLot = rs.getString("lot_number");
                    String priorNotes = rs.getString("notes");

                    boolean unchanged = equalsIgnoreCase(priorGroup, vaccineGroup)
                            && Objects.equals(priorDoseNum, doseNumber)
                            && priorDisease == diseaseHistoryVerified
                            && equalsIgnoreCase(priorSource, source)
                            && Objects.equals(priorProvider, providerName)
                            && Objects.equals(priorLot, lotNumber)
                            && Objects.equals(priorNotes, notes);
                    if (unchanged) {
                        return LoadRowOutcome.SKIPPED;
                    }

                    Map<String, Object> prior = new LinkedHashMap<>();
                    prior.put("vaccine_group", priorGroup);
                    prior.put("dose_number", priorDoseNum);
                    prior.put("disease_history_verified", priorDisease);
                    prior.put("source", priorSource);
                    prior.put("provider_name", priorProvider);
                    prior.put("lot_number", priorLot);
                    prior.put("notes", priorNotes);
                    String priorJson = JSON.writeValueAsString(prior);

                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.health_immunization_doses
                            SET vaccine_group = ?,
                                dose_number = ?,
                                disease_history_verified = ?,
                                source = ?,
                                provider_name = ?,
                                lot_number = ?,
                                notes = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        upd.setString(1, vaccineGroup);
                        setNullableTinyInt(upd, 2, doseNumber);
                        upd.setBoolean(3, diseaseHistoryVerified);
                        upd.setString(4, source);
                        setNullableString(upd, 5, providerName);
                        setNullableString(upd, 6, lotNumber);
                        setNullableString(upd, 7, notes);
                        upd.setLong(8, id);
                        upd.executeUpdate();
                    }

                    recorder.recordUpdate(row.id(), TABLE_IMMUNIZATION_DOSES, id, priorJson);
                    return LoadRowOutcome.UPDATED;
                }
            }
        }

        long insertedId = insertReturningId(conn, """
                SET NOCOUNT ON;
                INSERT INTO dbo.health_immunization_doses (
                    student_id, cvx_code, vaccine_group, administered_on, dose_number,
                    disease_history_verified, source, provider_name, lot_number, notes,
                    created_by_user_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, ps -> {
            ps.setLong(1, student.studentId());
            ps.setString(2, cvxCode);
            ps.setString(3, vaccineGroup);
            ps.setDate(4, Date.valueOf(administeredOn));
            setNullableTinyInt(ps, 5, doseNumber);
            ps.setBoolean(6, diseaseHistoryVerified);
            ps.setString(7, source);
            setNullableString(ps, 8, providerName);
            setNullableString(ps, 9, lotNumber);
            setNullableString(ps, 10, notes);
            ps.setLong(11, actorUserId);
        });
        recorder.recordInsert(row.id(), TABLE_IMMUNIZATION_DOSES, insertedId);
        return LoadRowOutcome.INSERTED;
    }

    private void rollbackImmunizationDose(Connection conn, AppliedKeyEntry key) throws SQLException {
        if (key.isInsert()) {
            deleteById(conn, "DELETE FROM dbo.health_immunization_doses WHERE id = ?", key.targetRecordId());
            return;
        }
        if (key.isUpdate()) {
            JsonNode snap = JSON.readTree(key.priorSnapshotJson());
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.health_immunization_doses
                    SET vaccine_group = ?,
                        dose_number = ?,
                        disease_history_verified = ?,
                        source = ?,
                        provider_name = ?,
                        lot_number = ?,
                        notes = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setString(1, snap.path("vaccine_group").asText());
                setNullableTinyInt(upd, 2, readNullableInt(snap, "dose_number"));
                upd.setBoolean(3, snap.path("disease_history_verified").asBoolean());
                upd.setString(4, snap.path("source").asText());
                setNullableString(upd, 5, readNullableText(snap, "provider_name"));
                setNullableString(upd, 6, readNullableText(snap, "lot_number"));
                setNullableString(upd, 7, readNullableText(snap, "notes"));
                upd.setLong(8, key.targetRecordId());
                upd.executeUpdate();
            }
        }
    }

    // ---- 2. Immunization Waivers (dbo.health_immunization_waivers) -------------------------------------

    private LoadRowOutcome applyImmunizationWaiver(
            Connection conn,
            long actorUserId,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException {
        StudentRef student = resolveStudent(conn, row);
        LocalDate effectiveOn = parseRequiredDate(row, "effective_on");
        long schoolYearId = resolveSchoolYearId(conn, row, effectiveOn);
        String waiverType = row.field("waiver_type").toLowerCase(Locale.ROOT);
        String groupsJson = row.field("exempted_vaccine_groups_json");
        if (groupsJson.isEmpty()) {
            groupsJson = row.field("exempted_vaccine_groups");
        }
        boolean lhdCertified = parseBoolDefault(row.field("lhd_certified"), false);
        String lhdJurisdiction = emptyToNull(row.field("lhd_jurisdiction_code"));
        LocalDate lhdCertifiedOn = parseOptionalDate(row.field("lhd_certified_on"));
        String lhdCertNumber = emptyToNull(row.field("lhd_certificate_number"));
        String physicianName = emptyToNull(row.field("physician_name"));
        String physicianLicense = emptyToNull(row.field("physician_license"));
        boolean isPermanent = parseBoolDefault(row.field("is_permanent"), false);
        LocalDate expiresOn = parseOptionalDate(row.field("expires_on"));
        String cohortMilestone = row.field("cohort_milestone").isEmpty()
                ? "kindergarten"
                : row.field("cohort_milestone").toLowerCase(Locale.ROOT);

        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id, exempted_vaccine_groups_json, lhd_certified, lhd_jurisdiction_code,
                       lhd_certified_on, lhd_certificate_number, physician_name, physician_license,
                       is_permanent, effective_on, expires_on, cohort_milestone
                FROM dbo.health_immunization_waivers
                WHERE student_id = ?
                  AND school_year_id = ?
                  AND waiver_type COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND revoked_at IS NULL
                ORDER BY id ASC
                """)) {
            ps.setLong(1, student.studentId());
            ps.setLong(2, schoolYearId);
            ps.setString(3, waiverType);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long id = rs.getLong("id");
                    String priorGroupsJson = rs.getString("exempted_vaccine_groups_json");
                    boolean priorLhd = rs.getBoolean("lhd_certified");
                    String priorJurisdiction = rs.getString("lhd_jurisdiction_code");
                    LocalDate priorCertifiedOn = readDate(rs, "lhd_certified_on");
                    String priorCertNum = rs.getString("lhd_certificate_number");
                    String priorPhysician = rs.getString("physician_name");
                    String priorLicense = rs.getString("physician_license");
                    boolean priorPermanent = rs.getBoolean("is_permanent");
                    LocalDate priorEffectiveOn = readDate(rs, "effective_on");
                    LocalDate priorExpiresOn = readDate(rs, "expires_on");
                    String priorMilestone = rs.getString("cohort_milestone");

                    boolean unchanged = Objects.equals(priorGroupsJson, groupsJson)
                            && priorLhd == lhdCertified
                            && Objects.equals(priorJurisdiction, lhdJurisdiction)
                            && Objects.equals(priorCertifiedOn, lhdCertifiedOn)
                            && Objects.equals(priorCertNum, lhdCertNumber)
                            && Objects.equals(priorPhysician, physicianName)
                            && Objects.equals(priorLicense, physicianLicense)
                            && priorPermanent == isPermanent
                            && Objects.equals(priorEffectiveOn, effectiveOn)
                            && Objects.equals(priorExpiresOn, expiresOn)
                            && equalsIgnoreCase(priorMilestone, cohortMilestone);
                    if (unchanged) {
                        return LoadRowOutcome.SKIPPED;
                    }

                    Map<String, Object> prior = new LinkedHashMap<>();
                    prior.put("exempted_vaccine_groups_json", priorGroupsJson);
                    prior.put("lhd_certified", priorLhd);
                    prior.put("lhd_jurisdiction_code", priorJurisdiction);
                    prior.put("lhd_certified_on", priorCertifiedOn == null ? null : priorCertifiedOn.toString());
                    prior.put("lhd_certificate_number", priorCertNum);
                    prior.put("physician_name", priorPhysician);
                    prior.put("physician_license", priorLicense);
                    prior.put("is_permanent", priorPermanent);
                    prior.put("effective_on", priorEffectiveOn == null ? null : priorEffectiveOn.toString());
                    prior.put("expires_on", priorExpiresOn == null ? null : priorExpiresOn.toString());
                    prior.put("cohort_milestone", priorMilestone);
                    String priorJson = JSON.writeValueAsString(prior);

                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.health_immunization_waivers
                            SET exempted_vaccine_groups_json = ?,
                                lhd_certified = ?,
                                lhd_jurisdiction_code = ?,
                                lhd_certified_on = ?,
                                lhd_certificate_number = ?,
                                physician_name = ?,
                                physician_license = ?,
                                is_permanent = ?,
                                effective_on = ?,
                                expires_on = ?,
                                cohort_milestone = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        upd.setString(1, groupsJson);
                        upd.setBoolean(2, lhdCertified);
                        setNullableString(upd, 3, lhdJurisdiction);
                        setNullableDate(upd, 4, lhdCertifiedOn);
                        setNullableString(upd, 5, lhdCertNumber);
                        setNullableString(upd, 6, physicianName);
                        setNullableString(upd, 7, physicianLicense);
                        upd.setBoolean(8, isPermanent);
                        upd.setDate(9, Date.valueOf(effectiveOn));
                        setNullableDate(upd, 10, expiresOn);
                        upd.setString(11, cohortMilestone);
                        upd.setLong(12, id);
                        upd.executeUpdate();
                    }

                    recorder.recordUpdate(row.id(), TABLE_IMMUNIZATION_WAIVERS, id, priorJson);
                    return LoadRowOutcome.UPDATED;
                }
            }
        }

        final String finalGroupsJson = groupsJson;
        long insertedId = insertReturningId(conn, """
                SET NOCOUNT ON;
                INSERT INTO dbo.health_immunization_waivers (
                    student_id, school_year_id, waiver_type, exempted_vaccine_groups_json,
                    lhd_certified, lhd_jurisdiction_code, lhd_certified_on, lhd_certificate_number,
                    physician_name, physician_license, is_permanent, effective_on, expires_on,
                    cohort_milestone, recorded_by_user_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, ps -> {
            ps.setLong(1, student.studentId());
            ps.setLong(2, schoolYearId);
            ps.setString(3, waiverType);
            ps.setString(4, finalGroupsJson);
            ps.setBoolean(5, lhdCertified);
            setNullableString(ps, 6, lhdJurisdiction);
            setNullableDate(ps, 7, lhdCertifiedOn);
            setNullableString(ps, 8, lhdCertNumber);
            setNullableString(ps, 9, physicianName);
            setNullableString(ps, 10, physicianLicense);
            ps.setBoolean(11, isPermanent);
            ps.setDate(12, Date.valueOf(effectiveOn));
            setNullableDate(ps, 13, expiresOn);
            ps.setString(14, cohortMilestone);
            ps.setLong(15, actorUserId);
        });
        recorder.recordInsert(row.id(), TABLE_IMMUNIZATION_WAIVERS, insertedId);
        return LoadRowOutcome.INSERTED;
    }

    private void rollbackImmunizationWaiver(Connection conn, AppliedKeyEntry key) throws SQLException {
        if (key.isInsert()) {
            deleteById(conn, "DELETE FROM dbo.health_immunization_waivers WHERE id = ?", key.targetRecordId());
            return;
        }
        if (key.isUpdate()) {
            JsonNode snap = JSON.readTree(key.priorSnapshotJson());
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.health_immunization_waivers
                    SET exempted_vaccine_groups_json = ?,
                        lhd_certified = ?,
                        lhd_jurisdiction_code = ?,
                        lhd_certified_on = ?,
                        lhd_certificate_number = ?,
                        physician_name = ?,
                        physician_license = ?,
                        is_permanent = ?,
                        effective_on = ?,
                        expires_on = ?,
                        cohort_milestone = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setString(1, snap.path("exempted_vaccine_groups_json").asText());
                upd.setBoolean(2, snap.path("lhd_certified").asBoolean());
                setNullableString(upd, 3, readNullableText(snap, "lhd_jurisdiction_code"));
                setNullableDate(upd, 4, readNullableDate(snap, "lhd_certified_on"));
                setNullableString(upd, 5, readNullableText(snap, "lhd_certificate_number"));
                setNullableString(upd, 6, readNullableText(snap, "physician_name"));
                setNullableString(upd, 7, readNullableText(snap, "physician_license"));
                upd.setBoolean(8, snap.path("is_permanent").asBoolean());
                upd.setDate(9, Date.valueOf(LocalDate.parse(snap.path("effective_on").asText())));
                setNullableDate(upd, 10, readNullableDate(snap, "expires_on"));
                upd.setString(11, snap.path("cohort_milestone").asText());
                upd.setLong(12, key.targetRecordId());
                upd.executeUpdate();
            }
        }
    }

    // ---- 3. Tier-1 Life-Safety Health Alerts (dbo.health_alerts ONLY) ----------------------------------

    private LoadRowOutcome applyHealthAlert(
            Connection conn,
            long actorUserId,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException {
        StudentRef student = resolveStudent(conn, row);
        long schoolId = resolveSchoolId(conn, row, student.schoolId());
        String alertCategory = row.field("alert_category").toLowerCase(Locale.ROOT);
        String severity = row.field("severity").toLowerCase(Locale.ROOT);
        String chipLabel = row.field("chip_label");
        String compactChipLabel = row.field("compact_chip_label");
        if (compactChipLabel.isEmpty()) {
            compactChipLabel = chipLabel.length() <= 24 ? chipLabel : chipLabel.substring(0, 24);
        }
        String actionSummary = row.field("action_summary");
        String rescueMedLocation = emptyToNull(row.field("rescue_med_location"));
        boolean appliesToHost = parseBoolDefault(row.field("applies_to_host_schools"), true);
        boolean appliesToTransport = parseBoolDefault(row.field("applies_to_transportation"), false);
        boolean appliesToCafeteria = parseBoolDefault(
                row.field("applies_to_cafeteria"), "severe_allergy".equals(alertCategory));
        String allergenTagsJson = emptyToNull(row.field("allergen_tags_json"));
        boolean active = parseBoolDefault(row.field("active"), true);
        LocalDate effectiveOn = parseOptionalDate(row.field("effective_on"));
        LocalDate reviewDueOn = parseOptionalDate(row.field("review_due_on"));

        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id, school_id, severity, compact_chip_label, action_summary,
                       rescue_med_location, applies_to_host_schools, applies_to_transportation,
                       applies_to_cafeteria, allergen_tags_json, active, effective_on, review_due_on
                FROM dbo.health_alerts
                WHERE student_id = ?
                  AND alert_category COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND chip_label COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY id ASC
                """)) {
            ps.setLong(1, student.studentId());
            ps.setString(2, alertCategory);
            ps.setString(3, chipLabel);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long id = rs.getLong("id");
                    long priorSchoolId = rs.getLong("school_id");
                    String priorSeverity = rs.getString("severity");
                    String priorCompact = rs.getString("compact_chip_label");
                    String priorSummary = rs.getString("action_summary");
                    String priorRescueLoc = rs.getString("rescue_med_location");
                    boolean priorHost = rs.getBoolean("applies_to_host_schools");
                    boolean priorTransport = rs.getBoolean("applies_to_transportation");
                    boolean priorCafeteria = rs.getBoolean("applies_to_cafeteria");
                    String priorAllergens = rs.getString("allergen_tags_json");
                    boolean priorActive = rs.getBoolean("active");
                    LocalDate priorEffectiveOn = readDate(rs, "effective_on");
                    LocalDate priorReviewDueOn = readDate(rs, "review_due_on");

                    boolean unchanged = priorSchoolId == schoolId
                            && equalsIgnoreCase(priorSeverity, severity)
                            && Objects.equals(priorCompact, compactChipLabel)
                            && Objects.equals(priorSummary, actionSummary)
                            && Objects.equals(priorRescueLoc, rescueMedLocation)
                            && priorHost == appliesToHost
                            && priorTransport == appliesToTransport
                            && priorCafeteria == appliesToCafeteria
                            && Objects.equals(priorAllergens, allergenTagsJson)
                            && priorActive == active
                            && Objects.equals(priorEffectiveOn, effectiveOn)
                            && Objects.equals(priorReviewDueOn, reviewDueOn);
                    if (unchanged) {
                        return LoadRowOutcome.SKIPPED;
                    }

                    Map<String, Object> prior = new LinkedHashMap<>();
                    prior.put("school_id", priorSchoolId);
                    prior.put("severity", priorSeverity);
                    prior.put("compact_chip_label", priorCompact);
                    prior.put("action_summary", priorSummary);
                    prior.put("rescue_med_location", priorRescueLoc);
                    prior.put("applies_to_host_schools", priorHost);
                    prior.put("applies_to_transportation", priorTransport);
                    prior.put("applies_to_cafeteria", priorCafeteria);
                    prior.put("allergen_tags_json", priorAllergens);
                    prior.put("active", priorActive);
                    prior.put("effective_on", priorEffectiveOn == null ? null : priorEffectiveOn.toString());
                    prior.put("review_due_on", priorReviewDueOn == null ? null : priorReviewDueOn.toString());
                    String priorJson = JSON.writeValueAsString(prior);

                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.health_alerts
                            SET school_id = ?,
                                severity = ?,
                                compact_chip_label = ?,
                                action_summary = ?,
                                rescue_med_location = ?,
                                applies_to_host_schools = ?,
                                applies_to_transportation = ?,
                                applies_to_cafeteria = ?,
                                allergen_tags_json = ?,
                                active = ?,
                                effective_on = ?,
                                review_due_on = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        upd.setLong(1, schoolId);
                        upd.setString(2, severity);
                        upd.setString(3, compactChipLabel);
                        upd.setString(4, actionSummary);
                        setNullableString(upd, 5, rescueMedLocation);
                        upd.setBoolean(6, appliesToHost);
                        upd.setBoolean(7, appliesToTransport);
                        upd.setBoolean(8, appliesToCafeteria);
                        setNullableString(upd, 9, allergenTagsJson);
                        upd.setBoolean(10, active);
                        setNullableDate(upd, 11, effectiveOn);
                        setNullableDate(upd, 12, reviewDueOn);
                        upd.setLong(13, id);
                        upd.executeUpdate();
                    }

                    recorder.recordUpdate(row.id(), TABLE_HEALTH_ALERTS, id, priorJson);
                    return LoadRowOutcome.UPDATED;
                }
            }
        }

        final String finalCompactChipLabel = compactChipLabel;
        long insertedId = insertReturningId(conn, """
                SET NOCOUNT ON;
                INSERT INTO dbo.health_alerts (
                    student_id, school_id, alert_category, severity, chip_label, compact_chip_label,
                    action_summary, rescue_med_location, applies_to_host_schools,
                    applies_to_transportation, applies_to_cafeteria, allergen_tags_json,
                    active, effective_on, review_due_on, created_by_user_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, ps -> {
            ps.setLong(1, student.studentId());
            ps.setLong(2, schoolId);
            ps.setString(3, alertCategory);
            ps.setString(4, severity);
            ps.setString(5, chipLabel);
            ps.setString(6, finalCompactChipLabel);
            ps.setString(7, actionSummary);
            setNullableString(ps, 8, rescueMedLocation);
            ps.setBoolean(9, appliesToHost);
            ps.setBoolean(10, appliesToTransport);
            ps.setBoolean(11, appliesToCafeteria);
            setNullableString(ps, 12, allergenTagsJson);
            ps.setBoolean(13, active);
            setNullableDate(ps, 14, effectiveOn);
            setNullableDate(ps, 15, reviewDueOn);
            ps.setLong(16, actorUserId);
        });
        recorder.recordInsert(row.id(), TABLE_HEALTH_ALERTS, insertedId);
        return LoadRowOutcome.INSERTED;
    }

    private void rollbackHealthAlert(Connection conn, AppliedKeyEntry key) throws SQLException {
        if (key.isInsert()) {
            deleteById(conn, "DELETE FROM dbo.health_alerts WHERE id = ?", key.targetRecordId());
            return;
        }
        if (key.isUpdate()) {
            JsonNode snap = JSON.readTree(key.priorSnapshotJson());
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.health_alerts
                    SET school_id = ?,
                        severity = ?,
                        compact_chip_label = ?,
                        action_summary = ?,
                        rescue_med_location = ?,
                        applies_to_host_schools = ?,
                        applies_to_transportation = ?,
                        applies_to_cafeteria = ?,
                        allergen_tags_json = ?,
                        active = ?,
                        effective_on = ?,
                        review_due_on = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, snap.path("school_id").asLong());
                upd.setString(2, snap.path("severity").asText());
                upd.setString(3, snap.path("compact_chip_label").asText());
                upd.setString(4, snap.path("action_summary").asText());
                setNullableString(upd, 5, readNullableText(snap, "rescue_med_location"));
                upd.setBoolean(6, snap.path("applies_to_host_schools").asBoolean());
                upd.setBoolean(7, snap.path("applies_to_transportation").asBoolean());
                upd.setBoolean(8, snap.path("applies_to_cafeteria").asBoolean());
                setNullableString(upd, 9, readNullableText(snap, "allergen_tags_json"));
                upd.setBoolean(10, snap.path("active").asBoolean());
                setNullableDate(upd, 11, readNullableDate(snap, "effective_on"));
                setNullableDate(upd, 12, readNullableDate(snap, "review_due_on"));
                upd.setLong(13, key.targetRecordId());
                upd.executeUpdate();
            }
        }
    }

    // ---- Shared Defensive & JDBC Helpers ---------------------------------------------------------------

    private static void guardNoTier3ClinicalColumns(StagedRowRecord row) {
        for (String key : row.payload().keySet()) {
            String normalized = key == null ? "" : key.strip().toLowerCase(Locale.ROOT);
            if (DisciplineHealthAssessmentSpecs.HEALTH_BANNED_CLINICAL_COLUMNS.contains(normalized)) {
                throw new IllegalArgumentException(
                        "Refusing Tier-3 clinical note column during health historical ETL: " + normalized);
            }
        }
    }

    private record StudentRef(long studentId, long schoolId) {}

    @FunctionalInterface
    private interface SqlBinder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    private static StudentRef resolveStudent(Connection conn, StagedRowRecord row) throws SQLException {
        String sisId = row.field("student_sis_id");
        if (sisId.isEmpty() && row.studentSisId() != null) {
            sisId = row.studentSisId().strip();
        }
        if (sisId.isEmpty()) {
            throw new IllegalStateException("Missing student_sis_id on staged row line " + row.sourceLine());
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, school_id
                FROM dbo.students
                WHERE sis_id COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                """)) {
            ps.setString(1, sisId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new StudentRef(rs.getLong("id"), rs.getLong("school_id"));
                }
            }
        }
        throw new IllegalStateException("Unknown student_sis_id on staged row line " + row.sourceLine());
    }

    private static long resolveSchoolId(Connection conn, StagedRowRecord row, long defaultSchoolId)
            throws SQLException {
        String schoolCode = row.field("school_code");
        if (schoolCode.isEmpty()) {
            return defaultSchoolId;
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.schools
                WHERE state_school_code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                   OR name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY id ASC
                """)) {
            ps.setString(1, schoolCode);
            ps.setString(2, schoolCode);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong("id");
                }
            }
        }
        throw new IllegalStateException("Unknown school_code on staged row line " + row.sourceLine());
    }

    private static long resolveSchoolYearId(Connection conn, StagedRowRecord row, LocalDate referenceDate)
            throws SQLException {
        String schoolYear = row.field("school_year");
        if (!schoolYear.isEmpty()) {
            String alt = alternateSchoolYearForm(schoolYear);
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT TOP (1) id
                    FROM dbo.school_years
                    WHERE name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                       OR name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                    ORDER BY id ASC
                    """)) {
                ps.setString(1, schoolYear);
                ps.setString(2, alt);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getLong("id");
                    }
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.school_years
                WHERE ? BETWEEN starts_on AND ends_on
                ORDER BY starts_on DESC, id DESC
                """)) {
            ps.setDate(1, Date.valueOf(referenceDate));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong("id");
                }
            }
        }
        throw new IllegalStateException("Unable to resolve school_year on staged row line " + row.sourceLine());
    }

    private static String alternateSchoolYearForm(String schoolYear) {
        if (schoolYear.length() == 9 && schoolYear.charAt(4) == '-') {
            return schoolYear.substring(0, 5) + schoolYear.substring(7, 9);
        }
        if (schoolYear.length() == 7 && schoolYear.charAt(4) == '-') {
            int start = Integer.parseInt(schoolYear.substring(0, 4));
            return start + "-" + (start + 1);
        }
        return schoolYear;
    }

    private static long insertReturningId(Connection conn, String sql, SqlBinder binder) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            binder.bind(ps);
            boolean hasResult = ps.execute();
            while (!hasResult && ps.getUpdateCount() != -1) {
                hasResult = ps.getMoreResults();
            }
            if (!hasResult) {
                throw new SQLException("Expected generated SCOPE_IDENTITY() result set");
            }
            try (ResultSet rs = ps.getResultSet()) {
                if (!rs.next()) {
                    throw new SQLException("Empty generated SCOPE_IDENTITY() result set");
                }
                return rs.getLong(1);
            }
        }
    }

    private static void deleteById(Connection conn, String sql, long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            ps.executeUpdate();
        }
    }

    private static LocalDate parseRequiredDate(StagedRowRecord row, String field) {
        return HistoricalRowSpec.parseDate(row.field(field))
                .orElseThrow(() -> new IllegalStateException(
                        "Invalid " + field + " on staged row line " + row.sourceLine()));
    }

    private static LocalDate parseOptionalDate(String raw) {
        return HistoricalRowSpec.parseDate(raw).orElse(null);
    }

    private static Integer parseOptionalInt(String raw) {
        return HistoricalRowSpec.parseInt(raw).orElse(null);
    }

    private static boolean parseBoolDefault(String raw, boolean defaultValue) {
        return HistoricalRowSpec.parseBoolean(raw).orElse(defaultValue);
    }

    private static LocalDate readDate(ResultSet rs, String column) throws SQLException {
        Date d = rs.getDate(column);
        return d == null ? null : d.toLocalDate();
    }

    private static Integer readNullableInt(ResultSet rs, String column) throws SQLException {
        int val = rs.getInt(column);
        return rs.wasNull() ? null : val;
    }

    private static Integer readNullableInt(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child == null || child.isNull() || child.isMissingNode()) ? null : child.asInt();
    }

    private static String readNullableText(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child == null || child.isNull() || child.isMissingNode()) ? null : child.asText();
    }

    private static LocalDate readNullableDate(JsonNode node, String field) {
        String raw = readNullableText(node, field);
        return raw == null || raw.isBlank() ? null : LocalDate.parse(raw);
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value != null) {
            ps.setString(idx, value);
        } else {
            ps.setNull(idx, Types.NVARCHAR);
        }
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate value) throws SQLException {
        if (value != null) {
            ps.setDate(idx, Date.valueOf(value));
        } else {
            ps.setNull(idx, Types.DATE);
        }
    }

    private static void setNullableTinyInt(PreparedStatement ps, int idx, Integer value) throws SQLException {
        if (value != null) {
            ps.setInt(idx, value);
        } else {
            ps.setNull(idx, Types.TINYINT);
        }
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static boolean equalsIgnoreCase(String a, String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }
}
