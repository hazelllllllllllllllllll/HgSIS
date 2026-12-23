package org.hydrogen.domain.cepi;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.cepi.mi.uic.RequestForUicXmlGenerator;
import org.hydrogen.cepi.mi.uic.UicRequestBatch;
import org.hydrogen.cepi.mi.uic.UicRequestRecord;
import org.hydrogen.cepi.mi.uic.UicResponseXmlParser;
import org.hydrogen.cepi.mi.uic.UicResponseXmlParser.Outcome;
import org.hydrogen.cepi.mi.uic.UicResponseXmlParser.ParsedResponse;
import org.hydrogen.cepi.mi.uic.UicResponseXmlParser.ParsedRow;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiAccessDeniedException;
import org.springframework.stereotype.Service;

/**
 * Domain service for Michigan CEPI SY 2026-2027 Request-for-UIC XML batch generation,
 * persistence in {@code dbo.cepi_uic_requests}, linkage to {@code dbo.cepi_uic_resolution_queue},
 * and atomic XXE-hardened response XML import ({@code V083}).
 *
 * <p><b>Security &amp; Audit Invariants:</b>
 * <ul>
 *   <li>All mutations run through {@link ActorContextConnection} in explicit transactions so
 *       {@code dbo.record_changes} triggers capture {@code SESSION_CONTEXT(N'sis_actor_user_id')}.</li>
 *   <li>Clean 10-digit UIC matches atomically update both {@code dbo.students.uic} and
 *       {@code dbo.students.state_student_id} alongside {@code dbo.cepi_uic_resolution_queue}.</li>
 *   <li>Duplicate UICs already assigned to another student (or repeated inside the same batch)
 *       are never overwritten and are flagged as conflicts.</li>
 *   <li>Timestamps are persisted in UTC via {@code SYSUTCDATETIME()} and read back via
 *       {@code ts.toLocalDateTime().toInstant(ZoneOffset.UTC)}.</li>
 * </ul>
 */
@Service
public class CepiUicXmlBatchService {

