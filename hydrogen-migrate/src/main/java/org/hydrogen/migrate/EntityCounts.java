package org.hydrogen.migrate;

/**
 * Row counts for one entity. {@code source = accepted + rejected}; {@code warned} counts rows (accepted or
 * rejected) carrying at least one warning.
 */
public record EntityCounts(long source, long accepted, long rejected, long warned) {

    public EntityCounts {
        if (source != accepted + rejected) {
            throw new IllegalArgumentException("source must equal accepted + rejected");
        }
    }
}
