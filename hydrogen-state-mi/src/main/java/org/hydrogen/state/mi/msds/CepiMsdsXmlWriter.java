package org.hydrogen.state.mi.msds;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;
import org.hydrogen.spi.reporting.StateReportingPack.CountDayEligibilityResult;
import org.hydrogen.spi.reporting.StateReportingPack.CourseLinkRecord;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;
import org.hydrogen.spi.reporting.StateReportingPack.SpecialEducationMsdsDetail;
import org.hydrogen.spi.reporting.StateReportingPack.StudentSubmissionRecord;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.DisabilityCategorySpec;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.LreSettingSpec;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;

/**
 * Package-private StAX writer emitting canonical SY 2026-2027 Michigan CEPI XML payloads:
 * {@code <FallGeneralCollectionGroup>}, {@code <SpringGeneralCollectionGroup>},
 * {@code <StudentRecordMaintenanceGroup>}, and {@code <TSDLGroup>}.
 *
 * <p>Uses {@link XMLStreamWriter} over UTF-8 and strips illegal XML 1.0 control characters so untrusted student names,
 * course titles, or local identifiers can never break XML well-formedness or inject elements.
 * Pure-SPI implementation with zero external dependencies beyond {@code hydrogen-spi} and the JDK.
 */
final class CepiMsdsXmlWriter {

    private static final String XSI_NAMESPACE = "http://www.w3.org/2001/XMLSchema-instance";
    private static final String SCHEMA_VERSION_MAJOR = "2026";
    private static final String SCHEMA_VERSION_MINOR = "2027";
    private static final String SUBMITTING_SYSTEM_NAME = "HydrogenSIS";
    private static final String SUBMITTING_SYSTEM_VERSION = "1.0";

    private static final String COLLECTION_ID_FALL_GENERAL = "262";
    private static final String COLLECTION_ID_SPRING_GENERAL = "263";
    private static final String COLLECTION_ID_EOY_GENERAL = "264";
    private static final String COLLECTION_ID_SRM = "265";
    private static final String COLLECTION_ID_TSDL = "271";

    private CepiMsdsXmlWriter() {}

    static byte[] writeGeneralCollection(
            String collectionCode,
            String cycleLabel,
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            List<CountDayEligibilityResult> eligibilities) {
        return writeGeneralCollection(collectionCode, cycleLabel, header, students, eligibilities, Map.of());
    }

