package org.hydrogen.domain.academics;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable domain models and permission constants for Academics Core ({@code V057}):
 * Honor Roll &amp; Class Rank, Batch Michigan Merit Curriculum Graduation Audit,
 * CTE CIP/PSN + Dual Enrollment + Section 21f Virtual tracking, and Online Course Requests.
 */
public final class AcademicsModels {

    private AcademicsModels() {}

    public static final String PERM_GRADUATION_AUDIT = "academics.graduation_audit";
    public static final String PERM_HONOR_ROLL = "academics.honor_roll";
    public static final String PERM_COURSE_REQUESTS_PORTAL = "academics.course_requests_portal";

    // ---- Shared Options ---------------------------------------------------------------------------------

    public record SchoolOption(
            long id,
            String code,
            String name) {}

    public record SchoolYearOption(
            long id,
            String name,
            LocalDate startDate,
            LocalDate endDate,
            boolean active) {}

    // ---- Honor Roll -------------------------------------------------------------------------------------

    public record HonorRollRuleView(
            long id,
            Long schoolId,
            String schoolName,
            String tierName,
            int rankPriority,
            String gpaBasis,
            BigDecimal minGpa,
            BigDecimal minCreditsAttempted,
            List<String> disqualifyingGrades,
            boolean active) {

        public HonorRollRuleView {
            disqualifyingGrades = disqualifyingGrades == null ? List.of() : List.copyOf(disqualifyingGrades);
        }
    }

    public record HonorRollStudentRow(
            long studentId,
            String studentName,
            String localId,
            long schoolId,
            String schoolName,
            String gradeLevel,
            BigDecimal unweightedGpa,
            BigDecimal weightedGpa,
            BigDecimal creditsAttempted,
            String qualifiedTierName,
            int tierPriority) {}

