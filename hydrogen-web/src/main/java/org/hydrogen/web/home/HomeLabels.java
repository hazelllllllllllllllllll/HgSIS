package org.hydrogen.web.home;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.hydrogen.domain.home.TeacherNow;

/** The plain words Home prints for states and times. Severity and state are always words, never colour alone. */
public final class HomeLabels {

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final DateTimeFormatter SNOOZE_TIME =
            DateTimeFormatter.ofPattern("MMM d, yyyy, h:mm a z", Locale.US);

    private HomeLabels() {}

    public static String slotState(TeacherNow.SlotState state) {
        return switch (state) {
            case NOW -> "Happening now";
            case NEXT -> "Up next";
            case DONE -> "Finished";
            case LATER -> "Later today";
            case ALL_DAY -> "All day";
        };
    }

    public static String dayState(TeacherNow.State state) {
        return switch (state) {
            case IN_CLASS -> "In class";
            case BETWEEN_CLASSES -> "Between classes";
            case BEFORE_SCHOOL -> "Before the first class";
            case AFTER_SCHOOL -> "All classes finished for today";
            case NO_CLASSES_TODAY -> "No classes today";
        };
    }

    public static String attendance(TeacherNow.Slot slot) {
        if (!slot.takesAttendance()) {
            return "Not taken in this class";
        }
        return slot.attendanceSubmitted() ? "Submitted" : "Not submitted";
    }

    public static String times(TeacherNow.Slot slot) {
        if (slot.startsAt() == null || slot.endsAt() == null) {
            return "All day";
        }
        return clock(slot.startsAt()) + " – " + clock(slot.endsAt());
    }

    public static String clock(LocalTime time) {
        return CLOCK.format(time);
    }

    /** Formats a snooze deadline in the district's local time zone (never raw UTC ISO-8601). */
    public static String snoozedUntil(Instant until, ZoneId zone) {
        return SNOOZE_TIME.format(until.atZone(zone));
    }

    /** The shared flag classes for a severity; the word itself is always printed inside. */
    public static String flagClass(org.hydrogen.domain.home.TodoSeverity severity) {
        return severity == org.hydrogen.domain.home.TodoSeverity.INFO ? "b3c-flag" : "b3c-flag b3c-flag-warn";
    }

    public static String percent(Integer percent) {
        return percent == null ? "No classes" : percent + "%";
    }
}
