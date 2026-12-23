package org.hydrogen.domain.cepi;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * Immutable domain view models for Michigan CEPI completeness ({@code V083}):
 * Graduation &amp; Dropout (GAD) cohorts, Request-for-UIC XML batches, and Form DS-4061 / Worksheet A &amp; B.
 */
public final class CepiCompletenessModels {

    public static final String SCHEMA_VERSION_2026_2027 = "2026-2027";

    public static final String GAD_OUTCOME_ON_TRACK = "on_track";
    public static final String GAD_OUTCOME_GRADUATED = "graduated";
    public static final String GAD_OUTCOME_GED_OR_OTHER = "ged_or_other";
    public static final String GAD_OUTCOME_DROPOUT = "dropout";
    public static final String GAD_OUTCOME_TRANSFER_VERIFIED = "transfer_verified";
    public static final String GAD_OUTCOME_EXEMPT = "exempt";

    public static final Set<String> VALID_GAD_OUTCOMES = Set.of(
            GAD_OUTCOME_ON_TRACK,
            GAD_OUTCOME_GRADUATED,
            GAD_OUTCOME_GED_OR_OTHER,
            GAD_OUTCOME_DROPOUT,
            GAD_OUTCOME_TRANSFER_VERIFIED,
            GAD_OUTCOME_EXEMPT);

    public static final Set<String> VALID_WORKSHEET_FORMS = Set.of(
            "ds4061", "worksheet_a", "worksheet_b");

    private CepiCompletenessModels() {}

    /** Single student row in the Michigan CEPI Graduation &amp; Dropout (GAD) cohort ledger. */
    public record GadCohortRowView(
            long id,
            long schoolYearId,
            long studentId,
            String studentName,
            String localId,
            String uic,
            String buildingCode,
            String schoolName,
            String gradeLevel,
            int cohortYear,
            LocalDate firstNinthGradeDate,
            String cepiExitStatusCode,
            String cohortOutcome,
            String transferEvidenceRef,
            boolean verified,
            String verifiedByName,
            Instant verifiedAt,
            String notes,
            Instant updatedAt) {}

    /** Audit ledger entry for an exported/imported CEPI {@code <RequestForUICGroup>} XML batch. */
    public record UicRequestBatchView(
            long id,
            long schoolYearId,
            String batchKey,
            String districtEemCode,
            String status,
            int requestCount,
            int matchedCount,
            int conflictCount,
            int errorCount,
            String requestXmlSha256,
            String responseXmlSha256,
            String exportedByName,
            Instant exportedAt,
            String importedByName,
            Instant importedAt,
            String notes) {}

    /** Summary returned after parsing and applying a CEPI Request-for-UIC XML response payload. */
    public record UicBatchImportSummary(
            long batchId,
            String batchKey,
            String status,
            int matchedCount,
            int conflictCount,
            int errorCount,
            String responseXmlSha256,
            List<String> messages) {

        public UicBatchImportSummary {
            messages = messages == null ? List.of() : List.copyOf(messages);
        }
    }

    /** Persisted Michigan Pupil Accounting Form DS-4061, Worksheet A, or Worksheet B rollup. */
    public record CountDayWorksheetView(
            long id,
            long auditId,
            Long schoolId,
            String schoolName,
            String formCode,
            int headcount,
            BigDecimal genEdFte,
            BigDecimal spedSec52Fte,
            BigDecimal spedSec53aFte,
            BigDecimal sharedTimeFte,
            BigDecimal totalFte,
            String breakdownJson,
            String packetSha256,
            String status,
            String preparedByName,
            Instant preparedAt,
            String certifiedByName,
            Instant certifiedAt) {}
}
