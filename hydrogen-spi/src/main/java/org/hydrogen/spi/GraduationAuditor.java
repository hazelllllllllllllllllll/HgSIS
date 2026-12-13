package org.hydrogen.spi;

import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;

/** Audits one student's transcript against the state graduation requirements. */
@FunctionalInterface
public interface GraduationAuditor {

    GraduationAudit audit(GraduationAuditInput input);
}
