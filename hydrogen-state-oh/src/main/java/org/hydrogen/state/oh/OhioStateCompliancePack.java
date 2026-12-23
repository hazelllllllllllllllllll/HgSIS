package org.hydrogen.state.oh;

import java.util.Optional;
import org.hydrogen.spi.CountDayAuditor;
import org.hydrogen.spi.GraduationAuditor;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.StudentFieldValidator;
import org.hydrogen.spi.reporting.StateReportingPack;
import org.hydrogen.state.oh.attendance.OhioEmisAdmAuditor;
import org.hydrogen.state.oh.emis.OhioEmisReportingPack;
import org.hydrogen.state.oh.grading.OhioGraduationAudit;

/**
 * Shared base of the Ohio state compliance packs. Each school year has its own subclass, so a later change in the law
 * can be made in one year's pack while audits of earlier years keep the rules that applied then.
 *
 * <p>The Count Day slot returns {@link OhioEmisAdmAuditor} (pure {@code BigDecimal} Ohio EMIS ADM/FTE membership
 * auditor), and {@link #reportingPack()} returns {@link OhioEmisReportingPack} (7 ODEW fixed-width flat-file writers
 * plus combined bundle).
 */
public abstract class OhioStateCompliancePack implements StateCompliancePack {

    private final int schoolYearStart;
    private final CountDayAuditor countDayAuditor;
    private final GraduationAuditor graduationAuditor;
    private final StudentFieldValidator studentFieldValidator;
    private final StateReportingPack reportingPack;

    protected OhioStateCompliancePack(int schoolYearStart) {
        this.schoolYearStart = schoolYearStart;
        this.countDayAuditor = new OhioEmisAdmAuditor();
        this.graduationAuditor = new OhioGraduationAudit();
        this.studentFieldValidator = new OhioStudentFieldValidator();
        this.reportingPack = new OhioEmisReportingPack();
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

    @Override
    public final Optional<StateReportingPack> reportingPack() {
        return Optional.of(reportingPack);
    }
}
