package org.hydrogen.web.home;

import org.hydrogen.domain.home.StaffToday;
import org.hydrogen.domain.home.TeacherNow;
import org.hydrogen.domain.home.TodoResult;

/**
 * Everything the Home template shows. {@code teacher} and {@code staff} are null when the person has no such role.
 */
public record HomePage(String districtName, boolean privacyBlurred, String greeting, TeacherNow teacher, StaffToday staff,
        TodoResult todos, boolean showDismissed, String notice) {

    public boolean hasTodos() {
        return !todos.items().isEmpty();
    }

    public boolean isEmpty() {
        return teacher == null && staff == null && todos.items().isEmpty();
    }
}
