package org.hydrogen.domain.enrollment;

import java.util.List;

/**
 * What Quick Jump found for what was typed.
 *
 * @param target where to go straight away, when there is one clear answer; null when the user must choose
 * @param listPath the student list that shows every match, for when {@code target} is null
 */
public record QuickJumpResult(String target, List<ScreenMatch> screens, List<StudentSummary> students, String listPath) {

    public QuickJumpResult {
        screens = List.copyOf(screens);
        students = List.copyOf(students);
    }

    /** Where to send the browser: the target, or else the list. */
    public String destination() {
        return target != null ? target : listPath;
    }
}
