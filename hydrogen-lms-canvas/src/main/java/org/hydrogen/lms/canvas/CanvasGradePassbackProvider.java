package org.hydrogen.lms.canvas;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.hydrogen.lms.canvas.CanvasGradeBatchRequest.StudentGradeUpdate;
import org.hydrogen.spi.LmsGradePassbackProvider;

/**
 * Separable Canvas LMS {@link LmsGradePassbackProvider} discovered via {@link java.util.ServiceLoader}.
 *
 * <p>The no-arg {@link java.util.ServiceLoader} constructor starts strictly <strong>fail-closed</strong>
 * (unconfigured), rejecting items cleanly without attempting any network activity until explicitly
 * constructed with a verified {@link CanvasConfig} and {@link CanvasTransport}.
 */
public final class CanvasGradePassbackProvider implements LmsGradePassbackProvider {

    public static final String PROVIDER_ID = "canvas-lms";
    private static final BigDecimal MAX_SCORE_CEILING = new BigDecimal("1000000");
    private static final int MAX_DECIMAL_PRECISION = 16;
    private static final int MAX_DECIMAL_SCALE = 6;

    private record AssignmentKey(String sectionRef, String assignmentRef) {}

    private record ValidatedEntry(String studentRef, BigDecimal score, BigDecimal maxScore) {}

    private record StudentTriplet(String sectionRef, String assignmentRef, String studentRef) {}

    private final CanvasConfig config;
    private final CanvasTransport transport;
    private final boolean configured;

    /**
     * Public no-arg constructor required by {@link java.util.ServiceLoader}; starts fail-closed / unconfigured.
     */
    public CanvasGradePassbackProvider() {
        this.config = null;
        this.transport = null;
        this.configured = false;
    }

    public CanvasGradePassbackProvider(CanvasConfig config) {
        this(Objects.requireNonNull(config, "config"), new HttpCanvasTransport(config));
    }

    public CanvasGradePassbackProvider(CanvasConfig config, CanvasTransport transport) {
        this.config = Objects.requireNonNull(config, "config");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.configured = true;
    }

    @Override
    public String providerId() {
        return PROVIDER_ID;
    }

    public boolean isConfigured() {
        return configured;
    }

