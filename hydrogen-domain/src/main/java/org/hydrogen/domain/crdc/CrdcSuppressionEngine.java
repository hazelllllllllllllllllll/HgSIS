package org.hydrogen.domain.crdc;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.hydrogen.domain.crdc.CrdcModels.CrdcCell;
import org.hydrogen.domain.crdc.CrdcModels.CrdcColumnTotal;
import org.hydrogen.domain.crdc.CrdcModels.CrdcCrossTabPack;
import org.hydrogen.domain.crdc.CrdcModels.CrdcMatrixRow;
import org.hydrogen.domain.crdc.CrdcModels.CrdcMetricTable;
import org.hydrogen.domain.crdc.CrdcModels.CrdcModuleTable;
import org.hydrogen.domain.crdc.CrdcModels.CrdcValidationException;
import org.hydrogen.domain.crdc.CrdcModels.FederalRaceEthnicity;
import org.hydrogen.domain.crdc.CrdcModels.MatrixSuppressionResult;
import org.hydrogen.domain.crdc.CrdcModels.SuppressionStatus;

/**
 * Deterministic FERPA / OCR small-cell disclosure-avoidance suppression engine.
 *
 * <p>Implements two-stage cell suppression on every 2D {@code stratum x race/ethnicity} metric matrix:
 * <ol>
 *   <li><strong>Primary suppression:</strong> masks every non-zero cell strictly below {@code threshold}
 *       ({@code 0 < count < threshold}, default {@code 10}). Exact zero counts ({@code 0}) are never masked.</li>
 *   <li><strong>Complementary secondary suppression (fixed-point):</strong> whenever a row or column contains
 *       exactly ONE suppressed cell (whose exact value could otherwise be recovered by subtracting remaining
 *       visible cells from the row or column total), deterministically suppresses the smallest remaining
 *       non-zero unsuppressed cell in that row or column (preferring a cell that simultaneously protects a
 *       complementary vulnerable column/row, then smallest raw count, then lowest index). Repeats until no
 *       row or column remains with a single exposed suppressed cell.</li>
 *   <li><strong>Marginal total protection:</strong> masks any non-zero row/column total strictly below
 *       {@code threshold} or belonging to a row/column that still has exactly one suppressed cell (for example,
 *       when that row/column had only a single non-zero cell in total), and masks the grand total whenever
 *       {@code 0 < grandTotal < threshold} or exactly one row total or column total is masked.</li>
 * </ol>
 */
public class CrdcSuppressionEngine {

    /**
     * Applies primary and complementary secondary suppression across all 5 modules of a CRDC pack,
     * preserving both raw counts and suppressed display values on every cell and total.
     */
    public CrdcCrossTabPack suppressPack(CrdcCrossTabPack rawPack, int threshold) {
        Objects.requireNonNull(rawPack, "rawPack");
        validateThreshold(threshold);

        List<CrdcModuleTable> suppressedModules = new ArrayList<>(rawPack.modules().size());
        int packPrimary = 0;
        int packSecondary = 0;

        for (CrdcModuleTable rawModule : rawPack.modules()) {
            List<CrdcMetricTable> suppressedMetrics = new ArrayList<>(rawModule.metrics().size());
            int modPrimary = 0;
            int modSecondary = 0;

            for (CrdcMetricTable rawMetric : rawModule.metrics()) {
                CrdcMetricTable suppressedMetric = suppressMetricTable(rawMetric, threshold);
                suppressedMetrics.add(suppressedMetric);
                modPrimary += suppressedMetric.primarySuppressedCells();
                modSecondary += suppressedMetric.secondarySuppressedCells();
            }

            suppressedModules.add(new CrdcModuleTable(
                    rawModule.module(),
                    suppressedMetrics,
                    modPrimary,
                    modSecondary,
                    modPrimary + modSecondary));
            packPrimary += modPrimary;
            packSecondary += modSecondary;
        }

        return new CrdcCrossTabPack(
                rawPack.schoolYearId(),
                rawPack.schoolYearName(),
                rawPack.crdcCycleCode(),
                rawPack.schoolId(),
                rawPack.schoolName(),
                threshold,
                rawPack.totalStudentsAudited(),
                rawPack.unmappedRaceStudentCount(),
                suppressedModules,
                packPrimary,
                packSecondary,
                packPrimary + packSecondary);
    }

