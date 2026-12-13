package org.hydrogen.spi;

/**
 * Version of the Hydrogen plugin contract. It is bumped only on a breaking change to {@code hydrogen-spi};
 * additive changes (new default methods, new records) keep the same number so signed plugin JARs keep working.
 */
public final class SpiVersion {

    /** The contract version this {@code hydrogen-spi} JAR implements. */
    public static final int CURRENT = 1;

    private SpiVersion() {}
}
