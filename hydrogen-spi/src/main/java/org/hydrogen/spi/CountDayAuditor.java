package org.hydrogen.spi;

import org.hydrogen.spi.attendance.CountDayInput;
import org.hydrogen.spi.attendance.CountDayReport;

/** Evaluates Count Day eligibility and countable FTE from plain, pre-loaded attendance data. */
@FunctionalInterface
public interface CountDayAuditor {

    CountDayReport audit(CountDayInput input);
}
