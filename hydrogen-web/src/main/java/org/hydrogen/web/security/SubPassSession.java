package org.hydrogen.web.security;

import java.time.Instant;

/**
 * What the HTTP session keeps (as JSON) for a redeemed substitute Day Pass: enough to name the pass and show the
 * console header, never a secret. The pass itself is re-checked against the database on every request by
 * {@link SubPassValidationFilter}.
 */
public record SubPassSession(
        String districtSlug,
        long passId,
        long assignmentId,
        long schoolId,
        String substituteDisplayName,
        Instant redeemedAt,
        Instant expiresAt) {}
