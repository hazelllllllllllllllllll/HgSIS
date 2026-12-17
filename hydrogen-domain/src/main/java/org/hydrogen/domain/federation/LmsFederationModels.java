package org.hydrogen.domain.federation;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Immutable data models for Hydrogen SIS &harr; Hydrogen LMS Federation ({@code V074})
 * powering Unified Suite Mode: shared Orbit Shell Manifest, shared Class Workspace Header,
 * idempotent LMS &rarr; SIS Gradebook Passback, and District Federation Settings.
 */
public final class LmsFederationModels {

    private LmsFederationModels() {}

    /** District permission key dual-seeded in {@code V074__lms_federation.sql}. */
    public static final String PERM_MANAGE = "integrations.lms_federation_manage";

    /** Allowed passback statuses enforced by {@code ck_lms_gp_status}. */
    public static final Set<String> VALID_PASSBACK_STATUSES = Set.of("scored", "missing", "excused", "incomplete");

    /** Authenticated staff actor performing a federation administration action. */
    public record ActorContext(long userId, String email) {
        public ActorContext(long userId) {
            this(userId, null);
        }
    }

    /** Resolved active SIS user reference for HMAC-authenticated federation calls. */
    public record ActiveUserRef(long userId, String email, String displayName) {}

    /** Short-lived HMAC-SHA256-signed redirect minted for seamless SIS &rarr; LMS Single Sign-On launch handoff. */
    public record SsoLaunchRedirect(
            String redirectUrl,
            String jti,
            Instant expiresAt,
            String lmsRole,
            String nextPath) {}

    /** Per-school LMS track configuration row ({@code dbo.schools.lms_enabled} &amp; {@code track_label}, {@code V078}). */
    public record SchoolLmsTrackView(
            long schoolId,
            String schoolName,
            String schoolCode,
            String trackLabel,
            boolean lmsEnabled) {}

