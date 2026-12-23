package org.hydrogen.state.oh.emis;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;
import org.hydrogen.spi.reporting.StateReportingPack.SpecialEducationMsdsDetail;
import org.hydrogen.spi.reporting.StateReportingPack.StudentSubmissionRecord;

/**
 * ODEW EMIS {@code GQ} (Student Program) fixed-width flat-file writer.
 *
 * <p>Emits one 64-character record per active student program code in deterministic ascending code order covering
 * IDEA/IEP ({@code 211000}), specialized transportation ({@code 215000}), Section 504 ({@code 220100}), Title I /
 * economic disadvantagement ({@code 235012}), English learner ({@code 235017}), McKinney-Vento homeless
 * ({@code 235020}), and foster care ({@code 235025}).
 */
public final class EmisGqWriter {

    public static final String RECORD_TYPE = "GQ";
    public static final String REPORTING_PERIOD = "S";
    public static final int RECORD_LENGTH = 64;

    public static final String PROGRAM_IEP = "211000";
    public static final String PROGRAM_SPED_TRANSPORT = "215000";
    public static final String PROGRAM_SECTION_504 = "220100";
    public static final String PROGRAM_TITLE_I = "235012";
    public static final String PROGRAM_ENGLISH_LEARNER = "235017";
    public static final String PROGRAM_HOMELESS = "235020";
    public static final String PROGRAM_FOSTER_CARE = "235025";

    private static final Comparator<StudentSubmissionRecord> DETERMINISTIC_ORDER = Comparator
            .comparing((StudentSubmissionRecord s) -> safe(s.stateStudentId()))
            .thenComparing(s -> safe(s.sisId()))
            .thenComparingLong(StudentSubmissionRecord::studentId);

    private record ProgramDates(LocalDate startDate, LocalDate endDate) {}

    private EmisGqWriter() {}

    /**
     * Formats sorted {@code GQ} fixed-width lines for all active student programs.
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

        List<String> lines = new ArrayList<>();
        for (StudentSubmissionRecord s : uniqueByStudent.values()) {
            SpecialEducationMsdsDetail sped = safeSped.get(s.studentId());
            Map<String, ProgramDates> programs = collectPrograms(s, sped);
            for (Map.Entry<String, ProgramDates> entry : programs.entrySet()) {
                lines.add(formatRecord(fiscalYear, districtIrn, s, entry.getKey(), entry.getValue()));
            }
        }
        return List.copyOf(lines);
    }

    /**
     * Writes sorted {@code GQ} records as UTF-8 {@code .seq} bytes.
     */
    public static byte[] write(
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            Map<Long, SpecialEducationMsdsDetail> spedDetailsByStudentId) {
        return EmisFlatFileFormatter.toUtf8Bytes(formatLines(header, students, spedDetailsByStudentId));
    }

    private static Map<String, ProgramDates> collectPrograms(
            StudentSubmissionRecord s,
            SpecialEducationMsdsDetail sped) {
        Map<String, ProgramDates> programs = new TreeMap<>();
        ProgramDates enrollmentDates = new ProgramDates(s.entryDate(), s.exitDate());

        if (s.hasActiveIep()) {
            String iepCode = PROGRAM_IEP;
            LocalDate iepStart = s.entryDate();
            LocalDate iepEnd = s.exitDate();
            if (sped != null) {
                if (sped.primaryProgramServiceCode() != null
                        && !sped.primaryProgramServiceCode().isBlank()
                        && !"504".equalsIgnoreCase(sped.primaryProgramServiceCode().trim())) {
                    iepCode = EmisFlatFileFormatter.padLeftZero(sped.primaryProgramServiceCode().trim(), 6);
                }
                if (sped.initialIepDate() != null) {
                    iepStart = sped.initialIepDate();
                }
                if (sped.specialEdExitDate() != null) {
                    iepEnd = sped.specialEdExitDate();
                }
            }
            programs.put(iepCode, new ProgramDates(iepStart, iepEnd));
        }
        if (sped != null && sped.specializedTransportation()) {
            LocalDate start = sped.initialIepDate() != null ? sped.initialIepDate() : s.entryDate();
            LocalDate end = sped.specialEdExitDate() != null ? sped.specialEdExitDate() : s.exitDate();
            programs.put(PROGRAM_SPED_TRANSPORT, new ProgramDates(start, end));
        }
        String roleLower = s.enrollmentRole() == null ? "" : s.enrollmentRole().toLowerCase(Locale.ROOT);
        if (roleLower.contains("504")
                || (sped != null && sped.primaryProgramServiceCode() != null
                && "504".equalsIgnoreCase(sped.primaryProgramServiceCode().trim()))) {
            programs.put(PROGRAM_SECTION_504, enrollmentDates);
        }
        if (s.economicallyDisadvantaged()) {
            programs.put(PROGRAM_TITLE_I, enrollmentDates);
        }
        if (s.englishLearner()) {
            programs.put(PROGRAM_ENGLISH_LEARNER, enrollmentDates);
        }
        if (s.homeless()) {
            programs.put(PROGRAM_HOMELESS, enrollmentDates);
        }
        if (roleLower.contains("foster")) {
            programs.put(PROGRAM_FOSTER_CARE, enrollmentDates);
        }
        return programs;
    }

    private static String formatRecord(
            String fiscalYear,
            String districtIrn,
            StudentSubmissionRecord s,
            String programCode,
            ProgramDates dates) {
        StringBuilder line = new StringBuilder(RECORD_LENGTH);
        line.append(EmisFlatFileFormatter.formatRecordPrefix(RECORD_TYPE, fiscalYear, REPORTING_PERIOD, districtIrn));
        line.append(EmisFlatFileFormatter.padRightUpper(s.stateStudentId(), 9));
        line.append(EmisFlatFileFormatter.padRightUpper(programCode, 6));
        line.append(EmisFlatFileFormatter.formatDate(dates.startDate()));
        line.append(EmisFlatFileFormatter.formatDate(dates.endDate()));
        line.append(EmisFlatFileFormatter.padLeftZero(s.stateSchoolCode(), 6));
        line.append(EmisFlatFileFormatter.padRight(s.sisId(), 14));
        return EmisFlatFileFormatter.verifyLength(line.toString(), RECORD_LENGTH, RECORD_TYPE);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
