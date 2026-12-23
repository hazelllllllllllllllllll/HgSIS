package org.hydrogen.web.portals;

import java.util.List;
import org.hydrogen.domain.portals.PortalAccessService.LinkedStudentCard;

/**
 * Lightweight, FERPA-safe header and child-switcher view model shared across all {@code /portal/**} screens
 * rendered inside {@code layout/portal_shell.jte} and {@code portals/nav.jte}.
 *
 * <p>Locked Age-18 children carry {@code allowed() == false} and are rendered in the child switcher without
 * SIS IDs or links.
 */
public record PortalChromeModel(
        String portalLabel,
        boolean studentViewer,
        List<LinkedStudentCard> linkedStudents,
        Long activeStudentId,
        String activeTab,
        boolean showAcademics,
        boolean showAttendance,
        boolean showHousehold,
        boolean showSupport,
        int pendingActionCount,
        boolean showMessages,
        int unreadMessageCount) {

    public static final String TAB_HOME = "home";
    public static final String TAB_OVERVIEW = "overview";
    public static final String TAB_ACADEMICS = "academics";
    public static final String TAB_ATTENDANCE = "attendance";
    public static final String TAB_HOUSEHOLD = "household";
    public static final String TAB_SUPPORT = "support";
    public static final String TAB_MESSAGES = "messages";

    public PortalChromeModel {
        portalLabel = (portalLabel == null || portalLabel.isBlank())
                ? (studentViewer ? "Student Portal" : "Family Portal")
                : portalLabel;
        linkedStudents = linkedStudents == null ? List.of() : List.copyOf(linkedStudents);
        activeTab = (activeTab == null || activeTab.isBlank()) ? TAB_OVERVIEW : activeTab;
        pendingActionCount = Math.max(0, pendingActionCount);
        unreadMessageCount = Math.max(0, unreadMessageCount);
    }

    /** Backward-compatible 10-argument constructor preserving existing callers across portal controllers. */
    public PortalChromeModel(
            String portalLabel,
            boolean studentViewer,
            List<LinkedStudentCard> linkedStudents,
            Long activeStudentId,
            String activeTab,
            boolean showAcademics,
            boolean showAttendance,
            boolean showHousehold,
            boolean showSupport,
            int pendingActionCount) {
        this(
                portalLabel,
                studentViewer,
                linkedStudents,
                activeStudentId,
                activeTab,
                showAcademics,
                showAttendance,
                showHousehold,
                showSupport,
                pendingActionCount,
                !studentViewer,
                0);
    }

    /** Safe fallback for minimal slice tests where {@link PortalChromeLoader} is not wired. */
    public static PortalChromeModel defaults(boolean studentViewer, Long activeStudentId, String activeTab) {
        return new PortalChromeModel(
                studentViewer ? "Student Portal" : "Family Portal",
                studentViewer,
                List.of(),
                activeStudentId,
                activeTab,
                true,
                true,
                true,
                true,
                0,
                !studentViewer,
                0);
    }

    /** Returns a copy of this chrome model with updated messaging visibility and unread badge count. */
    public PortalChromeModel withMessages(boolean showMessages, int unreadMessageCount) {
        return new PortalChromeModel(
                portalLabel,
                studentViewer,
                linkedStudents,
                activeStudentId,
                activeTab,
                showAcademics,
                showAttendance,
                showHousehold,
                showSupport,
                pendingActionCount,
                showMessages,
                Math.max(0, unreadMessageCount));
    }

    public boolean hasMultipleChildren() {
        return !studentViewer && linkedStudents.size() >= 2;
    }

    public boolean isActiveStudent(long studentId) {
        return activeStudentId != null && activeStudentId.longValue() == studentId;
    }

    /** Compact label displayed on the persistent child-switcher summary trigger in the 48px header bar. */
    public String activeChildLabel() {
        if (activeStudentId != null) {
            for (LinkedStudentCard card : linkedStudents) {
                if (card.studentId() == activeStudentId.longValue() && card.allowed()) {
                    return card.displayName();
                }
            }
        }
        return "Switch child";
    }

    /** Target URL when switching to another linked child, preserving the active top-level portal tab. */
    public String switchHrefFor(long studentId) {
        return switch (activeTab) {
            case TAB_ACADEMICS -> "/portal/students/" + studentId + "/academics";
            case TAB_ATTENDANCE -> "/portal/students/" + studentId + "/attendance";
            case TAB_HOUSEHOLD -> "/portal/students/" + studentId + "/household";
            case TAB_SUPPORT -> "/portal/students/" + studentId + "/support";
            case TAB_MESSAGES -> "/portal/messages?studentId=" + studentId;
            default -> "/portal/students/" + studentId;
        };
    }
}
