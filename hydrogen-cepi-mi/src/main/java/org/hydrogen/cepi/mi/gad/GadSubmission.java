package org.hydrogen.cepi.mi.gad;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Immutable Michigan CEPI Graduation and Dropout (GAD) cohort submission payload.
 */
public record GadSubmission(
        String districtCode,
        String schoolYear,
        List<GadCohortRecord> records) {

    public GadSubmission {
        districtCode = districtCode == null ? null : districtCode.strip();
        schoolYear = schoolYear == null ? null : schoolYear.strip();
        records = records == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(records));
    }
}
