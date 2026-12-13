package org.hydrogen.state.oh;

/**
 * Ohio 2025-26 compliance pack, registered as {@code ("OH", 2025)}.
 *
 * <p>The 0.50 Financial Literacy unit of ORC 3313.603(C)(9)(a) is required. It applies to students who first entered
 * ninth grade on or after July 1, 2022 (class of 2026 onward), and in 2025-26 that covers every high-school student
 * on a normal four-year path.
 *
 * <p><b>Known exception, not handled:</b> a student who entered ninth grade before July 1, 2022 (class of 2025 or
 * earlier) and is still enrolled in 2025-26 is not subject to (C)(9)(a). {@code GraduationAuditInput} carries no
 * ninth-grade entry cohort, so this pack still reports Financial Literacy as required for that student. Adding the
 * cohort to the SPI is a recorded follow-up.
 */
public class Ohio2025StateCompliancePack extends OhioStateCompliancePack {

    public Ohio2025StateCompliancePack() {
        super(2025);
    }
}
