package org.hydrogen.domain.roles;

/** One line of the role list: the role and how many active assignments hold it. */
public record RoleSummary(Role role, int assigneeCount) {}
