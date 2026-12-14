package org.hydrogen.domain.staff;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable domain models, commands, filters, and results for Track 1B ({@code V041}):
 * Staff Directory, Michigan 6-digit PIC &amp; MDE Credentials, REP Assignments, and
 * Guardian Portal Bulk Invitations / Activation.
 */
public final class StaffModels {

    private StaffModels() {}

    /** Supported employment statuses matching {@code ck_staff_profiles_status}. */
    public static final Set<String> VALID_EMPLOYMENT_STATUSES =
            Set.of("active", "on_leave", "terminated", "contracted", "retired");

    /** Supported MDE credential and permit types matching {@code ck_staff_credentials_type}. */
    public static final Set<String> VALID_CREDENTIAL_TYPES = Set.of(
            "standard_teaching",
            "professional_teaching",
            "advanced_professional",
            "interim",
            "daily_permit",
            "full_year_permit",
            "expert_in_residence",
            "school_counselor",
            "administrator",
            "related_service",
            "other");

    /** Teaching and permit credential types that satisfy classroom educator readiness checks. */
    public static final Set<String> TEACHING_CREDENTIAL_TYPES = Set.of(
            "standard_teaching",
            "professional_teaching",
            "advanced_professional",
            "interim",
            "daily_permit",
            "full_year_permit",
            "expert_in_residence");

    /** Supported credential statuses matching {@code ck_staff_credentials_status}. */
    public static final Set<String> VALID_CREDENTIAL_STATUSES =
            Set.of("active", "expired", "pending_renewal", "revoked", "inactive");

    /** Supported invitation delivery channels matching {@code ck_guardian_invitations_channel}. */
    public static final Set<String> VALID_DELIVERY_CHANNELS = Set.of("email", "print_letter", "both");

    // ---- Shared reference rows -------------------------------------------------------------------------

    public record SchoolOption(long id, String name, String stateSchoolCode) {}

    public record SchoolYearOption(long id, String name, LocalDate startsOn, LocalDate endsOn, boolean current) {}

    // ---- Staff directory & profile ---------------------------------------------------------------------

    public record StaffFilter(
            String query,
            Long schoolId,
            String employmentStatus,
            String auditFilter,
            int expiringWithinDays) {

        public StaffFilter {
            query = query == null ? "" : query.trim();
            employmentStatus = employmentStatus == null ? "" : employmentStatus.trim();
            auditFilter = auditFilter == null ? "" : auditFilter.trim();
            if (expiringWithinDays <= 0) {
                expiringWithinDays = 60;
            }
        }

        public static StaffFilter all() {
            return new StaffFilter("", null, "", "", 60);
        }
    }

    public record StaffSummary(
            long userId,
            String displayName,
            String email,
            String userStatus,
            Long profileId,
            String pic,
            boolean validSixDigitPic,
            String employeeNumber,
            String employmentStatus,
            Long primarySchoolId,
            String primarySchoolName,
            BigDecimal fte,
            String jobTitle,
            String phone,
            String roomNumber,
            int activeCredentialCount,
            LocalDate soonestExpiryOn,
            boolean hasExpiringCredential,
            boolean hasExpiredCredential,
            boolean hasPermitOnly,
            int activeSectionCount,
            boolean hasEndorsementGap) {}

    public record StaffDirectoryResult(
            List<StaffSummary> staff,
            int totalActiveStaff,
            int validPicStaffCount,
            int expiringCredentialCount,
            int sectionsMissingPicOrCredentialCount,
            List<StaffEndorsementGap> endorsementGaps) {

        public StaffDirectoryResult {
            staff = List.copyOf(Objects.requireNonNull(staff, "staff"));
            endorsementGaps = List.copyOf(Objects.requireNonNull(endorsementGaps, "endorsementGaps"));
        }
    }

    public record StaffCredential(
            long id,
            long userId,
            String credentialNumber,
            String credentialType,
            LocalDate issuedOn,
            LocalDate expiresOn,
            List<String> endorsements,
            String status,
            String notes,
            Long daysUntilExpiry,
            boolean expiringSoon,
            boolean expired) {

        public StaffCredential {
            endorsements = List.copyOf(Objects.requireNonNull(endorsements, "endorsements"));
        }
    }

    public record ExpiringCredentialAlert(
            long credentialId,
            long userId,
            String displayName,
            String email,
            String pic,
            Long primarySchoolId,
            String primarySchoolName,
            String credentialNumber,
            String credentialType,
            LocalDate expiresOn,
            long daysUntilExpiry,
            boolean alreadyExpired) {}

