package org.hydrogen.domain.rostering;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Domain models for outbound OneRoster 1.1/1.2 REST, writable gradebook, and Clever 5-file CSV rostering.
 */
public final class RosteringModels {

    private RosteringModels() {}

    /** Supported OneRoster REST and CSV specification versions. */
    public enum OneRosterVersion {
        V1P1("1.1", "v1p1", "oneroster_1_1_csv"),
        V1P2("1.2", "v1p2", "oneroster_1_2_csv");

        private final String versionNumber;
        private final String pathSegment;
        private final String exportFormat;

        OneRosterVersion(String versionNumber, String pathSegment, String exportFormat) {
            this.versionNumber = versionNumber;
            this.pathSegment = pathSegment;
            this.exportFormat = exportFormat;
        }

        public String versionNumber() {
            return versionNumber;
        }

        public String pathSegment() {
            return pathSegment;
        }

        public String exportFormat() {
            return exportFormat;
        }

        public static OneRosterVersion fromPathSegment(String segment) {
            if (segment == null) {
                throw new IllegalArgumentException("OneRoster version segment is required.");
            }
            return switch (segment.trim().toLowerCase(Locale.ROOT)) {
                case "v1p1", "1.1" -> V1P1;
                case "v1p2", "1.2" -> V1P2;
                default -> throw new IllegalArgumentException("Unsupported OneRoster version: " + segment);
            };
        }
    }

    /** Metadata view of an outbound OAuth2 client (never exposes plaintext secret). */
    public record RosteringClientView(
            long id,
            String clientId,
            String name,
            List<String> allowedScopes,
            String oneRosterVersion,
            List<Long> schoolScopeIds,
            boolean active,
            Long createdByUserId,
            Instant lastUsedAt,
            Instant rotatedAt,
            Instant createdAt,
            Instant updatedAt) {

        public RosteringClientView {
            allowedScopes = allowedScopes == null ? List.of() : List.copyOf(allowedScopes);
            schoolScopeIds = schoolScopeIds == null ? List.of() : List.copyOf(schoolScopeIds);
        }
    }

    /** Returned once on client creation or secret rotation; {@code plaintextSecret} is never stored. */
    public record CreatedClientResult(RosteringClientView client, String plaintextSecret) {
        public CreatedClientResult {
            Objects.requireNonNull(client, "client");
            Objects.requireNonNull(plaintextSecret, "plaintextSecret");
        }
    }

    /** OAuth2 {@code client_credentials} Bearer token response. */
    public record IssuedTokenResult(
            String accessToken,
            String tokenType,
            long expiresInSeconds,
            String scope,
            Instant expiresAt) {}

    /** Verified Bearer token principal attached to stateless OneRoster API requests. */
    public record VerifiedRosteringToken(
            long tokenId,
            long clientPkId,
            String clientId,
            String clientName,
            Set<String> scopes,
            String oneRosterVersion,
            Set<Long> schoolScopeIds,
            Long createdByUserId,
            Instant expiresAt) {

        public VerifiedRosteringToken {
            scopes = scopes == null ? Set.of() : Set.copyOf(scopes);
            schoolScopeIds = schoolScopeIds == null ? Set.of() : Set.copyOf(schoolScopeIds);
        }

        public boolean hasScope(String requiredScope) {
            if (requiredScope == null || requiredScope.isBlank()) {
                return false;
            }
            String canonical = OneRosterOAuthService.normalizeScope(requiredScope);
            if (scopes.contains(canonical)) {
                return true;
            }
            if (OneRosterOAuthService.SCOPE_ROSTER_READ.equals(canonical)) {
                return scopes.contains(OneRosterOAuthService.SCOPE_ROSTER_CORE_READ);
            }
            if (OneRosterOAuthService.SCOPE_DEMOGRAPHICS_READ.equals(canonical)) {
                return scopes.contains(OneRosterOAuthService.SCOPE_ROSTER_READ);
            }
            return false;
        }

        public boolean allowsVersion(OneRosterVersion version) {
            if (version == null) {
                return false;
            }
            if ("both".equalsIgnoreCase(oneRosterVersion)) {
                return true;
            }
            return version.versionNumber().equals(oneRosterVersion);
        }

        public boolean allowsSchool(Long schoolId) {
            if (schoolScopeIds.isEmpty()) {
                return true;
            }
            return schoolId != null && schoolScopeIds.contains(schoolId);
        }
    }

    /** Paginated OneRoster collection result for REST responses. */
    public record OneRosterCollectionPage(
            String rootKey,
            List<Map<String, Object>> items,
            int totalCount) {

        public OneRosterCollectionPage {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /** Generated CSV/ZIP export bundle plus persisted {@code dbo.rostering_export_runs} audit metadata. */
    public record ExportBundleResult(
            long runId,
            String exportFormat,
            String filename,
            byte[] zipBytes,
            String sha256Hex,
            int schoolCount,
            int rowCount,
            String summary,
            Instant createdAt) {}

    /** Audit row view from append-only {@code dbo.rostering_export_runs}. */
    public record ExportRunView(
            long id,
            String exportFormat,
            String triggerSource,
            Long actorUserId,
            String actorDisplayName,
            int schoolCount,
            int rowCount,
            String sha256Hex,
            long byteSize,
            String status,
            String summary,
            Instant createdAt) {}

    /** Input payload for {@code PUT /ims/oneroster/{version}/lineItems/{sourcedId}}. */
    public record OneRosterLineItemInput(
            String sourcedId,
            String title,
            String description,
            String classSourcedId,
            String categorySourcedId,
            LocalDate assignDate,
            LocalDate dueDate,
            BigDecimal resultValueMin,
            BigDecimal resultValueMax,
            String gradingPeriodSourcedId) {}

    /** Input payload for {@code PUT /ims/oneroster/{version}/results/{sourcedId}}. */
    public record OneRosterResultInput(
            String sourcedId,
            String lineItemSourcedId,
            String studentSourcedId,
            String scoreStatus,
            BigDecimal score,
            String comment,
            Instant scoreDate) {}

    /** Outcome of a writable OneRoster gradebook PUT operation. */
    public record OneRosterGradebookWriteResult(
            boolean created,
            String sourcedId,
            long entityId,
            Map<String, Object> payload) {}
}
