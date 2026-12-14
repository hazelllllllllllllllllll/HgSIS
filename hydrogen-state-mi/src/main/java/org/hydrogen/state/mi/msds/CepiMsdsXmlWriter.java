package org.hydrogen.state.mi.msds;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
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
 * Package-private StAX writer for Michigan CEPI MSDS XML payloads ({@code <SDSCollection>}).
 *
 * <p>Uses {@link XMLStreamWriter} over UTF-8 and strips illegal XML 1.0 control characters so untrusted student names,
 * course titles, or local identifiers can never break XML well-formedness or inject elements.
 */
final class CepiMsdsXmlWriter {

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
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        try {
            XMLStreamWriter xml = newWriter(out);
            startRoot(xml, collectionCode, cycleLabel + "General", header);
            writeSubmittingEntity(xml, header);

            for (int i = 0; i < students.size(); i++) {
                StudentSubmissionRecord s = students.get(i);
                CountDayEligibilityResult elig = eligibilities.get(i);
                openBlock(xml, 1, "GeneralCollection");
                xml.writeAttribute("Cycle", sanitizeXmlText(cycleLabel));

                writePersonalCore(xml, 2, s.stateStudentId(), s.sisId(), s.lastName(), s.firstName(),
                        s.middleName(), s.birthDate(), s.gender());
                writeSchoolDemographics(xml, 2, header.stateDistrictCode(), s.stateSchoolCode(),
                        s.sisId(), s.gradeLevel(), s.residencyCode(), s.enrollmentRole());
                writeEnrollment(xml, 2, s, elig);
                writeGeneralEducationFte(xml, 2, s.fte(), elig.claimedFte());
                writeAttendance(xml, 2, s);
                writeSpecialEducation(xml, 2, s.hasActiveIep(), safeSpedDetails.get(s.studentId()));
                writeProgramParticipation(xml, 2, s);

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
            startRoot(xml, MichiganMsdsReportingPack.COLLECTION_SRM, "SRM", header);
            writeSubmittingEntity(xml, header);

            for (StudentSubmissionRecord s : students) {
                openBlock(xml, 1, "StudentRecordMaintenance");
                LocalDate asOf = s.exitDate() != null
                        ? s.exitDate()
                        : (header.countDate() != null ? header.countDate() : s.entryDate());
                writeLeaf(xml, 2, "AsOfDate", asOf.toString());

                writePersonalCore(xml, 2, s.stateStudentId(), s.sisId(), s.lastName(), s.firstName(),
                        s.middleName(), s.birthDate(), s.gender());
                writeSchoolDemographics(xml, 2, header.stateDistrictCode(), s.stateSchoolCode(),
                        s.sisId(), s.gradeLevel(), s.residencyCode(), s.enrollmentRole());
                writeEnrollment(xml, 2, s, null);
                BigDecimal activeFte = s.exitDate() != null ? BigDecimal.ZERO : s.fte();
                writeGeneralEducationFte(xml, 2, s.fte(), activeFte);
                writeSpecialEducation(xml, 2, s.hasActiveIep(), safeSpedDetails.get(s.studentId()));
                writeProgramParticipation(xml, 2, s);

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
        Map<Long, StudentSubmissionRecord> studentsById = new LinkedHashMap<>();
        for (StudentSubmissionRecord s : students) {
            if (s != null) {
                studentsById.putIfAbsent(s.studentId(), s);
            }
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        try {
            XMLStreamWriter xml = newWriter(out);
            startRoot(xml, MichiganMsdsReportingPack.COLLECTION_TSDL, "TSDL", header);
            writeSubmittingEntity(xml, header);

            for (CourseLinkRecord link : courseLinks) {
                StudentSubmissionRecord matched = studentsById.get(link.studentId());
                openBlock(xml, 1, "TeacherStudentDataLink");

                openBlock(xml, 2, "PersonalCore");
                writeLeaf(xml, 3, "UIC", link.stateStudentId().trim());
                if (matched != null) {
                    writeOptionalLeaf(xml, 3, "LocalStudentId", matched.sisId());
                    writeOptionalLeaf(xml, 3, "LastName", matched.lastName());
                    writeOptionalLeaf(xml, 3, "FirstName", matched.firstName());
                    if (matched.birthDate() != null) {
                        writeLeaf(xml, 3, "DateOfBirth", matched.birthDate().toString());
                    }
                    writeOptionalLeaf(xml, 3, "Gender", matched.gender());
                }
                closeBlock(xml, 2);

                openBlock(xml, 2, "SchoolDemographics");
                writeLeaf(xml, 3, "OperatingDistrictNumber", header.stateDistrictCode().trim());
                String operatingBuilding = link.stateSchoolCode().trim();
                writeLeaf(xml, 3, "SchoolFacilityNumber", operatingBuilding);
                String hostBuilding = link.hostStateSchoolCode() != null && !link.hostStateSchoolCode().isBlank()
                        ? link.hostStateSchoolCode().trim()
                        : null;
                if (hostBuilding != null) {
                    writeLeaf(xml, 3, "HostSchoolFacilityNumber", hostBuilding);
                }
                writeLeaf(xml, 3, "EffectiveInstructionalBuilding", hostBuilding != null ? hostBuilding : operatingBuilding);
                closeBlock(xml, 2);

                openBlock(xml, 2, "StudentCourse");
                String sced = link.scedCode().trim();
                writeLeaf(xml, 3, "SubjectAreaCode", sced.substring(0, 2));
                writeLeaf(xml, 3, "CourseIdentifier", sced.substring(2, 5));
                writeLeaf(xml, 3, "SCEDCourseCode", sced);
                writeLeaf(xml, 3, "LocalCourseId", link.courseCode().trim());
                String title = link.courseTitle() != null && !link.courseTitle().isBlank()
                        ? link.courseTitle().trim()
                        : link.courseCode().trim();
                writeLeaf(xml, 3, "LocalCourseTitle", title);
                writeLeaf(xml, 3, "PIC", link.teacherStateStaffId().trim());
                writeLeaf(xml, 3, "CompletionStatus", link.completionStatus().trim());
                writeLeaf(xml, 3, "CreditsAttempted", formatDecimal(link.creditsAttempted()));
                writeLeaf(xml, 3, "CreditsGranted", formatDecimal(link.creditsEarned()));
                writeOptionalLeaf(xml, 3, "AcademicGrade", link.gradeEarned());
                writeLeaf(xml, 3, "DualEnrollment", Boolean.toString(link.dualEnrollment()));
                writeLeaf(xml, 3, "VirtualDelivery", Boolean.toString(link.virtualDelivery()));
                closeBlock(xml, 2);

                closeBlock(xml, 1);
            }

            endRoot(xml);
            return out.toByteArray();
        } catch (XMLStreamException ex) {
            throw new IllegalStateException("Failed to serialize Michigan CEPI MSDS TSDL XML.", ex);
        }
    }

    private static XMLStreamWriter newWriter(ByteArrayOutputStream out) throws XMLStreamException {
        XMLOutputFactory factory = XMLOutputFactory.newDefaultFactory();
        return factory.createXMLStreamWriter(out, StandardCharsets.UTF_8.name());
    }

    private static void startRoot(
            XMLStreamWriter xml,
            String collectionCode,
            String collectionName,
            DistrictSubmittingHeader header) throws XMLStreamException {
        xml.writeStartDocument(StandardCharsets.UTF_8.name(), "1.0");
        xml.writeCharacters("\n");
        xml.writeStartElement("SDSCollection");
        xml.writeAttribute("CollectionCode", sanitizeXmlText(collectionCode));
        xml.writeAttribute("CollectionName", sanitizeXmlText(collectionName));
        xml.writeAttribute("SchoolYear", sanitizeXmlText(header.schoolYearLabel().trim()));
        xml.writeAttribute("SchemaSystem", "MI-CEPI-MSDS");
    }

    private static void endRoot(XMLStreamWriter xml) throws XMLStreamException {
        xml.writeCharacters("\n");
        xml.writeEndElement();
        xml.writeCharacters("\n");
        xml.writeEndDocument();
        xml.flush();
        xml.close();
    }

    private static void writeSubmittingEntity(
            XMLStreamWriter xml,
            DistrictSubmittingHeader header) throws XMLStreamException {
        openBlock(xml, 1, "SubmittingEntity");
        String entityType = header.submittingEntityType() != null && !header.submittingEntityType().isBlank()
                ? header.submittingEntityType().trim()
                : "District";
        writeLeaf(xml, 2, "EntityTypeCode", entityType);
        writeLeaf(xml, 2, "EntityCode", header.stateDistrictCode().trim());
        writeOptionalLeaf(xml, 2, "EntityName", header.districtName());
        writeLeaf(xml, 2, "SchoolYear", header.schoolYearLabel().trim());
        if (header.countDate() != null) {
            writeLeaf(xml, 2, "CountDate", header.countDate().toString());
        }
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
        String resolvedGender = gender != null && !gender.isBlank() ? gender.trim() : "U";
        writeLeaf(xml, depth + 1, "Gender", resolvedGender);
        closeBlock(xml, depth);
    }

    private static void writeSchoolDemographics(
            XMLStreamWriter xml,
            int depth,
            String districtCode,
            String schoolCode,
            String sisId,
            String gradeLevel,
            String residencyCode,
            String enrollmentRole) throws XMLStreamException {
        openBlock(xml, depth, "SchoolDemographics");
        writeLeaf(xml, depth + 1, "OperatingDistrictNumber", districtCode.trim());
        writeLeaf(xml, depth + 1, "SchoolFacilityNumber", schoolCode.trim());
        writeOptionalLeaf(xml, depth + 1, "StudentIdNumber", sisId);
        writeLeaf(xml, depth + 1, "GradeOrSetting",
                gradeLevel != null && !gradeLevel.isBlank() ? gradeLevel.trim() : "00");
        writeLeaf(xml, depth + 1, "StudentResidency",
                residencyCode != null && !residencyCode.isBlank() ? residencyCode.trim() : "14");
        writeLeaf(xml, depth + 1, "EnrollmentRole",
                MichiganMsdsReportingPack.normalizeEnrollmentRole(enrollmentRole));
        closeBlock(xml, depth);
    }

    private static void writeEnrollment(
            XMLStreamWriter xml,
            int depth,
            StudentSubmissionRecord s,
            CountDayEligibilityResult eligibility) throws XMLStreamException {
        openBlock(xml, depth, "Enrollment");
        writeLeaf(xml, depth + 1, "EnrollmentDate", s.entryDate().toString());
        writeOptionalLeaf(xml, depth + 1, "EntryCode", s.entryCode());
        if (s.exitDate() != null) {
            writeLeaf(xml, depth + 1, "ExitDate", s.exitDate().toString());
        }
        writeOptionalLeaf(xml, depth + 1, "ExitCode", s.exitCode());
        if (eligibility != null) {
            writeLeaf(xml, depth + 1, "CountDayEligible", Boolean.toString(eligibility.eligible()));
            writeLeaf(xml, depth + 1, "CountDayRule", eligibility.ruleCode());
        }
        closeBlock(xml, depth);
    }

    private static void writeGeneralEducationFte(
            XMLStreamWriter xml,
            int depth,
            BigDecimal enrolledFte,
            BigDecimal claimedFte) throws XMLStreamException {
        openBlock(xml, depth, "GeneralEducationFTE");
        writeLeaf(xml, depth + 1, "EnrolledFTE", formatDecimal(enrolledFte));
        writeLeaf(xml, depth + 1, "GeneralEdFTE", formatDecimal(claimedFte));
        closeBlock(xml, depth);
    }

    private static void writeAttendance(
            XMLStreamWriter xml,
            int depth,
            StudentSubmissionRecord s) throws XMLStreamException {
        openBlock(xml, depth, "Attendance");
        writeLeaf(xml, depth + 1, "DaysAttended", Integer.toString(s.daysPresentOnCountDay()));
        writeLeaf(xml, depth + 1, "TotalPossibleAttendance", Integer.toString(s.totalScheduledDays()));
        writeLeaf(xml, depth + 1, "PresentOnCountDay", Boolean.toString(s.presentOnCountDay()));
        writeLeaf(xml, depth + 1, "ExcusedAbsencesAfterCountDay", Integer.toString(s.excusedAbsencesAfterCountDay()));
        writeLeaf(xml, depth + 1, "UnexcusedAbsencesAfterCountDay", Integer.toString(s.unexcusedAbsencesAfterCountDay()));
        closeBlock(xml, depth);
    }

    private static void writeSpecialEducation(
            XMLStreamWriter xml,
            int depth,
            boolean hasActiveIep,
            SpecialEducationMsdsDetail detail) throws XMLStreamException {
        openBlock(xml, depth, "SpecialEducation");
        if (detail == null) {
            writeLeaf(xml, depth + 1, "Participating", Boolean.toString(hasActiveIep));
            writeLeaf(xml, depth + 1, "InitialIEP", hasActiveIep ? "ActiveIEP" : "None");
            closeBlock(xml, depth);
            return;
        }

        boolean participating = hasActiveIep || detail.specialEdExitDate() == null;
        writeLeaf(xml, depth + 1, "Participating", Boolean.toString(participating));
        writeLeaf(xml, depth + 1, "InitialIEP", participating ? "ActiveIEP" : "ExitedIEP");
        writeOptionalLeaf(xml, depth + 1, "PrimaryDisability", resolveCepiDisabilityCode(detail.primaryDisabilityCode()));
        for (String sec : detail.secondaryDisabilityCodes()) {
            writeOptionalLeaf(xml, depth + 1, "SecondaryDisability", resolveCepiDisabilityCode(sec));
        }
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

    private static void writeProgramParticipation(
            XMLStreamWriter xml,
            int depth,
            StudentSubmissionRecord s) throws XMLStreamException {
        openBlock(xml, depth, "ProgramParticipation");
        writeLeaf(xml, depth + 1, "EnglishLearner", Boolean.toString(s.englishLearner()));
        writeLeaf(xml, depth + 1, "Homeless", Boolean.toString(s.homeless()));
        writeLeaf(xml, depth + 1, "EconomicallyDisadvantaged", Boolean.toString(s.economicallyDisadvantaged()));
        closeBlock(xml, depth);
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
