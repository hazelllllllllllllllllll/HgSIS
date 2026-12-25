package org.hydrogen.domain.olr;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.hydrogen.domain.forms.DigitalFormModels.FormFieldDefinition;
import org.hydrogen.domain.forms.DigitalFormModels.LocalizedFormCopy;

/**
 * Shared domain records for Public Parent Online Registration (OLR) and Annual Data Confirmation
 * ({@code V081}).
 */
public final class OlrModels {

    private OlrModels() {}

    /** District-level OLR and Annual Data Confirmation campaign settings for one school year. */
    public record OlrCampaignView(
            long id,
            long schoolYearId,
            String schoolYearName,
            boolean publicOlrEnabled,
            List<Long> allowedSchoolIds,
            String welcomeMessage,
            boolean dataConfirmationEnabled,
            boolean gateScheduleUntilConfirmed,
            Instant updatedAt) {

        public OlrCampaignView {
            allowedSchoolIds = allowedSchoolIds == null ? List.of() : List.copyOf(allowedSchoolIds);
        }
    }

    /** Active school selectable on the public Online Registration intake form. */
    public record PublicOlrSchoolOption(long id, String name) {}

    /** Unauthenticated public Online Registration packet submission payload. */
    public record PublicOlrSubmissionRequest(
            long schoolId,
            String studentFirstName,
            String studentMiddleName,
            String studentLastName,
            LocalDate birthDate,
            String gender,
            String gradeLevel,
            String homeLanguage,
            String priorSchoolName,
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode,
            LocalDate requestedEntryDate,
            String preferredLanguage,
            String applicantEmail,
            String guardianFirstName,
            String guardianLastName,
            String guardianRelationship,
            String guardianEmail,
            String guardianPhone,
            boolean interpreterNeeded,
            String eSignedName,
            String siblingGroupKey) {}

    /**
     * Receipt returned once after submitting a public OLR packet. The {@code resumeToken} is returned
     * once and only its SHA-256 hash is stored in {@code dbo.pre_enrollment_packets}.
     */
    public record PublicOlrSubmittedResult(
            long packetId,
            String packetNumber,
            String resumeToken,
            String siblingGroupKey,
            String status) {

        @Override
        public String toString() {
            return "PublicOlrSubmittedResult[packetId=" + packetId
                    + ", packetNumber=" + packetNumber
                    + ", resumeToken=<redacted>"
                    + ", siblingGroupKey=" + siblingGroupKey
                    + ", status=" + status + "]";
        }
    }

    /** Status view returned by save-and-resume lookup only after constant-time SHA-256 token verification. */
    public record PublicOlrPacketStatusView(
            long packetId,
            String packetNumber,
            String status,
            String schoolName,
            String studentFirstName,
            String studentLastName,
            String gradeLevel,
            String preferredLanguage,
            Instant submittedAt,
            String reviewNotes,
            List<String> missingChecklistItems) {

        public PublicOlrPacketStatusView {
            missingChecklistItems =
                    missingChecklistItems == null ? List.of() : List.copyOf(missingChecklistItems);
        }
    }

    /** Prefilled returning-student Annual Data Confirmation view for a linked guardian. */
    public record ConfirmationStudentDraft(
            long studentId,
            String firstName,
            String lastName,
            String gradeLevel,
            String homeLanguage,
            String streetLine1,
            String city,
            String stateCode,
            String postalCode,
            String guardianName,
            String guardianPhone,
            String guardianEmail,
            String status,
            boolean addressChanged,
            Instant confirmedAt,
            String eSignedName) {}

    /** Guardian submission payload for a returning student's Annual Data Confirmation. */
    public record AnnualConfirmationSubmitRequest(
            long studentId,
            String preferredFirstName,
            String homeLanguage,
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode,
            String guardianPhoneMobile,
            String guardianEmail,
            String emergencyContactName,
            String emergencyContactPhone,
            boolean directoryOptOut,
            boolean handbookAcknowledged,
            String eSignedName) {}

    /** School-by-school Annual Data Confirmation completion rollup for registrars. */
    public record ConfirmationCompletionSummary(
            long schoolId,
            String schoolName,
            int totalStudents,
            int confirmedCount,
            int residencyReviewCount,
            int pendingCount) {}

    /** Verified guardian &amp; household details used to pre-fill Family Access new-student enrollment. */
    public record GuardianHouseholdPrefill(
            long guardianId,
            String firstName,
            String lastName,
            String email,
            String phone,
            String preferredLanguage,
            boolean interpreterNeeded,
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode) {}

