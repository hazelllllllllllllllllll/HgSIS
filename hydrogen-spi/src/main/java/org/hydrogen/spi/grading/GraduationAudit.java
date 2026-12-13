package org.hydrogen.spi.grading;

import java.math.BigDecimal;
import java.util.List;

/** Result of a graduation audit. */
public record GraduationAudit(String status, BigDecimal totalEarned, BigDecimal totalRequired,
                              List<AreaProgress> areas, List<FailedCourse> failedCourses,
                              List<CoreShortfall> coreShortfalls) {

    public GraduationAudit {
        areas = List.copyOf(areas);
        failedCourses = List.copyOf(failedCourses);
        coreShortfalls = List.copyOf(coreShortfalls);
    }

    /** Overall status values. */
    public static final class Status {
        public static final String MET = "met";
        public static final String ON_TRACK = "on_track";
        public static final String BEHIND = "behind";
        public static final String ACTION_NEEDED = "action_needed";

        private Status() {}
    }

    /** {@code personalCurriculumOverride} is the override that replaced the required credits, or {@code null}. */
    public record AreaProgress(String area, String label, BigDecimal earned, BigDecimal required,
                               BigDecimal remaining, boolean met,
                               GraduationAuditInput.CurriculumOverride personalCurriculumOverride) {}

    /** A course attempt with no earned credit that was never recovered by a passing attempt of the same code. */
    public record FailedCourse(long entryId, String courseCode, String courseTitle, String mark) {}

    public record CoreShortfall(String area, String label, BigDecimal earned, BigDecimal expected,
                                BigDecimal required) {}
}
