package org.hydrogen.dr.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Unit and adversarial tests for envelope encryption, KEK rotation, split-custody escrow and redaction. */
class EnvelopeCryptoAndEscrowTest {

    private static final byte[] PLAINTEXT = "UIC 1111111111 / Ada North".getBytes(StandardCharsets.UTF_8);

    private static DistrictEnvelopeCipher cipherWithV1() {
        return new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
    }

    // ---- envelope encryption -----------------------------------------------------------------

    @Test
    void encryptDecryptRoundTripsAndEveryEncryptionUsesAFreshNonce() {
        DistrictEnvelopeCipher cipher = cipherWithV1();
        WrappedDek dek = cipher.generateDek("district-a", "student-pii");

        byte[] c1 = cipher.encrypt(dek, PLAINTEXT, "students/42");
        byte[] c2 = cipher.encrypt(dek, PLAINTEXT, "students/42");

        assertThat(c1).isNotEqualTo(c2);
        assertThat(cipher.decrypt(dek, c1, "students/42")).isEqualTo(PLAINTEXT);
        assertThat(cipher.decrypt(dek, c2, "students/42")).isEqualTo(PLAINTEXT);
        assertThat(new String(c1, StandardCharsets.ISO_8859_1)).doesNotContain("Ada North");
    }

    @Test
    void wrappedDekSurvivesStorageRoundTrip() {
        DistrictEnvelopeCipher cipher = cipherWithV1();
        WrappedDek dek = cipher.generateDek("district-a", "student-pii");
        byte[] ct = cipher.encrypt(dek, PLAINTEXT, "students:42");

        WrappedDek restored = WrappedDek.decode(dek.encode());

        assertThat(restored).isEqualTo(dek);
        assertThat(cipher.decrypt(restored, ct, "students:42")).isEqualTo(PLAINTEXT);
    }

