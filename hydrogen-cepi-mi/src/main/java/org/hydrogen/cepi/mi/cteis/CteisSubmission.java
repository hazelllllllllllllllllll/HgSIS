package org.hydrogen.cepi.mi.cteis;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Immutable MDE OCTE CTEIS submission payload. */
public record CteisSubmission(
        String schoolYear,
        String submittingEntityCode,
        LocalDate submissionDate,
        List<CteisRecord> records) {

    public CteisSubmission {
        schoolYear = schoolYear == null ? null : schoolYear.strip();
        submittingEntityCode = submittingEntityCode == null ? null : submittingEntityCode.strip();
        records = records == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(records));
    }
}
