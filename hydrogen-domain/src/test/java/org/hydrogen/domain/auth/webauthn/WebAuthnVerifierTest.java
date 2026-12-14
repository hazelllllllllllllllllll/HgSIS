package org.hydrogen.domain.auth.webauthn;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Pure-Java 25 JCA &amp; CBOR cryptographic verification unit tests for {@link WebAuthnVerifier},
 * {@link CosePublicKey}, {@link AuthenticatorData}, and {@link MinimalCborDecoder}.
 */
class WebAuthnVerifierTest {

    private static final String RP_ID = "lincoln.sis.example.org";
    private static final String ORIGIN = "https://lincoln.sis.example.org";
    private static final String CHALLENGE = "dGVzdC1jaGFsbGVuZ2UtMzItYnl0ZXMtMTIzNDU2Nzg";

    private final WebAuthnVerifier verifier = new WebAuthnVerifier();

    @Test
    void es256RegistrationAndAssertionCycleSucceeds() throws Exception {
        WebAuthnTestAuthenticator auth = WebAuthnTestAuthenticator.createEs256();
        int flags = AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV | AuthenticatorData.FLAG_BE | AuthenticatorData.FLAG_BS;
        var reg = auth.buildRegistration(CHALLENGE, RP_ID, ORIGIN, flags, 0L, Map.of("credProps", Map.of("rk", true)));

        WebAuthnVerifier.VerifiedRegistration verified = verifier.verifyRegistration(
                new WebAuthnVerifier.RegistrationInput(reg.clientDataJson(), reg.attestationObject(), reg.credentialId(),
                        List.of("internal", "hybrid", "invalid_transport")),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "required"));

        assertThat(verified.coseAlgorithm()).isEqualTo(CosePublicKey.ALG_ES256);
        assertThat(verified.userVerified()).isTrue();
        assertThat(verified.backupEligible()).isTrue();
        assertThat(verified.backupState()).isTrue();
        assertThat(verified.transports()).containsExactly("hybrid", "internal");

        String authChallenge = "YXV0aC1jaGFsbGVuZ2UtZXMyNTYtMTIzNDU2Nzg5MA";
        var assertion = auth.buildAssertion(authChallenge, RP_ID, ORIGIN, flags, 0L);
        WebAuthnVerifier.VerifiedAssertion result = verifier.verifyAssertion(
                new WebAuthnVerifier.AssertionInput(assertion.clientDataJson(), assertion.authenticatorData(), assertion.signature()),
                new WebAuthnVerifier.ExpectedChallenge(authChallenge, RP_ID, ORIGIN, "required"),
                new WebAuthnVerifier.StoredCredential(verified.publicKeyCose(), verified.coseAlgorithm(), verified.backupEligible()));

