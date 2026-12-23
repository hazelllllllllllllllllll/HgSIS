package org.hydrogen.state.oh.emis;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.hydrogen.spi.reporting.StateReportingPack.CourseLinkRecord;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;
import org.hydrogen.spi.reporting.StateReportingPack.SpecialEducationMsdsDetail;
import org.hydrogen.spi.reporting.StateReportingPack.StudentSubmissionRecord;
import org.junit.jupiter.api.Test;

/**
 * Pure-JVM fixed-width column offset, length, sanitization, and deterministic ordering tests for all 7 ODEW EMIS
 * flat-file writers ({@code FD}, {@code FN}, {@code FS}, {@code GI}, {@code GQ}, {@code CN}, {@code LN}) and
 * {@link EmisFlatFileFormatter}.
 */
class OhioEmisFlatFileWriterTest {

    private static final DistrictSubmittingHeader HEADER = new DistrictSubmittingHeader(
            "043802",
            "Columbus City Schools",
            "2026-2027",
            LocalDate.of(2026, 10, 7),
            "District");

    @Test
    void formatterStripsControlCharactersAndFormatsDecimalsWithHalfUp() {
        assertThat(EmisFlatFileFormatter.sanitize("Smith\r\nFAKE\u0000\tJr.")).isEqualTo("SmithFAKE Jr.");
        assertThat(EmisFlatFileFormatter.padRight("AB\r\nC", 6)).isEqualTo("ABC   ");
        assertThat(EmisFlatFileFormatter.padLeftZero("42", 6)).isEqualTo("000042");
        assertThat(EmisFlatFileFormatter.formatFiscalYear("2026-2027", null)).isEqualTo("2027");
        assertThat(EmisFlatFileFormatter.formatFiscalYear(null, LocalDate.of(2026, 10, 7))).isEqualTo("2027");
        assertThat(EmisFlatFileFormatter.formatFiscalYear(null, LocalDate.of(2027, 2, 10))).isEqualTo("2027");
        assertThat(EmisFlatFileFormatter.formatDate(LocalDate.of(2026, 8, 24))).isEqualTo("20260824");
        assertThat(EmisFlatFileFormatter.formatDate(null)).isEqualTo("00000000");
        assertThat(EmisFlatFileFormatter.formatDecimalFixed(new BigDecimal("0.33335"), 6, 4)).isEqualTo("0.3334");
        assertThat(EmisFlatFileFormatter.formatDecimalFixed(new BigDecimal("150"), 7, 2)).isEqualTo("0150.00");
        assertThat(EmisFlatFileFormatter.formatPercentOfTime(new BigDecimal("0.605"))).isEqualTo("061");
        assertThat(EmisFlatFileFormatter.formatPercentOfTime(new BigDecimal("1.00"))).isEqualTo("100");
    }

    @Test
    void fdWriterEmitsExactFixedWidthColumnsForAttendanceHoursGradeAndFlags() {
        StudentSubmissionRecord student = new StudentSubmissionRecord(
                101L, "SIS-101", "OH1234567", "Alvarez", "Sofia", "M",
                LocalDate.of(2012, 5, 10), "F", "09", "012345",
                LocalDate.of(2026, 8, 24), null, "01", null, "1",
                new BigDecimal("1.00"), "home", 180, 25, 2, 1,
                true, true, true, false, true);
        Map<Long, SpecialEducationMsdsDetail> sped = Map.of(
                101L, new SpecialEducationMsdsDetail(
                        101L, "10", List.of(), "IE13", "211000",
                        LocalDate.of(2024, 9, 1), null, false, null, null));

        List<String> lines = EmisFdWriter.formatLines(HEADER, List.of(student), sped);
        assertThat(lines).hasSize(1);
        String line = lines.getFirst();
        assertThat(line).hasSize(EmisFdWriter.RECORD_LENGTH);
        assertThat(line.substring(0, 2)).isEqualTo("FD");
        assertThat(line.substring(2, 6)).isEqualTo("2027");
        assertThat(line.substring(6, 7)).isEqualTo("S");
        assertThat(line.substring(7, 13)).isEqualTo("043802");
        assertThat(line.substring(13, 22)).isEqualTo("OH1234567");
        assertThat(line.substring(22, 30)).isEqualTo("20260824");
        assertThat(line.substring(30, 36)).isEqualTo("012345");
        assertThat(line.substring(36, 38)).isEqualTo("09");
        assertThat(line.substring(38, 45)).isEqualTo("0150.00"); // 25 * 6.00
        assertThat(line.substring(45, 52)).isEqualTo("0012.00"); // 2 * 6.00
        assertThat(line.substring(52, 59)).isEqualTo("0006.00"); // 1 * 6.00
        assertThat(line.substring(59, 60)).isEqualTo("1");       // economically disadvantaged
        assertThat(line.substring(60, 61)).isEqualTo("Y");       // English learner
        assertThat(line.substring(61, 62)).isEqualTo("N");       // homeless
        assertThat(line.substring(62, 64)).isEqualTo("10");      // disability code
        assertThat(line.substring(64, 80)).isEqualTo("SIS-101         ");
    }

