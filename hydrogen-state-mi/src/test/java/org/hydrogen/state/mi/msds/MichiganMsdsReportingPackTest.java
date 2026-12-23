package org.hydrogen.state.mi.msds;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.hydrogen.spi.reporting.StateReportingPack;
import org.hydrogen.spi.reporting.StateReportingPack.CollectionExportResult;
import org.hydrogen.spi.reporting.StateReportingPack.CollectionSpec;
import org.hydrogen.spi.reporting.StateReportingPack.CountDayEligibilityResult;
import org.hydrogen.spi.reporting.StateReportingPack.CourseLinkRecord;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;
import org.hydrogen.spi.reporting.StateReportingPack.StudentSubmissionRecord;
import org.hydrogen.spi.reporting.StateReportingPack.ValidationDiagnostic;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Pure-JVM statutory and XML schema proofs for Michigan CEPI MSDS (Fall/Spring General, SRM, TSDL)
 * and MCL 388.1606 Count Day membership FTE rules.
 */
class MichiganMsdsReportingPackTest {

    private static final LocalDate FALL_COUNT_DATE = LocalDate.of(2026, 10, 7);
    private static final LocalDate SPRING_COUNT_DATE = LocalDate.of(2027, 2, 10);

    private final StateReportingPack pack = new MichiganMsdsReportingPack();