        assertThat(result.userVerified()).isTrue();
        assertThat(result.signCount()).isZero();
    }

    @Test
    void rs2562048BitSucceedsAnd1024BitIsRejected() throws Exception {
        WebAuthnTestAuthenticator rsa2048 = WebAuthnTestAuthenticator.createRs256(2048);
        int flags = AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV;
        var reg = rsa2048.buildRegistration(CHALLENGE, RP_ID, ORIGIN, flags, 1L);

        WebAuthnVerifier.VerifiedRegistration verified = verifier.verifyRegistration(
                new WebAuthnVerifier.RegistrationInput(reg.clientDataJson(), reg.attestationObject(), reg.credentialId(), List.of("usb")),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "required"));
        assertThat(verified.coseAlgorithm()).isEqualTo(CosePublicKey.ALG_RS256);
        assertThat(verified.backupEligible()).isFalse();

        var assertion = rsa2048.buildAssertion(CHALLENGE, RP_ID, ORIGIN, flags, 2L);
        WebAuthnVerifier.VerifiedAssertion result = verifier.verifyAssertion(
                new WebAuthnVerifier.AssertionInput(assertion.clientDataJson(), assertion.authenticatorData(), assertion.signature()),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "required"),
                new WebAuthnVerifier.StoredCredential(verified.publicKeyCose(), verified.coseAlgorithm(), verified.backupEligible()));
        assertThat(result.signCount()).isEqualTo(2L);

        // Weak 1024-bit RSA key must fail closed.
        WebAuthnTestAuthenticator rsa1024 = WebAuthnTestAuthenticator.createRs256(1024);
        var weakReg = rsa1024.buildRegistration(CHALLENGE, RP_ID, ORIGIN, flags, 1L);
        assertThatThrownBy(() -> verifier.verifyRegistration(
                new WebAuthnVerifier.RegistrationInput(weakReg.clientDataJson(), weakReg.attestationObject(), weakReg.credentialId(), List.of()),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "required")))
                .isInstanceOf(WebAuthnException.class)
                .extracting(e -> ((WebAuthnException) e).reason())
                .isEqualTo(WebAuthnException.Reason.UNSUPPORTED_ALGORITHM);
    }

    @Test
    void ed25519EdDsaRegistrationAndAssertionCycleSucceeds() throws Exception {
        WebAuthnTestAuthenticator ed = WebAuthnTestAuthenticator.createEd25519();
        int flags = AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV;
        var reg = ed.buildRegistration(CHALLENGE, RP_ID, ORIGIN, flags, 10L);

        WebAuthnVerifier.VerifiedRegistration verified = verifier.verifyRegistration(
                new WebAuthnVerifier.RegistrationInput(reg.clientDataJson(), reg.attestationObject(), reg.credentialId(), List.of("usb", "nfc")),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "required"));
        assertThat(verified.coseAlgorithm()).isEqualTo(CosePublicKey.ALG_EDDSA);

        var assertion = ed.buildAssertion(CHALLENGE, RP_ID, ORIGIN, flags, 11L);
        WebAuthnVerifier.VerifiedAssertion result = verifier.verifyAssertion(
                new WebAuthnVerifier.AssertionInput(assertion.clientDataJson(), assertion.authenticatorData(), assertion.signature()),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "required"),
                new WebAuthnVerifier.StoredCredential(verified.publicKeyCose(), verified.coseAlgorithm(), verified.backupEligible()));
        assertThat(result.signCount()).isEqualTo(11L);
        assertThat(result.userVerified()).isTrue();
    }

    @Test
    void tamperedChallengeOriginRpIdFlagsAndSignaturesAllFailClosed() throws Exception {
        WebAuthnTestAuthenticator auth = WebAuthnTestAuthenticator.createEs256();
        int flags = AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV;
        var reg = auth.buildRegistration(CHALLENGE, RP_ID, ORIGIN, flags, 1L);
        var verified = verifier.verifyRegistration(
                new WebAuthnVerifier.RegistrationInput(reg.clientDataJson(), reg.attestationObject(), reg.credentialId(), List.of()),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "preferred"));
        var stored = new WebAuthnVerifier.StoredCredential(verified.publicKeyCose(), verified.coseAlgorithm(), verified.backupEligible());

        // Tampered challenge
        var wrongChallenge = auth.buildAssertion("wrong-challenge", RP_ID, ORIGIN, flags, 2L);
        assertReason(() -> verifier.verifyAssertion(
                new WebAuthnVerifier.AssertionInput(wrongChallenge.clientDataJson(), wrongChallenge.authenticatorData(), wrongChallenge.signature()),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "preferred"), stored),
                WebAuthnException.Reason.INVALID_CHALLENGE);

        // Wrong origin
        var wrongOrigin = auth.buildAssertion(CHALLENGE, RP_ID, "https://evil.example.org", flags, 2L);
        assertReason(() -> verifier.verifyAssertion(
                new WebAuthnVerifier.AssertionInput(wrongOrigin.clientDataJson(), wrongOrigin.authenticatorData(), wrongOrigin.signature()),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "preferred"), stored),
                WebAuthnException.Reason.ORIGIN_MISMATCH);

        // crossOrigin = true
        var crossOrigin = auth.buildAssertion(CHALLENGE, RP_ID, ORIGIN, flags, 2L, true);
        assertReason(() -> verifier.verifyAssertion(
                new WebAuthnVerifier.AssertionInput(crossOrigin.clientDataJson(), crossOrigin.authenticatorData(), crossOrigin.signature()),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "preferred"), stored),
                WebAuthnException.Reason.ORIGIN_MISMATCH);

        // Wrong rpIdHash
        var wrongRp = auth.buildAssertion(CHALLENGE, "other-district.example.org", ORIGIN, flags, 2L);
        assertReason(() -> verifier.verifyAssertion(
                new WebAuthnVerifier.AssertionInput(wrongRp.clientDataJson(), wrongRp.authenticatorData(), wrongRp.signature()),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "preferred"), stored),
                WebAuthnException.Reason.RP_ID_MISMATCH);

        // UP == 0
        var noUp = auth.buildAssertion(CHALLENGE, RP_ID, ORIGIN, AuthenticatorData.FLAG_UV, 2L);
        assertReason(() -> verifier.verifyAssertion(
                new WebAuthnVerifier.AssertionInput(noUp.clientDataJson(), noUp.authenticatorData(), noUp.signature()),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "preferred"), stored),
                WebAuthnException.Reason.USER_PRESENCE_REQUIRED);

        // UV == 0 when required
        var noUv = auth.buildAssertion(CHALLENGE, RP_ID, ORIGIN, AuthenticatorData.FLAG_UP, 2L);
        assertReason(() -> verifier.verifyAssertion(
                new WebAuthnVerifier.AssertionInput(noUv.clientDataJson(), noUv.authenticatorData(), noUv.signature()),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "required"), stored),
                WebAuthnException.Reason.USER_VERIFICATION_REQUIRED);

        // BS == 1 with BE == 0
        var invalidBackup = auth.buildAssertion(CHALLENGE, RP_ID, ORIGIN,
                AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV | AuthenticatorData.FLAG_BS, 2L);
        assertReason(() -> verifier.verifyAssertion(
                new WebAuthnVerifier.AssertionInput(invalidBackup.clientDataJson(), invalidBackup.authenticatorData(), invalidBackup.signature()),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "preferred"), stored),
                WebAuthnException.Reason.BACKUP_FLAGS_INVALID);

        // BE flipped from false -> true after registration
        var flippedBe = auth.buildAssertion(CHALLENGE, RP_ID, ORIGIN,
                AuthenticatorData.FLAG_UP | AuthenticatorData.FLAG_UV | AuthenticatorData.FLAG_BE, 2L);
        assertReason(() -> verifier.verifyAssertion(
                new WebAuthnVerifier.AssertionInput(flippedBe.clientDataJson(), flippedBe.authenticatorData(), flippedBe.signature()),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "preferred"), stored),
                WebAuthnException.Reason.BACKUP_FLAGS_INVALID);

        // Corrupted DER signature (trailing garbage byte)
        var good = auth.buildAssertion(CHALLENGE, RP_ID, ORIGIN, flags, 2L);
        byte[] trailingSig = Arrays.copyOf(good.signature(), good.signature().length + 1);
        trailingSig[trailingSig.length - 1] = 0x00;
        assertReason(() -> verifier.verifyAssertion(
                new WebAuthnVerifier.AssertionInput(good.clientDataJson(), good.authenticatorData(), trailingSig),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "preferred"), stored),
                WebAuthnException.Reason.SIGNATURE_INVALID);

        // Bit-flipped valid DER signature
        byte[] flippedSig = good.signature().clone();
        flippedSig[flippedSig.length - 1] ^= 0x01;
        assertReason(() -> verifier.verifyAssertion(
                new WebAuthnVerifier.AssertionInput(good.clientDataJson(), good.authenticatorData(), flippedSig),
                new WebAuthnVerifier.ExpectedChallenge(CHALLENGE, RP_ID, ORIGIN, "preferred"), stored),
                WebAuthnException.Reason.SIGNATURE_INVALID);
    }

    @Test
    void minimalCborDecoderRejectsIndefiniteLengthTrailingBytesDeepNestingAndOversizedPayloads() {
        // Indefinite-length map 0xBF ... 0xFF
        assertReason(() -> MinimalCborDecoder.decodeExact(new byte[] {(byte) 0xBF, (byte) 0xFF}),
                WebAuthnException.Reason.INVALID_FORMAT);

        // Trailing bytes after valid int 0x01
        assertReason(() -> MinimalCborDecoder.decodeExact(new byte[] {0x01, 0x02}),
                WebAuthnException.Reason.INVALID_FORMAT);

        // Nesting depth > 6 (8 nested 1-element arrays: 0x81 * 8 + 0x01)
        byte[] deep = new byte[9];
        Arrays.fill(deep, 0, 8, (byte) 0x81);
        deep[8] = 0x01;
        assertReason(() -> MinimalCborDecoder.decodeExact(deep),
                WebAuthnException.Reason.INVALID_FORMAT);

        // Duplicate map key: {1: 2, 1: 3} -> 0xA2 0x01 0x02 0x01 0x03
        assertReason(() -> MinimalCborDecoder.decodeExact(new byte[] {(byte) 0xA2, 0x01, 0x02, 0x01, 0x03}),
                WebAuthnException.Reason.INVALID_FORMAT);

        // Oversized payload > 16384 bytes
        byte[] huge = new byte[20_000];
        assertReason(() -> MinimalCborDecoder.decodeExact(huge),
                WebAuthnException.Reason.INVALID_FORMAT);
    }

    private static void assertReason(Runnable action, WebAuthnException.Reason expected) {
        assertThatThrownBy(action::run)
                .isInstanceOf(WebAuthnException.class)
                .extracting(e -> ((WebAuthnException) e).reason())
                .isEqualTo(expected);
    }
}
