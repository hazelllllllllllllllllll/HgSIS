package org.hydrogen.state.oh;

import org.hydrogen.spi.CountDayAuditor;
import org.hydrogen.spi.GraduationAuditor;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.StudentFieldValidator;
import org.hydrogen.state.oh.attendance.OhioEmisAdmAuditor;
import org.hydrogen.state.oh.grading.OhioGraduationAudit;

/**
 * Shared base of the Ohio state compliance packs. Each school year has its own subclass, so a later change in the law
 * can be made in one year's pack while audits of earlier years keep the rules that applied then.
 *
 * <p>The Count Day slot returns {@link OhioEmisAdmAuditor}, which refuses to run. Ohio reports membership through EMIS
 * ADM/FTE, and that audit is not implemented yet.
 */
public abstract class OhioStateCompliancePack implements StateCompliancePack {

    private final int schoolYearStart;
    private final CountDayAuditor countDayAuditor;
    private final GraduationAuditor graduationAuditor;
    private final StudentFieldValidator studentFieldValidator;

    protected OhioStateCompliancePack(int schoolYearStart) {
        this.schoolYearStart = schoolYearStart;
        this.countDayAuditor = new OhioEmisAdmAuditor();
        this.graduationAuditor = new OhioGraduationAudit();
        this.studentFieldValidator = new OhioStudentFieldValidator();
    }

    @Override
    public final String stateCode() {
        return "OH";
    }

    @Override
    public final int schoolYearStart() {
        return schoolYearStart;
    }

    @Override
    public final String stateStudentIdLabel() {
        return "SSID";
    }

    @Override
    public final CountDayAuditor countDayAuditor() {
        return countDayAuditor;
    }

    @Override
    public final GraduationAuditor graduationAuditor() {
        return graduationAuditor;
    }

    @Override
    public final StudentFieldValidator studentFieldValidator() {
        return studentFieldValidator;
    }
}
