package org.hydrogen.reporting.verify;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.reporting.engine.ReportingRows;

/**
 * Pure-JVM deterministic verifier for numeric literals and percentages cited in AI commentary.
 *
 * <p>Extracts every numeric literal and percentage from AI prose and verifies each against exact
 * {@link ReportingRows} cell values AND derived {@link BigDecimal} aggregates ({@code rowCount}, per-column
 * {@code SUM}, {@code AVG}, {@code MIN}, {@code MAX}, column-share ratios/percentages, and same-row /
 * column-sum ratios/percentages within a configurable rounding tolerance, default {@code 0.01}).
 *
 * <p>Fails closed: any unverified or fabricated number sets {@link Status#BLOCKED} (default) or
 * {@link Status#FLAGGED} (redacting unverified numbers in place) so unverified figures are never displayed,
 * and produces a structured RFC-8259 JSON report suitable for {@code dbo.ai_numeric_verifications.report_json}.
 */
public final class NumericCitationVerifier {

    public static final BigDecimal DEFAULT_TOLERANCE = new BigDecimal("0.01");
    public static final String REDACTED_PLACEHOLDER = "[UNVERIFIED_NUMBER_REDACTED]";

    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final int DIVISION_SCALE = 6;
    private static final int MAX_PAIRWISE_COLUMNS = 25;

