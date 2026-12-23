package org.hydrogen.state.oh.emis;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;
import org.hydrogen.spi.reporting.StateReportingPack.StudentSubmissionRecord;

/**
 * ODEW EMIS {@code GI} (Student Demographic) fixed-width flat-file writer.
 *
 * <p>Emits one 112-character record per distinct student carrying SSID, legal last/first/middle names, date of birth,
 * gender, and racial/ethnic placeholders.
 */
public final class EmisGiWriter {

    public static final String RECORD_TYPE = "GI";
    public static final String REPORTING_PERIOD = "S";
    public static final int RECORD_LENGTH = 112;

    private static final Comparator<StudentSubmissionRecord> DETERMINISTIC_ORDER = Comparator
            .comparing((StudentSubmissionRecord s) -> safe(s.stateStudentId()))
            .thenComparing(s -> safeLower(s.lastName()))
            .thenComparing(s -> safeLower(s.firstName()))
            .thenComparingLong(StudentSubmissionRecord::studentId);

    private EmisGiWriter() {}

    /**
     * Formats sorted, deduplicated {@code GI} fixed-width lines (one per distinct {@code studentId}).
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

        Map<Long, StudentSubmissionRecord> uniqueByStudent = new LinkedHashMap<>();
        for (StudentSubmissionRecord s : ordered) {
            uniqueByStudent.putIfAbsent(s.studentId(), s);
        }

        List<String> lines = new ArrayList<>(uniqueByStudent.size());
        for (StudentSubmissionRecord s : uniqueByStudent.values()) {
            lines.add(formatRecord(fiscalYear, districtIrn, s));
        }
        return List.copyOf(lines);
    }

    /**
     * Writes sorted {@code GI} records as UTF-8 {@code .seq} bytes.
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
        String gender = (s.gender() == null || s.gender().isBlank())
                ? "*"
                : s.gender().trim().substring(0, 1).toUpperCase(Locale.ROOT);

        StringBuilder line = new StringBuilder(RECORD_LENGTH);
        line.append(EmisFlatFileFormatter.formatRecordPrefix(RECORD_TYPE, fiscalYear, REPORTING_PERIOD, districtIrn));
        line.append(EmisFlatFileFormatter.padRightUpper(s.stateStudentId(), 9));
        line.append(EmisFlatFileFormatter.padRight(s.lastName(), 30));
        line.append(EmisFlatFileFormatter.padRight(s.firstName(), 20));
        line.append(EmisFlatFileFormatter.padRight(s.middleName(), 15));
        line.append(EmisFlatFileFormatter.formatDate(s.birthDate()));
        line.append(gender);
        line.append("*"); // Racial/Ethnic group placeholder (not carried by StudentSubmissionRecord SPI)
        line.append("*"); // Hispanic/Latino indicator placeholder
        line.append(EmisFlatFileFormatter.padRight(s.sisId(), 14));
        return EmisFlatFileFormatter.verifyLength(line.toString(), RECORD_LENGTH, RECORD_TYPE);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String safeLower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
