package org.hydrogen.domain.auth;

/** An active row of {@code dbo.users}, as far as sign-in needs it. */
public record DirectoryUser(long id, String email, String displayName) {}
