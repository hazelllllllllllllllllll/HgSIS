package org.hydrogen.domain.registrar;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.PspaImportBatchRow;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.PspaImportResult;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.PspaMatchRow;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.domain.search.StudentPhotoService;
import org.hydrogen.domain.search.UnifiedSearchModels;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Lifetouch / Yearbook PSPA bulk student portrait photo importer ({@code V056}).
 *
 * <p>Extracts uploaded ZIP archives under strict zip-bomb and path-traversal limits, parses PSPA
 * {@code index.txt} (as well as headered CSV/TSV manifests and direct {@code <local_id>.jpg}
 * archives), matches entries within the actor's {@link StudentScopeService} scope, validates image
 * magic bytes, imports committed portraits through {@link StudentPhotoService}, and records batch
 * audit metadata in {@code dbo.pspa_photo_import_batches} via {@link ActorContextConnection}.
 */
@Service
public class PspaPhotoImportService {

    public static final int MAX_ZIP_BYTES = 50 * 1024 * 1024;
    public static final int MAX_ENTRIES = 3_000;
    public static final long MAX_TOTAL_UNCOMPRESSED_BYTES = 80L * 1024L * 1024L;
    public static final int MAX_SINGLE_PHOTO_BYTES = UnifiedSearchModels.MAX_PHOTO_BYTES;

    private static final int MAX_INDEX_FILE_BYTES = 10 * 1024 * 1024;
    private static final int MAX_PREVIEW_ROWS = 500;
    private static final int MAX_FILE_NAME_LENGTH = 260;
    private static final Set<String> IMAGE_EXTENSIONS = Set.of(".jpg", ".jpeg", ".png", ".webp");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final StudentScopeService studentScopeService;
    private final StudentPhotoService studentPhotoService;

    @Autowired
    public PspaPhotoImportService(
            StudentScopeService studentScopeService,
            StudentPhotoService studentPhotoService) {
        this.studentScopeService = Objects.requireNonNull(studentScopeService, "studentScopeService");
        this.studentPhotoService = Objects.requireNonNull(studentPhotoService, "studentPhotoService");
    }

    public PspaPhotoImportService() {
        this(new StudentScopeService(), new StudentPhotoService());
    }

