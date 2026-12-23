package org.hydrogen.cepi.mi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.hydrogen.cepi.mi.cteis.CteisExporter;
import org.hydrogen.cepi.mi.cteis.CteisRecord;
import org.hydrogen.cepi.mi.cteis.CteisSubmission;
import org.hydrogen.cepi.mi.earlyroster.EarlyRosterStudentRecord;
import org.hydrogen.cepi.mi.earlyroster.EarlyRosterSubmission;
import org.hydrogen.cepi.mi.earlyroster.EarlyRosterXmlGenerator;
import org.hydrogen.cepi.mi.eem.EemEntity;
import org.hydrogen.cepi.mi.eem.EemEntityStatus;
import org.hydrogen.cepi.mi.eem.EemEntityType;
import org.hydrogen.cepi.mi.eem.EemValidator;
import org.hydrogen.cepi.mi.gad.GadCohortRecord;
import org.hydrogen.cepi.mi.gad.GadExitStatusCodes;
import org.hydrogen.cepi.mi.gad.GadSubmission;
import org.hydrogen.cepi.mi.gad.GadXmlGenerator;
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
import org.hydrogen.cepi.mi.validation.CepiValidationIssue;
import org.hydrogen.cepi.mi.validation.CepiValidationReport;
import org.hydrogen.cepi.mi.xml.CepiXmlVerifier;
import org.hydrogen.spi.FeedExportProvider.ExportedFeed;
import org.hydrogen.spi.reporting.StateReportingPack.CollectionExportResult;
import org.hydrogen.spi.reporting.StateReportingPack.CourseLinkRecord;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;
import org.hydrogen.spi.reporting.StateReportingPack.SpecialEducationMsdsDetail;
import org.hydrogen.spi.reporting.StateReportingPack.StudentSubmissionRecord;
import org.hydrogen.state.mi.msds.MichiganMsdsReportingPack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.w3c.dom.Document;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies SY 2026-2027 XSD validation across all 7 Michigan CEPI collection families
 * (MSDS, TSDL, REP, CTEIS, Early Roster, GAD, Request for UIC), SY 2025-2026 historical replay,
 * Early Roster &amp; GAD XML generators/validators, {@link MichiganMsdsReportingPack} consolidation,
 * and fail-closed XXE/DOCTYPE/malformed XML rejection.
 */
class Cepi2026XsdAndCollectionsTest {

    private static final String DISTRICT = "82110";
    private static final String HIGH_SCHOOL = "01234";
    private static final String SHARED_TIME_SITE = "05678";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final CepiSubmissionValidator validator = new CepiSubmissionValidator();

    private static EemValidator sampleEem() {
        return new EemValidator(List.of(
                new EemEntity(DISTRICT, null, "South Redford School District",
                        EemEntityType.DISTRICT, EemEntityStatus.ACTIVE, "30", "12"),
                new EemEntity(DISTRICT, HIGH_SCHOOL, "Lee M. Thurston High School",
                        EemEntityType.BUILDING, EemEntityStatus.ACTIVE, "09", "12"),
                new EemEntity(DISTRICT, SHARED_TIME_SITE, "Redford Shared-Time Academy",
                        EemEntityType.SHARED_TIME_SITE, EemEntityStatus.ACTIVE, "00", "12")));
    }

