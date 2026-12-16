package org.hydrogen.cepi.mi.msds;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Immutable Michigan CEPI MSDS (Fall/Spring/EOY General, SRM, Early Childhood) submission payload. */
public record MsdsSubmission(
        MsdsCollectionType collectionType,
        String collectionPeriod,
        String schoolYear,
        String submittingEntityCode,
        String submittingEntityTypeCode,
        LocalDate submissionDate,
        List<MsdsStudentRecord> students) {

    public MsdsSubmission {
        collectionType = collectionType == null ? MsdsCollectionType.FALL_GENERAL : collectionType;
        collectionPeriod = collectionPeriod == null ? null : collectionPeriod.strip();
        schoolYear = schoolYear == null ? null : schoolYear.strip();
        submittingEntityCode = submittingEntityCode == null ? null : submittingEntityCode.strip();
        submittingEntityTypeCode = submittingEntityTypeCode == null || submittingEntityTypeCode.isBlank()
                ? "D"
                : submittingEntityTypeCode.strip();
        students = students == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(students));
    }

    /**
     * Resolves backwards-compatible {@link MsdsCollectionType#GENERAL_COLLECTION} using {@code collectionPeriod}
     * so Spring and EOY submissions emit their official 2025-2026 CEPI collection group elements.
     */
    public MsdsCollectionType effectiveCollectionType() {
        if (collectionType == MsdsCollectionType.GENERAL_COLLECTION && collectionPeriod != null) {
            return switch (collectionPeriod.toLowerCase(Locale.ROOT)) {
                case "spring", "spring_general" -> MsdsCollectionType.SPRING_GENERAL;
                case "eoy", "eoy_general", "end_of_year" -> MsdsCollectionType.EOY_GENERAL;
                case "srm" -> MsdsCollectionType.SRM;
                case "earlychildhood", "early_childhood" -> MsdsCollectionType.EARLY_CHILDHOOD;
                default -> MsdsCollectionType.FALL_GENERAL;
            };
        }
        return switch (collectionType) {
            case GENERAL_COLLECTION -> MsdsCollectionType.FALL_GENERAL;
            case STUDENT_RECORD_MAINTENANCE -> MsdsCollectionType.SRM;
            case END_OF_YEAR -> MsdsCollectionType.EOY_GENERAL;
            default -> collectionType;
        };
    }
}
