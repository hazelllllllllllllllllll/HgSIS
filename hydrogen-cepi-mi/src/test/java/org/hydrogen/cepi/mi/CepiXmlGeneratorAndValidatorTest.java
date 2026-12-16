package org.hydrogen.cepi.mi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import org.hydrogen.cepi.mi.cteis.CteisExporter;
import org.hydrogen.cepi.mi.cteis.CteisRecord;
import org.hydrogen.cepi.mi.cteis.CteisSubmission;
import org.hydrogen.cepi.mi.eem.EemEntity;
import org.hydrogen.cepi.mi.eem.EemEntityStatus;
import org.hydrogen.cepi.mi.eem.EemEntityType;
import org.hydrogen.cepi.mi.eem.EemValidator;
import org.hydrogen.cepi.mi.msds.MsdsCollectionType;
import org.hydrogen.cepi.mi.msds.MsdsDisciplineIncident;
import org.hydrogen.cepi.mi.msds.MsdsStudentRecord;
import org.hydrogen.cepi.mi.msds.MsdsSubmission;
import org.hydrogen.cepi.mi.msds.MsdsXmlGenerator;
import org.hydrogen.cepi.mi.rep.RepStaffRecord;
import org.hydrogen.cepi.mi.rep.RepSubmission;
import org.hydrogen.cepi.mi.rep.RepTabFileExporter;
import org.hydrogen.cepi.mi.rep.RepXmlGenerator;
import org.hydrogen.cepi.mi.tsdl.TsdlCompletionStatus;
import org.hydrogen.cepi.mi.tsdl.TsdlCourseRecord;
import org.hydrogen.cepi.mi.tsdl.TsdlSubmission;
import org.hydrogen.cepi.mi.tsdl.TsdlXmlGenerator;
import org.hydrogen.cepi.mi.validation.CepiSubmissionValidator;
import org.hydrogen.cepi.mi.validation.CepiValidationException;
import org.hydrogen.cepi.mi.validation.CepiValidationReport;
import org.hydrogen.cepi.mi.xml.CepiXmlVerifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXParseException;

class CepiXmlGeneratorAndValidatorTest {

    private static final String DISTRICT = "82110";
    private static final String HIGH_SCHOOL = "01234";
    private static final String SHARED_TIME_SITE = "05678";
    private static final String CLOSED_BUILDING = "09999";
    private static final String OTHER_DISTRICT = "82015";
    private static final String OTHER_DISTRICT_BUILDING = "07777";

    private final CepiSubmissionValidator validator = new CepiSubmissionValidator();

    private static EemValidator sampleEem() {
        return new EemValidator(List.of(
                new EemEntity(DISTRICT, null, "South Redford School District",
                        EemEntityType.DISTRICT, EemEntityStatus.ACTIVE, "30", "12"),
                new EemEntity(DISTRICT, HIGH_SCHOOL, "Lee M. Thurston High School",
                        EemEntityType.BUILDING, EemEntityStatus.ACTIVE, "09", "12"),
                new EemEntity(DISTRICT, SHARED_TIME_SITE, "Redford Shared-Time Academy",
                        EemEntityType.SHARED_TIME_SITE, EemEntityStatus.ACTIVE, "00", "12"),
                new EemEntity(DISTRICT, CLOSED_BUILDING, "Closed Elementary",
                        EemEntityType.BUILDING, EemEntityStatus.CLOSED, "00", "05"),
                new EemEntity(OTHER_DISTRICT, null, "Detroit Public Schools Community District",
                        EemEntityType.DISTRICT, EemEntityStatus.ACTIVE, "30", "12"),
                new EemEntity(OTHER_DISTRICT, OTHER_DISTRICT_BUILDING, "Cass Technical High School",
                        EemEntityType.BUILDING, EemEntityStatus.ACTIVE, "09", "12")));
    }

    private static MsdsStudentRecord validStudent(String uic, String building, BigDecimal fte) {
        return new MsdsStudentRecord(
                uic,
                "STU-1001",
                "Jordan",
                "Marie",
                "O'Connor",
                "Jr",
                LocalDate.of(2011, 5, 14),
                "F",
                DISTRICT,
                building,
                "10",
                LocalDate.of(2026, 9, 1),
                "01",
                null,
                null,
                null, // defaults to "14" Resident
                fte,
                false,
                new BigDecimal("172.50"),
                new BigDecimal("180.00"),
                new BigDecimal("95.83"),
                true,
                "10",
                "194",
                false,
                "N",
                false,
                null);
    }

    private static TsdlCourseRecord validTsdlRecord(String uic) {
        return new TsdlCourseRecord(
                uic,
                "123456",
                DISTRICT,
                HIGH_SCHOOL,
                "02052",
                "02",
                "ALG1-101",
                "Algebra I",
                "CP",
                new BigDecimal("1.00"),
                new BigDecimal("1.00"),
                "A",
                false,
                true,
                true,
                "FY",
                "11.0201",
                "54321");
    }

    private static RepStaffRecord validRepRecord(String pic, String assignmentCode, BigDecimal fte) {
        return new RepStaffRecord(
                pic,
                "Elena",
                "R",
                "Vance",
                null,
                LocalDate.of(1985, 3, 22),
                DISTRICT,
                HIGH_SCHOOL,
                assignmentCode,
                fte,
                "CERTIFIED",
                "MI-PRO-99481",
                "EX",
                "09-12",
                "Effective",
                "0011");
    }