    /**
     * Matches standalone numeric literals with optional leading minus, optional {@code $}, comma-grouped
     * or plain digits, optional fractional part, and optional percentage suffix ({@code %}, {@code percent},
     * {@code pct}). Excludes digits embedded inside alphanumeric words.
     */
    private static final Pattern NUMBER_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9_])(?<neg>-(?=[\\d$]))?(?<currency>\\$)?(?<num>(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)?)"
                    + "(?<pct>\\s*%(?!\\w)|\\s+(?:percent|pct)\\b)?(?![A-Za-z0-9_])",
            Pattern.CASE_INSENSITIVE);

    /** ISO-8601 dates/timestamps (e.g. {@code 2026-09-01}, {@code 2026-09-01T14:30:00Z}) are not metric figures. */
    private static final Pattern ISO_DATE_PATTERN =
            Pattern.compile("\\b\\d{4}-\\d{2}-\\d{2}(?:[T ]\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d+)?)?Z?)?\\b");

    /** Alphanumeric hyphenated identifiers (e.g. {@code RW-101}, {@code T2-09}, {@code SE-4159}). */
    private static final Pattern CODE_IDENTIFIER_PATTERN =
            Pattern.compile("\\b[A-Za-z][A-Za-z0-9]*-\\d+(?:-[A-Za-z0-9]+)*\\b");

    public enum Status {
        VERIFIED("verified"),
        FLAGGED("flagged"),
        BLOCKED("blocked");

        private final String dbValue;

        Status(String dbValue) {
            this.dbValue = dbValue;
        }

        /** Lowercase value matching {@code dbo.ai_numeric_verifications.status}. */
        public String dbValue() {
            return dbValue;
        }
    }

    public enum Policy {
        /** Replaces entire commentary with a fail-closed blocked notice if any number is unverified. */
        BLOCK_ON_UNVERIFIED,
        /** Redacts each unverified numeric literal in place and marks status {@link Status#FLAGGED}. */
        FLAG_AND_REDACT
    }

    public record ClaimCheck(
            String rawText,
            BigDecimal parsedValue,
            boolean percentage,
            int startOffset,
            int endOffset,
            boolean verified,
            String matchedSource,
            BigDecimal matchedValue) {

        public ClaimCheck {
            Objects.requireNonNull(rawText, "rawText");
            Objects.requireNonNull(parsedValue, "parsedValue");
        }
    }

    public record VerificationResult(
            Status status,
            String originalText,
            String safeText,
            int totalClaims,
            int verifiedClaims,
            int unverifiedClaims,
            BigDecimal tolerance,
            List<ClaimCheck> claims,
            String reportJson) {

        public VerificationResult {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(originalText, "originalText");
            Objects.requireNonNull(safeText, "safeText");
            Objects.requireNonNull(tolerance, "tolerance");
            claims = List.copyOf(Objects.requireNonNull(claims, "claims"));
            Objects.requireNonNull(reportJson, "reportJson");
        }

        public boolean isVerified() {
            return status == Status.VERIFIED;
        }

        public boolean isBlocked() {
            return status == Status.BLOCKED;
        }
    }

    private record Candidate(String source, BigDecimal value) {}

    private record Span(int start, int end) {
        boolean overlaps(int s, int e) {
            return s < end && e > start;
        }
    }

    private final BigDecimal tolerance;

    public NumericCitationVerifier() {
        this(DEFAULT_TOLERANCE);
    }

    public NumericCitationVerifier(BigDecimal tolerance) {
        Objects.requireNonNull(tolerance, "tolerance");
        if (tolerance.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("tolerance must be non-negative");
        }
        this.tolerance = tolerance;
    }

    public BigDecimal tolerance() {
        return tolerance;
    }

    public VerificationResult verify(String commentary, ReportingRows rows) {
        return verify(commentary, rows == null ? List.of() : List.of(rows), Policy.BLOCK_ON_UNVERIFIED);
    }

    public VerificationResult verify(String commentary, ReportingRows rows, Policy policy) {
        return verify(commentary, rows == null ? List.of() : List.of(rows), policy);
    }

    public VerificationResult verify(String commentary, List<ReportingRows> resultSets) {
        return verify(commentary, resultSets, Policy.BLOCK_ON_UNVERIFIED);
    }

    public VerificationResult verify(String commentary, List<ReportingRows> resultSets, Policy policy) {
        String text = commentary == null ? "" : commentary;
        Policy effectivePolicy = policy == null ? Policy.BLOCK_ON_UNVERIFIED : policy;
        List<ReportingRows> sets = resultSets == null ? List.of() : resultSets;

        List<Candidate> valueCandidates = new ArrayList<>();
        List<Candidate> percentCandidates = new ArrayList<>();
        collectGroundTruth(sets, valueCandidates, percentCandidates);

        List<Span> excludedSpans = findExcludedSpans(text);
        List<ClaimCheck> claims = new ArrayList<>();

        Matcher matcher = NUMBER_PATTERN.matcher(text);
        while (matcher.find()) {
            int start = matcher.start();
            int end = matcher.end();
            if (isExcluded(start, end, excludedSpans, text)) {
                continue;
            }
            String raw = matcher.group();
            String neg = matcher.group("neg");
            String digits = matcher.group("num").replace(",", "");
            String pctGroup = matcher.group("pct");
            boolean isPct = pctGroup != null && !pctGroup.isBlank();

            BigDecimal parsed;
            try {
                parsed = new BigDecimal(neg != null ? "-" + digits : digits);
            } catch (NumberFormatException ignored) {
                continue;
            }

            Candidate match = findMatch(parsed, isPct, valueCandidates, percentCandidates);
            if (match != null) {
                claims.add(new ClaimCheck(raw, parsed, isPct, start, end, true, match.source(), match.value()));
            } else {
                claims.add(new ClaimCheck(raw, parsed, isPct, start, end, false, null, null));
            }
        }

        int total = claims.size();
        int verified = 0;
        for (ClaimCheck c : claims) {
            if (c.verified()) {
                verified++;
            }
        }
        int unverified = total - verified;

        Status status;
        String safeText;
        if (unverified == 0) {
            status = Status.VERIFIED;
            safeText = text;
        } else if (effectivePolicy == Policy.FLAG_AND_REDACT) {
            status = Status.FLAGGED;
            safeText = redactUnverified(text, claims);
        } else {
            status = Status.BLOCKED;
            safeText = "AI commentary was blocked by deterministic numeric verification because "
                    + unverified
                    + (unverified == 1 ? " numeric claim" : " numeric claims")
                    + " could not be verified against the executed reporting query results.";
        }

        String reportJson = buildReportJson(status, total, verified, unverified, claims);
        return new VerificationResult(status, text, safeText, total, verified, unverified, tolerance, claims, reportJson);
    }

    private Candidate findMatch(
            BigDecimal claimed,
            boolean isPercentage,
            List<Candidate> valueCandidates,
            List<Candidate> percentCandidates) {
        if (isPercentage) {
            Candidate exactPct = findExact(claimed, percentCandidates);
            if (exactPct != null) {
                return exactPct;
            }
            Candidate exactVal = findExact(claimed, valueCandidates);
            if (exactVal != null) {
                return exactVal;
            }
            Candidate nearPct = findWithinTolerance(claimed, percentCandidates);
            Candidate nearVal = findWithinTolerance(claimed, valueCandidates);
            return closerOf(claimed, nearPct, nearVal);
        }
        Candidate exactVal = findExact(claimed, valueCandidates);
        if (exactVal != null) {
            return exactVal;
        }
        return findWithinTolerance(claimed, valueCandidates);
    }

    private static Candidate findExact(BigDecimal claimed, List<Candidate> candidates) {
        for (Candidate c : candidates) {
            if (c.value().compareTo(claimed) == 0) {
                return c;
            }
        }
        return null;
    }

    private Candidate findWithinTolerance(BigDecimal claimed, List<Candidate> candidates) {
        Candidate best = null;
        BigDecimal bestDiff = null;
        for (Candidate c : candidates) {
            BigDecimal diff = c.value().subtract(claimed).abs();
            if (diff.compareTo(tolerance) <= 0) {
                if (bestDiff == null || diff.compareTo(bestDiff) < 0) {
                    best = c;
                    bestDiff = diff;
                }
            }
        }
        return best;
    }

    private static Candidate closerOf(BigDecimal claimed, Candidate a, Candidate b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        BigDecimal da = a.value().subtract(claimed).abs();
        BigDecimal db = b.value().subtract(claimed).abs();
        return da.compareTo(db) <= 0 ? a : b;
    }

    private static void collectGroundTruth(
            List<ReportingRows> sets,
            List<Candidate> valueCandidates,
            List<Candidate> percentCandidates) {
        for (int s = 0; s < sets.size(); s++) {
            ReportingRows rs = sets.get(s);
            if (rs == null) {
                continue;
            }
            String prefix = sets.size() > 1 ? "set" + s + "." : "";
            List<Map<String, Object>> rows = rs.rows();
            valueCandidates.add(new Candidate("aggregate:" + prefix + "rowCount", BigDecimal.valueOf(rows.size())));

            List<String> columns = rs.columns();
            Map<String, List<BigDecimal>> colValues = new LinkedHashMap<>();
            Map<String, BigDecimal> colSums = new LinkedHashMap<>();
            List<Map<String, BigDecimal>> parsedRows = new ArrayList<>(rows.size());

            for (int r = 0; r < rows.size(); r++) {
                Map<String, Object> row = rows.get(r);
                Map<String, BigDecimal> numericRow = new LinkedHashMap<>();
                for (String col : columns) {
                    BigDecimal val = toBigDecimal(row.get(col));
                    if (val != null) {
                        valueCandidates.add(new Candidate("cell:" + prefix + col + "[" + r + "]", val));
                        if (val.abs().compareTo(BigDecimal.ONE) <= 0) {
                            percentCandidates.add(new Candidate(
                                    "cell_pct:" + prefix + col + "[" + r + "]", val.multiply(HUNDRED)));
                        }
                        colValues.computeIfAbsent(col, k -> new ArrayList<>()).add(val);
                        numericRow.put(col, val);
                    }
                }
                parsedRows.add(numericRow);
            }

            // Per-column aggregates: SUM, AVG, MIN, MAX, and cell/SUM shares.
            for (Map.Entry<String, List<BigDecimal>> entry : colValues.entrySet()) {
                String col = entry.getKey();
                List<BigDecimal> vals = entry.getValue();
                if (vals.isEmpty()) {
                    continue;
                }
                BigDecimal sum = BigDecimal.ZERO;
                BigDecimal min = vals.getFirst();
                BigDecimal max = vals.getFirst();
                for (BigDecimal v : vals) {
                    sum = sum.add(v);
                    if (v.compareTo(min) < 0) {
                        min = v;
                    }
                    if (v.compareTo(max) > 0) {
                        max = v;
                    }
                }
                BigDecimal avg = sum.divide(BigDecimal.valueOf(vals.size()), DIVISION_SCALE, RoundingMode.HALF_UP);
                colSums.put(col, sum);

                valueCandidates.add(new Candidate("aggregate:" + prefix + "SUM(" + col + ")", sum));
                valueCandidates.add(new Candidate("aggregate:" + prefix + "AVG(" + col + ")", avg));
                valueCandidates.add(new Candidate("aggregate:" + prefix + "MIN(" + col + ")", min));
                valueCandidates.add(new Candidate("aggregate:" + prefix + "MAX(" + col + ")", max));
                if (avg.abs().compareTo(BigDecimal.ONE) <= 0) {
                    percentCandidates.add(new Candidate(
                            "aggregate_pct:" + prefix + "AVG(" + col + ")", avg.multiply(HUNDRED)));
                }

                if (sum.compareTo(BigDecimal.ZERO) != 0) {
                    for (int i = 0; i < vals.size(); i++) {
                        BigDecimal v = vals.get(i);
                        BigDecimal ratio = v.divide(sum, DIVISION_SCALE, RoundingMode.HALF_UP);
                        BigDecimal pct = v.multiply(HUNDRED).divide(sum, DIVISION_SCALE, RoundingMode.HALF_UP);
                        valueCandidates.add(
                                new Candidate("share:" + prefix + col + "[" + i + "]/SUM(" + col + ")", ratio));
                        percentCandidates.add(
                                new Candidate("share_pct:" + prefix + col + "[" + i + "]/SUM(" + col + ")", pct));
                    }
                }
            }

            // Same-row pair ratios (e.g. present_count / total_students -> 95.00%).
            for (int r = 0; r < parsedRows.size(); r++) {
                Map<String, BigDecimal> numericRow = parsedRows.get(r);
                if (numericRow.size() < 2) {
                    continue;
                }
                List<Map.Entry<String, BigDecimal>> entries = new ArrayList<>(numericRow.entrySet());
                int cap = Math.min(entries.size(), MAX_PAIRWISE_COLUMNS);
                for (int i = 0; i < cap; i++) {
                    for (int j = 0; j < cap; j++) {
                        if (i == j) {
                            continue;
                        }
                        BigDecimal num = entries.get(i).getValue();
                        BigDecimal den = entries.get(j).getValue();
                        if (den.compareTo(BigDecimal.ZERO) == 0) {
                            continue;
                        }
                        String label = prefix + entries.get(i).getKey() + "/" + entries.get(j).getKey() + "[" + r + "]";
                        valueCandidates.add(new Candidate(
                                "ratio:" + label, num.divide(den, DIVISION_SCALE, RoundingMode.HALF_UP)));
                        percentCandidates.add(new Candidate(
                                "pct:" + label, num.multiply(HUNDRED).divide(den, DIVISION_SCALE, RoundingMode.HALF_UP)));
                    }
                }
            }

            // Column-sum pair ratios (e.g. SUM(present) / SUM(enrolled) -> 94.52%).
            if (colSums.size() >= 2) {
                List<Map.Entry<String, BigDecimal>> entries = new ArrayList<>(colSums.entrySet());
                int cap = Math.min(entries.size(), MAX_PAIRWISE_COLUMNS);
                for (int i = 0; i < cap; i++) {
                    for (int j = 0; j < cap; j++) {
                        if (i == j) {
                            continue;
                        }
                        BigDecimal num = entries.get(i).getValue();
                        BigDecimal den = entries.get(j).getValue();
                        if (den.compareTo(BigDecimal.ZERO) == 0) {
                            continue;
                        }
                        String label = prefix + "SUM(" + entries.get(i).getKey() + ")/SUM("
                                + entries.get(j).getKey() + ")";
                        valueCandidates.add(new Candidate(
                                "ratio:" + label, num.divide(den, DIVISION_SCALE, RoundingMode.HALF_UP)));
                        percentCandidates.add(new Candidate(
                                "pct:" + label, num.multiply(HUNDRED).divide(den, DIVISION_SCALE, RoundingMode.HALF_UP)));
                    }
                }
            }
        }
    }

    private static BigDecimal toBigDecimal(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal bd) {
            return bd;
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            return BigDecimal.valueOf(((Number) value).longValue());
        }
        if (value instanceof BigInteger bi) {
            return new BigDecimal(bi);
        }
        if (value instanceof Double d) {
            return Double.isFinite(d) ? BigDecimal.valueOf(d) : null;
        }
        if (value instanceof Float f) {
            return Float.isFinite(f) ? BigDecimal.valueOf(f.doubleValue()) : null;
        }
        if (value instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.isEmpty()) {
                return null;
            }
            if (trimmed.startsWith("$")) {
                trimmed = trimmed.substring(1).trim();
            }
            if (trimmed.endsWith("%")) {
                trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
            }
            String ungrouped = trimmed.replace(",", "");
            if (!ungrouped.matches("-?(?:\\d+)(?:\\.\\d+)?")) {
                return null;
            }
            try {
                return new BigDecimal(ungrouped);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static List<Span> findExcludedSpans(String text) {
        List<Span> spans = new ArrayList<>();
        Matcher dates = ISO_DATE_PATTERN.matcher(text);
        while (dates.find()) {
            spans.add(new Span(dates.start(), dates.end()));
        }
        Matcher codes = CODE_IDENTIFIER_PATTERN.matcher(text);
        while (codes.find()) {
            spans.add(new Span(codes.start(), codes.end()));
        }
        return spans;
    }

    private static boolean isExcluded(int start, int end, List<Span> excludedSpans, String text) {
        for (Span span : excludedSpans) {
            if (span.overlaps(start, end)) {
                return true;
            }
        }
        // Skip numbers glued after a hyphenated word token like "grade-10" if not caught above.
        if (start > 0 && text.charAt(start - 1) == '-' && start >= 2 && Character.isLetter(text.charAt(start - 2))) {
            return true;
        }
        return false;
    }

    private static String redactUnverified(String text, List<ClaimCheck> claims) {
        StringBuilder out = new StringBuilder(text.length());
        int cursor = 0;
        for (ClaimCheck claim : claims) {
            if (!claim.verified()) {
                out.append(text, cursor, claim.startOffset());
                out.append(REDACTED_PLACEHOLDER);
                cursor = claim.endOffset();
            }
        }
        out.append(text, cursor, text.length());
        return out.toString();
    }

    private String buildReportJson(
            Status status, int total, int verified, int unverified, List<ClaimCheck> claims) {
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        sb.append("\"status\":").append(jsonString(status.dbValue()));
        sb.append(",\"tolerance\":").append(jsonString(tolerance.toPlainString()));
        sb.append(",\"totalClaims\":").append(total);
        sb.append(",\"verifiedClaims\":").append(verified);
        sb.append(",\"unverifiedClaims\":").append(unverified);
        sb.append(",\"claims\":[");
        for (int i = 0; i < claims.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            ClaimCheck c = claims.get(i);
            sb.append('{');
            sb.append("\"rawText\":").append(jsonString(c.rawText()));
            sb.append(",\"parsedValue\":").append(jsonString(c.parsedValue().toPlainString()));
            sb.append(",\"percentage\":").append(c.percentage());
            sb.append(",\"verified\":").append(c.verified());
            sb.append(",\"matchedSource\":")
                    .append(c.matchedSource() == null ? "null" : jsonString(c.matchedSource()));
            sb.append(",\"matchedValue\":")
                    .append(c.matchedValue() == null ? "null" : jsonString(c.matchedValue().stripTrailingZeros().toPlainString()));
            sb.append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    static String jsonString(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