    public record HonorRollDashboard(
            List<SchoolOption> schools,
            List<HonorRollRuleView> rules,
            List<HonorRollStudentRow> qualifyingStudents,
            Map<String, Integer> countsByTier,
            boolean canManage) {

        public HonorRollDashboard {
            schools = schools == null ? List.of() : List.copyOf(schools);
            rules = rules == null ? List.of() : List.copyOf(rules);
            qualifyingStudents = qualifyingStudents == null ? List.of() : List.copyOf(qualifyingStudents);
            countsByTier = countsByTier == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(countsByTier));
        }
    }

    public record SaveHonorRollRuleCommand(
            Long id,
            Long schoolId,
            String tierName,
            int rankPriority,
            String gpaBasis,
            BigDecimal minGpa,
            BigDecimal minCreditsAttempted,
            String disqualifyingGradesCsv,
            boolean active) {}

    // ---- Class Rank -------------------------------------------------------------------------------------

    public record ClassRankRow(
            int rank,
            int tiedCount,
            BigDecimal percentile,
            long studentId,
            String studentName,
            String localId,
            long schoolId,
            String schoolName,
            String gradeLevel,
            BigDecimal unweightedGpa,
            BigDecimal weightedGpa,
            BigDecimal creditsEarned) {}

    public record ClassRankDashboard(
            List<SchoolOption> schools,
            String gpaBasis,
            Long selectedSchoolId,
            String selectedGradeLevel,
            List<ClassRankRow> rankings,
            int cohortSize,
            BigDecimal medianGpa) {

        public ClassRankDashboard {
            schools = schools == null ? List.of() : List.copyOf(schools);
            rankings = rankings == null ? List.of() : List.copyOf(rankings);
        }
    }

    // ---- Batch Senior MMC Graduation Audit --------------------------------------------------------------

    public record MmcAreaStatus(
            String areaKey,
            String areaLabel,
            BigDecimal requiredCredits,
            BigDecimal earnedCredits,
            boolean satisfied) {}

    public record GraduationAuditRow(
            long studentId,
            String studentName,
            String localId,
            long schoolId,
            String schoolName,
            String gradeLevel,
            int cohortYear,
            BigDecimal totalCreditsEarned,
            BigDecimal totalCreditsRequired,
            BigDecimal gpa,
            String computedStatus,
            String counselorStatus,
            String effectiveStatus,
            int missingAreasCount,
            String missingAreasSummary,
            String counselorNote,
            List<MmcAreaStatus> areaBreakdown) {

        public GraduationAuditRow {
            areaBreakdown = areaBreakdown == null ? List.of() : List.copyOf(areaBreakdown);
        }
    }

    public record GraduationAuditDashboard(
            List<SchoolOption> schools,
            Long selectedSchoolId,
            String selectedGradeLevel,
            String selectedStatusFilter,
            List<GraduationAuditRow> students,
            int onTrackCount,
            int atRiskCount,
            int offTrackCount,
            int graduatedCount,
            boolean canManage) {

        public GraduationAuditDashboard {
            schools = schools == null ? List.of() : List.copyOf(schools);
            students = students == null ? List.of() : List.copyOf(students);
        }
    }

    // ---- CTE CIP/PSN, Dual Enrollment, Early Middle College & Section 21f Virtual -----------------------

    public record CteDualCourseOption(
            long id,
            String courseCode,
            String title,
            String cteCipCode,
            String ctePsn,
            String deliveryMode,
            String providerName,
            BigDecimal credits) {}

    public record StudentCteDualRow(
            long id,
            long studentId,
            String studentName,
            String localId,
            long schoolId,
            String schoolName,
            String gradeLevel,
            long schoolYearId,
            String schoolYearName,
            Long courseId,
            String courseLabel,
            String programType,
            String cteCipCode,
            String ctePsn,
            String cteStatus,
            String providerOrCollegeName,
            BigDecimal collegeCredits,
            String mentorName,
            String notes,
            String creditDesignation,
            int cteSegmentsCompleted,
            boolean earlyMiddleCollegeExempt,
            Integer tuitionBilledCents,
            Integer tuitionCapCents) {

        /** Backwards-compatible constructor prior to V073 Dual Enrollment &amp; CTE segment fields. */
        public StudentCteDualRow(
                long id,
                long studentId,
                String studentName,
                String localId,
                long schoolId,
                String schoolName,
                String gradeLevel,
                long schoolYearId,
                String schoolYearName,
                Long courseId,
                String courseLabel,
                String programType,
                String cteCipCode,
                String ctePsn,
                String cteStatus,
                String providerOrCollegeName,
                BigDecimal collegeCredits,
                String mentorName,
                String notes) {
            this(id, studentId, studentName, localId, schoolId, schoolName, gradeLevel,
                    schoolYearId, schoolYearName, courseId, courseLabel, programType,
                    cteCipCode, ctePsn, cteStatus, providerOrCollegeName, collegeCredits,
                    mentorName, notes, "both", 0, false, null, null);
        }
    }

    public record CteVirtualDashboard(
            List<SchoolOption> schools,
            List<SchoolYearOption> schoolYears,
            List<CteDualCourseOption> taggedCourses,
            List<StudentCteDualRow> enrollments,
            int cteCount,
            int dualEnrollmentCount,
            int virtual21fCount,
            boolean canManage) {

        public CteVirtualDashboard {
            schools = schools == null ? List.of() : List.copyOf(schools);
            schoolYears = schoolYears == null ? List.of() : List.copyOf(schoolYears);
            taggedCourses = taggedCourses == null ? List.of() : List.copyOf(taggedCourses);
            enrollments = enrollments == null ? List.of() : List.copyOf(enrollments);
        }
    }

    public record CreateCteDualCommand(
            long studentId,
            long schoolId,
            long schoolYearId,
            Long courseId,
            String programType,
            String cteCipCode,
            String ctePsn,
            String cteStatus,
            String providerOrCollegeName,
            BigDecimal collegeCredits,
            String mentorName,
            String notes,
            String creditDesignation,
            Integer cteSegmentsCompleted,
            boolean earlyMiddleCollegeExempt,
            Integer tuitionBilledCents,
            Integer tuitionCapCents) {

        /** Backwards-compatible constructor prior to V073 Dual Enrollment &amp; CTE segment fields. */
        public CreateCteDualCommand(
                long studentId,
                long schoolId,
                long schoolYearId,
                Long courseId,
                String programType,
                String cteCipCode,
                String ctePsn,
                String cteStatus,
                String providerOrCollegeName,
                BigDecimal collegeCredits,
                String mentorName,
                String notes) {
            this(studentId, schoolId, schoolYearId, courseId, programType,
                    cteCipCode, ctePsn, cteStatus, providerOrCollegeName,
                    collegeCredits, mentorName, notes, "both", 0, false, null, null);
        }
    }

    // ---- Online Course Requests & Student/Family Portal -------------------------------------------------

    public record CourseRequestWindowView(
            long id,
            long schoolId,
            String schoolName,
            long targetSchoolYearId,
            String targetSchoolYearName,
            LocalDate opensOn,
            LocalDate closesOn,
            int minRequests,
            int maxRequests,
            boolean portalEnabled,
            boolean currentlyOpen,
            String instructions) {}

    public record CourseDemandSummaryRow(
            long courseId,
            String courseCode,
            String title,
            String department,
            BigDecimal credits,
            int primaryRequests,
            int alternateRequests,
            int totalRequests) {}

    public record StudentCourseRequestRow(
            long id,
            long studentId,
            String studentName,
            String localId,
            String gradeLevel,
            long courseId,
            String courseCode,
            String courseTitle,
            String priority,
            String notes,
            Instant createdAt) {}

    public record CourseRequestsDashboard(
            List<SchoolOption> schools,
            List<SchoolYearOption> schoolYears,
            List<CourseRequestWindowView> windows,
            List<CourseDemandSummaryRow> demandSummary,
            List<StudentCourseRequestRow> recentRequests,
            int totalActiveRequests,
            int uniqueStudentsRequested,
            boolean canManage) {

        public CourseRequestsDashboard {
            schools = schools == null ? List.of() : List.copyOf(schools);
            schoolYears = schoolYears == null ? List.of() : List.copyOf(schoolYears);
            windows = windows == null ? List.of() : List.copyOf(windows);
            demandSummary = demandSummary == null ? List.of() : List.copyOf(demandSummary);
            recentRequests = recentRequests == null ? List.of() : List.copyOf(recentRequests);
        }
    }

    public record SaveCourseRequestWindowCommand(
            long schoolId,
            long targetSchoolYearId,
            LocalDate opensOn,
            LocalDate closesOn,
            int minRequests,
            int maxRequests,
            boolean portalEnabled,
            String instructions) {}

    public record PortalCourseCatalogItem(
            long courseId,
            String courseCode,
            String title,
            String department,
            BigDecimal credits,
            String deliveryMode,
            boolean alreadyRequested,
            String requestedPriority) {}

    public record PortalCourseRequestView(
            boolean windowOpen,
            CourseRequestWindowView activeWindow,
            List<PortalCourseCatalogItem> availableCourses,
            List<StudentCourseRequestRow> studentRequests) {

        public PortalCourseRequestView {
            availableCourses = availableCourses == null ? List.of() : List.copyOf(availableCourses);
            studentRequests = studentRequests == null ? List.of() : List.copyOf(studentRequests);
        }
    }
}
