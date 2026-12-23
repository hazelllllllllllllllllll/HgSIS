package org.hydrogen.state.oh.emis;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.spi.reporting.StateReportingPack;
import org.hydrogen.state.oh.OhioStudentFieldValidator;
import org.hydrogen.state.oh.attendance.OhioEmisAdmAuditor;

/**
 * Pure-JDK Ohio ODEW EMIS statutory reporting pack implementing {@link StateReportingPack}.
 *
 * <p>Supports all 7 core fixed-width ODEW EMIS record sets ({@code FD}, {@code FN}, {@code FS}, {@code GI},
 * {@code GQ}, {@code CN}, {@code LN}) plus the combined multi-record {@code oh_emis_bundle} {@code .seq} export,
 * along with {@link BigDecimal}-only Ohio EMIS ADM/FTE eligibility evaluation.
 *
 * <p>Stateless and thread-safe; performs zero database, filesystem, or network I/O.
 */
public final class OhioEmisReportingPack implements StateReportingPack {

    public static final String COLLECTION_FD = "oh_emis_fd";
    public static final String COLLECTION_FN = "oh_emis_fn";
    public static final String COLLECTION_FS = "oh_emis_fs";
    public static final String COLLECTION_GI = "oh_emis_gi";
    public static final String COLLECTION_GQ = "oh_emis_gq";
    public static final String COLLECTION_CN = "oh_emis_cn";
    public static final String COLLECTION_LN = "oh_emis_ln";
    public static final String COLLECTION_BUNDLE = "oh_emis_bundle";

    public static final String RULE_EMIS_ACTIVE_MEMBERSHIP = "EMIS_ACTIVE_MEMBERSHIP";
    public static final String RULE_NOT_ACTIVE_ON_FUNDING_DATE = "EMIS_NOT_ACTIVE_ON_FUNDING_DATE";
    public static final String RULE_INVALID_DATE_RANGE = "INVALID_DATE_RANGE";
    public static final String RULE_FTE_OUT_OF_RANGE = "FTE_OUT_OF_RANGE";
    public static final String RULE_FTE_SPLIT_EXCEEDS_ONE = "FTE_SPLIT_EXCEEDS_ONE";

    public static final String SEQ_MEDIA_TYPE = "text/plain; charset=utf-8";
    public static final String SEQ_FILE_EXTENSION = ".seq";

    private static final BigDecimal ZERO_FTE = OhioEmisAdmAuditor.ZERO_FTE;

    private static final List<CollectionSpec> COLLECTIONS = List.of(
            new CollectionSpec(
                    COLLECTION_FD,
                    "Ohio EMIS Student Attributes - Effective Date (FD)",
                    SEQ_MEDIA_TYPE,
                    SEQ_FILE_EXTENSION),
            new CollectionSpec(
                    COLLECTION_FN,
                    "Ohio EMIS Student Attributes - No Date (FN)",
                    SEQ_MEDIA_TYPE,
                    SEQ_FILE_EXTENSION),
            new CollectionSpec(
                    COLLECTION_FS,
                    "Ohio EMIS Student Standing (FS)",
                    SEQ_MEDIA_TYPE,
                    SEQ_FILE_EXTENSION),
            new CollectionSpec(
                    COLLECTION_GI,
                    "Ohio EMIS Student Demographic (GI)",
                    SEQ_MEDIA_TYPE,
                    SEQ_FILE_EXTENSION),
            new CollectionSpec(
                    COLLECTION_GQ,
                    "Ohio EMIS Student Program (GQ)",
                    SEQ_MEDIA_TYPE,
                    SEQ_FILE_EXTENSION),
            new CollectionSpec(
                    COLLECTION_CN,
                    "Ohio EMIS Course Master (CN)",
                    SEQ_MEDIA_TYPE,
                    SEQ_FILE_EXTENSION),
            new CollectionSpec(
                    COLLECTION_LN,
                    "Ohio EMIS Student Course (LN)",
                    SEQ_MEDIA_TYPE,
                    SEQ_FILE_EXTENSION),
            new CollectionSpec(
                    COLLECTION_BUNDLE,
                    "Ohio EMIS Combined Multi-Record Bundle (GI/FS/FD/FN/GQ/CN/LN)",
                    SEQ_MEDIA_TYPE,
                    SEQ_FILE_EXTENSION));

    private final OhioEmisValidator validator = new OhioEmisValidator();

    @Override
    public List<CollectionSpec> supportedCollections() {
        return COLLECTIONS;
    }

