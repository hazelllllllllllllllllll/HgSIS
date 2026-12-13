package org.hydrogen.core.role;

/**
 * Deployment roles a Hydrogen process can play. A single artifact runs any subset of them,
 * selected with the {@code hydrogen.roles} property.
 */
public enum HydrogenRole {
    WEB,
    WORKER,
    VOICE,
    REPORTING,
    HUB
}
