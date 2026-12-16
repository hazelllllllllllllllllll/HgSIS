package org.hydrogen.domain.enrollment;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import org.hydrogen.domain.portals.GuardianPortalFlags;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * A guardian's link to one student, with the guardian's details, custody/release flags, and optional
 * court-order metadata. {@code educationalRights} is null when it is not known (for example an imported
 * link). A link is ended, never deleted: {@code endedAt} says when.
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
        String endedReason,
        String flagsJson,
        String courtOrderReference,
        LocalDate courtOrderExpiresOn) {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Object>> LIST_TYPE = new TypeReference<>() {};

    /** Backwards-compatible constructor without custody/court-order metadata. */
    public GuardianLink(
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
        this(id, studentId, guardianId, firstName, lastName, email, phoneMobile, phoneHome, phoneWork,
                preferredPhoneKind, relationship, educationalRights, livesWith, emergencyPriority, endedAt,
                endedReason, "[]", null, null);
    }

    public boolean active() {
        return endedAt == null;
    }

    public boolean hasAnyCustodyRestriction() {
        return GuardianPortalFlags.hasCustodyOrReleaseBlock(flagsJson);
    }

    public boolean hasFlag(String flagKey) {
        if (flagsJson == null || flagsJson.isBlank() || flagKey == null || flagKey.isBlank()) {
            return false;
        }
        String trimmed = flagsJson.trim();
        String target = flagKey.trim().toLowerCase(Locale.ROOT);
        if (trimmed.startsWith("[")) {
            try {
                for (Object item : JSON.readValue(trimmed, LIST_TYPE)) {
                    if (item != null && target.equals(item.toString().trim().toLowerCase(Locale.ROOT))) {
                        return true;
                    }
                }
            } catch (RuntimeException ignored) {
                return false;
            }
        }
        return false;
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