    // ---- MSDS Generation, 2025-2026 Official Elements & XSD Verification -------------------------------

    @Test
    void msdsFallGeneralGeneratesDeterministicXsdValidXmlWithDefaultResident14() throws Exception {
        MsdsSubmission submission = new MsdsSubmission(
                MsdsCollectionType.FALL_GENERAL,
                "Fall",
                "2025-2026",
                DISTRICT,
                "D",
                LocalDate.of(2025, 10, 1),
                List.of(validStudent("1234567890", HIGH_SCHOOL, new BigDecimal("1.00"))));

        CepiValidationReport report = validator.validateMsds(submission, sampleEem());
        assertThat(report.valid()).isTrue();
        assertThat(report.errors()).isEmpty();
        assertThat(report.warnings()).isEmpty();

        byte[] firstBytes = validator.validateAndGenerateMsds(submission, sampleEem());
        byte[] secondBytes = validator.validateAndGenerateMsds(submission, sampleEem());
        assertThat(firstBytes).isEqualTo(secondBytes);

        // Explicitly verify bundled 2025-2026 MSDS XSD validation passes cleanly.
        assertThat(CepiXmlVerifier.verifyAgainstXsd(firstBytes, CepiCollectionFamily.MSDS)).isEmpty();

        String xml = new String(firstBytes, StandardCharsets.UTF_8);
        assertThat(xml)
                .startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .contains("<FallGeneralCollectionGroup ")
                .contains("xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"")
                .contains("SchemaVersionMajor=\"2025\"")
                .contains("SchemaVersionMinor=\"2026\"")
                .contains("CollectionId=\"262\"")
                .contains("SubmittingSystemName=\"HydrogenSIS\"")
                .contains("SubmittingSystemVersion=\"1.0\"")
                .contains("<FallGeneralCollection>")
                .contains("<SubmittingEntity>")
                .contains("<SubmittingEntityCode>82110</SubmittingEntityCode>")
                .contains("<PersonalCore>")
                .contains("<UIC>1234567890</UIC>")
                .contains("<LastName>O&apos;Connor</LastName>")
                .contains("<PersonalDemographics>")
                .contains("<Contacts>")
                .contains("<SchoolDemographics>")
                .contains("<OperatingDistrictNumber>82110</OperatingDistrictNumber>")
                .contains("<SchoolFacilityNumber>01234</SchoolFacilityNumber>")
                .contains("<GradeOrSetting>10</GradeOrSetting>")
                .contains("<Enrollment>")
                .contains("<StudentResidency>14</StudentResidency>")
                .contains("<ResidentLEANumber>82110</ResidentLEANumber>")
                .contains("<Membership>")
                .contains("<GeneralEducationFTE>1.00</GeneralEducationFTE>")
                .contains("<Attendance>")
                .contains("<DaysAttended>172.50</DaysAttended>")
                .contains("<AttendancePercent>95.83</AttendancePercent>")
                .contains("<SNE>")
                .contains("<EligibilityCode>N</EligibilityCode>")
                .contains("<SpecialEducation>")
                .contains("<PrimaryDisability>10</PrimaryDisability>")
                .contains("<ProgramServiceCode>194</ProgramServiceCode>");

        Document doc = CepiXmlVerifier.parseSecurely(firstBytes);
        assertThat(doc.getDocumentElement().getTagName()).isEqualTo("FallGeneralCollectionGroup");
        assertThat(textOf(doc, "UIC")).isEqualTo("1234567890");
        assertThat(textOf(doc, "LastName")).isEqualTo("O'Connor");
        assertThat(textOf(doc, "StudentResidency")).isEqualTo("14");
        assertThat(textOf(doc, "GeneralEducationFTE")).isEqualTo("1.00");
        assertThat(textOf(doc, "DaysPossible")).isEqualTo("180.00");
    }

    @Test
    void msdsAllCollectionVariantsEmitOfficialRootAndRecordTagsAndPassXsd() throws Exception {
        MsdsStudentRecord richStudent = new MsdsStudentRecord(
                "1234567890", "STU-RICH", "Maya", "L", "Vargas", null,
                LocalDate.of(2016, 4, 10), "F", DISTRICT, SHARED_TIME_SITE, "00",
                LocalDate.of(2025, 9, 2), "10", null, null, "14",
                new BigDecimal("1.00"), false, null, null, null,
                true, "10", "194", true, "F", true, "11",
                DISTRICT, "000001", true,
                "Elena Vargas", "123 Oak St", "Redford", "MI", "48239", "313-555-0100", "elena@example.test",
                "110", null, null,
                "spa", "spa", LocalDate.of(2024, 9, 5), null, null, "title_iii_esl",
                false,
                List.of(new MsdsDisciplineIncident(
                        LocalDate.of(2025, 10, 12), "disruption", "in_school_suspension",
                        new BigDecimal("1.00"), false, false)),
                true, LocalDate.of(2025, 9, 20), "phonics", true,
                true, "iep_modification", LocalDate.of(2025, 9, 25),
                OTHER_DISTRICT, LocalDate.of(2025, 11, 4), LocalDate.of(2025, 11, 3),
                new BigDecimal("0.75"), true);

        for (MsdsCollectionType type : List.of(
                MsdsCollectionType.FALL_GENERAL,
                MsdsCollectionType.SPRING_GENERAL,
                MsdsCollectionType.EOY_GENERAL,
                MsdsCollectionType.SRM,
                MsdsCollectionType.EARLY_CHILDHOOD)) {
            MsdsSubmission sub = new MsdsSubmission(
                    type, type.name(), "2025-2026", DISTRICT, "D", LocalDate.of(2025, 11, 15),
                    List.of(richStudent));
            byte[] bytes = validator.validateAndGenerateMsds(sub, sampleEem());
            assertThat(CepiXmlVerifier.verifyAgainstXsd(bytes, CepiCollectionFamily.MSDS)).isEmpty();
            Document doc = CepiXmlVerifier.parseSecurely(bytes);
            assertThat(doc.getDocumentElement().getTagName()).isEqualTo(type.rootElementName());
            assertThat(doc.getElementsByTagName(type.recordElementName()).getLength()).isEqualTo(1);
        }
    }

    @Test
    void xsdValidationRejectsLegacyRootAndInvalidGradeOrCompletionCodes() {
        String legacyMsds = """
                <?xml version="1.0" encoding="UTF-8"?>
                <GeneralCollection>
                  <SubmittingEntity><SubmittingEntityCode>82110</SubmittingEntityCode></SubmittingEntity>
                </GeneralCollection>
                """;
        CepiValidationReport badMsds = validator.verifyXml(
                legacyMsds.getBytes(StandardCharsets.UTF_8), CepiCollectionFamily.MSDS);
        assertThat(badMsds.valid()).isFalse();
        assertThat(badMsds.hasErrorCode("XML_INVALID_ROOT")).isTrue();

        String badTsdlStatusXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <TSDLGroup xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                           SchemaVersionMajor="2025" SchemaVersionMinor="2026" CollectionId="271"
                           SubmittingSystemName="HydrogenSIS" SubmittingSystemVersion="1.0">
                  <SubmittingEntity><SubmittingEntityCode>82110</SubmittingEntityCode></SubmittingEntity>
                  <TSDL>
                    <UIC>1234567890</UIC>
                    <PIC>123456</PIC>
                    <OperatingDistrictNumber>82110</OperatingDistrictNumber>
                    <SchoolFacilityNumber>01234</SchoolFacilityNumber>
                    <SCEDCourseCode>02052</SCEDCourseCode>
                    <LocalCourseId>ALG1</LocalCourseId>
                    <CompletionStatus>FA</CompletionStatus>
                    <CreditsAttempted>1.00</CreditsAttempted>
                    <CreditsEarned>0.00</CreditsEarned>
                    <DualEnrollment>false</DualEnrollment>
                    <VirtualDelivery>false</VirtualDelivery>
                    <CTE>false</CTE>
                  </TSDL>
                </TSDLGroup>
                """;
        CepiValidationReport badTsdl = validator.verifyXml(
                badTsdlStatusXml.getBytes(StandardCharsets.UTF_8), CepiCollectionFamily.TSDL);
        assertThat(badTsdl.valid()).isFalse();
        assertThat(badTsdl.hasErrorCode("XML_XSD_VIOLATION")).isTrue();
    }

    // ---- Grade Code & TSDL Completion Code Normalization -----------------------------------------------

    @Test
    void gradeCodeNormalizationMapsKindergartenTo00AndEarlyChildhoodTo30() {
        assertThat(CepiGradeCodes.normalize("K")).isEqualTo("00");
        assertThat(CepiGradeCodes.normalize("KG")).isEqualTo("00");
        assertThat(CepiGradeCodes.normalize("00")).isEqualTo("00");
        assertThat(CepiGradeCodes.normalize("PK")).isEqualTo("30");
        assertThat(CepiGradeCodes.normalize("PRE-K")).isEqualTo("30");
        assertThat(CepiGradeCodes.normalize("EC")).isEqualTo("30");
        assertThat(CepiGradeCodes.normalize("30")).isEqualTo("30");
        assertThat(CepiGradeCodes.normalize("5")).isEqualTo("05");

        assertThat(CepiGradeCodes.isValid("00")).isTrue();
        assertThat(CepiGradeCodes.isValid("30")).isTrue();
        assertThat(CepiGradeCodes.isValid("KG")).isFalse();
        assertThat(CepiGradeCodes.isValid("PK")).isFalse();
    }

    @Test
    void tsdlCompletionCodesValidateOfficialSetAndMapLegacyTokens() {
        for (String code : List.of("AU", "CF", "CP", "CS", "I", "TO", "WE", "WP", "WF")) {
            assertThat(TsdlCompletionStatus.isValidCode(code)).as("code %s", code).isTrue();
        }
        for (String legacy : List.of("FA", "IN", "WD", "TR")) {
            assertThat(TsdlCompletionStatus.isValidCode(legacy)).as("legacy %s rejected", legacy).isFalse();
        }
        assertThat(TsdlCompletionStatus.fromLegacyToken("FA")).isEqualTo("CF");
        assertThat(TsdlCompletionStatus.fromLegacyToken("IN")).isEqualTo("I");
        assertThat(TsdlCompletionStatus.fromLegacyToken("WD")).isEqualTo("WE");
        assertThat(TsdlCompletionStatus.fromLegacyToken("TR")).isEqualTo("TO");
    }

    // ---- TSDL, REP (XML + Tab-Delimited) & CTEIS (XML + CSV) -------------------------------------------

    @Test
    void tsdlGeneratesXsdValidXmlWithVirtualDeliveryAndCteFields() throws Exception {
        TsdlSubmission submission = new TsdlSubmission(
                "2025-2026",
                "EOY",
                DISTRICT,
                LocalDate.of(2026, 6, 20),
                List.of(validTsdlRecord("1234567890")));

        byte[] bytes = validator.validateAndGenerateTsdl(submission, sampleEem());
        assertThat(CepiXmlVerifier.verifyAgainstXsd(bytes, CepiCollectionFamily.TSDL)).isEmpty();

        Document doc = CepiXmlVerifier.parseSecurely(bytes);
        assertThat(doc.getDocumentElement().getTagName()).isEqualTo("TSDLGroup");
        assertThat(doc.getDocumentElement().getAttribute("SchemaVersionMajor")).isEqualTo("2025");
        assertThat(doc.getDocumentElement().getAttribute("SchemaVersionMinor")).isEqualTo("2026");
        assertThat(doc.getElementsByTagName("TSDL").getLength()).isEqualTo(1);
        assertThat(textOf(doc, "UIC")).isEqualTo("1234567890");
        assertThat(textOf(doc, "PIC")).isEqualTo("123456");
        assertThat(textOf(doc, "SCEDCourseCode")).isEqualTo("02052");
        assertThat(textOf(doc, "SubjectAreaCode")).isEqualTo("02");
        assertThat(textOf(doc, "CompletionStatus")).isEqualTo("CP");
        assertThat(textOf(doc, "CreditsAttempted")).isEqualTo("1.00");
        assertThat(textOf(doc, "CreditsEarned")).isEqualTo("1.00");
        assertThat(textOf(doc, "VirtualDelivery")).isEqualTo("true");
        assertThat(textOf(doc, "CTE")).isEqualTo("true");
        assertThat(textOf(doc, "CTECipCode")).isEqualTo("11.0201");
        assertThat(textOf(doc, "CTEPSN")).isEqualTo("54321");
    }

    @Test
    void repGeneratesValidXmlAndTabDelimitedFlatFileWithSixDigitPic() throws Exception {
        RepSubmission submission = new RepSubmission(
                "2025-2026",
                "Fall",
                DISTRICT,
                LocalDate.of(2025, 12, 1),
                List.of(
                        validRepRecord("123456", "00010", new BigDecimal("0.60")),
                        validRepRecord("123456", "00015", new BigDecimal("0.40"))));

        byte[] bytes = validator.validateAndGenerateRep(submission, sampleEem());
        Document doc = CepiXmlVerifier.parseSecurely(bytes);
        assertThat(doc.getDocumentElement().getTagName()).isEqualTo("REPCollection");
        NodeList records = doc.getElementsByTagName("PersonnelRecord");
        assertThat(records.getLength()).isEqualTo(2);
        assertThat(textOf(doc, "PIC")).isEqualTo("123456");
        assertThat(textOf(doc, "AssignmentCode")).isEqualTo("00010");
        assertThat(textOf(doc, "FTE")).isEqualTo("0.60");
        assertThat(textOf(doc, "CertificationStatus")).isEqualTo("CERTIFIED");

        String tsv = new RepTabFileExporter().exportTabDelimited(submission);
        assertThat(tsv)
                .startsWith("SchoolYear\tCollectionPeriod\tOperatingDistrictCode\t")
                .contains("\t123456\tVance\tElena\t")
                .contains("\t00010\t0.60\tCERTIFIED\t")
                .contains("\t00015\t0.40\tCERTIFIED\t");

        RepSubmission badPicSub = new RepSubmission(
                "2025-2026", "EOY", DISTRICT, LocalDate.of(2026, 6, 15),
                List.of(validRepRecord("1234567", "00010", new BigDecimal("1.00"))));
        assertThatThrownBy(() -> new RepTabFileExporter().exportTabDelimited(badPicSub))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("6-digit");
    }

    @Test
    void cteisExporterGeneratesValidXmlAndCsvWithCipPsnUicAndPic() throws Exception {
        CteisSubmission submission = new CteisSubmission(
                "2025-2026",
                DISTRICT,
                LocalDate.of(2026, 6, 15),
                List.of(new CteisRecord(
                        "1234567890",
                        "482910",
                        DISTRICT,
                        HIGH_SCHOOL,
                        "11.0201",
                        "54321",
                        "concentrator",
                        "CTE-CS-1",
                        "Computer Programming",
                        "10152",
                        "CP",
                        new BigDecimal("1.00"),
                        "A",
                        "S1")));

        byte[] xmlBytes = validator.validateAndGenerateCteis(submission, sampleEem());
        Document doc = CepiXmlVerifier.parseSecurely(xmlBytes);
        assertThat(doc.getDocumentElement().getTagName()).isEqualTo("CTEISCollection");
        assertThat(textOf(doc, "UIC")).isEqualTo("1234567890");
        assertThat(textOf(doc, "PIC")).isEqualTo("482910");
        assertThat(textOf(doc, "CTECipCode")).isEqualTo("11.0201");
        assertThat(textOf(doc, "CTEPSN")).isEqualTo("54321");

        String csv = new CteisExporter().generateCsv(submission);
        assertThat(csv)
                .startsWith("SchoolYear,OperatingDistrictCode,BuildingCode,UIC,PIC,CTECipCode,CTEPSN")
                .contains("2025-2026,82110,01234,1234567890,482910,11.0201,54321,concentrator,CTE-CS-1");
    }

    // ---- EEM Cross-Check Tests -------------------------------------------------------------------------

    @Test
    void eemRejectsUnknownClosedAndMismatchedBuildingsAndWarnsOnGradeOutOfRange() {
        MsdsStudentRecord closedBuildingStudent = validStudent("1111111111", CLOSED_BUILDING, new BigDecimal("1.00"));
        MsdsStudentRecord unknownBuildingStudent = validStudent("2222222222", "54321", new BigDecimal("1.00"));
        MsdsStudentRecord wrongDistrictBuilding = validStudent("3333333333", OTHER_DISTRICT_BUILDING, new BigDecimal("1.00"));

        MsdsSubmission submission = new MsdsSubmission(
                MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", DISTRICT, "D",
                LocalDate.of(2025, 10, 1),
                List.of(closedBuildingStudent, unknownBuildingStudent, wrongDistrictBuilding));

        CepiValidationReport report = validator.validateMsds(submission, sampleEem());
        assertThat(report.valid()).isFalse();
        assertThat(report.hasErrorCode("EEM_ENTITY_INACTIVE")).isTrue();
        assertThat(report.hasErrorCode("EEM_ENTITY_NOT_FOUND")).isTrue();
        assertThat(report.hasErrorCode("EEM_DISTRICT_BUILDING_MISMATCH")).isTrue();

        MsdsStudentRecord elementaryAtHighSchool = new MsdsStudentRecord(
                "4444444444", "S-4", "Sam", null, "Rivera", null,
                LocalDate.of(2016, 4, 1), "M", DISTRICT, HIGH_SCHOOL, "05",
                LocalDate.of(2025, 9, 1), "01", null, null, "14",
                new BigDecimal("1.00"), false, null, null, null,
                false, null, null, false, "N", false, null);
        CepiValidationReport gradeWarnReport = validator.validateMsds(
                new MsdsSubmission(MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", DISTRICT, "D",
                        LocalDate.of(2025, 10, 1), List.of(elementaryAtHighSchool)),
                sampleEem());
        assertThat(gradeWarnReport.valid()).isTrue();
        assertThat(gradeWarnReport.hasWarningCode("EEM_GRADE_OUT_OF_RANGE")).isTrue();
    }

    @Test
    void eemCrossCheckAlsoAppliesToTsdlAndRep() {
        TsdlSubmission badTsdl = new TsdlSubmission(
                "2025-2026", "EOY", DISTRICT, LocalDate.of(2026, 6, 15),
                List.of(new TsdlCourseRecord(
                        "1234567890", "123456", DISTRICT, CLOSED_BUILDING,
                        "02052", "02", "ALG1", "Algebra", "CP",
                        BigDecimal.ONE, BigDecimal.ONE, "A", false, false, false, "FY")));
        assertThat(validator.validateTsdl(badTsdl, sampleEem()).hasErrorCode("EEM_ENTITY_INACTIVE")).isTrue();

        RepSubmission badRep = new RepSubmission(
                "2025-2026", "Fall", DISTRICT, LocalDate.of(2025, 12, 1),
                List.of(new RepStaffRecord(
                        "123456", "Alex", null, "Kim", null, LocalDate.of(1980, 1, 1),
                        DISTRICT, "99998", "00010", BigDecimal.ONE, "CERTIFIED", null)));
        assertThat(validator.validateRep(badRep, sampleEem()).hasErrorCode("EEM_ENTITY_NOT_FOUND")).isTrue();
    }

    // ---- Business-Rule Validation Tests ----------------------------------------------------------------

    @Test
    void msdsDetectsDuplicateUicInSameBuildingAndTotalFteExceedingOneAcrossBuildings() {
        MsdsSubmission dupSameBuilding = new MsdsSubmission(
                MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", DISTRICT, "D",
                LocalDate.of(2025, 10, 1),
                List.of(
                        validStudent("1234567890", HIGH_SCHOOL, new BigDecimal("0.50")),
                        validStudent("1234567890", HIGH_SCHOOL, new BigDecimal("0.50"))));
        CepiValidationReport dupReport = validator.validateMsds(dupSameBuilding, sampleEem());
        assertThat(dupReport.valid()).isFalse();
        assertThat(dupReport.hasErrorCode("MSDS_DUPLICATE_UIC")).isTrue();

        MsdsSubmission splitOk = new MsdsSubmission(
                MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", DISTRICT, "D",
                LocalDate.of(2025, 10, 1),
                List.of(
                        validStudent("1234567890", HIGH_SCHOOL, new BigDecimal("0.60")),
                        validStudent("1234567890", SHARED_TIME_SITE, new BigDecimal("0.40"))));
        CepiValidationReport splitOkReport = validator.validateMsds(splitOk, sampleEem());
        assertThat(splitOkReport.valid()).isTrue();
        assertThat(splitOkReport.hasWarningCode("MSDS_MULTIPLE_ENROLLMENTS_SAME_UIC")).isTrue();

        MsdsSubmission splitOver = new MsdsSubmission(
                MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", DISTRICT, "D",
                LocalDate.of(2025, 10, 1),
                List.of(
                        validStudent("1234567890", HIGH_SCHOOL, new BigDecimal("0.60")),
                        validStudent("1234567890", SHARED_TIME_SITE, new BigDecimal("0.50"))));
        CepiValidationReport splitOverReport = validator.validateMsds(splitOver, sampleEem());
        assertThat(splitOverReport.valid()).isFalse();
        assertThat(splitOverReport.hasErrorCode("MSDS_TOTAL_FTE_EXCEEDS_MAX")).isTrue();
    }

    @Test
    void msdsEnforcesNonpublicSharedTimeFteCapAt075AndZeroFteBounds() {
        MsdsStudentRecord sharedTimeAtCap = new MsdsStudentRecord(
                "1234567890", "ST-1", "Taylor", null, "Reed", null,
                LocalDate.of(2012, 8, 2), "X", DISTRICT, SHARED_TIME_SITE, "08",
                LocalDate.of(2025, 9, 1), "01", null, null, "04",
                new BigDecimal("0.75"), true, null, null, null,
                false, null, null, false, "N", false, null);
        MsdsSubmission atCapSub = new MsdsSubmission(
                MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", DISTRICT, "D",
                LocalDate.of(2025, 10, 1), List.of(sharedTimeAtCap));
        assertThat(validator.validateMsds(atCapSub, sampleEem()).valid()).isTrue();

        MsdsStudentRecord sharedTimeOverCap = new MsdsStudentRecord(
                "1234567890", "ST-1", "Taylor", null, "Reed", null,
                LocalDate.of(2012, 8, 2), "X", DISTRICT, SHARED_TIME_SITE, "08",
                LocalDate.of(2025, 9, 1), "01", null, null, "04",
                new BigDecimal("0.76"), true, null, null, null,
                false, null, null, false, "N", false, null);
        CepiValidationReport overCapReport = validator.validateMsds(
                new MsdsSubmission(MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", DISTRICT, "D",
                        LocalDate.of(2025, 10, 1), List.of(sharedTimeOverCap)),
                sampleEem());
        assertThat(overCapReport.valid()).isFalse();
        assertThat(overCapReport.hasErrorCode("MSDS_NONPUBLIC_FTE_EXCEEDS_CAP")).isTrue();

        MsdsStudentRecord zeroFte = validStudent("9876543210", HIGH_SCHOOL, BigDecimal.ZERO);
        CepiValidationReport zeroFteReport = validator.validateMsds(
                new MsdsSubmission(MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", DISTRICT, "D",
                        LocalDate.of(2025, 10, 1), List.of(zeroFte)),
                sampleEem());
        assertThat(zeroFteReport.valid()).isFalse();
        assertThat(zeroFteReport.hasErrorCode("MSDS_FTE_OUT_OF_BOUNDS")).isTrue();
    }

    @Test
    void msdsRejectsBadDatesMissingExitCodeBadUicAndInvalidGrade() {
        MsdsStudentRecord broken = new MsdsStudentRecord(
                "12345",
                "S-BAD",
                "Casey", null, "Brooks", null,
                LocalDate.of(2011, 2, 10), "M",
                DISTRICT, HIGH_SCHOOL, "KG", // raw KG rejected in 2025-2026 CEPI (must be 00)
                LocalDate.of(2025, 9, 10), "01",
                LocalDate.of(2025, 9, 1),
                null,
                "14",
                new BigDecimal("1.00"), false, null, null, null,
                false, null, null, false, "N", false, null);

        CepiValidationReport report = validator.validateMsds(
                new MsdsSubmission(MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", DISTRICT, "D",
                        LocalDate.of(2025, 10, 1), List.of(broken)),
                sampleEem());

        assertThat(report.valid()).isFalse();
        assertThat(report.hasErrorCode("MSDS_INVALID_UIC")).isTrue();
        assertThat(report.hasErrorCode("MSDS_INVALID_GRADE")).isTrue();
        assertThat(report.hasErrorCode("MSDS_EXIT_BEFORE_ENTRY")).isTrue();
        assertThat(report.hasErrorCode("MSDS_EXIT_CODE_REQUIRED")).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"00", "01", "02", "03", "04", "05", "06", "07", "08", "09", "10", "11", "12", "14", "20", "30"})
    void allMichiganCepi2025GradeCodesAreAcceptedAndPassXsd(String grade) {
        MsdsStudentRecord student = new MsdsStudentRecord(
                "1234567890", "S-G", "Jamie", null, "Lee", null,
                LocalDate.of(2010, 1, 1), "F", DISTRICT, HIGH_SCHOOL, grade,
                LocalDate.of(2025, 9, 1), "01", null, null, "14",
                new BigDecimal("1.00"), false, null, null, null,
                false, null, null, false, "N", false, null);
        MsdsSubmission sub = new MsdsSubmission(
                MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", DISTRICT, "D",
                LocalDate.of(2025, 10, 1), List.of(student));
        byte[] xml = validator.validateAndGenerateMsds(sub, null);
        assertThat(CepiXmlVerifier.verifyAgainstXsd(xml, CepiCollectionFamily.MSDS)).isEmpty();
    }

    @Test
    void tsdlRejectsBadScedBadPicInvalidStatusAndEarnedExceedingAttempted() {
        TsdlCourseRecord bad = new TsdlCourseRecord(
                "1234567890",
                "12A",
                DISTRICT,
                HIGH_SCHOOL,
                "0205",
                "99",
                "ALG1",
                "Algebra I",
                "FA", // legacy FA rejected (must be CF)
                new BigDecimal("0.50"),
                new BigDecimal("1.00"),
                "A",
                false,
                false,
                false,
                "S1");
        CepiValidationReport report = validator.validateTsdl(
                new TsdlSubmission("2025-2026", "EOY", DISTRICT, LocalDate.of(2026, 6, 15), List.of(bad)),
                sampleEem());
        assertThat(report.valid()).isFalse();
        assertThat(report.hasErrorCode("TSDL_INVALID_PIC")).isTrue();
        assertThat(report.hasErrorCode("TSDL_INVALID_SCED")).isTrue();
        assertThat(report.hasErrorCode("TSDL_INVALID_COMPLETION_STATUS")).isTrue();
        assertThat(report.hasErrorCode("TSDL_EARNED_EXCEEDS_ATTEMPTED")).isTrue();
    }

    @Test
    void repRejectsTotalFteExceedingOneAndDuplicateAssignment() {
        RepSubmission overFte = new RepSubmission(
                "2025-2026", "Fall", DISTRICT, LocalDate.of(2025, 12, 1),
                List.of(
                        validRepRecord("123456", "00010", new BigDecimal("0.70")),
                        validRepRecord("123456", "00015", new BigDecimal("0.50"))));
        CepiValidationReport overReport = validator.validateRep(overFte, sampleEem());
        assertThat(overReport.valid()).isFalse();
        assertThat(overReport.hasErrorCode("REP_TOTAL_FTE_EXCEEDS_MAX")).isTrue();

        RepSubmission dupAssignment = new RepSubmission(
                "2025-2026", "Fall", DISTRICT, LocalDate.of(2025, 12, 1),
                List.of(
                        validRepRecord("123456", "00010", new BigDecimal("0.40")),
                        validRepRecord("123456", "00010", new BigDecimal("0.40"))));
        CepiValidationReport dupReport = validator.validateRep(dupAssignment, sampleEem());
        assertThat(dupReport.valid()).isFalse();
        assertThat(dupReport.hasErrorCode("REP_DUPLICATE_ASSIGNMENT")).isTrue();
    }

    // ---- XML Injection, Control-Char Stripping & XXE Lockout Tests -------------------------------------

    @Test
    void xmlEscapingStripsIllegalControlCharsAndNeutralizesXmlInjection() throws Exception {
        String hostileFirst = "<script>alert('x')</script>&\u0000\u0007\u001F";
        String hostileLast = "O'Brien & \"Co\" <xml>\u000B\u000C";

        MsdsStudentRecord hostileStudent = new MsdsStudentRecord(
                "1234567890", "ID\u0000<1>", hostileFirst, null, hostileLast, null,
                LocalDate.of(2011, 5, 14), "M", DISTRICT, HIGH_SCHOOL, "10",
                LocalDate.of(2025, 9, 1), "01", null, null, "14",
                new BigDecimal("1.00"), false, null, null, null,
                false, null, null, false, "N", false, null);

        MsdsSubmission submission = new MsdsSubmission(
                MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", DISTRICT, "D",
                LocalDate.of(2025, 10, 1), List.of(hostileStudent));

        byte[] bytes = validator.validateAndGenerateMsds(submission, sampleEem());
        String rawXml = new String(bytes, StandardCharsets.UTF_8);

        assertThat(rawXml).doesNotContain("<script>");
        assertThat(rawXml).doesNotContain("\u0000");
        assertThat(rawXml).doesNotContain("\u0007");
        assertThat(rawXml).doesNotContain("\u000B");
        assertThat(rawXml).doesNotContain("\u000C");
        assertThat(rawXml).contains("&lt;script&gt;alert(&apos;x&apos;)&lt;/script&gt;&amp;");

        Document doc = CepiXmlVerifier.parseSecurely(bytes);
        assertThat(doc.getElementsByTagName("script").getLength()).isZero();
        assertThat(textOf(doc, "FirstName")).isEqualTo("<script>alert('x')</script>&");
        assertThat(textOf(doc, "LastName")).isEqualTo("O'Brien & \"Co\" <xml>");
    }

    @Test
    void xxeDoctypePayloadIsRejectedFailClosed() {
        String xxePayload = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE foo [
                  <!ENTITY xxe SYSTEM "file:///etc/passwd">
                ]>
                <FallGeneralCollectionGroup>
                  <SubmittingEntity>
                    <SubmittingEntityCode>&xxe;</SubmittingEntityCode>
                  </SubmittingEntity>
                </FallGeneralCollectionGroup>
                """;
        byte[] bytes = xxePayload.getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> CepiXmlVerifier.parseSecurely(bytes))
                .isInstanceOf(SAXParseException.class)
                .hasMessageContaining("DOCTYPE");

        CepiValidationReport xmlReport = validator.verifyXml(bytes, CepiCollectionFamily.MSDS);
        assertThat(xmlReport.valid()).isFalse();
        assertThat(xmlReport.hasErrorCode("XML_MALFORMED_OR_UNSAFE")).isTrue();
    }

