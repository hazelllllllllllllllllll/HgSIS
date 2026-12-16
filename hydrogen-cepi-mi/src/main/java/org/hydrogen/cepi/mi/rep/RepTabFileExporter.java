package org.hydrogen.cepi.mi.rep;

import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.regex.Pattern;
import org.hydrogen.cepi.mi.xml.CepiXmlEscaper;

/**
 * Michigan CEPI Registry of Educational Personnel (REP) Fall / EOY tab-delimited flat-file exporter.
 *
 * <p>Enforces 6-digit Michigan PIC and 5-digit REP assignment codes and neutralizes embedded tabs
 * and line breaks so column alignment cannot be shifted.
 */
public final class RepTabFileExporter {

    private static final Pattern SIX_DIGITS = Pattern.compile("\\d{6}");
    private static final Pattern FIVE_DIGITS = Pattern.compile("\\d{5}");

    public static final String HEADER = String.join("\t",
            "SchoolYear",
            "CollectionPeriod",
            "OperatingDistrictCode",
            "SchoolFacilityCode",
            "PIC",
            "LastName",
            "FirstName",
            "MiddleName",
            "Suffix",
            "DateOfBirth",
            "AssignmentCode",
            "FTE",
            "CertificationStatus",
            "CertificateNumber",
            "FieldCode",
            "GradeSpan",
            "EffectivenessRating",
            "FundingSourceCode");

    public String exportTabDelimited(RepSubmission submission) {
        Objects.requireNonNull(submission, "submission");
        StringBuilder out = new StringBuilder(1024);
        out.append(HEADER).append("\r\n");

        String schoolYear = cleanCell(submission.schoolYear());
        String period = cleanCell(submission.collectionPeriod() == null ? "Fall" : submission.collectionPeriod());

        for (RepStaffRecord staff : submission.staff()) {
            Objects.requireNonNull(staff, "staff record");
            String pic = staff.pic() == null ? "" : staff.pic().strip();
            if (!SIX_DIGITS.matcher(pic).matches()) {
                throw new IllegalArgumentException("REP tab export requires a 6-digit numeric PIC.");
            }
            String assignmentCode = staff.assignmentCode() == null ? "" : staff.assignmentCode().strip();
            if (!FIVE_DIGITS.matcher(assignmentCode).matches()) {
                throw new IllegalArgumentException("REP tab export requires a 5-digit numeric assignment code.");
            }

            out.append(schoolYear).append('\t')
                    .append(period).append('\t')
                    .append(cleanCell(staff.operatingDistrictCode())).append('\t')
                    .append(cleanCell(staff.buildingCode())).append('\t')
                    .append(pic).append('\t')
                    .append(cleanCell(staff.legalLastName())).append('\t')
                    .append(cleanCell(staff.legalFirstName())).append('\t')
                    .append(cleanCell(staff.legalMiddleName())).append('\t')
                    .append(cleanCell(staff.legalNameSuffix())).append('\t')
                    .append(staff.dateOfBirth() == null ? "" : DateTimeFormatter.ISO_LOCAL_DATE.format(staff.dateOfBirth())).append('\t')
                    .append(assignmentCode).append('\t')
                    .append(staff.fte() == null ? "" : CepiXmlEscaper.formatDecimal(staff.fte(), 2)).append('\t')
                    .append(cleanCell(staff.credentialStatus())).append('\t')
                    .append(cleanCell(staff.certificateNumber())).append('\t')
                    .append(cleanCell(staff.fieldCode())).append('\t')
                    .append(cleanCell(staff.gradeSpan())).append('\t')
                    .append(cleanCell(staff.effectivenessRating())).append('\t')
                    .append(cleanCell(staff.fundingSourceCode()))
                    .append("\r\n");
        }
        return out.toString();
    }

    public byte[] exportTabDelimitedBytes(RepSubmission submission) {
        return exportTabDelimited(submission).getBytes(StandardCharsets.UTF_8);
    }

    private static String cleanCell(String raw) {
        if (raw == null) {
            return "";
        }
        return CepiXmlEscaper.stripIllegalXml10Chars(raw)
                .replace('\t', ' ')
                .replace('\r', ' ')
                .replace('\n', ' ')
                .strip();
    }
}