    /**
     * Compact live LMS operations summary fetched over HMAC-signed {@code GET /api/federation/home-summary}
     * for Unified SIS + LMS Home ({@code /home}). Degrades gracefully via {@link #unavailable(String)} when
     * Hydrogen LMS is unreachable or federation is inactive.
     */
    public record LmsHomeSummary(
            boolean reachable,
            String schoolName,
            String actorRole,
            int pendingGradingCount,
            int openAlertsCount,
            int openHelpRequestsCount,
            int activeStudentsOnline,
            int onSiteTodayCount,
            int missingTwoWayCount,
            int activeCoursesCount,
            int activeEnrollmentsCount,
            int totalStudentsCount,
            int pinOnlyStudentsCount,
            int actionCenterRunsToday) {

        public static LmsHomeSummary unavailable(String schoolName) {
            return new LmsHomeSummary(
                    false,
                    schoolName == null ? "" : schoolName,
                    "",
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        }
    }

    /**
     * Write-only view of district LMS federation settings ({@code dbo.lms_federation_settings}).
     * NEVER exposes raw or encrypted shared secrets — only {@code hasSharedSecret}.
     */
    public record FederationSettingsView(
            boolean enabled,
            String lmsBaseUrl,
            boolean hasSharedSecret,
            boolean courseworkTabEnabled,
            boolean gradePassbackEnabled,
            Instant updatedAt) {

        public static final FederationSettingsView DISABLED_DEFAULT =
                new FederationSettingsView(false, null, false, true, true, null);
    }

    /** Command payload to update singleton district LMS federation settings. */
    public record SaveFederationSettingsRequest(
            boolean enabled,
            String lmsBaseUrl,
            String newSharedSecretOrNull,
            boolean clearSecret,
            boolean courseworkTabEnabled,
            boolean gradePassbackEnabled) {}

    /** One navigation link in the federated Orbit Shell Manifest. */
    public record ShellNavLinkPayload(String label, String href) {}

    /** One permission-filtered module entry in the federated Orbit Shell Manifest. */
    public record ShellNavModulePayload(
            String id,
            String label,
            String area,
            String href,
            String icon,
            List<ShellNavLinkPayload> features,
            List<ShellNavLinkPayload> reports,
            List<ShellNavLinkPayload> codes,
            List<ShellNavLinkPayload> settings,
            List<ShellNavLinkPayload> utilities,
            List<ShellNavLinkPayload> kiosks) {

        public ShellNavModulePayload {
            features = features == null ? List.of() : List.copyOf(features);
            reports = reports == null ? List.of() : List.copyOf(reports);
            codes = codes == null ? List.of() : List.copyOf(codes);
            settings = settings == null ? List.of() : List.copyOf(settings);
            utilities = utilities == null ? List.of() : List.copyOf(utilities);
            kiosks = kiosks == null ? List.of() : List.copyOf(kiosks);
        }
    }

    /** One functional navigation area in the federated Orbit Shell Manifest. */
    public record ShellNavAreaPayload(
            String id,
            String label,
            String icon,
            List<ShellNavModulePayload> modules) {

        public ShellNavAreaPayload {
            modules = modules == null ? List.of() : List.copyOf(modules);
        }
    }

    /** One top-level workspace item in the federated Orbit Shell Manifest. */
    public record ShellWorkspacePayload(String id, String label, String href, String icon) {}

    /** One accessible school selectable in the Deck 1 scope switcher. */
    public record SchoolSummaryPayload(long id, String name) {}

    /** One pinned navigation favorite shortcut in the federated Orbit Shell Manifest. */
    public record ShellFavoritePayload(String label, String href, String area) {}

    /** Inbound request payload for {@code POST /api/federation/favorites/toggle}. */
    public record FavoriteToggleRequest(String actorEmail, String label, String href, String area) {}

    /** Response payload returned by {@code POST /api/federation/favorites/toggle}. */
    public record FavoriteToggleResponse(boolean pinned, List<ShellFavoritePayload> favorites) {

        public FavoriteToggleResponse {
            favorites = favorites == null ? List.of() : List.copyOf(favorites);
        }
    }

    /** Federated Orbit Shell Manifest returned by {@code GET /api/federation/shell-manifest}. */
    public record ShellManifestPayload(
            String districtSlug,
            String districtName,
            String accentColor,
            String sisBaseUrl,
            long actorUserId,
            String actorEmail,
            String actorDisplayName,
            List<ShellNavAreaPayload> areas,
            List<ShellWorkspacePayload> workspaces,
            List<SchoolSummaryPayload> accessibleSchools,
            boolean canViewReports,
            boolean canViewOutreach,
            boolean canManageDistrictSettings,
            Instant generatedAt,
            List<ShellFavoritePayload> favorites) {

        public ShellManifestPayload {
            areas = areas == null ? List.of() : List.copyOf(areas);
            workspaces = workspaces == null ? List.of() : List.copyOf(workspaces);
            accessibleSchools = accessibleSchools == null ? List.of() : List.copyOf(accessibleSchools);
            favorites = favorites == null ? List.of() : List.copyOf(favorites);
        }

        public ShellManifestPayload(
                String districtSlug,
                String districtName,
                String accentColor,
                String sisBaseUrl,
                long actorUserId,
                String actorEmail,
                String actorDisplayName,
                List<ShellNavAreaPayload> areas,
                List<ShellWorkspacePayload> workspaces,
                List<SchoolSummaryPayload> accessibleSchools,
                boolean canViewReports,
                boolean canViewOutreach,
                boolean canManageDistrictSettings,
                Instant generatedAt) {
            this(
                    districtSlug,
                    districtName,
                    accentColor,
                    sisBaseUrl,
                    actorUserId,
                    actorEmail,
                    actorDisplayName,
                    areas,
                    workspaces,
                    accessibleSchools,
                    canViewReports,
                    canViewOutreach,
                    canManageDistrictSettings,
                    generatedAt,
                    List.of());
        }
    }

    /** One switchable class entry in the federated Class Workspace Header payload. */
    public record ClassSwitchOptionPayload(
            long sectionId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String periodLabel,
            String room,
            String schoolName,
            int enrolledCount,
            boolean standardsEnabled) {}

    /** Federated Class Workspace Header returned by {@code GET /api/federation/classes/{sectionId}/header}. */
    public record ClassHeaderPayload(
            long sectionId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            long schoolId,
            String schoolName,
            String room,
            String periodLabel,
            Integer minutesPerDay,
            int enrolledCount,
            boolean attendanceSubmittedToday,
            int presentToday,
            int tardyToday,
            int absentToday,
            int missingAssignmentCount,
            boolean standardsEnabled,
            int iepCount,
            String sisBaseUrl,
            String lmsCourseworkUrl,
            List<ClassSwitchOptionPayload> accessibleClasses) {

        public ClassHeaderPayload {
            accessibleClasses = accessibleClasses == null ? List.of() : List.copyOf(accessibleClasses);
        }
    }

    /** Inbound idempotent LMS &rarr; SIS gradebook passback payload. */
    public record GradePassbackRequest(
            String idempotencyKey,
            long sectionId,
            long studentId,
            String externalAssignmentKey,
            String assignmentTitle,
            String categoryName,
            BigDecimal pointsEarned,
            BigDecimal pointsPossible,
            String status,
            boolean isFinalGrade,
            String letterGrade,
            Instant gradedAt) {}

    /** Receipt returned by {@code POST /api/federation/gradebook/passback}. */
    public record GradePassbackReceipt(
            boolean accepted,
            boolean duplicate,
            long passbackId,
            String message) {}

    /** Audit row for the District LMS Federation settings UI recent passbacks table. */
    public record RecentPassbackRow(
            long id,
            String idempotencyKey,
            long sectionId,
            String sectionLabel,
            long studentId,
            String studentDisplayName,
            String externalAssignmentKey,
            String assignmentTitle,
            String categoryName,
            BigDecimal pointsEarned,
            BigDecimal pointsPossible,
            String status,
            boolean isFinalGrade,
            String letterGrade,
            Instant gradedAt,
            Instant receivedAt,
            Long appliedAssignmentId,
            Long appliedScoreId) {}
}
