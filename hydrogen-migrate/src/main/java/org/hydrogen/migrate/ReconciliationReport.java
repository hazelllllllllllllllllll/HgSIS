package org.hydrogen.migrate;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic outcome of a cutover preflight. The same records (in any row order, with LF or CRLF, with or
 * without a byte order mark, with {@code 1.0} or {@code 1.00}) always give the same counts, totals and
 * {@link #contentDigest()}. Findings refer to source line numbers, so they follow the file's row order; the same
 * file always gives the same findings and the same {@link #summary()}, which uses {@code \n} line breaks on every
 * platform.
 *
 * <p>Nothing here holds student data: findings refer to rows by line number, and the digest is a one-way hash.
 *
 * @param profileName        the mapping profile used
 * @param stateCode          the profile's state
 * @param schoolYear         the profile's school year
 * @param counts             per-entity source / accepted / rejected / warned row counts
 * @param totalOpenFte       sum of FTE over accepted open enrollments
 * @param totalEarnedCredits sum of earned credits over accepted transcript rows
 * @param contentDigest      lower-case hex SHA-256 of the canonical text of the accepted records; run it on the
 *                           legacy export and on the loaded data to prove parity before switching over
 * @param findings           errors and warnings, sorted by entity, line, severity and code: per file and code at
 *                           most {@link #MAX_FINDINGS_PER_CODE}, those with the lowest line numbers
 * @param suppressed         per file and code, how many further findings were raised but not kept, so a file of
 *                           millions of bad rows cannot exhaust the heap; they still count in
 *                           {@link #errorCount()} and still block the cutover
 */
public record ReconciliationReport(
        String profileName,
        String stateCode,
        String schoolYear,
        Map<CutoverEntity, EntityCounts> counts,
        BigDecimal totalOpenFte,
        BigDecimal totalEarnedCredits,
        String contentDigest,
        List<Finding> findings,
        List<Finding.Suppressed> suppressed) {

    /** Findings kept per file and code; the rest are only counted. */
    public static final long MAX_FINDINGS_PER_CODE = 1_000;

    public ReconciliationReport {
        Objects.requireNonNull(totalOpenFte, "totalOpenFte");
        Objects.requireNonNull(totalEarnedCredits, "totalEarnedCredits");
        Objects.requireNonNull(contentDigest, "contentDigest");
        counts = Collections.unmodifiableMap(new EnumMap<>(counts));
        findings = findings.stream().sorted().toList();
        suppressed = suppressed == null ? List.of() : suppressed.stream().sorted().toList();
    }

    /** True when preflight found no errors. Warnings never block. */
    public boolean cutoverAllowed() {
        return errorCount() == 0;
    }

    /** Every error raised, including those counted in {@link #suppressed()} but not listed. */
    public long errorCount() {
        return errors().size() + suppressedCount(Finding.Severity.ERROR);
    }

    /** Every warning raised, including those counted in {@link #suppressed()} but not listed. */
    public long warningCount() {
        return warnings().size() + suppressedCount(Finding.Severity.WARNING);
    }

    private long suppressedCount(Finding.Severity severity) {
        return suppressed.stream().filter(s -> s.severity() == severity).mapToLong(Finding.Suppressed::count).sum();
    }

    public List<Finding> errors() {
        return findings.stream().filter(f -> f.severity() == Finding.Severity.ERROR).toList();
    }

    public List<Finding> warnings() {
        return findings.stream().filter(f -> f.severity() == Finding.Severity.WARNING).toList();
    }

    public EntityCounts counts(CutoverEntity entity) {
        return counts.getOrDefault(entity, new EntityCounts(0, 0, 0, 0));
    }

    /** Plain-text summary for operators and change tickets. Contains counts, totals, codes and line numbers. */
    public String summary() {
        StringBuilder sb = new StringBuilder();
        sb.append("Cutover reconciliation: profile ").append(profileName)
                .append(", state ").append(stateCode)
                .append(", school year ").append(schoolYear).append('\n');
        sb.append("Status: ").append(cutoverAllowed() ? "READY" : "BLOCKED")
                .append(" (").append(errorCount()).append(" errors, ")
                .append(warningCount()).append(" warnings)\n");
        for (CutoverEntity e : CutoverEntity.values()) {
            EntityCounts c = counts(e);
            sb.append(String.format(java.util.Locale.ROOT, "  %-10s source=%d accepted=%d rejected=%d warned=%d\n",
                    e.label(), c.source(), c.accepted(), c.rejected(), c.warned()));
        }
        sb.append("Total open FTE: ").append(totalOpenFte.toPlainString()).append('\n');
        sb.append("Total earned credits: ").append(totalEarnedCredits.toPlainString()).append('\n');
        sb.append("Content digest (SHA-256): ").append(contentDigest).append('\n');
        for (Finding f : findings) {
            sb.append("  ").append(f).append('\n');
        }
        for (Finding.Suppressed s : suppressed) {
            sb.append("  ").append(s).append('\n');
        }
        return sb.toString();
    }
}