    @Test
    void supportedCollectionsExposesAllFourMichiganCepiFeedsAndRejectsUnknownCode() {
        List<CollectionSpec> specs = pack.supportedCollections();
        assertThat(specs)
                .extracting(CollectionSpec::collectionCode)
                .containsExactly(
                        MichiganMsdsReportingPack.COLLECTION_FALL_GENERAL,
                        MichiganMsdsReportingPack.COLLECTION_SPRING_GENERAL,
                        MichiganMsdsReportingPack.COLLECTION_SRM,
                        MichiganMsdsReportingPack.COLLECTION_TSDL);
        assertThat(specs).allSatisfy(spec -> {
            assertThat(spec.fileExtension()).isEqualTo(".xml");
            assertThat(spec.mediaType()).isEqualTo("application/xml; charset=utf-8");
        });

        assertThatThrownBy(() -> pack.generateCollection("unknown_feed", validHeader(FALL_COUNT_DATE), List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fallAndSpringGeneralCollectionsGenerateDomValidCepiXmlAndEscapeSpecialCharacters() throws Exception {
        DistrictSubmittingHeader fallHeader = new DistrictSubmittingHeader(
                "82015",
                "Plymouth & Canton <Community> District",
                "2026-2027",
                FALL_COUNT_DATE,
                "District");

        StudentSubmissionRecord primary = new StudentSubmissionRecord(
                101L,
                "SIS-101",
                "9012345678",
                "De La Cruz <Jr.>",
                "Maya & Elena",
                "L",
                LocalDate.of(2012, 5, 14),
                "F",
                "09",
                "04123",
                LocalDate.of(2026, 8, 31),
                null,
                "01",
                null,
                "14",
                new BigDecimal("1.00"),
                "home",
                180,
                25,
                0,
                0,
                true,
                true,
                true,
                false,
                true);

        // Valid split enrollment (0.60 home + 0.40 shared_time_public = 1.00 <= 1.00).
        StudentSubmissionRecord splitHome = new StudentSubmissionRecord(
                102L, "SIS-102", "9012345679", "Kowalski", "Liam", null,
                LocalDate.of(2011, 11, 3), "M", "10", "04123",
                LocalDate.of(2026, 8, 31), null, "01", null, "14",
                new BigDecimal("0.60"), "home", 180, 25, 0, 0,
                true, false, false, false, false);
        StudentSubmissionRecord splitShared = new StudentSubmissionRecord(
                102L, "SIS-102", "9012345679", "Kowalski", "Liam", null,
                LocalDate.of(2011, 11, 3), "M", "10", "08991",
                LocalDate.of(2026, 8, 31), null, "01", null, "06",
                new BigDecimal("0.40"), "shared_time_public", 180, 25, 0, 0,
                true, false, false, false, false);

        CollectionExportResult fallExport = pack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_FALL_GENERAL,
                fallHeader,
                List.of(primary, splitHome, splitShared),
                List.of());

        assertThat(fallExport.ok()).isTrue();
        assertThat(fallExport.diagnostics()).isEmpty();
        assertThat(fallExport.recordCount()).isEqualTo(3);
        assertThat(fallExport.fileName()).isEqualTo("msds-fall-general-82015.xml");

        String rawXml = new String(fallExport.content(), StandardCharsets.UTF_8);
        assertThat(rawXml)
                .contains("Plymouth &amp; Canton &lt;Community&gt; District")
                .contains("De La Cruz &lt;Jr.&gt;")
                .contains("Maya &amp; Elena")
                .doesNotContain("<Jr.>");

        Document fallDoc = parseXmlSecurely(fallExport.content());
        Element root = fallDoc.getDocumentElement();
        assertThat(root.getTagName()).isEqualTo("FallGeneralCollectionGroup");
        assertThat(root.getAttribute("SchemaVersionMajor")).isEqualTo("2026");
        assertThat(root.getAttribute("SchemaVersionMinor")).isEqualTo("2027");
        assertThat(root.getAttribute("CollectionId")).isEqualTo("262");

        assertThat(firstTagText(fallDoc, "SubmittingEntityCode")).isEqualTo("82015");
        assertThat(firstTagText(fallDoc, "SubmittingEntityName")).isEqualTo("Plymouth & Canton <Community> District");

        NodeList generalNodes = fallDoc.getElementsByTagName("FallGeneralCollection");
        assertThat(generalNodes.getLength()).isEqualTo(3);
        Element firstGeneral = (Element) generalNodes.item(0);
        assertThat(firstChildTagText(firstGeneral, "PersonalCore", "UIC")).isEqualTo("9012345678");
        assertThat(firstChildTagText(firstGeneral, "PersonalCore", "LastName")).isEqualTo("De La Cruz <Jr.>");
        assertThat(firstChildTagText(firstGeneral, "PersonalCore", "FirstName")).isEqualTo("Maya & Elena");
        assertThat(firstChildTagText(firstGeneral, "SchoolDemographics", "SchoolFacilityNumber")).isEqualTo("04123");
        assertThat(firstChildTagText(firstGeneral, "Enrollment", "EnrollmentDate")).isEqualTo("2026-08-31");
        assertThat(firstChildTagText(firstGeneral, "Membership", "GeneralEducationFTE")).isEqualTo("1.00");
        assertThat(firstChildTagText(firstGeneral, "Attendance", "DaysAttended")).isEqualTo("25");
        assertThat(firstChildTagText(firstGeneral, "SpecialEducation", "InitialIEP")).isEqualTo("ActiveIEP");

        // Spring General Collection also produces valid DOM XML with canonical Spring group tags.
        DistrictSubmittingHeader springHeader = validHeader(SPRING_COUNT_DATE);
        CollectionExportResult springExport = pack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_SPRING_GENERAL,
                springHeader,
                List.of(primary),
                List.of());
        assertThat(springExport.ok()).isTrue();
        Document springDoc = parseXmlSecurely(springExport.content());
        assertThat(springDoc.getDocumentElement().getTagName()).isEqualTo("SpringGeneralCollectionGroup");
        assertThat(springDoc.getDocumentElement().getAttribute("CollectionId")).isEqualTo("263");
        assertThat(springDoc.getElementsByTagName("SpringGeneralCollection").getLength()).isEqualTo(1);
        assertThat(firstTagText(springDoc, "CountDate")).isEqualTo("2027-02-10");
    }

    @Test
    void srmAndTsdlCollectionsGenerateDomValidCepiXmlWithExitDataHostBuildingScedAndPic() throws Exception {
        DistrictSubmittingHeader header = validHeader(FALL_COUNT_DATE);

        StudentSubmissionRecord exitedMidYear = new StudentSubmissionRecord(
                201L,
                "SIS-201",
                "8123456789",
                "Patel",
                "Aarav",
                null,
                LocalDate.of(2010, 3, 22),
                "M",
                "11",
                "04123",
                LocalDate.of(2026, 8, 31),
                LocalDate.of(2026, 11, 18),
                "01",
                "08",
                "14",
                new BigDecimal("1.00"),
                "home",
                180,
                52,
                0,
                0,
                true,
                false,
                false,
                true,
                true);

        CollectionExportResult srmExport = pack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_SRM,
                header,
                List.of(exitedMidYear),
                List.of());
        assertThat(srmExport.ok()).isTrue();
        assertThat(srmExport.recordCount()).isEqualTo(1);
        Document srmDoc = parseXmlSecurely(srmExport.content());
        assertThat(srmDoc.getDocumentElement().getTagName()).isEqualTo("StudentRecordMaintenanceGroup");
        assertThat(srmDoc.getDocumentElement().getAttribute("SchemaVersionMajor")).isEqualTo("2026");
        assertThat(srmDoc.getDocumentElement().getAttribute("SchemaVersionMinor")).isEqualTo("2027");
        assertThat(srmDoc.getElementsByTagName("StudentRecordMaintenance").getLength()).isEqualTo(1);
        assertThat(firstTagText(srmDoc, "AsOfDate")).isEqualTo("2026-11-18");
        assertThat(firstTagText(srmDoc, "ExitDate")).isEqualTo("2026-11-18");
        assertThat(firstTagText(srmDoc, "ExitStatus")).isEqualTo("08");
        assertThat(firstTagText(srmDoc, "GeneralEducationFTE")).isEqualTo("0.00");

        CourseLinkRecord cteCourse = new CourseLinkRecord(
                201L,
                "8123456789",
                "04123",
                "08991",
                "CTE-310",
                "02056",
                "Applied Robotics & Mechatronics <Lab>",
                "482910",
                "CP",
                new BigDecimal("0.50"),
                new BigDecimal("0.50"),
                "A-",
                true,
                false);

        CollectionExportResult tsdlExport = pack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_TSDL,
                header,
                List.of(exitedMidYear),
                List.of(cteCourse));
        assertThat(tsdlExport.ok()).isTrue();
        assertThat(tsdlExport.recordCount()).isEqualTo(1);
        assertThat(tsdlExport.fileName()).isEqualTo("msds-tsdl-82015.xml");

