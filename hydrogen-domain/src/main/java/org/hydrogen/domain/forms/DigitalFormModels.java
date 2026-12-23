package org.hydrogen.domain.forms;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable domain models, constants, and request/response DTOs for Digital Forms, Field-Trip Slips &amp;
 * E-Signatures ({@code V090}).
 *
 * <p>All monetary figures use exact {@link BigDecimal} with scale 2; fee status pills expose strictly neutral
 * states ({@code paid}, {@code open}, {@code not_applicable}) with zero confidential benefit or adjustment detail.
 */
public final class DigitalFormModels {

    public static final Set<String> VALID_CATEGORIES = Set.of(
            "handbook", "aup", "photo_release", "field_trip", "athletic", "general");
    public static final Set<String> VALID_SIGNER_AUDIENCES = Set.of("guardian", "student", "both");
    public static final Set<String> VALID_FIELD_TYPES = Set.of(
            "checkbox", "yes_no", "text", "date", "select", "emergency_contact", "attestation");
    public static final Set<String> VALID_LANGUAGES = Set.of("en", "es", "ar", "bn");
    public static final Set<String> VALID_TARGET_SCOPES = Set.of("school", "grade", "section", "group", "student");
    public static final Set<String> VALID_PORTAL_TARGETS = Set.of("family", "student", "both");
    public static final Set<String> VALID_ASSIGNMENT_STATUSES = Set.of("draft", "published", "closed");
    public static final Set<String> VALID_SIGNER_ROLES = Set.of("guardian", "student");

    public static final String COMPLETION_SIGNED = "signed";
    public static final String COMPLETION_PENDING = "pending";
    public static final String COMPLETION_OVERDUE = "overdue";

    public static final String FEE_STATUS_NOT_APPLICABLE = "not_applicable";
    public static final String FEE_STATUS_PAID = "paid";
    public static final String FEE_STATUS_OPEN = "open";

    public static final String FEE_SYNC_NOT_APPLICABLE = "not_applicable";
    public static final String FEE_SYNC_POSTED = "posted";
    public static final String FEE_SYNC_EXISTING = "already_posted";
    public static final String FEE_SYNC_MODULE_INACTIVE = "fees_module_inactive";

    private DigitalFormModels() {}

    public static BigDecimal moneyOrNull(BigDecimal value) {
        return value == null ? null : value.setScale(2, RoundingMode.HALF_UP);
    }