    static byte[] writeGeneralCollection(
            String collectionCode,
            String cycleLabel,
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            List<CountDayEligibilityResult> eligibilities,
            Map<Long, SpecialEducationMsdsDetail> spedDetailsByStudentId) {
        Map<Long, SpecialEducationMsdsDetail> safeSpedDetails = spedDetailsByStudentId == null
                ? Map.of()
                : spedDetailsByStudentId;
        String rootTag;
        String recordTag;
        String collectionId;
        if (MichiganMsdsReportingPack.COLLECTION_SPRING_GENERAL.equals(collectionCode)
                || "Spring".equalsIgnoreCase(cycleLabel)) {
            rootTag = "SpringGeneralCollectionGroup";
            recordTag = "SpringGeneralCollection";
            collectionId = COLLECTION_ID_SPRING_GENERAL;
        } else if ("EOY".equalsIgnoreCase(cycleLabel)) {
            rootTag = "EOYGeneralCollectionGroup";
            recordTag = "EOYGeneralCollection";
            collectionId = COLLECTION_ID_EOY_GENERAL;
        } else {
            rootTag = "FallGeneralCollectionGroup";
            recordTag = "FallGeneralCollection";
            collectionId = COLLECTION_ID_FALL_GENERAL;
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        try {
            XMLStreamWriter xml = newWriter(out);
            startGroupRoot(xml, rootTag, collectionId, null, header);
            writeMsdsSubmittingEntity(xml, header);

            for (int i = 0; i < students.size(); i++) {
                StudentSubmissionRecord s = students.get(i);
                CountDayEligibilityResult elig = eligibilities.get(i);
                openBlock(xml, 1, recordTag);

                writePersonalCore(xml, 2, s.stateStudentId(), s.sisId(), s.lastName(), s.firstName(),
                        s.middleName(), s.birthDate(), s.gender());
                writePersonalDemographics(xml, 2);
                writeEmptyContacts(xml, 2);
                writeSchoolDemographics(xml, 2, header.stateDistrictCode(), s.stateSchoolCode(),
                        s.gradeLevel(), s.enrollmentRole());
                writeEnrollment(xml, 2, header.stateDistrictCode(), s, null, elig);
                writeMembership(xml, 2, elig.claimedFte(), s.fte(), s.enrollmentRole());
                writeAttendance(xml, 2, s);
                writeProgramElements(xml, 2, s);
                writeSpecialEducation(xml, 2, s.hasActiveIep(), safeSpedDetails.get(s.studentId()));

                closeBlock(xml, 1);
            }

            endRoot(xml);
            return out.toByteArray();
        } catch (XMLStreamException ex) {
            throw new IllegalStateException("Failed to serialize Michigan CEPI MSDS General Collection XML.", ex);
        }
    }

    static byte[] writeSrmCollection(
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students) {
        return writeSrmCollection(header, students, Map.of());
    }

    static byte[] writeSrmCollection(
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            Map<Long, SpecialEducationMsdsDetail> spedDetailsByStudentId) {
        Map<Long, SpecialEducationMsdsDetail> safeSpedDetails = spedDetailsByStudentId == null
                ? Map.of()
                : spedDetailsByStudentId;
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        try {
            XMLStreamWriter xml = newWriter(out);
            startGroupRoot(xml, "StudentRecordMaintenanceGroup", COLLECTION_ID_SRM, null, header);
            writeMsdsSubmittingEntity(xml, header);

            for (StudentSubmissionRecord s : students) {
                openBlock(xml, 1, "StudentRecordMaintenance");
                LocalDate asOf = s.exitDate() != null
                        ? s.exitDate()
                        : (header.countDate() != null ? header.countDate() : s.entryDate());

                writePersonalCore(xml, 2, s.stateStudentId(), s.sisId(), s.lastName(), s.firstName(),
                        s.middleName(), s.birthDate(), s.gender());
                writePersonalDemographics(xml, 2);
                writeEmptyContacts(xml, 2);
                writeSchoolDemographics(xml, 2, header.stateDistrictCode(), s.stateSchoolCode(),
                        s.gradeLevel(), s.enrollmentRole());
                writeEnrollment(xml, 2, header.stateDistrictCode(), s, asOf, null);
                BigDecimal activeFte = s.exitDate() != null ? BigDecimal.ZERO : s.fte();
                writeMembership(xml, 2, activeFte, s.fte(), s.enrollmentRole());
                writeProgramElements(xml, 2, s);
                writeSpecialEducation(xml, 2, s.hasActiveIep(), safeSpedDetails.get(s.studentId()));

                closeBlock(xml, 1);
            }

            endRoot(xml);
            return out.toByteArray();
        } catch (XMLStreamException ex) {
            throw new IllegalStateException("Failed to serialize Michigan CEPI MSDS SRM XML.", ex);
        }
    }

    static byte[] writeTsdlCollection(
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            List<CourseLinkRecord> courseLinks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        try {
            XMLStreamWriter xml = newWriter(out);
            startGroupRoot(xml, "TSDLGroup", COLLECTION_ID_TSDL, "Annual", header);
            writeTsdlSubmittingEntity(xml, header);

            for (CourseLinkRecord link : courseLinks) {
                openBlock(xml, 1, "TSDL");
                writeLeaf(xml, 2, "UIC", link.stateStudentId().trim());
                writeLeaf(xml, 2, "PIC", link.teacherStateStaffId().trim());
                writeLeaf(xml, 2, "OperatingDistrictNumber", header.stateDistrictCode().trim());
                String operatingBuilding = link.stateSchoolCode().trim();
                writeLeaf(xml, 2, "SchoolFacilityNumber", operatingBuilding);
                String hostBuilding = link.hostStateSchoolCode() != null && !link.hostStateSchoolCode().isBlank()
                        ? link.hostStateSchoolCode().trim()
                        : null;
                if (hostBuilding != null) {
                    writeLeaf(xml, 2, "HostSchoolFacilityNumber", hostBuilding);
                }
                String sced = link.scedCode().trim();
                writeLeaf(xml, 2, "SCEDCourseCode", sced);
                writeLeaf(xml, 2, "SubjectAreaCode", sced.substring(0, 2));
                writeLeaf(xml, 2, "LocalCourseId", link.courseCode().trim());
                String title = link.courseTitle() != null && !link.courseTitle().isBlank()
                        ? link.courseTitle().trim()
                        : link.courseCode().trim();
                writeLeaf(xml, 2, "LocalCourseTitle", title);
                writeLeaf(xml, 2, "CompletionStatus", normalizeCompletionStatus(link.completionStatus()));
                writeLeaf(xml, 2, "CreditsAttempted", formatDecimal(link.creditsAttempted()));
                writeLeaf(xml, 2, "CreditsEarned", formatDecimal(link.creditsEarned()));
                writeOptionalLeaf(xml, 2, "CourseGrade", link.gradeEarned());
                writeLeaf(xml, 2, "DualEnrollment", Boolean.toString(link.dualEnrollment()));
                writeLeaf(xml, 2, "VirtualDelivery", Boolean.toString(link.virtualDelivery()));
                writeLeaf(xml, 2, "CTE", Boolean.toString(hostBuilding != null));
                closeBlock(xml, 1);
            }

            endRoot(xml);
            return out.toByteArray();
        } catch (XMLStreamException ex) {
            throw new IllegalStateException("Failed to serialize Michigan CEPI TSDL XML.", ex);
        }
    }

    private static XMLStreamWriter newWriter(ByteArrayOutputStream out) throws XMLStreamException {
        XMLOutputFactory factory = XMLOutputFactory.newDefaultFactory();
        return factory.createXMLStreamWriter(out, StandardCharsets.UTF_8.name());
    }

    private static void startGroupRoot(
            XMLStreamWriter xml,
            String rootTag,
            String collectionId,
            String collectionPeriod,
            DistrictSubmittingHeader header) throws XMLStreamException {
        xml.writeStartDocument(StandardCharsets.UTF_8.name(), "1.0");
        xml.writeCharacters("\n");
        xml.writeStartElement(rootTag);
        xml.writeNamespace("xsi", XSI_NAMESPACE);
        xml.writeAttribute("SchemaVersionMajor", SCHEMA_VERSION_MAJOR);
        xml.writeAttribute("SchemaVersionMinor", SCHEMA_VERSION_MINOR);
        xml.writeAttribute("CollectionId", collectionId);
        xml.writeAttribute("SubmittingSystemName", SUBMITTING_SYSTEM_NAME);
        xml.writeAttribute("SubmittingSystemVersion", SUBMITTING_SYSTEM_VERSION);
        if (collectionPeriod != null && !collectionPeriod.isBlank()) {
            xml.writeAttribute("CollectionPeriod", sanitizeXmlText(collectionPeriod));
        }
        xml.writeAttribute("SchoolYear", sanitizeXmlText(header.schoolYearLabel().trim()));
        if (header.countDate() != null) {
            xml.writeAttribute("SubmissionDate", header.countDate().toString());
        }
    }

    private static void endRoot(XMLStreamWriter xml) throws XMLStreamException {
        xml.writeCharacters("\n");
        xml.writeEndElement();
        xml.writeCharacters("\n");
        xml.writeEndDocument();
        xml.flush();
        xml.close();
    }

    private static void writeMsdsSubmittingEntity(
            XMLStreamWriter xml,
            DistrictSubmittingHeader header) throws XMLStreamException {
        openBlock(xml, 1, "SubmittingEntity");
        String entityType = header.submittingEntityType() != null && !header.submittingEntityType().isBlank()
                ? header.submittingEntityType().trim()
                : "D";
        writeLeaf(xml, 2, "SubmittingEntityTypeCode", entityType);
        writeLeaf(xml, 2, "SubmittingEntityCode", header.stateDistrictCode().trim());
        writeOptionalLeaf(xml, 2, "SubmittingEntityName", header.districtName());
        if (header.countDate() != null) {
            writeLeaf(xml, 2, "CountDate", header.countDate().toString());
        }
        closeBlock(xml, 1);
    }

    private static void writeTsdlSubmittingEntity(
            XMLStreamWriter xml,
            DistrictSubmittingHeader header) throws XMLStreamException {
        openBlock(xml, 1, "SubmittingEntity");
        writeLeaf(xml, 2, "SubmittingEntityCode", header.stateDistrictCode().trim());
        closeBlock(xml, 1);
    }

    private static void writePersonalCore(
            XMLStreamWriter xml,
            int depth,
            String uic,
            String sisId,
            String lastName,
            String firstName,
            String middleName,
            LocalDate birthDate,
            String gender) throws XMLStreamException {
        openBlock(xml, depth, "PersonalCore");
        writeLeaf(xml, depth + 1, "UIC", uic.trim());
        writeOptionalLeaf(xml, depth + 1, "LocalStudentId", sisId);
        writeLeaf(xml, depth + 1, "LastName", lastName.trim());
        writeLeaf(xml, depth + 1, "FirstName", firstName.trim());
        writeOptionalLeaf(xml, depth + 1, "MiddleName", middleName);
        writeLeaf(xml, depth + 1, "DateOfBirth", birthDate.toString());
        writeLeaf(xml, depth + 1, "Gender", normalizeGender(gender));
        closeBlock(xml, depth);
    }

    private static void writePersonalDemographics(XMLStreamWriter xml, int depth) throws XMLStreamException {
        openBlock(xml, depth, "PersonalDemographics");
        writeLeaf(xml, depth + 1, "EthnicCode", "000000");
        writeLeaf(xml, depth + 1, "HispanicOrLatino", "false");
        closeBlock(xml, depth);
    }

    private static void writeEmptyContacts(XMLStreamWriter xml, int depth) throws XMLStreamException {
        openBlock(xml, depth, "Contacts");
        closeBlock(xml, depth);
    }

    private static void writeSchoolDemographics(
            XMLStreamWriter xml,
            int depth,
            String districtCode,
            String schoolCode,
            String gradeLevel,
            String enrollmentRole) throws XMLStreamException {
        openBlock(xml, depth, "SchoolDemographics");
        writeLeaf(xml, depth + 1, "OperatingDistrictNumber", districtCode.trim());
        writeLeaf(xml, depth + 1, "SchoolFacilityNumber", schoolCode.trim());
        writeLeaf(xml, depth + 1, "GradeOrSetting", normalizeGrade(gradeLevel));
        writeLeaf(xml, depth + 1, "EnrollmentRole",
                MichiganMsdsReportingPack.normalizeEnrollmentRole(enrollmentRole));
        closeBlock(xml, depth);
    }

    private static void writeEnrollment(
            XMLStreamWriter xml,
            int depth,
            String districtCode,
            StudentSubmissionRecord s,
            LocalDate asOfDate,
            CountDayEligibilityResult eligibility) throws XMLStreamException {
        openBlock(xml, depth, "Enrollment");
        writeLeaf(xml, depth + 1, "EnrollmentDate", s.entryDate().toString());
        String entryCode = s.entryCode() != null && !s.entryCode().isBlank() ? s.entryCode().trim() : "01";
        writeLeaf(xml, depth + 1, "EntryCode", entryCode);
        if (s.exitDate() != null) {
            writeLeaf(xml, depth + 1, "ExitDate", s.exitDate().toString());
        }
        writeOptionalLeaf(xml, depth + 1, "ExitStatus", s.exitCode());
        writeLeaf(xml, depth + 1, "StudentResidency", normalizeTwoDigits(s.residencyCode(), "14"));
        writeLeaf(xml, depth + 1, "ResidentLEANumber", districtCode.trim());
        if (asOfDate != null) {
            writeLeaf(xml, depth + 1, "AsOfDate", asOfDate.toString());
        }
        if (eligibility != null) {
            writeLeaf(xml, depth + 1, "CountDayEligible", Boolean.toString(eligibility.eligible()));
            writeLeaf(xml, depth + 1, "CountDayRule", eligibility.ruleCode());
        }
        closeBlock(xml, depth);
    }

    private static void writeMembership(
            XMLStreamWriter xml,
            int depth,
            BigDecimal claimedFte,
            BigDecimal enrolledFte,
            String enrollmentRole) throws XMLStreamException {
        openBlock(xml, depth, "Membership");
        writeLeaf(xml, depth + 1, "GeneralEducationFTE", formatDecimal(claimedFte));
        boolean nonpublicSharedTime = "shared_time_nonpublic".equals(
                MichiganMsdsReportingPack.normalizeEnrollmentRole(enrollmentRole));
        writeLeaf(xml, depth + 1, "NonpublicSharedTime", Boolean.toString(nonpublicSharedTime));
        writeLeaf(xml, depth + 1, "EnrolledFTE", formatDecimal(enrolledFte));
        closeBlock(xml, depth);
    }

    private static void writeAttendance(
            XMLStreamWriter xml,
            int depth,
            StudentSubmissionRecord s) throws XMLStreamException {
        openBlock(xml, depth, "Attendance");
        writeLeaf(xml, depth + 1, "DaysAttended", Integer.toString(s.daysPresentOnCountDay()));
        writeLeaf(xml, depth + 1, "DaysPossible", Integer.toString(s.totalScheduledDays()));
        writeLeaf(xml, depth + 1, "PresentOnCountDay", Boolean.toString(s.presentOnCountDay()));
        writeLeaf(xml, depth + 1, "ExcusedAbsencesAfterCountDay", Integer.toString(s.excusedAbsencesAfterCountDay()));
        writeLeaf(xml, depth + 1, "UnexcusedAbsencesAfterCountDay", Integer.toString(s.unexcusedAbsencesAfterCountDay()));
        closeBlock(xml, depth);
    }

    private static void writeProgramElements(
            XMLStreamWriter xml,
            int depth,
            StudentSubmissionRecord s) throws XMLStreamException {
        if (s.economicallyDisadvantaged()) {
            openBlock(xml, depth, "SNE");
            writeLeaf(xml, depth + 1, "EligibilityCode", "F");
            closeBlock(xml, depth);
        }
        if (s.englishLearner()) {
            openBlock(xml, depth, "LEP");
            writeLeaf(xml, depth + 1, "EnglishLearner", "true");
            closeBlock(xml, depth);
        }
        if (s.homeless()) {
            openBlock(xml, depth, "HomelessDemographics");
            writeLeaf(xml, depth + 1, "Homeless", "true");
            writeLeaf(xml, depth + 1, "UnaccompaniedYouth", "false");
            closeBlock(xml, depth);
        }
    }

    private static void writeSpecialEducation(
            XMLStreamWriter xml,
            int depth,
            boolean hasActiveIep,
            SpecialEducationMsdsDetail detail) throws XMLStreamException {
        openBlock(xml, depth, "SpecialEducation");
        if (detail == null) {
            writeLeaf(xml, depth + 1, "Eligible", Boolean.toString(hasActiveIep));
            writeLeaf(xml, depth + 1, "Participating", Boolean.toString(hasActiveIep));
            writeLeaf(xml, depth + 1, "InitialIEP", hasActiveIep ? "ActiveIEP" : "None");
            closeBlock(xml, depth);
            return;
        }

        boolean participating = hasActiveIep || detail.specialEdExitDate() == null;
        writeLeaf(xml, depth + 1, "Eligible", Boolean.toString(participating));
        writeLeaf(xml, depth + 1, "Participating", Boolean.toString(participating));
        writeLeaf(xml, depth + 1, "InitialIEP", participating ? "ActiveIEP" : "ExitedIEP");
        writeOptionalLeaf(xml, depth + 1, "PrimaryDisability", resolveCepiDisabilityCode(detail.primaryDisabilityCode()));
        for (String sec : detail.secondaryDisabilityCodes()) {
            writeOptionalLeaf(xml, depth + 1, "SecondaryDisability", resolveCepiDisabilityCode(sec));
        }
        writeOptionalLeaf(xml, depth + 1, "ProgramServiceCode", detail.primaryProgramServiceCode());
        writeOptionalLeaf(xml, depth + 1, "EducationalSetting", resolveCepiLreCode(detail.lreSettingCode()));
        writeOptionalLeaf(xml, depth + 1, "PrimaryProgramService", detail.primaryProgramServiceCode());
        if (detail.initialIepDate() != null) {
            writeLeaf(xml, depth + 1, "InitialIEPDate", detail.initialIepDate().toString());
        }
        if (detail.planReviewDate() != null) {
            writeLeaf(xml, depth + 1, "PlanReviewDate", detail.planReviewDate().toString());
        }
        writeLeaf(xml, depth + 1, "SpecializedTransportation", Boolean.toString(detail.specializedTransportation()));
        if (detail.specialEdExitDate() != null) {
            writeLeaf(xml, depth + 1, "SpecialEdExitDate", detail.specialEdExitDate().toString());
        }
        writeOptionalLeaf(xml, depth + 1, "SpecialEdExitReason", detail.specialEdExitCode());
        closeBlock(xml, depth);
    }

    private static String resolveCepiDisabilityCode(String rawCode) {
        if (rawCode == null || rawCode.isBlank()) {
            return null;
        }
        return MichiganSpecialProgramsPack.INSTANCE.findDisabilityCategory(rawCode)
                .map(DisabilityCategorySpec::stateMsdsCode)
                .orElse(rawCode.trim());
    }

    private static String resolveCepiLreCode(String rawCode) {
        if (rawCode == null || rawCode.isBlank()) {
            return null;
        }
        return MichiganSpecialProgramsPack.INSTANCE.findLreSetting(rawCode)
                .map(LreSettingSpec::stateMsdsCode)
                .orElse(rawCode.trim());
    }

    private static String normalizeGender(String raw) {
        if (raw == null || raw.isBlank()) {
            return "X";
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return ("M".equals(upper) || "F".equals(upper) || "X".equals(upper)) ? upper : "X";
    }

    private static String normalizeGrade(String raw) {
        if (raw == null || raw.isBlank()) {
            return "00";
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "K", "KG", "KINDERGARTEN", "0", "00", "DK", "Y5" -> "00";
            case "PK", "PREK", "PRE-K", "EC", "ECSE", "GSRP", "30" -> "30";
            case "1", "01" -> "01";
            case "2", "02" -> "02";
            case "3", "03" -> "03";
            case "4", "04" -> "04";
            case "5", "05" -> "05";
            case "6", "06" -> "06";
            case "7", "07" -> "07";
            case "8", "08" -> "08";
            case "9", "09" -> "09";
            default -> upper;
        };
    }

    private static String normalizeTwoDigits(String raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String trimmed = raw.trim();
        if (trimmed.length() == 2
                && trimmed.charAt(0) >= '0' && trimmed.charAt(0) <= '9'
                && trimmed.charAt(1) >= '0' && trimmed.charAt(1) <= '9') {
            return trimmed;
        }
        return fallback;
    }

    private static String normalizeCompletionStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return "I";
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "IP", "IN" -> "I";
            case "NC", "FA" -> "CF";
            case "WD" -> "WE";
            case "TR" -> "TO";
            default -> upper;
        };
    }

