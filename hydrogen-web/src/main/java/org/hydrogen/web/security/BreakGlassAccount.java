package org.hydrogen.web.security;

/**
 * One configured break-glass password: {@code hydrogen.auth.break-glass.accounts[n].district}, {@code .email} and
 * {@code .password-hash} (Spring Security's {@code {argon2}...} or {@code {bcrypt}...} format).
 */
public record BreakGlassAccount(String district, String email, String passwordHash) {}
