package org.hydrogen.web.staff;

import java.util.List;
import java.util.Objects;
import org.hydrogen.domain.staff.StaffModels.SchoolOption;
import org.hydrogen.domain.staff.StaffModels.SchoolYearOption;
import org.hydrogen.domain.staff.StaffModels.StaffEndorsementGap;
import org.hydrogen.domain.staff.StaffModels.StaffTeachingSection;
import org.hydrogen.web.security.TemplateSecurity;

/**
 * View models for Track 1B ({@code V041}) JTE templates.
 * All date, timestamp, and numeric values are pre-formatted as {@link String} or primitives so JTE
 * never encounters raw {@code LocalDate}, {@code Instant}, or {@code BigDecimal} objects.
 */
public final class StaffPageModels {

    private StaffPageModels() {}

    public record StaffRowView(
            long userId,
            String displayName,
            String email,
            String pic,
            boolean validSixDigitPic,
            String primarySchoolName,
            String jobTitleOrDash,
            String fteLabel,
            String credentialChipClass,
            String credentialIcon,
            String credentialLabel,
            String statusLabel,
            String statusChipClass,
            int activeSectionCount,
            boolean hasEndorsementGap) {}

    public record StaffIndexPage(
            String districtName,
            boolean privacyBlurred,
            String currentPath,
            String activePivot,
            boolean canManageStaff,
            boolean canManageInvitations,
            String query,
            Long schoolIdFilter,
            String statusFilter,
            String auditFilter,
            boolean hasActiveFilters,
            String notice,
            String error,
            int activeStaffCount,
            int validPicCount,
            int expiringCredCount,
            int sectionsMissingPicOrEndorsement,
            List<SchoolOption> schools,
            List<StaffRowView> staffRows) {

        public StaffIndexPage {
            schools = List.copyOf(Objects.requireNonNull(schools, "schools"));
            staffRows = List.copyOf(Objects.requireNonNull(staffRows, "staffRows"));
        }
    }

    public record CredentialRowView(
            long id,
            String credentialNumber,
            String credentialType,
            String credentialTypeLabel,
            String endorsementsLabel,
            String endorsementsCsv,
            String issuedOnText,
            String expiresOnText,
            String status,
            String statusLabel,
            String expiryChipClass,
            String expiryChipIcon,
            String expiryChipText,
            String notes) {}

    public record RepAssignmentRowView(
            long id,
            long schoolYearId,
            String schoolYearName,
            long schoolId,
            String schoolName,
            String stateSchoolCode,
            String repAssignmentCode,
            String repFieldCode,
            String gradeSpan,
            String fteText,
            boolean active) {}

    public record StaffDetailPage(
            String districtName,
            boolean privacyBlurred,
            String currentPath,
            boolean canManageStaff,
            boolean canManageInvitations,
            String notice,
            String error,
            long userId,
            String displayName,
            String email,
            String pic,
            String picOrDash,
            boolean validSixDigitPic,
            String employeeNumber,
            String legalFirstName,
            String legalMiddleName,
            String legalLastName,
            String legalNameSuffix,
            String birthDateText,
            String hireDateText,
            String terminationDateText,
            String employmentStatus,
            String employmentStatusLabel,
            Long primarySchoolId,
            String primarySchoolName,
            String fteText,
            String jobTitle,
            String phone,
            String phoneOrDash,
            String roomNumber,
            boolean hasExpiringCredential,
            List<String> roleSummaries,
            List<CredentialRowView> credentials,
            CredentialRowView editingCredential,
            List<RepAssignmentRowView> repAssignments,
            String totalActiveRepFteText,
            boolean repFteExceedsOne,
            List<StaffTeachingSection> activeSections,
            List<StaffEndorsementGap> endorsementGaps,
            List<SchoolOption> schools,
            List<SchoolYearOption> schoolYears,
            long selectedSchoolYearId) {

        public StaffDetailPage {
            roleSummaries = List.copyOf(Objects.requireNonNull(roleSummaries, "roleSummaries"));
            credentials = List.copyOf(Objects.requireNonNull(credentials, "credentials"));
            repAssignments = List.copyOf(Objects.requireNonNull(repAssignments, "repAssignments"));
            activeSections = List.copyOf(Objects.requireNonNull(activeSections, "activeSections"));
            endorsementGaps = List.copyOf(Objects.requireNonNull(endorsementGaps, "endorsementGaps"));
            schools = List.copyOf(Objects.requireNonNull(schools, "schools"));
            schoolYears = List.copyOf(Objects.requireNonNull(schoolYears, "schoolYears"));
        }
    }

    public record InvitationRowView(
            long id,
            String guardianName,
            String guardianEmailOrNone,
            String studentSummary,
            String schoolName,
            String maskedCode,
            String status,
            String deliveryStatusClass,
            String deliveryStatusIcon,
            String deliveryStatusLabel,
            String expiresOnText,
            boolean canResendOrRevoke) {}

    public record PortalInvitationsPage(
            String districtName,
            boolean privacyBlurred,
            String currentPath,
            boolean canViewStaff,
            boolean canManageInvitations,
            String notice,
            String error,
            int unlinkedActiveGuardians,
            int pendingInvitations,
            int redeemedAccounts,
            int expiredOrRevoked,
            boolean hasPrintBatch,
            int printBatchCount,
            String query,
            Long schoolIdFilter,
            String gradeFilter,
            String statusFilter,
            String deliveryFilter,
            boolean hasActiveFilters,
            List<SchoolOption> schools,
            List<InvitationRowView> invitations) {

        public PortalInvitationsPage {
            schools = List.copyOf(Objects.requireNonNull(schools, "schools"));
            invitations = List.copyOf(Objects.requireNonNull(invitations, "invitations"));
        }
    }

    public record PrintLetterView(
            long invitationId,
            String districtName,
            String schoolName,
            String guardianName,
            String emailOnFileOrPrompt,
            String studentDisplayName,
            String studentSisId,
            String gradeLevelOrDash,
            String activationUrl,
            String plainCode,
            String expiresOnText,
            String generatedOnText) {}

    public record PortalInvitationsPrintPage(
            String districtName,
            String batchKey,
            boolean privacyBlurred,
            List<PrintLetterView> letters) {

        public PortalInvitationsPrintPage {
            letters = List.copyOf(Objects.requireNonNull(letters, "letters"));
        }
    }

    public record PortalActivatePage(
            String districtName,
            String nonce,
            TemplateSecurity.Csrf csrf,
            String prefilledToken,
            String prefilledEmail,
            String error,
            boolean completed,
            String completedEmail) {}
}