    public record StaffRepAssignment(
            long id,
            long userId,
            long schoolYearId,
            String schoolYearName,
            long schoolId,
            String schoolName,
            String stateSchoolCode,
            String repAssignmentCode,
            String repFieldCode,
            String gradeSpan,
            BigDecimal fte,
            boolean active) {}

    public record StaffTeachingSection(
            long sectionId,
            long schoolYearId,
            long schoolId,
            String schoolName,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String teacherRole) {}

    public enum EndorsementIssueKind {
        MISSING_OR_INVALID_PIC,
        MISSING_ACTIVE_CREDENTIAL,
        CREDENTIAL_EXPIRING_SOON
    }

    public record StaffEndorsementGap(
            long userId,
            String displayName,
            String pic,
            long sectionId,
            long schoolId,
            String schoolName,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String teacherRole,
            EndorsementIssueKind issueKind,
            String detail) {}

    public record StaffDetail(
            long userId,
            String displayName,
            String email,
            String userStatus,
            Long profileId,
            String pic,
            boolean validSixDigitPic,
            String employeeNumber,
            String legalFirstName,
            String legalMiddleName,
            String legalLastName,
            String legalNameSuffix,
            LocalDate birthDate,
            LocalDate hireDate,
            LocalDate terminationDate,
            String employmentStatus,
            Long primarySchoolId,
            String primarySchoolName,
            BigDecimal fte,
            String jobTitle,
            String phone,
            String roomNumber,
            List<String> roleSummaries,
            List<StaffCredential> credentials,
            List<StaffRepAssignment> repAssignments,
            BigDecimal totalActiveRepFte,
            boolean repFteExceedsOne,
            List<StaffTeachingSection> activeSections,
            List<StaffEndorsementGap> endorsementGaps) {

        public StaffDetail {
            roleSummaries = List.copyOf(Objects.requireNonNull(roleSummaries, "roleSummaries"));
            credentials = List.copyOf(Objects.requireNonNull(credentials, "credentials"));
            repAssignments = List.copyOf(Objects.requireNonNull(repAssignments, "repAssignments"));
            activeSections = List.copyOf(Objects.requireNonNull(activeSections, "activeSections"));
            endorsementGaps = List.copyOf(Objects.requireNonNull(endorsementGaps, "endorsementGaps"));
        }
    }

    public record CreateStaffCommand(
            String email,
            String legalFirstName,
            String legalMiddleName,
            String legalLastName,
            String legalNameSuffix,
            String pic,
            String employeeNumber,
            LocalDate birthDate,
            LocalDate hireDate,
            String employmentStatus,
            Long primarySchoolId,
            BigDecimal fte,
            String jobTitle,
            String phone,
            String roomNumber) {}

    public record UpdateStaffProfileCommand(
            String pic,
            String employeeNumber,
            String legalFirstName,
            String legalMiddleName,
            String legalLastName,
            String legalNameSuffix,
            LocalDate birthDate,
            LocalDate hireDate,
            LocalDate terminationDate,
            String employmentStatus,
            Long primarySchoolId,
            BigDecimal fte,
            String jobTitle,
            String phone,
            String roomNumber) {}

    public record UpsertCredentialCommand(
            Long credentialId,
            String credentialNumber,
            String credentialType,
            LocalDate issuedOn,
            LocalDate expiresOn,
            List<String> endorsements,
            String status,
            String notes) {

        public UpsertCredentialCommand {
            endorsements = endorsements == null ? List.of() : List.copyOf(endorsements);
        }
    }

    public record UpsertRepAssignmentCommand(
            Long assignmentId,
            long schoolYearId,
            long schoolId,
            String repAssignmentCode,
            String repFieldCode,
            String gradeSpan,
            BigDecimal fte) {}

    public record RepAssignmentSaveResult(long assignmentId, BigDecimal totalActiveFte, boolean fteExceedsOneWarning) {}

    // ---- Guardian portal invitations & public activation -----------------------------------------------

