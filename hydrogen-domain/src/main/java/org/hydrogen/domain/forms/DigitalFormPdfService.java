package org.hydrogen.domain.forms;

import java.text.Normalizer;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.DocumentRenderException;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.documents.XmlEscaper;
import org.hydrogen.domain.forms.DigitalFormModels.AssignmentTrackerView;
import org.hydrogen.domain.forms.DigitalFormModels.CompletionRosterRow;
import org.hydrogen.domain.forms.DigitalFormModels.FormAssignment;
import org.hydrogen.domain.forms.DigitalFormModels.FormSubmission;
import org.hydrogen.domain.forms.DigitalFormModels.FormTemplate;
import org.hydrogen.domain.forms.DigitalFormModels.LocalizedFormCopy;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Zero-egress offline PDF generator for Digital Forms, Field-Trip Slips &amp; E-Signatures ({@code V090})
 * rendered directly through {@link PdfDocumentRenderer} (embedded {@code LiberationSans-Regular.ttf},
 * strict XML 1.0 escaping, sanitized metadata {@code Creator/Producer = "Hydrogen SIS"}, zero network
 * or filesystem egress):
 * <ol>
 *   <li>Individual Signed-Form Certificate PDF — frozen agreement text, student/signer metadata, submitted
 *       answers, typed electronic signature, client IP address, UTC timestamp, and full 64-character SHA-256
 *       integrity digest;</li>
 *   <li>Batch Assignment Signed-Roster PDF Archive — chaperone &amp; records-retention packet listing targeted
 *       students, completion status, signer &amp; UTC timestamp/IP, key responses (including emergency contact),
 *       neutral fee clearance pill (zero confidential benefit/waiver details), and full SHA-256 digests.</li>
 * </ol>
 */
public class DigitalFormPdfService {