    @Override
    public List<CountDayEligibilityResult> evaluateCountDay(
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students) {
        if (students == null || students.isEmpty()) {
            return List.of();
        }
        LocalDate fundingDate = header == null ? null : header.countDate();
        Map<Long, BigDecimal> combinedActiveFte = sumActiveFteByStudent(students, fundingDate);

        List<CountDayEligibilityResult> results = new ArrayList<>(students.size());
        for (StudentSubmissionRecord s : students) {
            if (s == null) {
                continue;
            }
            if (s.entryDate() != null && s.exitDate() != null && s.exitDate().isBefore(s.entryDate())) {
                results.add(new CountDayEligibilityResult(
                        s.studentId(),
                        s.sisId(),
                        RULE_INVALID_DATE_RANGE,
                        false,
                        ZERO_FTE,
                        "Withdrawal date precedes admission date."));
                continue;
            }
            if (!OhioEmisAdmAuditor.isValidPercentOfTime(s.fte())) {
                results.add(new CountDayEligibilityResult(
                        s.studentId(),
                        s.sisId(),
                        RULE_FTE_OUT_OF_RANGE,
                        false,
                        ZERO_FTE,
                        "Enrollment FTE must satisfy 0.00 < FTE <= 1.00."));
                continue;
            }
            if (!isActiveOnFundingDate(s, fundingDate)) {
                results.add(new CountDayEligibilityResult(
                        s.studentId(),
                        s.sisId(),
                        RULE_NOT_ACTIVE_ON_FUNDING_DATE,
                        false,
                        ZERO_FTE,
                        "Enrollment is not active on the Ohio EMIS funding date."));
                continue;
            }
            BigDecimal combined = combinedActiveFte.getOrDefault(s.studentId(), ZERO_FTE);
            if (combined.compareTo(BigDecimal.ONE) > 0) {
                results.add(new CountDayEligibilityResult(
                        s.studentId(),
                        s.sisId(),
                        RULE_FTE_SPLIT_EXCEEDS_ONE,
                        false,
                        ZERO_FTE,
                        "Combined active FTE across split enrollments ("
                                + combined.setScale(OhioEmisAdmAuditor.FTE_SCALE, RoundingMode.HALF_UP).toPlainString()
                                + ") exceeds 1.0000."));
                continue;
            }
            BigDecimal claimed = s.fte().setScale(OhioEmisAdmAuditor.FTE_SCALE, RoundingMode.HALF_UP);
            results.add(new CountDayEligibilityResult(
                    s.studentId(),
                    s.sisId(),
                    RULE_EMIS_ACTIVE_MEMBERSHIP,
                    true,
                    claimed,
                    "Active Ohio EMIS enrollment within percent-of-time bounds."));
        }
        return List.copyOf(results);
    }

    @Override
    public CollectionExportResult generateCollection(
            String collectionCode,
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            List<CourseLinkRecord> courseLinks) {
        return generateCollection(collectionCode, header, students, courseLinks, Map.of());
    }

    @Override
    public CollectionExportResult generateCollection(
            String collectionCode,
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            List<CourseLinkRecord> courseLinks,
            Map<Long, SpecialEducationMsdsDetail> spedDetailsByStudentId) {
        if (collectionCode == null || !isSupportedCollection(collectionCode)) {
            throw new IllegalArgumentException("Unsupported Ohio EMIS collection code: " + collectionCode);
        }

        List<StudentSubmissionRecord> safeStudents = students == null ? List.of() : students;
        List<CourseLinkRecord> safeLinks = courseLinks == null ? List.of() : courseLinks;
        Map<Long, SpecialEducationMsdsDetail> safeSped = spedDetailsByStudentId == null
                ? Map.of()
                : spedDetailsByStudentId;

        List<ValidationDiagnostic> diagnostics = new ArrayList<>();
        validator.validateHeader(header, diagnostics);

        switch (collectionCode) {
            case COLLECTION_FD, COLLECTION_FN, COLLECTION_FS, COLLECTION_GI, COLLECTION_GQ ->
                    validator.validateStudents(header, safeStudents, diagnostics);
            case COLLECTION_CN ->
                    validator.validateCourseLinks(safeStudents, safeLinks, false, diagnostics);
            case COLLECTION_LN ->
                    validator.validateCourseLinks(safeStudents, safeLinks, true, diagnostics);
            case COLLECTION_BUNDLE -> {
                validator.validateStudents(header, safeStudents, diagnostics);
                validator.validateCourseLinks(safeStudents, safeLinks, true, diagnostics);
            }
            default -> throw new IllegalArgumentException("Unsupported Ohio EMIS collection code: " + collectionCode);
        }

        String fileName = buildFileName(collectionCode, header);
        boolean hasErrors = diagnostics.stream().anyMatch(d -> OhioEmisValidator.SEVERITY_ERROR.equals(d.severity()));
        if (hasErrors) {
            return new CollectionExportResult(
                    collectionCode,
                    fileName,
                    SEQ_MEDIA_TYPE,
                    new byte[0],
                    0,
                    diagnostics);
        }

        List<String> lines = switch (collectionCode) {
            case COLLECTION_FD -> EmisFdWriter.formatLines(header, safeStudents, safeSped);
            case COLLECTION_FN -> EmisFnWriter.formatLines(header, safeStudents, safeSped);
            case COLLECTION_FS -> EmisFsWriter.formatLines(header, safeStudents);
            case COLLECTION_GI -> EmisGiWriter.formatLines(header, safeStudents);
            case COLLECTION_GQ -> EmisGqWriter.formatLines(header, safeStudents, safeSped);
            case COLLECTION_CN -> EmisCnWriter.formatLines(header, safeLinks);
            case COLLECTION_LN -> EmisLnWriter.formatLines(header, safeLinks);
            case COLLECTION_BUNDLE -> formatBundleLines(header, safeStudents, safeLinks, safeSped);
            default -> throw new IllegalArgumentException("Unsupported Ohio EMIS collection code: " + collectionCode);
        };

        byte[] content = EmisFlatFileFormatter.toUtf8Bytes(lines);
        return new CollectionExportResult(
                collectionCode,
                fileName,
                SEQ_MEDIA_TYPE,
                content,
                lines.size(),
                diagnostics);
    }

