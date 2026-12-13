package org.hydrogen.state.oh;

import org.hydrogen.spi.CountDayAuditor;
import org.hydrogen.spi.GraduationAuditor;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.StudentFieldValidator;
import org.hydrogen.state.oh.attendance.OhioEmisAttendanceAudit;
import org.hydrogen.state.oh.grading.OhioGraduationAudit;

/**
 * Shared Ohio state compliance pack base. Each school year has its own subclass so historical audits continue running
 * against the statutory rules in effect for that school year (e.g., ORC 3313.603 Financial Literacy effective for
 * graduating classes of 2026+).
 */
public abstract class OhioStateCompliancePack implements StateCompliancePack {

    private final int schoolYearStart;
    private final CountDayAuditor countDayAuditor;
    private final GraduationAuditor graduationAuditor;
    private final StudentFieldValidator studentFieldValidator;

    protected OhioStateCompliancePack(int schoolYearStart, boolean financialLiteracyRequired) {
        this.schoolYearStart = schoolYearStart;
        this.countDayAuditor = new OhioEmisAttendanceAudit();
        this.graduationAuditor = new OhioGraduationAudit(financialLiteracyRequired);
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