        Document tsdlDoc = parseXmlSecurely(tsdlExport.content());
        assertThat(tsdlDoc.getDocumentElement().getTagName()).isEqualTo("TSDLGroup");
        assertThat(tsdlDoc.getDocumentElement().getAttribute("SchemaVersionMajor")).isEqualTo("2026");
        assertThat(tsdlDoc.getDocumentElement().getAttribute("SchemaVersionMinor")).isEqualTo("2027");
        assertThat(tsdlDoc.getElementsByTagName("TSDL").getLength()).isEqualTo(1);
        assertThat(firstTagText(tsdlDoc, "UIC")).isEqualTo("8123456789");
        assertThat(firstTagText(tsdlDoc, "SchoolFacilityNumber")).isEqualTo("04123");
        assertThat(firstTagText(tsdlDoc, "HostSchoolFacilityNumber")).isEqualTo("08991");
        assertThat(firstTagText(tsdlDoc, "SubjectAreaCode")).isEqualTo("02");
        assertThat(firstTagText(tsdlDoc, "SCEDCourseCode")).isEqualTo("02056");
        assertThat(firstTagText(tsdlDoc, "PIC")).isEqualTo("482910");
        assertThat(firstTagText(tsdlDoc, "CompletionStatus")).isEqualTo("CP");
        assertThat(firstTagText(tsdlDoc, "CreditsAttempted")).isEqualTo("0.50");
        assertThat(firstTagText(tsdlDoc, "CreditsEarned")).isEqualTo("0.50");
        assertThat(firstTagText(tsdlDoc, "LocalCourseTitle")).isEqualTo("Applied Robotics & Mechatronics <Lab>");
        assertThat(firstTagText(tsdlDoc, "DualEnrollment")).isEqualTo("true");
    }

    @Test
    void countDayEligibilityEnforcesPresentExcused30DayUnexcused10DayAndSplitFteBounds() throws Exception {
        DistrictSubmittingHeader header = validHeader(FALL_COUNT_DATE);

        StudentSubmissionRecord present = studentWithAttendance(
                301L, "SIS-301", "7000000301", new BigDecimal("1.00"), "home", true, 0, 0);
        StudentSubmissionRecord excusedDay30 = studentWithAttendance(
                302L, "SIS-302", "7000000302", new BigDecimal("1.00"), "home", false, 30, 0);
        StudentSubmissionRecord excusedDay31 = studentWithAttendance(
                303L, "SIS-303", "7000000303", new BigDecimal("1.00"), "home", false, 31, 0);
        StudentSubmissionRecord unexcusedDay10 = studentWithAttendance(
                304L, "SIS-304", "7000000304", new BigDecimal("0.80"), "home", false, 0, 10);
        StudentSubmissionRecord unexcusedDay11 = studentWithAttendance(
                305L, "SIS-305", "7000000305", new BigDecimal("1.00"), "home", false, 0, 11);

        List<CountDayEligibilityResult> eval = pack.evaluateCountDay(
                header,
                List.of(present, excusedDay30, excusedDay31, unexcusedDay10, unexcusedDay11));

        assertThat(eval).hasSize(5);

        assertThat(eval.get(0).eligible()).isTrue();
        assertThat(eval.get(0).ruleCode()).isEqualTo("COUNT_DAY_PRESENT");
        assertThat(eval.get(0).claimedFte()).isEqualByComparingTo("1.00");

        assertThat(eval.get(1).eligible()).isTrue();
        assertThat(eval.get(1).ruleCode()).isEqualTo("EXCUSED_30_DAY_WINDOW");
        assertThat(eval.get(1).claimedFte()).isEqualByComparingTo("1.00");

        assertThat(eval.get(2).eligible()).isFalse();
        assertThat(eval.get(2).ruleCode()).isEqualTo("COUNT_DAY_INELIGIBLE");
        assertThat(eval.get(2).claimedFte()).isEqualByComparingTo("0.00");

        assertThat(eval.get(3).eligible()).isTrue();
        assertThat(eval.get(3).ruleCode()).isEqualTo("UNEXCUSED_10_DAY_WINDOW");
        assertThat(eval.get(3).claimedFte()).isEqualByComparingTo("0.80");

        assertThat(eval.get(4).eligible()).isFalse();
        assertThat(eval.get(4).ruleCode()).isEqualTo("COUNT_DAY_INELIGIBLE");
        assertThat(eval.get(4).claimedFte()).isEqualByComparingTo("0.00");

        // Ineligible student with valid fields exports 0.00 GeneralEdFTE with a WARNING (ok() remains true).
        CollectionExportResult warningExport = pack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_FALL_GENERAL,
                header,
                List.of(unexcusedDay11),
                List.of());
        assertThat(warningExport.ok()).isTrue();
        assertThat(warningExport.diagnostics())
                .anyMatch(d -> "WARNING".equals(d.severity()) && d.studentId() == 305L);
        Document warnDoc = parseXmlSecurely(warningExport.content());
        assertThat(firstTagText(warnDoc, "GeneralEducationFTE")).isEqualTo("0.00");

        // Split/shared-time FTE exceeding 1.00 for the same studentId fails both Count Day and collection export.
        StudentSubmissionRecord overCapA = studentWithAttendance(
                399L, "SIS-399", "7000000399", new BigDecimal("0.60"), "home", true, 0, 0);
        StudentSubmissionRecord overCapB = studentWithAttendance(
                399L, "SIS-399", "7000000399", new BigDecimal("0.55"), "shared_time_nonpublic", true, 0, 0);

        List<CountDayEligibilityResult> overCapEval = pack.evaluateCountDay(header, List.of(overCapA, overCapB));
        assertThat(overCapEval).allSatisfy(r -> {
            assertThat(r.eligible()).isFalse();
            assertThat(r.ruleCode()).isEqualTo("FTE_SPLIT_EXCEEDS_ONE");
            assertThat(r.claimedFte()).isEqualByComparingTo("0.00");
        });

        CollectionExportResult overCapExport = pack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_FALL_GENERAL,
                header,
                List.of(overCapA, overCapB),
                List.of());
        assertThat(overCapExport.ok()).isFalse();
        assertThat(overCapExport.content()).isEmpty();
        assertThat(overCapExport.diagnostics())
                .anyMatch(d -> "ERROR".equals(d.severity())
                        && "FTE_SPLIT_EXCEEDS_ONE".equals(d.code())
                        && "fte".equals(d.field())
                        && d.studentId() == 399L);
    }

    @Test
    void failClosedDiagnosticsCatchMalformedUicSchoolCodeExitRulesScedAndMissingPic() {
        DistrictSubmittingHeader badHeader = new DistrictSubmittingHeader(
                "820", "Sample District", "2026-2027", FALL_COUNT_DATE, "District");

        // Malformed 10-digit UIC, malformed 5-digit EEM school code, missing birthDate,
        // exitDate before entryDate, missing exitCode when exitDate != null, and invalid FTE > 1.00.
        StudentSubmissionRecord badStudent = new StudentSubmissionRecord(
                401L,
                "SIS-401",
                "12345",
                "Nguyen",
                "Chloe",
                null,
                null,
                "F",
                "08",
                "412",
                LocalDate.of(2026, 9, 10),
                LocalDate.of(2026, 9, 1),
                "01",
                null,
                "14",
                new BigDecimal("1.25"),
                "home",
                180,
                1,
                0,
                0,
                true,
                false,
                false,
                false,
                false);

        CollectionExportResult failedGeneral = pack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_FALL_GENERAL,
                badHeader,
                List.of(badStudent),
                List.of());

        assertThat(failedGeneral.ok()).isFalse();
        assertThat(failedGeneral.content()).isEmpty();
        assertThat(failedGeneral.recordCount()).isZero();
        assertThat(failedGeneral.diagnostics())
                .filteredOn(d -> "ERROR".equals(d.severity()))
                .extracting(ValidationDiagnostic::field)
                .contains(
                        "stateDistrictCode",
                        "stateStudentId",
                        "stateSchoolCode",
                        "birthDate",
                        "exitDate",
                        "exitCode",
                        "fte");

        // TSDL fail-closed diagnostics: invalid 10-digit UIC, invalid 5-digit SCED, missing PIC, invalid completion status.
        CourseLinkRecord badTsdl = new CourseLinkRecord(
                402L,
                "999",
                "04123",
                "99",
                "ALG-1",
                "205A",
                "Algebra I",
                "   ",
                "DONE",
                new BigDecimal("0.50"),
                new BigDecimal("0.50"),
                "B",
                false,
                false);

        CollectionExportResult failedTsdl = pack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_TSDL,
                validHeader(FALL_COUNT_DATE),
                List.of(),
                List.of(badTsdl));

        assertThat(failedTsdl.ok()).isFalse();
        assertThat(failedTsdl.content()).isEmpty();
        assertThat(failedTsdl.recordCount()).isZero();
        assertThat(failedTsdl.diagnostics())
                .filteredOn(d -> "ERROR".equals(d.severity()))
                .extracting(ValidationDiagnostic::field)
                .contains(
                        "stateStudentId",
                        "hostStateSchoolCode",
                        "scedCode",
                        "teacherStateStaffId",
                        "completionStatus");
    }

    private static DistrictSubmittingHeader validHeader(LocalDate countDate) {
        return new DistrictSubmittingHeader(
                "82015",
                "Plymouth-Canton Community Schools",
                "2026-2027",
                countDate,
                "District");
    }

    private static StudentSubmissionRecord studentWithAttendance(
            long studentId,
            String sisId,
            String uic,
            BigDecimal fte,
            String role,
            boolean presentOnCountDay,
            int excusedAbsencesAfterCountDay,
            int unexcusedAbsencesAfterCountDay) {
        return new StudentSubmissionRecord(
                studentId,
                sisId,
                uic,
                "Carter",
                "Jordan",
                null,
                LocalDate.of(2013, 2, 19),
                "F",
                "08",
                "04123",
                LocalDate.of(2026, 8, 31),
                null,
                "01",
                null,
                "14",
                fte,
                role,
                180,
                presentOnCountDay ? 25 : 24,
                excusedAbsencesAfterCountDay,
                unexcusedAbsencesAfterCountDay,
                presentOnCountDay,
                false,
                false,
                false,
                false);
    }

    private static Document parseXmlSecurely(byte[] xmlBytes) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setExpandEntityReferences(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        return builder.parse(new ByteArrayInputStream(xmlBytes));
    }

    private static String firstTagText(Document doc, String tagName) {
        NodeList nodes = doc.getElementsByTagName(tagName);
        assertThat(nodes.getLength()).as("Expected element <%s>", tagName).isGreaterThan(0);
        return nodes.item(0).getTextContent();
    }

    private static String firstChildTagText(Element parent, String containerTag, String leafTag) {
        NodeList containers = parent.getElementsByTagName(containerTag);
        assertThat(containers.getLength()).as("Expected container <%s>", containerTag).isGreaterThan(0);
        Element container = (Element) containers.item(0);
        NodeList leaves = container.getElementsByTagName(leafTag);
        assertThat(leaves.getLength()).as("Expected leaf <%s> inside <%s>", leafTag, containerTag).isGreaterThan(0);
        return leaves.item(0).getTextContent();
    }
}
