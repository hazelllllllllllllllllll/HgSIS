package org.hydrogen.domain.auth;

/**
 * Sends a sign-in code to an email address. The web layer supplies the implementation (SMTP, a mail API, or a
 * development stand-in). It is only ever called for an active user's own address.
 */
@FunctionalInterface
public interface OtpDelivery {

    void send(String districtSlug, String email, String code);
}
