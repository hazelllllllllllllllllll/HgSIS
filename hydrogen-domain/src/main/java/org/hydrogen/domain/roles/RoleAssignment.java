package org.hydrogen.domain.roles;

/** One active assignment of a role to a person, for the role page. {@code schoolName} is null when district-wide. */
public record RoleAssignment(
        long id, long userId, String userName, String userEmail, long roleId, Long schoolId, String schoolName,
        boolean fromSync) {}
