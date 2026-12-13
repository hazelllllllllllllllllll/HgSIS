package org.hydrogen.domain.roles;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Everything a role can be allowed to do, in menu order. Loaded from {@code dbo.permissions}, which the
 * V004 migration seeds; a role can only hold keys that are in it.
 */
public final class PermissionCatalog {

    public static final String STUDENTS_EDIT_DETAILS = "students.edit_details";
    public static final String ENROLLMENT_CODES_RECORD = "enrollment_codes.record";
    public static final String STAFF_MANAGE = "staff.manage";
    public static final String DISTRICT_SETTINGS = "district.settings";
    public static final String ROLES_EDIT = "roles.edit";

    /** The District admin role always keeps these, so a district cannot lock itself out. */
    public static final Set<String> LOCKED_ON_DISTRICT_ADMIN = Set.of(STAFF_MANAGE, DISTRICT_SETTINGS, ROLES_EDIT);

    private final List<PermissionDef> all;
    private final Map<String, PermissionDef> byKey;

    public PermissionCatalog(List<PermissionDef> permissions) {
        this.all = permissions.stream()
                .sorted((a, b) -> Integer.compare(a.sortOrder(), b.sortOrder()))
                .toList();
        this.byKey = all.stream().collect(Collectors.toUnmodifiableMap(PermissionDef::key, Function.identity()));
    }

    /** Every permission, in catalog order. */
    public List<PermissionDef> all() {
        return all;
    }

    public boolean contains(String key) {
        return byKey.containsKey(key);
    }

    public PermissionDef get(String key) {
        return byKey.get(key);
    }

    /** The permissions grouped by area, in catalog order, for the role page. */
    public Map<String, List<PermissionDef>> byArea() {
        Map<String, List<PermissionDef>> areas = new LinkedHashMap<>();
        for (PermissionDef def : all) {
            areas.computeIfAbsent(def.area(), a -> new ArrayList<>()).add(def);
        }
        return areas;
    }
}