    /**
     * Applies primary and complementary secondary suppression to one metric cross-tabulation table.
     */
    public CrdcMetricTable suppressMetricTable(CrdcMetricTable rawTable, int threshold) {
        Objects.requireNonNull(rawTable, "rawTable");
        validateThreshold(threshold);

        List<CrdcMatrixRow> rawRows = rawTable.rows();
        int rowCount = rawRows.size();
        int colCount = FederalRaceEthnicity.values().length;
        int[][] matrix = new int[rowCount][colCount];
        for (int r = 0; r < rowCount; r++) {
            CrdcMatrixRow row = rawRows.get(r);
            for (int c = 0; c < colCount; c++) {
                FederalRaceEthnicity race = FederalRaceEthnicity.values()[c];
                matrix[r][c] = Math.max(0, row.rawCountFor(race));
            }
        }

        MatrixSuppressionResult result = suppressMatrix(matrix, threshold);

        List<CrdcMatrixRow> outRows = new ArrayList<>(rowCount);
        int[] colTotals = new int[colCount];
        int grandTotal = 0;

        for (int r = 0; r < rowCount; r++) {
            CrdcMatrixRow srcRow = rawRows.get(r);
            List<CrdcCell> cells = new ArrayList<>(colCount);
            int rowTotal = 0;
            for (int c = 0; c < colCount; c++) {
                FederalRaceEthnicity race = FederalRaceEthnicity.values()[c];
                int rawVal = matrix[r][c];
                rowTotal += rawVal;
                colTotals[c] += rawVal;
                SuppressionStatus status = result.statusAt(r, c);
                String display = status.masked() ? CrdcModels.SUPPRESSED_MASK : Integer.toString(rawVal);
                cells.add(new CrdcCell(race, rawVal, status, display));
            }
            grandTotal += rowTotal;
            boolean rowSuppressed = result.rowTotalSuppressed(r);
            String rowDisplay = rowSuppressed ? CrdcModels.SUPPRESSED_MASK : Integer.toString(rowTotal);
            outRows.add(new CrdcMatrixRow(srcRow.stratum(), cells, rowTotal, rowSuppressed, rowDisplay));
        }

        List<CrdcColumnTotal> outCols = new ArrayList<>(colCount);
        for (int c = 0; c < colCount; c++) {
            FederalRaceEthnicity race = FederalRaceEthnicity.values()[c];
            boolean colSuppressed = result.colTotalSuppressed(c);
            String colDisplay = colSuppressed ? CrdcModels.SUPPRESSED_MASK : Integer.toString(colTotals[c]);
            outCols.add(new CrdcColumnTotal(race, colTotals[c], colSuppressed, colDisplay));
        }

        boolean grandSuppressed = result.suppressedGrandTotal();
        String grandDisplay = grandSuppressed ? CrdcModels.SUPPRESSED_MASK : Integer.toString(grandTotal);

        return new CrdcMetricTable(
                rawTable.module(),
                rawTable.metricCode(),
                rawTable.metricLabel(),
                outRows,
                outCols,
                grandTotal,
                grandSuppressed,
                grandDisplay,
                result.primarySuppressedCells(),
                result.secondarySuppressedCells(),
                result.totalSuppressedCells());
    }

