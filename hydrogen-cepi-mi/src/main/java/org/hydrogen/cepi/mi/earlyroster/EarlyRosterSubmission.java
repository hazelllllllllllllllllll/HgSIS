package org.hydrogen.cepi.mi.earlyroster;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Immutable Michigan CEPI Early Roster submission payload.
 */
public record EarlyRosterSubmission(
        String districtCode,
        String schoolYear,
        List<EarlyRosterStudentRecord> students) {

    public EarlyRosterSubmission {
        districtCode = districtCode == null ? null : districtCode.strip();
        schoolYear = schoolYear == null ? null : schoolYear.strip();
        students = students == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(students));
    }
}
