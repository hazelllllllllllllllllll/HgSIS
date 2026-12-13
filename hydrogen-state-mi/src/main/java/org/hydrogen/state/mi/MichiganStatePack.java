package org.hydrogen.state.mi;

import org.hydrogen.spi.CountDayAuditor;
import org.hydrogen.spi.GraduationAuditor;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.StudentFieldValidator;
import org.hydrogen.state.mi.attendance.MichiganCountDayAuditor;
import org.hydrogen.state.mi.grading.MichiganMmcAudit;

/**
 * Shared Michigan rule set. Each school year gets its own subclass so historical audits keep running against that
 * year's rules; today the oracle only encodes the 2026-27 PAM / MMC, so the years share one implementation until a
 * statutory change makes one of them diverge.
 */
public abstract class MichiganStatePack implements StateCompliancePack {

    private final int schoolYearStart;
    private final CountDayAuditor countDayAuditor = new MichiganCountDayAuditor();
    private final GraduationAuditor graduationAuditor = new MichiganMmcAudit();
    private final StudentFieldValidator studentFieldValidator = new MichiganStudentFieldValidator();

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
}
