package org.hydrogen.documents;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Immutable print and export model for the Michigan Form DS-4061 Unaudited Pupil Membership Packet
 * including Worksheet A (General Education &amp; Shared-Time FTE by Grade and Residency) and
 * Worksheet B (Special Education Section 52 &amp; Section 53a FTE).
 *
 * <p><b>Privacy invariant:</b> Contains strictly aggregate pupil-accounting membership figures
 * (building codes, grade levels, residency categories, aggregate headcounts, and 4-decimal FTE totals).
 * Zero student PII, zero household income, and zero Tier-3 clinical, health, counseling, or
 * housing-stability narratives are ever modeled or rendered.
 */
public record Form4061WorksheetPacketDocument(
        DistrictHeader district,
        String schoolYearLabel,
        String cycleLabel,
        LocalDate countDate,
        LocalDate generatedOn,
        String packetStatus,
        String certifiedByName,
        Instant certifiedAt,
        String packetSha256,
        Ds4061Summary ds4061,
        List<WorksheetARow> worksheetARows,
        List<WorksheetBRow> worksheetBRows) {

    public Form4061WorksheetPacketDocument {
        Objects.requireNonNull(district, "district");
        Objects.requireNonNull(countDate, "countDate");
        Objects.requireNonNull(generatedOn, "generatedOn");
        Objects.requireNonNull(ds4061, "ds4061");
        schoolYearLabel = clean(schoolYearLabel);
        cycleLabel = clean(cycleLabel);
        packetStatus = clean(packetStatus);
        certifiedByName = clean(certifiedByName);
        packetSha256 = clean(packetSha256);
        worksheetARows = worksheetARows == null ? List.of() : List.copyOf(worksheetARows);
        worksheetBRows = worksheetBRows == null ? List.of() : List.copyOf(worksheetBRows);
    }

    /** District-wide Form DS-4061 totals and per-building membership breakdown. */
    public record Ds4061Summary(
            int totalHeadcount,
            BigDecimal genEdFte,
            BigDecimal spedSec52Fte,
            BigDecimal spedSec53aFte,
            BigDecimal sharedTimeFte,
            BigDecimal totalFte,
            List<BuildingSummaryRow> buildings) {

        public Ds4061Summary {
            totalHeadcount = Math.max(0, totalHeadcount);
            genEdFte = normalizeFte(genEdFte);
            spedSec52Fte = normalizeFte(spedSec52Fte);
            spedSec53aFte = normalizeFte(spedSec53aFte);
            sharedTimeFte = normalizeFte(sharedTimeFte);
            totalFte = normalizeFte(totalFte);
            buildings = buildings == null ? List.of() : List.copyOf(buildings);
        }
    }

    /** Per-building DS-4061 rollup row. */
    public record BuildingSummaryRow(
            String buildingCode,
            String schoolName,
            int headcount,
            BigDecimal genEdFte,
            BigDecimal spedSec52Fte,
            BigDecimal spedSec53aFte,
            BigDecimal sharedTimeFte,
            BigDecimal totalFte) {

        public BuildingSummaryRow {
            buildingCode = clean(buildingCode);
            schoolName = clean(schoolName);
            headcount = Math.max(0, headcount);
            genEdFte = normalizeFte(genEdFte);
            spedSec52Fte = normalizeFte(spedSec52Fte);
            spedSec53aFte = normalizeFte(spedSec53aFte);
            sharedTimeFte = normalizeFte(sharedTimeFte);
            totalFte = normalizeFte(totalFte);
        }
    }

    /** Worksheet A row: General Education &amp; Nonpublic Shared-Time FTE by building, grade, and residency. */
    public record WorksheetARow(
            String buildingCode,
            String schoolName,
            String gradeLevel,
            String residencyCode,
            String residencyLabel,
            int headcount,
            BigDecimal genEdFte,
            BigDecimal sharedTimeFte,
            BigDecimal totalFte) {

        public WorksheetARow {
            buildingCode = clean(buildingCode);
            schoolName = clean(schoolName);
            gradeLevel = clean(gradeLevel);
            residencyCode = clean(residencyCode);
            residencyLabel = clean(residencyLabel);
            headcount = Math.max(0, headcount);
            genEdFte = normalizeFte(genEdFte);
            sharedTimeFte = normalizeFte(sharedTimeFte);
            totalFte = normalizeFte(totalFte);
        }
    }

    /** Worksheet B row: Special Education Section 52 &amp; Section 53a FTE by building, grade, and program. */
    public record WorksheetBRow(
            String buildingCode,
            String schoolName,
            String gradeLevel,
            String disabilityCode,
            String programCode,
            int sec52Headcount,
            BigDecimal sec52Fte,
            int sec53aHeadcount,
            BigDecimal sec53aFte,
            BigDecimal totalSpedFte) {

        public WorksheetBRow {
            buildingCode = clean(buildingCode);
            schoolName = clean(schoolName);
            gradeLevel = clean(gradeLevel);
            disabilityCode = clean(disabilityCode);
            programCode = clean(programCode);
            sec52Headcount = Math.max(0, sec52Headcount);
            sec52Fte = normalizeFte(sec52Fte);
            sec53aHeadcount = Math.max(0, sec53aHeadcount);
            sec53aFte = normalizeFte(sec53aFte);
            totalSpedFte = normalizeFte(totalSpedFte);
        }
    }

    private static BigDecimal normalizeFte(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(4, RoundingMode.HALF_UP);
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }
}
