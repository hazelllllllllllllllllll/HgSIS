package org.hydrogen.state.oh.emis;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;
import org.hydrogen.spi.reporting.StateReportingPack.SpecialEducationMsdsDetail;
import org.hydrogen.spi.reporting.StateReportingPack.StudentSubmissionRecord;

/**
 * ODEW EMIS {@code FD} (Student Attributes — Effective Date) fixed-width flat-file writer.
 *
 * <p>Emits 80-character records covering attendance hours, excused/unexcused absence hours (computed via pure
 * {@link BigDecimal} arithmetic at 6.00 instructional hours per day), state equivalent grade, economic
 * disadvantagement, English learner status, homelessness, and disability condition code.
 */
public final class EmisFdWriter {

    public static final String RECORD_TYPE = "FD";
    public static final String REPORTING_PERIOD = "S";
    public static final int RECORD_LENGTH = 80;

    /** Standard Ohio instructional hours per school day used to convert day totals to EMIS hours. */
    public static final BigDecimal HOURS_PER_INSTRUCTIONAL_DAY = new BigDecimal("6.00");

    private static final Comparator<StudentSubmissionRecord> DETERMINISTIC_ORDER = Comparator
            .comparing((StudentSubmissionRecord s) -> safe(s.stateStudentId()))
            .thenComparing(s -> safe(s.stateSchoolCode()))
            .thenComparing(StudentSubmissionRecord::entryDate, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(s -> safe(s.sisId()))
            .thenComparingLong(StudentSubmissionRecord::studentId);

    private EmisFdWriter() {}

    /**
     * Formats sorted {@code FD} fixed-width lines.
     */
    public static List<String> formatLines(
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            Map<Long, SpecialEducationMsdsDetail> spedDetailsByStudentId) {
        if (students == null || students.isEmpty()) {
            return List.of();
        }
        String fiscalYear = EmisFlatFileFormatter.formatFiscalYear(header.schoolYearLabel(), header.countDate());
        String districtIrn = header.stateDistrictCode();
        Map<Long, SpecialEducationMsdsDetail> safeSped = spedDetailsByStudentId == null
                ? Map.of()
                : spedDetailsByStudentId;

        List<StudentSubmissionRecord> ordered = new ArrayList<>(students);
        ordered.sort(DETERMINISTIC_ORDER);

        List<String> lines = new ArrayList<>(ordered.size());
        for (StudentSubmissionRecord s : ordered) {
            lines.add(formatRecord(fiscalYear, districtIrn, header.countDate(), s, safeSped.get(s.studentId())));
        }
        return List.copyOf(lines);
    }

    /**
     * Writes sorted {@code FD} records as UTF-8 {@code .seq} bytes.
     */
    public static byte[] write(
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            Map<Long, SpecialEducationMsdsDetail> spedDetailsByStudentId) {
        return EmisFlatFileFormatter.toUtf8Bytes(formatLines(header, students, spedDetailsByStudentId));
    }

    private static String formatRecord(
            String fiscalYear,
            String districtIrn,
            LocalDate countDate,
            StudentSubmissionRecord s,
            SpecialEducationMsdsDetail spedDetail) {
        LocalDate effectiveDate = s.entryDate() != null ? s.entryDate() : countDate;
        BigDecimal attendanceHours = BigDecimal.valueOf(Math.max(0, s.daysPresentOnCountDay()))
                .multiply(HOURS_PER_INSTRUCTIONAL_DAY);
        BigDecimal excusedHours = BigDecimal.valueOf(Math.max(0, s.excusedAbsencesAfterCountDay()))
                .multiply(HOURS_PER_INSTRUCTIONAL_DAY);
        BigDecimal unexcusedHours = BigDecimal.valueOf(Math.max(0, s.unexcusedAbsencesAfterCountDay()))
                .multiply(HOURS_PER_INSTRUCTIONAL_DAY);

        String disadvantagement = s.economicallyDisadvantaged() ? "1" : "*";
        String disabilityCode = resolveDisabilityCode(s, spedDetail);

        StringBuilder line = new StringBuilder(RECORD_LENGTH);
        line.append(EmisFlatFileFormatter.formatRecordPrefix(RECORD_TYPE, fiscalYear, REPORTING_PERIOD, districtIrn));
        line.append(EmisFlatFileFormatter.padRightUpper(s.stateStudentId(), 9));
        line.append(EmisFlatFileFormatter.formatDate(effectiveDate));
        line.append(EmisFlatFileFormatter.padLeftZero(s.stateSchoolCode(), 6));
        line.append(EmisFlatFileFormatter.padRightUpper(s.gradeLevel(), 2));
        line.append(EmisFlatFileFormatter.formatDecimalFixed(attendanceHours, 7, 2));
        line.append(EmisFlatFileFormatter.formatDecimalFixed(excusedHours, 7, 2));
        line.append(EmisFlatFileFormatter.formatDecimalFixed(unexcusedHours, 7, 2));
        line.append(disadvantagement);
        line.append(EmisFlatFileFormatter.formatFlag(s.englishLearner()));
        line.append(EmisFlatFileFormatter.formatFlag(s.homeless()));
        line.append(EmisFlatFileFormatter.padRightUpper(disabilityCode, 2));
        line.append(EmisFlatFileFormatter.padRight(s.sisId(), 16));
        return EmisFlatFileFormatter.verifyLength(line.toString(), RECORD_LENGTH, RECORD_TYPE);
    }

    private static String resolveDisabilityCode(StudentSubmissionRecord s, SpecialEducationMsdsDetail spedDetail) {
        if (spedDetail != null && spedDetail.primaryDisabilityCode() != null
                && !spedDetail.primaryDisabilityCode().isBlank()) {
            return spedDetail.primaryDisabilityCode().trim();
        }
        return s.hasActiveIep() ? "IE" : "**";
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
