package org.hydrogen.domain.crdc;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Domain value models, OCR CRDC demographic axes, suppression metadata, run snapshots,
 * and export records for the Biennial Federal Civil Rights Data Collection ({@code V091}).
 */
public final class CrdcModels {

    public static final String PERM_VIEW = "crdc.view";
    public static final String PERM_MANAGE = "crdc.manage";

    public static final int DEFAULT_SUPPRESSION_THRESHOLD = 10;
    public static final int MIN_SUPPRESSION_THRESHOLD = 1;
    public static final int MAX_SUPPRESSION_THRESHOLD = 100;
    public static final String SUPPRESSED_MASK = "*";

    public static final String STATUS_DRAFT = "draft";
    public static final String STATUS_PREVIEWED = "previewed";
    public static final String STATUS_FINALIZED = "finalized";

    /** SQL Server error number raised by {@code V091} trigger on mutation of a finalized CRDC run. */
    public static final int SQL_ERROR_FINALIZED_IMMUTABLE = 52092;

    private CrdcModels() {}

    // ---- Federal OCR CRDC Axes ----------------------------------------------------------------------------

    /**
     * The 7 official federal NCES / OCR CRDC mutually exclusive race/ethnicity reporting categories.
     */
    public enum FederalRaceEthnicity {
        HISPANIC_LATINO("HI", "Hispanic or Latino of any race"),
        AMERICAN_INDIAN_ALASKA_NATIVE("AM", "American Indian or Alaska Native"),
        ASIAN("AS", "Asian"),
        BLACK_AFRICAN_AMERICAN("BL", "Black or African American"),
        NATIVE_HAWAIIAN_PACIFIC_ISLANDER("HP", "Native Hawaiian or Other Pacific Islander"),
        WHITE("WH", "White"),
        TWO_OR_MORE_RACES("TR", "Two or More Races");

        private final String code;
        private final String label;

        FederalRaceEthnicity(String code, String label) {
            this.code = code;
            this.label = label;
        }

        public String code() {
            return code;
        }

        public String label() {
            return label;
        }

        public static Optional<FederalRaceEthnicity> fromCode(String raw) {
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            String norm = raw.trim().toUpperCase(Locale.ROOT);
            for (FederalRaceEthnicity value : values()) {
                if (value.code.equals(norm) || value.name().equals(norm)) {
                    return Optional.of(value);
                }
            }
            return Optional.empty();
        }
    }

    /**
     * Federal OCR CRDC sex categories ({@code M}, {@code F}, {@code X}).
     */
    public enum FederalSex {
        MALE("M", "Male"),
        FEMALE("F", "Female"),
        NON_BINARY("X", "Nonbinary / Unspecified");

        private final String code;
        private final String label;

        FederalSex(String code, String label) {
            this.code = code;
            this.label = label;
        }

        public String code() {
            return code;
        }

        public String label() {
            return label;
        }

