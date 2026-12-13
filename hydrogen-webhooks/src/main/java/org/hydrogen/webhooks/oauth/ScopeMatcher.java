package org.hydrogen.webhooks.oauth;

import java.util.Collections;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Exact-match scope validation. Scopes are case-sensitive opaque tokens (RFC 6749 section 3.3); there is no
 * hierarchy, prefix matching or wildcard, so a client can never be granted more than it is registered for and a
 * {@code *} request is rejected outright (even if a client were registered with a literal {@code *}).
 */
public final class ScopeMatcher {

    public enum Reason {
        EMPTY_SCOPE,
        MALFORMED_SCOPE,
        WILDCARD_SCOPE,
        UNKNOWN_SCOPE
    }

    /** {@code granted == true} carries the (sorted, immutable) scope set; otherwise {@code reason} says why not. */
    public record ScopeDecision(boolean granted, Set<String> scopes, Reason reason) {
        public ScopeDecision {
            scopes = Collections.unmodifiableSet(new TreeSet<>(scopes));
        }

        static ScopeDecision granted(Set<String> scopes) {
            return new ScopeDecision(true, scopes, null);
        }

        static ScopeDecision rejected(Reason reason) {
            return new ScopeDecision(false, Set.of(), reason);
        }
    }

    static final int MAX_SCOPES = 32;
    static final int MAX_SCOPE_LENGTH = 128;

    private ScopeMatcher() {}

    /** Authorization request: every requested scope must be one of the client's registered scopes. */
    public static ScopeDecision authorize(Set<String> clientAllowedScopes, String requestedScopeParameter) {
        Objects.requireNonNull(clientAllowedScopes, "clientAllowedScopes");
        ParseResult parsed = parseInternal(requestedScopeParameter);
        if (parsed.reason != null) {
            return ScopeDecision.rejected(parsed.reason);
        }
        for (String scope : parsed.scopes) {
            if (!clientAllowedScopes.contains(scope)) {
                return ScopeDecision.rejected(Reason.UNKNOWN_SCOPE);
            }
        }
        return ScopeDecision.granted(parsed.scopes);
    }

    /**
     * Refresh request: the requested scopes must be a subset of what was <em>originally granted</em> (RFC 6749
     * section 6), not merely of what the client is registered for.
     */
    public static ScopeDecision narrow(Set<String> originallyGranted, String requestedScopeParameter) {
        return authorize(originallyGranted, requestedScopeParameter);
    }

    /** Parses a space-delimited scope parameter; empty on any malformed, wildcard or empty input. */
    public static Optional<Set<String>> parse(String scopeParameter) {
        ParseResult parsed = parseInternal(scopeParameter);
        return parsed.reason == null ? Optional.of(parsed.scopes) : Optional.empty();
    }

    private record ParseResult(Set<String> scopes, Reason reason) {}

    private static ParseResult parseInternal(String parameter) {
        if (parameter == null || parameter.isBlank()) {
            return new ParseResult(Set.of(), Reason.EMPTY_SCOPE);
        }
        // Only a single ASCII space may delimit (RFC 6749 section 3.3); tabs, newlines and NBSP stay inside a
        // token and fail the character check below.
        String[] tokens = parameter.split(" ", -1);
        Set<String> scopes = new TreeSet<>();
        for (String token : tokens) {
            if (token.isEmpty()) {
                continue; // tolerate repeated spaces; an all-space string was caught above
            }
            if (token.length() > MAX_SCOPE_LENGTH) {
                return new ParseResult(Set.of(), Reason.MALFORMED_SCOPE);
            }
            if (token.indexOf('*') >= 0) {
                return new ParseResult(Set.of(), Reason.WILDCARD_SCOPE);
            }
            for (int i = 0; i < token.length(); i++) {
                char c = token.charAt(i);
                boolean allowed = c == 0x21 || (c >= 0x23 && c <= 0x5B) || (c >= 0x5D && c <= 0x7E);
                if (!allowed) {
                    return new ParseResult(Set.of(), Reason.MALFORMED_SCOPE);
                }
            }
            scopes.add(token);
        }
        if (scopes.isEmpty()) {
            return new ParseResult(Set.of(), Reason.EMPTY_SCOPE);
        }
        if (scopes.size() > MAX_SCOPES) {
            return new ParseResult(Set.of(), Reason.MALFORMED_SCOPE);
        }
        return new ParseResult(scopes, null);
    }
}
