package org.hydrogen.domain.migration;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.hydrogen.domain.migration.MigrationModels.AppliedKeyEntry;
import org.hydrogen.domain.migration.MigrationModels.LoadRowOutcome;
import org.hydrogen.domain.migration.MigrationModels.StagedRowRecord;
import org.hydrogen.migrate.historical.DisciplineHealthAssessmentSpecs;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.hydrogen.migrate.historical.HistoricalRowSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Historical ETL loader for {@link HistoricalDomain#ASSESSMENT} ({@code V058}/{@code V069}/{@code V073}).
 *
 * <p>Creates a linked {@code dbo.assessment_import_batches} header in {@link #beforeBatchCommit} (recorded via
 * {@link AppliedKeyRecorder#recordBatchInsert} so deterministic reverse-order rollback deletes it AFTER all
 * {@code dbo.student_assessments} rows have been deleted or restored to their prior {@code import_batch_id}),
 * and idempotently upserts {@code dbo.student_assessments} by natural key
 * {@code (student_id, assessment_family, subject_area, administration_window, administered_on)} with exact
 * {@link BigDecimal} {@code scale_score}, percentile bounds {@code 1..99}, {@code proficiency_level}, and
 * {@code rbg3_flagged}.
 */
public class HistoricalAssessmentEtlLoader implements HistoricalDomainLoader {

    public static final String TABLE_IMPORT_BATCHES = "dbo.assessment_import_batches";
    public static final String TABLE_STUDENT_ASSESSMENTS = "dbo.student_assessments";

    /** Allowed values for {@code dbo.assessment_import_batches.assessment_family} ({@code V058 ck_aib_family}). */
    private static final Set<String> BATCH_ALLOWED_FAMILIES = Set.of(
            "m_step", "psat_sat", "mi_access", "wida_access",
            "nwea_map", "i_ready", "dibels", "local_benchmark");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Map<Long, BatchRunState> activeBatches = new ConcurrentHashMap<>();

    @Override
    public HistoricalDomain domain() {
        return HistoricalDomain.ASSESSMENT;
    }

    @Override
    public HistoricalRowSpec rowSpec() {
        return DisciplineHealthAssessmentSpecs.assessmentSpec();
    }

    @Override
    public void beforeBatchCommit(
            Connection conn,
            long actorUserId,
            long batchId,
            AppliedKeyRecorder recorder) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(recorder, "recorder");

        BatchMeta meta = loadBatchMetadata(conn, batchId);
        long importBatchId = createImportBatchRow(conn, actorUserId, meta.family(), meta.fileName(), recorder);
        activeBatches.put(batchId, new BatchRunState(importBatchId));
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

        BatchRunState state = activeBatches.get(batchId);
        if (state == null) {
            String rowFamily = mapToBatchHeaderFamily(row.field("assessment_family").toLowerCase(Locale.ROOT));
            long importBatchId = createImportBatchRow(
                    conn, actorUserId, rowFamily, "historical-batch-" + batchId + ".csv", recorder);
            state = new BatchRunState(importBatchId);
            activeBatches.put(batchId, state);
        }

        StudentRef student = resolveStudent(conn, row);
        long schoolId = resolveSchoolId(conn, row, student.schoolId());
        LocalDate administeredOn = parseRequiredDate(row, "administered_on");
        Long schoolYearId = resolveOptionalSchoolYearId(conn, row, administeredOn);

        String family = row.field("assessment_family").toLowerCase(Locale.ROOT);
        String subjectArea = row.field("subject_area");
        String adminTerm = row.field("administration_window").toLowerCase(Locale.ROOT);
        String gradeTested = row.field("grade_tested").toUpperCase(Locale.ROOT);
        BigDecimal scaleScore = parseOptionalDecimalScale2(row.field("scale_score"));
        Integer percentile = parseOptionalInt(row.field("percentile"));
        String proficiencyLevel = row.field("proficiency_level").toLowerCase(Locale.ROOT);
        Integer growthPercentile = parseOptionalInt(row.field("growth_percentile"));
        Integer lexileScore = parseOptionalInt(row.field("lexile_score"));
        boolean rbg3Flagged = parseBoolDefault(row.field("rbg3_flagged"), false);
        boolean mdeDyslexiaScreener = parseBoolDefault(row.field("is_mde_approved_dyslexia_screener"), false);
        boolean dyslexiaRiskFlagged = parseBoolDefault(row.field("dyslexia_risk_flagged"), false);
        String notes = emptyToNull(row.field("notes"));
        long importBatchId = state.importBatchId;

        state.totalRows++;

        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, school_id, school_year_id, grade_tested, scale_score, percentile,
                       proficiency_level, growth_percentile, lexile_score, rbg3_flagged,
                       is_mde_approved_dyslexia_screener, dyslexia_risk_flagged,
                       import_batch_id, notes
                FROM dbo.student_assessments
                WHERE student_id = ?
                  AND assessment_family COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND subject_area COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND administration_window COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND administered_on = ?
                """)) {
            ps.setLong(1, student.studentId());
            ps.setString(2, family);
            ps.setString(3, subjectArea);
            ps.setString(4, adminTerm);
            ps.setDate(5, Date.valueOf(administeredOn));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long id = rs.getLong("id");
                    long priorSchoolId = rs.getLong("school_id");
                    Long priorSchoolYearId = readNullableLong(rs, "school_year_id");
                    String priorGradeTested = rs.getString("grade_tested");
                    BigDecimal priorScaleScore = rs.getBigDecimal("scale_score");
                    Integer priorPercentile = readNullableInt(rs, "percentile");
                    String priorProficiency = rs.getString("proficiency_level");
                    Integer priorGrowth = readNullableInt(rs, "growth_percentile");
                    Integer priorLexile = readNullableInt(rs, "lexile_score");
                    boolean priorRbg3 = rs.getBoolean("rbg3_flagged");
                    boolean priorDyslexiaScreener = rs.getBoolean("is_mde_approved_dyslexia_screener");
                    boolean priorDyslexiaRisk = rs.getBoolean("dyslexia_risk_flagged");
                    Long priorImportBatchId = readNullableLong(rs, "import_batch_id");
                    String priorNotes = rs.getString("notes");

                    boolean unchanged = priorSchoolId == schoolId
                            && Objects.equals(priorSchoolYearId, schoolYearId)
                            && equalsIgnoreCase(priorGradeTested, gradeTested)
                            && decimalsEqual(priorScaleScore, scaleScore)
                            && Objects.equals(priorPercentile, percentile)
                            && equalsIgnoreCase(priorProficiency, proficiencyLevel)
                            && Objects.equals(priorGrowth, growthPercentile)
                            && Objects.equals(priorLexile, lexileScore)
                            && priorRbg3 == rbg3Flagged
                            && priorDyslexiaScreener == mdeDyslexiaScreener
                            && priorDyslexiaRisk == dyslexiaRiskFlagged
                            && Objects.equals(priorNotes, notes);
                    if (unchanged) {
                        state.skippedRows++;
                        return LoadRowOutcome.SKIPPED;
                    }

                    Map<String, Object> prior = new LinkedHashMap<>();
                    prior.put("school_id", priorSchoolId);
                    prior.put("school_year_id", priorSchoolYearId);
                    prior.put("grade_tested", priorGradeTested);
                    prior.put("scale_score", priorScaleScore == null ? null : priorScaleScore.toPlainString());
                    prior.put("percentile", priorPercentile);
                    prior.put("proficiency_level", priorProficiency);
                    prior.put("growth_percentile", priorGrowth);
                    prior.put("lexile_score", priorLexile);
                    prior.put("rbg3_flagged", priorRbg3);
                    prior.put("is_mde_approved_dyslexia_screener", priorDyslexiaScreener);
                    prior.put("dyslexia_risk_flagged", priorDyslexiaRisk);
                    prior.put("import_batch_id", priorImportBatchId);
                    prior.put("notes", priorNotes);
                    String priorJson = JSON.writeValueAsString(prior);

                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.student_assessments
                            SET school_id = ?,
                                school_year_id = ?,
                                grade_tested = ?,
                                scale_score = ?,
                                percentile = ?,
                                proficiency_level = ?,
                                growth_percentile = ?,
                                lexile_score = ?,
                                rbg3_flagged = ?,
                                is_mde_approved_dyslexia_screener = ?,
                                dyslexia_risk_flagged = ?,
                                import_batch_id = ?,
                                notes = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        upd.setLong(1, schoolId);
                        setNullableLong(upd, 2, schoolYearId);
                        upd.setString(3, gradeTested);
                        setNullableDecimal(upd, 4, scaleScore);
                        setNullableTinyInt(upd, 5, percentile);
                        upd.setString(6, proficiencyLevel);
                        setNullableTinyInt(upd, 7, growthPercentile);
                        setNullableInt(upd, 8, lexileScore);
                        upd.setBoolean(9, rbg3Flagged);
                        upd.setBoolean(10, mdeDyslexiaScreener);
                        upd.setBoolean(11, dyslexiaRiskFlagged);
                        upd.setLong(12, importBatchId);
                        setNullableString(upd, 13, notes);
                        upd.setLong(14, id);
                        upd.executeUpdate();
                    }

                    recorder.recordUpdate(row.id(), TABLE_STUDENT_ASSESSMENTS, id, priorJson);
                    state.importedRows++;
                    if (rbg3Flagged) {
                        state.rbg3AlertsTriggered++;
                    }
                    return LoadRowOutcome.UPDATED;
                }
            }
        }

        long insertedId = insertReturningId(conn, """
                SET NOCOUNT ON;
                INSERT INTO dbo.student_assessments (
                    student_id, school_id, school_year_id, assessment_family, subject_area,
                    administration_window, administered_on, grade_tested, scale_score,
                    percentile, proficiency_level, growth_percentile, lexile_score,
                    rbg3_flagged, is_mde_approved_dyslexia_screener, dyslexia_risk_flagged,
                    import_batch_id, notes, created_by_user_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, ps -> {
            ps.setLong(1, student.studentId());
            ps.setLong(2, schoolId);
            setNullableLong(ps, 3, schoolYearId);
            ps.setString(4, family);
            ps.setString(5, subjectArea);
            ps.setString(6, adminTerm);
            ps.setDate(7, Date.valueOf(administeredOn));
            ps.setString(8, gradeTested);
            setNullableDecimal(ps, 9, scaleScore);
            setNullableTinyInt(ps, 10, percentile);
            ps.setString(11, proficiencyLevel);
            setNullableTinyInt(ps, 12, growthPercentile);
            setNullableInt(ps, 13, lexileScore);
            ps.setBoolean(14, rbg3Flagged);
            ps.setBoolean(15, mdeDyslexiaScreener);
            ps.setBoolean(16, dyslexiaRiskFlagged);
            ps.setLong(17, importBatchId);
            setNullableString(ps, 18, notes);
            ps.setLong(19, actorUserId);
        });

        recorder.recordInsert(row.id(), TABLE_STUDENT_ASSESSMENTS, insertedId);
        state.importedRows++;
        if (rbg3Flagged) {
            state.rbg3AlertsTriggered++;
        }
        return LoadRowOutcome.INSERTED;
    }

    @Override
    public void afterBatchCommit(
            Connection conn,
            long actorUserId,
            long batchId,
            AppliedKeyRecorder recorder) throws SQLException {
        BatchRunState state = activeBatches.remove(batchId);
        if (state == null) {
            return;
        }
        try (PreparedStatement upd = conn.prepareStatement("""
                UPDATE dbo.assessment_import_batches
                SET total_rows = ?,
                    imported_rows = ?,
                    skipped_rows = ?,
                    rbg3_alerts_triggered = ?
                WHERE id = ?
                """)) {
            upd.setInt(1, state.totalRows);
            upd.setInt(2, state.importedRows);
            upd.setInt(3, state.skippedRows);
            upd.setInt(4, state.rbg3AlertsTriggered);
            upd.setLong(5, state.importBatchId);
            upd.executeUpdate();
        }
    }

    @Override
    public void rollbackAppliedKey(Connection conn, long actorUserId, AppliedKeyEntry key) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(key, "key");

        switch (key.targetTable()) {
            case TABLE_STUDENT_ASSESSMENTS -> rollbackAssessment(conn, key);
            case TABLE_IMPORT_BATCHES -> {
                if (key.isInsert()) {
                    deleteById(conn, "DELETE FROM dbo.assessment_import_batches WHERE id = ?", key.targetRecordId());
                }
            }
            default -> throw new IllegalArgumentException(
                    "Unsupported target table for assessment rollback: " + key.targetTable());
        }
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private void rollbackAssessment(Connection conn, AppliedKeyEntry key) throws SQLException {
        if (key.isInsert()) {
            deleteById(conn, "DELETE FROM dbo.student_assessments WHERE id = ?", key.targetRecordId());
            return;
        }
        if (key.isUpdate()) {
            JsonNode snap = JSON.readTree(key.priorSnapshotJson());
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.student_assessments
                    SET school_id = ?,
                        school_year_id = ?,
                        grade_tested = ?,
                        scale_score = ?,
                        percentile = ?,
                        proficiency_level = ?,
                        growth_percentile = ?,
                        lexile_score = ?,
                        rbg3_flagged = ?,
                        is_mde_approved_dyslexia_screener = ?,
                        dyslexia_risk_flagged = ?,
                        import_batch_id = ?,
                        notes = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, snap.path("school_id").asLong());
                setNullableLong(upd, 2, readNullableLong(snap, "school_year_id"));
                upd.setString(3, snap.path("grade_tested").asText());
                setNullableDecimal(upd, 4, readNullableDecimal(snap, "scale_score"));
                setNullableTinyInt(upd, 5, readNullableInt(snap, "percentile"));
                upd.setString(6, snap.path("proficiency_level").asText());
                setNullableTinyInt(upd, 7, readNullableInt(snap, "growth_percentile"));
                setNullableInt(upd, 8, readNullableInt(snap, "lexile_score"));
                upd.setBoolean(9, snap.path("rbg3_flagged").asBoolean());
                upd.setBoolean(10, snap.path("is_mde_approved_dyslexia_screener").asBoolean());
                upd.setBoolean(11, snap.path("dyslexia_risk_flagged").asBoolean());
                setNullableLong(upd, 12, readNullableLong(snap, "import_batch_id"));
                setNullableString(upd, 13, readNullableText(snap, "notes"));
                upd.setLong(14, key.targetRecordId());
                upd.executeUpdate();
            }
        }
    }

    private long createImportBatchRow(
            Connection conn,
            long actorUserId,
            String family,
            String fileName,
            AppliedKeyRecorder recorder) throws SQLException {
        String safeFileName = clamp(fileName == null || fileName.isBlank() ? "historical_assessments.csv" : fileName, 260);
        String safeFamily = mapToBatchHeaderFamily(family);
        long importBatchId = insertReturningId(conn, """
                SET NOCOUNT ON;
                INSERT INTO dbo.assessment_import_batches (
                    assessment_family, file_name, status,
                    total_rows, imported_rows, skipped_rows, rbg3_alerts_triggered,
                    uploaded_by_user_id
                ) VALUES (?, ?, N'committed', 0, 0, 0, 0, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, ps -> {
            ps.setString(1, safeFamily);
            ps.setString(2, safeFileName);
            ps.setLong(3, actorUserId);
        });
        recorder.recordBatchInsert(TABLE_IMPORT_BATCHES, importBatchId);
        return importBatchId;
    }

    private BatchMeta loadBatchMetadata(Connection conn, long batchId) throws SQLException {
        String fileName = "historical_assessments.csv";
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT source_file_name FROM dbo.migration_cutover_batches WHERE id = ?")) {
            ps.setLong(1, batchId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String fn = rs.getString("source_file_name");
                    if (fn != null && !fn.isBlank()) {
                        fileName = fn.strip();
                    }
                }
            }
        }

        Set<String> mappedFamilies = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT payload_json
                FROM dbo.migration_staged_rows
                WHERE batch_id = ?
                  AND validation_status COLLATE DATABASE_DEFAULT IN (N'valid', N'warning')
                """)) {
            ps.setLong(1, batchId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    JsonNode payload = JSON.readTree(rs.getString("payload_json"));
                    String fam = readNullableText(payload, "assessment_family");
                    if (fam != null && !fam.isBlank()) {
                        mappedFamilies.add(mapToBatchHeaderFamily(fam));
                    }
                }
            }
        }

        String headerFamily = mappedFamilies.size() == 1
                ? mappedFamilies.iterator().next()
                : "local_benchmark";
        return new BatchMeta(headerFamily, fileName);
    }

    /** Maps widened {@code student_assessments} families to valid {@code assessment_import_batches} families. */
    private static String mapToBatchHeaderFamily(String rawFamily) {
        if (rawFamily == null || rawFamily.isBlank()) {
            return "local_benchmark";
        }
        String lower = rawFamily.strip().toLowerCase(Locale.ROOT);
        if (BATCH_ALLOWED_FAMILIES.contains(lower)) {
            return lower;
        }
        if ("wida_screener".equals(lower) || "wida_alt_access".equals(lower)) {
            return "wida_access";
        }
        return "local_benchmark";
    }

    private static final class BatchRunState {
        final long importBatchId;
        int totalRows;
        int importedRows;
        int skippedRows;
        int rbg3AlertsTriggered;

        BatchRunState(long importBatchId) {
            this.importBatchId = importBatchId;
        }
    }

    private record BatchMeta(String family, String fileName) {}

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

    private static Long resolveOptionalSchoolYearId(Connection conn, StagedRowRecord row, LocalDate administeredOn)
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
            throw new IllegalStateException("Unknown school_year on staged row line " + row.sourceLine());
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.school_years
                WHERE ? BETWEEN starts_on AND ends_on
                ORDER BY starts_on DESC, id DESC
                """)) {
            ps.setDate(1, Date.valueOf(administeredOn));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("id") : null;
            }
        }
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

    private static BigDecimal parseOptionalDecimalScale2(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return new BigDecimal(raw.strip()).setScale(2, RoundingMode.UNNECESSARY);
    }

    private static Integer parseOptionalInt(String raw) {
        return HistoricalRowSpec.parseInt(raw).orElse(null);
    }

    private static boolean parseBoolDefault(String raw, boolean defaultValue) {
        return HistoricalRowSpec.parseBoolean(raw).orElse(defaultValue);
    }

    private static Long readNullableLong(ResultSet rs, String column) throws SQLException {
        long val = rs.getLong(column);
        return rs.wasNull() ? null : val;
    }

    private static Integer readNullableInt(ResultSet rs, String column) throws SQLException {
        int val = rs.getInt(column);
        return rs.wasNull() ? null : val;
    }

    private static Long readNullableLong(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child == null || child.isNull() || child.isMissingNode()) ? null : child.asLong();
    }

    private static Integer readNullableInt(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child == null || child.isNull() || child.isMissingNode()) ? null : child.asInt();
    }

    private static String readNullableText(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child == null || child.isNull() || child.isMissingNode()) ? null : child.asText();
    }

    private static BigDecimal readNullableDecimal(JsonNode node, String field) {
        String raw = readNullableText(node, field);
        return raw == null || raw.isBlank() ? null : new BigDecimal(raw);
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value != null) {
            ps.setString(idx, value);
        } else {
            ps.setNull(idx, Types.NVARCHAR);
        }
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long value) throws SQLException {
        if (value != null) {
            ps.setLong(idx, value);
        } else {
            ps.setNull(idx, Types.BIGINT);
        }
    }

    private static void setNullableInt(PreparedStatement ps, int idx, Integer value) throws SQLException {
        if (value != null) {
            ps.setInt(idx, value);
        } else {
            ps.setNull(idx, Types.INTEGER);
        }
    }

    private static void setNullableTinyInt(PreparedStatement ps, int idx, Integer value) throws SQLException {
        if (value != null) {
            ps.setInt(idx, value);
        } else {
            ps.setNull(idx, Types.TINYINT);
        }
    }

    private static void setNullableDecimal(PreparedStatement ps, int idx, BigDecimal value) throws SQLException {
        if (value != null) {
            ps.setBigDecimal(idx, value);
        } else {
            ps.setNull(idx, Types.DECIMAL);
        }
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static String clamp(String value, int maxLen) {
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private static boolean decimalsEqual(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.compareTo(b) == 0;
    }

    private static boolean equalsIgnoreCase(String a, String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }
}