    /** Summary of an enrollment packet submitted by a signed-in Family Access guardian. */
    public record GuardianSubmittedPacketSummary(
            long packetId,
            String packetNumber,
            String status,
            String schoolName,
            String studentFirstName,
            String studentLastName,
            String gradeLevel,
            LocalDate requestedEntryDate,
            Instant submittedAt,
            String reviewNotes,
            Long promotedStudentId) {}

    /** Active reusable Digital Form template selectable for attachment in OLR settings. */
    public record OlrAttachableFormTemplate(
            long templateId,
            String templateKey,
            String title,
            String category,
            int versionNumber,
            Long schoolId,
            String schoolName,
            Long defaultFeeCatalogId,
            int fieldCount) {}

    /** Binding payload when saving custom forms attached to an OLR campaign. */
    public record OlrCampaignFormBinding(
            long templateId,
            String requirementMode,
            List<String> gradeLevels,
            boolean includeInDataConfirmation,
            int sortOrder) {

        public OlrCampaignFormBinding {
            gradeLevels = gradeLevels == null ? List.of() : List.copyOf(gradeLevels);
        }
    }

    /** Attached Digital Form template rendered inside Online Registration &amp; Family Access Enrollment. */
    public record OlrCampaignFormView(
            long id,
            long campaignId,
            long templateId,
            String templateKey,
            String category,
            int versionNumber,
            String requirementMode,
            List<String> gradeLevels,
            boolean includeInDataConfirmation,
            int sortOrder,
            Long defaultFeeCatalogId,
            List<FormFieldDefinition> fields,
            Map<String, LocalizedFormCopy> labelsByLanguage) {

        public OlrCampaignFormView {
            gradeLevels = gradeLevels == null ? List.of() : List.copyOf(gradeLevels);
            fields = fields == null ? List.of() : List.copyOf(fields);
            labelsByLanguage = labelsByLanguage == null ? Map.of() : Map.copyOf(labelsByLanguage);
        }

        public boolean isRequired() {
            return "required".equalsIgnoreCase(requirementMode);
        }

        public boolean appliesToGrade(String gradeLevel) {
            if (gradeLevels.isEmpty() || gradeLevel == null || gradeLevel.isBlank()) {
                return true;
            }
            String clean = gradeLevel.trim().toUpperCase(java.util.Locale.ROOT);
            for (String g : gradeLevels) {
                if (clean.equalsIgnoreCase(g)) {
                    return true;
                }
            }
            return false;
        }

        public LocalizedFormCopy copyFor(String language) {
            String lang = language == null ? "en" : language.trim().toLowerCase(java.util.Locale.ROOT);
            LocalizedFormCopy chosen = labelsByLanguage.get(lang);
            if (chosen != null && chosen.title() != null && !chosen.title().isBlank()) {
                return chosen;
            }
            LocalizedFormCopy en = labelsByLanguage.get("en");
            return en != null ? en : new LocalizedFormCopy(templateKey, "", Map.of());
        }

        public String fieldLabel(String fieldKey, String language) {
            LocalizedFormCopy copy = copyFor(language);
            String label = copy.fieldLabels().get(fieldKey);
            if (label != null && !label.isBlank()) {
                return label;
            }
            LocalizedFormCopy en = labelsByLanguage.get("en");
            if (en != null) {
                String enLabel = en.fieldLabels().get(fieldKey);
                if (enLabel != null && !enLabel.isBlank()) {
                    return enLabel;
                }
            }
            return fieldKey;
        }

        public String gradeLevelsCsv() {
            return String.join(", ", gradeLevels);
        }
    }

    /** Formatted field answer displayed in registrar review for a packet's custom Digital Form. */
    public record PacketFormAnswerLine(String fieldKey, String label, String displayValue) {}

    /** Saved custom Digital Form response on a pre-enrollment packet. */
    public record PacketFormResponseView(
            long id,
            long packetId,
            long templateId,
            String templateKey,
            String formTitle,
            String category,
            int templateVersion,
            boolean optedIn,
            String signedName,
            String signedLanguage,
            Instant signedAt,
            Long promotedSubmissionId,
            List<PacketFormAnswerLine> answers) {

        public PacketFormResponseView {
            answers = answers == null ? List.of() : List.copyOf(answers);
        }
    }
}