    private static void openBlock(XMLStreamWriter xml, int depth, String tagName) throws XMLStreamException {
        indent(xml, depth);
        xml.writeStartElement(tagName);
    }

    private static void closeBlock(XMLStreamWriter xml, int depth) throws XMLStreamException {
        indent(xml, depth);
        xml.writeEndElement();
    }

    private static void writeOptionalLeaf(
            XMLStreamWriter xml,
            int depth,
            String tagName,
            String value) throws XMLStreamException {
        if (value != null && !value.isBlank()) {
            writeLeaf(xml, depth, tagName, value.trim());
        }
    }

    private static void writeLeaf(
            XMLStreamWriter xml,
            int depth,
            String tagName,
            String value) throws XMLStreamException {
        indent(xml, depth);
        xml.writeStartElement(tagName);
        xml.writeCharacters(sanitizeXmlText(value));
        xml.writeEndElement();
    }

    private static void indent(XMLStreamWriter xml, int depth) throws XMLStreamException {
        xml.writeCharacters("\n" + "  ".repeat(depth));
    }

    private static String formatDecimal(BigDecimal value) {
        if (value == null) {
            return "0.00";
        }
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    static String sanitizeXmlText(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0x09
                    || cp == 0x0A
                    || cp == 0x0D
                    || (cp >= 0x20 && cp <= 0xD7FF)
                    || (cp >= 0xE000 && cp <= 0xFFFD)
                    || (cp >= 0x10000 && cp <= 0x10FFFF)) {
                sb.appendCodePoint(cp);
            }
        }
        return sb.toString();
    }
}
