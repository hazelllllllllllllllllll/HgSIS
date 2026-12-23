package org.hydrogen.domain.grading.transcript.pesc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.ferpa.FerpaComplianceModels;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.FerpaDisclosureLogRow;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.RecordDisclosureRequest;
import org.hydrogen.domain.ferpa.FerpaComplianceService;
import org.hydrogen.domain.grading.transcript.TranscriptAccessDeniedException;
import org.hydrogen.domain.grading.transcript.TranscriptNotFoundException;
import org.hydrogen.domain.grading.transcript.TranscriptPdfService;
import org.hydrogen.domain.grading.transcript.TranscriptSummary;
import org.hydrogen.domain.grading.transcript.TranscriptSummaryService;
import org.hydrogen.domain.grading.transcript.TranscriptValidationException;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.ClassRankInfo;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.PescExportBundle;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.PescExportHistoryRow;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.PescExportRequest;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.PescTranscriptDocumentData;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.RecipientInfo;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.SendingSchoolInfo;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.StudentIdentity;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildTransferBlockedException;
import org.hydrogen.domain.registrar.RegistrarLifecycleService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for PESC High School Transcript XML v1.6.0 exports, Parchment-compatible ZIP
 * bundles (PESC XML + optional Official PDF + SHA-256 {@code manifest.json}), statutory
 * missing-child hold enforcement, and atomic FERPA {@code 34 CFR § 99.32} disclosure logging.
 */
public class PescTranscriptExportService {

    private static final int LOCK_TIMEOUT_SECONDS = 10;
    private static final int DEFAULT_HISTORY_LIMIT = 50;
    private static final int MAX_HISTORY_LIMIT = 200;
    private static final int MAX_RECIPIENT_NAME_LENGTH = 240;
    private static final int MAX_RECIPIENT_ORG_LENGTH = 240;
    private static final int MAX_CEEB_CODE_LENGTH = 16;

