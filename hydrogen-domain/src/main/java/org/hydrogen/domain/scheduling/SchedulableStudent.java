package org.hydrogen.domain.scheduling;

/** A student the viewer may place into sections, as listed by the scoped student search. */
public record SchedulableStudent(long id, String sisId, String displayName, String gradeLevel) {}
