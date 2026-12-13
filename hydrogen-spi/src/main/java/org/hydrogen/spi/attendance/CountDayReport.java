package org.hydrogen.spi.attendance;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** Result of a Count Day audit. Rows are ordered by lower(last name), lower(first name), student id, enrollment id. */
public record CountDayReport(LocalDate countDay, Summary summary, List<Row> rows) {

    public CountDayReport {
        rows = List.copyOf(rows);
    }

    /** Overall status values of a {@link Row}. */
    public static final class Status {
        public static final String COUNTED_FULL = "counted_full";
        public static final String IN_WINDOW = "in_window";
        public static final String NEEDS_PRIOR_ATTENDANCE = "needs_prior_attendance";
        public static final String UNMARKED = "unmarked";
        public static final String PARTIAL_FTE = "partial_fte";
        public static final String NOT_COUNTED = "not_counted";

        private Status() {}
    }

    /** Per-class status values of a {@link MissedClass}. */
    public static final class MissedStatus {
        public static final String UNMARKED = "unmarked";
        public static final String NEEDS_PRIOR_ATTENDANCE = "needs_prior_attendance";
        public static final String RETURNED = "returned";
        public static final String IN_WINDOW = "in_window";
        public static final String MISSED = "missed";

        private MissedStatus() {}
    }

    public record Summary(int totalStudents, int countedFull, int inWindow, int needsPriorAttendance, int unmarked,
                          int partialFte, int notCounted, BigDecimal enrolledFte, BigDecimal countableFte) {}

    public record Row(long studentId, long schoolId, long enrollmentId, String status, BigDecimal enrolledFte,
                      BigDecimal countableFte, int totalClasses, int countedClasses, List<MissedClass> missedClasses,
                      LocalDate tenDayDeadline, LocalDate thirtyDayDeadline) {
        public Row {
            missedClasses = List.copyOf(missedClasses);
        }
    }

    public record MissedClass(Long sectionId, String periodCode, String code, boolean excused, boolean priorAttended,
                              String status, LocalDate deadline, LocalDate returnedOn) {}
}
