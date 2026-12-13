package org.hydrogen.migrate;

import java.util.List;
import java.util.Objects;

/**
 * Result of {@link CutoverMigrationPlanner#plan}. The accepted records can only be taken once the report is
 * clean, so a loader built on this class cannot write a partially valid bundle.
 */
public final class CutoverPlan {

    private final ReconciliationReport report;
    private final List<CanonicalRecord> records;
    private final String canonicalText;

    CutoverPlan(ReconciliationReport report, List<CanonicalRecord> records, String canonicalText) {
        this.report = Objects.requireNonNull(report);
        this.records = List.copyOf(records);
        this.canonicalText = canonicalText;
    }

    public ReconciliationReport report() {
        return report;
    }

    /** Throws unless preflight found no errors. */
    public void requireCutoverReady() {
        if (!report.cutoverAllowed()) {
            throw new CutoverRefusedException("PREFLIGHT_ERRORS", "cutover blocked by " + report.errors().size()
                    + " preflight error(s); see the reconciliation report");
        }
    }

    /** The accepted canonical records in digest order. Throws unless preflight found no errors. */
    public List<CanonicalRecord> acceptedRecords() {
        requireCutoverReady();
        return records;
    }

    /**
     * The exact UTF-8 text whose SHA-256 is {@link ReconciliationReport#contentDigest()}. It contains student
     * data; keep it inside the cutover workspace.
     */
    public String canonicalText() {
        return canonicalText;
    }
}
