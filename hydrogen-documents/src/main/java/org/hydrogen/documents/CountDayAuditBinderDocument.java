package org.hydrogen.documents;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Immutable print model for the Michigan ISD Pupil Accounting Count Day Audit Binder.
 *
 * <p><b>Privacy invariant:</b> Contains strictly operational pupil-accounting fields (student legal/display
 * names, local SIS IDs, UICs, grade levels, claimed FTE, prorated section counts, 10/30/45-day absence
 * return verification metadata, electronic teacher attestation ledger entries, and Master Teacher List
 * PIC certification rows). Zero Tier-3 clinical, counseling, health, or McKinney-Vento / housing-stability
 * data is ever modeled or printed.
 */
public record CountDayAuditBinderDocument(
        DistrictHeader district,
        String cycleLabel,
        LocalDate countDate,
        String auditStatus,
        LocalDate generatedOn,
        BigDecimal totalClaimedFte,
        int totalStudents,
        int presentCount,
        int returnedCount,
        int pendingCount,
        int ineligibleCount,
        List<AlphaRow> alphaList,
        List<AbsenceReturnRow> absenceReturnLog,
        List<AttestationRow> teacherAttestations,
        LocalDate fortyFiveDayDeadline,
        List<MasterTeacherRow> masterTeacherList) {

    public CountDayAuditBinderDocument {
        Objects.requireNonNull(district, "district");
        Objects.requireNonNull(countDate, "countDate");
        Objects.requireNonNull(generatedOn, "generatedOn");
        cycleLabel = clean(cycleLabel);
        auditStatus = clean(auditStatus);
        totalClaimedFte = normalizeFte(totalClaimedFte);
        totalStudents = Math.max(0, totalStudents);
        presentCount = Math.max(0, presentCount);
        returnedCount = Math.max(0, returnedCount);
        pendingCount = Math.max(0, pendingCount);
        ineligibleCount = Math.max(0, ineligibleCount);
        alphaList = alphaList == null ? List.of() : List.copyOf(alphaList);
        absenceReturnLog = absenceReturnLog == null ? List.of() : List.copyOf(absenceReturnLog);
        teacherAttestations = teacherAttestations == null ? List.of() : List.copyOf(teacherAttestations);
        fortyFiveDayDeadline = fortyFiveDayDeadline == null ? countDate.plusDays(45) : fortyFiveDayDeadline;
        masterTeacherList = masterTeacherList == null ? List.of() : List.copyOf(masterTeacherList);
    }

    /** Backwards-compatible 14-argument constructor preserving V054 callers. */
    public CountDayAuditBinderDocument(
            DistrictHeader district,
            String cycleLabel,
            LocalDate countDate,
            String auditStatus,
            LocalDate generatedOn,
            BigDecimal totalClaimedFte,
            int totalStudents,
            int presentCount,
            int returnedCount,
            int pendingCount,
            int ineligibleCount,
            List<AlphaRow> alphaList,
            List<AbsenceReturnRow> absenceReturnLog,
            List<AttestationRow> teacherAttestations) {
        this(
                district,
                cycleLabel,
                countDate,
                auditStatus,
                generatedOn,
                totalClaimedFte,
                totalStudents,
                presentCount,
                returnedCount,
                pendingCount,
                ineligibleCount,
                alphaList,
                absenceReturnLog,
                teacherAttestations,
                countDate == null ? null : countDate.plusDays(45),
                List.of());
    }

    /** Section 1 building alpha list row for an enrolled student on Count Day. */
    public record AlphaRow(
            String schoolName,
            String studentName,
            String localId,
            String uic,
            String gradeLevel,
            BigDecimal claimedFte,
            String auditStatus,
            String countDayCode,
            Integer proratedSectionsEligible,
            Integer proratedSectionsTotal) {
        public AlphaRow {
            schoolName = clean(schoolName);
            studentName = clean(studentName);
            localId = clean(localId);
            uic = clean(uic);
            gradeLevel = clean(gradeLevel);
            claimedFte = normalizeFte(claimedFte);
            auditStatus = clean(auditStatus);
            countDayCode = clean(countDayCode);
        }

        /** Backwards-compatible 8-argument constructor preserving V054 callers. */
        public AlphaRow(
                String schoolName,
                String studentName,
                String localId,
                String uic,
                String gradeLevel,
                BigDecimal claimedFte,
                String auditStatus,
                String countDayCode) {
            this(schoolName, studentName, localId, uic, gradeLevel, claimedFte, auditStatus, countDayCode, null, null);
        }
    }

    /** Section 2 row documenting 10-day unexcused, 30-day excused, or 45-day suspended return verification. */
    public record AbsenceReturnRow(
            String schoolName,
            String studentName,
            String localId,
            String uic,
            String gradeLevel,
            String auditStatus,
            String countDayCode,
            LocalDate returnDate,
            LocalDate deadlineDate,
            Integer daysRemaining,
            String auditorNotes,
            String evidenceRef,
            Integer proratedSectionsEligible,
            Integer proratedSectionsTotal) {
        public AbsenceReturnRow {
            schoolName = clean(schoolName);
            studentName = clean(studentName);
            localId = clean(localId);
            uic = clean(uic);
            gradeLevel = clean(gradeLevel);
            auditStatus = clean(auditStatus);
            countDayCode = clean(countDayCode);
            auditorNotes = clean(auditorNotes);
            evidenceRef = clean(evidenceRef);
        }

        /** Backwards-compatible 12-argument constructor preserving V054 callers. */
        public AbsenceReturnRow(
                String schoolName,
                String studentName,
                String localId,
                String uic,
                String gradeLevel,
                String auditStatus,
                String countDayCode,
                LocalDate returnDate,
                LocalDate deadlineDate,
                Integer daysRemaining,
                String auditorNotes,
                String evidenceRef) {
            this(
                    schoolName,
                    studentName,
                    localId,
                    uic,
                    gradeLevel,
                    auditStatus,
                    countDayCode,
                    returnDate,
                    deadlineDate,
                    daysRemaining,
                    auditorNotes,
                    evidenceRef,
                    null,
                    null);
        }
    }

    /** Section 3 signed electronic teacher attendance attestation ledger entry. */
    public record AttestationRow(
            String schoolName,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String periodLabel,
            String teacherName,
            int presentCount,
            int absentCount,
            int tardyCount,
            Instant attestedAt,
            String snapshotSha256,
            boolean principalCosigned,
            String cosignedByName,
            Instant cosignedAt) {
        public AttestationRow {
            schoolName = clean(schoolName);
            courseCode = clean(courseCode);
            courseTitle = clean(courseTitle);
            sectionNumber = clean(sectionNumber);
            periodLabel = clean(periodLabel);
            teacherName = clean(teacherName);
            presentCount = Math.max(0, presentCount);
            absentCount = Math.max(0, absentCount);
            tardyCount = Math.max(0, tardyCount);
            snapshotSha256 = clean(snapshotSha256);
            cosignedByName = clean(cosignedByName);
        }
    }

    /** Section 4 Master Teacher List entry linking assigned teachers, PICs, sections, and attestation status. */
    public record MasterTeacherRow(
            String schoolName,
            String teacherName,
            String pic,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String periodLabel,
            boolean attested,
            Instant attestedAt,
            boolean principalCosigned,
            String cosignedByName,
            Instant cosignedAt) {
        public MasterTeacherRow {
            schoolName = clean(schoolName);
            teacherName = clean(teacherName);
            pic = clean(pic);
            courseCode = clean(courseCode);
            courseTitle = clean(courseTitle);
            sectionNumber = clean(sectionNumber);
            periodLabel = clean(periodLabel);
            cosignedByName = clean(cosignedByName);
        }
    }

    private static BigDecimal normalizeFte(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(4, RoundingMode.HALF_UP);
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }
}
