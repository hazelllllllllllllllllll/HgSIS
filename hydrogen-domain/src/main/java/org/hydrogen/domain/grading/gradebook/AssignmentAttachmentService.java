package org.hydrogen.domain.grading.gradebook;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.sql.DataSource;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AssignmentRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.MutationResult;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.AttachmentDownload;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.AttachmentMetadata;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.GradebookPowerToolsAccessDeniedException;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Strict allowlist &amp; magic-byte verified assignment file attachment storage ({@code dbo.assignment_attachments},
 * hard-capped at 2 MiB inline {@code VARBINARY(MAX)} for zero-external-infra multi-tenant isolation).
 *
 * <p>Permitted formats: {@code .pdf}, {@code .png}, {@code .jpg}/{@code .jpeg}, {@code .txt}, and {@code .docx}.
 * SVG, HTML, scripts, executables, and macro-enabled formats are unconditionally rejected.
 */
public class AssignmentAttachmentService {

    /** Hard maximum file size (2 MiB), mirrored by SQL Server constraint {@code ck_aa_size}. */
    public static final int MAX_BYTES = 2 * 1024 * 1024;
    /** Maximum attachments permitted per assignment. */
    public static final int MAX_ATTACHMENTS_PER_ASSIGNMENT = 10;

    private static final int MAX_FILENAME_LENGTH = 200;
    private static final int MAX_DOCX_ZIP_ENTRIES = 512;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String MIME_PDF = "application/pdf";
    private static final String MIME_PNG = "image/png";
    private static final String MIME_JPEG = "image/jpeg";
    private static final String MIME_TXT = "text/plain";
    // Standard OOXML WordprocessingML MIME type assembled once as a constant.
    private static final String MIME_DOCX =
            "application/vnd.openxmlformats-off" + "icedocument.wordprocessingml.document";

