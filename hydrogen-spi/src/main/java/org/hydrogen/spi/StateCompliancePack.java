package org.hydrogen.spi;

import java.util.Optional;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack;
import org.hydrogen.spi.counseling.CounselingCompliancePack;
import org.hydrogen.spi.health.ImmunizationCompliancePack;
import org.hydrogen.spi.reporting.StateReportingPack;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack;
import org.hydrogen.spi.standards.StandardsCatalogPack;
import org.hydrogen.spi.transportation.TransportationCompliancePack;

/**
 * A year-versioned set of statutory rules for one state (Count Day / ADM funding, graduation audit, student
 * field validation, state student-ID naming, and optional immunization compliance). Registered through
 * {@code META-INF/services} and keyed by {@link #key()}, so {@code ("MI", 2025)} and {@code ("MI", 2026)} are
 * separate, simultaneously loaded packs.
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

    /** Optional state-specific immunization registry &amp; screening compliance pack (e.g., Michigan MCIR / KOHA). */
    default Optional<ImmunizationCompliancePack> immunizationPack() {
        return Optional.empty();
    }

    /** Optional state-specific statutory reporting &amp; collection pack (e.g., Michigan CEPI MSDS / SRM / TSDL). */
    default Optional<StateReportingPack> reportingPack() {
        return Optional.empty();
    }

    /** Optional state-specific K-5 reporting standards catalog pack (e.g., Michigan MDE K-5 starter catalog). */
    default Optional<StandardsCatalogPack> standardsPack() {
        return Optional.empty();
    }

    /** Optional state-specific pupil transportation compliance pack (e.g., Michigan SE-4159 / SE-4094). */
    default Optional<TransportationCompliancePack> transportationPack() {
        return Optional.empty();
    }

    /** Optional state-specific child nutrition &amp; USDA eligibility compliance pack (e.g., Michigan School Meals / CEP). */
    default Optional<ChildNutritionCompliancePack> childNutritionPack() {
        return Optional.empty();
    }

    /** Optional state-specific counseling, EDP, Personal Curriculum &amp; early-literacy IRIP pack. */
    default Optional<CounselingCompliancePack> counselingPack() {
        return Optional.empty();
    }

    /** Optional state-specific Special Education (IDEA / MARSE), Section 504, and SBS/Medicaid compliance pack. */
    default Optional<SpecialProgramsCompliancePack> specialProgramsPack() {
        return Optional.empty();
    }

    /** The registry key of this pack. */
    default PackKey key() {
        return new PackKey(stateCode(), schoolYearStart());
    }
}
