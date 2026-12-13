package org.hydrogen.cepi.mi.msds;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Immutable Michigan CEPI MSDS (General Collection / SRM / EOY) submission payload. */
public record MsdsSubmission(
        MsdsCollectionType collectionType,
        String collectionPeriod,
        String schoolYear,
        String submittingEntityCode,
        String submittingEntityTypeCode,
        LocalDate submissionDate,
        List<MsdsStudentRecord> students) {

    public MsdsSubmission {
        collectionType = collectionType == null ? MsdsCollectionType.GENERAL_COLLECTION : collectionType;
        collectionPeriod = collectionPeriod == null ? null : collectionPeriod.strip();
        schoolYear = schoolYear == null ? null : schoolYear.strip();
        submittingEntityCode = submittingEntityCode == null ? null : submittingEntityCode.strip();
        submittingEntityTypeCode = submittingEntityTypeCode == null || submittingEntityTypeCode.isBlank()
                ? "D"
                : submittingEntityTypeCode.strip();
        students = students == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(students));
    }
}
