package org.hydrogen.domain.outreach;

/**
 * Pluggable outbound SMS sender discovered via Spring {@code ObjectProvider} or {@link java.util.ServiceLoader}.
 */
@FunctionalInterface
public interface SmsOutreachSender {

    OutreachSendResult sendSms(OutreachSendRequest request);
}
