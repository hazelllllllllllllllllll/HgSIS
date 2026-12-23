package org.hydrogen.state.oh.emis;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;
import org.hydrogen.spi.reporting.StateReportingPack.SpecialEducationMsdsDetail;
import org.hydrogen.spi.reporting.StateReportingPack.StudentSubmissionRecord;

/**
 * ODEW EMIS {@code FN} (Student Attributes — No Date) fixed-width flat-file writer.
 *
 * <p>Emits one 64-character fiscal-year record per distinct student carrying expected graduation cohort year,
 * graduation pathway code, fiscal-year IEP/EL/economic-disadvantagement/homeless flags, scheduled instructional days,
 * initial IEP date, and LRE setting code.
 */
public final class EmisFnWriter {

    public static final String RECORD_TYPE = "FN";
    public static final String REPORTING_PERIOD = "S";
    public static final int RECORD_LENGTH = 64;

    private static final Comparator<StudentSubmissionRecord> DETERMINISTIC_ORDER = Comparator
            .comparing((StudentSubmissionRecord s) -> safe(s.stateStudentId()))
            .thenComparing(s -> safe(s.sisId()))
            .thenComparingLong(StudentSubmissionRecord::studentId);

    private EmisFnWriter() {}

    /**
     * Formats sorted, deduplicated {@code FN} fixed-width lines (one per distinct {@code studentId}).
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

        Map<Long, StudentSubmissionRecord> uniqueByStudent = new LinkedHashMap<>();
        for (StudentSubmissionRecord s : ordered) {
            uniqueByStudent.putIfAbsent(s.studentId(), s);
        }

        List<String> lines = new ArrayList<>(uniqueByStudent.size());
        for (StudentSubmissionRecord s : uniqueByStudent.values()) {
            lines.add(formatRecord(fiscalYear, districtIrn, s, safeSped.get(s.studentId())));
        }
        return List.copyOf(lines);
    }

    /**
     * Writes sorted {@code FN} records as UTF-8 {@code .seq} bytes.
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
            StudentSubmissionRecord s,
            SpecialEducationMsdsDetail spedDetail) {
        String cohortYear = computeCohortYear(fiscalYear, s.gradeLevel());
        String graduationPathway = s.hasActiveIep() ? "02" : "01";
        String initialIepDate = spedDetail == null
                ? EmisFlatFileFormatter.BLANK_DATE
                : EmisFlatFileFormatter.formatDate(spedDetail.initialIepDate());
        String lreSetting = (spedDetail != null && spedDetail.lreSettingCode() != null
                && !spedDetail.lreSettingCode().isBlank())
                ? spedDetail.lreSettingCode().trim()
                : "****";

        StringBuilder line = new StringBuilder(RECORD_LENGTH);
        line.append(EmisFlatFileFormatter.formatRecordPrefix(RECORD_TYPE, fiscalYear, REPORTING_PERIOD, districtIrn));
        line.append(EmisFlatFileFormatter.padRightUpper(s.stateStudentId(), 9));
        line.append(EmisFlatFileFormatter.padLeftZero(cohortYear, 4));
        line.append(EmisFlatFileFormatter.padRightUpper(graduationPathway, 2));
        line.append(EmisFlatFileFormatter.formatFlag(s.hasActiveIep()));
        line.append(EmisFlatFileFormatter.formatFlag(s.englishLearner()));
        line.append(EmisFlatFileFormatter.formatFlag(s.economicallyDisadvantaged()));
        line.append(EmisFlatFileFormatter.formatFlag(s.homeless()));
        line.append(EmisFlatFileFormatter.formatInt(s.totalScheduledDays(), 4));
        line.append(initialIepDate);
        line.append(EmisFlatFileFormatter.padRightUpper(lreSetting, 4));
        line.append(EmisFlatFileFormatter.padRight(s.sisId(), 16));
        return EmisFlatFileFormatter.verifyLength(line.toString(), RECORD_LENGTH, RECORD_TYPE);
    }

    static String computeCohortYear(String fiscalYear, String gradeLevel) {
        int fy;
        try {
            fy = Integer.parseInt(fiscalYear);
        } catch (NumberFormatException ex) {
            return "0000";
        }
        if (fy <= 0 || gradeLevel == null || gradeLevel.isBlank()) {
            return "0000";
        }
        String g = gradeLevel.trim().toUpperCase(Locale.ROOT);
        if ("KG".equals(g) || "K".equals(g)) {
            return EmisFlatFileFormatter.formatInt(fy + 12, 4);
        }
        if ("PK".equals(g) || "PS".equals(g)) {
            return EmisFlatFileFormatter.formatInt(fy + 13, 4);
        }
        try {
            int numericGrade = Integer.parseInt(g);
            if (numericGrade >= 1 && numericGrade <= 12) {
                return EmisFlatFileFormatter.formatInt(fy + (12 - numericGrade), 4);
            }
        } catch (NumberFormatException ignored) {
            return "0000";
        }
        return "0000";
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
