package org.hydrogen.domain.outreach;

import java.time.Instant;

/**
 * An entry in the district's TCPA / carrier and manual opt-out ledger.
 */
public record ContactOptOutEntry(
        long id,
        OutreachChannel channel,
        String destination,
        boolean optedOut,
        String source,
        String lastKeyword,
        Instant updatedAt) {}
