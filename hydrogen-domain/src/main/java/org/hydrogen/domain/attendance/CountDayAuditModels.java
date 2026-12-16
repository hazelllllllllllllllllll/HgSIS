package org.hydrogen.domain.attendance;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * Domain models and permission keys for the Michigan Pupil Accounting Count Day Audit Workbench
 * and Electronic Teacher Attestation ({@code V054}/{@code V065}).
 */
public final class CountDayAuditModels {

    public static final String PERM_COUNT_DAY_AUDIT = "attendance.count_day_audit";
    public static final String PERM_COUNT_DAY_CERTIFY = "attendance.count_day_certify";
    public static final String PERM_COUNT_DAY_ATTEST = "attendance.count_day_attest";

    private CountDayAuditModels() {}

    public static final class CountDayAccessDeniedException extends RuntimeException {
        public CountDayAccessDeniedException(String message) {
            super(message);
        }
    }

    public record CountDayAuditSummary(
            long id,
            long schoolYearId,
            String schoolYearName,
            String cycleKind,
            String cycleLabel,
            LocalDate countDate,
            String status,
            int totalStudents,
            int presentCount,
            int returnedCount,
            int pendingReturnCount,
            int ineligibleCount,
            BigDecimal totalClaimedFte,
            int totalSections,
            int attestedSections,
            int cosignedSections,
            Instant refreshedAt,
            String lockedByName,
            Instant lockedAt,
            LocalDate fortyFiveDayDeadline,
            boolean statutoryDateVerified,
            String alternateDateReason) {

        public CountDayAuditSummary(
                long id,
                long schoolYearId,
                String schoolYearName,
                String cycleKind,
                String cycleLabel,
                LocalDate countDate,
                String status,
                int totalStudents,
                int presentCount,
                int returnedCount,
                int pendingReturnCount,
                int ineligibleCount,
                BigDecimal totalClaimedFte,
                int totalSections,
                int attestedSections,
                int cosignedSections,
                Instant refreshedAt,
                String lockedByName,
                Instant lockedAt) {
            this(
                    id,
                    schoolYearId,
                    schoolYearName,
                    cycleKind,
                    cycleLabel,
                    countDate,
                    status,
                    totalStudents,
                    presentCount,
                    returnedCount,
                    pendingReturnCount,
                    ineligibleCount,
                    totalClaimedFte,
                    totalSections,
                    attestedSections,
                    cosignedSections,
                    refreshedAt,
                    lockedByName,
                    lockedAt,
                    countDate == null ? null : countDate.plusDays(45),
                    true,
                    null);
        }
    }

    public record StudentDeterminationView(
            long id,
            long auditId,
            long studentId,
            String studentName,
            String localId,
            String uic,
            long schoolId,
            String schoolName,
            String gradeLevel,
            BigDecimal claimedFte,
            String auditStatus,
            String countDayCode,
            LocalDate returnDate,
            LocalDate deadlineDate,
            Integer daysRemaining,
            String auditorNotes,
            String evidenceRef,
            Instant updatedAt,
            boolean priorAttendanceVerified,
            Integer proratedSectionsEligible,
            Integer proratedSectionsTotal) {

        public StudentDeterminationView(
                long id,
                long auditId,
                long studentId,
                String studentName,
                String localId,
                String uic,
                long schoolId,
                String schoolName,
                String gradeLevel,
                BigDecimal claimedFte,
                String auditStatus,
                String countDayCode,
                LocalDate returnDate,
                LocalDate deadlineDate,
                Integer daysRemaining,
                String auditorNotes,
                String evidenceRef,
                Instant updatedAt) {
            this(
                    id,
                    auditId,
                    studentId,
                    studentName,
                    localId,
                    uic,
                    schoolId,
                    schoolName,
                    gradeLevel,
                    claimedFte,
                    auditStatus,
                    countDayCode,
                    returnDate,
                    deadlineDate,
                    daysRemaining,
                    auditorNotes,
                    evidenceRef,
                    updatedAt,
                    false,
                    null,
                    null);
        }
    }

    public record StudentSectionDeterminationView(
            long id,
            long auditId,
            long studentId,
            long sectionId,
            String courseCode,
            String sectionNumber,
            BigDecimal sectionFte,
            boolean eligible,
            String reasonCode,
            int twiWeeksCompleted) {}

    public record UpdateDeterminationRequest(
            BigDecimal claimedFte,
            String auditStatus,
            LocalDate returnDate,
            String auditorNotes,
            String evidenceRef) {}

    public record TeacherAttestationView(
            Long attestationId,
            long auditId,
            long sectionId,
            long schoolId,
            String schoolName,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String periodLabel,
            long teacherUserId,
            String teacherName,
            boolean attested,
            Instant attestedAt,
            String snapshotSha256,
            int presentCount,
            int absentCount,
            int tardyCount,
            boolean principalCosigned,
            String cosignedByName,
            Instant cosignedAt,
            String teacherPic) {

        public TeacherAttestationView(
                Long attestationId,
                long auditId,
                long sectionId,
                long schoolId,
                String schoolName,
                String courseCode,
                String courseTitle,
                String sectionNumber,
                String periodLabel,
                long teacherUserId,
                String teacherName,
                boolean attested,
                Instant attestedAt,
                String snapshotSha256,
                int presentCount,
                int absentCount,
                int tardyCount,
                boolean principalCosigned,
                String cosignedByName,
                Instant cosignedAt) {
            this(
                    attestationId,
                    auditId,
                    sectionId,
                    schoolId,
                    schoolName,
                    courseCode,
                    courseTitle,
                    sectionNumber,
                    periodLabel,
                    teacherUserId,
                    teacherName,
                    attested,
                    attestedAt,
                    snapshotSha256,
                    presentCount,
                    absentCount,
                    tardyCount,
                    principalCosigned,
                    cosignedByName,
                    cosignedAt,
                    null);
        }
    }

    public record TeacherPendingAttestation(
            long auditId,
            String cycleLabel,
            LocalDate countDate,
            long sectionId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String periodLabel,
            String schoolName,
            int enrolledCount,
            int presentCount,
            int absentCount,
            int tardyCount,
            boolean alreadyAttested,
            Instant attestedAt,
            String snapshotSha256,
            List<FrozenSectionMark> frozenMarks) {}

    public record FrozenSectionMark(
            long studentId,
            String studentName,
            String localId,
            String markCode,
            String markLabel) {}

    public record CountDayWorkbenchSnapshot(
            long currentSchoolYearId,
            String currentSchoolYearName,
            boolean canCertify,
            List<CountDayAuditSummary> audits,
            CountDayAuditSummary selectedAudit,
            List<StudentDeterminationView> determinations,
            List<TeacherAttestationView> attestations) {}
}
