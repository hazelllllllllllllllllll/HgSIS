package org.hydrogen.state.oh.emis;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;
import org.hydrogen.spi.reporting.StateReportingPack.StudentSubmissionRecord;

/**
 * ODEW EMIS {@code FS} (Student Standing) fixed-width flat-file writer.
 *
 * <p>Emits one 84-character record per standing enrollment segment carrying district and building IRN, admission
 * date/reason, withdrawal date/reason, district relationship code, 3-digit percent-of-time, and exact 4-decimal
 * {@link java.math.BigDecimal} FTE.
 */
public final class EmisFsWriter {

    public static final String RECORD_TYPE = "FS";
    public static final String REPORTING_PERIOD = "S";
    public static final int RECORD_LENGTH = 84;

    private static final Comparator<StudentSubmissionRecord> DETERMINISTIC_ORDER = Comparator
            .comparing((StudentSubmissionRecord s) -> safe(s.stateStudentId()))
            .thenComparing(s -> safe(s.stateSchoolCode()))
            .thenComparing(StudentSubmissionRecord::entryDate, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(StudentSubmissionRecord::exitDate, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(s -> safe(s.sisId()))
            .thenComparingLong(StudentSubmissionRecord::studentId);

    private EmisFsWriter() {}

    /**
     * Formats sorted {@code FS} fixed-width lines.
     */
    public static List<String> formatLines(
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students) {
        if (students == null || students.isEmpty()) {
            return List.of();
        }
        String fiscalYear = EmisFlatFileFormatter.formatFiscalYear(header.schoolYearLabel(), header.countDate());
        String districtIrn = header.stateDistrictCode();

        List<StudentSubmissionRecord> ordered = new ArrayList<>(students);
        ordered.sort(DETERMINISTIC_ORDER);

        List<String> lines = new ArrayList<>(ordered.size());
        for (StudentSubmissionRecord s : ordered) {
            lines.add(formatRecord(fiscalYear, districtIrn, s));
        }
        return List.copyOf(lines);
    }

    /**
     * Writes sorted {@code FS} records as UTF-8 {@code .seq} bytes.
     */
    public static byte[] write(
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students) {
        return EmisFlatFileFormatter.toUtf8Bytes(formatLines(header, students));
    }

    private static String formatRecord(
            String fiscalYear,
            String districtIrn,
            StudentSubmissionRecord s) {
        String admissionReason = (s.entryCode() == null || s.entryCode().isBlank()) ? "**" : s.entryCode().trim();
        String withdrawalReason = (s.exitDate() == null || s.exitCode() == null || s.exitCode().isBlank())
                ? "**"
                : s.exitCode().trim();
        String relationship = (s.residencyCode() == null || s.residencyCode().isBlank())
                ? "1"
                : s.residencyCode().trim();
        String role = (s.enrollmentRole() == null || s.enrollmentRole().isBlank())
                ? "HOME"
                : s.enrollmentRole().trim();

        StringBuilder line = new StringBuilder(RECORD_LENGTH);
        line.append(EmisFlatFileFormatter.formatRecordPrefix(RECORD_TYPE, fiscalYear, REPORTING_PERIOD, districtIrn));
        line.append(EmisFlatFileFormatter.padRightUpper(s.stateStudentId(), 9));
        line.append(EmisFlatFileFormatter.padLeftZero(s.stateSchoolCode(), 6));
        line.append(EmisFlatFileFormatter.formatDate(s.entryDate()));
        line.append(EmisFlatFileFormatter.padRightUpper(admissionReason, 2));
        line.append(EmisFlatFileFormatter.formatDate(s.exitDate()));
        line.append(EmisFlatFileFormatter.padRightUpper(withdrawalReason, 2));
        line.append(EmisFlatFileFormatter.padRightUpper(relationship, 1));
        line.append(EmisFlatFileFormatter.formatPercentOfTime(s.fte()));
        line.append(EmisFlatFileFormatter.formatDecimalFixed(s.fte(), 6, 4));
        line.append(EmisFlatFileFormatter.padRightUpper(role, 10));
        line.append(EmisFlatFileFormatter.padRight(s.sisId(), 16));
        return EmisFlatFileFormatter.verifyLength(line.toString(), RECORD_LENGTH, RECORD_TYPE);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