    @Test
    void validateAndGenerateThrowsCepiValidationExceptionFailClosed() {
        MsdsSubmission invalid = new MsdsSubmission(
                MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", "BAD", "D",
                LocalDate.of(2025, 10, 1),
                List.of(validStudent("123", HIGH_SCHOOL, new BigDecimal("1.50"))));

        assertThatThrownBy(() -> validator.validateAndGenerateMsds(invalid, sampleEem()))
                .isInstanceOf(CepiValidationException.class)
                .satisfies(ex -> {
                    CepiValidationException cve = (CepiValidationException) ex;
                    assertThat(cve.report().valid()).isFalse();
                    assertThat(cve.report().hasErrorCode("CEPI_INVALID_SUBMITTING_ENTITY")).isTrue();
                    assertThat(cve.report().hasErrorCode("MSDS_INVALID_UIC")).isTrue();
                    assertThat(cve.report().hasErrorCode("MSDS_FTE_OUT_OF_BOUNDS")).isTrue();
                });
    }

    @Test
    void directGeneratorsProduceIdenticalOutputToValidatedGeneration() {
        TsdlSubmission tsdl = new TsdlSubmission(
                "2025-2026", "EOY", DISTRICT, LocalDate.of(2026, 6, 15),
                List.of(validTsdlRecord("1234567890")));
        assertThat(new TsdlXmlGenerator().generateBytes(tsdl))
                .isEqualTo(validator.validateAndGenerateTsdl(tsdl, sampleEem()));

        RepSubmission rep = new RepSubmission(
                "2025-2026", "Fall", DISTRICT, LocalDate.of(2025, 12, 1),
                List.of(validRepRecord("123456", "00010", new BigDecimal("1.00"))));
        assertThat(new RepXmlGenerator().generateBytes(rep))
                .isEqualTo(validator.validateAndGenerateRep(rep, sampleEem()));

        MsdsSubmission msds = new MsdsSubmission(
                MsdsCollectionType.EOY_GENERAL, "EOY", "2025-2026", DISTRICT, "D",
                LocalDate.of(2026, 6, 30),
                List.of(validStudent("1234567890", HIGH_SCHOOL, new BigDecimal("1.00"))));
        assertThat(new MsdsXmlGenerator().generateBytes(msds))
                .isEqualTo(validator.validateAndGenerateMsds(msds, sampleEem()));
    }