    @Test
    void fnWriterEmitsExactFixedWidthCohortPathwayAndFiscalYearFlags() {
        StudentSubmissionRecord grade10 = new StudentSubmissionRecord(
                201L, "SIS-201", "OH2345678", "Brooks", "Liam", null,
                LocalDate.of(2011, 2, 14), "M", "10", "012345",
                LocalDate.of(2026, 8, 24), null, "01", null, "1",
                new BigDecimal("1.00"), "home", 180, 20, 0, 0,
                true, true, false, true, false);
        Map<Long, SpecialEducationMsdsDetail> sped = Map.of(
                201L, new SpecialEducationMsdsDetail(
                        201L, "08", List.of(), "IE13", "211000",
                        LocalDate.of(2023, 10, 5), null, false, null, null));

        List<String> lines = EmisFnWriter.formatLines(HEADER, List.of(grade10), sped);
        assertThat(lines).hasSize(1);
        String line = lines.getFirst();
        assertThat(line).hasSize(EmisFnWriter.RECORD_LENGTH);
        assertThat(line.substring(0, 2)).isEqualTo("FN");
        assertThat(line.substring(2, 6)).isEqualTo("2027");
        assertThat(line.substring(13, 22)).isEqualTo("OH2345678");
        assertThat(line.substring(22, 26)).isEqualTo("2029");     // FY 2027 + (12 - 10)
        assertThat(line.substring(26, 28)).isEqualTo("02");       // IEP pathway
        assertThat(line.substring(28, 32)).isEqualTo("YNNY");     // IEP=Y, EL=N, EconDis=N, Homeless=Y
        assertThat(line.substring(32, 36)).isEqualTo("0180");
        assertThat(line.substring(36, 44)).isEqualTo("20231005");
        assertThat(line.substring(44, 48)).isEqualTo("IE13");
        assertThat(line.substring(48, 64)).isEqualTo("SIS-201         ");
        assertThat(EmisFnWriter.computeCohortYear("2027", "KG")).isEqualTo("2039");
        assertThat(EmisFnWriter.computeCohortYear("2027", "12")).isEqualTo("2027");
    }

    @Test
    void fsWriterEmitsExactFixedWidthStandingDatesResidencyAndFte() {
        StudentSubmissionRecord standing = new StudentSubmissionRecord(
                301L, "SIS-301", "OH3456789", "Chen", "Wei", null,
                LocalDate.of(2010, 9, 1), "M", "11", "012345",
                LocalDate.of(2026, 8, 24), LocalDate.of(2026, 12, 18), "01", "41", "2",
                new BigDecimal("0.60"), "jvsd", 180, 75, 0, 0,
                true, false, false, false, false);

        List<String> lines = EmisFsWriter.formatLines(HEADER, List.of(standing));
        assertThat(lines).hasSize(1);
        String line = lines.getFirst();
        assertThat(line).hasSize(EmisFsWriter.RECORD_LENGTH);
        assertThat(line.substring(0, 2)).isEqualTo("FS");
        assertThat(line.substring(7, 13)).isEqualTo("043802");
        assertThat(line.substring(13, 22)).isEqualTo("OH3456789");
        assertThat(line.substring(22, 28)).isEqualTo("012345");
        assertThat(line.substring(28, 36)).isEqualTo("20260824");
        assertThat(line.substring(36, 38)).isEqualTo("01");
        assertThat(line.substring(38, 46)).isEqualTo("20261218");
        assertThat(line.substring(46, 48)).isEqualTo("41");
        assertThat(line.substring(48, 49)).isEqualTo("2");
        assertThat(line.substring(49, 52)).isEqualTo("060");
        assertThat(line.substring(52, 58)).isEqualTo("0.6000");
        assertThat(line.substring(58, 68)).isEqualTo("JVSD      ");
        assertThat(line.substring(68, 84)).isEqualTo("SIS-301         ");
    }

