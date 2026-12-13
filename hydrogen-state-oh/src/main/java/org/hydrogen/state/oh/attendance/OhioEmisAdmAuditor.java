package org.hydrogen.state.oh.attendance;

import org.hydrogen.spi.CountDayAuditor;
import org.hydrogen.spi.attendance.CountDayInput;
import org.hydrogen.spi.attendance.CountDayReport;

/**
 * Placeholder for the Ohio membership-funding audit behind {@link org.hydrogen.spi.StateCompliancePack#countDayAuditor()}.
 *
 * <p>Ohio does not fund schools from a Michigan-style Count Day. Membership is reported to the state through EMIS as
 * ADM and FTE, and Ohio FTE is a reported enrollment fraction, not something derived from attendance. Michigan's Count
 * Day rules (its 10- and 30-day return windows and the prior-attendance rule) therefore do not apply, and an EMIS
 * audit needs the EMIS Manual's reporting rules, which this module does not implement yet.
 *
 * <p>Until then this auditor fails closed. {@link #audit(CountDayInput)} always throws
 * {@link UnsupportedOperationException}, so no caller can mistake a Michigan answer for an Ohio one.
 */
public final class OhioEmisAdmAuditor implements CountDayAuditor {

    static final String NOT_IMPLEMENTED = "Ohio EMIS ADM/FTE audit is not implemented";

    @Override
    public CountDayReport audit(CountDayInput input) {
        throw new UnsupportedOperationException(NOT_IMPLEMENTED);
    }
}
