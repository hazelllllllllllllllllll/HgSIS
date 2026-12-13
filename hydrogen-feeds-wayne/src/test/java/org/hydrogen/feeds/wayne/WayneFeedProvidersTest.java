package org.hydrogen.feeds.wayne;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Collectors;
import org.hydrogen.spi.FeedExportProvider;
import org.hydrogen.spi.FeedExportProvider.ExportedFeed;
import org.hydrogen.spi.SpiVersion;
import org.junit.jupiter.api.Test;

class WayneFeedProvidersTest {

    private static final String NUTRITION = "nutrition-cafeteria-roster";
    private static final String LIBRARY = "library-patron-roster";
    private static final String VISITOR = "visitor-pickup-roster";

    // Sentinel tokens: each must appear ONLY in the vendor feeds that are entitled to it.
    private static final String DOB = "2011-03-04";
    private static final String ADDRESS = "123 Secret Lane";
    private static final String STATE_ID = "STATEID-9X9";
    private static final String GUARDIAN_PHONE = "313-555-0101";
    private static final String UNKNOWN_SSN = "SSN-TOKEN-123";
    private static final String COURT_DETAILS = "SECRET-ORDER-CASE-77";
    private static final String STUDENT_EMAIL = "ann.smith@wayne.example";
    private static final String MEAL_ANN = "MEAL_F7Q";
    private static final String MEAL_BOB = "MEAL_R1";
    private static final String GRAD_YEAR = "2029";
    private static final String HOMEROOM = "HOMEROOM-H12";
    private static final String GUARDIAN_MARY = "Mary Smith";
    private static final String GUARDIAN_PAT = "Pat Jones";
    private static final String RESTRICTED = "RESTRICTED_PERSON_TOKEN";
    private static final String NO_PICKUP = "NOPICKUP_PERSON_TOKEN";
    private static final String UNKNOWN_FLAGS = "UNKNOWNFLAG_PERSON_TOKEN";
    private static final String WITHDRAWN_GUARDIAN = "WITHDRAWN_GUARDIAN_TOKEN";
    private static final String ORPHAN = "ORPHAN_GUARDIAN_TOKEN";