    @Test
    void allSevenCollectionFamiliesPassStrictSy20262027XsdValidation() throws Exception {
        // 1. MSDS (all 5 collection variants with SchemaVersionMajor=2026, SchemaVersionMinor=2027)
        MsdsXmlGenerator msdsGen = new MsdsXmlGenerator();
        MsdsStudentRecord msdsStudent = new MsdsStudentRecord(
                "1234567890", "STU-26-1", "Jordan", "M", "O'Connor", null,
                LocalDate.of(2011, 5, 14), "F", DISTRICT, HIGH_SCHOOL, "10",
                LocalDate.of(2026, 9, 1), "01", null, null, "14",
                new BigDecimal("1.00"), false, new BigDecimal("175.00"), new BigDecimal("180.00"),
                new BigDecimal("97.22"), true, "10", "194", false, "N", false, null);
        for (MsdsCollectionType type : List.of(
                MsdsCollectionType.FALL_GENERAL,
                MsdsCollectionType.SPRING_GENERAL,
                MsdsCollectionType.EOY_GENERAL,
                MsdsCollectionType.SRM,
                MsdsCollectionType.EARLY_CHILDHOOD)) {
            MsdsSubmission sub = new MsdsSubmission(
                    type, type.name(), "2026-2027", DISTRICT, "D",
                    LocalDate.of(2026, 10, 7), List.of(msdsStudent));
            byte[] xml = msdsGen.generateBytes(
                    sub, MsdsXmlGenerator.SY_2026_2027_MAJOR, MsdsXmlGenerator.SY_2026_2027_MINOR);
            assertThat(CepiXmlVerifier.verifyStructure(xml, CepiCollectionFamily.MSDS)).isEmpty();
            assertThat(CepiXmlVerifier.verifyAgainstXsd(xml, CepiCollectionFamily.MSDS)).isEmpty();
            Document doc = CepiXmlVerifier.parseSecurely(xml);
            assertThat(doc.getDocumentElement().getAttribute("SchemaVersionMajor")).isEqualTo("2026");
            assertThat(doc.getDocumentElement().getAttribute("SchemaVersionMinor")).isEqualTo("2027");
        }

        // 2. TSDL (SY 2026-2027)
        TsdlSubmission tsdlSub = new TsdlSubmission(
                "2026-2027", "Annual", DISTRICT, LocalDate.of(2027, 6, 20),
                List.of(new TsdlCourseRecord(
                        "1234567890", "482910", DISTRICT, HIGH_SCHOOL, "02052", "02",
                        "ALG1-26", "Algebra I", "CP", new BigDecimal("1.00"), new BigDecimal("1.00"),
                        "A", false, true, true, "FY", "11.0201", "54321")));
        byte[] tsdlXml = new TsdlXmlGenerator().generateBytes(
                tsdlSub, TsdlXmlGenerator.SY_2026_2027_MAJOR, TsdlXmlGenerator.SY_2026_2027_MINOR);
        assertThat(CepiXmlVerifier.verifyStructure(tsdlXml, CepiCollectionFamily.TSDL)).isEmpty();
        assertThat(CepiXmlVerifier.verifyAgainstXsd(tsdlXml, CepiCollectionFamily.TSDL)).isEmpty();

        // 3. REP (SY 2026-2027)
        RepSubmission repSub = new RepSubmission(
                "2026-2027", "Fall", DISTRICT, LocalDate.of(2026, 12, 1),
                List.of(new RepStaffRecord(
                        "482910", "Elena", "R", "Vance", null, LocalDate.of(1985, 3, 22),
                        DISTRICT, HIGH_SCHOOL, "00010", new BigDecimal("1.00"), "CERTIFIED",
                        "MI-PRO-99481", "EX", "09-12", "Effective", "0011")));
        byte[] repXml = new RepXmlGenerator().generateBytes(
                repSub, RepXmlGenerator.SY_2026_2027_MAJOR, RepXmlGenerator.SY_2026_2027_MINOR);
        assertThat(CepiXmlVerifier.verifyStructure(repXml, CepiCollectionFamily.REP)).isEmpty();
        assertThat(CepiXmlVerifier.verifyAgainstXsd(repXml, CepiCollectionFamily.REP)).isEmpty();

        // 4. CTEIS (SY 2026-2027)
        CteisSubmission cteisSub = new CteisSubmission(
                "2026-2027", DISTRICT, LocalDate.of(2027, 6, 15),
                List.of(new CteisRecord(
                        "1234567890", "482910", DISTRICT, HIGH_SCHOOL, "11.0201", "54321",
                        "concentrator", "CTE-CS-1", "Computer Programming", "10152", "CP",
                        new BigDecimal("1.00"), "A", "FY")));
        byte[] cteisXml = new CteisExporter().generateXmlBytes(
                cteisSub, CteisExporter.SY_2026_2027_MAJOR, CteisExporter.SY_2026_2027_MINOR);
        assertThat(CepiXmlVerifier.verifyStructure(cteisXml, CepiCollectionFamily.CTEIS)).isEmpty();
        assertThat(CepiXmlVerifier.verifyAgainstXsd(cteisXml, CepiCollectionFamily.CTEIS)).isEmpty();

        // 5. EARLY_ROSTER (SY 2026-2027)
        EarlyRosterSubmission earlyRosterSub = new EarlyRosterSubmission(
                DISTRICT,
                "2026-2027",
                List.of(new EarlyRosterStudentRecord(
                        "1234567890", "STU-ER-1", "O'Connor", "Jordan",
                        LocalDate.of(2011, 5, 14), "10", HIGH_SCHOOL, LocalDate.of(2026, 9, 1))));
        String earlyRosterXml = EarlyRosterXmlGenerator.generate(earlyRosterSub);
        assertThat(earlyRosterXml)
                .contains("<EarlyRosterGroup")
                .contains("SchemaVersionMajor=\"2026\"")
                .contains("SchemaVersionMinor=\"2027\"")
                .contains("<LastName>O&apos;Connor</LastName>");
        byte[] earlyRosterBytes = validator.validateAndGenerateEarlyRoster(earlyRosterSub, sampleEem());
        assertThat(CepiXmlVerifier.verifyStructure(earlyRosterBytes, CepiCollectionFamily.EARLY_ROSTER)).isEmpty();
        assertThat(CepiXmlVerifier.verifyAgainstXsd(earlyRosterBytes, CepiCollectionFamily.EARLY_ROSTER)).isEmpty();

        // 6. GAD (SY 2026-2027)
        GadSubmission gadSub = new GadSubmission(
                DISTRICT,
                "2026-2027",
                List.of(
                        new GadCohortRecord(
                                "1234567890", "STU-GAD-1", HIGH_SCHOOL, 2027,
                                GadExitStatusCodes.GRADUATED_DIPLOMA, LocalDate.of(2027, 6, 10),
                                GadExitStatusCodes.OUTCOME_GRADUATED),
                        new GadCohortRecord(
                                "2345678901", "STU-GAD-2", HIGH_SCHOOL, 2028,
                                GadExitStatusCodes.CONTINUING_SAME_DISTRICT, null,
                                GadExitStatusCodes.OUTCOME_ON_TRACK)));
        String gadXml = GadXmlGenerator.generate(gadSub);
        assertThat(gadXml)
                .contains("<GADGroup")
                .contains("SchemaVersionMajor=\"2026\"")
                .contains("SchemaVersionMinor=\"2027\"")
                .contains("<ExitStatus>01</ExitStatus>")
                .contains("<CohortOutcome>graduated</CohortOutcome>");
        byte[] gadBytes = validator.validateAndGenerateGad(gadSub, sampleEem());
        assertThat(CepiXmlVerifier.verifyStructure(gadBytes, CepiCollectionFamily.GAD)).isEmpty();
        assertThat(CepiXmlVerifier.verifyAgainstXsd(gadBytes, CepiCollectionFamily.GAD)).isEmpty();

        // 7. REQUEST_FOR_UIC (SY 2026-2027)
        String requestForUicXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <RequestForUICGroup xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                                    SchemaVersionMajor="2026" SchemaVersionMinor="2027"
                                    CollectionId="291" SubmittingSystemName="HydrogenSIS"
                                    SubmittingSystemVersion="1.0" BatchKey="UIC-2026-001"
                                    SchoolYear="2026-2027">
                  <SubmittingEntity>
                    <SubmittingEntityTypeCode>D</SubmittingEntityTypeCode>
                    <SubmittingEntityCode>82110</SubmittingEntityCode>
                  </SubmittingEntity>
                  <SchoolYear>2026-2027</SchoolYear>
                  <StudentRequest>
                    <LocalStudentId>STU-NEW-901</LocalStudentId>
                    <LastName>Patel</LastName>
                    <FirstName>Aarav</FirstName>
                    <MiddleName>K</MiddleName>
                    <BirthDate>2012-04-18</BirthDate>
                    <Gender>M</Gender>
                    <BuildingCode>01234</BuildingCode>
                  </StudentRequest>
                </RequestForUICGroup>
                """;
        byte[] uicBytes = requestForUicXml.getBytes(StandardCharsets.UTF_8);
        assertThat(CepiXmlVerifier.verifyStructure(uicBytes, CepiCollectionFamily.REQUEST_FOR_UIC)).isEmpty();
        assertThat(CepiXmlVerifier.verifyAgainstXsd(uicBytes, CepiCollectionFamily.REQUEST_FOR_UIC)).isEmpty();
    }

    @Test
    void verifierAutoSelects2025SchemaForLegacyMsdsAndTsdlPayloads() {
        MsdsSubmission legacyMsds = new MsdsSubmission(
                MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", DISTRICT, "D",
                LocalDate.of(2025, 10, 1),
                List.of(new MsdsStudentRecord(
                        "1234567890", "STU-25", "Maya", null, "Vargas", null,
                        LocalDate.of(2011, 2, 10), "F", DISTRICT, HIGH_SCHOOL, "10",
                        LocalDate.of(2025, 9, 1), "01", null, null, "14",
                        new BigDecimal("1.00"), false, null, null, null,
                        false, null, null, false, "N", false, null)));
        byte[] legacyMsdsBytes = new MsdsXmlGenerator().generateBytes(legacyMsds);
        assertThat(new String(legacyMsdsBytes, StandardCharsets.UTF_8)).contains("SchemaVersionMajor=\"2025\"");
        assertThat(CepiXmlVerifier.verifyStructure(legacyMsdsBytes, CepiCollectionFamily.MSDS)).isEmpty();

        TsdlSubmission legacyTsdl = new TsdlSubmission(
                "2025-2026", "EOY", DISTRICT, LocalDate.of(2026, 6, 15),
                List.of(new TsdlCourseRecord(
                        "1234567890", "482910", DISTRICT, HIGH_SCHOOL, "02052", "02",
                        "ALG1", "Algebra I", "CP", BigDecimal.ONE, BigDecimal.ONE, "A",
                        false, false, false, "FY")));
        byte[] legacyTsdlBytes = new TsdlXmlGenerator().generateBytes(legacyTsdl);
        assertThat(new String(legacyTsdlBytes, StandardCharsets.UTF_8)).contains("SchemaVersionMajor=\"2025\"");
        assertThat(CepiXmlVerifier.verifyStructure(legacyTsdlBytes, CepiCollectionFamily.TSDL)).isEmpty();
    }

    @Test
    void consolidatedMichiganMsdsReportingPackValidatesAgainstSy20262027Xsds() {
        MichiganMsdsReportingPack pack = new MichiganMsdsReportingPack();
        DistrictSubmittingHeader header = new DistrictSubmittingHeader(
                DISTRICT, "South Redford School District", "2026-2027",
                LocalDate.of(2026, 10, 7), "District");

        StudentSubmissionRecord student = new StudentSubmissionRecord(
                101L, "SIS-101", "9012345678", "Rivera", "Sofia", "M",
                LocalDate.of(2011, 4, 12), "F", "10", HIGH_SCHOOL,
                LocalDate.of(2026, 8, 31), null, "01", null, "14",
                new BigDecimal("1.00"), "home", 180, 25, 0, 0,
                true, true, true, true, true);
        SpecialEducationMsdsDetail spedDetail = new SpecialEducationMsdsDetail(
                101L, "ASD", List.of("SLI"), "GEN_ED_80_PLUS", "194",
                LocalDate.of(2022, 10, 14), LocalDate.of(2026, 9, 20), true, null, null);

        CollectionExportResult fallExport = pack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_FALL_GENERAL, header,
                List.of(student), List.of(), Map.of(101L, spedDetail));
        assertThat(fallExport.ok()).isTrue();
        assertThat(new String(fallExport.content(), StandardCharsets.UTF_8))
                .contains("<FallGeneralCollectionGroup")
                .doesNotContain("<SDSCollection");
        assertThat(CepiXmlVerifier.verifyStructure(fallExport.content(), CepiCollectionFamily.MSDS)).isEmpty();

        CollectionExportResult springExport = pack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_SPRING_GENERAL, header,
                List.of(student), List.of());
        assertThat(springExport.ok()).isTrue();
        assertThat(CepiXmlVerifier.verifyStructure(springExport.content(), CepiCollectionFamily.MSDS)).isEmpty();

        StudentSubmissionRecord exited = new StudentSubmissionRecord(
                201L, "SIS-201", "8123456789", "Patel", "Aarav", null,
                LocalDate.of(2010, 3, 22), "M", "11", HIGH_SCHOOL,
                LocalDate.of(2026, 8, 31), LocalDate.of(2026, 11, 18), "01", "08", "14",
                new BigDecimal("1.00"), "home", 180, 52, 0, 0,
                true, false, false, false, false);
        CollectionExportResult srmExport = pack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_SRM, header,
                List.of(exited), List.of());
        assertThat(srmExport.ok()).isTrue();
        assertThat(CepiXmlVerifier.verifyStructure(srmExport.content(), CepiCollectionFamily.MSDS)).isEmpty();

        CourseLinkRecord courseLink = new CourseLinkRecord(
                201L, "8123456789", HIGH_SCHOOL, SHARED_TIME_SITE,
                "CTE-310", "02056", "Applied Robotics", "482910", "CP",
                new BigDecimal("0.50"), new BigDecimal("0.50"), "A-", true, false);
        CollectionExportResult tsdlExport = pack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_TSDL, header,
                List.of(exited), List.of(courseLink));
        assertThat(tsdlExport.ok()).isTrue();
        assertThat(new String(tsdlExport.content(), StandardCharsets.UTF_8))
                .contains("<TSDLGroup")
                .doesNotContain("<SDSCollection")
                .doesNotContain("<TeacherStudentDataLink");
        assertThat(CepiXmlVerifier.verifyStructure(tsdlExport.content(), CepiCollectionFamily.TSDL)).isEmpty();
    }

    @Test
    void gadExitStatusCodesAndValidatorsEnforceBusinessRules() {
        assertThat(GadExitStatusCodes.isValid("01")).isTrue();
        assertThat(GadExitStatusCodes.isValid("19")).isTrue();
        assertThat(GadExitStatusCodes.isValid("40")).isTrue();
        assertThat(GadExitStatusCodes.isValid("99")).isFalse();
        assertThat(GadExitStatusCodes.defaultOutcomeFor("01")).isEqualTo("graduated");
        assertThat(GadExitStatusCodes.defaultOutcomeFor("06")).isEqualTo("ged_or_other");
        assertThat(GadExitStatusCodes.defaultOutcomeFor("07")).isEqualTo("dropout");
        assertThat(GadExitStatusCodes.defaultOutcomeFor("08")).isEqualTo("transfer_verified");
        assertThat(GadExitStatusCodes.defaultOutcomeFor("12")).isEqualTo("exempt");
        assertThat(GadExitStatusCodes.defaultOutcomeFor("19")).isEqualTo("on_track");
        assertThat(GadExitStatusCodes.requiresTransferDocumentation("08")).isTrue();
        assertThat(GadExitStatusCodes.requiresTransferDocumentation("01")).isFalse();

        GadSubmission invalidGad = new GadSubmission(
                DISTRICT, "2026-2027",
                List.of(
                        new GadCohortRecord("12345", "S-1", HIGH_SCHOOL, 1990, "99", null, "bogus"),
                        new GadCohortRecord("1234567890", "S-2", HIGH_SCHOOL, 2027, "01",
                                LocalDate.of(2027, 6, 10), "graduated"),
                        new GadCohortRecord("1234567890", "S-2", HIGH_SCHOOL, 2027, "01",
                                LocalDate.of(2027, 6, 10), "graduated")));
        CepiValidationReport gadReport = validator.validateGad(invalidGad, sampleEem());
        assertThat(gadReport.valid()).isFalse();
        assertThat(gadReport.hasErrorCode("GAD_INVALID_UIC")).isTrue();
        assertThat(gadReport.hasErrorCode("GAD_INVALID_COHORT_YEAR")).isTrue();
        assertThat(gadReport.hasErrorCode("GAD_INVALID_EXIT_STATUS")).isTrue();
        assertThat(gadReport.hasErrorCode("GAD_INVALID_OUTCOME")).isTrue();
        assertThat(gadReport.hasErrorCode("GAD_DUPLICATE_UIC")).isTrue();

        EarlyRosterSubmission invalidEarlyRoster = new EarlyRosterSubmission(
                DISTRICT, "2026-2027",
                List.of(new EarlyRosterStudentRecord(
                        "BAD", "S-ER", "", "Jordan",
                        LocalDate.of(2027, 1, 1), "99", "999", LocalDate.of(2026, 9, 1))));
        CepiValidationReport erReport = validator.validateEarlyRoster(invalidEarlyRoster, sampleEem());
        assertThat(erReport.valid()).isFalse();
        assertThat(erReport.hasErrorCode("EARLY_ROSTER_INVALID_UIC")).isTrue();
        assertThat(erReport.hasErrorCode("EARLY_ROSTER_REQUIRED_FIELD")).isTrue();
        assertThat(erReport.hasErrorCode("EARLY_ROSTER_INVALID_BUILDING_CODE")).isTrue();
        assertThat(erReport.hasErrorCode("EARLY_ROSTER_INVALID_GRADE")).isTrue();
        assertThat(erReport.hasErrorCode("EARLY_ROSTER_INVALID_DOB")).isTrue();
    }

    @Test
    void feedProviderDispatchesEarlyRosterGadAndRequestForUic() {
        MichiganCepiFeedProvider provider = new MichiganCepiFeedProvider();

        EarlyRosterSubmission er = new EarlyRosterSubmission(
                DISTRICT, "2026-2027",
                List.of(new EarlyRosterStudentRecord(
                        "1234567890", "S-1", "Patel", "Avery",
                        LocalDate.of(2011, 3, 12), "10", HIGH_SCHOOL, LocalDate.of(2026, 9, 1))));
        ExportedFeed erFeed = provider.export(Map.of(
                MichiganCepiFeedProvider.PARAM_COLLECTION, "early_roster",
                MichiganCepiFeedProvider.PARAM_PAYLOAD, JSON.writeValueAsString(er)));
        assertThat(erFeed.fileName()).isEqualTo("mi-cepi-early_roster-82110-2026-2027.xml");
        assertThat(CepiXmlVerifier.verifyStructure(erFeed.content(), CepiCollectionFamily.EARLY_ROSTER)).isEmpty();

        GadSubmission gad = new GadSubmission(
                DISTRICT, "2026-2027",
                List.of(new GadCohortRecord(
                        "1234567890", "S-1", HIGH_SCHOOL, 2027,
                        GadExitStatusCodes.GRADUATED_DIPLOMA, LocalDate.of(2027, 6, 10),
                        GadExitStatusCodes.OUTCOME_GRADUATED)));
        ExportedFeed gadFeed = provider.export(Map.of(
                MichiganCepiFeedProvider.PARAM_COLLECTION, "gad",
                MichiganCepiFeedProvider.PARAM_PAYLOAD, JSON.writeValueAsString(gad)));
        assertThat(gadFeed.fileName()).isEqualTo("mi-cepi-gad-82110-2026-2027.xml");
        assertThat(CepiXmlVerifier.verifyStructure(gadFeed.content(), CepiCollectionFamily.GAD)).isEmpty();

        String badUicXml = "<RequestForUICGroup SchemaVersionMajor=\"2026\" SchemaVersionMinor=\"2027\"/>";
        assertThatThrownBy(() -> provider.export(Map.of(
                MichiganCepiFeedProvider.PARAM_COLLECTION, "request_for_uic",
                MichiganCepiFeedProvider.PARAM_PAYLOAD, badUicXml)))
                .isInstanceOf(CepiValidationException.class);
    }

    @ParameterizedTest
    @EnumSource(CepiCollectionFamily.class)
    void xxeDoctypeAndMalformedXmlFailClosedForEveryCollectionFamily(CepiCollectionFamily family) {
        String xxePayload = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE cepi [
                  <!ENTITY xxe SYSTEM "file:///etc/passwd">
                ]>
                <EarlyRosterGroup SchemaVersionMajor="2026" SchemaVersionMinor="2027">
                  <SubmittingEntity><SubmittingEntityCode>&xxe;</SubmittingEntityCode></SubmittingEntity>
                </EarlyRosterGroup>
                """;
        byte[] xxeBytes = xxePayload.getBytes(StandardCharsets.UTF_8);

        List<CepiValidationIssue> xxeStructureIssues = CepiXmlVerifier.verifyStructure(xxeBytes, family);
        assertThat(xxeStructureIssues).anyMatch(i -> "XML_MALFORMED_OR_UNSAFE".equals(i.code()));

        List<CepiValidationIssue> xxeXsdIssues = CepiXmlVerifier.verifyAgainstXsd(xxeBytes, family);
        assertThat(xxeXsdIssues).anyMatch(i -> "XML_MALFORMED_OR_UNSAFE".equals(i.code()));

        byte[] malformedBytes = "<Broken><Unclosed>".getBytes(StandardCharsets.UTF_8);
        assertThat(CepiXmlVerifier.verifyStructure(malformedBytes, family))
                .anyMatch(i -> "XML_MALFORMED_OR_UNSAFE".equals(i.code()));
        assertThat(CepiXmlVerifier.verifyAgainstXsd(malformedBytes, family))
                .anyMatch(i -> "XML_MALFORMED_OR_UNSAFE".equals(i.code()));
    }

