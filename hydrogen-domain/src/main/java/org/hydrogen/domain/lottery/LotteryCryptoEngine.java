package org.hydrogen.domain.lottery;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.domain.lottery.LotteryModels.ChainVerificationResult;
import org.hydrogen.domain.lottery.LotteryModels.DrawReplayEntry;
import org.hydrogen.domain.lottery.LotteryModels.LotteryApplicationRow;
import org.hydrogen.domain.lottery.LotteryModels.LotteryAuditEntry;
import org.hydrogen.domain.lottery.LotteryModels.RankedEntry;

/**
 * Pure, deterministic cryptographic primitives for the Charter &amp; School-of-Choice Lottery Engine.
 *
 * <p>Cryptographic invariants:
 * <ul>
 *   <li>32-byte {@link SecureRandom} seed encoded as 64 lowercase hexadecimal characters;</li>
 *   <li>Commitment: {@code SHA-256(seedHex)} published before intake closes;</li>
 *   <li>Per-entry draw hash: {@code SHA-256(seedHex + ":" + cycleId + ":" + applicationId)};</li>
 *   <li>Deterministic ranking order: {@code (effectivePriorityTier ASC, drawHashSha256 ASC, applicationId ASC)};</li>
 *   <li>Append-only audit chain hash: {@code SHA-256(prevHash + "|" + cycleId + "|" + sequenceNum + "|" + eventType + "|" + payloadJson)}
 *       with genesis {@code prevHash = "0".repeat(64)}.</li>
 * </ul>
 */
public final class LotteryCryptoEngine {

    /** 64-zero genesis hash for sequence number 1 of any cycle's audit chain. */
    public static final String GENESIS_PREV_HASH = "0".repeat(64);

    private static final int SEED_BYTES = 32;
    private static final int SHA256_HEX_LEN = 64;
    private static final String LOOKUP_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final HexFormat LOWER_HEX = HexFormat.of();

    private LotteryCryptoEngine() {}

    /** Minimal input required to deterministically rank one applicant in a cycle draw. */
    public record ApplicantDrawInput(long applicationId, int effectivePriorityTier) {}

    /** Result of independently replaying a draw from a revealed seed against stored application hashes/ranks. */
    public record DrawReplayResult(
            boolean commitmentValid,
            boolean allHashesMatch,
            boolean allRanksMatch,
            List<DrawReplayEntry> entries) {

        public DrawReplayResult {
            entries = entries != null ? List.copyOf(entries) : List.of();
        }

        public boolean isValid() {
            return commitmentValid && allHashesMatch && allRanksMatch;
        }
    }

    /** Generates a cryptographically strong 32-byte random seed encoded as 64 lowercase hex characters. */
    public static String generateSeedHex() {
        byte[] bytes = new byte[SEED_BYTES];
        SECURE_RANDOM.nextBytes(bytes);
        return LOWER_HEX.formatHex(bytes);
    }

    /** Generates an opaque, human-readable public lookup code of the form {@code LOT-XXXX-XXXX}. */
    public static String generatePublicLookupCode() {
        StringBuilder sb = new StringBuilder(13);
        sb.append("LOT-");
        for (int i = 0; i < 4; i++) {
            sb.append(LOOKUP_ALPHABET.charAt(SECURE_RANDOM.nextInt(LOOKUP_ALPHABET.length())));
        }
        sb.append('-');
        for (int i = 0; i < 4; i++) {
            sb.append(LOOKUP_ALPHABET.charAt(SECURE_RANDOM.nextInt(LOOKUP_ALPHABET.length())));
        }
        return sb.toString();
    }