    /**
     * Pure deterministic 2D matrix suppression algorithm operating directly on non-negative integer counts.
     */
    public MatrixSuppressionResult suppressMatrix(int[][] rawCounts, int threshold) {
        Objects.requireNonNull(rawCounts, "rawCounts");
        validateThreshold(threshold);

        int rows = rawCounts.length;
        int cols = rows == 0 ? 0 : rawCounts[0].length;
        for (int r = 0; r < rows; r++) {
            if (rawCounts[r] == null || rawCounts[r].length != cols) {
                throw new CrdcValidationException("CRDC suppression matrix must be rectangular.");
            }
            for (int c = 0; c < cols; c++) {
                if (rawCounts[r][c] < 0) {
                    throw new CrdcValidationException("CRDC cell counts cannot be negative.");
                }
            }
        }

        SuppressionStatus[][] statuses = new SuppressionStatus[rows][cols];
        int primaryCount = 0;
        int secondaryCount = 0;

        // Stage 1: Primary suppression (0 < count < threshold).
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                int v = rawCounts[r][c];
                if (v > 0 && v < threshold) {
                    statuses[r][c] = SuppressionStatus.PRIMARY;
                    primaryCount++;
                } else {
                    statuses[r][c] = SuppressionStatus.VISIBLE;
                }
            }
        }

        // Stage 2: Iterative complementary secondary suppression until fixed point.
        boolean changed = true;
        while (changed) {
            changed = false;

            // Row protection pass.
            for (int r = 0; r < rows; r++) {
                if (countSuppressedInRow(statuses, r) == 1) {
                    int targetCol = pickBestSecondaryColumn(rawCounts, statuses, r, cols);
                    if (targetCol >= 0) {
                        statuses[r][targetCol] = SuppressionStatus.SECONDARY;
                        secondaryCount++;
                        changed = true;
                    }
                }
            }

            // Column protection pass.
            for (int c = 0; c < cols; c++) {
                if (countSuppressedInCol(statuses, c) == 1) {
                    int targetRow = pickBestSecondaryRow(rawCounts, statuses, c, rows);
                    if (targetRow >= 0) {
                        statuses[targetRow][c] = SuppressionStatus.SECONDARY;
                        secondaryCount++;
                        changed = true;
                    }
                }
            }
        }

        // Stage 3: Marginal total safety checks.
        boolean[] suppressedRowTotals = new boolean[rows];
        boolean[] suppressedColTotals = new boolean[cols];
        int[] rowTotals = new int[rows];
        int[] colTotals = new int[cols];
        int grandTotal = 0;

        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                rowTotals[r] += rawCounts[r][c];
                colTotals[c] += rawCounts[r][c];
                grandTotal += rawCounts[r][c];
            }
        }

        int suppressedRowTotalCount = 0;
        for (int r = 0; r < rows; r++) {
            int supInRow = countSuppressedInRow(statuses, r);
            boolean suppressTotal = (rowTotals[r] > 0 && rowTotals[r] < threshold) || supInRow == 1;
            suppressedRowTotals[r] = suppressTotal;
            if (suppressTotal) {
                suppressedRowTotalCount++;
            }
        }

        int suppressedColTotalCount = 0;
        for (int c = 0; c < cols; c++) {
            int supInCol = countSuppressedInCol(statuses, c);
            boolean suppressTotal = (colTotals[c] > 0 && colTotals[c] < threshold) || supInCol == 1;
            suppressedColTotals[c] = suppressTotal;
            if (suppressTotal) {
                suppressedColTotalCount++;
            }
        }

        boolean suppressedGrandTotal = (grandTotal > 0 && grandTotal < threshold)
                || suppressedRowTotalCount == 1
                || suppressedColTotalCount == 1;

        return new MatrixSuppressionResult(
                statuses,
                suppressedRowTotals,
                suppressedColTotals,
                suppressedGrandTotal,
                primaryCount,
                secondaryCount,
                primaryCount + secondaryCount);
    }

    /**
     * Returns a redacted copy of a suppressed pack for {@code crdc.view}-only users where raw counts
     * on masked cells and masked totals are replaced with {@code -1} so they cannot leak over HTTP/JSON.
     */
    public CrdcCrossTabPack redactRawCounts(CrdcCrossTabPack pack) {
        Objects.requireNonNull(pack, "pack");
        List<CrdcModuleTable> redactedModules = new ArrayList<>(pack.modules().size());
        for (CrdcModuleTable mod : pack.modules()) {
            List<CrdcMetricTable> redactedMetrics = new ArrayList<>(mod.metrics().size());
            for (CrdcMetricTable metric : mod.metrics()) {
                List<CrdcMatrixRow> redactedRows = new ArrayList<>(metric.rows().size());
                for (CrdcMatrixRow row : metric.rows()) {
                    List<CrdcCell> redactedCells = new ArrayList<>(row.cells().size());
                    for (CrdcCell cell : row.cells()) {
                        int safeRaw = cell.suppressed() ? -1 : cell.rawCount();
                        redactedCells.add(new CrdcCell(
                                cell.raceEthnicity(),
                                safeRaw,
                                cell.suppressionStatus(),
                                cell.suppressedDisplay()));
                    }
                    int safeRowTotal = row.rowTotalSuppressed() ? -1 : row.rawRowTotal();
                    redactedRows.add(new CrdcMatrixRow(
                            row.stratum(),
                            redactedCells,
                            safeRowTotal,
                            row.rowTotalSuppressed(),
                            row.suppressedRowTotalDisplay()));
                }
                List<CrdcColumnTotal> redactedCols = new ArrayList<>(metric.columnTotals().size());
                for (CrdcColumnTotal col : metric.columnTotals()) {
                    int safeColTotal = col.suppressed() ? -1 : col.rawTotal();
                    redactedCols.add(new CrdcColumnTotal(
                            col.raceEthnicity(), safeColTotal, col.suppressed(), col.suppressedDisplay()));
                }
                int safeGrand = metric.grandTotalSuppressed() ? -1 : metric.rawGrandTotal();
                redactedMetrics.add(new CrdcMetricTable(
                        metric.module(),
                        metric.metricCode(),
                        metric.metricLabel(),
                        redactedRows,
                        redactedCols,
                        safeGrand,
                        metric.grandTotalSuppressed(),
                        metric.suppressedGrandTotalDisplay(),
                        metric.primarySuppressedCells(),
                        metric.secondarySuppressedCells(),
                        metric.totalSuppressedCells()));
            }
            redactedModules.add(new CrdcModuleTable(
                    mod.module(),
                    redactedMetrics,
                    mod.primarySuppressedCells(),
                    mod.secondarySuppressedCells(),
                    mod.totalSuppressedCells()));
        }
        return new CrdcCrossTabPack(
                pack.schoolYearId(),
                pack.schoolYearName(),
                pack.crdcCycleCode(),
                pack.schoolId(),
                pack.schoolName(),
                pack.suppressionThreshold(),
                pack.totalStudentsAudited(),
                pack.unmappedRaceStudentCount(),
                redactedModules,
                pack.primarySuppressedCells(),
                pack.secondarySuppressedCells(),
                pack.totalSuppressedCells());
    }

    private static int countSuppressedInRow(SuppressionStatus[][] statuses, int row) {
        int count = 0;
        for (SuppressionStatus status : statuses[row]) {
            if (status.masked()) {
                count++;
            }
        }
        return count;
    }

    private static int countSuppressedInCol(SuppressionStatus[][] statuses, int col) {
        int count = 0;
        for (SuppressionStatus[] row : statuses) {
            if (row[col].masked()) {
                count++;
            }
        }
        return count;
    }

    /**
     * Selects the best non-zero visible cell in {@code row} for secondary suppression:
     * <ol>
     *   <li>Prefer a column that currently also has exactly 1 suppressed cell (protects both axes at once);</li>
     *   <li>Otherwise prefer the smallest non-zero raw count;</li>
     *   <li>Tie-break deterministically by lowest column index.</li>
     * </ol>
     */
    private static int pickBestSecondaryColumn(
            int[][] rawCounts, SuppressionStatus[][] statuses, int row, int cols) {
        int bestCol = -1;
        boolean bestColVulnerable = false;
        int bestVal = Integer.MAX_VALUE;

        for (int c = 0; c < cols; c++) {
            int val = rawCounts[row][c];
            if (val <= 0 || statuses[row][c].masked()) {
                continue;
            }
            boolean colVulnerable = countSuppressedInCol(statuses, c) == 1;
            if (bestCol == -1
                    || (colVulnerable && !bestColVulnerable)
                    || (colVulnerable == bestColVulnerable && val < bestVal)) {
                bestCol = c;
                bestColVulnerable = colVulnerable;
                bestVal = val;
            }
        }
        return bestCol;
    }

    /**
     * Selects the best non-zero visible cell in {@code col} for secondary suppression:
     * <ol>
     *   <li>Prefer a row that currently also has exactly 1 suppressed cell (protects both axes at once);</li>
     *   <li>Otherwise prefer the smallest non-zero raw count;</li>
     *   <li>Tie-break deterministically by lowest row index.</li>
     * </ol>
     */
    private static int pickBestSecondaryRow(
            int[][] rawCounts, SuppressionStatus[][] statuses, int col, int rows) {
        int bestRow = -1;
        boolean bestRowVulnerable = false;
        int bestVal = Integer.MAX_VALUE;

        for (int r = 0; r < rows; r++) {
            int val = rawCounts[r][col];
            if (val <= 0 || statuses[r][col].masked()) {
                continue;
            }
            boolean rowVulnerable = countSuppressedInRow(statuses, r) == 1;
            if (bestRow == -1
                    || (rowVulnerable && !bestRowVulnerable)
                    || (rowVulnerable == bestRowVulnerable && val < bestVal)) {
                bestRow = r;
                bestRowVulnerable = rowVulnerable;
                bestVal = val;
            }
        }
        return bestRow;
    }

    private static void validateThreshold(int threshold) {
        if (threshold < CrdcModels.MIN_SUPPRESSION_THRESHOLD
                || threshold > CrdcModels.MAX_SUPPRESSION_THRESHOLD) {
            throw new CrdcValidationException(
                    "Suppression threshold must be between "
                            + CrdcModels.MIN_SUPPRESSION_THRESHOLD
                            + " and "
                            + CrdcModels.MAX_SUPPRESSION_THRESHOLD
                            + ".");
        }
    }
}
