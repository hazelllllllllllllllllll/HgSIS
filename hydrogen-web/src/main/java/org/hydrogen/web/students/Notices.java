package org.hydrogen.web.students;

import java.util.Map;

/**
 * The one-line confirmations a page shows after a change ({@code ?notice=created}). The page is given a code
 * and looks the words up here, so nothing a request carries is ever printed back.
 */
final class Notices {

    private static final Map<String, String> TEXT = Map.ofEntries(
            Map.entry("created", "Student created. Add the guardians and emergency contacts next."),
            Map.entry("saved", "Changes saved."),
            Map.entry("guardian_added", "Guardian added."),
            Map.entry("guardian_saved", "Guardian saved."),
            Map.entry("link_ended", "Link ended. It stays under past contacts."),
            Map.entry("contact_added", "Emergency contact added."),
            Map.entry("contact_saved", "Emergency contact saved."),
            Map.entry("contact_removed", "Emergency contact removed. The History keeps what it held."),
            Map.entry("household_saved", "Household saved."),
            Map.entry("enrolled", "Enrollment added."),
            Map.entry("enrollment_saved", "Enrollment changed. This does not change class schedules."),
            Map.entry("transferred", "Transferred. The old enrollment is closed and a new one is open."),
            Map.entry("withdrawn", "Withdrawn. The student's record, attendance and grades are kept."),
            Map.entry("custody_saved", "Guardian custody and release flags saved."),
            Map.entry("directory_optouts_saved", "Directory information opt-outs saved."),
            Map.entry("disclosure_recorded", "FERPA disclosure recorded in the immutable log."));

    private Notices() {}

    /** The words for a code, or null for a code this page does not know. */
    static String text(String code) {
        return code == null ? null : TEXT.get(code);
    }
}