    /** Validates and canonicalizes a 64-character hexadecimal string to lowercase. */
    public static String normalizeHex64(String hex, String fieldName) {
        if (hex == null) {
            throw new IllegalArgumentException(fieldName + " is required.");
        }
        String trimmed = hex.trim().toLowerCase(Locale.ROOT);
        if (trimmed.length() != SHA256_HEX_LEN) {
            throw new IllegalArgumentException(fieldName + " must be exactly 64 hexadecimal characters.");
        }
        for (int i = 0; i < SHA256_HEX_LEN; i++) {
            char c = trimmed.charAt(i);
            boolean isHex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!isHex) {
                throw new IllegalArgumentException(fieldName + " must contain only hexadecimal characters.");
            }
        }
        return trimmed;
    }

    /** Computes {@code SHA-256(seedHex)} commitment digest in lowercase hex. */
    public static String computeCommitmentSha256(String seedHex) {
        String canonicalSeed = normalizeHex64(seedHex, "seedHex");
        return sha256Hex(canonicalSeed);
    }

    /**
     * Verifies {@code SHA-256(revealedSeedHex) == expectedCommitmentSha256} in constant time (fail-closed).
     */
    public static boolean verifyCommitment(String revealedSeedHex, String expectedCommitmentSha256) {
        if (revealedSeedHex == null || expectedCommitmentSha256 == null) {
            return false;
        }
        String canonicalSeed;
        String canonicalExpected;
        try {
            canonicalSeed = normalizeHex64(revealedSeedHex, "revealedSeedHex");
            canonicalExpected = normalizeHex64(expectedCommitmentSha256, "expectedCommitmentSha256");
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        String computed = sha256Hex(canonicalSeed);
        return constantTimeEquals(computed, canonicalExpected);
    }

    /** Computes deterministic per-entry draw hash: {@code SHA-256(seedHex + ":" + cycleId + ":" + applicationId)}. */
    public static String computeDrawHashSha256(String seedHex, long cycleId, long applicationId) {
        String canonicalSeed = normalizeHex64(seedHex, "seedHex");
        if (cycleId <= 0) {
            throw new IllegalArgumentException("cycleId must be positive.");
        }
        if (applicationId <= 0) {
            throw new IllegalArgumentException("applicationId must be positive.");
        }
        return sha256Hex(canonicalSeed + ":" + cycleId + ":" + applicationId);
    }

    /**
     * Deterministically hashes and ranks all applicants by
     * {@code (effectivePriorityTier ASC, drawHashSha256 ASC, applicationId ASC)}.
     */
    public static List<RankedEntry> rankApplicants(
            String seedHex, long cycleId, List<ApplicantDrawInput> applicants) {
        String canonicalSeed = normalizeHex64(seedHex, "seedHex");
        Objects.requireNonNull(applicants, "applicants");
        if (cycleId <= 0) {
            throw new IllegalArgumentException("cycleId must be positive.");
        }

        record Candidate(long applicationId, int effectivePriorityTier, String drawHashSha256) {}

        List<Candidate> candidates = new ArrayList<>(applicants.size());
        for (ApplicantDrawInput input : applicants) {
            Objects.requireNonNull(input, "applicant input");
            if (input.effectivePriorityTier() < LotteryModels.TIER_SIBLING
                    || input.effectivePriorityTier() > LotteryModels.TIER_GENERAL) {
                throw new IllegalArgumentException(
                        "effectivePriorityTier must be between 1 and 4 for application " + input.applicationId());
            }
            String drawHash = computeDrawHashSha256(canonicalSeed, cycleId, input.applicationId());
            candidates.add(new Candidate(input.applicationId(), input.effectivePriorityTier(), drawHash));
        }

        candidates.sort(Comparator.comparingInt(Candidate::effectivePriorityTier)
                .thenComparing(Candidate::drawHashSha256)
                .thenComparingLong(Candidate::applicationId));

        List<RankedEntry> ranked = new ArrayList<>(candidates.size());
        for (int i = 0; i < candidates.size(); i++) {
            Candidate c = candidates.get(i);
            ranked.add(new RankedEntry(c.applicationId(), c.effectivePriorityTier(), c.drawHashSha256(), i + 1));
        }
        return List.copyOf(ranked);
    }

    /**
     * Computes append-only audit chain entry hash:
     * {@code SHA-256(prevHash + "|" + cycleId + "|" + sequenceNum + "|" + eventType + "|" + payloadJson)}.
     */
    public static String computeAuditEntrySha256(
            String prevEntrySha256,
            long cycleId,
            int sequenceNum,
            String eventType,
            String payloadJson) {
        String canonicalPrev = normalizeHex64(prevEntrySha256, "prevEntrySha256");
        if (cycleId <= 0) {
            throw new IllegalArgumentException("cycleId must be positive.");
        }
        if (sequenceNum < 1) {
            throw new IllegalArgumentException("sequenceNum must be >= 1.");
        }
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("eventType is required.");
        }
        if (payloadJson == null) {
            throw new IllegalArgumentException("payloadJson is required.");
        }
        String canonicalInput = canonicalPrev
                + "|" + cycleId
                + "|" + sequenceNum
                + "|" + eventType
                + "|" + payloadJson;
        return sha256Hex(canonicalInput);
    }

    /**
     * Verifies an entire ordered audit chain for {@code cycleId} from genesis ({@code "0".repeat(64)})
     * through the latest entry.
     */
    public static ChainVerificationResult verifyChain(long cycleId, List<LotteryAuditEntry> entries) {
        Objects.requireNonNull(entries, "entries");
        if (entries.isEmpty()) {
            return new ChainVerificationResult(cycleId, true, 0, GENESIS_PREV_HASH, null);
        }

        String expectedPrev = GENESIS_PREV_HASH;
        int expectedSeq = 1;
        String headHash = GENESIS_PREV_HASH;

        for (LotteryAuditEntry entry : entries) {
            if (entry == null) {
                return new ChainVerificationResult(
                        cycleId, false, entries.size(), headHash, "Encountered null audit entry at sequence " + expectedSeq);
            }
            if (entry.cycleId() != cycleId) {
                return new ChainVerificationResult(
                        cycleId, false, entries.size(), headHash,
                        "Audit entry " + entry.id() + " belongs to cycle " + entry.cycleId() + " instead of " + cycleId);
            }
            if (entry.sequenceNum() != expectedSeq) {
                return new ChainVerificationResult(
                        cycleId, false, entries.size(), headHash,
                        "Expected sequence_num " + expectedSeq + " but found " + entry.sequenceNum());
            }
            if (entry.prevEntrySha256() == null
                    || !constantTimeEquals(entry.prevEntrySha256().trim().toLowerCase(Locale.ROOT), expectedPrev)) {
                return new ChainVerificationResult(
                        cycleId, false, entries.size(), headHash,
                        "Broken prev_entry_sha256 link at sequence_num " + expectedSeq);
            }
            String recomputed;
            try {
                recomputed = computeAuditEntrySha256(
                        expectedPrev,
                        cycleId,
                        entry.sequenceNum(),
                        entry.eventType(),
                        entry.payloadJson());
            } catch (IllegalArgumentException ex) {
                return new ChainVerificationResult(
                        cycleId, false, entries.size(), headHash,
                        "Invalid audit entry data at sequence_num " + expectedSeq + ": " + ex.getMessage());
            }
            if (entry.entrySha256() == null
                    || !constantTimeEquals(entry.entrySha256().trim().toLowerCase(Locale.ROOT), recomputed)) {
                return new ChainVerificationResult(
                        cycleId, false, entries.size(), headHash,
                        "Entry SHA-256 mismatch at sequence_num " + expectedSeq);
            }
            expectedPrev = recomputed;
            headHash = recomputed;
            expectedSeq++;
        }

        return new ChainVerificationResult(cycleId, true, entries.size(), headHash, null);
    }

    /**
     * Independently replays a completed lottery draw from {@code revealedSeedHex} and compares every
     * recomputed draw hash and deterministic rank against the stored {@link LotteryApplicationRow}s.
     */
    public static DrawReplayResult replayDraw(
            long cycleId,
            String seedCommitmentSha256,
            String revealedSeedHex,
            List<LotteryApplicationRow> applications) {
        Objects.requireNonNull(applications, "applications");
        boolean commitmentValid = verifyCommitment(revealedSeedHex, seedCommitmentSha256);
        if (!commitmentValid) {
            return new DrawReplayResult(false, false, false, List.of());
        }

        List<LotteryApplicationRow> drawnApps = new ArrayList<>();
        Map<Long, LotteryApplicationRow> byId = new LinkedHashMap<>();
        List<ApplicantDrawInput> inputs = new ArrayList<>();
        for (LotteryApplicationRow app : applications) {
            if (app.drawHashSha256() != null || app.lotteryRank() != null) {
                drawnApps.add(app);
                byId.put(app.id(), app);
                inputs.add(new ApplicantDrawInput(app.id(), app.effectivePriorityTier()));
            }
        }

        List<RankedEntry> recomputed = rankApplicants(revealedSeedHex, cycleId, inputs);
        List<DrawReplayEntry> replayEntries = new ArrayList<>(recomputed.size());
        boolean allHashesMatch = true;
        boolean allRanksMatch = true;

        for (RankedEntry entry : recomputed) {
            LotteryApplicationRow stored = byId.get(entry.applicationId());
            String storedHash = stored != null && stored.drawHashSha256() != null
                    ? stored.drawHashSha256().trim().toLowerCase(Locale.ROOT)
                    : null;
            boolean hashMatches = storedHash != null && constantTimeEquals(storedHash, entry.drawHashSha256());
            boolean rankMatches = stored != null && stored.lotteryRank() != null
                    && stored.lotteryRank().intValue() == entry.lotteryRank();
            if (!hashMatches) {
                allHashesMatch = false;
            }
            if (!rankMatches) {
                allRanksMatch = false;
            }
            replayEntries.add(new DrawReplayEntry(
                    entry.applicationId(),
                    stored != null ? stored.publicLookupCode() : "",
                    entry.effectivePriorityTier(),
                    storedHash,
                    entry.drawHashSha256(),
                    stored != null ? stored.lotteryRank() : null,
                    entry.lotteryRank(),
                    hashMatches,
                    rankMatches));
        }

        return new DrawReplayResult(true, allHashesMatch, allRanksMatch, replayEntries);
    }

    /** Computes lowercase 64-char SHA-256 hex digest of UTF-8 text. */
    public static String sha256Hex(String utf8Input) {
        Objects.requireNonNull(utf8Input, "utf8Input");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(utf8Input.getBytes(StandardCharsets.UTF_8));
            return LOWER_HEX.formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable in JVM", e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }
}