    private static List<String> formatBundleLines(
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            List<CourseLinkRecord> courseLinks,
            Map<Long, SpecialEducationMsdsDetail> spedDetailsByStudentId) {
        List<String> lines = new ArrayList<>();
        lines.addAll(EmisGiWriter.formatLines(header, students));
        lines.addAll(EmisFsWriter.formatLines(header, students));
        lines.addAll(EmisFdWriter.formatLines(header, students, spedDetailsByStudentId));
        lines.addAll(EmisFnWriter.formatLines(header, students, spedDetailsByStudentId));
        lines.addAll(EmisGqWriter.formatLines(header, students, spedDetailsByStudentId));
        lines.addAll(EmisCnWriter.formatLines(header, courseLinks));
        lines.addAll(EmisLnWriter.formatLines(header, courseLinks));
        return List.copyOf(lines);
    }

    private static Map<Long, BigDecimal> sumActiveFteByStudent(
            List<StudentSubmissionRecord> students,
            LocalDate fundingDate) {
        Map<Long, BigDecimal> totals = new HashMap<>();
        for (StudentSubmissionRecord s : students) {
            if (s == null || !OhioEmisAdmAuditor.isValidPercentOfTime(s.fte())) {
                continue;
            }
            if (s.entryDate() != null && s.exitDate() != null && s.exitDate().isBefore(s.entryDate())) {
                continue;
            }
            if (!isActiveOnFundingDate(s, fundingDate)) {
                continue;
            }
            totals.merge(s.studentId(), s.fte(), BigDecimal::add);
        }
        return totals;
    }

    private static boolean isActiveOnFundingDate(StudentSubmissionRecord s, LocalDate fundingDate) {
        if (fundingDate == null) {
            return true;
        }
        boolean started = s.entryDate() == null || !s.entryDate().isAfter(fundingDate);
        boolean notExited = s.exitDate() == null || !s.exitDate().isBefore(fundingDate);
        return started && notExited;
    }

    private static boolean isSupportedCollection(String code) {
        return COLLECTION_FD.equals(code)
                || COLLECTION_FN.equals(code)
                || COLLECTION_FS.equals(code)
                || COLLECTION_GI.equals(code)
                || COLLECTION_GQ.equals(code)
                || COLLECTION_CN.equals(code)
                || COLLECTION_LN.equals(code)
                || COLLECTION_BUNDLE.equals(code);
    }

    private static String buildFileName(String collectionCode, DistrictSubmittingHeader header) {
        String irn = (header != null && OhioStudentFieldValidator.normalizeIrn(header.stateDistrictCode()).isPresent())
                ? header.stateDistrictCode()
                : "unknown";
        String slug = switch (collectionCode) {
            case COLLECTION_FD -> "emis-fd";
            case COLLECTION_FN -> "emis-fn";
            case COLLECTION_FS -> "emis-fs";
            case COLLECTION_GI -> "emis-gi";
            case COLLECTION_GQ -> "emis-gq";
            case COLLECTION_CN -> "emis-cn";
            case COLLECTION_LN -> "emis-ln";
            case COLLECTION_BUNDLE -> "emis-bundle";
            default -> "emis-export";
        };
        return slug + "-" + irn + SEQ_FILE_EXTENSION;
    }
}