    @Test
    void aWrappedDekTransplantedToAnotherDistrictIsRejected() {
        DistrictEnvelopeCipher cipher = cipherWithV1();
        WrappedDek a = cipher.generateDek("district-a", "student-pii");
        byte[] ctA = cipher.encrypt(a, PLAINTEXT, "students:1");

        WrappedDek claimsB = a.withDistrictSlug("district-b");

        assertThatThrownBy(() -> cipher.decrypt(claimsB, ctA, "students:1"))
                .isInstanceOf(EnvelopeCryptoException.class).hasMessageContaining("Authentication failed");
        assertThatThrownBy(() -> cipher.encrypt(claimsB, PLAINTEXT, "students:1"))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> cipher.rewrapDek(claimsB, "kek-v1"))
                .isInstanceOf(EnvelopeCryptoException.class);
    }

    @Test
    void ciphertextFromOneDistrictsDekCannotBeReadWithAnothersEvenUnderTheSameKek() {
        DistrictEnvelopeCipher cipher = cipherWithV1();
        WrappedDek a = cipher.generateDek("district-a", "student-pii");
        WrappedDek b = cipher.generateDek("district-b", "student-pii");
        byte[] ctA = cipher.encrypt(a, PLAINTEXT, "row-1");

        assertThatThrownBy(() -> cipher.decrypt(b, ctA, "row-1")).isInstanceOf(EnvelopeCryptoException.class);
        // Wrong purpose binding, wrong row context, flipped bit, truncation: all rejected.
        assertThatThrownBy(() -> cipher.decrypt(a.withPurpose("other"), ctA, "row-1"))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> cipher.decrypt(a, ctA, "row-2")).isInstanceOf(EnvelopeCryptoException.class);
        byte[] flipped = ctA.clone();
        flipped[flipped.length - 1] ^= 1;
        assertThatThrownBy(() -> cipher.decrypt(a, flipped, "row-1")).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> cipher.decrypt(a, Arrays.copyOf(ctA, 10), "row-1"))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThat(cipher.decrypt(a, ctA, "row-1")).isEqualTo(PLAINTEXT);
    }

    @Test
    void relabellingTheKekVersionOnAWrappedDekIsRejected() {
        KeyEncryptionKey v1 = KeyEncryptionKey.generate("kek-v1");
        KeyEncryptionKey v2 = KeyEncryptionKey.generate("kek-v2");
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(v1).rotateTo(v2));
        WrappedDek underV2 = cipher.rewrapDek(cipher.generateDek("district-a", "p"), "kek-v2");

        assertThatThrownBy(() -> cipher.decrypt(underV2.withKekVersion("kek-v1"), new byte[40], "students:1"))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> cipher.rewrapDek(underV2.withKekVersion("kek-v1"), "kek-v2"))
                .isInstanceOf(EnvelopeCryptoException.class);
    }

    @Test
    void districtSlugAndPurposeCannotSmuggleTheAadDelimiter() {
        DistrictEnvelopeCipher cipher = cipherWithV1();
        assertThatThrownBy(() -> cipher.generateDek("district-a:kek-v1", "p")).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> cipher.generateDek("district-a", "p:q")).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> cipher.generateDek("District-A", "p")).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> cipher.generateDek("", "p")).isInstanceOf(EnvelopeCryptoException.class);
    }

    // ---- KEK rotation --------------------------------------------------------------------------

    @Test
    void kekV1ToV2RotationIsZeroDowntimeAndNeverReencryptsDistrictData() {
        KeyEncryptionKey v1 = KeyEncryptionKey.generate("kek-v1");
        KeyRing ringV1 = KeyRing.of(v1);
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(ringV1);
        WrappedDek dekV1 = cipher.generateDek("district-a", "student-pii");
        byte[] stored = cipher.encrypt(dekV1, PLAINTEXT, "students/42");
        assertThat(dekV1.kekVersion()).isEqualTo("kek-v1");

        // 1. Introduce kek-v2 as current; v1 stays in the ring. Nothing is interrupted.
        KeyEncryptionKey v2 = KeyEncryptionKey.generate("kek-v2");
        KeyRing ringV1V2 = ringV1.rotateTo(v2);
        cipher.installKeyRing(ringV1V2);
        assertThat(ringV1V2.currentVersion()).isEqualTo("kek-v2");
        assertThat(cipher.needsRewrap(dekV1)).isTrue();
        assertThat(cipher.decrypt(dekV1, stored, "students/42")).isEqualTo(PLAINTEXT); // old wrap still works
        assertThat(cipher.generateDek("district-b", "student-pii").kekVersion()).isEqualTo("kek-v2");

        // 2. Rewrap the DEK: new wrapper, same DEK, so the stored ciphertext is untouched and still reads.
        WrappedDek dekV2 = cipher.rewrapDek(dekV1, "kek-v2");
        assertThat(dekV2.kekVersion()).isEqualTo("kek-v2");
        assertThat(dekV2.blob()).isNotEqualTo(dekV1.blob());
        assertThat(cipher.needsRewrap(dekV2)).isFalse();
        assertThat(cipher.decrypt(dekV2, stored, "students/42")).isEqualTo(PLAINTEXT);

        // 3. Retire v1. The old wrapper is now dead; the rewrapped one keeps working.
        cipher.installKeyRing(ringV1V2.retire("kek-v1"));
        assertThatThrownBy(() -> cipher.decrypt(dekV1, stored, "students/42"))
                .isInstanceOf(EnvelopeCryptoException.class).hasMessageContaining("kek-v1");
        assertThat(cipher.decrypt(dekV2, stored, "students/42")).isEqualTo(PLAINTEXT);
        assertThat(cipher.keyRing().versions()).containsExactly("kek-v2");
    }

    @Test
    void keyRingRefusesUnsafeRotations() {
        KeyEncryptionKey v1 = KeyEncryptionKey.generate("kek-v1");
        KeyEncryptionKey v2 = KeyEncryptionKey.generate("kek-v2");
        KeyRing ring = KeyRing.of(v1).rotateTo(v2);

        assertThatThrownBy(() -> ring.retire("kek-v2")).isInstanceOf(EnvelopeCryptoException.class)
                .hasMessageContaining("current");
        assertThatThrownBy(() -> ring.retire("kek-v9")).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> ring.rotateTo(KeyEncryptionKey.generate("kek-v2"))).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> ring.rotateTo(KeyEncryptionKey.generate("kek-v1"))).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> KeyRing.of(v2).rotateTo(v1)).isInstanceOf(EnvelopeCryptoException.class);
        byte[] reused = new byte[32];
        assertThatThrownBy(() -> KeyRing.of(new KeyEncryptionKey("kek-v1", reused))
                .rotateTo(new KeyEncryptionKey("kek-v2", reused))).isInstanceOf(EnvelopeCryptoException.class);
        // Rewrapping to a KEK that is not in the ring fails rather than silently using something else.
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(v1));
        assertThatThrownBy(() -> cipher.rewrapDek(cipher.generateDek("district-a", "p"), "kek-v2"))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThat(ring.versions()).containsExactly("kek-v1", "kek-v2");
    }

    @Test
    void kekVersionsOrderNumericallyNotLexically() {
        KeyRing ring = KeyRing.of(KeyEncryptionKey.generate("kek-v2"))
                .rotateTo(KeyEncryptionKey.generate("kek-v10"));
        assertThat(ring.versions()).containsExactly("kek-v2", "kek-v10");
    }

    @Test
    void kekValidationIsStrictAndKeyMaterialComparisonIsByContent() {
        assertThatThrownBy(() -> new KeyEncryptionKey("kek-v1", new byte[16])).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> new KeyEncryptionKey("kek-v1", null)).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> new KeyEncryptionKey("v1", new byte[32])).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> new KeyEncryptionKey("kek-v0", new byte[32])).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> new KeyEncryptionKey("kek-v1; DROP", new byte[32])).isInstanceOf(EnvelopeCryptoException.class);

        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) 7);
        KeyEncryptionKey a = new KeyEncryptionKey("kek-v1", bytes);
        Arrays.fill(bytes, (byte) 0); // the constructor copied; wiping the caller's buffer must not matter
        KeyEncryptionKey b = new KeyEncryptionKey("kek-v2", Arrays.copyOf(new byte[32], 32));
        assertThat(a.sameKeyMaterial(b)).isFalse();
        byte[] seven = new byte[32];
        Arrays.fill(seven, (byte) 7);
        assertThat(a.sameKeyMaterial(new KeyEncryptionKey("kek-v3", seven))).isTrue();
        assertThat(a.sameKeyMaterial(null)).isFalse();
    }

    // ---- envelope format v2, row binding, DEK limits ------------------------------------------

    @Test
    void contextIsRequiredAndCiphertextCannotMoveBetweenRows() {
        DistrictEnvelopeCipher cipher = cipherWithV1();
        WrappedDek dek = cipher.generateDek("district-a", "student-pii");
        for (String bad : new String[] {null, "", "   "}) {
            assertThatThrownBy(() -> cipher.encrypt(dek, PLAINTEXT, bad)).as("context %s", bad)
                    .isInstanceOf(EnvelopeCryptoException.class).hasMessageContaining("context");
            assertThatThrownBy(() -> cipher.decrypt(dek, new byte[64], bad)).as("context %s", bad)
                    .isInstanceOf(EnvelopeCryptoException.class).hasMessageContaining("context");
        }
        byte[] row42 = cipher.encrypt(dek, PLAINTEXT, "students:42");
        // Same table, other row; other table, same key; prefix and suffix games: all rejected.
        for (String other : new String[] {"students:43", "staff:42", "students:4", "students:420", "students:42 "}) {
            assertThatThrownBy(() -> cipher.decrypt(dek, row42, other)).as("moved to %s", other)
                    .isInstanceOf(EnvelopeCryptoException.class).hasMessageContaining("Authentication failed");
        }
        assertThat(cipher.decrypt(dek, row42, "students:42")).isEqualTo(PLAINTEXT);
    }

    @Test
    void theFormatByteAndDekIdAreAuthenticatedAndTheOldFormatIsRefused() {
        DistrictEnvelopeCipher cipher = cipherWithV1();
        WrappedDek dek = cipher.generateDek("district-a", "student-pii");
        byte[] ct = cipher.encrypt(dek, PLAINTEXT, "students:42");
        assertThat(ct[0]).as("envelope format byte").isEqualTo((byte) 2);
        assertThat(HexFormat.of().formatHex(ct, 1, 9)).as("header carries the DEK id").isEqualTo(dek.dekId());

        byte[] v1 = ct.clone();
        v1[0] = 1;
        assertThatThrownBy(() -> cipher.decrypt(dek, v1, "students:42"))
                .isInstanceOf(EnvelopeCryptoException.class).hasMessageContaining("format");
        byte[] v3 = ct.clone();
        v3[0] = 3;
        assertThatThrownBy(() -> cipher.decrypt(dek, v3, "students:42")).isInstanceOf(EnvelopeCryptoException.class);
        for (int i = 1; i < 9; i++) {
            byte[] flipped = ct.clone();
            flipped[i] ^= 0x01;
            assertThatThrownBy(() -> cipher.decrypt(dek, flipped, "students:42")).as("dek id byte %d", i)
                    .isInstanceOf(EnvelopeCryptoException.class);
        }
        // A DEK's wrapped blob also carries (and authenticates) its own format byte.
        byte[] blob = dek.blob();
        assertThat(blob[0]).isEqualTo((byte) 2);
        blob[0] = 1;
        WrappedDek oldWrap = new WrappedDek(dek.districtSlug(), dek.kekVersion(), dek.purpose(), dek.dekId(), blob);
        assertThatThrownBy(() -> cipher.decrypt(oldWrap, ct, "students:42")).isInstanceOf(EnvelopeCryptoException.class);
        // A wrapped DEK relabelled with another DEK id fails the wrap's AAD.
        String otherId = "0000000000000000".equals(dek.dekId()) ? "0000000000000001" : "0000000000000000";
        assertThatThrownBy(() -> cipher.decrypt(dek.withDekId(otherId), ct, "students:42"))
                .isInstanceOf(EnvelopeCryptoException.class);
        // The stored form is versioned too, and the old one is refused with a clear message.
        assertThat(dek.encode()).startsWith("wdek2:");
        assertThatThrownBy(() -> WrappedDek.decode("district-a:kek-v1:p:AAAA"))
                .isInstanceOf(EnvelopeCryptoException.class).hasMessageContaining("format");
    }

    @Test
    void aDekRefusesToEncryptPastItsPerProcessLimit() {
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")), 3);
        WrappedDek dek = cipher.generateDek("district-a", "student-pii");
        WrappedDek other = cipher.generateDek("district-a", "student-pii");
        for (int i = 0; i < 3; i++) {
            cipher.encrypt(dek, PLAINTEXT, "students:" + i);
        }
        assertThatThrownBy(() -> cipher.encrypt(dek, PLAINTEXT, "students:9"))
                .isInstanceOf(EnvelopeCryptoException.class).hasMessageContaining("roll the DEK");
        // Decryption is unaffected, and other DEKs have their own count.
        assertThat(cipher.encrypt(other, PLAINTEXT, "students:1")).isNotEmpty();
        assertThat(DistrictEnvelopeCipher.DEFAULT_ENCRYPTIONS_PER_DEK).isLessThanOrEqualTo(1L << 32);
    }

    @Test
    void rewrapNeverMovesADekToAnOlderKek() {
        KeyEncryptionKey v1 = KeyEncryptionKey.generate("kek-v1");
        KeyEncryptionKey v2 = KeyEncryptionKey.generate("kek-v2");
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(v1).rotateTo(v2));
        WrappedDek dek = cipher.generateDek("district-a", "ssn");
        assertThat(dek.kekVersion()).isEqualTo("kek-v2");
        assertThatThrownBy(() -> cipher.rewrapDek(dek, "kek-v1"))
                .isInstanceOf(EnvelopeCryptoException.class).hasMessageContaining("older");
        assertThat(cipher.rewrapDek(dek, "kek-v2").kekVersion()).isEqualTo("kek-v2");
    }

    @Test
    void destroyRacingWithUseNeverYieldsAnAllZeroKey() throws Exception {
        // Many rounds of destroy() against concurrent wraps. Every wrap either fails with "destroyed" or
        // produced a DEK that a fresh copy of the real key (not zeros) can open.
        byte[] raw = new byte[32];
        new java.security.SecureRandom().nextBytes(raw);
        KeyEncryptionKey zeros = new KeyEncryptionKey("kek-v1", new byte[32]);
        DistrictEnvelopeCipher zeroCipher = new DistrictEnvelopeCipher(KeyRing.of(zeros));
        for (int round = 0; round < 200; round++) {
            KeyEncryptionKey kek = new KeyEncryptionKey("kek-v1", raw);
            DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(kek));
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            Thread killer = Thread.ofPlatform().start(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                kek.destroy();
            });
            go.countDown();
            for (int i = 0; i < 20; i++) {
                try {
                    WrappedDek w = cipher.generateDek("district-a", "p");
                    assertThatThrownBy(() -> zeroCipher.encrypt(w, PLAINTEXT, "t:1"))
                            .as("a DEK wrapped under an all-zero key").isInstanceOf(EnvelopeCryptoException.class);
                } catch (EnvelopeCryptoException e) {
                    assertThat(e).hasMessageContaining("destroyed");
                }
            }
            killer.join();
        }
    }

    // ---- k-of-n escrow ---------------------------------------------------------------------------

    private static final List<String> THREE = List.of("superintendent", "isd-resa", "board-treasurer");

    @Test
    void twoOfThreeEscrowRecoversFromAnyTwoAndRebuildsTheSameKek() {
        try (SplitCustodyEscrow.Issued issued = SplitCustodyEscrow.issue("district-a", THREE)) {
            byte[] original = issued.recoveryKey();
            EscrowAnchor anchor = issued.anchor();
            List<EscrowShare> shares = issued.shares();
            assertThat(shares).hasSize(3);
            assertThat(shares).allSatisfy(s -> {
                assertThat(s.integrityHolds()).isTrue();
                assertThat(s.threshold()).isEqualTo(2);
                assertThat(s.total()).isEqualTo(3);
                assertThat(s.escrowId()).isEqualTo(anchor.escrowId());
            });
            assertThat(shares).extracting(EscrowShare::index).containsExactly(1, 2, 3);

            // Custodians receive printable lines; the anchor is printed on every envelope and stored.
            List<EscrowShare> reparsed = shares.stream().map(s -> EscrowShare.parse(s.encode())).toList();
            assertThat(shares.get(0).encode()).startsWith("HYD-ESCROW-2:");
            EscrowAnchor storedAnchor = EscrowAnchor.parse(anchor.encode());
            assertThat(storedAnchor).isEqualTo(anchor);
            for (List<EscrowShare> pair : List.of(
                    List.of(reparsed.get(0), reparsed.get(1)),
                    List.of(reparsed.get(0), reparsed.get(2)),
                    List.of(reparsed.get(2), reparsed.get(1)))) {
                assertThat(SplitCustodyEscrow.verify(pair, storedAnchor)).isTrue();
                assertThat(SplitCustodyEscrow.recover(pair, storedAnchor)).isEqualTo(original);
            }
            assertThat(SplitCustodyEscrow.recover(reparsed, storedAnchor)).isEqualTo(original); // all three work too

            byte[] recovered = SplitCustodyEscrow.recover(reparsed.subList(1, 3), storedAnchor);
            KeyEncryptionKey fromEscrow = SplitCustodyEscrow.deriveKek(recovered, "district-a", "kek-v1");
            KeyEncryptionKey again = SplitCustodyEscrow.deriveKek(original, "district-a", "kek-v1");
            assertThat(fromEscrow.sameKeyMaterial(again)).isTrue();
            // Domain separation: another version or district derives a different key.
            assertThat(fromEscrow.sameKeyMaterial(SplitCustodyEscrow.deriveKek(original, "district-a", "kek-v2"))).isFalse();
            assertThat(fromEscrow.sameKeyMaterial(SplitCustodyEscrow.deriveKek(original, "district-b", "kek-v1"))).isFalse();

            // A KEK rebuilt from the escrow opens a DEK wrapped before the "disaster".
            DistrictEnvelopeCipher before = new DistrictEnvelopeCipher(KeyRing.of(again));
            WrappedDek dek = before.generateDek("district-a", "student-pii");
            byte[] ct = before.encrypt(dek, PLAINTEXT, "students:42");
            DistrictEnvelopeCipher after = new DistrictEnvelopeCipher(KeyRing.of(fromEscrow));
            assertThat(after.decrypt(dek, ct, "students:42")).isEqualTo(PLAINTEXT);
            KeyMaterialZeroizer.wipeAll(recovered, original);
        }
    }

    @Test
    void fewerThanKSharesAreRefusedByTheHeaderNotByLuck() {
        try (SplitCustodyEscrow.Issued issued = SplitCustodyEscrow.issue("district-a",
                List.of("a-one", "b-two", "c-three", "d-four", "e-five"), 3)) {
            List<EscrowShare> s = issued.shares();
            EscrowAnchor anchor = issued.anchor();
            assertThatThrownBy(() -> SplitCustodyEscrow.recover(s.subList(0, 2), anchor))
                    .isInstanceOf(EnvelopeCryptoException.class).hasMessageContaining("3 of 5");
            assertThat(SplitCustodyEscrow.verify(List.of(s.get(0), s.get(1), s.get(1)), anchor)).isFalse();
            assertThat(SplitCustodyEscrow.verify(List.of(s.get(4), s.get(0), s.get(2)), anchor)).isTrue();
        }
    }

    @Test
    void sharesAreRefusedWhenTheyDoNotMatchTheAnchoredEscrow() {
        try (SplitCustodyEscrow.Issued real = SplitCustodyEscrow.issue("district-a", THREE);
                SplitCustodyEscrow.Issued fabricated = SplitCustodyEscrow.issue("district-a", THREE)) {
            // Someone issues a fresh, self-consistent escrow for the same district and hands it over as "the"
            // escrow. Against the stored anchor of the real escrow it is refused.
            assertThat(SplitCustodyEscrow.verify(fabricated.shares(), fabricated.anchor())).isTrue();
            assertThat(SplitCustodyEscrow.verify(fabricated.shares(), real.anchor())).isFalse();
            assertThatThrownBy(() -> SplitCustodyEscrow.recover(fabricated.shares(), real.anchor()))
                    .isInstanceOf(EnvelopeCryptoException.class).hasMessageContaining("anchor");
            // Same escrow id, different commitment (a forged anchor or a forged share header): refused.
            EscrowAnchor forged = new EscrowAnchor(real.anchor().escrowId(), fabricated.anchor().commitment());
            assertThat(SplitCustodyEscrow.verify(real.shares(), forged)).isFalse();
            assertThatThrownBy(() -> SplitCustodyEscrow.recover(real.shares(), null))
                    .isInstanceOf(EnvelopeCryptoException.class);
        }
    }

    @Test
    void rotationFromARecoveredKeyRequiresItToDeriveTheCurrentKek() {
        try (SplitCustodyEscrow.Issued real = SplitCustodyEscrow.issue("district-a", THREE);
                SplitCustodyEscrow.Issued fabricated = SplitCustodyEscrow.issue("district-a", THREE)) {
            byte[] realKey = real.recoveryKey();
            KeyEncryptionKey current = SplitCustodyEscrow.deriveKek(realKey, "district-a", "kek-v1");

            byte[] recovered = SplitCustodyEscrow.recover(real.shares().subList(0, 2), real.anchor());
            KeyEncryptionKey next = SplitCustodyEscrow.deriveNextKek(recovered, "district-a", current, "kek-v2");
            assertThat(next.version()).isEqualTo("kek-v2");
            assertThat(next.sameKeyMaterial(SplitCustodyEscrow.deriveKek(realKey, "district-a", "kek-v2"))).isTrue();

            // Even if the attacker also substituted the anchor, a fabricated escrow cannot drive a rotation:
            // its key does not derive the KEK the district actually runs on.
            byte[] fake = SplitCustodyEscrow.recover(fabricated.shares(), fabricated.anchor());
            assertThatThrownBy(() -> SplitCustodyEscrow.deriveNextKek(fake, "district-a", current, "kek-v2"))
                    .isInstanceOf(EnvelopeCryptoException.class).hasMessageContaining("current KEK");
            // Not to the same or an older version, and not for another district.
            assertThatThrownBy(() -> SplitCustodyEscrow.deriveNextKek(recovered, "district-a", current, "kek-v1"))
                    .isInstanceOf(EnvelopeCryptoException.class);
            assertThatThrownBy(() -> SplitCustodyEscrow.deriveNextKek(recovered, "district-b", current, "kek-v2"))
                    .isInstanceOf(EnvelopeCryptoException.class);
            KeyMaterialZeroizer.wipeAll(realKey, recovered, fake);
        }
    }

    @Test
    void aTamperedShareIsRejectedByItsIntegrityTagAndByRecovery() {
        try (SplitCustodyEscrow.Issued issued = SplitCustodyEscrow.issue("district-a", THREE)) {
            EscrowAnchor anchor = issued.anchor();
            EscrowShare good = issued.shares().get(0);
            EscrowShare other = issued.shares().get(1);
            byte[] flipped = good.shareBytes();
            flipped[0] ^= 1;

            // Corruption: stale tag.
            EscrowShare corrupt = good.withShareBytesAndStaleTag(flipped);
            assertThat(corrupt.integrityHolds()).isFalse();
            assertThatThrownBy(() -> SplitCustodyEscrow.recover(List.of(corrupt, other), anchor))
                    .isInstanceOf(EnvelopeCryptoException.class);

            // Attacker re-tags the modified share: the integrity tag now passes, the commitment still catches it.
            EscrowShare retagged = good.withShareBytesAndFreshTag(flipped);
            assertThat(retagged.integrityHolds()).isTrue();
            assertThat(SplitCustodyEscrow.verify(List.of(retagged, other), anchor)).isFalse();
            assertThatThrownBy(() -> SplitCustodyEscrow.recover(List.of(retagged, other), anchor))
                    .isInstanceOf(EnvelopeCryptoException.class).hasMessageContaining("commitment");

            // A tampered printable form (one character changed) does not verify.
            String encoded = good.encode();
            int at = encoded.lastIndexOf(':', encoded.lastIndexOf(':') - 1) + 2;
            String mangled = encoded.substring(0, at) + (encoded.charAt(at) == 'A' ? 'B' : 'A') + encoded.substring(at + 1);
            assertThat(SplitCustodyEscrow.verify(List.of(EscrowShare.parse(mangled), other), anchor)).isFalse();
            assertThatThrownBy(() -> EscrowShare.parse("HYD-ESCROW-2:garbage")).isInstanceOf(EnvelopeCryptoException.class);
            assertThatThrownBy(() -> EscrowShare.parse("NOPE")).isInstanceOf(EnvelopeCryptoException.class);
        }
    }

    @Test
    void theOldXorShareFormatIsRefusedWithAClearMessage() {
        String v1 = "HYD-ESCROW-1:district-a:0123456789abcdef:superintendent:1/2:"
                + "A".repeat(43) + ":" + "A".repeat(43) + ":" + "A".repeat(43);
        assertThatThrownBy(() -> EscrowShare.parse(v1))
                .isInstanceOf(EnvelopeCryptoException.class)
                .hasMessageContaining("HYD-ESCROW-1")
                .hasMessageContaining("re-issue");
    }

    @Test
    void shareIndicesParseStrictly() {
        try (SplitCustodyEscrow.Issued issued = SplitCustodyEscrow.issue("district-a", THREE)) {
            String[] p = issued.shares().get(0).encode().split(":", -1);
            assertThat(p[4]).isEqualTo("1/2/3");
            for (String bad : new String[] {
                    "+1/2/3", "01/2/3", "1/02/3", "1/2/03", "1/2/+3", " 1/2/3", "1/2/3 ", "1/2", "1/2/3/4",
                    "١/2/3", "0/2/3", "4/2/3", "1/1/3", "1/4/3", "1/2/9", "1/2/9999999999", "1//3", "-1/2/3"}) {
                String[] cut = p.clone();
                cut[4] = bad;
                assertThatThrownBy(() -> EscrowShare.parse(String.join(":", cut))).as("index %s", bad)
                        .isInstanceOf(EnvelopeCryptoException.class);
            }
        }
    }

    @Test
    void truncatedOrMalformedSharesFailCleanlyInsteadOfCrashingRecovery() {
        try (SplitCustodyEscrow.Issued issued = SplitCustodyEscrow.issue("district-a", THREE)) {
            String encoded = issued.shares().get(0).encode();
            String[] parts = encoded.split(":", -1);
            // Drop characters from the commitment, the share and the tag in turn.
            for (int field : new int[] {5, 6, 7}) {
                String[] cut = parts.clone();
                cut[field] = cut[field].substring(0, cut[field].length() - 4);
                assertThatThrownBy(() -> EscrowShare.parse(String.join(":", cut)))
                        .as("field %d truncated", field).isInstanceOf(EnvelopeCryptoException.class);
            }
            String[] empty = parts.clone();
            empty[6] = "";
            assertThatThrownBy(() -> EscrowShare.parse(String.join(":", empty))).isInstanceOf(EnvelopeCryptoException.class);
            assertThatThrownBy(() -> EscrowShare.parse(encoded.substring(0, encoded.length() - 10)))
                    .isInstanceOf(EnvelopeCryptoException.class);
            String[] badId = parts.clone();
            badId[2] = "xyz";
            assertThatThrownBy(() -> EscrowShare.parse(String.join(":", badId))).isInstanceOf(EnvelopeCryptoException.class);
            // verify() on whatever parses is a boolean, never an unchecked crash.
            assertThat(SplitCustodyEscrow.verify(List.of(EscrowShare.parse(encoded), EscrowShare.parse(encoded)),
                    issued.anchor())).isFalse();
            assertThatThrownBy(() -> EscrowAnchor.parse("HYD-ANCHOR-2:nothex:AAAA")).isInstanceOf(EnvelopeCryptoException.class);
        }
    }

    @Test
    void sharesFromDifferentEscrowsOrDistrictsDoNotCombine() {
        try (SplitCustodyEscrow.Issued one = SplitCustodyEscrow.issue("district-a", THREE);
                SplitCustodyEscrow.Issued two = SplitCustodyEscrow.issue("district-a", THREE);
                SplitCustodyEscrow.Issued otherDistrict = SplitCustodyEscrow.issue("district-b", THREE)) {
            EscrowAnchor anchor = one.anchor();
            assertThat(SplitCustodyEscrow.verify(List.of(one.shares().get(0), two.shares().get(1)), anchor)).isFalse();
            assertThat(SplitCustodyEscrow.verify(List.of(one.shares().get(0), otherDistrict.shares().get(1)), anchor)).isFalse();
            assertThat(SplitCustodyEscrow.verify(List.of(one.shares().get(0), one.shares().get(0)), anchor)).isFalse();
        }
    }

    @Test
    void escrowRefusesBadInput() {
        byte[] key = new byte[32];
        assertThatThrownBy(() -> SplitCustodyEscrow.split("district-a", key, List.of("only-one"), 2))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> SplitCustodyEscrow.split("district-a", key, List.of("same", "same"), 2))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> SplitCustodyEscrow.split("district-a", key, THREE, 1))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> SplitCustodyEscrow.split("district-a", key, THREE, 4))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> SplitCustodyEscrow.split("district-a", key,
                List.of("a", "b", "c", "d", "e", "f", "g", "h", "i"), 2)).isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> SplitCustodyEscrow.split("district-a", new byte[16], THREE, 2))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> SplitCustodyEscrow.split("Bad:Slug", key, THREE, 2))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> SplitCustodyEscrow.split("district-a", key, List.of("Bad:Label", "b"), 2))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> SplitCustodyEscrow.recover(List.of(), null)).isInstanceOf(EnvelopeCryptoException.class);
        // deriveKek validates its inputs rather than deriving something from garbage.
        assertThatThrownBy(() -> SplitCustodyEscrow.deriveKek(new byte[16], "district-a", "kek-v1"))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> SplitCustodyEscrow.deriveKek(null, "district-a", "kek-v1"))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> SplitCustodyEscrow.deriveKek(key, "district-a:kek-v9", "kek-v1"))
                .isInstanceOf(EnvelopeCryptoException.class);
        assertThatThrownBy(() -> SplitCustodyEscrow.deriveKek(key, null, "kek-v1"))
                .isInstanceOf(EnvelopeCryptoException.class);
    }

    // ---- HKDF, zeroizer ------------------------------------------------------------------------

    @Test
    void hkdfMatchesRfc5869TestCase1() {
        HexFormat hex = HexFormat.of();
        byte[] okm = Hkdf.derive(
                hex.parseHex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"),
                hex.parseHex("000102030405060708090a0b0c"),
                hex.parseHex("f0f1f2f3f4f5f6f7f8f9"),
                42);
        assertThat(hex.formatHex(okm)).isEqualTo(
                "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865");
    }

    @Test
    void zeroizerWipesBuffersEvenWhenTheBodyThrows() {
        byte[] a = {1, 2, 3};
        byte[] b = {4, 5, 6};
        KeyMaterialZeroizer.wipeAll(a);
        assertThat(a).containsOnly(0);
        KeyMaterialZeroizer.wipe(null);

        try (KeyMaterialZeroizer.Scope scope = KeyMaterialZeroizer.scope()) {
            scope.track(b);
            throw new IllegalStateException("boom");
        } catch (IllegalStateException expected) {
            assertThat(b).containsOnly(0);
        }

        KeyEncryptionKey kek = KeyEncryptionKey.generate("kek-v1");
        kek.destroy();
        // A destroyed KEK must refuse to work, not silently act as an all-zero key.
        assertThat(kek.isDestroyed()).isTrue();
        assertThat(kek.toString()).contains("destroyed");
        DistrictEnvelopeCipher dead = new DistrictEnvelopeCipher(KeyRing.of(kek));
        assertThatThrownBy(() -> dead.generateDek("district-a", "p")).isInstanceOf(EnvelopeCryptoException.class)
                .hasMessageContaining("destroyed");
        assertThatThrownBy(() -> kek.sameKeyMaterial(new KeyEncryptionKey("kek-v2", new byte[32])))
                .isInstanceOf(EnvelopeCryptoException.class);
    }

    // ---- redaction ---------------------------------------------------------------------------

    @Test
    void secretsNeverAppearInToStringOrExceptionMessages() {
        byte[] kekBytes = new byte[32];
        for (int i = 0; i < kekBytes.length; i++) {
            kekBytes[i] = (byte) (0xA0 + i);
        }
        KeyEncryptionKey kek = new KeyEncryptionKey("kek-v1", kekBytes);
        KeyRing ring = KeyRing.of(kek);
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(ring);
        WrappedDek dek = cipher.generateDek("district-a", "student-pii");
        SplitCustodyEscrow.Issued issued = SplitCustodyEscrow.issue("district-a", THREE);
        EscrowShare share = issued.shares().get(0);

        List<String> secrets = List.of(
                HexFormat.of().formatHex(kekBytes),
                HexFormat.of().withUpperCase().formatHex(kekBytes),
                Base64.getEncoder().encodeToString(kekBytes),
                Base64.getUrlEncoder().withoutPadding().encodeToString(kekBytes),
                Arrays.toString(kekBytes),
                Base64.getUrlEncoder().withoutPadding().encodeToString(share.shareBytes()),
                Base64.getUrlEncoder().withoutPadding().encodeToString(issued.recoveryKey()),
                HexFormat.of().formatHex(issued.recoveryKey()));

        List<String> rendered = List.of(
                kek.toString(), ring.toString(), cipher.toString(), dek.toString(),
                share.toString(), issued.toString());
        for (String text : rendered) {
            for (String secret : secrets) {
                assertThat(text).doesNotContain(secret);
            }
        }
        assertThat(kek.toString()).contains("kek-v1").contains("redacted");
        assertThat(share.toString()).contains("redacted");
        assertThat(ring.toString()).contains("redacted");
        assertThat(issued.toString()).contains("redacted");

        // Exceptions from the failure paths above never echo key bytes either.
        List<Throwable> thrown = List.of(
                catchAny(() -> new KeyEncryptionKey("kek-v1", Arrays.copyOf(kekBytes, 31))),
                catchAny(() -> cipher.decrypt(dek.withDistrictSlug("district-b"), new byte[64], "students:1")),
                catchAny(() -> cipher.decrypt(dek, new byte[64], "students:1")),
                catchAny(() -> cipher.rewrapDek(dek, "kek-v7")),
                catchAny(() -> SplitCustodyEscrow.recover(List.of(share), issued.anchor())),
                catchAny(() -> EscrowShare.parse(share.encode().replace("HYD-ESCROW-2", "XX"))));
        for (Throwable t : thrown) {
            assertThat(t).isInstanceOf(EnvelopeCryptoException.class);
            for (Throwable cause = t; cause != null; cause = cause.getCause()) {
                String text = String.valueOf(cause.getMessage()) + cause;
                for (String secret : secrets) {
                    assertThat(text).doesNotContain(secret);
                }
            }
        }
        issued.close();
    }

    private static Throwable catchAny(Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            return t;
        }
        throw new AssertionError("expected a failure");
    }
}
