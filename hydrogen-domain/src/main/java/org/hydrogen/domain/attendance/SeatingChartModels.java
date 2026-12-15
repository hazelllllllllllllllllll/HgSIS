package org.hydrogen.domain.attendance;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

/**
 * Immutable data models and access exception for Track 2C Visual Classroom Seating Chart.
 */
public final class SeatingChartModels {

    private SeatingChartModels() {}

    /** Raised when an actor lacks seating chart access for a section. */
    public static final class SeatingChartAccessDeniedException extends RuntimeException {
        public SeatingChartAccessDeniedException(String message) {
            super(message);
        }
    }

    /**
     * Strictly Tier-1 non-clinical indicators loaded ONLY in opt-in Private Desk Mode when Privacy Blur is off.
     * Never carries clinical notes, MAR logs, disability codes, or custody details.
     */
    public record Tier1SeatIndicators(
            boolean hasHealthAlert,
            String healthChipLabel,
            String healthSeverity,
            boolean hasSupportPlan,
            String planTypeLabel,
            boolean accommodationReceiptAcknowledged,
            boolean hasElIndicator,
            String elChipLabel) {

        public boolean hasAny() {
            return hasHealthAlert || hasSupportPlan || hasElIndicator;
        }
    }

    /**
     * One cell on the classroom seating grid.
     * {@code deskIndicators} is ALWAYS {@code null} in Smart-Board-Safe Default mode and when Privacy Blur is on.
     */
    public record SeatCellView(
            int row,
            int col,
            Long studentId,
            String displayName,
            String attendanceCode,
            boolean clerkLocked,
            boolean deskSet,
            Tier1SeatIndicators deskIndicators) {

        public boolean occupied() {
            return studentId != null;
        }

        public String coordinateLabel() {
            return SeatingChartModels.coordinateLabel(row, col);
        }
    }

    /** Active roster student not currently placed on the seating grid. */
    public record UnassignedRosterStudent(
            long studentId,
            String displayName,
            String attendanceCode,
            boolean clerkLocked,
            boolean deskSet,
            Tier1SeatIndicators deskIndicators) {}

    /** Complete seating chart view for rendering {@code attendance/seating_chart.jte}. */
    public record SeatingChartView(
            long chartId,
            long sectionId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String room,
            String buildingName,
            String periodCode,
            LocalDate attendanceDate,
            int rowsCount,
            int colsCount,
            String layoutLabel,
            boolean deskModeActive,
            boolean deskModeAllowed,
            boolean canEditChart,
            boolean submitted,
            String submittedByName,
            List<AttendanceCode> teacherCodes,
            List<SeatCellView> cells,
            List<UnassignedRosterStudent> unassigned) {

        public SeatingChartView {
            teacherCodes = teacherCodes == null ? List.of() : List.copyOf(teacherCodes);
            cells = cells == null ? List.of() : List.copyOf(cells);
            unassigned = unassigned == null ? List.of() : List.copyOf(unassigned);
        }

        /** Column count clamped to 1..12 for deterministic pure-CSS {@code .gbs-grid--cols-N} class selection. */
        public int clampedColumns() {
            return Math.max(1, Math.min(12, colsCount));
        }

        public int totalRosterCount() {
            int seated = (int) cells.stream().filter(SeatCellView::occupied).count();
            return seated + unassigned.size();
        }
    }

    public record SeatingMutationResult(boolean ok, String message, String error) {
        public static SeatingMutationResult success(String message) {
            return new SeatingMutationResult(true, message, null);
        }

        public static SeatingMutationResult failure(String error) {
            return new SeatingMutationResult(false, null, error);
        }
    }

    /** Formats (1..12, 1..12) into human-readable seat coordinates {@code A1..L12}. */
    public static String coordinateLabel(int row, int col) {
        if (row < 1 || row > 12 || col < 1 || col > 12) {
            return row + "," + col;
        }
        char rowChar = (char) ('A' + (row - 1));
        return rowChar + Integer.toString(col);
    }

    /** Parses a coordinate such as {@code "A1"} or {@code "3,4"} into {@code int[]{row, col}}, or {@code null}. */
    public static int[] parseCoordinate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim().toUpperCase(Locale.ROOT);
        if (s.contains(",")) {
            String[] parts = s.split(",");
            if (parts.length != 2) {
                return null;
            }
            try {
                int r = Integer.parseInt(parts[0].trim());
                int c = Integer.parseInt(parts[1].trim());
                return (r >= 1 && r <= 12 && c >= 1 && c <= 12) ? new int[] {r, c} : null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (s.length() < 2 || s.length() > 3) {
            return null;
        }
        char first = s.charAt(0);
        if (first < 'A' || first > 'L') {
            return null;
        }
        int r = (first - 'A') + 1;
        try {
            int c = Integer.parseInt(s.substring(1));
            return (c >= 1 && c <= 12) ? new int[] {r, c} : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
