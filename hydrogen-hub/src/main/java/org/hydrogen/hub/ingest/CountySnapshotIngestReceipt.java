package org.hydrogen.hub.ingest;

import java.time.Instant;
import java.time.LocalDate;

/** Aggregate-only JSON receipt returned after verified idempotent snapshot ingestion. */
public record CountySnapshotIngestReceipt(
        String status,
        long snapshotId,
        String districtSlug,
        String schoolYear,
        LocalDate snapshotDate,
        int subgroupMetricsUpserted,
        int alertsUpserted,
        Instant receivedAt) {}
