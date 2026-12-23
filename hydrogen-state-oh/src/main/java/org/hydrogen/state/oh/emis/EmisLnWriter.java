package org.hydrogen.state.oh.emis;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.hydrogen.spi.reporting.StateReportingPack.CourseLinkRecord;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;

/**
 * ODEW EMIS {@code LN} (Student Course) fixed-width flat-file writer.
 *
 * <p>Emits one 76-character record per student course enrollment carrying SSID, building IRN, local course code,
 * credits attempted and earned ({@link BigDecimal} scale 2), partial/full/none credit indicator ({@code F}/{@code P}/
 * {@code N}), completion status, grade earned, delivery method, and EMIS subject code.
 */
public final class EmisLnWriter {

    public static final String RECORD_TYPE = "LN";
    public static final String REPORTING_PERIOD = "L";
    public static final int RECORD_LENGTH = 76;

    public static final String CREDIT_FULL = "F";
    public static final String CREDIT_PARTIAL = "P";
    public static final String CREDIT_NONE = "N";

    private static final Comparator<CourseLinkRecord> DETERMINISTIC_ORDER = Comparator
            .comparing((CourseLinkRecord c) -> safe(c.stateStudentId()))
            .thenComparing(c -> safe(c.stateSchoolCode()))
            .thenComparing(c -> safeUpper(c.courseCode()))
            .thenComparingLong(CourseLinkRecord::studentId);

    private EmisLnWriter() {}

    /**
     * Formats sorted {@code LN} fixed-width lines.
     */
    public static List<String> formatLines(
            DistrictSubmittingHeader header,
            List<CourseLinkRecord> courseLinks) {
        if (courseLinks == null || courseLinks.isEmpty()) {
            return List.of();
        }
        String fiscalYear = EmisFlatFileFormatter.formatFiscalYear(header.schoolYearLabel(), header.countDate());
        String districtIrn = header.stateDistrictCode();

        List<CourseLinkRecord> ordered = new ArrayList<>(courseLinks);
        ordered.sort(DETERMINISTIC_ORDER);

        List<String> lines = new ArrayList<>(ordered.size());
        for (CourseLinkRecord link : ordered) {
            lines.add(formatRecord(fiscalYear, districtIrn, link));
        }
        return List.copyOf(lines);
    }

    /**
     * Writes sorted {@code LN} records as UTF-8 {@code .seq} bytes.
     */
    public static byte[] write(
            DistrictSubmittingHeader header,
            List<CourseLinkRecord> courseLinks) {
        return EmisFlatFileFormatter.toUtf8Bytes(formatLines(header, courseLinks));
    }

    static String resolveCreditIndicator(BigDecimal attempted, BigDecimal earned) {
        if (earned == null || earned.signum() <= 0) {
            return CREDIT_NONE;
        }
        if (attempted != null && attempted.signum() > 0 && earned.compareTo(attempted) < 0) {
            return CREDIT_PARTIAL;
        }
        return CREDIT_FULL;
    }

    private static String formatRecord(
            String fiscalYear,
            String districtIrn,
            CourseLinkRecord link) {
        String creditIndicator = resolveCreditIndicator(link.creditsAttempted(), link.creditsEarned());
        String subjectCode = EmisFlatFileFormatter.padLeftZero(safe(link.scedCode()).trim(), 6);

        StringBuilder line = new StringBuilder(RECORD_LENGTH);
        line.append(EmisFlatFileFormatter.formatRecordPrefix(RECORD_TYPE, fiscalYear, REPORTING_PERIOD, districtIrn));
        line.append(EmisFlatFileFormatter.padRightUpper(link.stateStudentId(), 9));
        line.append(EmisFlatFileFormatter.padLeftZero(link.stateSchoolCode(), 6));
        line.append(EmisFlatFileFormatter.padRightUpper(link.courseCode(), 15));
        line.append(EmisFlatFileFormatter.formatDecimalFixed(link.creditsAttempted(), 5, 2));
        line.append(EmisFlatFileFormatter.formatDecimalFixed(link.creditsEarned(), 5, 2));
        line.append(creditIndicator);
        line.append(EmisFlatFileFormatter.padRightUpper(link.completionStatus(), 2));
        line.append(EmisFlatFileFormatter.padRightUpper(link.gradeEarned(), 4));
        line.append(EmisCnWriter.resolveDeliveryMethod(link));
        line.append(subjectCode);
        line.append("        ");
        return EmisFlatFileFormatter.verifyLength(line.toString(), RECORD_LENGTH, RECORD_TYPE);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String safeUpper(String value) {
        return value == null ? "" : value.toUpperCase(Locale.ROOT);
    }
}
