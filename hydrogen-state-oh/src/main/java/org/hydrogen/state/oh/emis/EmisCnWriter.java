package org.hydrogen.state.oh.emis;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.hydrogen.spi.reporting.StateReportingPack.CourseLinkRecord;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;

/**
 * ODEW EMIS {@code CN} (Course Master) fixed-width flat-file writer.
 *
 * <p>Emits one 92-character course master record per distinct {@code (buildingIrn, localCourseCode)} carrying local
 * course code, EMIS subject code, high school credit hours, delivery method ({@code CI} classroom, {@code OL}
 * online/virtual, {@code CC} College Credit Plus / dual enrollment), host IRN, teacher staff ID, and course title.
 */
public final class EmisCnWriter {

    public static final String RECORD_TYPE = "CN";
    public static final String REPORTING_PERIOD = "L";
    public static final int RECORD_LENGTH = 92;

    public static final String DELIVERY_CLASSROOM = "CI";
    public static final String DELIVERY_ONLINE = "OL";
    public static final String DELIVERY_DUAL_ENROLLMENT = "CC";

    private record CourseKey(String buildingIrn, String courseCodeUpper) {}

    private static final Comparator<CourseLinkRecord> DETERMINISTIC_ORDER = Comparator
            .comparing((CourseLinkRecord c) -> safe(c.stateSchoolCode()))
            .thenComparing(c -> safeUpper(c.courseCode()))
            .thenComparing(c -> safe(c.scedCode()))
            .thenComparing(c -> safe(c.teacherStateStaffId()));

    private EmisCnWriter() {}

    /**
     * Formats sorted, deduplicated {@code CN} fixed-width lines.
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

        Map<CourseKey, CourseLinkRecord> uniqueCourses = new LinkedHashMap<>();
        for (CourseLinkRecord link : ordered) {
            CourseKey key = new CourseKey(safe(link.stateSchoolCode()).trim(), safeUpper(link.courseCode()).trim());
            uniqueCourses.putIfAbsent(key, link);
        }

        List<String> lines = new ArrayList<>(uniqueCourses.size());
        for (CourseLinkRecord link : uniqueCourses.values()) {
            lines.add(formatRecord(fiscalYear, districtIrn, link));
        }
        return List.copyOf(lines);
    }

    /**
     * Writes sorted {@code CN} records as UTF-8 {@code .seq} bytes.
     */
    public static byte[] write(
            DistrictSubmittingHeader header,
            List<CourseLinkRecord> courseLinks) {
        return EmisFlatFileFormatter.toUtf8Bytes(formatLines(header, courseLinks));
    }

    static String resolveDeliveryMethod(CourseLinkRecord link) {
        if (link.virtualDelivery()) {
            return DELIVERY_ONLINE;
        }
        if (link.dualEnrollment()) {
            return DELIVERY_DUAL_ENROLLMENT;
        }
        return DELIVERY_CLASSROOM;
    }

    private static String formatRecord(
            String fiscalYear,
            String districtIrn,
            CourseLinkRecord link) {
        String hostIrn = (link.hostStateSchoolCode() == null || link.hostStateSchoolCode().isBlank())
                ? "******"
                : EmisFlatFileFormatter.padLeftZero(link.hostStateSchoolCode().trim(), 6);
        String subjectCode = EmisFlatFileFormatter.padLeftZero(safe(link.scedCode()).trim(), 6);

        StringBuilder line = new StringBuilder(RECORD_LENGTH);
        line.append(EmisFlatFileFormatter.formatRecordPrefix(RECORD_TYPE, fiscalYear, REPORTING_PERIOD, districtIrn));
        line.append(EmisFlatFileFormatter.padLeftZero(link.stateSchoolCode(), 6));
        line.append(EmisFlatFileFormatter.padRightUpper(link.courseCode(), 15));
        line.append(subjectCode);
        line.append(EmisFlatFileFormatter.formatDecimalFixed(link.creditsAttempted(), 5, 2));
        line.append(resolveDeliveryMethod(link));
        line.append(hostIrn);
        line.append(EmisFlatFileFormatter.padRightUpper(link.teacherStateStaffId(), 9));
        line.append(EmisFlatFileFormatter.padRight(link.courseTitle(), 30));
        return EmisFlatFileFormatter.verifyLength(line.toString(), RECORD_LENGTH, RECORD_TYPE);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String safeUpper(String value) {
        return value == null ? "" : value.toUpperCase(Locale.ROOT);
    }
}
