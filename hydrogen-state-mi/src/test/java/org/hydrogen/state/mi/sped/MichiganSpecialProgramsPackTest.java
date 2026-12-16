package org.hydrogen.state.mi.sped;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.hydrogen.spi.reporting.StateReportingPack;
import org.hydrogen.spi.reporting.StateReportingPack.CollectionExportResult;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;
import org.hydrogen.spi.reporting.StateReportingPack.SpecialEducationMsdsDetail;
import org.hydrogen.spi.reporting.StateReportingPack.StudentSubmissionRecord;
import org.hydrogen.spi.reporting.StateReportingPack.ValidationDiagnostic;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.DisabilityCategorySpec;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.MdrEvaluationInput;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.MdrEvaluationResult;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.MedicaidClaimValidationInput;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.MedicaidClaimValidationResult;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.StatutoryClockConfig;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.TransitionAndRightsEvaluation;
import org.hydrogen.state.mi.Michigan2025StatePack;
import org.hydrogen.state.mi.Michigan2026StatePack;
import org.hydrogen.state.mi.msds.MichiganMsdsReportingPack;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Pure-JVM unit proofs for Michigan MARSE disability categories, instructional school-day compliance
 * clocks, IDEA 2-prong MDR &amp; 45-day IAES, Secondary Transition &amp; Age-17/18 Transfer of Rights,
 * Michigan SBS/Medicaid 8-minute unit &amp; Luhn NPI validation, and the CEPI MSDS Special Education XML bridge.
 */
class MichiganSpecialProgramsPackTest {

    private final MichiganSpecialProgramsPack pack = MichiganSpecialProgramsPack.INSTANCE;
    private final StateReportingPack msdsPack = new MichiganMsdsReportingPack();

    @Test
    void statePacksExposeMichiganSpecialProgramsSingletonAndAll13MarseDisabilityCategories() {
        assertThat(new Michigan2025StatePack().specialProgramsPack()).containsSame(MichiganSpecialProgramsPack.INSTANCE);
        assertThat(new Michigan2026StatePack().specialProgramsPack()).containsSame(MichiganSpecialProgramsPack.INSTANCE);

        List<DisabilityCategorySpec> categories = pack.disabilityCategories();
        assertThat(categories).hasSize(13);
        assertThat(categories)
                .extracting(DisabilityCategorySpec::code)
                .containsExactly("CI", "EI", "HI", "VI", "PI", "OHI", "SLI", "ECDD", "SLD", "SXI", "ASD", "TBI", "DB");
        assertThat(categories)
                .extracting(DisabilityCategorySpec::stateMsdsCode)
                .containsExactly("01", "02", "03", "04", "05", "06", "07", "08", "09", "10", "11", "12", "13");
        assertThat(categories).allMatch(DisabilityCategorySpec::ideaEligible);

        // Aliases and 2-digit CEPI codes resolve cleanly to canonical categories.
        assertThat(pack.findDisabilityCategory("AI").orElseThrow().code()).isEqualTo("ASD");
        assertThat(pack.findDisabilityCategory("11").orElseThrow().code()).isEqualTo("ASD");
        assertThat(pack.findDisabilityCategory("DHH").orElseThrow().code()).isEqualTo("HI");
        assertThat(pack.findDisabilityCategory("09").orElseThrow().code()).isEqualTo("SLD");
        assertThat(pack.findDisabilityCategory("UNKNOWN")).isEmpty();

        // LRE setting percentage mapping uses exact BigDecimal boundaries.
        assertThat(pack.lreSettingForGenEdPct(new BigDecimal("80.00")).orElseThrow().stateMsdsCode()).isEqualTo("01");
        assertThat(pack.lreSettingForGenEdPct(new BigDecimal("79.99")).orElseThrow().stateMsdsCode()).isEqualTo("02");
        assertThat(pack.lreSettingForGenEdPct(new BigDecimal("40.00")).orElseThrow().stateMsdsCode()).isEqualTo("02");
        assertThat(pack.lreSettingForGenEdPct(new BigDecimal("39.50")).orElseThrow().stateMsdsCode()).isEqualTo("03");
        assertThat(pack.lreSettingForGenEdPct(new BigDecimal("101.00"))).isEmpty();
    }