    @Test
    void xsdRejectsSchemaViolationsAcrossNewFamilies() {
        String badRep = """
                <?xml version="1.0" encoding="UTF-8"?>
                <REPCollection SchemaVersionMajor="2026" SchemaVersionMinor="2027"
                               SubmittingSystemName="HydrogenSIS" SubmittingSystemVersion="1.0">
                  <SubmittingEntity><SubmittingEntityCode>82110</SubmittingEntityCode></SubmittingEntity>
                  <PersonnelRecord>
                    <PIC>BADPIC</PIC>
                    <PersonalCore><LastName>Vance</LastName><FirstName>Elena</FirstName><DateOfBirth>1985-03-22</DateOfBirth></PersonalCore>
                    <Assignment><OperatingDistrictNumber>82110</OperatingDistrictNumber><SchoolFacilityNumber>01234</SchoolFacilityNumber><AssignmentCode>00010</AssignmentCode><FTE>1.00</FTE></Assignment>
                    <Credential><CertificationStatus>CERTIFIED</CertificationStatus></Credential>
                  </PersonnelRecord>
                </REPCollection>
                """;
        assertThat(CepiXmlVerifier.verifyStructure(badRep.getBytes(StandardCharsets.UTF_8), CepiCollectionFamily.REP))
                .anyMatch(i -> "XML_XSD_VIOLATION".equals(i.code()));

        String badCteis = """
                <?xml version="1.0" encoding="UTF-8"?>
                <CTEISCollection SchemaVersionMajor="2026" SchemaVersionMinor="2027"
                                 SubmittingSystemName="HydrogenSIS" SubmittingSystemVersion="1.0">
                  <SubmittingEntity><SubmittingEntityCode>82110</SubmittingEntityCode></SubmittingEntity>
                  <CTEISRecord>
                    <UIC>1234567890</UIC>
                    <PIC>482910</PIC>
                    <OperatingDistrictNumber>82110</OperatingDistrictNumber>
                    <SchoolFacilityNumber>01234</SchoolFacilityNumber>
                    <CTECipCode>NOTACIP</CTECipCode>
                    <CTEPSN>54321</CTEPSN>
                    <LocalCourseId>CTE-1</LocalCourseId>
                    <CompletionStatus>CP</CompletionStatus>
                  </CTEISRecord>
                </CTEISCollection>
                """;
        assertThat(CepiXmlVerifier.verifyStructure(badCteis.getBytes(StandardCharsets.UTF_8), CepiCollectionFamily.CTEIS))
                .anyMatch(i -> "XML_XSD_VIOLATION".equals(i.code()));

        String badGad = """
                <?xml version="1.0" encoding="UTF-8"?>
                <GADGroup SchemaVersionMajor="2026" SchemaVersionMinor="2027" CollectionId="281"
                          SubmittingSystemName="HydrogenSIS" SubmittingSystemVersion="1.0">
                  <SubmittingEntity><SubmittingEntityCode>82110</SubmittingEntityCode></SubmittingEntity>
                  <GAD>
                    <UIC>1234567890</UIC>
                    <OperatingDistrictNumber>82110</OperatingDistrictNumber>
                    <SchoolFacilityNumber>01234</SchoolFacilityNumber>
                    <CohortYear>2027</CohortYear>
                    <ExitStatus>99</ExitStatus>
                  </GAD>
                </GADGroup>
                """;
        assertThat(CepiXmlVerifier.verifyStructure(badGad.getBytes(StandardCharsets.UTF_8), CepiCollectionFamily.GAD))
                .anyMatch(i -> "XML_XSD_VIOLATION".equals(i.code()));

        String badRequestForUic = """
                <?xml version="1.0" encoding="UTF-8"?>
                <RequestForUICGroup SchemaVersionMajor="2026" SchemaVersionMinor="2027">
                  <SubmittingEntity><SubmittingEntityCode>82110</SubmittingEntityCode></SubmittingEntity>
                  <StudentRequest>
                    <LocalStudentId>STU-1</LocalStudentId>
                    <LastName>Patel</LastName>
                    <FirstName>Aarav</FirstName>
                    <BirthDate>2012-04-18</BirthDate>
                    <Gender>INVALID</Gender>
                    <BuildingCode>01234</BuildingCode>
                  </StudentRequest>
                </RequestForUICGroup>
                """;
        assertThat(CepiXmlVerifier.verifyStructure(
                badRequestForUic.getBytes(StandardCharsets.UTF_8), CepiCollectionFamily.REQUEST_FOR_UIC))
                .anyMatch(i -> "XML_XSD_VIOLATION".equals(i.code()));
    }
}
