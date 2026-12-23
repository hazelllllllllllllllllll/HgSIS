package org.hydrogen.worker.reports;

import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.outreach.OutreachDomainConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * Worker-role SMTP wiring for {@link ScheduledReportEmailWorker}.
 *
 * <p>Imports {@link CommsProviderDomainConfig} (along with its outreach domain prerequisites) so a
 * dedicated {@code hydrogen.roles=worker} node always registers {@code SmtpCommsSender} as the live
 * {@link org.hydrogen.domain.reports.ReportEmailSender} bean, while allowing tests that inject a
 * custom {@code ReportEmailSender} bean to override it cleanly via
 * {@link ScheduledReportEmailWorker#selectSender}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
@Import({
    StudentScopeService.class,
    OutreachDomainConfig.class,
    CommsProviderDomainConfig.class
})
public class ScheduledReportSmtpConfiguration {}
