package org.hydrogen.cepi.mi.uic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import org.hydrogen.cepi.mi.CepiCollectionFamily;
import org.hydrogen.cepi.mi.uic.UicResponseXmlParser.Outcome;
import org.hydrogen.cepi.mi.uic.UicResponseXmlParser.ParsedResponse;
import org.hydrogen.cepi.mi.uic.UicResponseXmlParser.ParsedRow;
import org.hydrogen.cepi.mi.uic.UicResponseXmlParser.UicResponseParseException;
import org.hydrogen.cepi.mi.xml.CepiXmlVerifier;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;

/**
 * Pure-JVM unit tests for {@link RequestForUicXmlGenerator} and {@link UicResponseXmlParser},
 * covering deterministic SY 2026-2027 XML generation, special character escaping, matched/conflict/error
 * response parsing, and fail-closed XXE / DOCTYPE rejection.
 */
class RequestForUicXmlTest {

    private final RequestForUicXmlGenerator generator = new RequestForUicXmlGenerator();
    private final UicResponseXmlParser parser = new UicResponseXmlParser();

    @Test
    void generatesDeterministicSy2026RequestForUicGroupXml() throws Exception {
        UicRequestBatch batch = new UicRequestBatch(
                "UIC-20261007-001",
                "28010",
                "2026-2027",
                LocalDate.of(2026, 10, 7),
                List.of(
                        new UicRequestRecord(
                                "STU-9002",
                                "O'Connor",
                                "Marcus",
                                "Alan",
                                LocalDate.of(2010, 11, 8),
                                "M",
                                "04112"),
                        new UicRequestRecord(
                                "STU-9003",
                                "Vargas & Sons",
                                "Elena",
                                null,
                                LocalDate.of(2011, 4, 12),
                                "female",
                                "04112")));

        byte[] first = generator.generateBytes(batch);
        byte[] second = generator.generateBytes(batch);
        assertThat(first).isEqualTo(second);
        assertThat(RequestForUicXmlGenerator.sha256Hex(first)).matches("^[0-9a-f]{64}$");

        String xml = new String(first, StandardCharsets.UTF_8);
        assertThat(xml)
                .startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .contains("<RequestForUICGroup ")
                .contains("SchemaVersionMajor=\"2026\"")
                .contains("SchemaVersionMinor=\"2027\"")
                .contains("BatchKey=\"UIC-20261007-001\"")
                .contains("SchoolYear=\"2026-2027\"")
                .contains("SubmissionDate=\"2026-10-07\"")
                .contains("<SubmittingEntity>")
                .contains("<SubmittingEntityCode>28010</SubmittingEntityCode>")
                .contains("<StudentRequest>")
                .contains("<LocalStudentId>STU-9002</LocalStudentId>")
                .contains("<LastName>O&apos;Connor</LastName>")
                .contains("<FirstName>Marcus</FirstName>")
                .contains("<MiddleName>Alan</MiddleName>")
                .contains("<BirthDate>2010-11-08</BirthDate>")
                .contains("<Gender>M</Gender>")
                .contains("<BuildingCode>04112</BuildingCode>")
                .contains("<LastName>Vargas &amp; Sons</LastName>")
                .contains("<Gender>F</Gender>");

        // Strictly validate against bundled SY 2026-2027 request-for-uic-2026-2027.xsd
        assertThat(CepiXmlVerifier.verifyStructure(first, CepiCollectionFamily.REQUEST_FOR_UIC)).isEmpty();
        assertThat(CepiXmlVerifier.verifyAgainstXsd(first, CepiCollectionFamily.REQUEST_FOR_UIC)).isEmpty();

        Document doc = CepiXmlVerifier.parseSecurely(first);
        assertThat(doc.getDocumentElement().getTagName()).isEqualTo("RequestForUICGroup");
        assertThat(doc.getElementsByTagName("StudentRequest").getLength()).isEqualTo(2);
    }

