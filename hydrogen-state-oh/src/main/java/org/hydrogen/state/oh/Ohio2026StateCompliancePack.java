package org.hydrogen.state.oh;

/**
 * Ohio 2026-27 compliance pack, registered as {@code ("OH", 2026)}.
 *
 * <p>Uses the 20.00-credit Ohio graduation framework with the mandatory 0.50 Financial Literacy credit
 * requirement (ORC 3313.603 / SB 1, effective for graduating classes of 2026+) and 4.50 elective credits.
 */
public class Ohio2026StateCompliancePack extends OhioStateCompliancePack {

    public Ohio2026StateCompliancePack() {
        super(2026, true);
    }
}
