package org.hydrogen.domain.sped;

/** Minimal active staff picker option for case manager and explicit plan-grant forms. */
public record StaffOption(long userId, String displayName, String email) {}
