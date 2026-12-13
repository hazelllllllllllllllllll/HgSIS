package org.hydrogen.spi;

/**
 * A year-versioned set of statutory rules for one state (Count Day / ADM funding, graduation audit, student
 * field validation, state student-ID naming). Registered through {@code META-INF/services} and keyed by
 * {@link #key()}, so {@code ("MI", 2025)} and {@code ("MI", 2026)} are separate, simultaneously loaded packs.
 *
 * <p>Implementations are pure computation: they receive plain DTOs and return plain DTOs. They get no
 * {@code DataSource}, no Spring beans and no HTTP hooks, which is what keeps a plugin from bypassing
 * {@code StudentScope}, {@code sis_query} or {@code @AuditsStudentAccess}.
 */
public interface StateCompliancePack extends SpiComponent {

    /** Upper-case postal code, e.g. {@code MI}. */
    String stateCode();

    /** Calendar year the school year starts in, e.g. {@code 2026} for 2026-27. */
    int schoolYearStart();

    /** What this state calls its statewide student identifier, e.g. {@code UIC} in Michigan. */
    String stateStudentIdLabel();

    /** Count Day / membership-funding audit (Michigan: Pupil Accounting Manual sections 1-5). */
    CountDayAuditor countDayAuditor();

    /** Graduation requirement audit (Michigan: 8-area Michigan Merit Curriculum). */
    GraduationAuditor graduationAuditor();

    /** Residency and state-specific student field validation. */
    StudentFieldValidator studentFieldValidator();

    /** The registry key of this pack. */
    default PackKey key() {
        return new PackKey(stateCode(), schoolYearStart());
    }
}
