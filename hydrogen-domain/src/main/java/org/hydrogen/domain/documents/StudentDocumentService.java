package org.hydrogen.domain.documents;

import static org.hydrogen.domain.documents.StudentDocumentModels.EVENT_ARCHIVE;
import static org.hydrogen.domain.documents.StudentDocumentModels.EVENT_DOWNLOAD;
import static org.hydrogen.domain.documents.StudentDocumentModels.EVENT_LEGAL_HOLD_BLOCKED;
import static org.hydrogen.domain.documents.StudentDocumentModels.EVENT_LINK;
import static org.hydrogen.domain.documents.StudentDocumentModels.EVENT_PREVIEW;
import static org.hydrogen.domain.documents.StudentDocumentModels.EVENT_SUPERSEDE;
import static org.hydrogen.domain.documents.StudentDocumentModels.EVENT_UPLOAD;
import static org.hydrogen.domain.documents.StudentDocumentModels.PERM_DOCUMENTS_MANAGE;
import static org.hydrogen.domain.documents.StudentDocumentModels.STATUS_ACTIVE;
import static org.hydrogen.domain.documents.StudentDocumentModels.STATUS_ARCHIVED;
import static org.hydrogen.domain.documents.StudentDocumentModels.VALID_LINKED_ENTITY_KINDS;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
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
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.documents.DocumentPayloadValidator.ValidatedPayload;
import org.hydrogen.domain.documents.StudentDocumentModels.ConfidentialityTier;
import org.hydrogen.domain.documents.StudentDocumentModels.DecryptedDocumentPayload;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentAccessDeniedException;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentCategory;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentSummary;
import org.hydrogen.domain.documents.StudentDocumentModels.UploadDocumentRequest;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyMaterialZeroizer;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.dr.crypto.WrappedDek;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Service;

/**
 * Encrypted domain service for student cumulative folder documents ({@code V082}).
 *
 * <ul>
 *   <li>Encrypts every uploaded payload with AES-256-GCM envelope v2 ({@link DistrictEnvelopeCipher},
 *       purpose {@value #CRYPTO_PURPOSE}, row-bound AAD {@code student_documents:<documentId>});</li>
 *   <li>Wipes temporary key material via {@link KeyMaterialZeroizer};</li>
 *   <li>Enforces magic-byte validation via {@link DocumentPayloadValidator}, 3-tier confidentiality via
 *       {@link StudentDocumentAccessService}, and active legal-hold archival blocking ({@code V072});</li>
 *   <li>Records every lifecycle action in append-only {@code dbo.student_document_events} inside
 *       {@link ActorContextConnection} transactions.</li>
 * </ul>
 */
@Service
public class StudentDocumentService {

    public static final String CRYPTO_PURPOSE = "student-documents";
    public static final String PROP_KEK = "hydrogen.documents.kek";
    public static final String PROP_KEK_VERSION = "hydrogen.documents.kek-version";
    public static final String DEFAULT_KEK_VERSION = "kek-v1";

    private static final int ENVELOPE_VERSION = 2;
    private static final int MAX_TITLE_LENGTH = 200;
    private static final int MAX_DETAIL_NOTE_LENGTH = 400;
    private static final String CONFORMANCE_KEK_LABEL = "hydrogen-conformance-only-student-documents-kek";

    static final String SELECT_DOCUMENT_COLUMNS = """
            id, student_id, pre_enrollment_packet_id, school_id, category_key, confidentiality_tier,
            title, original_filename, content_type, plaintext_byte_size, plaintext_sha256_hex,
            document_date, expires_on, status, superseded_by_document_id, linked_entity_kind,
            linked_entity_id, uploaded_by_user_id, created_at
            """;

    private final DistrictEnvelopeCipher cipher;
    private final StudentDocumentAccessService accessService;

    @Autowired
    public StudentDocumentService(
            ObjectProvider<KeyRing> customKeyRing,
            Environment environment,
            StudentDocumentAccessService accessService) {
        this(buildCipher(environment, customKeyRing), accessService);
    }

    public StudentDocumentService(
            DistrictEnvelopeCipher cipher,
            StudentDocumentAccessService accessService) {
        this.cipher = Objects.requireNonNull(cipher, "cipher");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
    }