    @Test
    void parsesMatchedConflictAndErrorRowsFromResponseXml() {
        String responseXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <RequestForUICResponse SchemaVersionMajor="2026" SchemaVersionMinor="2027" BatchKey="UIC-20261007-001">
                  <SubmittingEntity>
                    <SubmittingEntityCode>28010</SubmittingEntityCode>
                  </SubmittingEntity>
                  <StudentResponse>
                    <LocalStudentId>STU-9002</LocalStudentId>
                    <Status>matched</Status>
                    <UIC>2039485761</UIC>
                    <MatchConfidence>exact</MatchConfidence>
                    <Message>Exact demographic match</Message>
                  </StudentResponse>
                  <StudentResponse>
                    <LocalStudentId>STU-9003</LocalStudentId>
                    <Status>conflict</Status>
                    <CandidateUICs>
                      <UIC>3049586712</UIC>
                      <UIC>3049586713</UIC>
                    </CandidateUICs>
                    <MatchConfidence>near_match</MatchConfidence>
                    <ErrorCode>UIC_NEAR_MATCH</ErrorCode>
                    <Message>Multiple potential matches found</Message>
                  </StudentResponse>
                  <StudentResponse>
                    <LocalStudentId>STU-9004</LocalStudentId>
                    <Status>error</Status>
                    <ErrorCode>INVALID_DOB</ErrorCode>
                    <Message>BirthDate out of range</Message>
                  </StudentResponse>
                  <StudentResponse>
                    <LocalStudentId>STU-9005</LocalStudentId>
                    <Status>matched</Status>
                    <UIC>BAD-UIC</UIC>
                  </StudentResponse>
                </RequestForUICResponse>
                """;

        ParsedResponse parsed = parser.parse(responseXml);
        assertThat(parsed.submittingEntityCode()).isEqualTo("28010");
        assertThat(parsed.batchKey()).isEqualTo("UIC-20261007-001");
        assertThat(parsed.matchedCount()).isEqualTo(1);
        assertThat(parsed.conflictCount()).isEqualTo(1);
        assertThat(parsed.errorCount()).isEqualTo(2);
        assertThat(parsed.rows()).hasSize(4);

        ParsedRow matchedRow = parsed.rows().get(0);
        assertThat(matchedRow.localStudentId()).isEqualTo("STU-9002");
        assertThat(matchedRow.outcome()).isEqualTo(Outcome.MATCHED);
        assertThat(matchedRow.uic()).isEqualTo("2039485761");
        assertThat(matchedRow.matchConfidence()).isEqualTo("exact");

        ParsedRow conflictRow = parsed.rows().get(1);
        assertThat(conflictRow.localStudentId()).isEqualTo("STU-9003");
        assertThat(conflictRow.outcome()).isEqualTo(Outcome.CONFLICT);
        assertThat(conflictRow.uic()).isNull();
        assertThat(conflictRow.candidateUics()).containsExactly("3049586712", "3049586713");
        assertThat(conflictRow.matchConfidence()).isEqualTo("near_match");

        ParsedRow errorRow = parsed.rows().get(2);
        assertThat(errorRow.outcome()).isEqualTo(Outcome.ERROR);
        assertThat(errorRow.errorCode()).isEqualTo("INVALID_DOB");

        ParsedRow malformedUicRow = parsed.rows().get(3);
        assertThat(malformedUicRow.outcome()).isEqualTo(Outcome.ERROR);
        assertThat(malformedUicRow.errorCode()).isEqualTo("INVALID_UIC_FORMAT");
    }

    @Test
    void parserRejectsXxeDoctypeMalformedXmlAndUnexpectedRoot() {
        String xxePayload = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE RequestForUICResponse [
                  <!ENTITY xxe SYSTEM "file:///etc/passwd">
                ]>
                <RequestForUICResponse>
                  <StudentResponse>
                    <LocalStudentId>&xxe;</LocalStudentId>
                    <Status>matched</Status>
                    <UIC>1234567890</UIC>
                  </StudentResponse>
                </RequestForUICResponse>
                """;

        assertThatThrownBy(() -> parser.parse(xxePayload))
                .isInstanceOf(UicResponseParseException.class)
                .hasMessageContaining("XXE-locked");

        assertThatThrownBy(() -> parser.parse("<WrongRoot><StudentResponse/></WrongRoot>"))
                .isInstanceOf(UicResponseParseException.class)
                .hasMessageContaining("Unexpected UIC response root");

        assertThatThrownBy(() -> parser.parse("<RequestForUICResponse><unclosed>"))
                .isInstanceOf(UicResponseParseException.class);

        assertThatThrownBy(() -> parser.parse("   "))
                .isInstanceOf(UicResponseParseException.class);
    }

    @Test
    void validatesBatchAndRecordInvariants() {
        assertThatThrownBy(() -> new UicRequestBatch("B-1", "123", "2026-2027", List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("5-digit");

        assertThatThrownBy(() -> new UicRequestRecord(
                "STU-1", "Smith", "Alex", null, LocalDate.of(2012, 1, 1), "M", "BAD"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("5-digit");
    }
}
