package org.hydrogen.domain.outreach;

/**
 * Pluggable outbound email sender discovered via Spring {@code ObjectProvider} or {@link java.util.ServiceLoader}.
 */
@FunctionalInterface
public interface EmailOutreachSender {

    OutreachSendResult sendEmail(OutreachSendRequest request);
}
