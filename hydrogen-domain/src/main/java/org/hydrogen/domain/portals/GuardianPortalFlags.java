package org.hydrogen.domain.portals;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Portal permission and custody flags stored on {@code dbo.student_guardians} ({@code educational_rights} +
 * {@code flags_json}).
 *
 * <p>Supports both the standard {@code flags_json} string array representation (for example
 * {@code ["no_portal_access", "no_grades", "no_attendance", "custody_restricted", "no_contact"]}) and object
 * maps ({@code {"has_portal_access": false, "can_view_grades": false, "can_view_attendance": false,
 * "custody_restrictions": true}}), defaulting fail-safe whenever {@code educational_rights} is explicitly false
 * or {@code no_contact} is present, and failing closed for any {@code flags_json} that is neither a JSON array nor a
 * JSON object.
 */
public record GuardianPortalFlags(
        boolean hasPortalAccess,
        boolean canViewGrades,
        boolean canViewAttendance,
        boolean custodyRestrictions) {

    public static final String FLAG_NO_PORTAL_ACCESS = "no_portal_access";
    public static final String FLAG_NO_GRADES = "no_grades";
    public static final String FLAG_NO_ATTENDANCE = "no_attendance";
    public static final String FLAG_CUSTODY_RESTRICTED = "custody_restricted";
    public static final String FLAG_NO_CONTACT = "no_contact";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Object>> LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public static GuardianPortalFlags fullAccess() {
        return new GuardianPortalFlags(true, true, true, false);
    }

    public static GuardianPortalFlags denied() {
        return new GuardianPortalFlags(false, false, false, false);
    }

    /** Resolves effective portal flags from {@code student_guardians.educational_rights} and {@code flags_json}. */
    public static GuardianPortalFlags fromLink(Boolean educationalRights, String flagsJson) {
        boolean rightsAllowed = !Boolean.FALSE.equals(educationalRights);
        boolean portal = rightsAllowed;
        boolean grades = rightsAllowed;
        boolean attendance = rightsAllowed;
        boolean custody = false;

        if (flagsJson != null && !flagsJson.isBlank()) {
            String trimmed = flagsJson.trim();
            try {
                if (trimmed.startsWith("[")) {
                    Set<String> tokens = new LinkedHashSet<>();
                    for (Object item : JSON.readValue(trimmed, LIST_TYPE)) {
                        if (item != null) {
                            tokens.add(item.toString().trim().toLowerCase(Locale.ROOT));
                        }
                    }
                    if (tokens.contains(FLAG_NO_CONTACT)
                            || tokens.contains("custody_order")
                            || tokens.contains(FLAG_CUSTODY_RESTRICTED)
                            || tokens.contains("restricted_contact")
                            || tokens.contains("confidential_address")) {
                        custody = true;
                    }
                    if (tokens.contains(FLAG_NO_CONTACT)
                            || tokens.contains(FLAG_NO_PORTAL_ACCESS)
                            || tokens.contains("portal_disabled")) {
                        portal = false;
                    }
                    if (tokens.contains(FLAG_NO_GRADES) || tokens.contains("grades_disabled")) {
                        grades = false;
                    }
                    if (tokens.contains(FLAG_NO_ATTENDANCE) || tokens.contains("attendance_disabled")) {
                        attendance = false;
                    }
                } else if (trimmed.startsWith("{")) {
                    Map<String, Object> map = JSON.readValue(trimmed, MAP_TYPE);
                    if (isFalse(map, "has_portal_access", "hasPortalAccess")) {
                        portal = false;
                    }
                    if (isFalse(map, "can_view_grades", "canViewGrades")) {
                        grades = false;
                    }
                    if (isFalse(map, "can_view_attendance", "canViewAttendance")) {
                        attendance = false;
                    }
                    if (isTrue(map, "custody_restrictions", "custodyRestrictions", "no_contact")) {
                        custody = true;
                    }
                } else {
                    // A scalar, quoted string, or other non-object/non-array shape is not a recognized flag set:
                    // fail closed rather than treating it as "no restrictions".
                    return new GuardianPortalFlags(false, false, false, true);
                }
            } catch (RuntimeException malformed) {
                // Fail closed if flags_json cannot be parsed cleanly.
                return new GuardianPortalFlags(false, false, false, true);
            }
        }

        if (!portal) {
            return new GuardianPortalFlags(false, false, false, custody);
        }
        return new GuardianPortalFlags(true, grades, attendance, custody);
    }

    /** Serializes these flags back into {@code dbo.student_guardians.flags_json} while preserving other flags. */
    public String mergeIntoFlagsJson(String existingFlagsJson) {
        Set<String> kept = new LinkedHashSet<>();
        if (existingFlagsJson != null && existingFlagsJson.trim().startsWith("[")) {
            try {
                for (Object item : JSON.readValue(existingFlagsJson.trim(), LIST_TYPE)) {
                    if (item != null) {
                        String token = item.toString().trim();
                        String lower = token.toLowerCase(Locale.ROOT);
                        if (!Set.of(FLAG_NO_PORTAL_ACCESS, "portal_disabled",
                                FLAG_NO_GRADES, "grades_disabled",
                                FLAG_NO_ATTENDANCE, "attendance_disabled",
                                FLAG_CUSTODY_RESTRICTED).contains(lower)) {
                            kept.add(token);
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // Replace with clean canonical array below.
            }
        }
        if (!hasPortalAccess) {
            kept.add(FLAG_NO_PORTAL_ACCESS);
        }
        if (!canViewGrades) {
            kept.add(FLAG_NO_GRADES);
        }
        if (!canViewAttendance) {
            kept.add(FLAG_NO_ATTENDANCE);
        }
        if (custodyRestrictions) {
            kept.add(FLAG_CUSTODY_RESTRICTED);
        }
        return JSON.writeValueAsString(new ArrayList<>(kept));
    }

    private static boolean isFalse(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object val = map.get(key);
            if (val instanceof Boolean b && !b) {
                return true;
            }
            if (val instanceof String s && "false".equalsIgnoreCase(s.trim())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTrue(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object val = map.get(key);
            if (val instanceof Boolean b && b) {
                return true;
            }
            if (val instanceof String s && "true".equalsIgnoreCase(s.trim())) {
                return true;
            }
        }
        return false;
    }
}
