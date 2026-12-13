package org.hydrogen.domain.home;

/** How urgent a To-Do is. The label is the word printed on the page: severity is never shown by colour alone. */
public enum TodoSeverity {
    CRITICAL("Critical"), WARNING("Warning"), INFO("Info");

    private final String label;

    TodoSeverity(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