    private static final String PAYLOAD =
            """
            {
              "districtSlug": "wayne-demo",
              "asOfDate": "2026-12-13",
              "students": [
                {"sisId":"1001","lastName":"Smith","firstName":"Ann","schoolCode":"WAY-HS","gradeLevel":"09",
                 "homeroom":"HOMEROOM-H12","enrollmentStatus":"ACTIVE","mealStatusCode":"MEAL_F7Q","graduationYear":2029,
                 "email":"ann.smith@wayne.example","dateOfBirth":"2011-03-04","homeAddress":"123 Secret Lane",
                 "stateId":"STATEID-9X9","iepFlag":true,"plan504Flag":true,"courtOrderRestricted":false,
                 "ssn":"SSN-TOKEN-123","courtOrderDetails":"SECRET-ORDER-CASE-77"},
                {"sisId":"1002","lastName":"Jones","firstName":"Bob","schoolCode":"WAY-HS","gradeLevel":"10",
                 "homeroom":"R2","enrollmentStatus":"active","mealStatusCode":"MEAL_R1","graduationYear":2028,
                 "courtOrderRestricted":true},
                {"sisId":"1003","lastName":"Withdrawn","firstName":"Carl","schoolCode":"WAY-HS","gradeLevel":"11",
                 "enrollmentStatus":"WITHDRAWN","mealStatusCode":"MEAL_W","courtOrderRestricted":false},
                {"sisId":"1004","lastName":"=SUM(A1)","firstName":"+1","schoolCode":"WAY-MS","gradeLevel":"@IMPORT",
                 "homeroom":"-1","enrollmentStatus":"ACTIVE","mealStatusCode":"P","courtOrderRestricted":false},
                {"sisId":"1005","lastName":"O\\"Brien, Jr","firstName":"Line1\\nLine2","schoolCode":"WAY-MS",
                 "gradeLevel":"07","enrollmentStatus":"ACTIVE","mealStatusCode":"P","courtOrderRestricted":false},
                {"sisId":"1006","lastName":"Blank","firstName":"Status","schoolCode":"WAY-MS","gradeLevel":"07",
                 "mealStatusCode":"P","courtOrderRestricted":false},
                {"sisId":"1007","lastName":"Unknowncourt","firstName":"Dana","schoolCode":"WAY-MS","gradeLevel":"08",
                 "enrollmentStatus":"ACTIVE","mealStatusCode":"P"}
              ],
              "guardians": [
                {"studentSisId":"1001","guardianName":"Mary Smith","relationship":"Mother","phone":"313-555-0101",
                 "pickupAuthorized":true,"custodyRestricted":false},
                {"studentSisId":"1001","guardianName":"RESTRICTED_PERSON_TOKEN","relationship":"Father",
                 "pickupAuthorized":true,"custodyRestricted":true},
                {"studentSisId":"1001","guardianName":"NOPICKUP_PERSON_TOKEN","relationship":"Uncle",
                 "pickupAuthorized":false,"custodyRestricted":false},
                {"studentSisId":"1001","guardianName":"UNKNOWNFLAG_PERSON_TOKEN","relationship":"Friend"},
                {"studentSisId":"1002","guardianName":"Pat Jones","relationship":"Father",
                 "pickupAuthorized":true,"custodyRestricted":false},
                {"studentSisId":"1003","guardianName":"WITHDRAWN_GUARDIAN_TOKEN","relationship":"Mother",
                 "pickupAuthorized":true,"custodyRestricted":false},
                {"studentSisId":"1004","guardianName":"=cmd|' /C calc'!A0","relationship":"Aunt",
                 "pickupAuthorized":true,"custodyRestricted":false},
                {"studentSisId":"1006","guardianName":"BLANKSTATUS_GUARDIAN","relationship":"Mother",
                 "pickupAuthorized":true,"custodyRestricted":false},
                {"studentSisId":"9999","guardianName":"ORPHAN_GUARDIAN_TOKEN","relationship":"Mother",
                 "pickupAuthorized":true,"custodyRestricted":false}
              ],
              "staff": [
                {"staffId":"T-100","lastName":"Teacher","firstName":"Tina","schoolCode":"WAY-HS",
                 "email":"tina.teacher@wayne.example","status":"ACTIVE"},
                {"staffId":"T-200","lastName":"Retired","firstName":"Rick","schoolCode":"WAY-HS",
                 "email":"rick.retired@wayne.example","status":"TERMINATED"}
              ]
            }
            """;

    private static ExportedFeed export(String feedId) {
        return export(feedId, PAYLOAD);
    }

    private static ExportedFeed export(String feedId, String payload) {
        return provider(feedId).export(Map.of(FeedPayload.PARAM_PAYLOAD, payload));
    }

    private static FeedExportProvider provider(String feedId) {
        for (FeedExportProvider p : ServiceLoader.load(FeedExportProvider.class)) {
            if (p.feedId().equals(feedId)) {
                return p;
            }
        }
        throw new AssertionError("provider not discovered: " + feedId);
    }

    private static String text(ExportedFeed feed) {
        return new String(feed.content(), StandardCharsets.UTF_8);
    }

