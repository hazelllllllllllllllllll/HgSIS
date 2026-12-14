package org.hydrogen.domain.reports;

/**
 * Pluggable delivery port for count-only scheduled report summary emails. Implementations must never log
 * recipient email addresses or query row values.
 */
@FunctionalInterface
public interface ReportEmailSender {

    void send(CountOnlyReportEmail email);

    /**
     * Whether {@link #send} really delivers. A placeholder that only logs returns {@code false}, and then due
     * schedules are left due, not claimed and not advanced: a run is never silently discarded because no mail
     * transport was configured.
     */
    default boolean delivers() {
        return true;
    }
}
