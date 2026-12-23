package org.hydrogen.domain.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.hydrogen.domain.messaging.FamilyMessageTranslator.AiProviderTranslator;
import org.hydrogen.domain.messaging.FamilyMessageTranslator.TranslationRequest;
import org.hydrogen.domain.messaging.FamilyMessageTranslator.TranslationResult;
import org.hydrogen.domain.messaging.MessagingModels.CourseGradeSnapshot;
import org.hydrogen.domain.messaging.MessagingModels.DigestSummaryCounts;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.MissingAssignmentItem;
import org.hydrogen.domain.messaging.MessagingModels.RenderedWeeklyDigest;
import org.hydrogen.domain.messaging.MessagingModels.StaffQuietHours;
import org.hydrogen.domain.messaging.MessagingModels.StigmaFreeBalanceSummary;
import org.hydrogen.domain.messaging.MessagingModels.TranslationProvider;
import org.hydrogen.domain.messaging.MessagingModels.WeeklyAttendanceRollup;
import org.hydrogen.domain.messaging.MessagingModels.WeeklyDigestPayload;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachSettings;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.spi.AiProvider;
import org.junit.jupiter.api.Test;

/**
 * Pure unit tests for Two-Way Teacher–Family Messaging & Weekly Digest domain logic ({@code V089}):
 * language normalization, ZDR-gated translation fail-closed behavior, quiet-hours deferral,
 * multilingual rendering ({@code en}, {@code es}, {@code ar} RTL, {@code bn}), anti-stigma copy,
 * and zero-PII digest run hashing/summary counts.
 */
class FamilyMessagingUnitTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");

    private static final List<String> FORBIDDEN_STIGMA_TERMS = List.of(
            "frpl", "free lunch", "reduced lunch", "free/reduced", "free and reduced",
            "fee waiver", "waiver", "mckinney", "homeless", "low-income", "poverty");

    @Test
    void languageParsingSupportsFourLanguagesAndArabicRtl() {
        assertThat(MessagingLanguage.fromCode("en")).isEqualTo(MessagingLanguage.EN);
        assertThat(MessagingLanguage.fromCode("es-MX")).isEqualTo(MessagingLanguage.ES);
        assertThat(MessagingLanguage.fromCode("ar")).isEqualTo(MessagingLanguage.AR);
        assertThat(MessagingLanguage.fromCode("Arabic")).isEqualTo(MessagingLanguage.AR);
        assertThat(MessagingLanguage.fromCode("bn-BD")).isEqualTo(MessagingLanguage.BN);
        assertThat(MessagingLanguage.fromCode("Bengali")).isEqualTo(MessagingLanguage.BN);

        assertThat(MessagingLanguage.AR.isRtl()).isTrue();
        assertThat(MessagingLanguage.AR.direction()).isEqualTo("rtl");
        assertThat(MessagingLanguage.EN.isRtl()).isFalse();
        assertThat(MessagingLanguage.ES.isRtl()).isFalse();
        assertThat(MessagingLanguage.BN.isRtl()).isFalse();

        assertThat(MessagingLanguage.fromCodeOrDefault("fr")).isEqualTo(MessagingLanguage.EN);
        assertThat(MessagingLanguage.fromCodeOrDefault(null)).isEqualTo(MessagingLanguage.EN);
        assertThatThrownBy(() -> MessagingLanguage.fromCode("klingon"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void noOpTranslatorFailsClosedByDefault() {
        NoOpFamilyMessageTranslator translator = new NoOpFamilyMessageTranslator();
        assertThat(translator.isZdrVerified()).isFalse();
        assertThat(translator.provider()).isEqualTo(TranslationProvider.NONE);

        TranslationResult result = translator.translate(
                new TranslationRequest("Hello family", MessagingLanguage.EN, MessagingLanguage.ES));
        assertThat(result.translated()).isFalse();
        assertThat(result.translatedText()).isNull();
        assertThat(result.provider()).isEqualTo(TranslationProvider.NONE);
    }

    @Test
    void aiProviderTranslatorEnforcesZdrVerifiedFailClosed() {
        AtomicInteger calls = new AtomicInteger();
        AiProvider unverifiedProvider = stubAiProvider(AiProvider.ZdrStatus.NOT_VERIFIED, calls, "Hola familia");
        AiProviderTranslator blocked = new AiProviderTranslator(unverifiedProvider);

        assertThat(blocked.isZdrVerified()).isFalse();
        assertThat(blocked.provider()).isEqualTo(TranslationProvider.NONE);
        TranslationResult blockedResult = blocked.translate(
                new TranslationRequest("Hello family", MessagingLanguage.EN, MessagingLanguage.ES));
        assertThat(blockedResult.translated()).isFalse();
        assertThat(calls.get()).isZero();

        AiProvider unknownProvider = stubAiProvider(AiProvider.ZdrStatus.UNKNOWN, calls, "Hola familia");
        assertThat(new AiProviderTranslator(unknownProvider).isZdrVerified()).isFalse();

        AiProvider verifiedProvider = stubAiProvider(AiProvider.ZdrStatus.VERIFIED, calls, "Hola familia");
        AiProviderTranslator allowed = new AiProviderTranslator(verifiedProvider);
        assertThat(allowed.isZdrVerified()).isTrue();
        assertThat(allowed.provider()).isEqualTo(TranslationProvider.BEDROCK_ZDR);

        TranslationResult okResult = allowed.translate(
                new TranslationRequest("Hello family", MessagingLanguage.EN, MessagingLanguage.ES));
        assertThat(okResult.translated()).isTrue();
        assertThat(okResult.targetLanguage()).isEqualTo(MessagingLanguage.ES);
        assertThat(okResult.translatedText()).isEqualTo("Hola familia");
        assertThat(okResult.provider()).isEqualTo(TranslationProvider.BEDROCK_ZDR);
        assertThat(calls.get()).isEqualTo(1);

        // Same language skips provider call entirely.
        TranslationResult sameLang = allowed.translate(
                new TranslationRequest("Hello family", MessagingLanguage.EN, MessagingLanguage.EN));
        assertThat(sameLang.translated()).isFalse();
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void messagingServiceRequiresBothDistrictFlagAndZdrVerificationForTranslation() {
        AtomicInteger calls = new AtomicInteger();
        AiProviderTranslator verifiedTranslator = new AiProviderTranslator(
                stubAiProvider(AiProvider.ZdrStatus.VERIFIED, calls, "مرحباً بالأسرة"));

        OutreachComplianceGuard guard = new OutreachComplianceGuard(
                new ContactOptOutService(), OutreachSettings.defaults());
        MessagingAccessService access = new MessagingAccessService(new StudentScopeService(), guard);
        FamilyDigestPreferenceService prefs = new FamilyDigestPreferenceService(access);

        // Flag disabled -> never calls translator even when ZDR is verified.
        FamilyMessagingService disabledService = new FamilyMessagingService(
                access, prefs, guard, verifiedTranslator, false);
        assertThat(disabledService.isTranslationActive()).isFalse();
        assertThat(disabledService.attemptTranslation("Hello family", MessagingLanguage.EN, MessagingLanguage.AR)
                .translated()).isFalse();
        assertThat(calls.get()).isZero();

        // Flag enabled + ZDR verified -> translates cleanly.
        FamilyMessagingService enabledService = new FamilyMessagingService(
                access, prefs, guard, verifiedTranslator, true);
        assertThat(enabledService.isTranslationActive()).isTrue();
        TranslationResult translated = enabledService.attemptTranslation(
                "Hello family", MessagingLanguage.EN, MessagingLanguage.AR);
        assertThat(translated.translated()).isTrue();
        assertThat(translated.translatedText()).isEqualTo("مرحباً بالأسرة");
        assertThat(translated.provider()).isEqualTo(TranslationProvider.BEDROCK_ZDR);
        assertThat(calls.get()).isEqualTo(1);

        // Flag enabled + NoOp translator -> still fails closed.
        FamilyMessagingService noOpService = new FamilyMessagingService(
                access, prefs, guard, new NoOpFamilyMessageTranslator(), true);
        assertThat(noOpService.isTranslationActive()).isFalse();
        assertThat(noOpService.attemptTranslation("Hello family", MessagingLanguage.EN, MessagingLanguage.ES)
                .translated()).isFalse();
    }

    @Test
    void quietHoursDeferralUsesDistrictOrPerThreadQuietWindow() {
        Instant lateNight = ZonedDateTime.of(2026, 10, 9, 22, 30, 0, 0, DETROIT).toInstant();
        Instant expectedMorning = ZonedDateTime.of(2026, 10, 10, 8, 0, 0, 0, DETROIT).toInstant();
        OutreachSettings settings = new OutreachSettings(
                Clock.fixed(lateNight, DETROIT), DETROIT, LocalTime.of(21, 0), LocalTime.of(8, 0));

        assertThat(settings.isQuietHours(lateNight)).isTrue();
        assertThat(settings.nextAllowedInstant(lateNight)).isEqualTo(expectedMorning);

        String customJson = FamilyMessagingService.serializeQuietHours(
                new StaffQuietHours(LocalTime.of(18, 0), LocalTime.of(7, 30), "America/Detroit"));
        OutreachSettings custom = FamilyMessagingService.effectiveSettingsForQuietHours(settings, customJson);
        Instant evening = ZonedDateTime.of(2026, 10, 9, 19, 15, 0, 0, DETROIT).toInstant();
        assertThat(settings.isQuietHours(evening)).isFalse();
        assertThat(custom.isQuietHours(evening)).isTrue();
        assertThat(custom.nextAllowedInstant(evening))
                .isEqualTo(ZonedDateTime.of(2026, 10, 10, 7, 30, 0, 0, DETROIT).toInstant());
    }

    @Test
    void weeklyDigestRendersAllFourLanguagesWithRtlArabicHtmlEscapingAndZeroStigmaCopy() {
        WeeklyDigestTemplateRenderer renderer = new WeeklyDigestTemplateRenderer();
        for (MessagingLanguage lang : MessagingLanguage.values()) {
            WeeklyDigestPayload payload = samplePayload(lang, true, true, true);
            RenderedWeeklyDigest rendered = renderer.render(payload);

            assertThat(rendered.language()).isEqualTo(lang);
            assertThat(rendered.direction()).isEqualTo(lang == MessagingLanguage.AR ? "rtl" : "ltr");
            assertThat(rendered.subject()).contains("Maya <Patel>").contains("2026-10-09");
            assertThat(rendered.htmlBody())
                    .startsWith("<div dir=\"" + lang.direction() + "\" lang=\"" + lang.code() + "\">")
                    .contains("Maya &lt;Patel&gt;")
                    .doesNotContain("<script>");
            assertThat(rendered.textBody()).contains("$25.00").contains("$14.50").contains("ALG-101");
            assertThat(rendered.smsSummary().length()).isLessThanOrEqualTo(320);

            String combinedLower = (rendered.subject() + "\n" + rendered.textBody() + "\n"
                    + rendered.htmlBody() + "\n" + rendered.smsSummary()).toLowerCase(Locale.ROOT);
            for (String forbidden : FORBIDDEN_STIGMA_TERMS) {
                assertThat(combinedLower)
                        .as("Forbidden term '%s' in language %s", forbidden, lang.code())
                        .doesNotContain(forbidden);
            }
        }
    }

    @Test
    void weeklyDigestRespectsSectionToggles() {
        WeeklyDigestTemplateRenderer renderer = new WeeklyDigestTemplateRenderer();
        WeeklyDigestPayload onlyAttendance = samplePayload(MessagingLanguage.EN, false, true, false);
        RenderedWeeklyDigest rendered = renderer.render(onlyAttendance);

        assertThat(rendered.textBody())
                .contains("Weekly Attendance")
                .doesNotContain("Missing Assignments")
                .doesNotContain("Current Course Grades")
                .doesNotContain("Account Balances");

        DigestSummaryCounts counts = onlyAttendance.summaryCounts();
        assertThat(counts.missingCount()).isZero();
        assertThat(counts.absencesCount()).isEqualTo(1);
        assertThat(counts.hasBalanceDue()).isFalse();
    }

    @Test
    void digestRunHelpersProduceDeterministicZeroPiiHashesAndCounts() {
        assertThat(WeeklyFamilyDigestService.resolveWeekEndingFriday(LocalDate.of(2026, 10, 5)))
                .isEqualTo(LocalDate.of(2026, 10, 9));
        assertThat(WeeklyFamilyDigestService.resolveWeekEndingFriday(LocalDate.of(2026, 10, 9)))
                .isEqualTo(LocalDate.of(2026, 10, 9));

        String hash1 = WeeklyFamilyDigestService.sha256Hex("Parent@Example.org ");
        String hash2 = WeeklyFamilyDigestService.sha256Hex("parent@example.org");
        assertThat(hash1).hasSize(64).isEqualTo(hash2).doesNotContain("example.org");

        String json = WeeklyFamilyDigestService.writeSummaryCountsJson(new DigestSummaryCounts(2, 1, true));
        assertThat(json).contains("\"missing_count\":2").contains("\"absences_count\":1")
                .contains("\"has_balance_due\":true");
        assertThat(WeeklyFamilyDigestService.parseSummaryCountsJson(json))
                .isEqualTo(new DigestSummaryCounts(2, 1, true));
    }

    private static WeeklyDigestPayload samplePayload(
            MessagingLanguage lang, boolean grades, boolean attendance, boolean balances) {
        return new WeeklyDigestPayload(
                LocalDate.of(2026, 10, 9),
                10L,
                "Cedar Creek High",
                101L,
                "Maya <Patel>",
                "10",
                201L,
                "Priya Patel",
                lang,
                grades,
                attendance,
                balances,
                List.of(new MissingAssignmentItem(
                        501L, "ALG-101", "Algebra I", "Unit 2 Quiz <script>alert(1)</script>",
                        LocalDate.of(2026, 10, 7), new BigDecimal("20.00"))),
                List.of(new CourseGradeSnapshot(
                        301L, "ALG-101", "Algebra I", new BigDecimal("88.50"), "B+", "Q1")),
                new WeeklyAttendanceRollup(
                        LocalDate.of(2026, 10, 5), LocalDate.of(2026, 10, 9),
                        5, 4, 0, 0, 1, 0),
                new StigmaFreeBalanceSummary(
                        new BigDecimal("25.00"), new BigDecimal("14.50"), true, false));
    }

    private static AiProvider stubAiProvider(
            AiProvider.ZdrStatus status, AtomicInteger calls, String responseText) {
        return new AiProvider() {
            @Override
            public String providerId() {
                return "bedrock-stub";
            }

            @Override
            public ZdrStatus zdrStatus() {
                return status;
            }

            @Override
            public AiResponse complete(AiRequest request) {
                calls.incrementAndGet();
                assertThat(request.containsStudentData()).isTrue();
                return new AiResponse(responseText, 12, 10);
            }
        };
    }
}
