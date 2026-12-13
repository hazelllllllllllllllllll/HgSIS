package org.hydrogen.domain.scheduling;

import java.math.BigDecimal;

public record Course(
        long id,
        long districtId,
        Long schoolId,
        String courseCode,
        String title,
        String department,
        String scedCode,
        BigDecimal credits,
        String gpaWeightTier,
        String mmcRequirementArea,
        boolean highSchoolCredit,
        boolean active,
        String edlinkId) {}
