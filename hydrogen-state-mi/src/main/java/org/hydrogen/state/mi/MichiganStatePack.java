package org.hydrogen.state.mi;

import java.util.Optional;
import org.hydrogen.spi.CountDayAuditor;
import org.hydrogen.spi.GraduationAuditor;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.StudentFieldValidator;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack;
import org.hydrogen.spi.counseling.CounselingCompliancePack;
import org.hydrogen.spi.health.ImmunizationCompliancePack;
import org.hydrogen.spi.reporting.StateReportingPack;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack;
import org.hydrogen.spi.standards.StandardsCatalogPack;
import org.hydrogen.spi.transportation.TransportationCompliancePack;
import org.hydrogen.state.mi.attendance.MichiganCountDayAudit;
import org.hydrogen.state.mi.cafeteria.MichiganChildNutritionPack;
import org.hydrogen.state.mi.counseling.MichiganCounselingPack;
import org.hydrogen.state.mi.grading.MichiganMmcAudit;
import org.hydrogen.state.mi.health.MichiganImmunizationPack;
import org.hydrogen.state.mi.msds.MichiganMsdsReportingPack;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.hydrogen.state.mi.standards.MichiganK5StandardsPack;
import org.hydrogen.state.mi.transportation.MichiganTransportationPack;

/**
 * Shared Michigan rule set. Each school year gets its own subclass so historical audits keep running against that
 * year's rules; today the oracle only encodes the 2026-27 PAM / MMC, so the years share one implementation until a
 * statutory change makes one of them diverge.
 */
public abstract class MichiganStatePack implements StateCompliancePack {

    private final int schoolYearStart;
    private final CountDayAuditor countDayAuditor = new MichiganCountDayAudit();
    private final GraduationAuditor graduationAuditor = new MichiganMmcAudit();
    private final StudentFieldValidator studentFieldValidator = new MichiganStudentFieldValidator();
    private final ImmunizationCompliancePack immunizationPack = new MichiganImmunizationPack();
    private final StateReportingPack reportingPack = new MichiganMsdsReportingPack();
    private final StandardsCatalogPack standardsPack = new MichiganK5StandardsPack();
    private final TransportationCompliancePack transportationPack = new MichiganTransportationPack();
    private final ChildNutritionCompliancePack childNutritionPack = new MichiganChildNutritionPack();
    private final CounselingCompliancePack counselingPack = new MichiganCounselingPack();

    protected MichiganStatePack(int schoolYearStart) {
        this.schoolYearStart = schoolYearStart;
    }

    @Override
    public final String stateCode() {
        return "MI";
    }

    @Override
    public final int schoolYearStart() {
        return schoolYearStart;
    }

    @Override
    public final String stateStudentIdLabel() {
        return "UIC";
    }

    @Override
    public CountDayAuditor countDayAuditor() {
        return countDayAuditor;
    }

    @Override
    public GraduationAuditor graduationAuditor() {
        return graduationAuditor;
    }

    @Override
    public StudentFieldValidator studentFieldValidator() {
        return studentFieldValidator;
    }

    @Override
    public Optional<ImmunizationCompliancePack> immunizationPack() {
        return Optional.of(immunizationPack);
    }

    @Override
    public Optional<StateReportingPack> reportingPack() {
        return Optional.of(reportingPack);
    }

    @Override
    public Optional<StandardsCatalogPack> standardsPack() {
        return Optional.of(standardsPack);
    }

    @Override
    public Optional<TransportationCompliancePack> transportationPack() {
        return Optional.of(transportationPack);
    }

    @Override
    public Optional<ChildNutritionCompliancePack> childNutritionPack() {
        return Optional.of(childNutritionPack);
    }

    @Override
    public Optional<CounselingCompliancePack> counselingPack() {
        return Optional.of(counselingPack);
    }

    @Override
    public Optional<SpecialProgramsCompliancePack> specialProgramsPack() {
        return Optional.of(MichiganSpecialProgramsPack.INSTANCE);
    }
}