        public static FederalSex parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return NON_BINARY;
            }
            String norm = raw.trim().toUpperCase(Locale.ROOT);
            return switch (norm) {
                case "M", "MALE", "BOY" -> MALE;
                case "F", "FEMALE", "GIRL" -> FEMALE;
                default -> NON_BINARY;
            };
        }
    }

    /**
     * The 5 biennial OCR CRDC reporting modules in deterministic export order.
     */
    public enum CrdcModule {
        ENROLLMENT(
                "enrollment",
                "Fall & Year Enrollment",
                "01_enrollment.csv",
                "Unduplicated fall snapshot and cumulative school-year student enrollment."),
        AP_IB_DUAL(
                "ap_ib_dual",
                "AP, IB & Dual Enrollment",
                "02_ap_ib_dual_enrollment.csv",
                "Students enrolled in Advanced Placement, International Baccalaureate, and Dual Enrollment courses."),
        CHRONIC_ABSENTEEISM(
                "chronic_absenteeism",
                "Chronic Absenteeism",
                "03_chronic_absenteeism.csv",
                "Students missing 15 or more school days and/or 10% or more of scheduled attendance days."),
        DISCIPLINE(
                "discipline",
                "Discipline Actions",
                "04_discipline.csv",
                "Single/multiple ISS, single/multiple OSS, expulsions, and law enforcement referrals."),
        SECLUSION_RESTRAINT(
                "seclusion_restraint",
                "Seclusion & Restraint",
                "05_seclusion_restraint.csv",
                "Emergency seclusion, emergency physical restraint, and prohibited mechanical/prone instances.");

        private final String code;
        private final String title;
        private final String csvFileName;
        private final String description;

        CrdcModule(String code, String title, String csvFileName, String description) {
            this.code = code;
            this.title = title;
            this.csvFileName = csvFileName;
            this.description = description;
        }

        public String code() {
            return code;
        }

        public String title() {
            return title;
        }

        public String csvFileName() {
            return csvFileName;
        }

        public String description() {
            return description;
        }

        public static Optional<CrdcModule> fromCode(String raw) {
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            String norm = raw.trim().toLowerCase(Locale.ROOT);
            for (CrdcModule module : values()) {
                if (module.code.equals(norm) || module.name().equalsIgnoreCase(norm)) {
                    return Optional.of(module);
                }
            }
            return Optional.empty();
        }
    }

    /** Small-cell suppression classification for an individual cross-tabulation cell. */
    public enum SuppressionStatus {
        VISIBLE,
        PRIMARY,
        SECONDARY;

        public boolean masked() {
            return this != VISIBLE;
        }
    }

    // ---- Access Control Scope -----------------------------------------------------------------------------

    public record CrdcAccessScope(
            boolean canView,
            boolean canManage,
            boolean districtWideView,
            Set<Long> viewableSchoolIds,
            boolean districtWideManage,
            Set<Long> manageableSchoolIds) {

        public CrdcAccessScope {
            viewableSchoolIds = viewableSchoolIds == null ? Set.of() : Set.copyOf(viewableSchoolIds);
            manageableSchoolIds = manageableSchoolIds == null ? Set.of() : Set.copyOf(manageableSchoolIds);
        }

        public static CrdcAccessScope none() {
            return new CrdcAccessScope(false, false, false, Set.of(), false, Set.of());
        }

        public boolean canViewScope(Long schoolId) {
            if (!canView) {
                return false;
            }
            if (schoolId == null) {
                return districtWideView;
            }
            return districtWideView || viewableSchoolIds.contains(schoolId);
        }

        public boolean canManageScope(Long schoolId) {
            if (!canManage) {
                return false;
            }
            if (schoolId == null) {
                return districtWideManage;
            }
            return districtWideManage || manageableSchoolIds.contains(schoolId);
        }

        public boolean canViewRawCounts(Long schoolId) {
            return canManageScope(schoolId);
        }
    }

    // ---- Demographic Stratum & Student Profile ------------------------------------------------------------

    /**
     * One row stratum in the exact {@code sex [M/F/X] x IDEA [Y/N] x EL [Y/N] x Section 504 [Y/N]}
     * 24-stratum demographic partition.
     */
    public record DemographicStratum(
            FederalSex sex,
            boolean idea,
            boolean el,
            boolean section504) {

        public static final List<DemographicStratum> ALL_STRATA = buildAllStrata();

        public DemographicStratum {
            Objects.requireNonNull(sex, "sex");
        }

        public String stratumCode() {
            return sex.code()
                    + "_IDEA" + (idea ? "1" : "0")
                    + "_EL" + (el ? "1" : "0")
                    + "_504" + (section504 ? "1" : "0");
        }

        public String label() {
            List<String> tags = new ArrayList<>(4);
            tags.add(sex.label());
            if (idea) {
                tags.add("IDEA");
            }
            if (el) {
                tags.add("EL");
            }
            if (section504) {
                tags.add("Section 504");
            }
            if (tags.size() == 1) {
                tags.add("General Ed");
            }
            return String.join(" / ", tags);
        }

        private static List<DemographicStratum> buildAllStrata() {
            List<DemographicStratum> list = new ArrayList<>(24);
            boolean[] flags = {false, true};
            for (FederalSex sex : FederalSex.values()) {
                for (boolean idea : flags) {
                    for (boolean el : flags) {
                        for (boolean s504 : flags) {
                            list.add(new DemographicStratum(sex, idea, el, s504));
                        }
                    }
                }
            }
            return List.copyOf(list);
        }
    }

    /** Resolved OCR CRDC demographic &amp; special-program profile for one student. */
    public record StudentDemographicProfile(
            long studentId,
            FederalRaceEthnicity raceEthnicity,
            FederalSex sex,
            boolean idea,
            boolean el,
            boolean section504,
            boolean raceExplicit) {

        public StudentDemographicProfile {
            Objects.requireNonNull(raceEthnicity, "raceEthnicity");
            Objects.requireNonNull(sex, "sex");
        }

        public DemographicStratum stratum() {
            return new DemographicStratum(sex, idea, el, section504);
        }
    }

    // ---- Cross-Tabulation Matrix & Suppression Models -----------------------------------------------------

    /**
     * One cell in a CRDC metric table, retaining both raw count (for authorized preview) and
     * suppression status/display.
     */
    public record CrdcCell(
            FederalRaceEthnicity raceEthnicity,
            int rawCount,
            SuppressionStatus suppressionStatus,
            String suppressedDisplay) {

        public CrdcCell {
            Objects.requireNonNull(raceEthnicity, "raceEthnicity");
            Objects.requireNonNull(suppressionStatus, "suppressionStatus");
            suppressedDisplay = suppressedDisplay == null
                    ? (suppressionStatus.masked() ? SUPPRESSED_MASK : Integer.toString(rawCount))
                    : suppressedDisplay;
        }

        public boolean suppressed() {
            return suppressionStatus.masked();
        }

        public String displayValue(boolean includeRaw) {
            if (includeRaw && rawCount >= 0) {
                return Integer.toString(rawCount);
            }
            return suppressedDisplay;
        }
    }

    /** One stratum row across all 7 federal race/ethnicity columns plus row total. */
    public record CrdcMatrixRow(
            DemographicStratum stratum,
            List<CrdcCell> cells,
            int rawRowTotal,
            boolean rowTotalSuppressed,
            String suppressedRowTotalDisplay) {

        public CrdcMatrixRow {
            Objects.requireNonNull(stratum, "stratum");
            cells = cells == null ? List.of() : List.copyOf(cells);
            suppressedRowTotalDisplay = suppressedRowTotalDisplay == null
                    ? (rowTotalSuppressed ? SUPPRESSED_MASK : Integer.toString(rawRowTotal))
                    : suppressedRowTotalDisplay;
        }

        public CrdcCell cellFor(FederalRaceEthnicity race) {
            Objects.requireNonNull(race, "race");
            for (CrdcCell cell : cells) {
                if (cell.raceEthnicity() == race) {
                    return cell;
                }
            }
            throw new IllegalArgumentException("Missing race column " + race);
        }

        public int rawCountFor(FederalRaceEthnicity race) {
            return cellFor(race).rawCount();
        }

        public boolean hasAnySuppression() {
            if (rowTotalSuppressed) {
                return true;
            }
            for (CrdcCell cell : cells) {
                if (cell.suppressed()) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Column total for one federal race/ethnicity category across all 24 strata rows. */
    public record CrdcColumnTotal(
            FederalRaceEthnicity raceEthnicity,
            int rawTotal,
            boolean suppressed,
            String suppressedDisplay) {

        public CrdcColumnTotal {
            Objects.requireNonNull(raceEthnicity, "raceEthnicity");
            suppressedDisplay = suppressedDisplay == null
                    ? (suppressed ? SUPPRESSED_MASK : Integer.toString(rawTotal))
                    : suppressedDisplay;
        }
    }

    /** Complete 24x7 cross-tabulation table for one metric within a CRDC module. */
    public record CrdcMetricTable(
            CrdcModule module,
            String metricCode,
            String metricLabel,
            List<CrdcMatrixRow> rows,
            List<CrdcColumnTotal> columnTotals,
            int rawGrandTotal,
            boolean grandTotalSuppressed,
            String suppressedGrandTotalDisplay,
            int primarySuppressedCells,
            int secondarySuppressedCells,
            int totalSuppressedCells) {

        public CrdcMetricTable {
            Objects.requireNonNull(module, "module");
            Objects.requireNonNull(metricCode, "metricCode");
            Objects.requireNonNull(metricLabel, "metricLabel");
            rows = rows == null ? List.of() : List.copyOf(rows);
            columnTotals = columnTotals == null ? List.of() : List.copyOf(columnTotals);
            suppressedGrandTotalDisplay = suppressedGrandTotalDisplay == null
                    ? (grandTotalSuppressed ? SUPPRESSED_MASK : Integer.toString(rawGrandTotal))
                    : suppressedGrandTotalDisplay;
        }

        public List<CrdcMatrixRow> nonZeroRows() {
            List<CrdcMatrixRow> out = new ArrayList<>();
            for (CrdcMatrixRow row : rows) {
                if (row.rawRowTotal() != 0 || row.rowTotalSuppressed()) {
                    out.add(row);
                }
            }
            return List.copyOf(out);
        }

        public CrdcCell cell(DemographicStratum stratum, FederalRaceEthnicity race) {
            Objects.requireNonNull(stratum, "stratum");
            for (CrdcMatrixRow row : rows) {
                if (row.stratum().equals(stratum)) {
                    return row.cellFor(race);
                }
            }
            throw new IllegalArgumentException("Unknown demographic stratum: " + stratum);
        }

        public int rawCount(DemographicStratum stratum, FederalRaceEthnicity race) {
            return cell(stratum, race).rawCount();
        }

        public CrdcColumnTotal columnTotal(FederalRaceEthnicity race) {
            Objects.requireNonNull(race, "race");
            for (CrdcColumnTotal col : columnTotals) {
                if (col.raceEthnicity() == race) {
                    return col;
                }
            }
            throw new IllegalArgumentException("Unknown race column: " + race);
        }
    }

    /** All metric cross-tabulation tables belonging to one CRDC reporting module. */
    public record CrdcModuleTable(
            CrdcModule module,
            List<CrdcMetricTable> metrics,
            int primarySuppressedCells,
            int secondarySuppressedCells,
            int totalSuppressedCells) {

        public CrdcModuleTable {
            Objects.requireNonNull(module, "module");
            metrics = metrics == null ? List.of() : List.copyOf(metrics);
        }

        public Optional<CrdcMetricTable> metric(String metricCode) {
            if (metricCode == null) {
                return Optional.empty();
            }
            for (CrdcMetricTable table : metrics) {
                if (table.metricCode().equals(metricCode)) {
                    return Optional.of(table);
                }
            }
            return Optional.empty();
        }
    }

    /** Complete 5-module biennial CRDC cross-tabulation snapshot payload stored as JSON. */
    public record CrdcCrossTabPack(
            long schoolYearId,
            String schoolYearName,
            String crdcCycleCode,
            Long schoolId,
            String schoolName,
            int suppressionThreshold,
            int totalStudentsAudited,
            int unmappedRaceStudentCount,
            List<CrdcModuleTable> modules,
            int primarySuppressedCells,
            int secondarySuppressedCells,
            int totalSuppressedCells) {

        public CrdcCrossTabPack {
            Objects.requireNonNull(schoolYearName, "schoolYearName");
            Objects.requireNonNull(crdcCycleCode, "crdcCycleCode");
            modules = modules == null ? List.of() : List.copyOf(modules);
        }

        public Optional<CrdcModuleTable> module(CrdcModule target) {
            if (target == null) {
                return Optional.empty();
            }
            for (CrdcModuleTable m : modules) {
                if (m.module() == target) {
                    return Optional.of(m);
                }
            }
            return Optional.empty();
        }
    }

    /** Low-level result of applying primary + complementary secondary suppression to a 2D count matrix. */
    public record MatrixSuppressionResult(
            SuppressionStatus[][] statuses,
            boolean[] suppressedRowTotals,
            boolean[] suppressedColTotals,
            boolean suppressedGrandTotal,
            int primarySuppressedCells,
            int secondarySuppressedCells,
            int totalSuppressedCells) {

        public MatrixSuppressionResult {
            statuses = copyMatrix(statuses);
            suppressedRowTotals = suppressedRowTotals == null ? new boolean[0] : suppressedRowTotals.clone();
            suppressedColTotals = suppressedColTotals == null ? new boolean[0] : suppressedColTotals.clone();
        }

        public SuppressionStatus statusAt(int row, int col) {
            return statuses[row][col];
        }

        public boolean rowTotalSuppressed(int row) {
            return suppressedRowTotals[row];
        }

        public boolean colTotalSuppressed(int col) {
            return suppressedColTotals[col];
        }

        private static SuppressionStatus[][] copyMatrix(SuppressionStatus[][] src) {
            if (src == null) {
                return new SuppressionStatus[0][0];
            }
            SuppressionStatus[][] copy = new SuppressionStatus[src.length][];
            for (int i = 0; i < src.length; i++) {
                copy[i] = src[i] == null ? new SuppressionStatus[0] : Arrays.copyOf(src[i], src[i].length);
            }
            return copy;
        }
    }

    // ---- Submission Run & Export Models -------------------------------------------------------------------

    public record CreateCrdcRunRequest(
            long schoolYearId,
            String crdcCycleCode,
            Long schoolId,
            Integer suppressionThreshold) {}

    public record CrdcRunSummary(
            long id,
            long schoolYearId,
            String schoolYearName,
            String crdcCycleCode,
            Long schoolId,
            String schoolName,
            int suppressionThreshold,
            String status,
            String packSha256Hex,
            int fileCount,
            int suppressedCellCount,
            long generatedByUserId,
            String generatedByName,
            Instant generatedAt,
            Long finalizedByUserId,
            String finalizedByName,
            Instant finalizedAt) {

        public boolean isFinalized() {
            return STATUS_FINALIZED.equalsIgnoreCase(status);
        }

        public String scopeLabel() {
            return schoolId == null
                    ? "District-Wide"
                    : (schoolName != null && !schoolName.isBlank() ? schoolName : "School #" + schoolId);
        }
    }

    public record CrdcRunDetail(
            CrdcRunSummary run,
            CrdcCrossTabPack pack,
            boolean rawCountsVisible) {

        public CrdcRunDetail {
            Objects.requireNonNull(run, "run");
            Objects.requireNonNull(pack, "pack");
        }
    }

    public record CrdcCsvFile(
            String fileName,
            String moduleCode,
            byte[] content,
            String sha256Hex,
            int rowCount) {

        public CrdcCsvFile {
            Objects.requireNonNull(fileName, "fileName");
            Objects.requireNonNull(moduleCode, "moduleCode");
            content = content == null ? new byte[0] : content.clone();
            Objects.requireNonNull(sha256Hex, "sha256Hex");
        }

        @Override
        public byte[] content() {
            return content.clone();
        }
    }

    public record CrdcExportPack(
            long runId,
            String zipFileName,
            byte[] zipBytes,
            String packSha256Hex,
            int fileCount,
            int suppressedCellCount,
            List<CrdcCsvFile> csvFiles,
            byte[] manifestBytes) {

        public CrdcExportPack {
            Objects.requireNonNull(zipFileName, "zipFileName");
            zipBytes = zipBytes == null ? new byte[0] : zipBytes.clone();
            Objects.requireNonNull(packSha256Hex, "packSha256Hex");
            csvFiles = csvFiles == null ? List.of() : List.copyOf(csvFiles);
            manifestBytes = manifestBytes == null ? new byte[0] : manifestBytes.clone();
        }

        @Override
        public byte[] zipBytes() {
            return zipBytes.clone();
        }

        @Override
        public byte[] manifestBytes() {
            return manifestBytes.clone();
        }
    }

    public record SchoolOption(long id, String name) {}

    public record SchoolYearOption(
            long id,
            String name,
            LocalDate startsOn,
            LocalDate endsOn,
            boolean current) {}

    // ---- Domain Exceptions --------------------------------------------------------------------------------

    public static final class CrdcAccessDeniedException extends SecurityException {
        public CrdcAccessDeniedException(String message) {
            super(message);
        }
    }

    public static final class CrdcValidationException extends IllegalArgumentException {
        public CrdcValidationException(String message) {
            super(message);
        }
    }

    public static final class CrdcImmutableRunException extends IllegalStateException {
        public CrdcImmutableRunException(String message) {
            super(message);
        }

        public CrdcImmutableRunException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    // ---- UTC Timestamp Helpers ----------------------------------------------------------------------------

    public static Instant toUtcInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    public static Timestamp toUtcTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }
}