    public static String normalizeLanguage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "en";
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("es") || lower.contains("span")) {
            return "es";
        }
        if (lower.startsWith("ar") || lower.contains("arab")) {
            return "ar";
        }
        if (lower.startsWith("bn") || lower.contains("beng") || lower.contains("bangla")) {
            return "bn";
        }
        return "en";
    }

    public static boolean isRtlLanguage(String language) {
        return "ar".equals(normalizeLanguage(language));
    }

    // ---- RBAC & Scoping --------------------------------------------------------------------------------

    public record SchoolFormsAccess(
            boolean canManage,
            boolean canTrack,
            boolean canRemind,
            boolean reachNoneOnly) {

        public static SchoolFormsAccess none(boolean reachNoneOnly) {
            return new SchoolFormsAccess(false, false, false, reachNoneOnly);
        }

        public boolean hasAnyAccess() {
            return canManage || canTrack || canRemind;
        }
    }

    public record FormsWorkspaceAccess(
            boolean canManage,
            boolean canTrack,
            boolean canRemind,
            boolean districtWideManage,
            boolean districtWideTrack,
            boolean districtWideRemind,
            boolean teacherSectionOnlyTrack,
            boolean reachNoneOnly,
            Set<Long> manageSchoolIds,
            Set<Long> trackSchoolIds,
            Set<Long> remindSchoolIds,
            Set<Long> teacherSectionIds) {

        public FormsWorkspaceAccess {
            manageSchoolIds = Set.copyOf(manageSchoolIds == null ? Set.of() : manageSchoolIds);
            trackSchoolIds = Set.copyOf(trackSchoolIds == null ? Set.of() : trackSchoolIds);
            remindSchoolIds = Set.copyOf(remindSchoolIds == null ? Set.of() : remindSchoolIds);
            teacherSectionIds = Set.copyOf(teacherSectionIds == null ? Set.of() : teacherSectionIds);
        }

        public static FormsWorkspaceAccess none(boolean reachNoneOnly) {
            return new FormsWorkspaceAccess(
                    false, false, false, false, false, false, false, reachNoneOnly,
                    Set.of(), Set.of(), Set.of(), Set.of());
        }

        public boolean hasAnyFormsAccess() {
            return canManage || canTrack || canRemind;
        }

        public boolean canManageSchool(Long schoolId) {
            if (!canManage) {
                return false;
            }
            if (schoolId == null) {
                return districtWideManage;
            }
            return districtWideManage || manageSchoolIds.contains(schoolId);
        }

        public boolean canTrackSchool(Long schoolId) {
            if (!canTrack) {
                return false;
            }
            if (schoolId == null) {
                return districtWideTrack;
            }
            return districtWideTrack || trackSchoolIds.contains(schoolId);
        }

        public boolean canRemindSchool(Long schoolId) {
            if (!canRemind) {
                return false;
            }
            if (schoolId == null) {
                return districtWideRemind;
            }
            return districtWideRemind || remindSchoolIds.contains(schoolId);
        }

        public boolean canTrackSection(long sectionId) {
            return canTrack && (districtWideTrack || teacherSectionIds.contains(sectionId));
        }
    }

    // ---- Reusable Templates ----------------------------------------------------------------------------

    public record FormFieldDefinition(
            String key,
            String type,
            boolean required,
            List<String> options,
            String defaultValue) {

        public FormFieldDefinition {
            options = List.copyOf(options == null ? List.of() : options);
        }
    }

    public record LocalizedFormCopy(
            String title,
            String body,
            Map<String, String> fieldLabels) {

        public LocalizedFormCopy {
            fieldLabels = fieldLabels == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(fieldLabels));
        }
    }

    public record FormTemplate(
            long id,
            Long schoolId,
            String schoolName,
            String templateKey,
            String category,
            String signerAudience,
            int versionNumber,
            List<FormFieldDefinition> fields,
            String fieldsSchemaJson,
            Map<String, LocalizedFormCopy> labelsByLanguage,
            String labelsJson,
            Long defaultFeeCatalogId,
            String defaultFeeTitle,
            BigDecimal defaultFeeAmount,
            boolean active,
            Long createdByUserId,
            Instant createdAt,
            Instant updatedAt) {

        public FormTemplate {
            fields = List.copyOf(fields == null ? List.of() : fields);
            labelsByLanguage = labelsByLanguage == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(labelsByLanguage));
            defaultFeeAmount = moneyOrNull(defaultFeeAmount);
        }

        public LocalizedFormCopy localizedCopy(String language) {
            String lang = normalizeLanguage(language);
            LocalizedFormCopy exact = labelsByLanguage.get(lang);
            if (exact != null && exact.title() != null && !exact.title().isBlank()) {
                return exact;
            }
            LocalizedFormCopy en = labelsByLanguage.get("en");
            if (en != null) {
                return en;
            }
            return labelsByLanguage.values().stream()
                    .findFirst()
                    .orElse(new LocalizedFormCopy(templateKey, "", Map.of()));
        }

        public String englishTitle() {
            return localizedCopy("en").title();
        }
    }

    public record CreateTemplateRequest(
            Long schoolId,
            String templateKey,
            String category,
            String signerAudience,
            List<FormFieldDefinition> fields,
            Map<String, LocalizedFormCopy> labelsByLanguage,
            Long defaultFeeCatalogId) {

        public CreateTemplateRequest {
            fields = List.copyOf(fields == null ? List.of() : fields);
            labelsByLanguage = labelsByLanguage == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(labelsByLanguage));
        }
    }

    public record UpdateTemplateRequest(
            String category,
            String signerAudience,
            List<FormFieldDefinition> fields,
            Map<String, LocalizedFormCopy> labelsByLanguage,
            Long defaultFeeCatalogId,
            Boolean active) {

        public UpdateTemplateRequest {
            fields = fields == null ? null : List.copyOf(fields);
            labelsByLanguage = labelsByLanguage == null
                    ? null
                    : Collections.unmodifiableMap(new LinkedHashMap<>(labelsByLanguage));
        }
    }

    // ---- Assignments & Completion Tracking -------------------------------------------------------------

    public record FormAssignment(
            long id,
            long templateId,
            String templateKey,
            String category,
            String signerAudience,
            int templateVersion,
            long schoolYearId,
            String title,
            String targetScope,
            Long targetSchoolId,
            String targetSchoolName,
            String targetGradeLevel,
            Long targetSectionId,
            String targetSectionLabel,
            Long targetGroupId,
            String targetGroupName,
            Long targetStudentId,
            String portalTargets,
            Long feeCatalogId,
            String feeTitle,
            BigDecimal feeAmount,
            boolean autoAssessFee,
            LocalDate dueOn,
            String status,
            Instant publishedAt,
            Long createdByUserId,
            Instant createdAt,
            Instant updatedAt) {

        public FormAssignment {
            feeAmount = moneyOrNull(feeAmount);
        }

        public boolean isPublished() {
            return "published".equalsIgnoreCase(status);
        }
    }

    public record CreateAssignmentRequest(
            long templateId,
            Long schoolYearId,
            String title,
            String targetScope,
            Long targetSchoolId,
            String targetGradeLevel,
            Long targetSectionId,
            Long targetGroupId,
            Long targetStudentId,
            String portalTargets,
            Long feeCatalogId,
            boolean autoAssessFee,
            LocalDate dueOn,
            boolean publishImmediately) {}

    public record CompletionRosterRow(
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            boolean adultStudent,
            String completionStatus,
            boolean guardianRequired,
            boolean guardianSigned,
            Long guardianSubmissionId,
            Instant guardianSignedAt,
            String guardianSignedName,
            boolean studentRequired,
            boolean studentSigned,
            Long studentSubmissionId,
            Instant studentSignedAt,
            String studentSignedName,
            String feeStatus,
            Long feeObligationId) {

        public boolean isSigned() {
            return COMPLETION_SIGNED.equals(completionStatus);
        }

        public String completionLabel() {
            return switch (completionStatus) {
                case COMPLETION_SIGNED -> "Signed";
                case COMPLETION_OVERDUE -> "Overdue";
                default -> "Pending";
            };
        }

        public String feePillLabel() {
            return switch (feeStatus) {
                case FEE_STATUS_PAID -> "Fee Paid";
                case FEE_STATUS_OPEN -> "Fee Open";
                default -> "";
            };
        }
    }

    public record AssignmentTrackerView(
            FormAssignment assignment,
            int totalTargeted,
            int signedCount,
            int pendingCount,
            int overdueCount,
            List<CompletionRosterRow> rows) {

        public AssignmentTrackerView {
            Objects.requireNonNull(assignment, "assignment");
            rows = List.copyOf(rows == null ? List.of() : rows);
        }
    }

    // ---- Portal Views & Pending Action Items -----------------------------------------------------------

    public record PendingPortalFormItem(
            long assignmentId,
            long studentId,
            String title,
            String category,
            String signerAudience,
            String requiredSignerRole,
            LocalDate dueOn,
            boolean overdue,
            boolean feeAttached,
            BigDecimal feeAmount,
            String href) {

        public PendingPortalFormItem {
            feeAmount = moneyOrNull(feeAmount);
        }
    }

    public record PortalFormSummary(
            long assignmentId,
            long templateId,
            String templateKey,
            String category,
            String title,
            String localizedTitle,
            String signerAudience,
            String portalTargets,
            LocalDate dueOn,
            boolean overdue,
            String status,
            boolean viewerCanSign,
            boolean viewerAlreadySigned,
            Long submissionId,
            Instant signedAt,
            String signedName,
            String contentSha256,
            boolean feeAttached,
            String feeTitle,
            BigDecimal feeAmount,
            String feeStatus,
            Long feeObligationId) {

        public PortalFormSummary {
            feeAmount = moneyOrNull(feeAmount);
        }
    }

    // ---- Submissions & E-Signatures --------------------------------------------------------------------

    public record SubmitSignatureRequest(
            long assignmentId,
            long studentId,
            String signedName,
            String signedLanguage,
            Map<String, Object> responses,
            String signerIp,
            String signerUserAgent) {

        public SubmitSignatureRequest {
            responses = responses == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(responses));
        }
    }

    public record FormSubmission(
            long id,
            long assignmentId,
            String assignmentTitle,
            long templateId,
            String templateKey,
            String category,
            int templateVersion,
            long studentId,
            String studentSisId,
            String studentDisplayName,
            String schoolName,
            String signerRole,
            long signerUserId,
            Long guardianId,
            String signedName,
            String signedLanguage,
            String signerIp,
            String signerUserAgent,
            Instant signedAt,
            Map<String, Object> responses,
            String responsesJson,
            String signedSnapshotJson,
            String contentSha256,
            Long feeObligationId,
            String feeSyncStatus) {

        public FormSubmission {
            responses = responses == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(responses));
        }
    }

    public record PortalSigningContext(
            FormAssignment assignment,
            FormTemplate template,
            long studentId,
            String studentSisId,
            String studentDisplayName,
            String gradeLevel,
            String schoolName,
            String viewerSignerRole,
            Long viewerGuardianId,
            boolean adultStudent,
            boolean ferpaAdultConsentGranted,
            boolean canSignNow,
            String blockedReason,
            FormSubmission existingSubmission,
            String preferredLanguage,
            String feeStatus,
            Long feeObligationId) {}

    // ---- Reminders -------------------------------------------------------------------------------------

    public record ReminderQueueRequest(
            long assignmentId,
            List<String> channels,
            String customMessage) {

        public ReminderQueueRequest {
            channels = List.copyOf(channels == null ? List.of() : channels);
        }
    }

    public record ReminderQueueResult(
            long assignmentId,
            Long broadcastId,
            int unsignedStudentCount,
            int adultSuppressedStudentCount,
            int excludedRestrictedGuardians,
            int queuedDeliveries,
            int suppressedOptOutCount,
            int suppressedQuietHoursCount,
            List<String> languagesUsed) {

        public ReminderQueueResult {
            languagesUsed = List.copyOf(languagesUsed == null ? List.of() : languagesUsed);
        }
    }

    // ---- Builder & Assignment Picklist Options ---------------------------------------------------------

    public record SchoolOption(long id, String name) {}

    public record FeeCatalogOption(
            long id,
            Long schoolId,
            String itemCode,
            String title,
            String feeCategory,
            BigDecimal defaultAmount) {

        public FeeCatalogOption {
            defaultAmount = moneyOrNull(defaultAmount);
        }
    }

    public record StudentGroupOption(
            long id,
            String name,
            String description,
            int memberCount) {}

    public record SectionOption(
            long id,
            long schoolId,
            String schoolName,
            String courseCode,
            String courseTitle,
            String sectionNumber) {

        public String label() {
            return courseCode + " - " + courseTitle + " (Sec " + sectionNumber + ")";
        }
    }
}