    public record InvitationFilter(
            String query,
            Long schoolId,
            String gradeLevel,
            String status,
            String deliveryChannel,
            String batchKey) {

        public InvitationFilter {
            query = query == null ? "" : query.trim();
            gradeLevel = gradeLevel == null ? "" : gradeLevel.trim();
            status = status == null ? "" : status.trim();
            deliveryChannel = deliveryChannel == null ? "" : deliveryChannel.trim();
            batchKey = batchKey == null ? "" : batchKey.trim();
        }

        public static InvitationFilter all() {
            return new InvitationFilter("", null, "", "", "", "");
        }
    }

    public record GuardianInvitationRow(
            long id,
            long studentId,
            String studentSisId,
            String studentDisplayName,
            String gradeLevel,
            Long guardianId,
            String guardianName,
            long schoolId,
            String schoolName,
            String email,
            String maskedCodePreview,
            String status,
            String deliveryChannel,
            Instant sentAt,
            Instant expiresAt,
            Instant claimedAt,
            Instant revokedAt,
            String batchKey,
            Instant createdAt) {

        public boolean isPendingAndActive(Instant now) {
            return "pending".equals(status) && revokedAt == null && expiresAt != null && expiresAt.isAfter(now);
        }
    }

    public record UnlinkedGuardianTarget(
            long studentId,
            String studentSisId,
            String studentDisplayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            long guardianId,
            String guardianName,
            String guardianEmail,
            String relationship) {}

    public record InvitationTargetPair(long studentId, long guardianId) {}

    public record BulkInvitationCommand(
            Long schoolId,
            String gradeLevel,
            String studentSisId,
            List<InvitationTargetPair> explicitTargets,
            String deliveryChannel,
            int expiryDays,
            String activationBaseUrl,
            String districtName) {

        public BulkInvitationCommand {
            explicitTargets = explicitTargets == null ? List.of() : List.copyOf(explicitTargets);
        }
    }

    /**
     * Ephemeral print-letter payload kept strictly in memory / session for immediate printing.
     * {@link #toString()} redacts {@code rawActivationCode} so tokens are never logged.
     */
    public record PrintInvitationLetter(
            long invitationId,
            String batchKey,
            String districtName,
            String schoolName,
            String guardianName,
            String guardianEmail,
            String studentDisplayName,
            String studentSisId,
            String gradeLevel,
            String activationUrl,
            String rawActivationCode,
            LocalDate expiresOn,
            LocalDate generatedOn) {

        @Override
        public String toString() {
            return "PrintInvitationLetter[invitationId=" + invitationId
                    + ", batchKey=" + batchKey
                    + ", rawActivationCode=<redacted>, expiresOn=" + expiresOn + "]";
        }
    }

    public record BulkInvitationResult(
            String batchKey,
            int issuedCount,
            int emailedCount,
            int skippedEmailCount,
            List<PrintInvitationLetter> printLetters) {

        public BulkInvitationResult {
            printLetters = List.copyOf(Objects.requireNonNull(printLetters, "printLetters"));
        }
    }

    public record InvitationSummaryCounts(
            int unlinkedActiveGuardians,
            int pendingInvitations,
            int redeemedAccounts,
            int expiredOrRevoked) {}

    public record RedeemInvitationCommand(
            String rawToken,
            LocalDate studentBirthDate,
            String studentLastName,
            String guardianEmail,
            Long alreadySignedInUserId) {

        @Override
        public String toString() {
            return "RedeemInvitationCommand[rawToken=<redacted>, hasBirthDate=" + (studentBirthDate != null)
                    + ", hasLastName=" + (studentLastName != null && !studentLastName.isBlank())
                    + ", alreadySignedIn=" + (alreadySignedInUserId != null) + "]";
        }
    }

    public enum RedeemOutcome {
        CLAIMED,
        INVALID_OR_EXPIRED,
        ACCOUNT_CONFLICT
    }

    public record RedeemInvitationResult(
            RedeemOutcome outcome,
            String normalizedEmail,
            boolean alreadySignedIn,
            Long linkedUserId) {

        public static RedeemInvitationResult invalidOrExpired() {
            return new RedeemInvitationResult(RedeemOutcome.INVALID_OR_EXPIRED, null, false, null);
        }

        public static RedeemInvitationResult accountConflict() {
            return new RedeemInvitationResult(RedeemOutcome.ACCOUNT_CONFLICT, null, false, null);
        }

        public static RedeemInvitationResult claimed(String normalizedEmail, boolean alreadySignedIn, long linkedUserId) {
            return new RedeemInvitationResult(RedeemOutcome.CLAIMED, normalizedEmail, alreadySignedIn, linkedUserId);
        }
    }
}