    @Test
    void instructionalSchoolDayClockSkipsWeekendsAndHolidaysForAllMarseAndFederalDeadlines() {
        StatutoryClockConfig clocks = pack.statutoryClocks();
        assertThat(clocks.referralResponseSchoolDays()).isEqualTo(10);
        assertThat(clocks.evaluationConsentSchoolDays()).isEqualTo(30);
        assertThat(clocks.evaluationFederalCalendarDays()).isEqualTo(60);
        assertThat(clocks.annualReviewMaxCalendarDays()).isEqualTo(365);
        assertThat(clocks.triennialMaxYears()).isEqualTo(3);
        assertThat(clocks.mdrHearingSchoolDays()).isEqualTo(10);
        assertThat(clocks.mdrTriggerRemovalDays()).isEqualByComparingTo("10.00");
        assertThat(clocks.transitionMinAge()).isEqualTo(16);
        assertThat(clocks.transferOfRightsNoticeAge()).isEqualTo(17);
        assertThat(clocks.flepMonitoringYears()).isEqualTo(4);
        assertThat(clocks.fapeOfferNoticeSchoolDays()).isEqualTo(7);
        assertThat(clocks.parentInitialConsentSchoolDays()).isEqualTo(10);
        assertThat(clocks.iepImplementationSchoolDays()).isEqualTo(15);

        // Michigan MARSE R 340.1721b 7/10/15-school-day post-IEP FAPE clocks skipping Thanksgiving (Nov 26-27).
        Set<LocalDate> marseHolidays = Set.of(LocalDate.of(2026, 11, 26), LocalDate.of(2026, 11, 27));
        // Mon 2026-11-16 + 7 school days: Nov 17(1),18(2),19(3),20(4),23(5),24(6),25(7).
        assertThat(pack.fapeOfferNoticeDueDate(LocalDate.of(2026, 11, 16), Set.of(), marseHolidays))
                .isEqualTo(LocalDate.of(2026, 11, 25));
        // Nov 25 + 10 school days (skipping Nov 26-27): Nov 30(1)..Dec 4(5), Dec 7(6)..Dec 11(10).
        assertThat(pack.parentInitialConsentDueDate(LocalDate.of(2026, 11, 25), Set.of(), marseHolidays))
                .isEqualTo(LocalDate.of(2026, 12, 11));
        // Mon 2026-10-05 + 15 school days (no holidays): Oct 26.
        assertThat(pack.iepImplementationDueDate(LocalDate.of(2026, 10, 5), Set.of(), Set.of()))
                .isEqualTo(LocalDate.of(2026, 10, 26));

        // 10-school-day MARSE referral REED response skipping Thanksgiving Thu/Fri (2026-11-26, 2026-11-27).
        Set<LocalDate> holidays = Set.of(
                LocalDate.of(2026, 11, 26),
                LocalDate.of(2026, 11, 27));
        // Mon 2026-11-16 + 10 school days:
        // Nov 17(1),18(2),19(3),20(4), 23(5),24(6),25(7), [26-27 holiday], 30(8), Dec 1(9), Dec 2(10).
        LocalDate referralDue = pack.referralResponseDueDate(LocalDate.of(2026, 11, 16), Set.of(), holidays);
        assertThat(referralDue).isEqualTo(LocalDate.of(2026, 12, 2));

        // 30-school-day MARSE initial evaluation skipping winter break vs 60-calendar-day federal fallback.
        Set<LocalDate> winterBreak = Set.of(
                LocalDate.of(2026, 12, 21), LocalDate.of(2026, 12, 22), LocalDate.of(2026, 12, 23),
                LocalDate.of(2026, 12, 24), LocalDate.of(2026, 12, 25),
                LocalDate.of(2026, 12, 28), LocalDate.of(2026, 12, 29), LocalDate.of(2026, 12, 30),
                LocalDate.of(2026, 12, 31), LocalDate.of(2027, 1, 1));
        LocalDate consentDate = LocalDate.of(2026, 12, 1);
        // Dec 2-4(3), 7-11(8), 14-18(13), [Dec 21-Jan 1 break], Jan 4-8(18), 11-15(23), 18-22(28), 25(29), 26(30).
        LocalDate marse30DayDue = pack.initialEvaluationDueDate(consentDate, true, Set.of(), winterBreak);
        LocalDate federal60DayFallback = pack.initialEvaluationDueDate(consentDate, false, Set.of(), winterBreak);
        assertThat(marse30DayDue).isEqualTo(LocalDate.of(2027, 1, 26));
        assertThat(federal60DayFallback).isEqualTo(LocalDate.of(2027, 1, 30));
        assertThat(pack.federalEvaluationCeilingDate(consentDate)).isEqualTo(LocalDate.of(2027, 1, 30));

        // Explicit instructionalDates set overrides weekday defaults until its last configured date,
        // while nonSchoolDates always wins if both sets contain a date.
        Set<LocalDate> customCalendar = Set.of(
                LocalDate.of(2026, 10, 5),
                LocalDate.of(2026, 10, 6),
                LocalDate.of(2026, 10, 8)); // Oct 7 omitted as PD day
        // Starting Oct 4: Oct 5(1), Oct 6 skipped by nonSchoolDates, Oct 8(2), then falls back to Mon-Fri -> Oct 9(3).
        LocalDate customDue = pack.addInstructionalDays(
                LocalDate.of(2026, 10, 4),
                3,
                customCalendar,
                Set.of(LocalDate.of(2026, 10, 6)));
        assertThat(customDue).isEqualTo(LocalDate.of(2026, 10, 9));

        // Annual review (365 calendar days), triennial (3 years), and 10-school-day MDR deadline.
        assertThat(pack.annualReviewDueDate(LocalDate.of(2026, 9, 15))).isEqualTo(LocalDate.of(2027, 9, 15));
        assertThat(pack.triennialReevaluationDueDate(LocalDate.of(2026, 9, 15))).isEqualTo(LocalDate.of(2029, 9, 15));
        assertThat(pack.mdrHearingDueDate(LocalDate.of(2026, 11, 16), Set.of(), holidays))
                .isEqualTo(LocalDate.of(2026, 12, 2));

        assertThat(pack.addInstructionalDays(LocalDate.of(2026, 10, 1), 0, Set.of())).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThatThrownBy(() -> pack.addInstructionalDays(LocalDate.of(2026, 10, 1), -1, Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void evaluatesIdeaTwoProngMdrAnd45SchoolDayIaesSpecialCircumstances() {
        // Non-IDEA student without basis of knowledge -> no MDR required.
        MdrEvaluationResult unprotected = pack.evaluateMdr(new MdrEvaluationInput(
                new BigDecimal("12.00"), new BigDecimal("5.00"), false, false, true, false, null));
        assertThat(unprotected.mdrRequired()).isFalse();
        assertThat(unprotected.isManifestation()).isFalse();

        // Protected student below 10 days -> no MDR required.
        MdrEvaluationResult belowTen = pack.evaluateMdr(new MdrEvaluationInput(
                new BigDecimal("9.50"), new BigDecimal("2.00"), true, false, true, false, "none"));
        assertThat(belowTen.mdrRequired()).isFalse();

        // Prong 1 manifestation at 10.00 cumulative days -> return to placement & FBA/BIP required.
        MdrEvaluationResult prong1 = pack.evaluateMdr(new MdrEvaluationInput(
                new BigDecimal("10.00"), new BigDecimal("3.00"), true, false, true, false, null));
        assertThat(prong1.mdrRequired()).isTrue();
        assertThat(prong1.isManifestation()).isTrue();
        assertThat(prong1.requiresReturnToPlacement()).isTrue();
        assertThat(prong1.eligibleFor45DayIaes()).isFalse();
        assertThat(prong1.recommendedFbaBipAction()).isEqualTo(SpecialProgramsCompliancePack.FBA_BIP_CONDUCT_NEW);
        assertThat(prong1.statutoryCitations()).contains("34 CFR 300.530(e)", "34 CFR 300.530(f)", "MARSE R 340.1724f");

        // Prong 2 failure to implement IEP with basis of knowledge -> manifestation + remedy citation.
        MdrEvaluationResult prong2 = pack.evaluateMdr(new MdrEvaluationInput(
                new BigDecimal("11.00"), new BigDecimal("11.00"), false, true, false, true, null));
        assertThat(prong2.mdrRequired()).isTrue();
        assertThat(prong2.isManifestation()).isTrue();
        assertThat(prong2.requiresReturnToPlacement()).isTrue();
        assertThat(prong2.statutoryCitations()).contains("34 CFR 300.534", "34 CFR 300.530(e)(3)");

        // Not a manifestation -> standard discipline with continued FAPE services, no mandatory return.
        MdrEvaluationResult notManifestation = pack.evaluateMdr(new MdrEvaluationInput(
                new BigDecimal("10.50"), new BigDecimal("4.00"), true, false, false, false, null));
        assertThat(notManifestation.mdrRequired()).isTrue();
        assertThat(notManifestation.isManifestation()).isFalse();
        assertThat(notManifestation.requiresReturnToPlacement()).isFalse();
        assertThat(notManifestation.eligibleFor45DayIaes()).isFalse();
        assertThat(notManifestation.statutoryCitations()).contains("34 CFR 300.530(c)", "34 CFR 300.530(d)");

        // 45-school-day IAES special circumstances (weapons, drugs/illegal_drugs, serious_bodily_injury):
        // Even when conduct IS a manifestation, student need not be returned to prior placement.
        for (String circumstance : List.of("weapons", "drugs", "illegal_drugs", "serious_bodily_injury")) {
            MdrEvaluationResult iaes = pack.evaluateMdr(new MdrEvaluationInput(
                    new BigDecimal("3.00"), new BigDecimal("3.00"), true, false, true, false, circumstance));
            assertThat(iaes.mdrRequired()).isTrue();
            assertThat(iaes.isManifestation()).isTrue();
            assertThat(iaes.eligibleFor45DayIaes()).isTrue();
            assertThat(iaes.requiresReturnToPlacement()).isFalse();
            assertThat(iaes.statutoryCitations()).contains("34 CFR 300.530(g)");
        }

        // Unsupported special circumstance is rejected fail-closed.
        assertThatThrownBy(() -> pack.evaluateMdr(new MdrEvaluationInput(
                new BigDecimal("5.00"), new BigDecimal("5.00"), true, false, false, false, "dress_code")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void evaluatesSecondaryTransitionAndAge17To18TransferOfRights() {
        LocalDate dob = LocalDate.of(2012, 6, 15);

        // Age 13 at meeting, turns 14 during IEP: not triggered under federal 16, triggered under MI age-14 config.
        TransitionAndRightsEvaluation age13Default = pack.evaluateTransitionAndRights(
                dob, LocalDate.of(2026, 2, 1), LocalDate.of(2027, 1, 31), null, false);
        assertThat(age13Default.ageOnReferenceDate()).isEqualTo(13);
        assertThat(age13Default.ageAtIepEndDate()).isEqualTo(14);
        assertThat(age13Default.secondaryTransitionRequired()).isFalse();
        assertThat(age13Default.transferOfRightsNoticeRequired()).isFalse();
        assertThat(age13Default.adultRightsTransferred()).isFalse();

        TransitionAndRightsEvaluation age13Mi14 = pack.evaluateTransitionAndRights(
                dob, LocalDate.of(2026, 2, 1), LocalDate.of(2027, 1, 31), 14, false);
        assertThat(age13Mi14.secondaryTransitionRequired()).isTrue();
        assertThat(age13Mi14.statutoryCitations()).contains("34 CFR 300.320(b)", "MARSE R 340.1721e");

        // Age 16 turning 17 during IEP -> transfer-of-rights notice required one year prior to age 18.
        TransitionAndRightsEvaluation age16To17 = pack.evaluateTransitionAndRights(
                dob, LocalDate.of(2028, 9, 1), LocalDate.of(2029, 8, 31), 16, false);
        assertThat(age16To17.secondaryTransitionRequired()).isTrue();
        assertThat(age16To17.transferOfRightsNoticeRequired()).isTrue();
        assertThat(age16To17.adultRightsTransferred()).isFalse();
        assertThat(age16To17.eighteenthBirthday()).isEqualTo(LocalDate.of(2030, 6, 15));
        assertThat(age16To17.statutoryCitations()).contains("34 CFR 300.320(b)", "34 CFR 300.320(c)");

        // Age 18 without court guardianship -> educational rights transfer to adult student.
        TransitionAndRightsEvaluation age18Adult = pack.evaluateTransitionAndRights(
                dob, LocalDate.of(2030, 9, 1), LocalDate.of(2031, 6, 1), 16, false);
        assertThat(age18Adult.adultRightsTransferred()).isTrue();
        assertThat(age18Adult.statutoryCitations()).contains("34 CFR 300.520");

        // Age 18 WITH court guardianship on file -> adult rights do NOT transfer automatically.
        TransitionAndRightsEvaluation age18Guarded = pack.evaluateTransitionAndRights(
                dob, LocalDate.of(2030, 9, 1), LocalDate.of(2031, 6, 1), 16, true);
        assertThat(age18Guarded.adultRightsTransferred()).isFalse();
        assertThat(age18Guarded.transferOfRightsNoticeRequired()).isTrue();
    }

    @Test
    void validatesMichiganSbsMedicaidClaimsLuhnNpiEightMinuteUnitsAndSupervisedCosign() {
        // CMS Luhn-checked NPI verification.
        assertThat(MichiganSpecialProgramsPack.isValidNpi("1234567893")).isTrue();
        assertThat(MichiganSpecialProgramsPack.isValidNpi("1245319599")).isTrue();
        assertThat(MichiganSpecialProgramsPack.isValidNpi("1234567890")).isFalse();
        assertThat(MichiganSpecialProgramsPack.isValidNpi("12345")).isFalse();

        // Exact Medicaid 8-minute rule unit boundaries (zero float/double).
        assertThat(MichiganSpecialProgramsPack.calculateEightMinuteUnits(new BigDecimal("7.99"))).isEqualByComparingTo("0.00");
        assertThat(MichiganSpecialProgramsPack.calculateEightMinuteUnits(new BigDecimal("8.00"))).isEqualByComparingTo("1.00");
        assertThat(MichiganSpecialProgramsPack.calculateEightMinuteUnits(new BigDecimal("22.50"))).isEqualByComparingTo("1.00");
        assertThat(MichiganSpecialProgramsPack.calculateEightMinuteUnits(new BigDecimal("23.00"))).isEqualByComparingTo("2.00");
        assertThat(MichiganSpecialProgramsPack.calculateEightMinuteUnits(new BigDecimal("37.00"))).isEqualByComparingTo("2.00");
        assertThat(MichiganSpecialProgramsPack.calculateEightMinuteUnits(new BigDecimal("38.00"))).isEqualByComparingTo("3.00");
        assertThat(MichiganSpecialProgramsPack.calculateEightMinuteUnits(new BigDecimal("52.00"))).isEqualByComparingTo("3.00");
        assertThat(MichiganSpecialProgramsPack.calculateEightMinuteUnits(new BigDecimal("53.00"))).isEqualByComparingTo("4.00");

        // Valid timed OT individual session (30 min -> 2.00 units) with supervised COTA co-signed.
        MedicaidClaimValidationResult validTimed = pack.validateMedicaidClaim(new MedicaidClaimValidationInput(
                "ot", true, true, true, true,
                "97530", "F82", new BigDecimal("30.00"), 1,
                "1234567893", "1245319599"));
        assertThat(validTimed.billable()).isTrue();
        assertThat(validTimed.computedUnits()).isEqualByComparingTo("2.00");
        assertThat(validTimed.blockingErrors()).isEmpty();

        // Valid untimed group SLP session (92508 with groupSize = 3 -> 1.00 unit).
        MedicaidClaimValidationResult validGroupSlp = pack.validateMedicaidClaim(new MedicaidClaimValidationInput(
                "slp", false, false, true, true,
                "92508", "F80.9", new BigDecimal("30.00"), 3,
                "1234567893", null));
        assertThat(validGroupSlp.billable()).isTrue();
        assertThat(validGroupSlp.computedUnits()).isEqualByComparingTo("1.00");

        // Group SLP using individual CPT 92507 is rejected.
        MedicaidClaimValidationResult wrongGroupCpt = pack.validateMedicaidClaim(new MedicaidClaimValidationInput(
                "slp", false, false, true, true,
                "92507", "F80.9", new BigDecimal("30.00"), 3,
                "1234567893", null));
        assertThat(wrongGroupCpt.billable()).isFalse();
        assertThat(wrongGroupCpt.computedUnits()).isEqualByComparingTo("0.00");
        assertThat(wrongGroupCpt.blockingErrors()).anyMatch(e -> e.contains("92508"));

        // Supervised provider without co-sign, missing consent, missing physician order, invalid NPI,
        // bad ICD-10, and < 8 timed minutes all fail closed with specific blocking errors.
        MedicaidClaimValidationResult blocked = pack.validateMedicaidClaim(new MedicaidClaimValidationInput(
                "pt", true, false, false, false,
                "97110", "BAD-ICD", new BigDecimal("7.00"), 1,
                "1234567890", "9999999999"));
        assertThat(blocked.billable()).isFalse();
        assertThat(blocked.computedUnits()).isEqualByComparingTo("0.00");
        assertThat(blocked.blockingErrors())
                .anyMatch(e -> e.contains("consent"))
                .anyMatch(e -> e.contains("physician"))
                .anyMatch(e -> e.contains("Rendering provider NPI"))
                .anyMatch(e -> e.contains("co-signed"))
                .anyMatch(e -> e.contains("supervising provider NPI"))
                .anyMatch(e -> e.contains("ICD-10-CM"))
                .anyMatch(e -> e.contains("8-minute"));
    }

    @Test
    void cepiMsdsBridgeEmitsFullSpecialEducationXmlWhenSuppliedAndPreservesLegacyOutputWhenAbsent() throws Exception {
        DistrictSubmittingHeader header = new DistrictSubmittingHeader(
                "82015",
                "Plymouth-Canton Community Schools",
                "2026-2027",
                LocalDate.of(2026, 10, 7),
                "District");

        StudentSubmissionRecord iepStudent = new StudentSubmissionRecord(
                501L, "SIS-501", "9012345678", "Rivera", "Sofia", "M",
                LocalDate.of(2014, 4, 12), "F", "07", "04123",
                LocalDate.of(2026, 8, 31), null, "01", null, "14",
                new BigDecimal("1.00"), "home", 180, 25, 0, 0,
                true, true, false, false, false);

        // Legacy 4-arg call emits unchanged minimal <SpecialEducation> block.
        CollectionExportResult legacyExport = msdsPack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_FALL_GENERAL,
                header,
                List.of(iepStudent),
                List.of());
        assertThat(legacyExport.ok()).isTrue();
        Document legacyDoc = parseXmlSecurely(legacyExport.content());
        assertThat(firstChildTagText(legacyDoc, "SpecialEducation", "Participating")).isEqualTo("true");
        assertThat(firstChildTagText(legacyDoc, "SpecialEducation", "InitialIEP")).isEqualTo("ActiveIEP");
        assertThat(legacyDoc.getElementsByTagName("PrimaryDisability").getLength()).isZero();

        // Enriched 5-arg call emits full CEPI MSDS Special Education elements with 2-digit CEPI codes.
        SpecialEducationMsdsDetail detail = new SpecialEducationMsdsDetail(
                501L,
                "ASD",
                List.of("SLI", "OHI"),
                "GEN_ED_80_PLUS",
                "194",
                LocalDate.of(2022, 10, 14),
                LocalDate.of(2026, 9, 20),
                true,
                null,
                null);

        CollectionExportResult enrichedExport = msdsPack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_FALL_GENERAL,
                header,
                List.of(iepStudent),
                List.of(),
                Map.of(501L, detail));
        assertThat(enrichedExport.ok()).isTrue();
        assertThat(enrichedExport.diagnostics()).isEmpty();

        Document enrichedDoc = parseXmlSecurely(enrichedExport.content());
        Element spedBlock = (Element) enrichedDoc.getElementsByTagName("SpecialEducation").item(0);
        assertThat(childTexts(spedBlock, "Participating")).containsExactly("true");
        assertThat(childTexts(spedBlock, "InitialIEP")).containsExactly("ActiveIEP");
        assertThat(childTexts(spedBlock, "PrimaryDisability")).containsExactly("11");
        assertThat(childTexts(spedBlock, "SecondaryDisability")).containsExactly("07", "06");
        assertThat(childTexts(spedBlock, "EducationalSetting")).containsExactly("01");
        assertThat(childTexts(spedBlock, "PrimaryProgramService")).containsExactly("194");
        assertThat(childTexts(spedBlock, "InitialIEPDate")).containsExactly("2022-10-14");
        assertThat(childTexts(spedBlock, "PlanReviewDate")).containsExactly("2026-09-20");
        assertThat(childTexts(spedBlock, "SpecializedTransportation")).containsExactly("true");
        assertThat(spedBlock.getElementsByTagName("SpecialEdExitDate").getLength()).isZero();

        // SRM collection with Special Education exit date and exit reason.
        SpecialEducationMsdsDetail exitedDetail = new SpecialEducationMsdsDetail(
                501L,
                "SLD",
                List.of(),
                "02",
                "110",
                LocalDate.of(2023, 3, 10),
                LocalDate.of(2026, 3, 1),
                false,
                LocalDate.of(2026, 11, 5),
                "30");
        CollectionExportResult srmExport = msdsPack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_SRM,
                header,
                List.of(iepStudent),
                List.of(),
                Map.of(501L, exitedDetail));
        assertThat(srmExport.ok()).isTrue();
        Document srmDoc = parseXmlSecurely(srmExport.content());
        Element srmSped = (Element) srmDoc.getElementsByTagName("SpecialEducation").item(0);
        assertThat(childTexts(srmSped, "PrimaryDisability")).containsExactly("09");
        assertThat(childTexts(srmSped, "EducationalSetting")).containsExactly("02");
        assertThat(childTexts(srmSped, "SpecialEdExitDate")).containsExactly("2026-11-05");
        assertThat(childTexts(srmSped, "SpecialEdExitReason")).containsExactly("30");

        // Fail-closed validation rejects invalid disability, duplicate disability, invalid LRE, and missing exit code.
        SpecialEducationMsdsDetail invalidDetail = new SpecialEducationMsdsDetail(
                501L,
                "BAD_CODE",
                List.of("SLD", "SLD"),
                "99",
                "194",
                LocalDate.of(2026, 5, 1),
                LocalDate.of(2026, 4, 1),
                false,
                LocalDate.of(2026, 4, 15),
                null);
        CollectionExportResult failedExport = msdsPack.generateCollection(
                MichiganMsdsReportingPack.COLLECTION_FALL_GENERAL,
                header,
                List.of(iepStudent),
                List.of(),
                Map.of(501L, invalidDetail));
        assertThat(failedExport.ok()).isFalse();
        assertThat(failedExport.content()).isEmpty();
        assertThat(failedExport.diagnostics())
                .filteredOn(d -> "ERROR".equals(d.severity()))
                .extracting(ValidationDiagnostic::code)
                .contains(
                        "INVALID_PRIMARY_DISABILITY",
                        "DUPLICATE_DISABILITY_CODE",
                        "INVALID_LRE_SETTING",
                        "PLAN_REVIEW_BEFORE_INITIAL_IEP",
                        "MISSING_SPED_EXIT_CODE",
                        "SPED_EXIT_BEFORE_INITIAL_IEP");
    }

    private static Document parseXmlSecurely(byte[] xmlBytes) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setExpandEntityReferences(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        return builder.parse(new ByteArrayInputStream(xmlBytes));
    }

    private static String firstChildTagText(Document doc, String containerTag, String leafTag) {
        Element container = (Element) doc.getElementsByTagName(containerTag).item(0);
        return container.getElementsByTagName(leafTag).item(0).getTextContent();
    }

    private static List<String> childTexts(Element parent, String tagName) {
        NodeList nodes = parent.getElementsByTagName(tagName);
        java.util.ArrayList<String> out = new java.util.ArrayList<>(nodes.getLength());
        for (int i = 0; i < nodes.getLength(); i++) {
            out.add(nodes.item(i).getTextContent());
        }
        return out;
    }
}
