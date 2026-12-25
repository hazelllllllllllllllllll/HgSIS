package org.hydrogen.domain.olr;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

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
}