    @Test
    void validationExceptionNeverLeaksRawPiiAndRejectsExtremeBigDecimalScale() {
        MsdsStudentRecord badStudent = new MsdsStudentRecord(
                "12345-SECRET-UIC", "S-1", "SecretFirst", null, "SecretLast", null,
                LocalDate.of(2050, 1, 1), "BADGENDER", DISTRICT, HIGH_SCHOOL, "10",
                LocalDate.of(2025, 9, 1), "01", null, null, "14",
                new BigDecimal("1e99999999"), false, null, null, null,
                false, null, null, false, "N", false, null);

        MsdsSubmission sub = new MsdsSubmission(
                MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", DISTRICT, "D",
                LocalDate.of(2025, 10, 1), List.of(badStudent));

        assertThatThrownBy(() -> validator.validateAndGenerateMsds(sub, sampleEem()))
                .isInstanceOf(CepiValidationException.class)
                .satisfies(ex -> {
                    String msg = ex.getMessage();
                    assertThat(msg).doesNotContain("12345-SECRET-UIC");
                    assertThat(msg).doesNotContain("SecretFirst");
                    assertThat(msg).doesNotContain("SecretLast");
                    assertThat(msg).doesNotContain("2050-01-01");
                    assertThat(msg).doesNotContain("BADGENDER");
                    assertThat(((CepiValidationException) ex).report().hasErrorCode("MSDS_FTE_OUT_OF_BOUNDS")).isTrue();
                });
    }

