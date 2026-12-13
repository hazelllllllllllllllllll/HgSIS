package org.hydrogen.domain.enrollment;

import java.time.LocalDateTime;

/**
 * A guardian's link to one student, with the guardian's details. {@code educationalRights} is null when it
 * is not known (for example an imported link). A link is ended, never deleted: {@code endedAt} says when.
 */
public record GuardianLink(
        long id,
        long studentId,
        long guardianId,
        String firstName,
        String lastName,
        String email,
        String phoneMobile,
        String phoneHome,
        String phoneWork,
        String preferredPhoneKind,
        String relationship,
        Boolean educationalRights,
        boolean livesWith,
        Integer emergencyPriority,
        LocalDateTime endedAt,
        String endedReason) {

    public boolean active() {
        return endedAt == null;
    }

    public String displayName() {
        return nameOf(firstName, lastName);
    }

    /** The phone the guardian prefers, falling back to any they have. */
    public String preferredPhone() {
        String preferred = switch (preferredPhoneKind == null ? "" : preferredPhoneKind) {
            case "home" -> phoneHome;
            case "work" -> phoneWork;
            default -> phoneMobile;
        };
        if (preferred != null && !preferred.isBlank()) {
            return preferred;
        }
        for (String phone : new String[] {phoneMobile, phoneHome, phoneWork}) {
            if (phone != null && !phone.isBlank()) {
                return phone;
            }
        }
        return null;
    }

    static String nameOf(String first, String last) {
        boolean noFirst = first == null || first.isBlank();
        boolean noLast = last == null || last.isBlank();
        if (noLast) {
            return noFirst ? "Unnamed" : first;
        }
        return noFirst ? last : last + ", " + first;
    }
}
