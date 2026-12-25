package org.hydrogen.domain.preenrollment;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.hydrogen.domain.enrollment.DuplicateCandidate;

/** Immutable value objects for Pre-Enrollment &amp; Online Registration. */
public final class PreEnrollmentModels {

    private PreEnrollmentModels() {}

    public record PacketCounts(
            int total,
            int submitted,
            int infoRequested,
            int draft,
            int enrolled,
            int denied) {}

    public record PacketSummary(
            long id,
            String packetNumber,
            long schoolId,
            String schoolName,
            String schoolYearName,
            String status,
            String studentFirstName,
            String studentLastName,
            LocalDate birthDate,
            String gradeLevel,
            LocalDate requestedEntryDate,
            int checklistTotal,
            int checklistReady,
            int requiredMissingCount,
            Long promotedStudentId,
            String promotedSisId,
            Instant updatedAt) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }
    }

    public record PacketGuardian(
            long id,
            String firstName,
            String lastName,
            String relationship,
            String email,
            String phoneMobile,
            String phoneHome,
            String preferredLanguage,
            boolean interpreterNeeded,
            boolean educationalRights,
            boolean livesWith,
            int emergencyPriority) {

        public String fullName() {
            return firstName + " " + lastName;
        }
    }

    public record ChecklistItem(
            long id,
            String itemKey,
            String label,
            String description,
            boolean requiredForEnrollment,
            String status,
            String notes,
            String verifiedByName,
            Instant verifiedAt) {}

    public record PacketDetail(
            long id,
            String packetNumber,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String schoolYearName,
            String status,
            String studentFirstName,
            String studentMiddleName,
            String studentLastName,
            String preferredFirstName,
            LocalDate birthDate,
            String gender,
            String gradeLevel,
            String stateStudentId,
            String homeLanguage,
            String priorSchoolName,
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode,
            LocalDate requestedEntryDate,
            String entryCode,
            Instant submittedAt,
            String reviewedByName,
            Instant reviewedAt,
            String reviewNotes,
            Long promotedStudentId,
            Long promotedEnrollmentId,
            String promotedSisId,
            List<PacketGuardian> guardians,
            List<ChecklistItem> checklist,
            List<DuplicateCandidate> inScopeDuplicates,
            boolean outOfScopeDuplicateSuspected) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }

        public boolean isFinalized() {
            return "enrolled".equals(status) || "denied".equals(status) || "withdrawn".equals(status);
        }

        public boolean hasRequiredChecklistComplete() {
            return checklist.stream()
                    .filter(ChecklistItem::requiredForEnrollment)
                    .allMatch(c -> "verified".equals(c.status()) || "waived".equals(c.status()));
        }

        public boolean hasExactStateIdConflict() {
            return inScopeDuplicates.stream().anyMatch(DuplicateCandidate::sameStateId);
        }

        public boolean hasPossibleDuplicate() {
            return !inScopeDuplicates.isEmpty() || outOfScopeDuplicateSuspected;
        }
    }

    public record GuardianDraft(
            String firstName,
            String lastName,
            String relationship,
            String email,
            String phoneMobile,
            String phoneHome,
            String preferredLanguage,
            boolean interpreterNeeded,
            boolean educationalRights,
            boolean livesWith,
            int emergencyPriority) {}

    public record CreatePacketRequest(
            long schoolId,
            String studentFirstName,
            String studentMiddleName,
            String studentLastName,
            String preferredFirstName,
            LocalDate birthDate,
            String gender,
            String gradeLevel,
            String stateStudentId,
            String homeLanguage,
            String priorSchoolName,
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode,
            LocalDate requestedEntryDate,
            String entryCode,
            boolean submitImmediately,
            GuardianDraft primaryGuardian) {}

    public record PromotionResult(
            long packetId,
            long studentId,
            long enrollmentId,
            String sisId,
            int guardiansCreated,
            boolean householdCreated,
            boolean linkedExistingFamilyAccount,
            Long primaryUnlinkedGuardianId,
            String primaryUnlinkedGuardianEmail,
            long schoolId) {

        public PromotionResult(
                long packetId,
                long studentId,
                long enrollmentId,
                String sisId,
                int guardiansCreated,
                boolean householdCreated) {
            this(
                    packetId,
                    studentId,
                    enrollmentId,
                    sisId,
                    guardiansCreated,
                    householdCreated,
                    false,
                    null,
                    null,
                    0L);
        }
    }
}
