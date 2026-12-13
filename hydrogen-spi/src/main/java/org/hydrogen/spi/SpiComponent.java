package org.hydrogen.spi;

/** Base type of every plugin surface so the host can refuse a plugin built for a different contract version. */
public interface SpiComponent {

    /** The {@link SpiVersion#CURRENT} this component was compiled against. */
    default int spiVersion() {
        return SpiVersion.CURRENT;
    }
}
