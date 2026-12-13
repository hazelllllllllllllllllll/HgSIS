package org.hydrogen.domain.reports;

/**
 * Pluggable delivery port for count-only scheduled report summary emails. Implementations must never log
 * recipient email addresses or query row values.
 */
@FunctionalInterface
public interface ReportEmailSender {

    void send(CountOnlyReportEmail email);
}
