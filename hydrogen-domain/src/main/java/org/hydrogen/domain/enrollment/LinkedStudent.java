package org.hydrogen.domain.enrollment;

/** A student a guardian is linked to, for the note "Also linked to ..." on the guardian form. */
public record LinkedStudent(long studentId, String firstName, String lastName) {}