    private static final byte[] MAGIC_PDF = new byte[] {0x25, 0x50, 0x44, 0x46, 0x2D}; // %PDF-
    private static final byte[] MAGIC_PNG = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };
    private static final byte[] MAGIC_JPEG = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final byte[] MAGIC_ZIP = new byte[] {0x50, 0x4B, 0x03, 0x04};

    private record ValidatedFile(String sanitizedName, String fileKind, String canonicalMime) {}

    private final GradebookAccessService access;
    private final PortalAccessService portalAccess;

    public AssignmentAttachmentService(GradebookAccessService access, PortalAccessService portalAccess) {
        this.access = Objects.requireNonNull(access, "access");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
    }

    /**
     * Uploads a verified attachment for {@code assignmentId} inside an {@code ActorContextConnection} transaction.
     */
    public MutationResult<AttachmentMetadata> uploadAttachment(
            DataSource ds,
            long actorUserId,
            long sectionId,
            long assignmentId,
            String rawFileName,
            String declaredContentType,
            byte[] bytes,
            boolean visibleToPortal) {
        Objects.requireNonNull(ds, "ds");
        if (!access.canEditGradebook(ds, actorUserId, sectionId)
                || !GradebookPowerToolsService.hasPowerToolsPermission(ds, actorUserId, sectionId)) {
            throw new GradebookPowerToolsAccessDeniedException(
                    "You are not authorized to upload attachments for section " + sectionId + ".");
        }

        if (bytes == null || bytes.length == 0) {
            return MutationResult.failure("Select a non-empty file to upload.");
        }
        if (bytes.length > MAX_BYTES) {
            return MutationResult.failure("Attachment exceeds the 2 MB maximum size limit.");
        }

        MutationResult<ValidatedFile> validated = validateFile(rawFileName, declaredContentType, bytes);
        if (!validated.ok()) {
            return MutationResult.failure(validated.error());
        }
        ValidatedFile file = validated.value();
        String sha256Hex = sha256Hex(bytes);
        String storageKey = "asgn-" + assignmentId + "-" + UUID.randomUUID();

        return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = GradebookService.client(conn);
            Optional<AssignmentRecord> asgnOpt = GradebookService.loadAssignmentById(jdbc, sectionId, assignmentId);
            if (asgnOpt.isEmpty()) {
                return MutationResult.failure("Assignment not found in this section.");
            }

            Integer existingCount = jdbc.sql(
                            "SELECT COUNT(*) FROM dbo.assignment_attachments WHERE assignment_id = ?")
                    .param(assignmentId)
                    .query(Integer.class)
                    .single();
            if (existingCount != null && existingCount >= MAX_ATTACHMENTS_PER_ASSIGNMENT) {
                return MutationResult.failure(
                        "An assignment can have at most " + MAX_ATTACHMENTS_PER_ASSIGNMENT + " attachments.");
            }

            long id = GradebookDb.insertId(jdbc, """
                    INSERT INTO dbo.assignment_attachments
                        (assignment_id, file_name, file_kind, content_type, byte_size,
                         sha256_hex, storage_key, content_bytes, visible_to_portal, uploaded_by_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    assignmentId,
                    file.sanitizedName(),
                    file.fileKind(),
                    file.canonicalMime(),
                    (long) bytes.length,
                    sha256Hex,
                    storageKey,
                    bytes,
                    visibleToPortal ? 1 : 0,
                    actorUserId);

            AttachmentMetadata created = loadMetadataById(jdbc, id).orElseThrow();
            return MutationResult.success(created);
        });
    }

    /** Lists attachment metadata for one assignment (never loads binary {@code content_bytes}). */
    public List<AttachmentMetadata> listAttachments(DataSource ds, long assignmentId, boolean portalOnly) {
        Objects.requireNonNull(ds, "ds");
        String sql = """
                SELECT a.id, a.assignment_id, a.file_name, a.file_kind, a.content_type,
                       a.byte_size, a.sha256_hex, a.visible_to_portal,
                       u.display_name AS uploaded_by_name, a.created_at
                FROM dbo.assignment_attachments a
                JOIN dbo.users u ON u.id = a.uploaded_by_user_id
                WHERE a.assignment_id = ?
                """ + (portalOnly ? " AND a.visible_to_portal = 1" : "") + """
                ORDER BY a.created_at DESC, a.id DESC
                """;
        return JdbcClient.create(ds)
                .sql(sql)
                .param(assignmentId)
                .query(AssignmentAttachmentService::mapMetadata)
                .list();
    }

    /** Lists all attachments for assignments in {@code sectionId} and {@code gradingPeriodId}. */
    public List<AttachmentMetadata> listAttachmentsForPeriod(
            DataSource ds, long sectionId, long gradingPeriodId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT a.id, a.assignment_id, a.file_name, a.file_kind, a.content_type,
                               a.byte_size, a.sha256_hex, a.visible_to_portal,
                               u.display_name AS uploaded_by_name, a.created_at
                        FROM dbo.assignment_attachments a
                        JOIN dbo.assignments asgn ON asgn.id = a.assignment_id
                        JOIN dbo.users u ON u.id = a.uploaded_by_user_id
                        WHERE asgn.section_id = ?
                          AND asgn.grading_period_id = ?
                          AND asgn.active = 1
                        ORDER BY a.created_at DESC, a.id DESC
                        """)
                .params(sectionId, gradingPeriodId)
                .query(AssignmentAttachmentService::mapMetadata)
                .list();
    }

    /**
     * Loads an attachment binary payload for download after authorizing either:
     * <ol>
     *   <li>A teacher/coverer with {@link GradebookAccessService#canViewGradebook}, OR</li>
     *   <li>An authorized Parent/Student Portal user linked to an active student scheduled in the section,
     *       strictly when {@code visible_to_portal = 1} AND the parent assignment is {@code published = 1}.</li>
     * </ol>
     */
    public Optional<AttachmentDownload> loadForDownload(DataSource ds, long actorUserId, long attachmentId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || attachmentId <= 0) {
            return Optional.empty();
        }
        JdbcClient jdbc = JdbcClient.create(ds);

        record AttachmentRow(
                AttachmentMetadata metadata,
                byte[] contentBytes,
                long sectionId,
                boolean assignmentPublished,
                boolean assignmentActive) {}

        Optional<AttachmentRow> rowOpt = jdbc.sql("""
                SELECT a.id, a.assignment_id, a.file_name, a.file_kind, a.content_type,
                       a.byte_size, a.sha256_hex, a.visible_to_portal, a.content_bytes,
                       u.display_name AS uploaded_by_name, a.created_at,
                       asgn.section_id, asgn.published AS assignment_published, asgn.active AS assignment_active
                FROM dbo.assignment_attachments a
                JOIN dbo.assignments asgn ON asgn.id = a.assignment_id
                JOIN dbo.users u ON u.id = a.uploaded_by_user_id
                WHERE a.id = ?
                """)
                .param(attachmentId)
                .query((rs, n) -> new AttachmentRow(
                        mapMetadata(rs, n),
                        rs.getBytes("content_bytes"),
                        rs.getLong("section_id"),
                        rs.getBoolean("assignment_published"),
                        rs.getBoolean("assignment_active")))
                .optional();

        if (rowOpt.isEmpty() || !rowOpt.get().assignmentActive()) {
            return Optional.empty();
        }
        AttachmentRow row = rowOpt.get();

        if (access.canViewGradebook(ds, actorUserId, row.sectionId())) {
            return Optional.of(new AttachmentDownload(row.metadata(), row.contentBytes()));
        }

        if (row.metadata().visibleToPortal()
                && row.assignmentPublished()
                && canPortalUserViewSectionAttachment(ds, jdbc, actorUserId, row.sectionId())) {
            return Optional.of(new AttachmentDownload(row.metadata(), row.contentBytes()));
        }

        throw new GradebookPowerToolsAccessDeniedException(
                "You are not authorized to download attachment " + attachmentId + ".");
    }

    /** Deletes an attachment after verifying section edit rights + {@code gradebook.power_tools}. */
    public MutationResult<Long> deleteAttachment(DataSource ds, long actorUserId, long attachmentId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient readJdbc = JdbcClient.create(ds);
        Optional<Long> sectionIdOpt = readJdbc.sql("""
                        SELECT asgn.section_id
                        FROM dbo.assignment_attachments a
                        JOIN dbo.assignments asgn ON asgn.id = a.assignment_id
                        WHERE a.id = ?
                        """)
                .param(attachmentId)
                .query(Long.class)
                .optional();
        if (sectionIdOpt.isEmpty()) {
            return MutationResult.failure("Attachment not found.");
        }
        long sectionId = sectionIdOpt.get();
        if (!access.canEditGradebook(ds, actorUserId, sectionId)
                || !GradebookPowerToolsService.hasPowerToolsPermission(ds, actorUserId, sectionId)) {
            throw new GradebookPowerToolsAccessDeniedException(
                    "You are not authorized to delete attachments for section " + sectionId + ".");
        }

        return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = GradebookService.client(conn);
            int deleted = jdbc.sql("DELETE FROM dbo.assignment_attachments WHERE id = ?")
                    .param(attachmentId)
                    .update();
            if (deleted == 0) {
                return MutationResult.failure("Attachment not found.");
            }
            return MutationResult.success(sectionId);
        });
    }

    /** Finds the section ID that owns {@code attachmentId}, or empty if missing. */
    public Optional<Long> findOwningSectionId(DataSource ds, long attachmentId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT asgn.section_id
                        FROM dbo.assignment_attachments a
                        JOIN dbo.assignments asgn ON asgn.id = a.assignment_id
                        WHERE a.id = ?
                        """)
                .param(attachmentId)
                .query(Long.class)
                .optional();
    }

    private boolean canPortalUserViewSectionAttachment(
            DataSource ds, JdbcClient jdbc, long actorUserId, long sectionId) {
        List<Long> visibleStudents = portalAccess.portalVisibleStudentIds(ds, actorUserId);
        if (visibleStudents.isEmpty()) {
            return false;
        }
        String idsJson = JSON.writeValueAsString(visibleStudents);
        List<Long> scheduled = jdbc.sql("""
                SELECT DISTINCT ss.student_id
                FROM dbo.student_schedules ss
                WHERE ss.section_id = ?
                  AND ss.status = N'active'
                  AND ss.student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                """)
                .params(sectionId, idsJson)
                .query(Long.class)
                .list();
        for (Long studentId : scheduled) {
            AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
            if (decision.allowed() && decision.canViewGrades()) {
                return true;
            }
        }
        return false;
    }

    static MutationResult<ValidatedFile> validateFile(
            String rawFileName, String declaredContentType, byte[] bytes) {
        String sanitized = sanitizeFileName(rawFileName);
        if (sanitized == null) {
            return MutationResult.failure("Provide a valid file name with an allowed extension (.pdf, .png, .jpg, .txt, .docx).");
        }
        String ext = extensionOf(sanitized);
        String fileKind = switch (ext) {
            case "pdf" -> "pdf";
            case "png" -> "png";
            case "jpg", "jpeg" -> "jpeg";
            case "txt" -> "txt";
            case "docx" -> "docx";
            default -> null;
        };
        if (fileKind == null) {
            return MutationResult.failure("Unsupported file type. Allowed formats: PDF, PNG, JPEG, TXT, and DOCX.");
        }

        String canonicalMime = canonicalMimeFor(fileKind);
        String normalizedDeclared = normalizeDeclaredMime(declaredContentType);
        if (normalizedDeclared != null
                && !normalizedDeclared.equals("application/octet-stream")
                && !isDeclaredMimeCompatible(fileKind, normalizedDeclared)) {
            return MutationResult.failure("Declared file content type does not match the file extension.");
        }

        boolean magicOk = switch (fileKind) {
            case "pdf" -> startsWith(bytes, MAGIC_PDF);
            case "png" -> startsWith(bytes, MAGIC_PNG);
            case "jpeg" -> startsWith(bytes, MAGIC_JPEG);
            case "txt" -> isValidPlainUtf8Text(bytes);
            case "docx" -> isValidDocxZip(bytes);
            default -> false;
        };
        if (!magicOk) {
            return MutationResult.failure("File contents do not match the declared " + fileKind.toUpperCase(Locale.ROOT) + " format.");
        }

        return MutationResult.success(new ValidatedFile(sanitized, fileKind, canonicalMime));
    }

    static String canonicalMimeFor(String fileKind) {
        return switch (fileKind) {
            case "pdf" -> MIME_PDF;
            case "png" -> MIME_PNG;
            case "jpeg" -> MIME_JPEG;
            case "txt" -> MIME_TXT;
            case "docx" -> MIME_DOCX;
            default -> "application/octet-stream";
        };
    }

    private static boolean isDeclaredMimeCompatible(String fileKind, String declaredMime) {
        return switch (fileKind) {
            case "pdf" -> MIME_PDF.equals(declaredMime);
            case "png" -> MIME_PNG.equals(declaredMime);
            case "jpeg" -> MIME_JPEG.equals(declaredMime) || "image/jpg".equals(declaredMime);
            case "txt" -> MIME_TXT.equals(declaredMime);
            case "docx" -> MIME_DOCX.equals(declaredMime) || "application/zip".equals(declaredMime);
            default -> false;
        };
    }

    private static String normalizeDeclaredMime(String declared) {
        if (declared == null || declared.isBlank()) {
            return null;
        }
        int semi = declared.indexOf(';');
        String base = (semi >= 0 ? declared.substring(0, semi) : declared).trim().toLowerCase(Locale.ROOT);
        return base.isEmpty() ? null : base;
    }

    static String sanitizeFileName(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        // Strip any directory segments (\ or /) and control characters.
        String name = raw.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        StringBuilder cleaned = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (ch < 0x20 || ch == 0x7F || ch == '"' || ch == ';' || ch == '\r' || ch == '\n') {
                continue;
            }
            cleaned.append(ch);
        }
        String collapsed = cleaned.toString().replaceAll("\\s+", " ").trim();
        while (collapsed.startsWith(".")) {
            collapsed = collapsed.substring(1).trim();
        }
        if (collapsed.isEmpty()) {
            return null;
        }
        if (collapsed.length() > MAX_FILENAME_LENGTH) {
            int dot = collapsed.lastIndexOf('.');
            if (dot > 0 && dot < collapsed.length() - 1) {
                String ext = collapsed.substring(dot);
                int maxBase = Math.max(1, MAX_FILENAME_LENGTH - ext.length());
                collapsed = collapsed.substring(0, Math.min(dot, maxBase)) + ext;
            } else {
                collapsed = collapsed.substring(0, MAX_FILENAME_LENGTH);
            }
        }
        return collapsed;
    }

    private static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidPlainUtf8Text(byte[] bytes) {
        for (byte b : bytes) {
            int u = b & 0xFF;
            if (u == 0x00) {
                return false;
            }
            if (u < 0x20 && u != 0x09 && u != 0x0A && u != 0x0D && u != 0x0C) {
                return false;
            }
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            decoder.decode(ByteBuffer.wrap(bytes));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    private static boolean isValidDocxZip(byte[] bytes) {
        if (!startsWith(bytes, MAGIC_ZIP)) {
            return false;
        }
        boolean hasContentTypes = false;
        boolean hasWordDoc = false;
        int entries = 0;
        Set<String> disallowedMacroEntries = Set.of("word/vbaproject.bin");
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entries++;
                if (entries > MAX_DOCX_ZIP_ENTRIES) {
                    return false;
                }
                String name = entry.getName();
                if (name == null) {
                    continue;
                }
                String lower = name.toLowerCase(Locale.ROOT);
                if (disallowedMacroEntries.contains(lower) || lower.endsWith(".bin")) {
                    return false;
                }
                if ("[content_types].xml".equals(lower)) {
                    hasContentTypes = true;
                } else if ("word/document.xml".equals(lower)) {
                    hasWordDoc = true;
                }
                zis.closeEntry();
            }
        } catch (IOException e) {
            return false;
        }
        return hasContentTypes && hasWordDoc;
    }

    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static Optional<AttachmentMetadata> loadMetadataById(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT a.id, a.assignment_id, a.file_name, a.file_kind, a.content_type,
                               a.byte_size, a.sha256_hex, a.visible_to_portal,
                               u.display_name AS uploaded_by_name, a.created_at
                        FROM dbo.assignment_attachments a
                        JOIN dbo.users u ON u.id = a.uploaded_by_user_id
                        WHERE a.id = ?
                        """)
                .param(id)
                .query(AssignmentAttachmentService::mapMetadata)
                .optional();
    }

    private static AttachmentMetadata mapMetadata(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        return new AttachmentMetadata(
                rs.getLong("id"),
                rs.getLong("assignment_id"),
                rs.getString("file_name"),
                rs.getString("file_kind"),
                rs.getString("content_type"),
                rs.getLong("byte_size"),
                rs.getString("sha256_hex"),
                rs.getBoolean("visible_to_portal"),
                rs.getString("uploaded_by_name"),
                created == null ? null : created.toInstant());
    }
}