    @Test
    void paddedIdentifiersAreNormalizedBeforeXmlEmission() throws Exception {
        MsdsStudentRecord padded = new MsdsStudentRecord(
                " 1234567890 ", "S-PAD", "Avery", null, "Stone", null,
                LocalDate.of(2011, 5, 14), "M", " " + DISTRICT + " ", " " + HIGH_SCHOOL + " ", "10",
                LocalDate.of(2025, 9, 1), "01", null, null, "14",
                new BigDecimal("1.00"), false, null, null, null,
                false, null, null, false, "N", false, null);

        MsdsSubmission sub = new MsdsSubmission(
                MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", " " + DISTRICT + " ", "D",
                LocalDate.of(2025, 10, 1), List.of(padded));

        byte[] xml = validator.validateAndGenerateMsds(sub, sampleEem());
        Document doc = CepiXmlVerifier.parseSecurely(xml);
        assertThat(textOf(doc, "UIC")).isEqualTo("1234567890");
        assertThat(textOf(doc, "SubmittingEntityCode")).isEqualTo(DISTRICT);
        assertThat(textOf(doc, "OperatingDistrictNumber")).isEqualTo(DISTRICT);
        assertThat(textOf(doc, "SchoolFacilityNumber")).isEqualTo(HIGH_SCHOOL);
    }

    private static String textOf(Document doc, String tagName) {
        NodeList nodes = doc.getElementsByTagName(tagName);
        assertThat(nodes.getLength()).as("element <%s>", tagName).isGreaterThan(0);
        Element first = (Element) nodes.item(0);
        return first.getTextContent();
    }
}