    private static final DateTimeFormatter DOC_ID_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);

    private static final List<String> FERPA_RECORD_CATEGORIES =
            List.of("academic_transcript", "pesc_etranscript_xml");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private record ExportScope(boolean districtWide, Set<Long> schoolIds) {
        static final ExportScope NONE = new ExportScope(false, Set.of());

        boolean hasAny() {
            return districtWide || !schoolIds.isEmpty();
        }
    }

    private record LoadedStudentSchool(
            StudentIdentity student,
            SendingSchoolInfo school) {}

    private final StudentScopeService studentScopeService;
    private final TranscriptSummaryService summaryService;
    private final TranscriptPdfService pdfService;
    private final FerpaComplianceService ferpaService;
    private final RegistrarLifecycleService registrarService;
    private final AppLockService appLock;
    private final PescHighSchoolTranscriptXmlWriter xmlWriter;
    private final Clock clock;

    public PescTranscriptExportService(
            StudentScopeService studentScopeService,
            TranscriptSummaryService summaryService,
            TranscriptPdfService pdfService,
            FerpaComplianceService ferpaService,
            RegistrarLifecycleService registrarService) {
        this(
                studentScopeService,
                summaryService,
                pdfService,
                ferpaService,
                registrarService,
                new AppLockService(),
                new PescHighSchoolTranscriptXmlWriter(),
                Clock.systemUTC());
    }

    public PescTranscriptExportService(
            StudentScopeService studentScopeService,
            TranscriptSummaryService summaryService,
            TranscriptPdfService pdfService,
            FerpaComplianceService ferpaService,
            RegistrarLifecycleService registrarService,
            AppLockService appLock) {
        this(
                studentScopeService,
                summaryService,
                pdfService,
                ferpaService,
                registrarService,
                appLock,
                new PescHighSchoolTranscriptXmlWriter(),
                Clock.systemUTC());
    }

    PescTranscriptExportService(
            StudentScopeService studentScopeService,
            TranscriptSummaryService summaryService,
            TranscriptPdfService pdfService,
            FerpaComplianceService ferpaService,
            RegistrarLifecycleService registrarService,
            AppLockService appLock,
            PescHighSchoolTranscriptXmlWriter xmlWriter,
            Clock clock) {
        this.studentScopeService = Objects.requireNonNull(studentScopeService, "studentScopeService");
        this.summaryService = Objects.requireNonNull(summaryService, "summaryService");
        this.pdfService = Objects.requireNonNull(pdfService, "pdfService");
        this.ferpaService = Objects.requireNonNull(ferpaService, "ferpaService");
        this.registrarService = Objects.requireNonNull(registrarService, "registrarService");
        this.appLock = Objects.requireNonNull(appLock, "appLock");
        this.xmlWriter = Objects.requireNonNull(xmlWriter, "xmlWriter");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---- Authorization Checks ---------------------------------------------------------------------------

    /**
     * Returns {@code true} if {@code actorUserId} holds {@code registrar.pesc_export} with home-school
     * (or district-wide) reach covering {@code studentId}. Host-school ({@code center_program}) staff
     * and cross-school staff are strictly denied.
     */
    public boolean canExportPesc(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || studentId <= 0) {
            return false;
        }
        if (!studentScopeService.canView(ds, actorUserId, studentId)) {
            return false;
        }
        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.students AS s
                        WHERE s.id = ?
                          AND EXISTS (
                              SELECT 1
                              FROM dbo.user_role_assignments AS ura
                              JOIN dbo.roles AS r ON r.id = ura.role_id
                              JOIN dbo.users AS u ON u.id = ura.user_id
                              JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                              WHERE ura.user_id = ?
                                AND ura.active = 1
                                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                AND u.status COLLATE DATABASE_DEFAULT = N'active'
                                AND r.reach COLLATE DATABASE_DEFAULT IN (N'open_enrollments', N'all_enrollments', N'caseload')
                                AND rp.permission_key COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                                AND (
                                    ura.school_id IS NULL
                                    OR EXISTS (
                                        SELECT 1
                                        FROM dbo.enrollments AS e
                                        WHERE e.student_id = s.id
                                          AND e.school_id = ura.school_id
                                          AND e.is_primary = 1
                                          AND e.enrollment_role COLLATE DATABASE_DEFAULT <> N'center_program'
                                          AND (r.reach COLLATE DATABASE_DEFAULT = N'all_enrollments' OR e.end_date IS NULL)
                                    )
                                    OR (
                                        NOT EXISTS (
                                            SELECT 1
                                            FROM dbo.enrollments AS ep
                                            WHERE ep.student_id = s.id AND ep.is_primary = 1
                                        )
                                        AND NOT EXISTS (
                                            SELECT 1
                                            FROM dbo.enrollments AS ec
                                            WHERE ec.student_id = s.id
                                              AND ec.school_id = ura.school_id
                                              AND ec.enrollment_role COLLATE DATABASE_DEFAULT = N'center_program'
                                        )
                                        AND s.school_id = ura.school_id
                                    )
                                )
                          )
                        """)
                .params(studentId, actorUserId, PescTranscriptModels.PERM_PESC_EXPORT)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    /** Returns {@code true} if {@code actorUserId} holds {@code registrar.pesc_export} at any school or district-wide. */
    public boolean hasAnyPescExportAccess(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        return resolveExportScope(ds, actorUserId).hasAny();
    }

    // ---- Export Workflow --------------------------------------------------------------------------------

    /**
     * Generates a PESC High School Transcript XML v1.6.0 document or Parchment-compatible ZIP bundle,
     * enforces the statutory missing-child hold guard, and atomically records both the immutable FERPA
     * disclosure log ({@code dbo.ferpa_disclosure_logs}) and the export ledger row
     * ({@code dbo.pesc_transcript_exports}).
     */
    public PescExportBundle exportTranscript(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            PescExportRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");

        if (!canExportPesc(ds, actorUserId, req.studentId())) {
            throw new TranscriptAccessDeniedException(
                    "You do not have home-school PESC transcript export permission for this student.");
        }

        // Validate request fields before touching downstream services or persistence.
        String exportFormat = normalizeExportFormat(req.exportFormat());
        String recipientName = requireText(req.recipientName(), "Recipient name", MAX_RECIPIENT_NAME_LENGTH);
        String recipientCeebCode = optionalText(req.recipientCeebCode(), "Recipient CEEB code", MAX_CEEB_CODE_LENGTH);
        String recipientOrganization = optionalText(
                req.recipientOrganization(), "Recipient organization", MAX_RECIPIENT_ORG_LENGTH);
        String ferpaExceptionCode = normalizeFerpaExceptionCode(req.ferpaExceptionCode());
        Long transferRequestId = req.recordsTransferRequestId();
        if (transferRequestId != null && transferRequestId <= 0) {
            throw new TranscriptValidationException("Records transfer request ID must be positive.");
        }
        boolean effectiveIncludePdf =
                PescTranscriptModels.FORMAT_PARCHMENT_BUNDLE_ZIP.equals(exportFormat) && req.includeOfficialPdf();

        // Statutory MCL 380.1134 / 380.1135(5) missing-child hold guard: alert commits in its own
        // transaction and throws MissingChildTransferBlockedException before any export or FERPA log.
        enforceNoActiveMissingChildHold(
                ds, actorUserId, req.studentId(), recipientName, recipientOrganization, districtSlug);

        JdbcClient readJdbc = JdbcClient.create(ds);
        if (transferRequestId != null) {
            verifyRecordsTransferRequest(readJdbc, transferRequestId, req.studentId());
        }

        LoadedStudentSchool loaded = loadStudentAndSchool(readJdbc, req.studentId());
        StudentIdentity student = loaded.student();
        SendingSchoolInfo sendingSchool = loaded.school();
        TranscriptSummary summary = summaryService.summarize(ds, req.studentId());
        ClassRankInfo classRank = resolveClassRank(readJdbc, student, sendingSchool.schoolId(), summary);
        String actorDisplayName = loadUserDisplayName(readJdbc, actorUserId);

        Instant generatedAtUtc = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        String documentId = buildDocumentId(districtSlug, student.sisId(), generatedAtUtc);
        RecipientInfo recipient = new RecipientInfo(recipientName, recipientCeebCode, recipientOrganization);

        PescTranscriptDocumentData docData = new PescTranscriptDocumentData(
                documentId,
                generatedAtUtc,
                sendingSchool,
                recipient,
                student,
                summary,
                classRank);
        byte[] xmlBytes = xmlWriter.write(docData);
        String pescXmlSha256 = sha256Hex(xmlBytes);

        String safeSisId = sanitizeFilenameToken(student.sisId());
        String xmlEntryFilename = "pesc-transcript-" + safeSisId + ".xml";

        final byte[] payloadBytes;
        final String downloadFilename;
        final String contentType;
        if (PescTranscriptModels.FORMAT_PARCHMENT_BUNDLE_ZIP.equals(exportFormat)) {
            byte[] pdfBytes = null;
            String pdfFilename = null;
            String pdfSha256 = null;
            if (effectiveIncludePdf) {
                LocalDate issuedDate = LocalDate.now(pdfService.districtZone());
                pdfBytes = pdfService.renderTranscriptPdf(ds, req.studentId(), true, actorDisplayName, issuedDate);
                pdfFilename = "official-transcript-" + safeSisId + ".pdf";
                pdfSha256 = sha256Hex(pdfBytes);
            }
            byte[] manifestBytes = buildParchmentManifestJson(
                    districtSlug,
                    documentId,
                    generatedAtUtc,
                    student,
                    sendingSchool,
                    recipient,
                    ferpaExceptionCode,
                    xmlEntryFilename,
                    xmlBytes.length,
                    pescXmlSha256,
                    pdfFilename,
                    pdfBytes == null ? 0 : pdfBytes.length,
                    pdfSha256);
            payloadBytes = packageParchmentZip(
                    generatedAtUtc, xmlEntryFilename, xmlBytes, pdfFilename, pdfBytes, manifestBytes);
            downloadFilename = "parchment-transcript-" + safeSisId + ".zip";
            contentType = PescTranscriptModels.CONTENT_TYPE_PARCHMENT_ZIP;
        } else {
            payloadBytes = xmlBytes;
            downloadFilename = xmlEntryFilename;
            contentType = PescTranscriptModels.CONTENT_TYPE_PESC_XML;
        }

        String legitimateInterestBasis = buildDisclosureBasis(exportFormat, documentId, recipientCeebCode);
        long bundleSizeBytes = payloadBytes.length;

        PescExportHistoryRow savedRow = appLock.withTransactionLock(
                ds,
                "transcript:pesc:" + req.studentId(),
                LOCK_TIMEOUT_SECONDS,
                txJdbc -> runAsActorInTransaction(ds, actorUserId, () -> {
                    if (transferRequestId != null) {
                        verifyRecordsTransferRequest(txJdbc, transferRequestId, req.studentId());
                    }

                    FerpaDisclosureLogRow disclosure = ferpaService.recordDisclosure(
                            ds,
                            actorUserId,
                            new RecordDisclosureRequest(
                                    req.studentId(),
                                    recipientName,
                                    recipientOrganization,
                                    ferpaExceptionCode,
                                    legitimateInterestBasis,
                                    FERPA_RECORD_CATEGORIES,
                                    true,
                                    null,
                                    PescTranscriptModels.SOURCE_ACTION_PESC_EXPORT));

                    long exportId = txJdbc.sql("""
                            INSERT INTO dbo.pesc_transcript_exports (
                                student_id,
                                school_id,
                                records_transfer_request_id,
                                ferpa_disclosure_log_id,
                                export_format,
                                recipient_name,
                                recipient_ceeb_code,
                                recipient_organization,
                                ferpa_exception_code,
                                document_id,
                                pesc_xml_sha256,
                                bundle_size_bytes,
                                include_official_pdf,
                                status,
                                exported_by_user_id,
                                exported_at
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME());
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                            """)
                            .params(
                                    req.studentId(),
                                    sendingSchool.schoolId(),
                                    nullableBigInt(transferRequestId),
                                    disclosure.id(),
                                    exportFormat,
                                    recipientName,
                                    nullableText(recipientCeebCode),
                                    nullableText(recipientOrganization),
                                    ferpaExceptionCode,
                                    documentId,
                                    pescXmlSha256,
                                    bundleSizeBytes,
                                    effectiveIncludePdf ? 1 : 0,
                                    PescTranscriptModels.STATUS_GENERATED,
                                    actorUserId)
                            .query(Long.class)
                            .single();

                    return loadHistoryRowById(txJdbc, exportId);
                }));

        return new PescExportBundle(savedRow, downloadFilename, contentType, payloadBytes);
    }

    // ---- History Listing --------------------------------------------------------------------------------

    /**
     * Lists recent PESC transcript exports visible within {@code actorUserId}'s home-school and student
     * scope, optionally filtered to a single {@code studentIdFilter}.
     */
    public List<PescExportHistoryRow> listRecentExports(
            DataSource ds,
            long actorUserId,
            Long studentIdFilter,
            int limit) {
        Objects.requireNonNull(ds, "ds");
        ExportScope exportScope = resolveExportScope(ds, actorUserId);
        if (!exportScope.hasAny()) {
            throw new TranscriptAccessDeniedException(
                    "You do not have permission to view PESC transcript export history.");
        }
        if (studentIdFilter != null && !canExportPesc(ds, actorUserId, studentIdFilter)) {
            throw new TranscriptAccessDeniedException(
                    "You do not have home-school PESC export access for this student.");
        }

        ScopeFilter viewFilter = studentScopeService.viewFilter(ds, actorUserId);
        if (viewFilter.isNone()) {
            return List.of();
        }

        int capped = limit <= 0 ? DEFAULT_HISTORY_LIMIT : Math.min(limit, MAX_HISTORY_LIMIT);

        List<Object> params = new ArrayList<>();
        params.add(capped);

        StringBuilder sql = new StringBuilder("""
                SELECT TOP (?)
                       e.id,
                       e.student_id,
                       s.sis_id AS student_sis_id,
                       s.first_name,
                       s.last_name,
                       e.school_id,
                       e.export_format,
                       e.recipient_name,
                       e.recipient_ceeb_code,
                       e.recipient_organization,
                       e.ferpa_exception_code,
                       e.ferpa_disclosure_log_id,
                       e.records_transfer_request_id,
                       e.document_id,
                       e.pesc_xml_sha256,
                       e.bundle_size_bytes,
                       e.include_official_pdf,
                       e.status,
                       e.exported_at
                FROM dbo.pesc_transcript_exports AS e
                JOIN dbo.students AS s ON s.id = e.student_id
                WHERE""");
        sql.append(' ').append(viewFilter.sql());
        params.addAll(viewFilter.params());

        if (!exportScope.districtWide()) {
            String placeholders = String.join(", ", Collections.nCopies(exportScope.schoolIds().size(), "?"));
            sql.append(" AND e.school_id IN (").append(placeholders).append(')');
            params.addAll(exportScope.schoolIds());
        }
        if (studentIdFilter != null) {
            sql.append(" AND e.student_id = ?");
            params.add(studentIdFilter);
        }

        sql.append(" ORDER BY e.exported_at DESC, e.id DESC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(PescTranscriptExportService::mapHistoryRow)
                .list();
    }

    // ---- Internal Helpers -------------------------------------------------------------------------------

    private ExportScope resolveExportScope(DataSource ds, long actorUserId) {
        if (actorUserId <= 0) {
            return ExportScope.NONE;
        }
        List<Long> schoolIds = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT ura.school_id
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND r.reach COLLATE DATABASE_DEFAULT IN (N'open_enrollments', N'all_enrollments', N'caseload')
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                        """)
                .params(actorUserId, PescTranscriptModels.PERM_PESC_EXPORT)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    return rs.wasNull() ? null : schoolId;
                })
                .list();
        if (schoolIds.isEmpty()) {
            return ExportScope.NONE;
        }
        Set<Long> scoped = new LinkedHashSet<>();
        for (Long schoolId : schoolIds) {
            if (schoolId == null) {
                return new ExportScope(true, Set.of());
            }
            scoped.add(schoolId);
        }
        return new ExportScope(false, Set.copyOf(scoped));
    }

    private void enforceNoActiveMissingChildHold(
            DataSource ds,
            long actorUserId,
            long studentId,
            String recipientName,
            String recipientOrganization,
            String districtSlug) {
        if (!registrarService.hasActiveMissingChildFlag(ds, studentId)) {
            return;
        }

        record ActiveFlag(long id, String agency, String phone, String caseRef) {}
        ActiveFlag activeFlag = JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (1) id, law_enforcement_agency, agency_phone, case_reference
                        FROM dbo.student_missing_child_flags
                        WHERE student_id = ?
                          AND status COLLATE DATABASE_DEFAULT = N'active'
                        ORDER BY id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> new ActiveFlag(
                        rs.getLong("id"),
                        rs.getString("law_enforcement_agency"),
                        rs.getString("agency_phone"),
                        rs.getString("case_reference")))
                .optional()
                .orElse(null);

        if (activeFlag == null) {
            return;
        }

        record ActorInfo(String displayName, String email) {}
        ActorInfo actor = JdbcClient.create(ds)
                .sql("SELECT display_name, email FROM dbo.users WHERE id = ?")
                .param(actorUserId)
                .query((rs, n) -> new ActorInfo(rs.getString("display_name"), rs.getString("email")))
                .optional()
                .orElse(new ActorInfo("Staff User #" + actorUserId, null));

        String requesterName = firstNonBlank(recipientName, actor.displayName(), "Staff User #" + actorUserId);
        if (requesterName.length() > MAX_RECIPIENT_NAME_LENGTH) {
            requesterName = requesterName.substring(0, MAX_RECIPIENT_NAME_LENGTH);
        }
        String requesterSchool = firstNonBlank(recipientOrganization, districtSlug, null);
        if (requesterSchool != null && requesterSchool.length() > MAX_RECIPIENT_ORG_LENGTH) {
            requesterSchool = requesterSchool.substring(0, MAX_RECIPIENT_ORG_LENGTH);
        }
        String requesterContact = actor.email() != null && !actor.email().isBlank()
                ? actor.email().trim()
                : null;
        if (requesterContact != null && requesterContact.length() > MAX_RECIPIENT_NAME_LENGTH) {
            requesterContact = requesterContact.substring(0, MAX_RECIPIENT_NAME_LENGTH);
        }

        final String finalRequesterName = requesterName;
        final String finalRequesterSchool = requesterSchool;
        final String finalRequesterContact = requesterContact;

        // Commit the law-enforcement alert in its own audited transaction before throwing.
        TransactionTemplate alertTx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        Long alertId = alertTx.execute(status -> runAsActorInTransaction(ds, actorUserId, () -> JdbcClient.create(ds)
                .sql("""
                        INSERT INTO dbo.missing_child_request_alerts
                            (flag_id, student_id, requester_name, requester_school, requester_contact, notes)
                        VALUES (?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(
                        activeFlag.id(),
                        studentId,
                        finalRequesterName,
                        nullableText(finalRequesterSchool),
                        nullableText(finalRequesterContact),
                        "Blocked PESC electronic transcript export attempt.")
                .query(Long.class)
                .single()));

        throw new MissingChildTransferBlockedException(
                studentId,
                activeFlag.id(),
                alertId == null ? 0L : alertId,
                activeFlag.agency(),
                activeFlag.phone(),
                activeFlag.caseRef(),
                "PESC electronic transcript export blocked under MCL 380.1134 / 380.1135(5): active "
                        + "missing-child hold (Case " + activeFlag.caseRef() + "). Contact "
                        + activeFlag.agency() + " at " + activeFlag.phone()
                        + " immediately without notifying the requester.");
    }

    private static void verifyRecordsTransferRequest(JdbcClient jdbc, long transferRequestId, long studentId) {
        record TransferMeta(long id, Long studentId) {}
        TransferMeta meta = jdbc.sql("""
                        SELECT id, student_id
                        FROM dbo.records_transfer_requests
                        WHERE id = ?
                        """)
                .param(transferRequestId)
                .query((rs, n) -> new TransferMeta(rs.getLong("id"), nullableLong(rs, "student_id")))
                .optional()
                .orElseThrow(() -> new TranscriptValidationException(
                        "Records transfer request not found: " + transferRequestId));
        if (meta.studentId() != null && meta.studentId().longValue() != studentId) {
            throw new TranscriptValidationException(
                    "Records transfer request " + transferRequestId + " belongs to a different student.");
        }
    }

    private static LoadedStudentSchool loadStudentAndSchool(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT st.id,
                               st.sis_id,
                               COALESCE(st.state_student_id, st.uic) AS state_student_id,
                               st.first_name,
                               st.middle_name,
                               st.last_name,
                               st.generation_code,
                               st.birth_date,
                               COALESCE(pe.grade_level, st.grade_level) AS grade_level,
                               st.graduation_cohort_year,
                               st.graduation_date,
                               COALESCE(pe.school_id, st.school_id) AS home_school_id,
                               sc.name AS school_name,
                               sc.state_school_code,
                               sc.ceeb_code,
                               sc.nces_school_id,
                               d.name AS district_name
                        FROM dbo.students AS st
                        OUTER APPLY (
                            SELECT TOP (1) e.school_id, e.grade_level
                            FROM dbo.enrollments AS e
                            WHERE e.student_id = st.id AND e.is_primary = 1
                            ORDER BY CASE WHEN e.end_date IS NULL THEN 0 ELSE 1 END, e.start_date DESC, e.id DESC
                        ) AS pe
                        JOIN dbo.schools AS sc ON sc.id = COALESCE(pe.school_id, st.school_id)
                        JOIN dbo.districts AS d ON d.id = sc.district_id
                        WHERE st.id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    Date dob = rs.getDate("birth_date");
                    Date gradDate = rs.getDate("graduation_date");
                    int cohortRaw = rs.getInt("graduation_cohort_year");
                    Integer cohort = rs.wasNull() ? null : cohortRaw;
                    StudentIdentity student = new StudentIdentity(
                            rs.getLong("id"),
                            rs.getString("sis_id"),
                            rs.getString("state_student_id"),
                            rs.getString("first_name"),
                            rs.getString("middle_name"),
                            rs.getString("last_name"),
                            rs.getString("generation_code"),
                            dob != null ? dob.toLocalDate() : null,
                            rs.getString("grade_level"),
                            cohort,
                            gradDate != null ? gradDate.toLocalDate() : null);
                    SendingSchoolInfo school = new SendingSchoolInfo(
                            rs.getLong("home_school_id"),
                            rs.getString("school_name"),
                            rs.getString("district_name"),
                            rs.getString("state_school_code"),
                            rs.getString("ceeb_code"),
                            rs.getString("nces_school_id"));
                    return new LoadedStudentSchool(student, school);
                })
                .optional()
                .orElseThrow(() -> new TranscriptNotFoundException("Student not found: " + studentId));
    }

    /**
     * Resolves class rank and class size from the latest non-superseded {@code dbo.report_card_snapshots}
     * row when present, falling back to an exact {@link BigDecimal} live cohort GPA rank query at the
     * student's home school.
     */
    private static ClassRankInfo resolveClassRank(
            JdbcClient jdbc,
            StudentIdentity student,
            long homeSchoolId,
            TranscriptSummary summary) {
        ClassRankInfo snapshotRank = jdbc.sql("""
                        SELECT TOP (1) class_rank, class_size
                        FROM dbo.report_card_snapshots
                        WHERE student_id = ?
                          AND superseded_by_snapshot_id IS NULL
                          AND class_rank IS NOT NULL
                          AND class_size IS NOT NULL
                          AND class_rank > 0
                          AND class_size >= class_rank
                        ORDER BY issued_date DESC, version_number DESC, id DESC
                        """)
                .param(student.studentId())
                .query((rs, n) -> new ClassRankInfo(
                        rs.getInt("class_rank"),
                        rs.getInt("class_size"),
                        "report_card_snapshot"))
                .optional()
                .orElse(null);
        if (snapshotRank != null) {
            return snapshotRank;
        }

        if (summary.gpa().weightedGpa() == null && summary.gpa().unweightedGpa() == null) {
            return null;
        }

        record CohortRow(long studentId, BigDecimal weightedQualityPoints, BigDecimal creditsAttempted) {}
        List<CohortRow> cohortRows;
        if (student.graduationCohortYear() != null) {
            cohortRows = jdbc.sql("""
                            SELECT st.id AS student_id,
                                   SUM(te.weighted_gpa_points * te.credits_attempted) AS quality_points,
                                   SUM(te.credits_attempted) AS credits_attempted
                            FROM dbo.students AS st
                            OUTER APPLY (
                                SELECT TOP (1) e.school_id
                                FROM dbo.enrollments AS e
                                WHERE e.student_id = st.id AND e.is_primary = 1
                                ORDER BY CASE WHEN e.end_date IS NULL THEN 0 ELSE 1 END, e.start_date DESC, e.id DESC
                            ) AS pe
                            JOIN dbo.transcript_entries AS te ON te.student_id = st.id
                            WHERE COALESCE(pe.school_id, st.school_id) = ?
                              AND st.graduation_cohort_year = ?
                              AND te.retake_excluded = 0
                              AND te.credits_attempted > 0
                            GROUP BY st.id
                            """)
                    .params(homeSchoolId, student.graduationCohortYear())
                    .query((rs, n) -> new CohortRow(
                            rs.getLong("student_id"),
                            rs.getBigDecimal("quality_points"),
                            rs.getBigDecimal("credits_attempted")))
                    .list();
        } else if (student.gradeLevel() != null && !student.gradeLevel().isBlank()) {
            cohortRows = jdbc.sql("""
                            SELECT st.id AS student_id,
                                   SUM(te.weighted_gpa_points * te.credits_attempted) AS quality_points,
                                   SUM(te.credits_attempted) AS credits_attempted
                            FROM dbo.students AS st
                            OUTER APPLY (
                                SELECT TOP (1) e.school_id, e.grade_level
                                FROM dbo.enrollments AS e
                                WHERE e.student_id = st.id AND e.is_primary = 1
                                ORDER BY CASE WHEN e.end_date IS NULL THEN 0 ELSE 1 END, e.start_date DESC, e.id DESC
                            ) AS pe
                            JOIN dbo.transcript_entries AS te ON te.student_id = st.id
                            WHERE COALESCE(pe.school_id, st.school_id) = ?
                              AND COALESCE(pe.grade_level, st.grade_level) COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                              AND te.retake_excluded = 0
                              AND te.credits_attempted > 0
                            GROUP BY st.id
                            """)
                    .params(homeSchoolId, student.gradeLevel().trim())
                    .query((rs, n) -> new CohortRow(
                            rs.getLong("student_id"),
                            rs.getBigDecimal("quality_points"),
                            rs.getBigDecimal("credits_attempted")))
                    .list();
        } else {
            return null;
        }

        if (cohortRows.isEmpty()) {
            return null;
        }

        Map<Long, BigDecimal> gpas = new LinkedHashMap<>();
        for (CohortRow row : cohortRows) {
            if (row.creditsAttempted() != null && row.creditsAttempted().signum() > 0 && row.weightedQualityPoints() != null) {
                BigDecimal gpa = row.weightedQualityPoints().divide(row.creditsAttempted(), 3, RoundingMode.HALF_UP);
                gpas.put(row.studentId(), gpa);
            }
        }
        BigDecimal studentGpa = gpas.get(student.studentId());
        if (studentGpa == null) {
            return null;
        }

        int strictlyHigher = 0;
        for (BigDecimal otherGpa : gpas.values()) {
            if (otherGpa.compareTo(studentGpa) > 0) {
                strictlyHigher++;
            }
        }
        return new ClassRankInfo(strictlyHigher + 1, gpas.size(), "live_cohort_gpa");
    }

    private static String loadUserDisplayName(JdbcClient jdbc, long actorUserId) {
        return jdbc.sql("SELECT display_name FROM dbo.users WHERE id = ?")
                .param(actorUserId)
                .query(String.class)
                .optional()
                .filter(s -> !s.isBlank())
                .orElse("School Registrar");
    }

    private static PescExportHistoryRow loadHistoryRowById(JdbcClient jdbc, long exportId) {
        return jdbc.sql("""
                        SELECT e.id,
                               e.student_id,
                               s.sis_id AS student_sis_id,
                               s.first_name,
                               s.last_name,
                               e.school_id,
                               e.export_format,
                               e.recipient_name,
                               e.recipient_ceeb_code,
                               e.recipient_organization,
                               e.ferpa_exception_code,
                               e.ferpa_disclosure_log_id,
                               e.records_transfer_request_id,
                               e.document_id,
                               e.pesc_xml_sha256,
                               e.bundle_size_bytes,
                               e.include_official_pdf,
                               e.status,
                               e.exported_at
                        FROM dbo.pesc_transcript_exports AS e
                        JOIN dbo.students AS s ON s.id = e.student_id
                        WHERE e.id = ?
                        """)
                .param(exportId)
                .query(PescTranscriptExportService::mapHistoryRow)
                .single();
    }

    private static PescExportHistoryRow mapHistoryRow(ResultSet rs, int rowNum) throws SQLException {
        String first = rs.getString("first_name");
        String last = rs.getString("last_name");
        String studentName = ((first == null ? "" : first.trim()) + " " + (last == null ? "" : last.trim())).trim();
        return new PescExportHistoryRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getString("student_sis_id"),
                studentName,
                rs.getLong("school_id"),
                rs.getString("export_format"),
                rs.getString("recipient_name"),
                rs.getString("recipient_ceeb_code"),
                rs.getString("recipient_organization"),
                rs.getString("ferpa_exception_code"),
                nullableLong(rs, "ferpa_disclosure_log_id"),
                nullableLong(rs, "records_transfer_request_id"),
                rs.getString("document_id"),
                rs.getString("pesc_xml_sha256"),
                rs.getLong("bundle_size_bytes"),
                rs.getBoolean("include_official_pdf"),
                rs.getString("status"),
                readUtcInstant(rs, "exported_at"));
    }

    private static byte[] buildParchmentManifestJson(
            String districtSlug,
            String documentId,
            Instant generatedAtUtc,
            StudentIdentity student,
            SendingSchoolInfo sendingSchool,
            RecipientInfo recipient,
            String ferpaExceptionCode,
            String xmlFilename,
            int xmlSizeBytes,
            String xmlSha256,
            String pdfFilename,
            int pdfSizeBytes,
            String pdfSha256) {
        Map<String, Object> studentMap = new LinkedHashMap<>();
        studentMap.put("studentId", student.studentId());
        studentMap.put("sisId", student.sisId());
        studentMap.put("stateStudentId", student.stateStudentId());
        studentMap.put("fullName", student.fullName());

        Map<String, Object> schoolMap = new LinkedHashMap<>();
        schoolMap.put("schoolId", sendingSchool.schoolId());
        schoolMap.put("name", sendingSchool.schoolName());
        schoolMap.put("stateSchoolCode", sendingSchool.stateSchoolCode());
        schoolMap.put("ceebCode", sendingSchool.ceebCode());
        schoolMap.put("ncesSchoolId", sendingSchool.ncesSchoolId());

        Map<String, Object> recipientMap = new LinkedHashMap<>();
        recipientMap.put("name", recipient.name());
        recipientMap.put("ceebCode", recipient.ceebCode());
        recipientMap.put("organization", recipient.organization());

        List<Map<String, Object>> files = new ArrayList<>();
        Map<String, Object> xmlFile = new LinkedHashMap<>();
        xmlFile.put("filename", xmlFilename);
        xmlFile.put("contentType", PescTranscriptModels.CONTENT_TYPE_PESC_XML);
        xmlFile.put("sizeBytes", xmlSizeBytes);
        xmlFile.put("sha256", xmlSha256);
        files.add(xmlFile);

        if (pdfFilename != null && pdfSha256 != null) {
            Map<String, Object> pdfFile = new LinkedHashMap<>();
            pdfFile.put("filename", pdfFilename);
            pdfFile.put("contentType", "application/pdf");
            pdfFile.put("sizeBytes", pdfSizeBytes);
            pdfFile.put("sha256", pdfSha256);
            files.add(pdfFile);
        }

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schemaVersion", "1.0");
        manifest.put("bundleFormat", PescTranscriptModels.FORMAT_PARCHMENT_BUNDLE_ZIP);
        manifest.put("pescMessageNamespace", PescHighSchoolTranscriptXmlWriter.NS_HIGH_SCHOOL_TRANSCRIPT);
        manifest.put("documentId", documentId);
        manifest.put("generatedAtUtc", DateTimeFormatter.ISO_INSTANT.format(generatedAtUtc));
        manifest.put("districtSlug", districtSlug == null ? "" : districtSlug.trim());
        manifest.put("ferpaExceptionCode", ferpaExceptionCode);
        manifest.put("student", studentMap);
        manifest.put("sendingSchool", schoolMap);
        manifest.put("recipient", recipientMap);
        manifest.put("files", files);

        return JSON.writeValueAsString(manifest).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] packageParchmentZip(
            Instant timestampUtc,
            String xmlFilename,
            byte[] xmlBytes,
            String pdfFilename,
            byte[] pdfBytes,
            byte[] manifestBytes) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(xmlBytes.length + manifestBytes.length + 4096);
        long entryTimeMillis = timestampUtc.toEpochMilli();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            writeZipEntry(zos, xmlFilename, xmlBytes, entryTimeMillis);
            if (pdfFilename != null && pdfBytes != null) {
                writeZipEntry(zos, pdfFilename, pdfBytes, entryTimeMillis);
            }
            writeZipEntry(zos, "manifest.json", manifestBytes, entryTimeMillis);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to package Parchment eTranscript ZIP bundle", e);
        }
        return baos.toByteArray();
    }

    private static void writeZipEntry(ZipOutputStream zos, String name, byte[] bytes, long timeMillis)
            throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(timeMillis);
        zos.putNextEntry(entry);
        zos.write(bytes);
        zos.closeEntry();
    }

    private static String normalizeExportFormat(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new TranscriptValidationException("Export format is required.");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!PescTranscriptModels.SUPPORTED_FORMATS.contains(normalized)) {
            throw new TranscriptValidationException("Unsupported PESC export format: " + raw);
        }
        return normalized;
    }

    private static String normalizeFerpaExceptionCode(String raw) {
        String normalized = (raw == null || raw.isBlank())
                ? PescTranscriptModels.DEFAULT_FERPA_EXCEPTION_CODE
                : raw.trim().toLowerCase(Locale.ROOT);
        if (!FerpaComplianceModels.EXCEPTION_CODES.containsKey(normalized)) {
            throw new TranscriptValidationException("Unsupported FERPA exception code: " + normalized);
        }
        if ("health_safety_emergency".equals(normalized)) {
            throw new TranscriptValidationException(
                    "Health/safety emergency disclosures require dedicated emergency disclosure logging.");
        }
        return normalized;
    }

    private static String requireText(String raw, String field, int maxLength) {
        if (raw == null || raw.isBlank()) {
            throw new TranscriptValidationException(field + " is required.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLength) {
            throw new TranscriptValidationException(field + " must be at most " + maxLength + " characters.");
        }
        return trimmed;
    }

    private static String optionalText(String raw, String field, int maxLength) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLength) {
            throw new TranscriptValidationException(field + " must be at most " + maxLength + " characters.");
        }
        return trimmed;
    }

    private static String buildDocumentId(String districtSlug, String sisId, Instant generatedAtUtc) {
        String slugPart = sanitizeFilenameToken(districtSlug == null || districtSlug.isBlank() ? "district" : districtSlug);
        if (slugPart.length() > 24) {
            slugPart = slugPart.substring(0, 24);
        }
        String sisPart = sanitizeFilenameToken(sisId);
        if (sisPart.length() > 32) {
            sisPart = sisPart.substring(0, 32);
        }
        String tsPart = DOC_ID_TIMESTAMP.format(generatedAtUtc);
        String nonce = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT);
        return "PESC-" + slugPart + "-" + sisPart + "-" + tsPart + "-" + nonce;
    }

    private static String buildDisclosureBasis(String exportFormat, String documentId, String recipientCeebCode) {
        StringBuilder sb = new StringBuilder("Electronic high school transcript export (")
                .append(exportFormat)
                .append(", DocumentID ")
                .append(documentId)
                .append(')');
        if (recipientCeebCode != null) {
            sb.append(" to CEEB ").append(recipientCeebCode);
        }
        String basis = sb.toString();
        return basis.length() <= 500 ? basis : basis.substring(0, 500);
    }

    private static String sanitizeFilenameToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        String cleaned = raw.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.isEmpty() ? "unknown" : cleaned;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    private static <T> T runAsActorInTransaction(
            DataSource ds,
            long actorUserId,
            java.util.function.Supplier<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Setting the audit actor for PESC transcript export", null, e);
        }
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object nullableBigInt(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static Instant readUtcInstant(ResultSet rs, String col) throws SQLException {
        LocalDateTime ldt = rs.getObject(col, LocalDateTime.class);
        if (ldt != null) {
            return ldt.toInstant(ZoneOffset.UTC);
        }
        Timestamp ts = rs.getTimestamp(col);
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static String firstNonBlank(String a, String b, String fallback) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        if (b != null && !b.isBlank()) {
            return b.trim();
        }
        return fallback;
    }
}
