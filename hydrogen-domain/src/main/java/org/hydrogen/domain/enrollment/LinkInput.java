package org.hydrogen.domain.enrollment;

/**
 * What staff set on a guardian's link to a student. {@code educationalRights} stays null when not known;
 * {@code emergencyPriority} is 1 to 20 or null when the guardian is not an emergency contact.
 */
public record LinkInput(String relationship, Boolean educationalRights, boolean livesWith, Integer emergencyPriority) {}