    public StudentDocumentService(
            KeyRing keyRing,
            StudentDocumentAccessService accessService) {
        this(new DistrictEnvelopeCipher(Objects.requireNonNull(keyRing, "keyRing")), accessService);
    }

    // ---- Read / List -----------------------------------------------------------------------------------

    /**
     * Lists documents for {@code studentId}, filtered strictly by {@link StudentDocumentAccessService#canViewDocument}.
     * Archived documents are always excluded; superseded documents are included only when {@code includeSuperseded} is true.
     */
    public List<DocumentSummary> listForStudent(
            DataSource ds,
            long actorUserId,
            long studentId,
            String categoryFilter,
            boolean includeSuperseded) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || studentId <= 0) {
            return List.of();
        }
        String normalizedCategory = null;
        if (categoryFilter != null && !categoryFilter.isBlank()) {
            normalizedCategory = DocumentCategory.fromKey(categoryFilter).key();
        }

        StringBuilder sql = new StringBuilder("SELECT ")
                .append(SELECT_DOCUMENT_COLUMNS)
                .append(" FROM dbo.student_documents WHERE student_id = ? ");
        if (includeSuperseded) {
            sql.append("AND status IN (N'active', N'superseded') ");
        } else {
            sql.append("AND status = N'active' ");
        }
        if (normalizedCategory != null) {
            sql.append("AND category_key = ? ");
        }
        sql.append("ORDER BY created_at DESC, id DESC");

        List<DocumentSummary> rows = new ArrayList<>();
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setLong(1, studentId);
            if (normalizedCategory != null) {
                ps.setString(2, normalizedCategory);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(mapDocumentSummary(rs));
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list student documents for student " + studentId, ex);
        }

        List<DocumentSummary> visible = new ArrayList<>(rows.size());
        for (DocumentSummary doc : rows) {
            if (accessService.canViewDocument(ds, actorUserId, doc)) {
                visible.add(doc);
            }
        }
        return List.copyOf(visible);
    }

    /** Loads metadata for a single document when authorized to view it, or {@link Optional#empty()} otherwise. */
    public Optional<DocumentSummary> findById(DataSource ds, long actorUserId, long documentId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || documentId <= 0) {
            return Optional.empty();
        }
        Optional<DocumentSummary> docOpt = loadSummaryInternal(ds, documentId);
        if (docOpt.isEmpty() || !accessService.canViewDocument(ds, actorUserId, docOpt.get())) {
            return Optional.empty();
        }
        return docOpt;
    }

    // ---- Upload ----------------------------------------------------------------------------------------

    /**
     * Validates magic bytes and filename, enforces minimum confidentiality tier for the category,
     * encrypts payload via AES-256-GCM envelope v2 with row-bound AAD {@code student_documents:<docId>},
     * stores metadata + ciphertext, and logs an immutable {@code upload} chain-of-custody event.
     */
    public DocumentSummary uploadDocument(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            UploadDocumentRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (actorUserId <= 0) {
            throw new IllegalArgumentException("actorUserId must be positive.");
        }
        String slug = normalizeSlug(districtSlug);
        if (req.studentId() == null && req.preEnrollmentPacketId() == null) {
            throw new IllegalArgumentException("Either studentId or preEnrollmentPacketId must be provided.");
        }
        if (req.schoolId() <= 0) {
            throw new IllegalArgumentException("schoolId must be positive.");
        }

        if (req.studentId() != null) {
            if (!accessService.canManageStudentDocuments(ds, actorUserId, req.studentId())
                    || !accessService.hasAnyPermissionAtSchool(
                            ds, actorUserId, req.schoolId(), Set.of(PERM_DOCUMENTS_MANAGE))) {
                throw new DocumentAccessDeniedException(
                        "User " + actorUserId + " is not authorized to upload documents for student " + req.studentId());
            }
        } else if (!accessService.canManagePacketDocuments(ds, actorUserId, req.schoolId())) {
            throw new DocumentAccessDeniedException(
                    "User " + actorUserId + " is not authorized to upload documents for pre-enrollment packet "
                            + req.preEnrollmentPacketId());
        }

        DocumentCategory category = DocumentCategory.fromKey(req.categoryKey());
        ConfidentialityTier effectiveTier = resolveEffectiveTier(category, req.requestedTier(), null);
        String cleanTitle = requireTrimmed(req.title(), "title", MAX_TITLE_LENGTH);
        String cleanLinkKind = normalizeLinkedEntityKind(req.linkedEntityKind(), req.linkedEntityId());
        Long cleanLinkId = cleanLinkKind == null ? null : req.linkedEntityId();

        ValidatedPayload validated = DocumentPayloadValidator.validate(
                req.originalFilename(), req.declaredContentType(), req.rawBytes());

        long newId = inAuditedTx(ds, actorUserId, conn -> {
            long docId = insertDocumentAndBlob(
                    conn,
                    slug,
                    actorUserId,
                    req.studentId(),
                    req.preEnrollmentPacketId(),
                    req.schoolId(),
                    category,
                    effectiveTier,
                    cleanTitle,
                    validated,
                    req.rawBytes(),
                    req.documentDate(),
                    req.expiresOn(),
                    cleanLinkKind,
                    cleanLinkId);

            insertEvent(
                    conn,
                    docId,
                    req.studentId(),
                    EVENT_UPLOAD,
                    actorUserId,
                    "Uploaded " + validated.contentType() + " (" + validated.byteSize() + " bytes)");

            if (cleanLinkKind != null && cleanLinkId != null) {
                insertEvent(
                        conn,
                        docId,
                        req.studentId(),
                        EVENT_LINK,
                        actorUserId,
                        "Linked to " + cleanLinkKind + ":" + cleanLinkId);
            }
            return docId;
        });

        return loadSummaryInternal(ds, newId)
                .orElseThrow(() -> new IllegalStateException("Uploaded document not found after commit: " + newId));
    }

    // ---- Decrypt (Preview / Download) ------------------------------------------------------------------

    /**
     * Authorizes access via {@link StudentDocumentAccessService#canViewDocument}, decrypts the stored
     * envelope verifying row-bound AAD {@code student_documents:<documentId>}, and logs a {@code preview}
     * or {@code download} chain-of-custody event.
     */
    public DecryptedDocumentPayload loadDecrypted(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            long documentId,
            String eventKind) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || documentId <= 0) {
            throw new IllegalArgumentException("actorUserId and documentId must be positive.");
        }
        String slug = normalizeSlug(districtSlug);
        String normalizedEvent = normalizeReadEventKind(eventKind);

        DocumentSummary summary = loadSummaryInternal(ds, documentId)
                .orElseThrow(() -> new IllegalArgumentException("Document not found: " + documentId));

        if (!accessService.canViewDocument(ds, actorUserId, summary)) {
            throw new DocumentAccessDeniedException(
                    "User " + actorUserId + " is not authorized to view document " + documentId);
        }

        BlobRow blob = loadBlobInternal(ds, documentId)
                .orElseThrow(() -> new IllegalStateException("Encrypted blob missing for document " + documentId));
        if (blob.envelopeVersion() != ENVELOPE_VERSION) {
            throw new EnvelopeCryptoException("Unsupported document envelope version: " + blob.envelopeVersion());
        }

        WrappedDek wrappedDek = WrappedDek.decode(blob.wrappedDekEncoded());
        if (!slug.equals(wrappedDek.districtSlug())) {
            throw new EnvelopeCryptoException("Document envelope district binding mismatch.");
        }

        byte[] plaintext = cipher.decrypt(wrappedDek, blob.ciphertextBytes(), aadContext(documentId));

        inAuditedTx(ds, actorUserId, conn -> {
            insertEvent(
                    conn,
                    documentId,
                    summary.studentId(),
                    normalizedEvent,
                    actorUserId,
                    "Authorized " + normalizedEvent + " (" + summary.contentType() + ")");
            return null;
        });

        return new DecryptedDocumentPayload(summary, plaintext);
    }

    // ---- Supersede -------------------------------------------------------------------------------------

    /**
     * Atomically uploads a replacement document version, marks the existing active document as
     * {@code superseded} pointing to the new version, and logs {@code upload} and {@code supersede} events.
     */
    public DocumentSummary supersedeDocument(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            long existingDocId,
            UploadDocumentRequest replacementReq) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(replacementReq, "replacementReq");
        if (actorUserId <= 0 || existingDocId <= 0) {
            throw new IllegalArgumentException("actorUserId and existingDocId must be positive.");
        }
        String slug = normalizeSlug(districtSlug);

        DocumentSummary existing = loadSummaryInternal(ds, existingDocId)
                .orElseThrow(() -> new IllegalArgumentException("Document not found: " + existingDocId));

        if (!STATUS_ACTIVE.equals(existing.status())) {
            throw new IllegalStateException(
                    "Only active documents can be superseded (document " + existingDocId
                            + " has status '" + existing.status() + "').");
        }

        if (existing.studentId() != null) {
            if (!accessService.canManageStudentDocuments(ds, actorUserId, existing.studentId())) {
                throw new DocumentAccessDeniedException(
                        "User " + actorUserId + " is not authorized to supersede documents for student "
                                + existing.studentId());
            }
        } else if (!accessService.canManagePacketDocuments(ds, actorUserId, existing.schoolId())) {
            throw new DocumentAccessDeniedException(
                    "User " + actorUserId + " is not authorized to supersede packet document " + existingDocId);
        }

        Long targetStudentId = replacementReq.studentId() != null ? replacementReq.studentId() : existing.studentId();
        Long targetPacketId = replacementReq.preEnrollmentPacketId() != null
                ? replacementReq.preEnrollmentPacketId()
                : existing.preEnrollmentPacketId();
        long targetSchoolId = replacementReq.schoolId() > 0 ? replacementReq.schoolId() : existing.schoolId();

        if (!Objects.equals(targetStudentId, existing.studentId())
                || !Objects.equals(targetPacketId, existing.preEnrollmentPacketId())) {
            throw new IllegalArgumentException("Replacement document must belong to the same student/packet owner.");
        }

        String categoryKey = (replacementReq.categoryKey() == null || replacementReq.categoryKey().isBlank())
                ? existing.categoryKey()
                : replacementReq.categoryKey();
        DocumentCategory category = DocumentCategory.fromKey(categoryKey);
        ConfidentialityTier existingTier = ConfidentialityTier.fromKey(existing.confidentialityTier());
        ConfidentialityTier effectiveTier = resolveEffectiveTier(category, replacementReq.requestedTier(), existingTier);

        String titleRaw = (replacementReq.title() == null || replacementReq.title().isBlank())
                ? existing.title()
                : replacementReq.title();
        String cleanTitle = requireTrimmed(titleRaw, "title", MAX_TITLE_LENGTH);

        String linkKind = (replacementReq.linkedEntityKind() == null || replacementReq.linkedEntityKind().isBlank())
                ? existing.linkedEntityKind()
                : replacementReq.linkedEntityKind();
        Long linkId = replacementReq.linkedEntityId() != null
                ? replacementReq.linkedEntityId()
                : existing.linkedEntityId();
        String cleanLinkKind = normalizeLinkedEntityKind(linkKind, linkId);
        Long cleanLinkId = cleanLinkKind == null ? null : linkId;

        ValidatedPayload validated = DocumentPayloadValidator.validate(
                replacementReq.originalFilename(),
                replacementReq.declaredContentType(),
                replacementReq.rawBytes());

        long newDocId = inAuditedTx(ds, actorUserId, conn -> {
            long createdId = insertDocumentAndBlob(
                    conn,
                    slug,
                    actorUserId,
                    targetStudentId,
                    targetPacketId,
                    targetSchoolId,
                    category,
                    effectiveTier,
                    cleanTitle,
                    validated,
                    replacementReq.rawBytes(),
                    replacementReq.documentDate(),
                    replacementReq.expiresOn(),
                    cleanLinkKind,
                    cleanLinkId);

            int updated;
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.student_documents
                    SET status = N'superseded',
                        superseded_by_document_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                      AND status = N'active'
                    """)) {
                upd.setLong(1, createdId);
                upd.setLong(2, existingDocId);
                updated = upd.executeUpdate();
            }
            if (updated != 1) {
                throw new IllegalStateException(
                        "Document " + existingDocId + " is no longer active and cannot be superseded.");
            }

            insertEvent(
                    conn,
                    createdId,
                    targetStudentId,
                    EVENT_UPLOAD,
                    actorUserId,
                    "Uploaded replacement for document #" + existingDocId);
            insertEvent(
                    conn,
                    existingDocId,
                    targetStudentId,
                    EVENT_SUPERSEDE,
                    actorUserId,
                    "Superseded by document #" + createdId);
            return createdId;
        });

        return loadSummaryInternal(ds, newDocId)
                .orElseThrow(() -> new IllegalStateException("Replacement document not found after commit: " + newDocId));
    }

    // ---- Archive (Legal-Hold Enforced) -----------------------------------------------------------------

    /**
     * Archives {@code documentId} unless an active legal hold ({@code dbo.student_legal_holds}) or FERPA
     * inspection destruction hold ({@code dbo.ferpa_inspection_requests}) exists for the student — in which
     * case an immutable {@code legal_hold_blocked} event is appended and {@link IllegalStateException} is thrown.
     */
    public void archiveDocument(DataSource ds, long actorUserId, long documentId, String reason) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || documentId <= 0) {
            throw new IllegalArgumentException("actorUserId and documentId must be positive.");
        }

        DocumentSummary existing = loadSummaryInternal(ds, documentId)
                .orElseThrow(() -> new IllegalArgumentException("Document not found: " + documentId));

        if (existing.studentId() != null) {
            if (!accessService.canManageStudentDocuments(ds, actorUserId, existing.studentId())) {
                throw new DocumentAccessDeniedException(
                        "User " + actorUserId + " is not authorized to archive documents for student "
                                + existing.studentId());
            }
        } else if (!accessService.canManagePacketDocuments(ds, actorUserId, existing.schoolId())) {
            throw new DocumentAccessDeniedException(
                    "User " + actorUserId + " is not authorized to archive packet document " + documentId);
        }

        String cleanReason = trimToNull(reason, MAX_DETAIL_NOTE_LENGTH);

        if (existing.studentId() != null && accessService.isLegalHoldActive(ds, existing.studentId())) {
            String note = cleanReason == null
                    ? "Archive blocked by active legal hold or FERPA inspection destruction hold"
                    : trimToNull("Archive blocked by active legal hold: " + cleanReason, MAX_DETAIL_NOTE_LENGTH);
            inAuditedTx(ds, actorUserId, conn -> {
                insertEvent(conn, documentId, existing.studentId(), EVENT_LEGAL_HOLD_BLOCKED, actorUserId, note);
                return null;
            });
            throw new IllegalStateException(
                    "Cannot archive document " + documentId
                            + ": active legal hold or FERPA destruction hold exists for student " + existing.studentId());
        }

        if (STATUS_ARCHIVED.equals(existing.status())) {
            return;
        }

        inAuditedTx(ds, actorUserId, conn -> {
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.student_documents
                    SET status = N'archived',
                        archived_by_user_id = ?,
                        archived_at = SYSUTCDATETIME(),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, actorUserId);
                upd.setLong(2, documentId);
                upd.executeUpdate();
            }
            insertEvent(
                    conn,
                    documentId,
                    existing.studentId(),
                    EVENT_ARCHIVE,
                    actorUserId,
                    cleanReason != null ? cleanReason : "Document archived");
            return null;
        });
    }

    // ---- KEK Rotation (Zero-Rewrite DEK Rewrap) --------------------------------------------------------

    /**
     * Re-wraps the stored DEK for {@code documentId} under {@code targetKekVersion} without rewriting
     * {@code ciphertext_bytes}. Requires the target KEK version to be installed on the active {@link KeyRing}.
     */
    public String rewrapDocumentDek(DataSource ds, long actorUserId, long documentId, String targetKekVersion) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || documentId <= 0) {
            throw new IllegalArgumentException("actorUserId and documentId must be positive.");
        }
        BlobRow blob = loadBlobInternal(ds, documentId)
                .orElseThrow(() -> new IllegalArgumentException("Encrypted blob not found for document: " + documentId));
        WrappedDek existing = WrappedDek.decode(blob.wrappedDekEncoded());
        WrappedDek rewrapped = cipher.rewrapDek(existing, targetKekVersion);

        inAuditedTx(ds, actorUserId, conn -> {
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.student_document_blobs
                    SET kek_version = ?,
                        wrapped_dek_encoded = ?
                    WHERE document_id = ?
                    """)) {
                upd.setString(1, rewrapped.kekVersion());
                upd.setString(2, rewrapped.encode());
                upd.setLong(3, documentId);
                upd.executeUpdate();
            }
            return null;
        });
        return rewrapped.kekVersion();
    }

    /** Atomically installs an updated {@link KeyRing} for zero-downtime KEK rotation. */
    public void installKeyRing(KeyRing nextKeyRing) {
        cipher.installKeyRing(nextKeyRing);
    }

    // ---- Internal SQL & Crypto Helpers -----------------------------------------------------------------

    private long insertDocumentAndBlob(
            Connection conn,
            String slug,
            long actorUserId,
            Long studentId,
            Long packetId,
            long schoolId,
            DocumentCategory category,
            ConfidentialityTier effectiveTier,
            String title,
            ValidatedPayload validated,
            byte[] rawBytes,
            LocalDate documentDate,
            LocalDate expiresOn,
            String linkedEntityKind,
            Long linkedEntityId) throws SQLException {
        long docId;
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.student_documents
                    (student_id, pre_enrollment_packet_id, school_id, category_key, confidentiality_tier,
                     title, original_filename, content_type, plaintext_byte_size, plaintext_sha256_hex,
                     document_date, expires_on, status, linked_entity_kind, linked_entity_id,
                     uploaded_by_user_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'active', ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            setNullableLong(ps, 1, studentId);
            setNullableLong(ps, 2, packetId);
            ps.setLong(3, schoolId);
            ps.setString(4, category.key());
            ps.setString(5, effectiveTier.key());
            ps.setString(6, title);
            ps.setString(7, validated.sanitizedFilename());
            ps.setString(8, validated.contentType());
            ps.setInt(9, validated.byteSize());
            ps.setString(10, validated.sha256Hex());
            setNullableDate(ps, 11, documentDate);
            setNullableDate(ps, 12, expiresOn);
            setNullableString(ps, 13, linkedEntityKind);
            setNullableLong(ps, 14, linkedEntityId);
            ps.setLong(15, actorUserId);
            ps.executeUpdate();
            docId = readGeneratedId(ps);
        }

        WrappedDek wrappedDek = cipher.generateDek(slug, CRYPTO_PURPOSE);
        byte[] ciphertext = cipher.encrypt(wrappedDek, rawBytes, aadContext(docId));
        String ciphertextSha256 = DocumentPayloadValidator.sha256Hex(ciphertext);

        try (PreparedStatement blobPs = conn.prepareStatement("""
                INSERT INTO dbo.student_document_blobs
                    (document_id, envelope_version, kek_version, wrapped_dek_encoded,
                     ciphertext_bytes, ciphertext_byte_size, ciphertext_sha256_hex)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            blobPs.setLong(1, docId);
            blobPs.setInt(2, ENVELOPE_VERSION);
            blobPs.setString(3, wrappedDek.kekVersion());
            blobPs.setString(4, wrappedDek.encode());
            blobPs.setBytes(5, ciphertext);
            blobPs.setInt(6, ciphertext.length);
            blobPs.setString(7, ciphertextSha256);
            blobPs.executeUpdate();
        }
        return docId;
    }

    static void insertEvent(
            Connection conn,
            long documentId,
            Long studentId,
            String eventKind,
            long actorUserId,
            String detailNote) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.student_document_events
                    (document_id, student_id, event_kind, actor_user_id, detail_note)
                VALUES (?, ?, ?, ?, ?)
                """)) {
            ps.setLong(1, documentId);
            setNullableLong(ps, 2, studentId);
            ps.setString(3, eventKind);
            ps.setLong(4, actorUserId);
            setNullableString(ps, 5, trimToNull(detailNote, MAX_DETAIL_NOTE_LENGTH));
            ps.executeUpdate();
        }
    }

    private Optional<DocumentSummary> loadSummaryInternal(DataSource ds, long documentId) {
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT " + SELECT_DOCUMENT_COLUMNS + " FROM dbo.student_documents WHERE id = ?")) {
            ps.setLong(1, documentId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapDocumentSummary(rs));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load document metadata for id " + documentId, ex);
        }
    }

    private record BlobRow(int envelopeVersion, String kekVersion, String wrappedDekEncoded, byte[] ciphertextBytes) {}

    private Optional<BlobRow> loadBlobInternal(DataSource ds, long documentId) {
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT envelope_version, kek_version, wrapped_dek_encoded, ciphertext_bytes
                        FROM dbo.student_document_blobs
                        WHERE document_id = ?
                        """)) {
            ps.setLong(1, documentId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new BlobRow(
                        rs.getInt("envelope_version"),
                        rs.getString("kek_version"),
                        rs.getString("wrapped_dek_encoded"),
                        rs.getBytes("ciphertext_bytes")));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to load encrypted blob for document " + documentId, ex);
        }
    }

    static DocumentSummary mapDocumentSummary(ResultSet rs) throws SQLException {
        String categoryKey = rs.getString("category_key");
        String categoryLabel;
        try {
            categoryLabel = DocumentCategory.fromKey(categoryKey).label();
        } catch (IllegalArgumentException ex) {
            categoryLabel = categoryKey;
        }
        String sha = rs.getString("plaintext_sha256_hex");
        return new DocumentSummary(
                rs.getLong("id"),
                nullableLong(rs, "student_id"),
                nullableLong(rs, "pre_enrollment_packet_id"),
                rs.getLong("school_id"),
                categoryKey,
                categoryLabel,
                rs.getString("confidentiality_tier"),
                rs.getString("title"),
                rs.getString("original_filename"),
                rs.getString("content_type"),
                rs.getInt("plaintext_byte_size"),
                sha == null ? "" : sha.trim(),
                readLocalDate(rs, "document_date"),
                readLocalDate(rs, "expires_on"),
                rs.getString("status"),
                nullableLong(rs, "superseded_by_document_id"),
                rs.getString("linked_entity_kind"),
                nullableLong(rs, "linked_entity_id"),
                nullableLong(rs, "uploaded_by_user_id"),
                readUtcInstant(rs, "created_at"));
    }

    static String aadContext(long documentId) {
        return "student_documents:" + documentId;
    }

    private static ConfidentialityTier resolveEffectiveTier(
            DocumentCategory category,
            String requestedTierRaw,
            ConfidentialityTier floorTier) {
        ConfidentialityTier effective = ConfidentialityTier.max(category.minimumTier(), floorTier);
        if (requestedTierRaw != null && !requestedTierRaw.isBlank()) {
            ConfidentialityTier requested = ConfidentialityTier.fromKey(requestedTierRaw);
            effective = ConfidentialityTier.max(effective, requested);
        }
        return effective;
    }

    private static String normalizeReadEventKind(String eventKind) {
        if (eventKind == null || eventKind.isBlank()) {
            throw new IllegalArgumentException("eventKind must be 'preview' or 'download'.");
        }
        String normalized = eventKind.trim().toLowerCase(Locale.ROOT);
        if (!EVENT_PREVIEW.equals(normalized) && !EVENT_DOWNLOAD.equals(normalized)) {
            throw new IllegalArgumentException("Invalid read eventKind '" + eventKind + "': expected 'preview' or 'download'.");
        }
        return normalized;
    }

    private static String normalizeLinkedEntityKind(String rawKind, Long linkedEntityId) {
        if (rawKind == null || rawKind.isBlank()) {
            if (linkedEntityId != null) {
                throw new IllegalArgumentException("linkedEntityKind is required when linkedEntityId is supplied.");
            }
            return null;
        }
        String clean = rawKind.trim().toLowerCase(Locale.ROOT);
        if (!VALID_LINKED_ENTITY_KINDS.contains(clean)) {
            throw new IllegalArgumentException("Unknown linkedEntityKind: " + rawKind);
        }
        if (linkedEntityId != null && linkedEntityId <= 0) {
            throw new IllegalArgumentException("linkedEntityId must be positive when supplied.");
        }
        return clean;
    }

    @FunctionalInterface
    interface SqlWork<T> {
        T run(Connection conn) throws SQLException;
    }

    static <T> T inAuditedTx(DataSource ds, long actorUserId, SqlWork<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    T result = work.run(conn);
                    conn.commit();
                    return result;
                } catch (SQLException | RuntimeException ex) {
                    try {
                        conn.rollback();
                    } catch (SQLException suppressed) {
                        ex.addSuppressed(suppressed);
                    }
                    throw ex;
                } finally {
                    try {
                        conn.setAutoCommit(prevAutoCommit);
                    } catch (SQLException ignored) {
                        // Connection returning to pool.
                    }
                }
            });
        } catch (DocumentAccessDeniedException | EnvelopeCryptoException | IllegalArgumentException | IllegalStateException ex) {
            throw ex;
        } catch (SQLException ex) {
            throw new IllegalStateException("Student document database operation failed.", ex);
        }
    }

    private static DistrictEnvelopeCipher buildCipher(
            Environment environment,
            ObjectProvider<KeyRing> customKeyRing) {
        KeyRing provided = customKeyRing != null ? customKeyRing.getIfAvailable() : null;
        if (provided != null) {
            return new DistrictEnvelopeCipher(provided);
        }
        String version = environment.getProperty(PROP_KEK_VERSION, DEFAULT_KEK_VERSION).trim();
        for (String prop : List.of(
                PROP_KEK,
                "hydrogen.privacy.tier3.kek",
                "hydrogen.sped.clinical-notes.kek",
                "hydrogen.auth.secret-key")) {
            String rawProp = environment.getProperty(prop, "");
            if (rawProp != null && !rawProp.isBlank()) {
                byte[] keyBytes = decodeOrDerive32Bytes(rawProp.trim(), version);
                try {
                    return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, keyBytes)));
                } finally {
                    KeyMaterialZeroizer.wipe(keyBytes);
                }
            }
        }
        if (environment.acceptsProfiles(Profiles.of("conformance", "test"))) {
            byte[] key = sha256(CONFORMANCE_KEK_LABEL + ":" + version);
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, key)));
            } finally {
                KeyMaterialZeroizer.wipe(key);
            }
        }
        if (isFirstRunSetup(environment)) {
            KeyEncryptionKey locked = KeyEncryptionKey.generate(version);
            locked.destroy();
            return new DistrictEnvelopeCipher(KeyRing.of(locked));
        }
        throw new IllegalStateException(
                "Missing " + PROP_KEK + ": configure a base64-encoded 32-byte AES-256 KEK for student documents.");
    }

    private static byte[] decodeOrDerive32Bytes(String value, String version) {
        try {
            byte[] decoded = Base64.getDecoder().decode(value);
            if (decoded.length == 32) {
                return decoded;
            }
            KeyMaterialZeroizer.wipe(decoded);
        } catch (IllegalArgumentException ignored) {
            // Fall through to deterministic SHA-256 KEK derivation from secret string.
        }
        return sha256("hydrogen-student-documents-kek:" + version + ":" + value);
    }

    private static boolean isFirstRunSetup(Environment environment) {
        if (!environment.getProperty("hydrogen.setup.enabled", Boolean.class, false)) {
            return false;
        }
        String tenancyMode = environment.getProperty("hydrogen.tenancy.mode", "");
        if (tenancyMode != null && !tenancyMode.isBlank()) {
            return false;
        }
        String configuredTokenFile = environment.getProperty("hydrogen.setup.token-file", "");
        Path tokenFile;
        if (configuredTokenFile != null && !configuredTokenFile.isBlank()) {
            tokenFile = Path.of(configuredTokenFile.trim()).toAbsolutePath();
        } else if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("win")) {
            tokenFile = Path.of("C:\\ProgramData\\HydrogenSIS\\setup-token.txt").toAbsolutePath();
        } else {
            tokenFile = Path.of(System.getProperty("java.io.tmpdir"), "hydrogen-setup", "setup-token.txt").toAbsolutePath();
        }
        return !Files.exists(tokenFile.resolveSibling("setup.lock"));
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }

    private static long readGeneratedId(PreparedStatement ps) throws SQLException {
        try (ResultSet keys = ps.getGeneratedKeys()) {
            if (!keys.next()) {
                throw new SQLException("INSERT returned no generated primary key.");
            }
            return keys.getLong(1);
        }
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static LocalDate readLocalDate(ResultSet rs, String col) throws SQLException {
        Date d = rs.getDate(col);
        return d == null ? null : d.toLocalDate();
    }

    static Instant readUtcInstant(ResultSet rs, String col) throws SQLException {
        Timestamp ts = rs.getTimestamp(col);
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.DATE);
        } else {
            ps.setDate(idx, Date.valueOf(val));
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, val);
        }
    }

    private static String normalizeSlug(String slug) {
        if (slug == null || slug.isBlank()) {
            throw new IllegalArgumentException("District slug is required.");
        }
        return slug.trim().toLowerCase(Locale.ROOT);
    }

    private static String requireTrimmed(String value, String field, int maxLen) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        String clean = value.trim();
        if (clean.length() > maxLen) {
            throw new IllegalArgumentException(field + " exceeds maximum length of " + maxLen + " characters.");
        }
        return clean;
    }

    private static String trimToNull(String value, int maxLen) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String clean = value.trim();
        return clean.length() > maxLen ? clean.substring(0, maxLen) : clean;
    }
}
