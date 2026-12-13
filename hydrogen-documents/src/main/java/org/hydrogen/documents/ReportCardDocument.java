package org.hydrogen.documents;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Immutable term report card model containing course marks, teacher comments, daily/period attendance,
 * and GPA / honor roll standing.
 */
public record ReportCardDocument(
        DistrictHeader district,
        StudentHeader student,
        String schoolYearName,
        String termName,
        LocalDate issuedDate,
        List<CourseGradeRow> courses,
        AttendanceSummary attendance,
        GpaHonorSummary gpaSummary,
        String schoolMessage
) {
    public ReportCardDocument {
        Objects.requireNonNull(district, "district");
        Objects.requireNonNull(student, "student");
        Objects.requireNonNull(schoolYearName, "schoolYearName");
        Objects.requireNonNull(termName, "termName");
        Objects.requireNonNull(issuedDate, "issuedDate");
        Objects.requireNonNull(attendance, "attendance");
        Objects.requireNonNull(gpaSummary, "gpaSummary");
        courses = courses == null ? List.of() : List.copyOf(courses);
        schoolMessage = schoolMessage == null ? "" : schoolMessage;
    }

    public record CourseGradeRow(
            String period,
            String courseCode,
            String courseTitle,
            String teacherName,
            String mark,
            BigDecimal percentage,
            BigDecimal creditsEarned,
            int absences,
            int tardies,
            String teacherComment
    ) {
        public CourseGradeRow {
            Objects.requireNonNull(courseTitle, "courseTitle");
            Objects.requireNonNull(mark, "mark");
            period = period == null ? "" : period;
            courseCode = courseCode == null ? "" : courseCode;
            teacherName = teacherName == null ? "" : teacherName;
            teacherComment = teacherComment == null ? "" : teacherComment;
        }
    }

    public record AttendanceSummary(
            BigDecimal daysEnrolled,
            BigDecimal daysPresent,
            BigDecimal daysAbsent,
            int dailyTardies,
            int periodAbsences,
            int periodTardies
    ) {
        public AttendanceSummary {
            Objects.requireNonNull(daysEnrolled, "daysEnrolled");
            Objects.requireNonNull(daysPresent, "daysPresent");
            Objects.requireNonNull(daysAbsent, "daysAbsent");
        }
    }

    public record GpaHonorSummary(
            BigDecimal termUnweightedGpa,
            BigDecimal termWeightedGpa,
            BigDecimal cumulativeUnweightedGpa,
            BigDecimal cumulativeWeightedGpa,
            String honorRollStatus
    ) {
        public GpaHonorSummary {
            honorRollStatus = honorRollStatus == null ? "" : honorRollStatus;
        }
    }
}
