package org.hydrogen.domain.scheduling;

import java.time.LocalDate;

public record SectionTeacher(
        long id,
        long sectionId,
        long userId,
        String displayName,
        String teacherRole,
        LocalDate startsOn,
        LocalDate endsOn,
        boolean active,
        String edlinkId) {}