    /** Minimal RFC-4180 parser (quoted fields, doubled quotes, CRLF) so assertions see what a vendor would parse. */
    private static List<List<String>> parse(ExportedFeed feed) {
        String s = text(feed);
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < s.length() && s.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    cell.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (c == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n') {
                row.add(cell.toString());
                cell.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
                i++;
            } else {
                cell.append(c);
            }
        }
        assertThat(quoted).as("unterminated quoted field").isFalse();
        assertThat(cell.length()).as("file must end with CRLF").isZero();
        assertThat(row).isEmpty();
        return rows;
    }

    private static List<String> column(List<List<String>> rows, String name) {
        int idx = rows.get(0).indexOf(name);
        assertThat(idx).as("column " + name).isGreaterThanOrEqualTo(0);
        return rows.stream().skip(1).map(r -> r.get(idx)).toList();
    }

    // ---- discovery ---------------------------------------------------------------------------------------------

    @Test
    void serviceLoaderDiscoversAllThreeVendorFeeds() {
        Set<String> ids = ServiceLoader.load(FeedExportProvider.class).stream()
                .map(p -> p.get().feedId())
                .collect(Collectors.toSet());

        assertThat(ids).containsExactlyInAnyOrder(NUTRITION, LIBRARY, VISITOR);
        for (FeedExportProvider p : ServiceLoader.load(FeedExportProvider.class)) {
            assertThat(p.spiVersion()).isEqualTo(SpiVersion.CURRENT);
        }
    }

    @Test
    void feedsCarryDeterministicNamesAndMediaType() {
        ExportedFeed feed = export(NUTRITION);

        assertThat(feed.fileName()).isEqualTo("nutrition-roster-wayne-demo-2026-12-13.csv");
        assertThat(export(LIBRARY).fileName()).isEqualTo("library-patrons-wayne-demo-2026-12-13.csv");
        assertThat(export(VISITOR).fileName()).isEqualTo("visitor-pickup-wayne-demo-2026-12-13.csv");
        assertThat(feed.mediaType()).isEqualTo("text/csv; charset=UTF-8");
    }

    @Test
    void outputIsByteForByteDeterministicUtf8WithCrlfAndNoBom() {
        for (String id : List.of(NUTRITION, LIBRARY, VISITOR)) {
            byte[] first = export(id).content();
            byte[] second = export(id).content();
            assertThat(first).isEqualTo(second);
            assertThat(first[0]).as("no UTF-8 BOM").isNotEqualTo((byte) 0xEF);
            String s = new String(first, StandardCharsets.UTF_8);
            assertThat(s).endsWith("\r\n");
            assertThat(s.replace("\r\n", "")).doesNotContain("\n").doesNotContain("\r");
        }
    }

    // ---- nutrition ---------------------------------------------------------------------------------------------

    @Test
    void nutritionExportsExactlyTheSevenColumnsForActiveStudents() {
        List<List<String>> rows = parse(export(NUTRITION));

        assertThat(rows.get(0))
                .containsExactly("sisId", "lastName", "firstName", "schoolCode", "gradeLevel", "homeroom", "mealStatusCode");
        assertThat(column(rows, "sisId")).containsExactly("1002", "1001", "1004", "1005", "1007");
        assertThat(rows).allSatisfy(r -> assertThat(r).hasSize(7));
        assertThat(rows.get(2)).containsExactly("1001", "Smith", "Ann", "WAY-HS", "09", HOMEROOM, MEAL_ANN);
    }

    @Test
    void nutritionNeverLeaksSensitiveOrOtherVendorData() {
        String out = text(export(NUTRITION));

        assertThat(out)
                .doesNotContain(DOB, ADDRESS, STATE_ID, GUARDIAN_PHONE, UNKNOWN_SSN, COURT_DETAILS, STUDENT_EMAIL)
                .doesNotContain(GRAD_YEAR, GUARDIAN_MARY, GUARDIAN_PAT, RESTRICTED, NO_PICKUP, "tina.teacher", "T-100")
                .doesNotContainIgnoringCase("iep")
                .doesNotContainIgnoringCase("504")
                .doesNotContain("Withdrawn", "Blank");
    }

    // ---- library -----------------------------------------------------------------------------------------------

    @Test
    void libraryExportsActiveStudentsAndStaffOnly() {
        List<List<String>> rows = parse(export(LIBRARY));

        assertThat(rows.get(0))
                .containsExactly(
                        "patronBarcode",
                        "patronType",
                        "lastName",
                        "firstName",
                        "schoolCode",
                        "gradeLevel",
                        "homeroom",
                        "graduationYear",
                        "email");
        assertThat(column(rows, "patronBarcode")).containsExactly("T-100", "1002", "1001", "1004", "1005", "1007");
        assertThat(column(rows, "patronType"))
                .containsExactly("STAFF", "STUDENT", "STUDENT", "STUDENT", "STUDENT", "STUDENT");
        List<String> ann = rows.stream().filter(r -> r.get(0).equals("1001")).findFirst().orElseThrow();
        assertThat(ann).containsExactly("1001", "STUDENT", "Smith", "Ann", "WAY-HS", "09", HOMEROOM, "2029", STUDENT_EMAIL);
        List<String> tina = rows.get(1);
        assertThat(tina)
                .containsExactly("T-100", "STAFF", "Teacher", "Tina", "WAY-HS", "", "", "", "tina.teacher@wayne.example");
    }

    @Test
    void libraryNeverLeaksSensitiveOrOtherVendorData() {
        String out = text(export(LIBRARY));

        assertThat(out)
                .doesNotContain(DOB, ADDRESS, STATE_ID, GUARDIAN_PHONE, UNKNOWN_SSN, COURT_DETAILS)
                .doesNotContain(MEAL_ANN, MEAL_BOB, GUARDIAN_MARY, GUARDIAN_PAT, RESTRICTED, NO_PICKUP)
                .doesNotContain("rick.retired", "T-200", "Withdrawn")
                .doesNotContainIgnoringCase("iep")
                .doesNotContainIgnoringCase("504")
                .doesNotContainIgnoringCase("mealStatus");
    }

    @Test
    void libraryRefusesAFeedWhereTwoActivePatronsShareABarcode() {
        String collision = PAYLOAD.replace("\"staffId\":\"T-100\"", "\"staffId\":\"1001\"");

        assertThatThrownBy(() -> export(LIBRARY, collision))
                .isInstanceOf(FeedExportException.class)
                .hasMessageContaining("barcode collision")
                .hasMessageNotContaining("1001");
    }

    // ---- visitor -----------------------------------------------------------------------------------------------

    @Test
    void visitorExportsOnlyPickupAuthorizedNonRestrictedGuardiansOfActiveStudents() {
        List<List<String>> rows = parse(export(VISITOR));

        assertThat(rows.get(0))
                .containsExactly(
                        "studentSisId",
                        "studentLastName",
                        "studentFirstName",
                        "schoolCode",
                        "gradeLevel",
                        "guardianName",
                        "relationship",
                        "pickupAuthorized",
                        "custodyAlert");
        assertThat(column(rows, "guardianName")).containsExactly(GUARDIAN_MARY, GUARDIAN_PAT, "'=cmd|' /C calc'!A0");
        assertThat(column(rows, "pickupAuthorized")).containsOnly("Y");
    }

    @Test
    void custodyRestrictedAndNonPickupGuardiansNeverAppearAnywhereInTheVisitorFeed() {
        String out = text(export(VISITOR));

        assertThat(out)
                .doesNotContain(RESTRICTED, NO_PICKUP, UNKNOWN_FLAGS, WITHDRAWN_GUARDIAN, ORPHAN, "BLANKSTATUS_GUARDIAN");
    }

    @Test
    void anyGuardianWhoseSafetyFlagsAreNotExplicitlyCleanIsExcluded() {
        // Every combination except (pickupAuthorized=true, custodyRestricted=false) must be dropped.
        List<String> combos = List.of(
                "\"pickupAuthorized\":true,\"custodyRestricted\":true",
                "\"pickupAuthorized\":false,\"custodyRestricted\":false",
                "\"pickupAuthorized\":false,\"custodyRestricted\":true",
                "\"pickupAuthorized\":true",
                "\"custodyRestricted\":false",
                "\"pickupAuthorized\":null,\"custodyRestricted\":null",
                "\"x\":1");
        for (String combo : combos) {
            String payload = singleGuardianPayload(combo);

            List<List<String>> rows = parse(export(VISITOR, payload));

            assertThat(rows).as(combo).hasSize(1); // header only
        }
        assertThat(parse(export(VISITOR, singleGuardianPayload("\"pickupAuthorized\":true,\"custodyRestricted\":false"))))
                .hasSize(2);
    }

    @Test
    void aRestrictedGuardianListedTwiceIsDroppedEvenWhenTheDuplicateRowLooksClean() {
        String payload =
                """
                {"districtSlug":"wayne-demo","asOfDate":"2026-12-13",
                 "students":[{"sisId":"1","lastName":"A","firstName":"B","schoolCode":"S","gradeLevel":"01",
                              "enrollmentStatus":"ACTIVE","courtOrderRestricted":false}],
                 "guardians":[
                  {"studentSisId":"1","guardianName":"Rex Hale","relationship":"Father",
                   "pickupAuthorized":true,"custodyRestricted":false},
                  {"studentSisId":"1","guardianName":"  rex   HALE ","relationship":"Dad",
                   "pickupAuthorized":true,"custodyRestricted":true},
                  {"studentSisId":"1","guardianName":"Una Hale","relationship":"Mother",
                   "pickupAuthorized":true,"custodyRestricted":false},
                  {"studentSisId":"1","guardianName":"Ivy Hale","relationship":"Aunt",
                   "pickupAuthorized":false,"custodyRestricted":false},
                  {"studentSisId":"1","guardianName":"Ivy Hale","relationship":"Aunt",
                   "pickupAuthorized":true,"custodyRestricted":false}],
                 "staff":[]}
                """;

        List<List<String>> rows = parse(export(VISITOR, payload));

        assertThat(column(rows, "guardianName")).containsExactly("Una Hale");
        assertThat(column(rows, "custodyAlert")).containsExactly("CHECK_OFFICE");
        assertThat(text(export(VISITOR, payload))).doesNotContain("Rex").doesNotContain("Ivy");
    }

    private static String singleGuardianPayload(String flags) {
        return """
                {"districtSlug":"wayne-demo","asOfDate":"2026-12-13",
                 "students":[{"sisId":"1","lastName":"A","firstName":"B","schoolCode":"S","gradeLevel":"01",
                              "enrollmentStatus":"ACTIVE","courtOrderRestricted":false}],
                 "guardians":[{"studentSisId":"1","guardianName":"G","relationship":"Mother",%s}],
                 "staff":[]}
                """
                .formatted(flags);
    }

    @Test
    void courtOrderStudentsGetACheckOfficeAlertWithoutLeakingOrderDetails() {
        List<List<String>> rows = parse(export(VISITOR));
        int sis = rows.get(0).indexOf("studentSisId");
        int alert = rows.get(0).indexOf("custodyAlert");

        // 1001 has a restricted guardian; 1002 has a court-order flag; 1004 is clean.
        assertThat(rows.stream().skip(1).filter(r -> r.get(sis).equals("1001")).map(r -> r.get(alert)))
                .containsExactly("CHECK_OFFICE");
        assertThat(rows.stream().skip(1).filter(r -> r.get(sis).equals("1002")).map(r -> r.get(alert)))
                .containsExactly("CHECK_OFFICE");
        assertThat(rows.stream().skip(1).filter(r -> r.get(sis).equals("1004")).map(r -> r.get(alert)))
                .containsExactly("");
        assertThat(text(export(VISITOR))).doesNotContain(COURT_DETAILS).doesNotContainIgnoringCase("court");
    }

    @Test
    void unknownCourtOrderStatusFailsClosedToAlert() {
        String payload = singleGuardianPayload("\"pickupAuthorized\":true,\"custodyRestricted\":false")
                .replace(",\"courtOrderRestricted\":false", "");

        List<List<String>> rows = parse(export(VISITOR, payload));

        assertThat(column(rows, "custodyAlert")).containsExactly("CHECK_OFFICE");
    }

    @Test
    void visitorNeverLeaksSensitiveOrOtherVendorData() {
        String out = text(export(VISITOR));

        assertThat(out)
                .doesNotContain(DOB, ADDRESS, STATE_ID, GUARDIAN_PHONE, UNKNOWN_SSN, STUDENT_EMAIL)
                .doesNotContain(MEAL_ANN, MEAL_BOB, GRAD_YEAR, HOMEROOM, "tina.teacher", "T-100")
                .doesNotContainIgnoringCase("iep")
                .doesNotContainIgnoringCase("504")
                .doesNotContainIgnoringCase("mealStatus");
    }

    // ---- withdrawn / inactive ----------------------------------------------------------------------------------

    @Test
    void withdrawnAndStatuslessStudentsAndInactiveStaffAreExcludedEverywhere() {
        for (String id : List.of(NUTRITION, LIBRARY, VISITOR)) {
            String out = text(export(id));
            assertThat(out).as(id).doesNotContain("Withdrawn").doesNotContain("Blank").doesNotContain("1003");
            assertThat(out).as(id).doesNotContain("Retired").doesNotContain("T-200");
        }
    }

    // ---- CSV formula injection & RFC-4180 ----------------------------------------------------------------------

    @Test
    void formulaTriggersAreNeutralizedInEveryFeedCell() {
        List<List<String>> nutrition = parse(export(NUTRITION));
        List<String> row = nutrition.stream().filter(r -> r.get(0).equals("1004")).findFirst().orElseThrow();
        assertThat(row.subList(1, 6)).containsExactly("'=SUM(A1)", "'+1", "WAY-MS", "'@IMPORT", "'-1");

        assertThat(text(export(NUTRITION))).doesNotContain(",=SUM", ",+1", ",@IMPORT", ",-1");
        assertThat(text(export(VISITOR))).contains("'=cmd|' /C calc'!A0");
        for (String id : List.of(NUTRITION, LIBRARY, VISITOR)) {
            for (List<String> r : parse(export(id)).subList(1, parse(export(id)).size())) {
                for (String cell : r) {
                    assertThat(cell).as(id).doesNotStartWith("=").doesNotStartWith("+").doesNotStartWith("@");
                    assertThat(cell).as(id).doesNotStartWith("-").doesNotStartWith("\t").doesNotStartWith("\r");
                }
            }
        }
    }

    @Test
    void embeddedQuotesCommasAndNewlinesFollowRfc4180() {
        String out = text(export(NUTRITION));

        assertThat(out).contains("\"O\"\"Brien, Jr\"").contains("Line1 Line2");
        List<List<String>> rows = parse(export(NUTRITION));
        List<String> row = rows.stream().filter(r -> r.get(0).equals("1005")).findFirst().orElseThrow();
        assertThat(row.subList(1, 3)).containsExactly("O\"Brien, Jr", "Line1 Line2");
        assertThat(rows).allSatisfy(r -> assertThat(r).hasSize(7));
    }

    @Test
    void safeCsvWriterEscapeRules() {
        assertThat(SafeCsvWriter.escapeCell("=cmd|' /C calc'!A0", ',')).isEqualTo("'=cmd|' /C calc'!A0");
        assertThat(SafeCsvWriter.escapeCell("=SUM(A1)", ',')).isEqualTo("'=SUM(A1)");
        assertThat(SafeCsvWriter.escapeCell("+1", ',')).isEqualTo("'+1");
        assertThat(SafeCsvWriter.escapeCell("-1", ',')).isEqualTo("'-1");
        assertThat(SafeCsvWriter.escapeCell("@IMPORT", ',')).isEqualTo("'@IMPORT");
        assertThat(SafeCsvWriter.escapeCell("\t=1", ',')).startsWith("'");
        assertThat(SafeCsvWriter.escapeCell("\r=1", ',')).startsWith("'");
        assertThat(SafeCsvWriter.escapeCell("\u0001=1", ',')).isEqualTo("'=1");
        assertThat(SafeCsvWriter.escapeCell("a=1", ',')).isEqualTo("a=1");
        assertThat(SafeCsvWriter.escapeCell("a,b", ',')).isEqualTo("\"a,b\"");
        assertThat(SafeCsvWriter.escapeCell("say \"hi\"", ',')).isEqualTo("\"say \"\"hi\"\"\"");
        assertThat(SafeCsvWriter.escapeCell("=\"x\",1", ',')).isEqualTo("\"'=\"\"x\"\",1\"");
        assertThat(SafeCsvWriter.escapeCell("a\r\nb\nc\rd\te", ',')).isEqualTo("a b c d e");
        assertThat(SafeCsvWriter.escapeCell("a\u0000b\u0007c\u007fd‮e﻿", ',')).isEqualTo("abcde");
        assertThat(SafeCsvWriter.escapeCell("Zoë 日本", ',')).isEqualTo("Zoë 日本");
        // XML-illegal characters: U+FFFE/U+FFFF, noncharacters and lone surrogates are dropped; valid pairs survive.
        assertThat(SafeCsvWriter.escapeCell("a\uFFFEb\uFFFFc\uFDD0d", ',')).isEqualTo("abcd");
        assertThat(SafeCsvWriter.escapeCell("a\uD800b", ',')).isEqualTo("ab");
        assertThat(SafeCsvWriter.escapeCell("a\uDC00b", ',')).isEqualTo("ab");
        assertThat(SafeCsvWriter.escapeCell("x\uD800", ',')).isEqualTo("x");
        assertThat(SafeCsvWriter.escapeCell("ok \uD83D\uDE00!", ',')).isEqualTo("ok \uD83D\uDE00!");
        assertThat(SafeCsvWriter.csv(List.of("n")).row("ok \uD83D\uDE00 \uD800").toBytes())
                .isEqualTo("n\r\nok \uD83D\uDE00 \r\n".getBytes(StandardCharsets.UTF_8))
                .doesNotContain((byte) '?');
        assertThat(SafeCsvWriter.escapeCell(null, ',')).isEmpty();
        assertThat(SafeCsvWriter.escapeCell("", ',')).isEmpty();
    }

    @Test
    void safeCsvWriterTsvUsesTabDelimiterAndCrlf() {
        byte[] bytes = SafeCsvWriter.tsv(List.of("a", "b"))
                .row("=1", "x\ty")
                .row("p,q", "-2")
                .toBytes();

        assertThat(new String(bytes, StandardCharsets.UTF_8)).isEqualTo("a\tb\r\n'=1\tx y\r\np,q\t'-2\r\n");
    }

    @Test
    void safeCsvWriterRejectsRaggedRowsAndEmitsUtf8() {
        SafeCsvWriter writer = SafeCsvWriter.csv(List.of("a", "b"));

        assertThatThrownBy(() -> writer.row("only-one")).isInstanceOf(IllegalArgumentException.class);
        assertThat(SafeCsvWriter.csv(List.of("n")).row("é").toBytes())
                .isEqualTo("n\r\né\r\n".getBytes(StandardCharsets.UTF_8));
    }

    // ---- fail closed -------------------------------------------------------------------------------------------

    @Test
    void missingOrBlankParametersFailClosedForEveryProvider() {
        for (String id : List.of(NUTRITION, LIBRARY, VISITOR)) {
            FeedExportProvider p = provider(id);
            assertThatThrownBy(() -> p.export(null)).isInstanceOf(FeedExportException.class);
            assertThatThrownBy(() -> p.export(Map.of())).isInstanceOf(FeedExportException.class);
            assertThatThrownBy(() -> p.export(Map.of(FeedPayload.PARAM_PAYLOAD, "  \n")))
                    .isInstanceOf(FeedExportException.class);
        }
    }

    @Test
    void malformedAndInvalidPayloadsFailClosedForEveryProvider() {
        List<String> bad = List.of(
                "not json",
                "{",
                "[]",
                "null",
                PAYLOAD + " trailing",
                PAYLOAD.replace("\"districtSlug\": \"wayne-demo\",", "\"districtSlug\": \"a\", \"districtSlug\": \"b\","),
                PAYLOAD.replace("\"districtSlug\": \"wayne-demo\",", ""),
                PAYLOAD.replace("wayne-demo", "../etc/passwd"),
                PAYLOAD.replace("wayne-demo", "  "),
                PAYLOAD.replace("\"asOfDate\": \"2026-12-13\",", ""),
                PAYLOAD.replace("2026-12-13", "13/12/2026"),
                PAYLOAD.replace("\"guardians\": [", "\"guardiansX\": ["),
                PAYLOAD.replace("\"staff\": [", "\"staffX\": ["),
                PAYLOAD.replace("\"students\": [", "\"studentsX\": ["),
                PAYLOAD.replace("\"sisId\":\"1001\"", "\"sisId\":\"  \""),
                PAYLOAD.replace("\"sisId\":\"1002\"", "\"sisId\":\"1001\""),
                PAYLOAD.replace("\"lastName\":\"Smith\"", "\"lastName\":null"),
                PAYLOAD.replace("\"schoolCode\":\"WAY-HS\",\"gradeLevel\":\"09\"", "\"gradeLevel\":\"09\""),
                PAYLOAD.replace("\"graduationYear\":2029", "\"graduationYear\":\"soon\""),
                PAYLOAD.replace("\"graduationYear\":2029", "\"graduationYear\":20290"),
                PAYLOAD.replace("\"guardianName\":\"Mary Smith\"", "\"guardianName\":\"\""),
                PAYLOAD.replace("\"staffId\":\"T-100\"", "\"staffId\":null"));
        for (String id : List.of(NUTRITION, LIBRARY, VISITOR)) {
            for (String payload : bad) {
                assertThatThrownBy(() -> export(id, payload))
                        .as(id + " <- " + payload.substring(0, Math.min(60, payload.length())))
                        .isInstanceOf(FeedExportException.class);
            }
        }
    }

    @Test
    void failureMessagesNeverEchoPayloadContent() {
        String broken = PAYLOAD.replace("\"graduationYear\":2029", "\"graduationYear\":\"Smith-Ann-1001\"");

        assertThatThrownBy(() -> export(NUTRITION, broken))
                .isInstanceOf(FeedExportException.class)
                .hasNoCause()
                .hasMessageNotContaining("Smith")
                .hasMessageNotContaining("1001")
                .hasMessageNotContaining("Ann");
    }

    @Test
    void emptyRosterStillProducesAHeaderOnlyFile() {
        String empty = "{\"districtSlug\":\"wayne-demo\",\"asOfDate\":\"2026-12-13\",\"students\":[],\"guardians\":[],\"staff\":[]}";

        for (String id : List.of(NUTRITION, LIBRARY, VISITOR)) {
            assertThat(parse(export(id, empty))).hasSize(1);
        }
    }
}