    private static final Pattern FIVE_DIGITS = Pattern.compile("^\\d{5}$");
    private static final Pattern TEN_DIGITS = Pattern.compile("^\\d{10}$");
    private static final Pattern SHORT_YEAR_PATTERN = Pattern.compile("^(\\d{4})[-/](\\d{2})$");
    private static final Pattern FULL_YEAR_PATTERN = Pattern.compile("^(\\d{4})[-/](\\d{4})$");
    private static final DateTimeFormatter BATCH_KEY_FMT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);

    private final RequestForUicXmlGenerator xmlGenerator = new RequestForUicXmlGenerator();
    private final UicResponseXmlParser responseParser = new UicResponseXmlParser();

    public record UicBatchRow(
            long id,
            long schoolYearId,
            String batchKey,
            String districtEemCode,
            String status,
            int requestCount,
            int matchedCount,
            int conflictCount,
            int errorCount,
            String requestXmlSha256,
            String responseXmlSha256,
            Long exportedByUserId,
            Instant exportedAt,
            Long importedByUserId,
            Instant importedAt,
            String notes) {}

    public record UicExportResult(
            UicBatchRow batch,
            String fileName,
            String xmlContent,
            String sha256Hex,
            int studentCount) {}

    public record UicImportResult(
            UicBatchRow batch,
            int matchedCount,
            int conflictCount,
            int errorCount,
            String responseXmlSha256,
            List<String> messages) {

        public UicImportResult {
            messages = messages == null ? List.of() : List.copyOf(messages);
        }
    }

    public List<UicBatchRow> listBatches(DataSource ds, long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        String sql = schoolYearId > 0
                ? """
                  SELECT id, school_year_id, batch_key, district_eem_code, status,
                         request_count, matched_count, conflict_count, error_count,
                         request_xml_sha256, response_xml_sha256,
                         exported_by_user_id, exported_at, imported_by_user_id, imported_at, notes
                  FROM dbo.cepi_uic_requests
                  WHERE school_year_id = ?
                  ORDER BY COALESCE(exported_at, imported_at) DESC, id DESC
                  """
                : """
                  SELECT id, school_year_id, batch_key, district_eem_code, status,
                         request_count, matched_count, conflict_count, error_count,
                         request_xml_sha256, response_xml_sha256,
                         exported_by_user_id, exported_at, imported_by_user_id, imported_at, notes
                  FROM dbo.cepi_uic_requests
                  ORDER BY COALESCE(exported_at, imported_at) DESC, id DESC
                  """;

        List<UicBatchRow> rows = new ArrayList<>();
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            if (schoolYearId > 0) {
                ps.setLong(1, schoolYearId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(mapBatchRow(rs));
                }
            }
            return rows;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list CEPI Request-for-UIC XML batches.", e);
        }
    }

    public UicExportResult generateRequestXmlBatch(
            DataSource ds,
            long actorUserId,
            long schoolYearId,
            String districtEemCode) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    SchoolYearMeta year = resolveSchoolYear(conn, schoolYearId);
                    String resolvedDistrictCode = resolveDistrictEemCode(conn, districtEemCode);

                    // Auto-enqueue any active students missing a valid 10-digit UIC so queue & XML stay aligned.
                    enqueueMissingUics(conn);

                    List<QueuedStudent> queued = loadPendingAndExportedQueue(conn);
                    List<UicRequestRecord> records = new ArrayList<>(queued.size());
                    List<Long> exportedQueueIds = new ArrayList<>(queued.size());
                    int skippedNoDob = 0;

                    for (QueuedStudent qs : queued) {
                        if (qs.birthDate() == null) {
                            skippedNoDob++;
                            continue;
                        }
                        String localId = qs.sisId() != null && !qs.sisId().isBlank()
                                ? qs.sisId().strip()
                                : Long.toString(qs.studentId());
                        String buildingCode = normalizeBuildingCodeOrFallback(qs.buildingCode(), resolvedDistrictCode);
                        records.add(new UicRequestRecord(
                                localId,
                                qs.lastName(),
                                qs.firstName(),
                                qs.middleName(),
                                qs.birthDate(),
                                qs.gender(),
                                buildingCode));
                        exportedQueueIds.add(qs.queueId());
                    }

                    String batchKey = generateBatchKey();
                    String cepiSchoolYear = formatCepiSchoolYear(year);
                    UicRequestBatch batch = new UicRequestBatch(
                            batchKey,
                            resolvedDistrictCode,
                            cepiSchoolYear,
                            LocalDate.now(ZoneOffset.UTC),
                            records);

                    String xmlContent = xmlGenerator.generateXml(batch);
                    byte[] xmlBytes = xmlContent.getBytes(StandardCharsets.UTF_8);
                    String sha256Hex = RequestForUicXmlGenerator.sha256Hex(xmlBytes);

                    String notes = skippedNoDob > 0
                            ? "Exported " + records.size() + " student(s); skipped " + skippedNoDob + " missing birth date."
                            : "Exported " + records.size() + " student(s) in SY " + cepiSchoolYear + " Request-for-UIC XML.";

                    long batchId = insertBatchRow(
                            conn,
                            year.id(),
                            batchKey,
                            resolvedDistrictCode,
                            records.size(),
                            sha256Hex,
                            actorUserId,
                            notes);

                    if (!exportedQueueIds.isEmpty()) {
                        try (PreparedStatement upd = conn.prepareStatement("""
                                UPDATE dbo.cepi_uic_resolution_queue
                                SET status = N'exported',
                                    request_batch_key = ?,
                                    uic_request_id = ?
                                WHERE id = ?
                                """)) {
                            for (Long queueId : exportedQueueIds) {
                                upd.setString(1, batchKey);
                                upd.setLong(2, batchId);
                                upd.setLong(3, queueId);
                                upd.addBatch();
                            }
                            upd.executeBatch();
                        }
                    }

                    UicBatchRow batchRow = loadBatchById(conn, batchId);
                    conn.commit();

                    String fileName = "mi-cepi-request-for-uic-" + resolvedDistrictCode + "-" + batchKey + ".xml";
                    return new UicExportResult(batchRow, fileName, xmlContent, sha256Hex, records.size());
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
            throw new IllegalStateException("Failed to generate Request-for-UIC XML batch.", e);
        }
    }

    public UicImportResult importResponseXml(
            DataSource ds,
            long actorUserId,
            long batchId,
            String responseXml) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);

        if (batchId <= 0) {
            throw new IllegalArgumentException("batchId must be positive.");
        }
        if (responseXml == null || responseXml.isBlank()) {
            throw new IllegalArgumentException("responseXml must not be null or blank.");
        }

        // XXE-hardened parse before opening a DB transaction so hostile XML fails closed immediately.
        byte[] responseBytes = responseXml.getBytes(StandardCharsets.UTF_8);
        ParsedResponse parsed = responseParser.parse(responseBytes);
        String responseSha256 = RequestForUicXmlGenerator.sha256Hex(responseBytes);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    UicBatchRow existing = loadBatchById(conn, batchId);
                    if (existing == null) {
                        throw new IllegalArgumentException("CEPI UIC request batch not found: " + batchId);
                    }

                    int matchedCount = 0;
                    int conflictCount = 0;
                    int errorCount = 0;
                    List<String> messages = new ArrayList<>();
                    Map<String, Long> batchClaimedUics = new HashMap<>();

                    for (int i = 0; i < parsed.rows().size(); i++) {
                        ParsedRow row = parsed.rows().get(i);
                        int rowNum = i + 1;

                        if (row.localStudentId() == null) {
                            errorCount++;
                            messages.add("Row " + rowNum + ": missing LocalStudentId ("
                                    + safeText(row.message(), "rejected") + ").");
                            continue;
                        }

                        Long studentId = resolveStudentByLocalId(conn, row.localStudentId());
                        if (studentId == null) {
                            errorCount++;
                            messages.add("Row " + rowNum + " (" + row.localStudentId() + "): student not found.");
                            continue;
                        }

                        if (row.outcome() == Outcome.ERROR) {
                            errorCount++;
                            String note = buildErrorNote(row);
                            messages.add("Row " + rowNum + " (" + row.localStudentId() + "): " + note);
                            upsertQueueFailure(conn, studentId, existing.batchKey(), batchId, "error", "error", note);
                            continue;
                        }

                        if (row.outcome() == Outcome.CONFLICT) {
                            conflictCount++;
                            String note = buildConflictNote(row);
                            messages.add("Row " + rowNum + " (" + row.localStudentId() + "): " + note);
                            String conf = truncate(
                                    row.matchConfidence() != null ? row.matchConfidence() : "near_match", 24);
                            upsertQueueFailure(conn, studentId, existing.batchKey(), batchId, "conflict", conf, note);
                            continue;
                        }

                        // Outcome.MATCHED — verify 10-digit format and duplicate-UIC ownership.
                        String uic = row.uic();
                        if (uic == null || !TEN_DIGITS.matcher(uic).matches()) {
                            errorCount++;
                            String note = "Invalid 10-digit UIC in matched response: " + safeText(uic, "<empty>");
                            messages.add("Row " + rowNum + " (" + row.localStudentId() + "): " + note);
                            upsertQueueFailure(conn, studentId, existing.batchKey(), batchId, "error", "error", note);
                            continue;
                        }

                        Long inBatchOwner = batchClaimedUics.get(uic);
                        if (inBatchOwner != null && !inBatchOwner.equals(studentId)) {
                            conflictCount++;
                            String note = "Duplicate UIC " + uic + " claimed by multiple students in batch (student #"
                                    + inBatchOwner + ").";
                            messages.add("Row " + rowNum + " (" + row.localStudentId() + "): " + note);
                            upsertQueueFailure(conn, studentId, existing.batchKey(), batchId, "conflict", "duplicate_uic", note);
                            continue;
                        }

                        Long existingOwnerId = findUicOwnerStudentId(conn, uic, studentId);
                        if (existingOwnerId != null) {
                            conflictCount++;
                            String note = "Duplicate UIC conflict: " + uic + " is already assigned to student #"
                                    + existingOwnerId + ".";
                            messages.add("Row " + rowNum + " (" + row.localStudentId() + "): " + note);
                            upsertQueueFailure(conn, studentId, existing.batchKey(), batchId, "conflict", "duplicate_uic", note);
                            continue;
                        }

                        // Clean match: atomically update dbo.students + dbo.cepi_uic_resolution_queue.
                        try (PreparedStatement updStudent = conn.prepareStatement("""
                                UPDATE dbo.students
                                SET uic = ?,
                                    state_student_id = ?,
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)) {
                            updStudent.setString(1, uic);
                            updStudent.setString(2, uic);
                            updStudent.setLong(3, studentId);
                            updStudent.executeUpdate();
                        }

                        String confidence = truncate(
                                row.matchConfidence() != null ? row.matchConfidence() : "exact", 24);
                        String matchNote = truncate(
                                row.message() != null
                                        ? "Matched via XML response: " + row.message()
                                        : "Matched via Request-for-UIC XML response",
                                400);
                        upsertQueueMatched(
                                conn,
                                studentId,
                                existing.batchKey(),
                                batchId,
                                uic,
                                confidence,
                                matchNote,
                                actorUserId);

                        batchClaimedUics.put(uic, studentId);
                        matchedCount++;
                    }

                    String finalStatus;
                    if (conflictCount > 0) {
                        finalStatus = "partial_conflict";
                    } else if (errorCount > 0 && matchedCount == 0) {
                        finalStatus = "error";
                    } else if (errorCount > 0) {
                        finalStatus = "partial_conflict";
                    } else {
                        finalStatus = "imported";
                    }

                    String summaryNote = truncate(
                            "Imported XML response: " + matchedCount + " matched, "
                                    + conflictCount + " conflict(s), " + errorCount + " error(s).",
                            500);

                    try (PreparedStatement updBatch = conn.prepareStatement("""
                            UPDATE dbo.cepi_uic_requests
                            SET status = ?,
                                matched_count = ?,
                                conflict_count = ?,
                                error_count = ?,
                                response_xml_sha256 = ?,
                                imported_by_user_id = ?,
                                imported_at = SYSUTCDATETIME(),
                                updated_at = SYSUTCDATETIME(),
                                notes = ?
                            WHERE id = ?
                            """)) {
                        updBatch.setString(1, finalStatus);
                        updBatch.setInt(2, matchedCount);
                        updBatch.setInt(3, conflictCount);
                        updBatch.setInt(4, errorCount);
                        updBatch.setString(5, responseSha256);
                        updBatch.setLong(6, actorUserId);
                        updBatch.setString(7, summaryNote);
                        updBatch.setLong(8, batchId);
                        updBatch.executeUpdate();
                    }

                    UicBatchRow updated = loadBatchById(conn, batchId);
                    conn.commit();

                    return new UicImportResult(
                            updated,
                            matchedCount,
                            conflictCount,
                            errorCount,
                            responseSha256,
                            messages);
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
            throw new IllegalStateException("Failed to import Request-for-UIC response XML.", e);
        }
    }

    // ---- Internal Helpers -------------------------------------------------------------------------------

    private record SchoolYearMeta(long id, String name, LocalDate startsOn, LocalDate endsOn) {}

    private record QueuedStudent(
            long queueId,
            long studentId,
            String sisId,
            String lastName,
            String firstName,
            String middleName,
            LocalDate birthDate,
            String gender,
            String buildingCode) {}

    private void requireManageAccess(DataSource ds, long actorUserId) {
        if (!hasManageAccess(ds, actorUserId)) {
            throw new CepiAccessDeniedException(
                    "You do not have permission to manage CEPI Request-for-UIC XML batches.");
        }
    }

    private boolean hasManageAccess(DataSource ds, long actorUserId) {
        if (actorUserId <= 0) {
            return false;
        }
        String sql = """
                SELECT TOP (1) 1
                FROM dbo.user_role_assignments AS ura
                JOIN dbo.users AS u
                  ON u.id = ura.user_id
                 AND u.status COLLATE DATABASE_DEFAULT = N'active'
                JOIN dbo.role_permissions AS rp
                  ON rp.role_id = ura.role_id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
                      N'state_reporting.cepi_manage',
                      N'state_reporting.cepi_certify'
                  )
                """;
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, actorUserId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to evaluate CEPI manage permission.", e);
        }
    }

    private static SchoolYearMeta resolveSchoolYear(Connection conn, long schoolYearId) throws SQLException {
        String sql = schoolYearId > 0
                ? "SELECT id, name, starts_on, ends_on FROM dbo.school_years WHERE id = ?"
                : "SELECT TOP (1) id, name, starts_on, ends_on FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            if (schoolYearId > 0) {
                ps.setLong(1, schoolYearId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("School year not found: " + schoolYearId);
                }
                return new SchoolYearMeta(
                        rs.getLong("id"),
                        rs.getString("name"),
                        toLocalDate(rs.getDate("starts_on")),
                        toLocalDate(rs.getDate("ends_on")));
            }
        }
    }

    private static String resolveDistrictEemCode(Connection conn, String providedCode) throws SQLException {
        String cleaned = trimToNull(providedCode);
        if (cleaned != null) {
            if (!FIVE_DIGITS.matcher(cleaned).matches()) {
                throw new IllegalArgumentException("districtEemCode must be a 5-digit Michigan EEM code.");
            }
            return cleaned;
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) entity_code
                FROM dbo.cepi_eem_entities
                WHERE active = 1
                  AND entity_type COLLATE DATABASE_DEFAULT IN (N'lea_district', N'psa_district')
                ORDER BY id ASC
                """);
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                String code = trimToNull(rs.getString("entity_code"));
                if (code != null && FIVE_DIGITS.matcher(code).matches()) {
                    return code;
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TOP (1) state_district_code FROM dbo.districts ORDER BY id ASC");
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                String code = trimToNull(rs.getString("state_district_code"));
                if (code != null && FIVE_DIGITS.matcher(code).matches()) {
                    return code;
                }
            }
        }
        throw new IllegalArgumentException(
                "A 5-digit Michigan district EEM code is required to generate a Request-for-UIC XML batch.");
    }

    private static void enqueueMissingUics(Connection conn) throws SQLException {
        String sql = """
                INSERT INTO dbo.cepi_uic_resolution_queue (student_id, status, notes)
                SELECT s.id, N'pending_request', N'Missing or invalid 10-digit Michigan UIC'
                FROM dbo.students AS s
                WHERE s.status COLLATE DATABASE_DEFAULT = N'active'
                  AND s.merged_into_student_id IS NULL
                  AND (
                      COALESCE(
                          NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                          NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                      ) IS NULL
                      OR LEN(COALESCE(
                          NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                          NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                      )) <> 10
                      OR COALESCE(
                          NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                          NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                      ) LIKE N'%[^0-9]%'
                  )
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.cepi_uic_resolution_queue AS q
                      WHERE q.student_id = s.id
                        AND q.status COLLATE DATABASE_DEFAULT IN (N'pending_request', N'exported')
                  )
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.executeUpdate();
        }
    }

    private static List<QueuedStudent> loadPendingAndExportedQueue(Connection conn) throws SQLException {
        String sql = """
                SELECT q.id AS queue_id,
                       s.id AS student_id,
                       s.sis_id,
                       s.last_name,
                       s.first_name,
                       s.middle_name,
                       s.birth_date,
                       s.gender,
                       COALESCE(
                           NULLIF(LTRIM(RTRIM(eem.entity_code)) COLLATE DATABASE_DEFAULT, N''),
                           NULLIF(LTRIM(RTRIM(sch.state_school_code)) COLLATE DATABASE_DEFAULT, N'')
                       ) AS building_code
                FROM dbo.cepi_uic_resolution_queue AS q
                JOIN dbo.students AS s ON s.id = q.student_id
                JOIN dbo.schools AS sch ON sch.id = s.school_id
                OUTER APPLY (
                    SELECT TOP (1) ee.entity_code
                    FROM dbo.cepi_eem_entities AS ee
                    WHERE ee.school_id = sch.id AND ee.active = 1
                    ORDER BY ee.id ASC
                ) AS eem
                WHERE q.status COLLATE DATABASE_DEFAULT IN (N'pending_request', N'exported')
                  AND s.merged_into_student_id IS NULL
                ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC
                """;
        List<QueuedStudent> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(new QueuedStudent(
                        rs.getLong("queue_id"),
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("last_name"),
                        rs.getString("first_name"),
                        rs.getString("middle_name"),
                        toLocalDate(rs.getDate("birth_date")),
                        rs.getString("gender"),
                        rs.getString("building_code")));
            }
        }
        return list;
    }

    private static long insertBatchRow(
            Connection conn,
            long schoolYearId,
            String batchKey,
            String districtEemCode,
            int requestCount,
            String requestXmlSha256,
            long actorUserId,
            String notes) throws SQLException {
        String sql = """
                INSERT INTO dbo.cepi_uic_requests
                    (school_year_id, batch_key, district_eem_code, status,
                     request_count, matched_count, conflict_count, error_count,
                     request_xml_sha256, exported_by_user_id, exported_at, notes)
                VALUES (?, ?, ?, N'exported', ?, 0, 0, 0, ?, ?, SYSUTCDATETIME(), ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, schoolYearId);
            ps.setString(2, batchKey);
            ps.setString(3, districtEemCode);
            ps.setInt(4, requestCount);
            ps.setString(5, requestXmlSha256);
            ps.setLong(6, actorUserId);
            ps.setString(7, truncate(notes, 500));
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new IllegalStateException("Failed to retrieve generated id for dbo.cepi_uic_requests.");
                }
                return keys.getLong(1);
            }
        }
    }

    private static UicBatchRow loadBatchById(Connection conn, long batchId) throws SQLException {
        String sql = """
                SELECT id, school_year_id, batch_key, district_eem_code, status,
                       request_count, matched_count, conflict_count, error_count,
                       request_xml_sha256, response_xml_sha256,
                       exported_by_user_id, exported_at, imported_by_user_id, imported_at, notes
                FROM dbo.cepi_uic_requests
                WHERE id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, batchId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapBatchRow(rs) : null;
            }
        }
    }

    private static UicBatchRow mapBatchRow(ResultSet rs) throws SQLException {
        return new UicBatchRow(
                rs.getLong("id"),
                rs.getLong("school_year_id"),
                rs.getString("batch_key"),
                rs.getString("district_eem_code"),
                rs.getString("status"),
                rs.getInt("request_count"),
                rs.getInt("matched_count"),
                rs.getInt("conflict_count"),
                rs.getInt("error_count"),
                trimToNull(rs.getString("request_xml_sha256")),
                trimToNull(rs.getString("response_xml_sha256")),
                getNullableLong(rs, "exported_by_user_id"),
                toUtcInstant(rs.getTimestamp("exported_at")),
                getNullableLong(rs, "imported_by_user_id"),
                toUtcInstant(rs.getTimestamp("imported_at")),
                rs.getString("notes"));
    }

    private static Long resolveStudentByLocalId(Connection conn, String localStudentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.students
                WHERE sis_id COLLATE DATABASE_DEFAULT = ?
                  AND merged_into_student_id IS NULL
                ORDER BY id ASC
                """)) {
            ps.setString(1, localStudentId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong("id");
                }
            }
        }
        try {
            long numericId = Long.parseLong(localStudentId);
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT id
                    FROM dbo.students
                    WHERE id = ?
                      AND merged_into_student_id IS NULL
                    """)) {
                ps.setLong(1, numericId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getLong("id");
                    }
                }
            }
        } catch (NumberFormatException ignored) {
            // Non-numeric LocalStudentId not found by sis_id.
        }
        return null;
    }

    private static Long findUicOwnerStudentId(Connection conn, String uic, long excludeStudentId) throws SQLException {
        String sql = """
                SELECT TOP (1) id
                FROM dbo.students
                WHERE id <> ?
                  AND merged_into_student_id IS NULL
                  AND (
                      LTRIM(RTRIM(uic)) COLLATE DATABASE_DEFAULT = ?
                      OR LTRIM(RTRIM(state_student_id)) COLLATE DATABASE_DEFAULT = ?
                  )
                ORDER BY id ASC
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, excludeStudentId);
            ps.setString(2, uic);
            ps.setString(3, uic);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("id") : null;
            }
        }
    }

    private static void upsertQueueMatched(
            Connection conn,
            long studentId,
            String batchKey,
            long batchId,
            String uic,
            String confidence,
            String note,
            long actorUserId) throws SQLException {
        int updated;
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE dbo.cepi_uic_resolution_queue
                SET status = N'matched',
                    matched_uic = ?,
                    request_batch_key = COALESCE(request_batch_key, ?),
                    uic_request_id = ?,
                    match_confidence = ?,
                    notes = ?,
                    resolved_at = SYSUTCDATETIME(),
                    resolved_by_user_id = ?
                WHERE student_id = ?
                  AND status COLLATE DATABASE_DEFAULT IN (N'pending_request', N'exported', N'conflict', N'error')
                """)) {
            ps.setString(1, uic);
            ps.setString(2, batchKey);
            ps.setLong(3, batchId);
            ps.setString(4, confidence);
            ps.setString(5, truncate(note, 400));
            ps.setLong(6, actorUserId);
            ps.setLong(7, studentId);
            updated = ps.executeUpdate();
        }
        if (updated == 0) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.cepi_uic_resolution_queue
                        (student_id, request_batch_key, status, matched_uic, uic_request_id,
                         match_confidence, notes, resolved_at, resolved_by_user_id)
                    VALUES (?, ?, N'matched', ?, ?, ?, ?, SYSUTCDATETIME(), ?)
                    """)) {
                ps.setLong(1, studentId);
                ps.setString(2, batchKey);
                ps.setString(3, uic);
                ps.setLong(4, batchId);
                ps.setString(5, confidence);
                ps.setString(6, truncate(note, 400));
                ps.setLong(7, actorUserId);
                ps.executeUpdate();
            }
        }
    }

    private static void upsertQueueFailure(
            Connection conn,
            long studentId,
            String batchKey,
            long batchId,
            String queueStatus,
            String confidence,
            String note) throws SQLException {
        int updated;
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE dbo.cepi_uic_resolution_queue
                SET status = ?,
                    request_batch_key = COALESCE(request_batch_key, ?),
                    uic_request_id = ?,
                    match_confidence = ?,
                    notes = ?,
                    resolved_at = NULL,
                    resolved_by_user_id = NULL
                WHERE student_id = ?
                  AND status COLLATE DATABASE_DEFAULT IN (N'pending_request', N'exported', N'conflict', N'error')
                """)) {
            ps.setString(1, queueStatus);
            ps.setString(2, batchKey);
            ps.setLong(3, batchId);
            ps.setString(4, truncate(confidence, 24));
            ps.setString(5, truncate(note, 400));
            ps.setLong(6, studentId);
            updated = ps.executeUpdate();
        }
        if (updated == 0) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.cepi_uic_resolution_queue
                        (student_id, request_batch_key, status, uic_request_id, match_confidence, notes)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """)) {
                ps.setLong(1, studentId);
                ps.setString(2, batchKey);
                ps.setString(3, queueStatus);
                ps.setLong(4, batchId);
                ps.setString(5, truncate(confidence, 24));
                ps.setString(6, truncate(note, 400));
                ps.executeUpdate();
            }
        }
    }

    private static String buildConflictNote(ParsedRow row) {
        StringBuilder sb = new StringBuilder("CEPI conflict");
        if (row.errorCode() != null) {
            sb.append(" [").append(row.errorCode()).append(']');
        }
        if (!row.candidateUics().isEmpty()) {
            sb.append(" candidates=").append(String.join(",", row.candidateUics()));
        }
        if (row.message() != null) {
            sb.append(": ").append(row.message());
        }
        return truncate(sb.toString(), 400);
    }

    private static String buildErrorNote(ParsedRow row) {
        StringBuilder sb = new StringBuilder("CEPI error");
        if (row.errorCode() != null) {
            sb.append(" [").append(row.errorCode()).append(']');
        }
        if (row.message() != null) {
            sb.append(": ").append(row.message());
        }
        return truncate(sb.toString(), 400);
    }

    private static String formatCepiSchoolYear(SchoolYearMeta year) {
        if (year.name() != null) {
            String trimmed = year.name().strip();
            Matcher full = FULL_YEAR_PATTERN.matcher(trimmed);
            if (full.matches()) {
                return full.group(1) + "-" + full.group(2);
            }
            Matcher shortM = SHORT_YEAR_PATTERN.matcher(trimmed);
            if (shortM.matches()) {
                String start = shortM.group(1);
                String endTwo = shortM.group(2);
                String century = start.substring(0, 2);
                return start + "-" + century + endTwo;
            }
        }
        if (year.startsOn() != null && year.endsOn() != null) {
            return year.startsOn().getYear() + "-" + year.endsOn().getYear();
        }
        return "2026-2027";
    }

    private static String generateBatchKey() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase(Locale.ROOT);
        return "UIC-" + BATCH_KEY_FMT.format(Instant.now()) + "-" + suffix;
    }

    private static String normalizeBuildingCodeOrFallback(String raw, String fallbackDistrictCode) {
        String cleaned = trimToNull(raw);
        return (cleaned != null && FIVE_DIGITS.matcher(cleaned).matches()) ? cleaned : fallbackDistrictCode;
    }

    private static LocalDate toLocalDate(java.sql.Date date) {
        return date == null ? null : date.toLocalDate();
    }

    private static Instant toUtcInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    private static Long getNullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }

    private static String safeText(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.strip();
    }
}