    @Test
    void giWriterSanitizesNewlineInjectionAndPreservesExactRecordWidth() {
        StudentSubmissionRecord hostileName = new StudentSubmissionRecord(
                401L, "SIS-401", "OH4567890", "O'Brien\r\nFS2027S043802", "Elena\nGrace", "R\tL",
                LocalDate.of(2013, 1, 9), "f", "08", "012345",
                LocalDate.of(2026, 8, 24), null, "01", null, "1",
                new BigDecimal("1.00"), "home", 180, 25, 0, 0,
                true, false, false, false, false);

        byte[] bytes = EmisGiWriter.write(HEADER, List.of(hostileName));
        List<String> lines = new String(bytes, StandardCharsets.UTF_8).lines().toList();
        assertThat(lines).hasSize(1);
        String line = lines.getFirst();
        assertThat(line).hasSize(EmisGiWriter.RECORD_LENGTH);
        assertThat(line.substring(0, 2)).isEqualTo("GI");
        assertThat(line.substring(13, 22)).isEqualTo("OH4567890");
        assertThat(line.substring(22, 52)).startsWith("O'BrienFS2027S043802");
        assertThat(line.substring(52, 72)).isEqualTo("ElenaGrace          ");
        assertThat(line.substring(72, 87)).isEqualTo("R L            ");
        assertThat(line.substring(87, 95)).isEqualTo("20130109");
        assertThat(line.substring(95, 96)).isEqualTo("F");
        assertThat(line.substring(96, 98)).isEqualTo("**");
        assertThat(line.substring(98, 112)).isEqualTo("SIS-401       ");
    }

    @Test
    void gqWriterEmitsSortedProgramCodesForIep504TitleIElHomelessAndFoster() {
        StudentSubmissionRecord multiProgram = new StudentSubmissionRecord(
                501L, "SIS-501", "OH5678901", "Diaz", "Mateo", null,
                LocalDate.of(2012, 7, 22), "M", "09", "012345",
                LocalDate.of(2026, 8, 24), null, "01", null, "1",
                new BigDecimal("1.00"), "foster_504", 180, 25, 0, 0,
                true, true, true, true, true);
        Map<Long, SpecialEducationMsdsDetail> sped = Map.of(
                501L, new SpecialEducationMsdsDetail(
                        501L, "10", List.of(), "IE13", "211000",
                        LocalDate.of(2025, 1, 15), null, true, null, null));

        List<String> lines = EmisGqWriter.formatLines(HEADER, List.of(multiProgram), sped);
        assertThat(lines).hasSize(7);
        assertThat(lines).allSatisfy(l -> assertThat(l).hasSize(EmisGqWriter.RECORD_LENGTH));
        assertThat(lines).extracting(l -> l.substring(22, 28)).containsExactly(
                EmisGqWriter.PROGRAM_IEP,
                EmisGqWriter.PROGRAM_SPED_TRANSPORT,
                EmisGqWriter.PROGRAM_SECTION_504,
                EmisGqWriter.PROGRAM_TITLE_I,
                EmisGqWriter.PROGRAM_ENGLISH_LEARNER,
                EmisGqWriter.PROGRAM_HOMELESS,
                EmisGqWriter.PROGRAM_FOSTER_CARE);
        // IEP row uses initialIepDate
        assertThat(lines.getFirst().substring(28, 36)).isEqualTo("20250115");
    }

