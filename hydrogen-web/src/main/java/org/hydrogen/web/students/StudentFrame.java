package org.hydrogen.web.students;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import org.hydrogen.domain.enrollment.Neighbors;
import org.hydrogen.domain.enrollment.Student;

/**
 * What every tab of one student's record shares: whose record, which tab, the search that led here (so
 * Prev and Next step through that search and stay on the same tab), and whether the person can make changes.
 *
 * <p>The search lives in the page address, not in a cookie or the session, so two browser tabs on two
 * different searches never disturb each other.
 *
 * @param tab {@code record}, {@code guardians}, {@code enrollments} or {@code history}
 * @param q the search text the user came from; empty when they came straight to the student
 * @param notice the words to show after a change, or null
 * @param canEdit false when nobody is signed in: the forms say so instead of failing on submit
 */
public record StudentFrame(
        String districtName,
        boolean privacyBlurred,
        Student student,
        String tab,
        String q,
        Neighbors neighbors,
        String notice,
        boolean canEdit) {

    public String tabTitle() {
        return switch (tab) {
            case "guardians" -> "Family & Contacts";
            case "enrollments" -> "Enrollment & FTE";
            case "schedule" -> "Schedule";
            case "attendance" -> "Attendance";
            case "portal-access" -> "Student Portal Access";
            case "history" -> "Change History";
            default -> "General / Summary";
        };
    }

    /** The address of {@code section} for this student, carrying the search. */
    public String href(String section) {
        return hrefFor(student.id(), section);
    }

    /** The address of {@code section} for another student (Prev or Next), carrying the search and so the tab. */
    public String hrefFor(long studentId, String section) {
        return "/students/" + studentId + "/" + section + searchSuffix();
    }

    /** The address of this page, for the Privacy Blur toggle to come back to. */
    public String currentPath() {
        return "/students/" + student.id() + "/" + tab + searchSuffix();
    }

    /** The address of the student list for the search that led here. */
    public String listHref() {
        return q.isEmpty() ? "/students" : "/students?q=" + URLEncoder.encode(q, StandardCharsets.UTF_8);
    }

    private String searchSuffix() {
        return q.isEmpty() ? "" : "?q=" + URLEncoder.encode(q, StandardCharsets.UTF_8);
    }

    public boolean steps() {
        return neighbors.position() > 0;
    }
}