    /**
     * Returns {@code true} when {@code actorUserId} is an active user holding {@code students.photos_manage}
     * or {@code registrar.merge}.
     */
    public boolean canImportPhotos(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        Long count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (?, ?)
                        """)
                .params(
                        actorUserId,
                        UnifiedSearchModels.PERM_STUDENTS_PHOTOS_MANAGE,
                        RegistrarDataOpsModels.PERM_MERGE)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    /**
     * Lists up to 50 most recent PSPA photo import batches.
     */
    public List<PspaImportBatchRow> listRecentBatches(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        requireImportAccess(ds, actorUserId);

        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (50)
                            b.id,
                            b.file_name,
                            b.status,
                            b.total_rows,
                            b.matched_rows,
                            b.imported_rows,
                            b.unmatched_rows,
                            u.display_name AS uploaded_by_name,
                            b.created_at,
                            b.committed_at
                        FROM dbo.pspa_photo_import_batches AS b
                        JOIN dbo.users AS u ON u.id = b.uploaded_by_user_id
                        ORDER BY b.created_at DESC, b.id DESC
                        """)
                .query((rs, rowNum) -> new PspaImportBatchRow(
                        rs.getLong("id"),
                        trimToEmpty(rs.getString("file_name")),
                        trimToEmpty(rs.getString("status")),
                        rs.getInt("total_rows"),
                        rs.getInt("matched_rows"),
                        rs.getInt("imported_rows"),
                        rs.getInt("unmatched_rows"),
                        trimToEmpty(rs.getString("uploaded_by_name")),
                        readUtcInstant(rs, "created_at"),
                        readNullableUtcInstant(rs, "committed_at")))
                .list();
    }

    /**
     * Validates, parses, matches, and (when {@code dryRun} is {@code false}) commits a Lifetouch PSPA
     * ZIP archive into {@code dbo.student_photos}, logging the batch summary in
     * {@code dbo.pspa_photo_import_batches}.
     */
    public PspaImportResult importPspaZip(
            DataSource ds, long actorUserId, String fileName, byte[] zipBytes, boolean dryRun) {
        Objects.requireNonNull(ds, "ds");
        requireImportAccess(ds, actorUserId);

        if (zipBytes == null || zipBytes.length == 0) {
            throw new IllegalArgumentException("ZIP archive must not be empty.");
        }
        if (zipBytes.length > MAX_ZIP_BYTES) {
            throw new IllegalArgumentException(
                    "ZIP archive exceeds maximum allowed size of " + MAX_ZIP_BYTES + " bytes.");
        }

        String safeFileName = sanitizeBatchFileName(fileName);
        ExtractedArchive archive = extractArchiveBounded(zipBytes);

        List<ManifestEntry> manifestEntries = archive.manifestBytes() != null
                ? parseManifest(archive.manifestBytes())
                : buildDirectFilenameEntries(archive.imagesByPath());

        StudentLookupIndex studentIndex = loadScopedStudents(ds, actorUserId);

        List<PspaMatchRow> allRows = new ArrayList<>(manifestEntries.size());
        int totalRows = 0;
        int matchedRows = 0;
        int importedRows = 0;
        int unmatchedRows = 0;

        for (ManifestEntry entry : manifestEntries) {
            totalRows++;
            String displayFile = entry.imageFileName();

            MatchOutcome match = matchStudent(studentIndex, entry);
            if (match.student() == null) {
                unmatchedRows++;
                allRows.add(new PspaMatchRow(
                        displayFile,
                        entry.rawId(),
                        entry.lastName(),
                        entry.firstName(),
                        null,
                        null,
                        null,
                        null,
                        match.ambiguous() ? "ambiguous" : "unmatched",
                        match.message()));
                continue;
            }

            ScopedStudent student = match.student();
            ExtractedImage image = resolveImage(archive, entry.imageFolder(), entry.imageFileName());
            if (image == null) {
                unmatchedRows++;
                allRows.add(new PspaMatchRow(
                        displayFile,
                        entry.rawId(),
                        entry.lastName(),
                        entry.firstName(),
                        match.matchedBy(),
                        student.id(),
                        student.displayName(),
                        student.sisId(),
                        "missing_file",
                        "Image file not found in archive: " + displayFile));
                continue;
            }

            if (image.oversized()) {
                unmatchedRows++;
                allRows.add(new PspaMatchRow(
                        displayFile,
                        entry.rawId(),
                        entry.lastName(),
                        entry.firstName(),
                        match.matchedBy(),
                        student.id(),
                        student.displayName(),
                        student.sisId(),
                        "invalid_image",
                        "Photo exceeds maximum size of " + MAX_SINGLE_PHOTO_BYTES + " bytes."));
                continue;
            }

            String detectedContentType = detectMagicContentType(image.bytes());
            if (detectedContentType == null) {
                unmatchedRows++;
                allRows.add(new PspaMatchRow(
                        displayFile,
                        entry.rawId(),
                        entry.lastName(),
                        entry.firstName(),
                        match.matchedBy(),
                        student.id(),
                        student.displayName(),
                        student.sisId(),
                        "invalid_image",
                        "Invalid image binary: only JPEG, PNG, and WebP photos are supported."));
                continue;
            }

            matchedRows++;
            if (dryRun) {
                allRows.add(new PspaMatchRow(
                        displayFile,
                        entry.rawId(),
                        entry.lastName(),
                        entry.firstName(),
                        match.matchedBy(),
                        student.id(),
                        student.displayName(),
                        student.sisId(),
                        "matched",
                        "Ready to import (" + detectedContentType + ", " + image.bytes().length + " bytes)."));
            } else {
                try {
                    studentPhotoService.uploadPhoto(
                            ds,
                            actorUserId,
                            student.id(),
                            detectedContentType,
                            image.bytes(),
                            "pspa_import");
                    importedRows++;
                    allRows.add(new PspaMatchRow(
                            displayFile,
                            entry.rawId(),
                            entry.lastName(),
                            entry.firstName(),
                            match.matchedBy(),
                            student.id(),
                            student.displayName(),
                            student.sisId(),
                            "imported",
                            "Imported portrait (" + detectedContentType + ")."));
                } catch (IllegalArgumentException ex) {
                    matchedRows--;
                    unmatchedRows++;
                    allRows.add(new PspaMatchRow(
                            displayFile,
                            entry.rawId(),
                            entry.lastName(),
                            entry.firstName(),
                            match.matchedBy(),
                            student.id(),
                            student.displayName(),
                            student.sisId(),
                            "invalid_image",
                            ex.getMessage()));
                }
            }
        }

        List<PspaMatchRow> previewRows = allRows.size() > MAX_PREVIEW_ROWS
                ? List.copyOf(allRows.subList(0, MAX_PREVIEW_ROWS))
                : List.copyOf(allRows);

        long batchId = recordBatch(
                ds,
                actorUserId,
                safeFileName,
                dryRun ? "dry_run" : "committed",
                totalRows,
                matchedRows,
                importedRows,
                unmatchedRows,
                previewRows,
                !dryRun);

        return new PspaImportResult(
                batchId,
                safeFileName,
                totalRows,
                matchedRows,
                importedRows,
                unmatchedRows,
                previewRows);
    }

    // ---- Bounded Zip Extraction --------------------------------------------------------------------------

    private record ExtractedImage(String normalizedPath, byte[] bytes, boolean oversized) {}

    private record ExtractedArchive(
            byte[] manifestBytes,
            String manifestPath,
            Map<String, ExtractedImage> imagesByPath,
            Map<String, ExtractedImage> imagesByBasename) {}

    private ExtractedArchive extractArchiveBounded(byte[] zipBytes) {
        Map<String, ExtractedImage> imagesByPath = new LinkedHashMap<>();
        Map<String, ExtractedImage> imagesByBasename = new HashMap<>();
        byte[] manifestBytes = null;
        String manifestPath = null;
        int manifestPriority = Integer.MAX_VALUE;

        int entryCount = 0;
        long totalUncompressed = 0L;
        byte[] buffer = new byte[8192];

        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > MAX_ENTRIES) {
                    throw new IllegalArgumentException(
                            "ZIP archive exceeds maximum allowed entry count of " + MAX_ENTRIES + ".");
                }

                String rawName = entry.getName();
                String normalizedPath = validateAndNormalizeZipPath(rawName);
                if (entry.isDirectory() || isIgnoredArchiveMetadata(normalizedPath)) {
                    zis.closeEntry();
                    continue;
                }

                String lowerPath = normalizedPath.toLowerCase(Locale.ROOT);
                String baseName = extractBasename(normalizedPath);
                String lowerBase = baseName.toLowerCase(Locale.ROOT);

                int candidateManifestPriority = manifestPriorityFor(lowerPath, lowerBase);
                boolean isImage = hasImageExtension(lowerBase);

                if (candidateManifestPriority < Integer.MAX_VALUE) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    int read;
                    while ((read = zis.read(buffer)) != -1) {
                        totalUncompressed += read;
                        if (totalUncompressed > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                            throw new IllegalArgumentException(
                                    "ZIP archive exceeds maximum uncompressed size limit of "
                                            + MAX_TOTAL_UNCOMPRESSED_BYTES + " bytes.");
                        }
                        if (out.size() + read > MAX_INDEX_FILE_BYTES) {
                            throw new IllegalArgumentException(
                                    "PSPA manifest file exceeds maximum size of " + MAX_INDEX_FILE_BYTES + " bytes.");
                        }
                        out.write(buffer, 0, read);
                    }
                    if (candidateManifestPriority < manifestPriority) {
                        manifestBytes = out.toByteArray();
                        manifestPath = normalizedPath;
                        manifestPriority = candidateManifestPriority;
                    }
                } else if (isImage) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    boolean oversized = false;
                    int read;
                    while ((read = zis.read(buffer)) != -1) {
                        totalUncompressed += read;
                        if (totalUncompressed > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                            throw new IllegalArgumentException(
                                    "ZIP archive exceeds maximum uncompressed size limit of "
                                            + MAX_TOTAL_UNCOMPRESSED_BYTES + " bytes.");
                        }
                        if (!oversized) {
                            if (out.size() + read > MAX_SINGLE_PHOTO_BYTES) {
                                oversized = true;
                                out.reset();
                            } else {
                                out.write(buffer, 0, read);
                            }
                        }
                    }
                    ExtractedImage extracted = new ExtractedImage(
                            normalizedPath, oversized ? new byte[0] : out.toByteArray(), oversized);
                    imagesByPath.put(lowerPath, extracted);
                    imagesByBasename.putIfAbsent(lowerBase, extracted);
                } else {
                    // Drain unknown non-image entry while still enforcing total uncompressed limit.
                    int read;
                    while ((read = zis.read(buffer)) != -1) {
                        totalUncompressed += read;
                        if (totalUncompressed > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                            throw new IllegalArgumentException(
                                    "ZIP archive exceeds maximum uncompressed size limit of "
                                            + MAX_TOTAL_UNCOMPRESSED_BYTES + " bytes.");
                        }
                    }
                }
                zis.closeEntry();
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Unable to read ZIP archive: " + ex.getMessage(), ex);
        }

        return new ExtractedArchive(manifestBytes, manifestPath, imagesByPath, imagesByBasename);
    }

    static String validateAndNormalizeZipPath(String rawName) {
        if (rawName == null || rawName.isEmpty()) {
            throw new IllegalArgumentException("Archive contains an empty entry path.");
        }
        if (rawName.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Archive entry path contains illegal NUL character.");
        }
        if (rawName.startsWith("/") || rawName.startsWith("\\")) {
            throw new IllegalArgumentException("Archive entry path must not be absolute: " + rawName);
        }
        if (rawName.length() >= 2 && rawName.charAt(1) == ':') {
            throw new IllegalArgumentException("Archive entry path must not include a drive prefix: " + rawName);
        }
        String unified = rawName.replace('\\', '/');
        String[] segments = unified.split("/");
        List<String> cleanSegments = new ArrayList<>(segments.length);
        for (String segment : segments) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                throw new IllegalArgumentException("Archive entry path attempts directory traversal: " + rawName);
            }
            cleanSegments.add(segment);
        }
        return String.join("/", cleanSegments);
    }

    private static boolean isIgnoredArchiveMetadata(String normalizedPath) {
        if (normalizedPath.isEmpty()) {
            return true;
        }
        if (normalizedPath.startsWith("__MACOSX/") || normalizedPath.equals("__MACOSX")) {
            return true;
        }
        String base = extractBasename(normalizedPath);
        return base.startsWith("._") || base.equalsIgnoreCase(".DS_Store") || base.equalsIgnoreCase("Thumbs.db");
    }

    private static int manifestPriorityFor(String lowerPath, String lowerBase) {
        if ("index.txt".equals(lowerPath)) {
            return 0;
        }
        if ("index.txt".equals(lowerBase)) {
            return 1;
        }
        if ("index.csv".equals(lowerPath) || "index.tsv".equals(lowerPath)) {
            return 2;
        }
        if ("index.csv".equals(lowerBase) || "index.tsv".equals(lowerBase)) {
            return 3;
        }
        if (lowerBase.endsWith(".tsv") || lowerBase.endsWith(".csv")) {
            return 4;
        }
        return Integer.MAX_VALUE;
    }

    private static boolean hasImageExtension(String lowerName) {
        for (String ext : IMAGE_EXTENSIONS) {
            if (lowerName.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    private static ExtractedImage resolveImage(
            ExtractedArchive archive, String folder, String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return null;
        }
        String cleanFile = fileName.trim().replace('\\', '/');
        while (cleanFile.startsWith("./")) {
            cleanFile = cleanFile.substring(2);
        }
        while (cleanFile.startsWith("/")) {
            cleanFile = cleanFile.substring(1);
        }

        if (folder != null && !folder.isBlank()) {
            String cleanFolder = folder.trim().replace('\\', '/');
            while (cleanFolder.startsWith("./")) {
                cleanFolder = cleanFolder.substring(2);
            }
            while (cleanFolder.startsWith("/")) {
                cleanFolder = cleanFolder.substring(1);
            }
            while (cleanFolder.endsWith("/")) {
                cleanFolder = cleanFolder.substring(0, cleanFolder.length() - 1);
            }
            if (!cleanFolder.isEmpty()) {
                String combined = (cleanFolder + "/" + cleanFile).toLowerCase(Locale.ROOT);
                ExtractedImage match = archive.imagesByPath().get(combined);
                if (match != null) {
                    return match;
                }
            }
        }

        ExtractedImage direct = archive.imagesByPath().get(cleanFile.toLowerCase(Locale.ROOT));
        if (direct != null) {
            return direct;
        }

        String base = extractBasename(cleanFile).toLowerCase(Locale.ROOT);
        return archive.imagesByBasename().get(base);
    }

    // ---- PSPA Manifest & Direct-Filename Parsing ---------------------------------------------------------

    private record ManifestEntry(
            String imageFolder,
            String imageFileName,
            String grade,
            String lastName,
            String firstName,
            String rawId,
            String explicitUic) {}

    private List<ManifestEntry> parseManifest(byte[] manifestBytes) {
        String text = new String(manifestBytes, StandardCharsets.UTF_8);
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }

        List<String> lines = new ArrayList<>();
        for (String rawLine : text.split("\\r?\\n")) {
            if (!rawLine.trim().isEmpty()) {
                lines.add(rawLine);
            }
        }
        if (lines.isEmpty()) {
            return List.of();
        }

        boolean tabDelimited = lines.get(0).indexOf('\t') >= 0;
        List<String> firstCols = splitDelimitedLine(lines.get(0), tabDelimited);
        HeaderMapping header = tryParseHeader(firstCols);

        List<ManifestEntry> entries = new ArrayList<>();
        int startIndex = header != null ? 1 : 0;
        for (int i = startIndex; i < lines.size(); i++) {
            List<String> cols = splitDelimitedLine(lines.get(i), tabDelimited);
            if (cols.isEmpty()) {
                continue;
            }
            ManifestEntry parsed = header != null
                    ? parseHeaderedRow(cols, header)
                    : parseStandardPspaRow(cols);
            if (parsed != null) {
                entries.add(parsed);
            }
        }
        return entries;
    }

    private record HeaderMapping(
            int folderIdx,
            int fileNameIdx,
            int gradeIdx,
            int lastNameIdx,
            int firstNameIdx,
            int idIdx,
            int uicIdx) {}

    private static HeaderMapping tryParseHeader(List<String> cols) {
        int folderIdx = -1;
        int fileNameIdx = -1;
        int gradeIdx = -1;
        int lastNameIdx = -1;
        int firstNameIdx = -1;
        int idIdx = -1;
        int uicIdx = -1;
        int matchedHeaderTokens = 0;

        for (int i = 0; i < cols.size(); i++) {
            String key = normalizeHeaderKey(cols.get(i));
            switch (key) {
                case "imagefolder", "folder", "directory", "path" -> {
                    folderIdx = i;
                    matchedHeaderTokens++;
                }
                case "imagefilename", "filename", "file", "image", "imagefile", "photo", "photofilename" -> {
                    fileNameIdx = i;
                    matchedHeaderTokens++;
                }
                case "grade", "gradelevel", "gr" -> {
                    gradeIdx = i;
                    matchedHeaderTokens++;
                }
                case "lastname", "last", "surname" -> {
                    lastNameIdx = i;
                    matchedHeaderTokens++;
                }
                case "firstname", "first", "givenname" -> {
                    firstNameIdx = i;
                    matchedHeaderTokens++;
                }
                case "studentid", "localid", "sisid", "id", "idnumber", "studentnumber" -> {
                    idIdx = i;
                    matchedHeaderTokens++;
                }
                case "uic", "stateid", "statestudentid" -> {
                    uicIdx = i;
                    matchedHeaderTokens++;
                }
                case "volume", "vol", "homeroom", "school", "schoolname", "teacher" -> matchedHeaderTokens++;
                default -> {
                    // Non-header token
                }
            }
        }

        if (matchedHeaderTokens >= 2 && (fileNameIdx >= 0 || idIdx >= 0 || uicIdx >= 0)) {
            return new HeaderMapping(folderIdx, fileNameIdx, gradeIdx, lastNameIdx, firstNameIdx, idIdx, uicIdx);
        }
        return null;
    }

    private static ManifestEntry parseHeaderedRow(List<String> cols, HeaderMapping header) {
        String folder = colAt(cols, header.folderIdx());
        String fileName = colAt(cols, header.fileNameIdx());
        String grade = colAt(cols, header.gradeIdx());
        String lastName = colAt(cols, header.lastNameIdx());
        String firstName = colAt(cols, header.firstNameIdx());
        String rawId = colAt(cols, header.idIdx());
        String uic = colAt(cols, header.uicIdx());

        if (fileName.isEmpty() && rawId.isEmpty() && uic.isEmpty()) {
            return null;
        }
        if (rawId.isEmpty() && !uic.isEmpty()) {
            rawId = uic;
        }
        return new ManifestEntry(folder, fileName, grade, lastName, firstName, rawId, uic);
    }

    private static ManifestEntry parseStandardPspaRow(List<String> cols) {
        // Standard PSPA index.txt:
        // 0: Volume, 1: Image Folder, 2: Image File Name, 3: Grade, 4: Last Name, 5: First Name, 6: Student ID / UIC, 7+: Homeroom
        if (cols.size() >= 6) {
            String folder = colAt(cols, 1);
            String fileName = colAt(cols, 2);
            String grade = colAt(cols, 3);
            String lastName = colAt(cols, 4);
            String firstName = colAt(cols, 5);
            String rawId = cols.size() >= 7 ? colAt(cols, 6) : "";
            if (fileName.isEmpty()) {
                return null;
            }
            return new ManifestEntry(folder, fileName, grade, lastName, firstName, rawId, "");
        }
        // Simple 2-column mapping: student_id <tab/comma> filename (or filename <tab/comma> student_id)
        if (cols.size() >= 2) {
            String a = colAt(cols, 0);
            String b = colAt(cols, 1);
            if (hasImageExtension(a.toLowerCase(Locale.ROOT))) {
                return new ManifestEntry("", a, "", "", "", b, "");
            }
            if (hasImageExtension(b.toLowerCase(Locale.ROOT))) {
                return new ManifestEntry("", b, "", "", "", a, "");
            }
        }
        return null;
    }

    private static List<ManifestEntry> buildDirectFilenameEntries(Map<String, ExtractedImage> imagesByPath) {
        List<ExtractedImage> sorted = new ArrayList<>(imagesByPath.values());
        sorted.sort(Comparator.comparing(ExtractedImage::normalizedPath));

        List<ManifestEntry> entries = new ArrayList<>(sorted.size());
        for (ExtractedImage img : sorted) {
            String path = img.normalizedPath();
            String base = extractBasename(path);
            String stem = stripExtension(base);
            int lastSlash = path.lastIndexOf('/');
            String folder = lastSlash > 0 ? path.substring(0, lastSlash) : "";
            entries.add(new ManifestEntry(folder, base, "", "", "", stem, ""));
        }
        return entries;
    }

    private static List<String> splitDelimitedLine(String line, boolean tabDelimited) {
        if (tabDelimited) {
            String[] parts = line.split("\t", -1);
            List<String> out = new ArrayList<>(parts.length);
            for (String p : parts) {
                out.add(stripSurroundingQuotes(p.trim()));
            }
            return out;
        }
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') {
                if (inQuotes && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    current.append('"');
                    i++;
                } else {
                    inQuotes = !inQuotes;
                }
            } else if (ch == ',' && !inQuotes) {
                out.add(current.toString().trim());
                current.setLength(0);
            } else {
                current.append(ch);
            }
        }
        out.add(current.toString().trim());
        return out;
    }

    // ---- Scoped Student Lookup & Matching ----------------------------------------------------------------

    private record ScopedStudent(
            long id,
            String sisId,
            String uic,
            String stateStudentId,
            String firstName,
            String lastName,
            String gradeLevel) {

        String displayName() {
            if (firstName.isEmpty()) {
                return lastName;
            }
            if (lastName.isEmpty()) {
                return firstName;
            }
            return lastName + ", " + firstName;
        }
    }

    private record StudentLookupIndex(
            Map<String, ScopedStudent> bySisId,
            Map<String, ScopedStudent> byUic,
            Map<String, List<ScopedStudent>> byNameAndGrade) {}

    private record MatchOutcome(ScopedStudent student, String matchedBy, boolean ambiguous, String message) {}

    private StudentLookupIndex loadScopedStudents(DataSource ds, long actorUserId) {
        ScopeFilter filter = studentScopeService.viewFilter(ds, actorUserId);
        if (filter.isNone()) {
            return new StudentLookupIndex(Map.of(), Map.of(), Map.of());
        }

        String sql = """
                SELECT s.id, s.sis_id, s.uic, s.state_student_id,
                       s.first_name, s.last_name, s.grade_level
                FROM dbo.students AS s
                WHERE s.status COLLATE DATABASE_DEFAULT <> N'merged'
                  AND s.merged_into_student_id IS NULL
                  AND (%s)
                """.formatted(filter.sql());

        List<ScopedStudent> students = JdbcClient.create(ds)
                .sql(sql)
                .params(filter.params())
                .query((rs, rowNum) -> new ScopedStudent(
                        rs.getLong("id"),
                        trimToEmpty(rs.getString("sis_id")),
                        trimToEmpty(rs.getString("uic")),
                        trimToEmpty(rs.getString("state_student_id")),
                        trimToEmpty(rs.getString("first_name")),
                        trimToEmpty(rs.getString("last_name")),
                        trimToEmpty(rs.getString("grade_level"))))
                .list();

        Map<String, ScopedStudent> bySisId = new HashMap<>(students.size() * 2);
        Map<String, ScopedStudent> byUic = new HashMap<>(students.size() * 2);
        Map<String, List<ScopedStudent>> byNameAndGrade = new HashMap<>(students.size() * 2);

        for (ScopedStudent st : students) {
            if (!st.sisId().isEmpty()) {
                bySisId.put(st.sisId().toLowerCase(Locale.ROOT), st);
            }
            if (!st.uic().isEmpty()) {
                byUic.put(st.uic().toLowerCase(Locale.ROOT), st);
            }
            if (!st.stateStudentId().isEmpty()) {
                byUic.put(st.stateStudentId().toLowerCase(Locale.ROOT), st);
            }
            if (!st.lastName().isEmpty() && !st.firstName().isEmpty() && !st.gradeLevel().isEmpty()) {
                String key = nameGradeKey(st.lastName(), st.firstName(), st.gradeLevel());
                byNameAndGrade.computeIfAbsent(key, k -> new ArrayList<>()).add(st);
            }
        }

        return new StudentLookupIndex(bySisId, byUic, byNameAndGrade);
    }

    private static MatchOutcome matchStudent(StudentLookupIndex index, ManifestEntry entry) {
        // 1. Local ID (sis_id)
        if (!entry.rawId().isEmpty()) {
            ScopedStudent byLocal = index.bySisId().get(entry.rawId().toLowerCase(Locale.ROOT));
            if (byLocal != null) {
                return new MatchOutcome(byLocal, "sis_id", false, "Matched by local student ID.");
            }
        }

        // 2. State ID / UIC (from explicit UIC column or rawId)
        if (!entry.explicitUic().isEmpty()) {
            ScopedStudent byExplicitUic = index.byUic().get(entry.explicitUic().toLowerCase(Locale.ROOT));
            if (byExplicitUic != null) {
                return new MatchOutcome(byExplicitUic, "uic", false, "Matched by UIC / state ID.");
            }
        }
        if (!entry.rawId().isEmpty()) {
            ScopedStudent byRawUic = index.byUic().get(entry.rawId().toLowerCase(Locale.ROOT));
            if (byRawUic != null) {
                return new MatchOutcome(byRawUic, "uic", false, "Matched by UIC / state ID.");
            }
        }

        // 3. Exact Last + First + Grade when unambiguous
        if (!entry.lastName().isEmpty() && !entry.firstName().isEmpty() && !entry.grade().isEmpty()) {
            String key = nameGradeKey(entry.lastName(), entry.firstName(), entry.grade());
            List<ScopedStudent> candidates = index.byNameAndGrade().get(key);
            if (candidates != null && candidates.size() == 1) {
                return new MatchOutcome(candidates.get(0), "name_grade", false, "Matched by last name, first name, and grade.");
            }
            if (candidates != null && candidates.size() > 1) {
                return new MatchOutcome(null, null, true,
                        "Multiple active students match " + entry.lastName() + ", " + entry.firstName()
                                + " (grade " + entry.grade() + ").");
            }
        }

        return new MatchOutcome(null, null, false, "No in-scope active student matched this PSPA row.");
    }

    // ---- Batch Persistence -------------------------------------------------------------------------------

    private long recordBatch(
            DataSource ds,
            long actorUserId,
            String fileName,
            String status,
            int totalRows,
            int matchedRows,
            int importedRows,
            int unmatchedRows,
            List<PspaMatchRow> previewRows,
            boolean committed) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("fileName", fileName);
        report.put("status", status);
        report.put("totalRows", totalRows);
        report.put("matchedRows", matchedRows);
        report.put("importedRows", importedRows);
        report.put("unmatchedRows", unmatchedRows);
        report.put("previewRows", previewRows);
        String reportJson = JSON.writeValueAsString(report);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.pspa_photo_import_batches
                            (file_name, status, total_rows, matched_rows, imported_rows, unmatched_rows,
                             report_json, uploaded_by_user_id, committed_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, CASE WHEN ? = 1 THEN SYSUTCDATETIME() ELSE NULL END)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, fileName);
                    ps.setString(2, status);
                    ps.setInt(3, totalRows);
                    ps.setInt(4, matchedRows);
                    ps.setInt(5, importedRows);
                    ps.setInt(6, unmatchedRows);
                    ps.setString(7, reportJson);
                    ps.setLong(8, actorUserId);
                    ps.setInt(9, committed ? 1 : 0);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new SQLException("Failed to read generated id from dbo.pspa_photo_import_batches");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to record PSPA photo import batch.", ex);
        }
    }

    // ---- Magic-Byte & Utility Helpers --------------------------------------------------------------------

    private static String detectMagicContentType(byte[] bytes) {
        if (bytes == null || bytes.length < 3) {
            return null;
        }
        if ((bytes[0] & 0xFF) == 0xFF
                && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (bytes.length >= 8
                && bytes[0] == (byte) 0x89
                && bytes[1] == 0x50
                && bytes[2] == 0x4E
                && bytes[3] == 0x47
                && bytes[4] == 0x0D
                && bytes[5] == 0x0A
                && bytes[6] == 0x1A
                && bytes[7] == 0x0A) {
            return "image/png";
        }
        if (bytes.length >= 12
                && bytes[0] == 0x52
                && bytes[1] == 0x49
                && bytes[2] == 0x46
                && bytes[3] == 0x46
                && bytes[8] == 0x57
                && bytes[9] == 0x45
                && bytes[10] == 0x42
                && bytes[11] == 0x50) {
            return "image/webp";
        }
        return null;
    }

    private void requireImportAccess(DataSource ds, long actorUserId) {
        if (!canImportPhotos(ds, actorUserId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "Bulk PSPA photo import requires students.photos_manage or registrar.merge.");
        }
    }

    private static String nameGradeKey(String lastName, String firstName, String grade) {
        return lastName.trim().toLowerCase(Locale.ROOT)
                + "|" + firstName.trim().toLowerCase(Locale.ROOT)
                + "|" + normalizeGrade(grade);
    }

    private static String normalizeGrade(String grade) {
        String clean = grade == null ? "" : grade.trim().toLowerCase(Locale.ROOT);
        while (clean.length() > 1 && clean.startsWith("0") && Character.isDigit(clean.charAt(1))) {
            clean = clean.substring(1);
        }
        return clean;
    }

    private static String normalizeHeaderKey(String header) {
        if (header == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(header.length());
        for (int i = 0; i < header.length(); i++) {
            char ch = header.charAt(i);
            if (Character.isLetterOrDigit(ch)) {
                sb.append(Character.toLowerCase(ch));
            }
        }
        return sb.toString();
    }

    private static String colAt(List<String> cols, int index) {
        if (index < 0 || index >= cols.size()) {
            return "";
        }
        String val = cols.get(index);
        return val == null ? "" : val.trim();
    }

    private static String stripSurroundingQuotes(String value) {
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1).trim();
        }
        return value;
    }

    private static String extractBasename(String path) {
        int idx = path.lastIndexOf('/');
        return idx >= 0 ? path.substring(idx + 1) : path;
    }

    private static String stripExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private static String sanitizeBatchFileName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return "pspa-import.zip";
        }
        String normalized = rawName.replace('\\', '/').trim();
        int slash = normalized.lastIndexOf('/');
        String base = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        base = base.replace("\0", "").trim();
        if (base.isEmpty()) {
            base = "pspa-import.zip";
        }
        return base.length() > MAX_FILE_NAME_LENGTH ? base.substring(0, MAX_FILE_NAME_LENGTH) : base;
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        Instant instant = readNullableUtcInstant(rs, column);
        return instant != null ? instant : Instant.EPOCH;
    }

    private static Instant readNullableUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        if (ldt != null) {
            return ldt.toInstant(ZoneOffset.UTC);
        }
        Timestamp ts = rs.getTimestamp(column);
        return ts != null ? ts.toInstant() : null;
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