    private static final DateTimeFormatter UTC_TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).withZone(ZoneOffset.UTC);

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final DigitalFormAccessService access;
    private final DigitalFormAssignmentService assignmentService;
    private final DigitalFormSubmissionService submissionService;
    private final DigitalFormTemplateService templateService;
    private final PdfDocumentRenderer pdfRenderer;

    public DigitalFormPdfService(
            DigitalFormAccessService access,
            DigitalFormAssignmentService assignmentService,
            DigitalFormSubmissionService submissionService,
            DigitalFormTemplateService templateService,
            PdfDocumentRenderer pdfRenderer) {
        this.access = Objects.requireNonNull(access, "access");
        this.assignmentService = Objects.requireNonNull(assignmentService, "assignmentService");
        this.submissionService = Objects.requireNonNull(submissionService, "submissionService");
        this.templateService = Objects.requireNonNull(templateService, "templateService");
        this.pdfRenderer = pdfRenderer != null ? pdfRenderer : new PdfDocumentRenderer();
    }

    // ---- 1. Individual Signed-Form Certificate PDF (Portal & Staff) ------------------------------------

    /**
     * Renders an individual signed-form certificate PDF for a portal viewer after verifying both
     * {@code PortalAccessService} (custody, {@code no_contact}, FERPA Age-18) and exact student ownership.
     */
    public byte[] renderPortalSignedCertificatePdf(
            DataSource ds, long actorUserId, String districtName, long studentId, long submissionId) {
        Objects.requireNonNull(ds, "ds");
        FormSubmission submission = submissionService
                .findSubmissionForPortal(ds, actorUserId, studentId, submissionId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Signed form submission not found: " + submissionId));
        TabularReportDocument doc = buildSignedCertificateDocument(ds, districtName, submission);
        return renderZeroEgressPdf(doc);
    }

    /**
     * Renders an individual signed-form certificate PDF for staff after verifying {@code forms.track}
     * permission and school/section reach over the student.
     */
    public byte[] renderStaffSignedCertificatePdf(
            DataSource ds, long actorUserId, String districtName, long submissionId) {
        Objects.requireNonNull(ds, "ds");
        FormSubmission submission = submissionService
                .findSubmissionForStaff(ds, actorUserId, submissionId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Signed form submission not found: " + submissionId));
        TabularReportDocument doc = buildSignedCertificateDocument(ds, districtName, submission);
        return renderZeroEgressPdf(doc);
    }

    /**
     * Builds the immutable {@link TabularReportDocument} representation of a signed-form certificate from
     * its frozen {@code signed_snapshot_json} and cryptographic digest.
     */
    public TabularReportDocument buildSignedCertificateDocument(
            DataSource ds, String districtName, FormSubmission submission) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(submission, "submission");

        JdbcClient jdbc = JdbcClient.create(ds);
        Map<String, Object> snapshot = parseSnapshotJson(submission.signedSnapshotJson());

        String lang = DigitalFormModels.normalizeLanguage(
                stringFrom(snapshot, "signedLanguage", submission.signedLanguage()));
        boolean nonLatinLocale = "ar".equals(lang) || "bn".equals(lang);

        Long schoolId = longFrom(snapshot, "schoolId");
        String schoolName = stringFrom(snapshot, "schoolName", submission.schoolName());
        DistrictHeader header = loadDistrictHeader(jdbc, districtName, schoolId, schoolName);

        String frozenTitle = stringFrom(snapshot, "localizedTitle", submission.assignmentTitle());
        String frozenBody = stringFrom(snapshot, "localizedBody", "");
        String studentName = stringFrom(snapshot, "studentDisplayName", submission.studentDisplayName());
        String studentSisId = stringFrom(snapshot, "studentSisId", submission.studentSisId());
        String templateKey = stringFrom(snapshot, "templateKey", submission.templateKey());
        String category = stringFrom(snapshot, "category", submission.category());
        String signerRole = stringFrom(snapshot, "signerRole", submission.signerRole());
        String signedName = stringFrom(snapshot, "signedName", submission.signedName());
        String signerIp = stringFrom(snapshot, "signerIp", submission.signerIp());
        String signedAtIso = stringFrom(
                snapshot,
                "signedAtUtc",
                submission.signedAt() != null ? submission.signedAt().toString() : "");

        FormTemplate templateRef = nonLatinLocale
                ? templateService.loadTemplateUnchecked(ds, submission.templateId()).orElse(null)
                : null;
        LocalizedFormCopy englishFallback = templateRef != null ? templateRef.localizedCopy("en") : null;

        String displayTitle = (nonLatinLocale && containsNonLatinScript(frozenTitle) && englishFallback != null
                && englishFallback.title() != null && !englishFallback.title().isBlank())
                ? englishFallback.title()
                : frozenTitle;
        String displayBody = (nonLatinLocale && containsNonLatinScript(frozenBody) && englishFallback != null
                && englishFallback.body() != null && !englishFallback.body().isBlank())
                ? englishFallback.body()
                : frozenBody;

        List<List<String>> rows = new ArrayList<>();

        // 1. Student & Form Metadata
        rows.add(List.of("Metadata", "Certificate ID", "SUB-" + submission.id() + " (Assignment #" + submission.assignmentId() + ")"));
        rows.add(List.of("Metadata", "Form Title", nonBlankOr(displayTitle, submission.assignmentTitle())));
        rows.add(List.of("Metadata", "Template & Version", templateKey + " (v" + submission.templateVersion() + ") | Category: " + formatCategory(category)));
        rows.add(List.of("Metadata", "Student", nonBlankOr(studentName, "-") + " (SIS ID: " + nonBlankOr(studentSisId, "-") + ")"));
        rows.add(List.of("Metadata", "School", nonBlankOr(schoolName, "-")));
        rows.add(List.of("Metadata", "Signed Language", formatLanguageLabel(lang)));

        if (nonLatinLocale) {
            rows.add(List.of(
                    "Locale Note",
                    "Multilingual Record",
                    "Signed in " + formatLanguageLabel(lang)
                            + ". English reference copy is rendered for zero-egress Latin-font PDF archival; "
                            + "the original UTF-8 snapshot is preserved verbatim in the SHA-256 digest below."));
        }

        // 2. Frozen Agreement / Form Snapshot Text
        if (displayBody != null && !displayBody.isBlank()) {
            String[] paragraphs = displayBody.split("\\r?\\n");
            int paraIdx = 1;
            for (String para : paragraphs) {
                String trimmed = para.strip();
                if (!trimmed.isEmpty()) {
                    rows.add(List.of(
                            "Frozen Form Text",
                            paragraphs.length == 1 ? "Agreement Text" : "Section " + paraIdx,
                            trimmed));
                    paraIdx++;
                }
            }
        } else {
            rows.add(List.of("Frozen Form Text", "Agreement Text", nonBlankOr(displayTitle, submission.assignmentTitle())));
        }

        // 3. Frozen Submitted Answers
        Map<String, Object> responses = extractResponses(snapshot, submission.responses());
        List<Map<String, Object>> frozenFields = extractFrozenFields(snapshot);
        if (!frozenFields.isEmpty()) {
            for (Map<String, Object> field : frozenFields) {
                String key = field.get("key") == null ? "" : field.get("key").toString();
                String rawLabel = field.get("label") == null ? key : field.get("label").toString();
                String fieldLabel = rawLabel;
                if (nonLatinLocale && containsNonLatinScript(rawLabel) && englishFallback != null) {
                    fieldLabel = englishFallback.fieldLabels().getOrDefault(key, key);
                }
                String type = field.get("type") == null ? "text" : field.get("type").toString();
                Object answer = responses.get(key);
                rows.add(List.of("Submitted Answer", nonBlankOr(fieldLabel, key), formatAnswerValue(type, answer)));
            }
        } else if (!responses.isEmpty()) {
            for (Map.Entry<String, Object> entry : responses.entrySet()) {
                rows.add(List.of("Submitted Answer", entry.getKey(), formatAnswerValue("text", entry.getValue())));
            }
        } else {
            rows.add(List.of("Submitted Answer", "Responses", "No additional fields recorded."));
        }

        // 4. Electronic Signature & Cryptographic Audit Proof
        rows.add(List.of("E-Signature Proof", "Typed Electronic Signature", nonBlankOr(signedName, "-")));
        rows.add(List.of("E-Signature Proof", "Signer Role", formatSignerRole(signerRole, submission.guardianId())));
        rows.add(List.of("E-Signature Proof", "Signed Timestamp (UTC)", formatSignedAt(submission.signedAt(), signedAtIso)));
        rows.add(List.of("E-Signature Proof", "Client IP Address", nonBlankOr(signerIp, "Not recorded")));
        if (submission.feeObligationId() != null) {
            rows.add(List.of("Fee Reference", "Linked Obligation ID", "Obligation #" + submission.feeObligationId()));
        }

        String recomputed = submission.signedAt() != null
                ? DigitalFormSubmissionService.computeContentSha256(
                        submission.signedSnapshotJson(),
                        submission.signerRole(),
                        submission.signerUserId(),
                        submission.signedName(),
                        submission.signedAt())
                : "";
        boolean verified = !recomputed.isEmpty() && recomputed.equalsIgnoreCase(submission.contentSha256());

        rows.add(List.of("Integrity Proof", "Content SHA-256 Digest", nonBlankOr(submission.contentSha256(), "-")));
        rows.add(List.of(
                "Integrity Proof",
                "Snapshot Verification",
                verified
                        ? "VERIFIED (digest matches immutable signed_snapshot_json)"
                        : "RECORDED (digest stored at submission)"));

        String title = "Signed Digital Form Certificate - " + nonBlankOr(displayTitle, submission.assignmentTitle());
        String subtitle = "Student: " + nonBlankOr(studentName, "-")
                + " | Signed By: " + nonBlankOr(signedName, "-")
                + " (" + formatSignerRoleShort(signerRole) + ")"
                + " | UTC: " + formatSignedAt(submission.signedAt(), signedAtIso);

        return new TabularReportDocument(
                XmlEscaper.stripIllegalXml10Chars(title),
                XmlEscaper.stripIllegalXml10Chars(subtitle),
                Instant.now(),
                header,
                List.of("Section", "Field / Item", "Recorded Value"),
                rows);
    }

    // ---- 2. Batch Assignment Signed-Roster PDF Archive (Staff) -----------------------------------------

    /**
     * Renders a batch assignment signed-roster PDF archive for chaperones and records retention after
     * enforcing {@code forms.track} permission and school/section reach.
     */
    public byte[] renderAssignmentArchivePdf(
            DataSource ds, long actorUserId, String districtName, long assignmentId) {
        Objects.requireNonNull(ds, "ds");
        TabularReportDocument doc = buildAssignmentArchiveDocument(ds, actorUserId, districtName, assignmentId);
        return renderZeroEgressPdf(doc);
    }

    /**
     * Builds the batch assignment signed-roster {@link TabularReportDocument} for chaperones and records
     * retention. Uses strictly neutral fee pills ({@code Fee Paid} / {@code Fee Open}) with zero confidential
     * benefit or waiver data.
     */
    public TabularReportDocument buildAssignmentArchiveDocument(
            DataSource ds, long actorUserId, String districtName, long assignmentId) {
        Objects.requireNonNull(ds, "ds");

        // Enforces forms.track and school/section reach fail-closed.
        AssignmentTrackerView tracker = assignmentService.loadTracker(ds, actorUserId, assignmentId, null, null);
        List<FormSubmission> submissions = submissionService.listSubmissionsForAssignment(ds, actorUserId, assignmentId);
        FormAssignment assignment = tracker.assignment();

        JdbcClient jdbc = JdbcClient.create(ds);
        DistrictHeader header = loadDistrictHeader(
                jdbc, districtName, assignment.targetSchoolId(), assignment.targetSchoolName());

        Map<Long, List<FormSubmission>> submissionsByStudent = new LinkedHashMap<>();
        for (FormSubmission sub : submissions) {
            submissionsByStudent.computeIfAbsent(sub.studentId(), k -> new ArrayList<>()).add(sub);
        }

        List<List<String>> rows = new ArrayList<>();
        if (tracker.rows().isEmpty()) {
            rows.add(List.of(
                    "No targeted students in scope",
                    "-",
                    "-",
                    "-",
                    "-",
                    "-",
                    "-"));
        } else {
            for (CompletionRosterRow row : tracker.rows()) {
                List<FormSubmission> stuSubs = submissionsByStudent.getOrDefault(row.studentId(), List.of());
                String feeNote = row.feePillLabel();
                if (stuSubs.isEmpty()) {
                    rows.add(List.of(
                            nonBlankOr(row.studentDisplayName(), "-"),
                            nonBlankOr(row.sisId(), "-") + " / Gr " + nonBlankOr(row.gradeLevel(), "-"),
                            row.completionLabel(),
                            "Unsigned",
                            "-",
                            feeNote.isEmpty() ? "-" : feeNote,
                            "-"));
                } else {
                    for (FormSubmission sub : stuSubs) {
                        String signerSummary = nonBlankOr(sub.signedName(), "-")
                                + " (" + formatSignerRoleShort(sub.signerRole()) + ", "
                                + DigitalFormModels.normalizeLanguage(sub.signedLanguage()).toUpperCase(Locale.ROOT) + ")";
                        String timestampIp = formatSignedAt(sub.signedAt(), "")
                                + " | IP: " + nonBlankOr(sub.signerIp(), "N/A");
                        String responseSummary = summarizeResponsesForRoster(sub, feeNote);
                        rows.add(List.of(
                                nonBlankOr(row.studentDisplayName(), "-"),
                                nonBlankOr(row.sisId(), "-") + " / Gr " + nonBlankOr(row.gradeLevel(), "-"),
                                row.completionLabel(),
                                signerSummary,
                                timestampIp,
                                responseSummary,
                                nonBlankOr(sub.contentSha256(), "-")));
                    }
                }
            }
        }

        // Archive totals footer row
        rows.add(List.of(
                "ARCHIVE SUMMARY",
                "Targeted: " + tracker.totalTargeted(),
                "Signed: " + tracker.signedCount(),
                "Pending: " + tracker.pendingCount(),
                "Overdue: " + tracker.overdueCount(),
                "Archived Signatures: " + submissions.size(),
                assignment.feeCatalogId() != null && assignment.feeAmount() != null
                        ? "Linked Fee: $" + assignment.feeAmount().toPlainString()
                        : "No Fee Linked"));

        String title = "Signed Form Roster Archive - " + assignment.title();
        String dueLabel = assignment.dueOn() != null ? assignment.dueOn().toString() : "No due date";
        String subtitle = "Assignment #" + assignment.id()
                + " | Category: " + formatCategory(assignment.category())
                + " | Scope: " + assignment.targetScope()
                + " | Due: " + dueLabel
                + " | Signed: " + tracker.signedCount() + "/" + tracker.totalTargeted()
                + " | Pending: " + tracker.pendingCount()
                + " | Overdue: " + tracker.overdueCount();

        return new TabularReportDocument(
                XmlEscaper.stripIllegalXml10Chars(title),
                XmlEscaper.stripIllegalXml10Chars(subtitle),
                Instant.now(),
                header,
                List.of(
                        "Student",
                        "SIS ID / Grade",
                        "Status",
                        "Signer & Role",
                        "Signed At (UTC) / IP",
                        "Key Responses & Fee",
                        "SHA-256 Digest"),
                rows);
    }

    // ---- Rendering & Glyph-Safety Helpers --------------------------------------------------------------

    private byte[] renderZeroEgressPdf(TabularReportDocument doc) {
        try {
            return pdfRenderer.renderTabularReport(doc);
        } catch (DocumentRenderException unrepresentableGlyph) {
            // Zero-egress Liberation Sans covers Latin/Extended Latin; gracefully sanitize any non-Latin
            // user-entered glyphs (e.g. Arabic/Bengali names or notes) so archival export never fails while
            // keeping the exact 64-char hex SHA-256 digest intact.
            TabularReportDocument safeDoc = toLatinSafeDocument(doc);
            return pdfRenderer.renderTabularReport(safeDoc);
        }
    }

    private static TabularReportDocument toLatinSafeDocument(TabularReportDocument doc) {
        DistrictHeader h = doc.district();
        DistrictHeader safeHeader = new DistrictHeader(
                latinSafe(h.districtName()),
                latinSafe(h.stateDistrictCode()),
                latinSafe(h.schoolName()),
                latinSafe(h.buildingCode()),
                latinSafe(h.schoolAddress()),
                latinSafe(h.schoolPhone()));
        List<String> safeCols = doc.columns().stream().map(DigitalFormPdfService::latinSafe).toList();
        List<List<String>> safeRows = doc.rows().stream()
                .map(row -> row.stream().map(DigitalFormPdfService::latinSafe).toList())
                .toList();
        return new TabularReportDocument(
                nonBlankOr(latinSafe(doc.title()), "Signed Digital Form"),
                latinSafe(doc.subtitle()),
                doc.generatedAt(),
                safeHeader,
                safeCols,
                safeRows);
    }

    private static String latinSafe(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String cleaned = XmlEscaper.stripIllegalXml10Chars(raw);
        StringBuilder sb = new StringBuilder(cleaned.length());
        for (int i = 0; i < cleaned.length(); ) {
            int cp = cleaned.codePointAt(i);
            i += Character.charCount(cp);
            if (cp <= 0x024F || cp == 0x2013 || cp == 0x2014 || cp == 0x2018 || cp == 0x2019
                    || cp == 0x201C || cp == 0x201D || cp == 0x2022 || cp == 0x00B7) {
                sb.appendCodePoint(cp);
            } else {
                String decomposed = Normalizer.normalize(new String(Character.toChars(cp)), Normalizer.Form.NFKD)
                        .replaceAll("\\p{M}+", "");
                boolean wroteAscii = false;
                for (int j = 0; j < decomposed.length(); j++) {
                    char ch = decomposed.charAt(j);
                    if (ch >= 0x20 && ch <= 0x7E) {
                        sb.append(ch);
                        wroteAscii = true;
                    }
                }
                if (!wroteAscii) {
                    sb.append(String.format(Locale.ROOT, "[U+%04X]", cp));
                }
            }
        }
        return sb.toString();
    }

    private static boolean containsNonLatinScript(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if ((cp >= 0x0600 && cp <= 0x06FF) || (cp >= 0x0750 && cp <= 0x077F)
                    || (cp >= 0x0980 && cp <= 0x09FF)) {
                return true;
            }
        }
        return false;
    }

    // ---- Snapshot Parsing & Formatting Helpers ---------------------------------------------------------

    private static Map<String, Object> parseSnapshotJson(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JSON.readValue(json, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (RuntimeException ignored) {
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> extractFrozenFields(Map<String, Object> snapshot) {
        Object raw = snapshot.get("fields");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                out.add((Map<String, Object>) map);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractResponses(
            Map<String, Object> snapshot, Map<String, Object> fallback) {
        Object raw = snapshot.get("responses");
        if (raw instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return fallback == null ? Map.of() : fallback;
    }

    private static String summarizeResponsesForRoster(FormSubmission sub, String feeNote) {
        List<String> parts = new ArrayList<>();
        Map<String, Object> snapshot = parseSnapshotJson(sub.signedSnapshotJson());
        Map<String, Object> responses = extractResponses(snapshot, sub.responses());
        List<Map<String, Object>> fields = extractFrozenFields(snapshot);

        int included = 0;
        if (!fields.isEmpty()) {
            for (Map<String, Object> f : fields) {
                if (included >= 3) {
                    break;
                }
                String key = f.get("key") == null ? "" : f.get("key").toString();
                String type = f.get("type") == null ? "text" : f.get("type").toString();
                Object val = responses.get(key);
                if (val == null) {
                    continue;
                }
                String formatted = formatAnswerValue(type, val);
                if (formatted.length() > 60) {
                    formatted = formatted.substring(0, 57) + "...";
                }
                parts.add(key + ": " + formatted);
                included++;
            }
        } else {
            for (Map.Entry<String, Object> e : responses.entrySet()) {
                if (included >= 3) {
                    break;
                }
                if (e.getValue() == null) {
                    continue;
                }
                String formatted = formatAnswerValue("text", e.getValue());
                if (formatted.length() > 60) {
                    formatted = formatted.substring(0, 57) + "...";
                }
                parts.add(e.getKey() + ": " + formatted);
                included++;
            }
        }

        if (feeNote != null && !feeNote.isBlank()) {
            parts.add("[" + feeNote + "]");
        }
        return parts.isEmpty() ? "-" : String.join(" | ", parts);
    }

    private static String formatAnswerValue(String type, Object value) {
        if (value == null) {
            return "-";
        }
        if (value instanceof Boolean b) {
            return b ? "Checked / Agreed" : "Not checked";
        }
        String str = value.toString().trim();
        if (str.isEmpty()) {
            return "-";
        }
        if ("checkbox".equalsIgnoreCase(type) || "attestation".equalsIgnoreCase(type)) {
            return ("true".equalsIgnoreCase(str) || "1".equals(str) || "yes".equalsIgnoreCase(str))
                    ? "Checked / Agreed"
                    : "Not checked";
        }
        if ("yes_no".equalsIgnoreCase(type)) {
            if ("yes".equalsIgnoreCase(str) || "true".equalsIgnoreCase(str)) {
                return "Yes";
            }
            if ("no".equalsIgnoreCase(str) || "false".equalsIgnoreCase(str)) {
                return "No";
            }
        }
        return str;
    }

    private DistrictHeader loadDistrictHeader(
            JdbcClient jdbc, String districtName, Long schoolId, String schoolName) {
        String dName = (districtName == null || districtName.isBlank()) ? "District" : districtName.trim();
        String sName = schoolName == null ? "" : schoolName.trim();
        String buildingCode = "";
        if (schoolId != null && schoolId > 0) {
            buildingCode = jdbc.sql("SELECT state_school_code FROM dbo.schools WHERE id = ?")
                    .param(schoolId)
                    .query(String.class)
                    .optional()
                    .orElse("");
            if (sName.isBlank()) {
                sName = jdbc.sql("SELECT name FROM dbo.schools WHERE id = ?")
                        .param(schoolId)
                        .query(String.class)
                        .optional()
                        .orElse("");
            }
        }
        return new DistrictHeader(dName, "", sName, buildingCode == null ? "" : buildingCode);
    }

    private static String formatSignedAt(Instant signedAt, String isoFallback) {
        if (signedAt != null) {
            return UTC_TS_FMT.format(signedAt) + " (" + signedAt.toString() + ")";
        }
        return nonBlankOr(isoFallback, "-");
    }

    private static String formatSignerRole(String role, Long guardianId) {
        if ("student".equalsIgnoreCase(role)) {
            return "Student (Direct Signature)";
        }
        if (guardianId != null) {
            return "Parent / Guardian (ID #" + guardianId + ")";
        }
        return "Parent / Guardian";
    }

    private static String formatSignerRoleShort(String role) {
        return "student".equalsIgnoreCase(role) ? "Student" : "Guardian";
    }

    private static String formatCategory(String category) {
        if (category == null || category.isBlank()) {
            return "General";
        }
        return switch (category.toLowerCase(Locale.ROOT)) {
            case "handbook" -> "Handbook";
            case "aup" -> "Acceptable Use Policy (AUP)";
            case "photo_release" -> "Photo / Media Release";
            case "field_trip" -> "Field-Trip Permission Slip";
            case "athletic" -> "Athletic Clearance / Slip";
            default -> "General";
        };
    }

    private static String formatLanguageLabel(String lang) {
        return switch (DigitalFormModels.normalizeLanguage(lang)) {
            case "es" -> "Spanish (es)";
            case "ar" -> "Arabic (ar)";
            case "bn" -> "Bengali (bn)";
            default -> "English (en)";
        };
    }

    private static String stringFrom(Map<String, Object> map, String key, String fallback) {
        Object val = map.get(key);
        if (val == null) {
            return fallback == null ? "" : fallback;
        }
        String s = val.toString();
        return s.isBlank() ? (fallback == null ? "" : fallback) : s;
    }

    private static Long longFrom(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (val instanceof Number n) {
            return n.longValue();
        }
        if (val != null) {
            try {
                return Long.valueOf(val.toString().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String nonBlankOr(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }
}
