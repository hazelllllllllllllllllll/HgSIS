package org.hydrogen.cepi.mi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import org.hydrogen.cepi.mi.eem.EemEntity;
import org.hydrogen.cepi.mi.eem.EemEntityStatus;
import org.hydrogen.cepi.mi.eem.EemEntityType;
import org.hydrogen.cepi.mi.eem.EemValidator;
import org.hydrogen.cepi.mi.msds.MsdsCollectionType;
import org.hydrogen.cepi.mi.msds.MsdsStudentRecord;
import org.hydrogen.cepi.mi.msds.MsdsSubmission;
import org.hydrogen.cepi.mi.msds.MsdsXmlGenerator;
import org.hydrogen.cepi.mi.rep.RepStaffRecord;
import org.hydrogen.cepi.mi.rep.RepSubmission;
import org.hydrogen.cepi.mi.rep.RepXmlGenerator;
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
                        EemEntityType.DISTRICT, EemEntityStatus.ACTIVE, "PK", "12"),
                new EemEntity(DISTRICT, HIGH_SCHOOL, "Lee M. Thurston High School",
                        EemEntityType.BUILDING, EemEntityStatus.ACTIVE, "09", "12"),
                new EemEntity(DISTRICT, SHARED_TIME_SITE, "Redford Shared-Time Academy",
                        EemEntityType.SHARED_TIME_SITE, EemEntityStatus.ACTIVE, "KG", "12"),
                new EemEntity(DISTRICT, CLOSED_BUILDING, "Closed Elementary",
                        EemEntityType.BUILDING, EemEntityStatus.CLOSED, "KG", "05"),
                new EemEntity(OTHER_DISTRICT, null, "Detroit Public Schools Community District",
                        EemEntityType.DISTRICT, EemEntityStatus.ACTIVE, "PK", "12"),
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
                "06",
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
                "1234567",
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
                false,
                false,
                "FY");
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
                "MI-PRO-99481");
    }

    // ---- MSDS Generation & Structural Verification -----------------------------------------------------

    @Test
    void msdsGeneralCollectionGeneratesDeterministicValidXmlWithExactTags() throws Exception {
        MsdsSubmission submission = new MsdsSubmission(
                MsdsCollectionType.GENERAL_COLLECTION,
                "Fall",
                "2026-2027",
                DISTRICT,
                "D",
                LocalDate.of(2026, 10, 7),
                List.of(validStudent("1234567890", HIGH_SCHOOL, new BigDecimal("1.00"))));

        CepiValidationReport report = validator.validateMsds(submission, sampleEem());
        assertThat(report.valid()).isTrue();
        assertThat(report.errors()).isEmpty();
        assertThat(report.warnings()).isEmpty();

        byte[] firstBytes = validator.validateAndGenerateMsds(submission, sampleEem());
        byte[] secondBytes = validator.validateAndGenerateMsds(submission, sampleEem());
        assertThat(firstBytes).isEqualTo(secondBytes);

        String xml = new String(firstBytes, StandardCharsets.UTF_8);
        assertThat(xml)
                .startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .contains("<GeneralCollection ")
                .contains("<SubmittingEntity>")
                .contains("<SubmittingEntityCode>82110</SubmittingEntityCode>")
                .contains("<PersonalCore>")
                .contains("<UIC>1234567890</UIC>")
                .contains("<LastName>O&apos;Connor</LastName>")
                .contains("<SchoolDemographics>")
                .contains("<OperatingDistrictNumber>82110</OperatingDistrictNumber>")
                .contains("<SchoolFacilityNumber>01234</SchoolFacilityNumber>")
                .contains("<GradeOrSetting>10</GradeOrSetting>")
                .contains("<Enrollment>")
                .contains("<Membership>")
                .contains("<FTE>1.00</FTE>")
                .contains("<Attendance>")
                .contains("<DaysAttended>172.50</DaysAttended>")
                .contains("<AttendancePercent>95.83</AttendancePercent>")
                .contains("<SpecialEducation>")
                .contains("<PrimaryDisability>10</PrimaryDisability>")
                .contains("<ProgramIndicators>");

        Document doc = CepiXmlVerifier.parseSecurely(firstBytes);
        assertThat(doc.getDocumentElement().getTagName()).isEqualTo("GeneralCollection");
        assertThat(textOf(doc, "UIC")).isEqualTo("1234567890");
        assertThat(textOf(doc, "LastName")).isEqualTo("O'Connor");
        assertThat(textOf(doc, "FTE")).isEqualTo("1.00");
        assertThat(textOf(doc, "DaysPossible")).isEqualTo("180.00");
    }

    @Test
    void msdsSrmUsesStudentRecordMaintenanceRootElement() throws Exception {
        MsdsSubmission srm = new MsdsSubmission(
                MsdsCollectionType.STUDENT_RECORD_MAINTENANCE,
                "SRM",
                "2026-2027",
                DISTRICT,
                "D",
                LocalDate.of(2026, 11, 15),
                List.of(validStudent("1234567890", HIGH_SCHOOL, new BigDecimal("1.00"))));

        byte[] bytes = validator.validateAndGenerateMsds(srm, sampleEem());
        Document doc = CepiXmlVerifier.parseSecurely(bytes);
        assertThat(doc.getDocumentElement().getTagName()).isEqualTo("StudentRecordMaintenance");
        assertThat(doc.getDocumentElement().getAttribute("CollectionType")).isEqualTo("STUDENT_RECORD_MAINTENANCE");
    }

    // ---- TSDL & REP Generation -------------------------------------------------------------------------

    @Test
    void tsdlGeneratesValidXmlWithExactTagsAndCredits() throws Exception {
        TsdlSubmission submission = new TsdlSubmission(
                "2026-2027",
                "EOY",
                DISTRICT,
                LocalDate.of(2027, 6, 20),
                List.of(validTsdlRecord("1234567890")));

        byte[] bytes = validator.validateAndGenerateTsdl(submission, sampleEem());
        Document doc = CepiXmlVerifier.parseSecurely(bytes);
        assertThat(doc.getDocumentElement().getTagName()).isEqualTo("TSDLCollection");
        assertThat(textOf(doc, "UIC")).isEqualTo("1234567890");
        assertThat(textOf(doc, "PIC")).isEqualTo("1234567");
        assertThat(textOf(doc, "SCEDCourseCode")).isEqualTo("02052");
        assertThat(textOf(doc, "SubjectAreaCode")).isEqualTo("02");
        assertThat(textOf(doc, "CompletionStatus")).isEqualTo("CP");
        assertThat(textOf(doc, "CreditsAttempted")).isEqualTo("1.00");
        assertThat(textOf(doc, "CreditsEarned")).isEqualTo("1.00");
        assertThat(textOf(doc, "DualEnrollment")).isEqualTo("false");
        assertThat(textOf(doc, "VirtualDelivery")).isEqualTo("false");
        assertThat(textOf(doc, "CTE")).isEqualTo("false");
    }

    @Test
    void repGeneratesValidXmlWithExactTagsAndAssignmentFte() throws Exception {
        RepSubmission submission = new RepSubmission(
                "2026-2027",
                "Fall",
                DISTRICT,
                LocalDate.of(2026, 12, 1),
                List.of(
                        validRepRecord("1234567", "00010", new BigDecimal("0.60")),
                        validRepRecord("1234567", "00015", new BigDecimal("0.40"))));

        byte[] bytes = validator.validateAndGenerateRep(submission, sampleEem());
        Document doc = CepiXmlVerifier.parseSecurely(bytes);
        assertThat(doc.getDocumentElement().getTagName()).isEqualTo("REPCollection");
        NodeList records = doc.getElementsByTagName("PersonnelRecord");
        assertThat(records.getLength()).isEqualTo(2);
        assertThat(textOf(doc, "PIC")).isEqualTo("1234567");
        assertThat(textOf(doc, "AssignmentCode")).isEqualTo("00010");
        assertThat(textOf(doc, "FTE")).isEqualTo("0.60");
        assertThat(textOf(doc, "CertificationStatus")).isEqualTo("CERTIFIED");
    }

    // ---- EEM Cross-Check Tests -------------------------------------------------------------------------

    @Test
    void eemRejectsUnknownClosedAndMismatchedBuildingsAndWarnsOnGradeOutOfRange() {
        MsdsStudentRecord closedBuildingStudent = validStudent("1111111111", CLOSED_BUILDING, new BigDecimal("1.00"));
        MsdsStudentRecord unknownBuildingStudent = validStudent("2222222222", "54321", new BigDecimal("1.00"));
        MsdsStudentRecord wrongDistrictBuilding = validStudent("3333333333", OTHER_DISTRICT_BUILDING, new BigDecimal("1.00"));

        MsdsSubmission submission = new MsdsSubmission(
                MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", DISTRICT, "D",
                LocalDate.of(2026, 10, 7),
                List.of(closedBuildingStudent, unknownBuildingStudent, wrongDistrictBuilding));

        CepiValidationReport report = validator.validateMsds(submission, sampleEem());
        assertThat(report.valid()).isFalse();
        assertThat(report.hasErrorCode("EEM_ENTITY_INACTIVE")).isTrue();
        assertThat(report.hasErrorCode("EEM_ENTITY_NOT_FOUND")).isTrue();
        assertThat(report.hasErrorCode("EEM_DISTRICT_BUILDING_MISMATCH")).isTrue();

        // Grade 05 at 09-12 high school triggers warning (still valid)
        MsdsStudentRecord elementaryAtHighSchool = new MsdsStudentRecord(
                "4444444444", "S-4", "Sam", null, "Rivera", null,
                LocalDate.of(2016, 4, 1), "M", DISTRICT, HIGH_SCHOOL, "05",
                LocalDate.of(2026, 9, 1), "01", null, null, "06",
                new BigDecimal("1.00"), false, null, null, null,
                false, null, null, false, "N", false, null);
        CepiValidationReport gradeWarnReport = validator.validateMsds(
                new MsdsSubmission(MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", DISTRICT, "D",
                        LocalDate.of(2026, 10, 7), List.of(elementaryAtHighSchool)),
                sampleEem());
        assertThat(gradeWarnReport.valid()).isTrue();
        assertThat(gradeWarnReport.hasWarningCode("EEM_GRADE_OUT_OF_RANGE")).isTrue();
    }

    @Test
    void eemCrossCheckAlsoAppliesToTsdlAndRep() {
        TsdlSubmission badTsdl = new TsdlSubmission(
                "2026-2027", "EOY", DISTRICT, LocalDate.of(2027, 6, 15),
                List.of(new TsdlCourseRecord(
                        "1234567890", "1234567", DISTRICT, CLOSED_BUILDING,
                        "02052", "02", "ALG1", "Algebra", "CP",
                        BigDecimal.ONE, BigDecimal.ONE, "A", false, false, false, "FY")));
        assertThat(validator.validateTsdl(badTsdl, sampleEem()).hasErrorCode("EEM_ENTITY_INACTIVE")).isTrue();

        RepSubmission badRep = new RepSubmission(
                "2026-2027", "Fall", DISTRICT, LocalDate.of(2026, 12, 1),
                List.of(new RepStaffRecord(
                        "1234567", "Alex", null, "Kim", null, LocalDate.of(1980, 1, 1),
                        DISTRICT, "99998", "00010", BigDecimal.ONE, "CERTIFIED", null)));
        assertThat(validator.validateRep(badRep, sampleEem()).hasErrorCode("EEM_ENTITY_NOT_FOUND")).isTrue();
    }

    // ---- Business-Rule Validation Tests ----------------------------------------------------------------

    @Test
    void msdsDetectsDuplicateUicInSameBuildingAndTotalFteExceedingOneAcrossBuildings() {
        // Duplicate UIC in same building
        MsdsSubmission dupSameBuilding = new MsdsSubmission(
                MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", DISTRICT, "D",
                LocalDate.of(2026, 10, 7),
                List.of(
                        validStudent("1234567890", HIGH_SCHOOL, new BigDecimal("0.50")),
                        validStudent("1234567890", HIGH_SCHOOL, new BigDecimal("0.50"))));
        CepiValidationReport dupReport = validator.validateMsds(dupSameBuilding, sampleEem());
        assertThat(dupReport.valid()).isFalse();
        assertThat(dupReport.hasErrorCode("MSDS_DUPLICATE_UIC")).isTrue();

        // Split enrollment across two buildings totaling 1.00 -> valid with warning
        MsdsSubmission splitOk = new MsdsSubmission(
                MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", DISTRICT, "D",
                LocalDate.of(2026, 10, 7),
                List.of(
                        validStudent("1234567890", HIGH_SCHOOL, new BigDecimal("0.60")),
                        validStudent("1234567890", SHARED_TIME_SITE, new BigDecimal("0.40"))));
        CepiValidationReport splitOkReport = validator.validateMsds(splitOk, sampleEem());
        assertThat(splitOkReport.valid()).isTrue();
        assertThat(splitOkReport.hasWarningCode("MSDS_MULTIPLE_ENROLLMENTS_SAME_UIC")).isTrue();

        // Split enrollment across two buildings totaling 1.10 -> ERROR
        MsdsSubmission splitOver = new MsdsSubmission(
                MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", DISTRICT, "D",
                LocalDate.of(2026, 10, 7),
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
                LocalDate.of(2026, 9, 1), "01", null, null, "04",
                new BigDecimal("0.75"), true, null, null, null,
                false, null, null, false, "N", false, null);
        MsdsSubmission atCapSub = new MsdsSubmission(
                MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", DISTRICT, "D",
                LocalDate.of(2026, 10, 7), List.of(sharedTimeAtCap));
        assertThat(validator.validateMsds(atCapSub, sampleEem()).valid()).isTrue();

        MsdsStudentRecord sharedTimeOverCap = new MsdsStudentRecord(
                "1234567890", "ST-1", "Taylor", null, "Reed", null,
                LocalDate.of(2012, 8, 2), "X", DISTRICT, SHARED_TIME_SITE, "08",
                LocalDate.of(2026, 9, 1), "01", null, null, "04",
                new BigDecimal("0.76"), true, null, null, null,
                false, null, null, false, "N", false, null);
        CepiValidationReport overCapReport = validator.validateMsds(
                new MsdsSubmission(MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", DISTRICT, "D",
                        LocalDate.of(2026, 10, 7), List.of(sharedTimeOverCap)),
                sampleEem());
        assertThat(overCapReport.valid()).isFalse();
        assertThat(overCapReport.hasErrorCode("MSDS_NONPUBLIC_FTE_EXCEEDS_CAP")).isTrue();

        MsdsStudentRecord zeroFte = validStudent("9876543210", HIGH_SCHOOL, BigDecimal.ZERO);
        CepiValidationReport zeroFteReport = validator.validateMsds(
                new MsdsSubmission(MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", DISTRICT, "D",
                        LocalDate.of(2026, 10, 7), List.of(zeroFte)),
                sampleEem());
        assertThat(zeroFteReport.valid()).isFalse();
        assertThat(zeroFteReport.hasErrorCode("MSDS_FTE_OUT_OF_BOUNDS")).isTrue();
    }

    @Test
    void msdsRejectsBadDatesMissingExitCodeBadUicAndInvalidGrade() {
        MsdsStudentRecord broken = new MsdsStudentRecord(
                "12345", // invalid UIC (not 10 digits)
                "S-BAD",
                "Casey", null, "Brooks", null,
                LocalDate.of(2011, 2, 10), "M",
                DISTRICT, HIGH_SCHOOL, "13", // invalid grade code
                LocalDate.of(2026, 9, 10), "01",
                LocalDate.of(2026, 9, 1), // exitDate before entryDate
                null, // missing exitCode when exited
                "06",
                new BigDecimal("1.00"), false, null, null, null,
                false, null, null, false, "N", false, null);

        CepiValidationReport report = validator.validateMsds(
                new MsdsSubmission(MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", DISTRICT, "D",
                        LocalDate.of(2026, 10, 7), List.of(broken)),
                sampleEem());

        assertThat(report.valid()).isFalse();
        assertThat(report.hasErrorCode("MSDS_INVALID_UIC")).isTrue();
        assertThat(report.hasErrorCode("MSDS_INVALID_GRADE")).isTrue();
        assertThat(report.hasErrorCode("MSDS_EXIT_BEFORE_ENTRY")).isTrue();
        assertThat(report.hasErrorCode("MSDS_EXIT_CODE_REQUIRED")).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PK", "KG", "01", "02", "03", "04", "05", "06", "07", "08", "09", "10", "11", "12", "14", "20"})
    void allMichiganCepiGradeCodesAreAccepted(String grade) {
        MsdsStudentRecord student = new MsdsStudentRecord(
                "1234567890", "S-G", "Jamie", null, "Lee", null,
                LocalDate.of(2010, 1, 1), "F", DISTRICT, HIGH_SCHOOL, grade,
                LocalDate.of(2026, 9, 1), "01", null, null, "06",
                new BigDecimal("1.00"), false, null, null, null,
                false, null, null, false, "N", false, null);
        CepiValidationReport report = validator.validateMsds(
                new MsdsSubmission(MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", DISTRICT, "D",
                        LocalDate.of(2026, 10, 7), List.of(student)));
        assertThat(report.valid()).as("grade %s should be valid", grade).isTrue();
    }

    @Test
    void tsdlRejectsBadScedBadPicInvalidStatusAndEarnedExceedingAttempted() {
        TsdlCourseRecord bad = new TsdlCourseRecord(
                "1234567890",
                "12A", // bad PIC
                DISTRICT,
                HIGH_SCHOOL,
                "0205", // 4 digits instead of 5
                "99", // subject area mismatch
                "ALG1",
                "Algebra I",
                "ZZ", // invalid completion status
                new BigDecimal("0.50"),
                new BigDecimal("1.00"), // earned > attempted
                "A",
                false,
                false,
                false,
                "S1");
        CepiValidationReport report = validator.validateTsdl(
                new TsdlSubmission("2026-2027", "EOY", DISTRICT, LocalDate.of(2027, 6, 15), List.of(bad)),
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
                "2026-2027", "Fall", DISTRICT, LocalDate.of(2026, 12, 1),
                List.of(
                        validRepRecord("1234567", "00010", new BigDecimal("0.70")),
                        validRepRecord("1234567", "00015", new BigDecimal("0.50"))));
        CepiValidationReport overReport = validator.validateRep(overFte, sampleEem());
        assertThat(overReport.valid()).isFalse();
        assertThat(overReport.hasErrorCode("REP_TOTAL_FTE_EXCEEDS_MAX")).isTrue();

        RepSubmission dupAssignment = new RepSubmission(
                "2026-2027", "Fall", DISTRICT, LocalDate.of(2026, 12, 1),
                List.of(
                        validRepRecord("1234567", "00010", new BigDecimal("0.40")),
                        validRepRecord("1234567", "00010", new BigDecimal("0.40"))));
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
                LocalDate.of(2026, 9, 1), "01", null, null, "06",
                new BigDecimal("1.00"), false, null, null, null,
                false, null, null, false, "N", false, null);

        MsdsSubmission submission = new MsdsSubmission(
                MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", DISTRICT, "D",
                LocalDate.of(2026, 10, 7), List.of(hostileStudent));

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
                <GeneralCollection>
                  <SubmittingEntity>
                    <SubmittingEntityCode>&xxe;</SubmittingEntityCode>
                  </SubmittingEntity>
                </GeneralCollection>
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
                MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", "BAD", "D",
                LocalDate.of(2026, 10, 7),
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
                "2026-2027", "EOY", DISTRICT, LocalDate.of(2027, 6, 15),
                List.of(validTsdlRecord("1234567890")));
        assertThat(new TsdlXmlGenerator().generateBytes(tsdl))
                .isEqualTo(validator.validateAndGenerateTsdl(tsdl, sampleEem()));

        RepSubmission rep = new RepSubmission(
                "2026-2027", "Fall", DISTRICT, LocalDate.of(2026, 12, 1),
                List.of(validRepRecord("1234567", "00010", new BigDecimal("1.00"))));
        assertThat(new RepXmlGenerator().generateBytes(rep))
                .isEqualTo(validator.validateAndGenerateRep(rep, sampleEem()));

        MsdsSubmission msds = new MsdsSubmission(
                MsdsCollectionType.END_OF_YEAR, "EOY", "2026-2027", DISTRICT, "D",
                LocalDate.of(2027, 6, 30),
                List.of(validStudent("1234567890", HIGH_SCHOOL, new BigDecimal("1.00"))));
        assertThat(new MsdsXmlGenerator().generateBytes(msds))
                .isEqualTo(validator.validateAndGenerateMsds(msds, sampleEem()));
    }

    @Test
    void validationExceptionNeverLeaksRawPiiAndRejectsExtremeBigDecimalScale() {
        MsdsStudentRecord badStudent = new MsdsStudentRecord(
                "12345-SECRET-UIC", "S-1", "SecretFirst", null, "SecretLast", null,
                LocalDate.of(2050, 1, 1), "BADGENDER", DISTRICT, HIGH_SCHOOL, "10",
                LocalDate.of(2026, 9, 1), "01", null, null, "06",
                new BigDecimal("1e99999999"), false, null, null, null,
                false, null, null, false, "N", false, null);

        MsdsSubmission sub = new MsdsSubmission(
                MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", DISTRICT, "D",
                LocalDate.of(2026, 10, 7), List.of(badStudent));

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
                LocalDate.of(2026, 9, 1), "01", null, null, "06",
                new BigDecimal("1.00"), false, null, null, null,
                false, null, null, false, "N", false, null);

        MsdsSubmission sub = new MsdsSubmission(
                MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", " " + DISTRICT + " ", "D",
                LocalDate.of(2026, 10, 7), List.of(padded));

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
