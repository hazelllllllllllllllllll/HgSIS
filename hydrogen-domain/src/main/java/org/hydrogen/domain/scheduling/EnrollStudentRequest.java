package org.hydrogen.domain.scheduling;

import java.time.LocalDate;

public record EnrollStudentRequest(
        long studentId,
        long sectionId,
        LocalDate startDate,
        LocalDate endDate,
        String seatNumber) {}