    @Override
    public PassbackReceipt push(List<GradePassbackItem> items) {
        Objects.requireNonNull(items, "items");

        if (!configured) {
            if (items.isEmpty()) {
                return new PassbackReceipt(0, List.of("canvas-lms provider is not configured"));
            }
            List<String> unconfiguredRejections = new ArrayList<>(items.size());
            for (int i = 0; i < items.size(); i++) {
                unconfiguredRejections.add("item[" + i + "]: canvas-lms provider is not configured");
            }
            return new PassbackReceipt(0, unconfiguredRejections);
        }

        if (items.isEmpty()) {
            return new PassbackReceipt(0, List.of());
        }

        List<String> rejections = new ArrayList<>();
        Map<AssignmentKey, List<ValidatedEntry>> grouped = new LinkedHashMap<>();
        Set<StudentTriplet> seenInBatch = new HashSet<>();

        for (int i = 0; i < items.size(); i++) {
            GradePassbackItem item = items.get(i);
            if (item == null) {
                rejections.add("item[" + i + "]: grade passback item must not be null");
                continue;
            }
            if (!CanvasEndpointValidator.isSafePathSegment(item.sectionRef())) {
                rejections.add("item[" + i + "]: invalid sectionRef format (unsafe path segment)");
                continue;
            }
            if (!CanvasEndpointValidator.isSafePathSegment(item.assignmentRef())) {
                rejections.add("item[" + i + "]: invalid assignmentRef format (unsafe path segment)");
                continue;
            }
            if (!CanvasEndpointValidator.isSafePathSegment(item.studentRef())) {
                rejections.add("item[" + i + "]: invalid studentRef format (unsafe identifier)");
                continue;
            }
            if (item.score() != null) {
                if (!isBoundedDecimal(item.score()) || item.score().compareTo(BigDecimal.ZERO) < 0
                        || item.score().compareTo(MAX_SCORE_CEILING) > 0) {
                    rejections.add("item[" + i + "]: score must be a bounded non-negative decimal <= 1000000");
                    continue;
                }
            }
            if (item.maxScore() != null) {
                if (!isBoundedDecimal(item.maxScore()) || item.maxScore().compareTo(BigDecimal.ZERO) <= 0
                        || item.maxScore().compareTo(MAX_SCORE_CEILING) > 0) {
                    rejections.add("item[" + i + "]: maxScore must be a bounded strictly positive decimal <= 1000000");
                    continue;
                }
            }
            StudentTriplet triplet =
                    new StudentTriplet(item.sectionRef(), item.assignmentRef(), item.studentRef());
            if (!seenInBatch.add(triplet)) {
                rejections.add("item[" + i + "]: duplicate student entry for section and assignment in batch");
                continue;
            }

            grouped.computeIfAbsent(new AssignmentKey(item.sectionRef(), item.assignmentRef()), k -> new ArrayList<>())
                    .add(new ValidatedEntry(item.studentRef(), item.score(), item.maxScore()));
        }

        int accepted = 0;
        for (Map.Entry<AssignmentKey, List<ValidatedEntry>> group : grouped.entrySet()) {
            AssignmentKey key = group.getKey();
            List<ValidatedEntry> sortedEntries = group.getValue().stream()
                    .sorted(Comparator.comparing(ValidatedEntry::studentRef))
                    .toList();

            String idempotencyKey = computeBatchIdempotencyKey(key, sortedEntries);
            List<StudentGradeUpdate> updates = sortedEntries.stream()
                    .map(e -> new StudentGradeUpdate(e.studentRef(), e.score()))
                    .toList();

            CanvasGradeBatchRequest request = new CanvasGradeBatchRequest(
                    key.sectionRef(),
                    key.assignmentRef(),
                    idempotencyKey,
                    updates);

            submitSafely(request);
            accepted += sortedEntries.size();
        }

        return new PassbackReceipt(accepted, rejections);
    }

    private void submitSafely(CanvasGradeBatchRequest request) {
        try {
            transport.submitGrades(request);
        } catch (CanvasTransportException ex) {
            String msg = ex.getMessage();
            if (msg != null && msg.contains(config.bearerToken())) {
                throw new CanvasTransportException(
                        ex.statusCode(),
                        msg.replace(config.bearerToken(), "[REDACTED]"));
            }
            throw ex;
        } catch (RuntimeException ex) {
            String msg = ex.getMessage() == null ? "Canvas transport failure" : ex.getMessage();
            throw new CanvasTransportException(msg.replace(config.bearerToken(), "[REDACTED]"));
        }
    }

    static String computeBatchIdempotencyKey(AssignmentKey key, List<ValidatedEntry> sortedEntries) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable", ex);
        }
        updateToken(digest, "hydrogen-canvas-update-grades-v1");
        updateToken(digest, key.sectionRef());
        updateToken(digest, key.assignmentRef());
        for (ValidatedEntry entry : sortedEntries) {
            updateToken(digest, entry.studentRef());
            updateToken(digest, canonicalDecimal(entry.score()));
            updateToken(digest, canonicalDecimal(entry.maxScore()));
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void updateToken(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update((byte) ((bytes.length >>> 24) & 0xFF));
        digest.update((byte) ((bytes.length >>> 16) & 0xFF));
        digest.update((byte) ((bytes.length >>> 8) & 0xFF));
        digest.update((byte) (bytes.length & 0xFF));
        digest.update(bytes);
    }

    private static boolean isBoundedDecimal(BigDecimal value) {
        return value.precision() <= MAX_DECIMAL_PRECISION && Math.abs(value.scale()) <= MAX_DECIMAL_SCALE;
    }

    private static String canonicalDecimal(BigDecimal value) {
        if (value == null) {
            return "<null>";
        }
        if (value.compareTo(BigDecimal.ZERO) == 0) {
            return "0";
        }
        return value.stripTrailingZeros().toPlainString();
    }
}
