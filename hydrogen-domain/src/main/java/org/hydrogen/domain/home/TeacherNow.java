package org.hydrogen.domain.home;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

/**
 * A teacher's live day: every class they teach today in time order, which one is on now, which is next, and
 * whether each has had its attendance submitted.
 *
 * @param date     the day
 * @param now      the local time the card was worked out at
 * @param state    where the day stands
 * @param dayLabel "Day A", "Half day", "Count Day" and the like, or empty
 * @param slots    the classes, earliest first; classes with no bell period come last
 */
public record TeacherNow(LocalDate date, LocalTime now, State state, String dayLabel, List<Slot> slots) {

    public TeacherNow {
        slots = List.copyOf(slots);
    }

    public enum State { IN_CLASS, BETWEEN_CLASSES, BEFORE_SCHOOL, AFTER_SCHOOL, NO_CLASSES_TODAY }

    /** Where one class stands now. {@code ALL_DAY} classes have no bell period. */
    public enum SlotState { DONE, NOW, NEXT, LATER, ALL_DAY }

    /**
     * @param attendanceHref {@code /attendance/sections/{id}}, or null when the section does not take attendance
     */
    public record Slot(long sectionId, String courseTitle, String sectionNumber, String room, String periodCode,
            String periodName, LocalTime startsAt, LocalTime endsAt, SlotState state, int rosterCount,
            boolean takesAttendance, boolean attendanceSubmitted, String attendanceHref) {}

    public boolean isEmpty() {
        return slots.isEmpty();
    }

    /** The class on now, else the next one, else null. */
    public Slot focus() {
        for (Slot slot : slots) {
            if (slot.state() == SlotState.NOW) {
                return slot;
            }
        }
        for (Slot slot : slots) {
            if (slot.state() == SlotState.NEXT) {
                return slot;
            }
        }
        return null;
    }
}
