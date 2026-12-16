package org.hydrogen.voice.twilio;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StopHelpComplianceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final Instant DAYTIME = ZonedDateTime.of(2026, 12, 13, 10, 0, 0, 0, DETROIT).toInstant();
    private static final Instant QUIET_NIGHT = ZonedDateTime.of(2026, 12, 13, 22, 30, 0, 0, DETROIT).toInstant();

    private InMemorySmsOptOutStore optOutStore;
    private StopHelpProcessor stopHelpProcessor;
    private SimulatorOutreachTransport transport;
    private QuietHoursGuard quietHoursGuard;

    @BeforeEach
    void setUp() {
        optOutStore = new InMemorySmsOptOutStore();
        stopHelpProcessor = new StopHelpProcessor(optOutStore, Clock.fixed(DAYTIME, DETROIT));
        transport = new SimulatorOutreachTransport();
        quietHoursGuard = new QuietHoursGuard(LocalTime.of(21, 0), LocalTime.of(7, 0), DETROIT);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "STOP", " stop ", "StopAll", "UNSUBSCRIBE", "cancel", "END", "Quit",
        "REVOKE", "OPT OUT", "opt-out", "OPTOUT",
        "Please stop texting me", "Do not text this number", "Unsubscribe me", "Remove me from alerts"
    })
    void allCtiaAndFcc2025RevocationKeywordsRecordOptOutAndReturnCompliantTwiml(String keyword) {
        StopHelpProcessor.ProcessResult result = stopHelpProcessor.process(
                "plymouth-canton", "(734) 555-0199", keyword, "Plymouth-Canton Schools (734) 555-0100");

        assertThat(result.action()).isEqualTo(StopHelpProcessor.Action.OPT_OUT);
        assertThat(optOutStore.isOptedOut("plymouth-canton", "+17345550199")).isTrue();
        assertThat(result.twiml()).contains("<Response>").contains("<Message>").contains("START");
    }

    @Test
    void stopSuppressesAllSmsIncludingEmergencyWhileAllowingEmergencyVoiceAndEmail() {
        stopHelpProcessor.process("plymouth-canton", "(734) 555-0199", "STOP", "Support (734) 555-0100");

        OutreachDispatcher nightDispatcher = new OutreachDispatcher(
                quietHoursGuard, optOutStore, transport, Clock.fixed(QUIET_NIGHT, DETROIT));

        // Routine SMS -> suppressed by STOP
        DispatchResult routineSms = nightDispatcher.dispatch(new OutreachMessage(
                "plymouth-canton", OutreachChannel.SMS, Priority.ROUTINE, "(734) 555-0199", "Bus delayed"));
        assertThat(routineSms.status()).isEqualTo(DispatchResult.Status.SUPPRESSED_STOP_OPT_OUT);

        // CRITICAL COMPLIANCE INVARIANT: Emergency SMS MUST ALSO be suppressed by STOP
        DispatchResult emergencySms = nightDispatcher.dispatch(new OutreachMessage(
                "plymouth-canton", OutreachChannel.SMS, Priority.EMERGENCY, "(734) 555-0199", "Snow day closure"));
        assertThat(emergencySms.status()).isEqualTo(DispatchResult.Status.SUPPRESSED_STOP_OPT_OUT);

        // Emergency Voice MUST still proceed (even during quiet hours and after SMS STOP)
        DispatchResult emergencyVoice = nightDispatcher.dispatch(new OutreachMessage(
                "plymouth-canton", OutreachChannel.VOICE, Priority.EMERGENCY, "(734) 555-0199", "Snow day closure"));
        assertThat(emergencyVoice.status()).isEqualTo(DispatchResult.Status.SENT);
        assertThat(emergencyVoice.providerSid()).startsWith("SIM_");

        // Emergency Email MUST still proceed (even during quiet hours and after SMS STOP)
        DispatchResult emergencyEmail = nightDispatcher.dispatch(new OutreachMessage(
                "plymouth-canton", OutreachChannel.EMAIL, Priority.EMERGENCY, "parent@example.org", "Snow day closure"));
        assertThat(emergencyEmail.status()).isEqualTo(DispatchResult.Status.SENT);

        // Verify only Voice + Email reached transport; zero SMS were sent
        assertThat(transport.recordedDeliveries()).hasSize(2);
        assertThat(transport.recordedDeliveries())
                .extracting(OutreachMessage::channel)
                .containsExactly(OutreachChannel.VOICE, OutreachChannel.EMAIL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"HELP", " help ", "INFO", "info"})
    void helpKeywordsReturnSupportContactWithoutChangingOptOutState(String keyword) {
        StopHelpProcessor.ProcessResult beforeOptOut = stopHelpProcessor.process(
                "plymouth-canton", "(734) 555-0199", keyword, "P-CCS Help Desk (734) 555-0100");
        assertThat(beforeOptOut.action()).isEqualTo(StopHelpProcessor.Action.HELP);
        assertThat(beforeOptOut.twiml()).contains("P-CCS Help Desk (734) 555-0100").contains("STOP");
        assertThat(optOutStore.isOptedOut("plymouth-canton", "+17345550199")).isFalse();

        // When already opted out, HELP still does not re-enable SMS
        stopHelpProcessor.process("plymouth-canton", "(734) 555-0199", "STOP", "P-CCS Help Desk (734) 555-0100");
        StopHelpProcessor.ProcessResult afterOptOut = stopHelpProcessor.process(
                "plymouth-canton", "(734) 555-0199", keyword, "P-CCS Help Desk (734) 555-0100");
        assertThat(afterOptOut.action()).isEqualTo(StopHelpProcessor.Action.HELP);
        assertThat(optOutStore.isOptedOut("plymouth-canton", "+17345550199")).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"START", " start ", "YES", "Unstop"})
    void startKeywordsReEnableSmsDelivery(String keyword) {
        stopHelpProcessor.process("plymouth-canton", "(734) 555-0199", "STOP", "Support");
        assertThat(optOutStore.isOptedOut("plymouth-canton", "+17345550199")).isTrue();

        StopHelpProcessor.ProcessResult startResult = stopHelpProcessor.process(
                "plymouth-canton", "(734) 555-0199", keyword, "Support");
        assertThat(startResult.action()).isEqualTo(StopHelpProcessor.Action.OPT_IN);
        assertThat(startResult.twiml()).contains("<Response>").contains("<Message>");
        assertThat(optOutStore.isOptedOut("plymouth-canton", "+17345550199")).isFalse();

        OutreachDispatcher dayDispatcher = new OutreachDispatcher(
                quietHoursGuard, optOutStore, transport, Clock.fixed(DAYTIME, DETROIT));
        DispatchResult sms = dayDispatcher.dispatch(new OutreachMessage(
                "plymouth-canton", OutreachChannel.SMS, Priority.ROUTINE, "(734) 555-0199", "Welcome back"));
        assertThat(sms.status()).isEqualTo(DispatchResult.Status.SENT);
    }

    @Test
    void stopOptOutIsStrictlyIsolatedPerDistrict() {
        stopHelpProcessor.process("district-a", "(734) 555-0199", "STOP", "District A Support");

        assertThat(optOutStore.isOptedOut("district-a", "+17345550199")).isTrue();
        assertThat(optOutStore.isOptedOut("district-b", "+17345550199")).isFalse();

        OutreachDispatcher dayDispatcher = new OutreachDispatcher(
                quietHoursGuard, optOutStore, transport, Clock.fixed(DAYTIME, DETROIT));

        DispatchResult districtA = dayDispatcher.dispatch(new OutreachMessage(
                "district-a", OutreachChannel.SMS, Priority.EMERGENCY, "(734) 555-0199", "Alert A"));
        DispatchResult districtB = dayDispatcher.dispatch(new OutreachMessage(
                "district-b", OutreachChannel.SMS, Priority.ROUTINE, "(734) 555-0199", "Notice B"));

        assertThat(districtA.status()).isEqualTo(DispatchResult.Status.SUPPRESSED_STOP_OPT_OUT);
        assertThat(districtB.status()).isEqualTo(DispatchResult.Status.SENT);
    }

    @Test
    void dispatcherDefersRoutineDuringQuietHoursAndRejectsInvalidDestinations() {
        OutreachDispatcher nightDispatcher = new OutreachDispatcher(
                quietHoursGuard, optOutStore, transport, Clock.fixed(QUIET_NIGHT, DETROIT));

        DispatchResult deferred = nightDispatcher.dispatch(new OutreachMessage(
                "district-a", OutreachChannel.SMS, Priority.ROUTINE, "(734) 555-0199", "Newsletter"));
        assertThat(deferred.status()).isEqualTo(DispatchResult.Status.DEFERRED_QUIET_HOURS);

        DispatchResult invalidPhone = nightDispatcher.dispatch(new OutreachMessage(
                "district-a", OutreachChannel.SMS, Priority.EMERGENCY, "not-a-phone", "Alert"));
        assertThat(invalidPhone.status()).isEqualTo(DispatchResult.Status.INVALID_DESTINATION);

        DispatchResult invalidEmail = nightDispatcher.dispatch(new OutreachMessage(
                "district-a", OutreachChannel.EMAIL, Priority.EMERGENCY, "not-an-email", "Alert"));
        assertThat(invalidEmail.status()).isEqualTo(DispatchResult.Status.INVALID_DESTINATION);
    }
}