    @Test
    void cnAndLnWritersEmitExactFixedWidthCourseMasterAndStudentCourseRecords() {
        CourseLinkRecord classroom = new CourseLinkRecord(
                601L, "OH6789012", "012345", null, "ALG-101", "110050", "Algebra I",
                "OH112233", "CP", new BigDecimal("1.00"), new BigDecimal("1.00"), "A", false, false);
        CourseLinkRecord duplicateCourseOtherStudent = new CourseLinkRecord(
                602L, "OH6789013", "012345", null, "ALG-101", "110050", "Algebra I",
                "OH112233", "IP", new BigDecimal("1.00"), new BigDecimal("0.50"), "B", false, false);
        CourseLinkRecord virtualNoCredit = new CourseLinkRecord(
                601L, "OH6789012", "012345", "099888", "CS-200", "290200", "Computer Science Online",
                "OH445566", "CF", new BigDecimal("0.50"), BigDecimal.ZERO, "F", false, true);

        // CN deduplicates ALG-101 into 1 master row + 1 CS-200 row = 2 rows
        List<String> cnLines = EmisCnWriter.formatLines(HEADER, List.of(virtualNoCredit, duplicateCourseOtherStudent, classroom));
        assertThat(cnLines).hasSize(2);
        assertThat(cnLines).allSatisfy(l -> assertThat(l).hasSize(EmisCnWriter.RECORD_LENGTH));
        String algCn = cnLines.get(0);
        assertThat(algCn.substring(0, 2)).isEqualTo("CN");
        assertThat(algCn.substring(6, 7)).isEqualTo("L");
        assertThat(algCn.substring(13, 19)).isEqualTo("012345");
        assertThat(algCn.substring(19, 34)).isEqualTo("ALG-101        ");
        assertThat(algCn.substring(34, 40)).isEqualTo("110050");
        assertThat(algCn.substring(40, 45)).isEqualTo("01.00");
        assertThat(algCn.substring(45, 47)).isEqualTo("CI");
        assertThat(algCn.substring(47, 53)).isEqualTo("******");
        assertThat(algCn.substring(53, 62)).isEqualTo("OH112233 ");
        assertThat(algCn.substring(62, 92)).startsWith("Algebra I");

        String csCn = cnLines.get(1);
        assertThat(csCn.substring(45, 47)).isEqualTo("OL");
        assertThat(csCn.substring(47, 53)).isEqualTo("099888");

        // LN emits all 3 student-course records in deterministic order with F/N/P credit indicators
        List<String> lnLines = EmisLnWriter.formatLines(HEADER, List.of(duplicateCourseOtherStudent, virtualNoCredit, classroom));
        assertThat(lnLines).hasSize(3);
        assertThat(lnLines).allSatisfy(l -> assertThat(l).hasSize(EmisLnWriter.RECORD_LENGTH));

        String lnFull = lnLines.get(0); // OH6789012 + ALG-101
        assertThat(lnFull.substring(0, 2)).isEqualTo("LN");
        assertThat(lnFull.substring(13, 22)).isEqualTo("OH6789012");
        assertThat(lnFull.substring(28, 43)).isEqualTo("ALG-101        ");
        assertThat(lnFull.substring(43, 48)).isEqualTo("01.00");
        assertThat(lnFull.substring(48, 53)).isEqualTo("01.00");
        assertThat(lnFull.substring(53, 54)).isEqualTo("F");
        assertThat(lnFull.substring(54, 56)).isEqualTo("CP");
        assertThat(lnFull.substring(56, 60)).isEqualTo("A   ");
        assertThat(lnFull.substring(60, 62)).isEqualTo("CI");
        assertThat(lnFull.substring(62, 68)).isEqualTo("110050");

        String lnNone = lnLines.get(1); // OH6789012 + CS-200
        assertThat(lnNone.substring(53, 54)).isEqualTo("N");
        assertThat(lnNone.substring(54, 56)).isEqualTo("CF");
        assertThat(lnNone.substring(60, 62)).isEqualTo("OL");

        String lnPartial = lnLines.get(2); // OH6789013 + ALG-101
        assertThat(lnPartial.substring(13, 22)).isEqualTo("OH6789013");
        assertThat(lnPartial.substring(53, 54)).isEqualTo("P");
        assertThat(lnPartial.substring(54, 56)).isEqualTo("IP");
    }

    @Test
    void shuffledInputsProduceByteForByteIdenticalOutputAcrossAllWriters() {
        StudentSubmissionRecord s1 = new StudentSubmissionRecord(
                1L, "SIS-1", "OH1000001", "Adams", "Zoe", null,
                LocalDate.of(2012, 1, 1), "F", "09", "012345",
                LocalDate.of(2026, 8, 24), null, "01", null, "1",
                new BigDecimal("1.00"), "home", 180, 20, 0, 0,
                true, true, false, false, true);
        StudentSubmissionRecord s2 = new StudentSubmissionRecord(
                2L, "SIS-2", "OH2000002", "Baker", "Ian", null,
                LocalDate.of(2012, 2, 2), "M", "10", "012345",
                LocalDate.of(2026, 8, 24), null, "01", null, "1",
                new BigDecimal("1.00"), "home", 180, 22, 1, 0,
                true, false, true, false, false);

        assertThat(EmisGiWriter.write(HEADER, List.of(s1, s2)))
                .isEqualTo(EmisGiWriter.write(HEADER, List.of(s2, s1)));
        assertThat(EmisFsWriter.write(HEADER, List.of(s1, s2)))
                .isEqualTo(EmisFsWriter.write(HEADER, List.of(s2, s1)));
        assertThat(EmisFdWriter.write(HEADER, List.of(s1, s2), Map.of()))
                .isEqualTo(EmisFdWriter.write(HEADER, List.of(s2, s1), Map.of()));
        assertThat(EmisFnWriter.write(HEADER, List.of(s1, s2), Map.of()))
                .isEqualTo(EmisFnWriter.write(HEADER, List.of(s2, s1), Map.of()));
        assertThat(EmisGqWriter.write(HEADER, List.of(s1, s2), Map.of()))
                .isEqualTo(EmisGqWriter.write(HEADER, List.of(s2, s1), Map.of()));
    }
}
