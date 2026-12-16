package org.hydrogen.web.ops;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.ops.BackupDrAccessDeniedException;
import org.hydrogen.domain.ops.BackupDrModels;
import org.hydrogen.domain.ops.BackupDrModels.BackupDrDashboard;
import org.hydrogen.domain.ops.BackupDrModels.BackupRunRow;
import org.hydrogen.domain.ops.BackupDrModels.SaveBackupPolicyCommand;
import org.hydrogen.domain.ops.BackupDrService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Self-hosted SQL Server Backup &amp; Disaster Recovery Operations web controller
 * ({@code /district/operations/backups}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/district/operations/backups")
@NonStudentEndpoint(reason = "District database backup and disaster recovery administration")
public class BackupDrController {

    private static final String EXTRA_CSS = "/css/print_studio.css";
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);

    private final BackupDrService backupDrService;
    private final TenantPoolManager pools;

    public BackupDrController(BackupDrService backupDrService, TenantPoolManager pools) {
        this.backupDrService = Objects.requireNonNull(backupDrService, "backupDrService");
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    @ExceptionHandler(BackupDrAccessDeniedException.class)
    public ResponseEntity<Void> handleAccessDenied(
            BackupDrAccessDeniedException ex, HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }

    @GetMapping
    public String dashboard(
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorCode,
            @RequestParam(name = "runKind", required = false) String runKind,
            @RequestParam(name = "runStatus", required = false) String runStatus,
            @RequestParam(name = "durationMs", required = false) String durationMsRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        BackupDrDashboard dashboard = backupDrService.loadDashboard(ctx.ds(), ctx.actor());

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("schoolName", "Backups & DR Ops");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/district/operations/backups");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("notice", noticeMessage(noticeCode, runKind, runStatus, durationMsRaw));
        model.addAttribute("error", errorMessage(errorCode));
        return "ops/backups";
    }

    @PostMapping("/policy")
    public View savePolicy(
            @RequestParam(name = "enabled", required = false) String enabledRaw,
            @RequestParam(name = "backupDirectory", defaultValue = "") String backupDirectory,
            @RequestParam(name = "scheduleCron", defaultValue = "") String scheduleCron,
            @RequestParam(name = "retentionDays", required = false) String retentionDaysRaw,
            @RequestParam(name = "rehearsalCadenceDays", required = false) String rehearsalCadenceDaysRaw,
            @RequestParam(name = "verifyChecksum", required = false) String verifyChecksumRaw,
            @RequestParam(name = "compressBackup", required = false) String compressBackupRaw,
            @RequestParam(name = "encryptionCertificate", defaultValue = "") String encryptionCertificate,
            @RequestParam(name = "requireEncryption", required = false) String requireEncryptionRaw,
            @RequestParam(name = "offsiteTargetUri", defaultValue = "") String offsiteTargetUri,
            @RequestParam(name = "offsiteImmutableLock", required = false) String offsiteImmutableLockRaw,
            @RequestParam(name = "rpoTargetMinutes", required = false) String rpoTargetMinutesRaw,
            @RequestParam(name = "rtoTargetMinutes", required = false) String rtoTargetMinutesRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        Integer retentionDays = parseIntOrNull(retentionDaysRaw);
        Integer rehearsalCadenceDays = parseIntOrNull(rehearsalCadenceDaysRaw);
        Integer rpoTargetMinutes = (rpoTargetMinutesRaw == null || rpoTargetMinutesRaw.isBlank())
                ? BackupDrModels.DEFAULT_RPO_TARGET_MINUTES
                : parseIntOrNull(rpoTargetMinutesRaw);
        Integer rtoTargetMinutes = (rtoTargetMinutesRaw == null || rtoTargetMinutesRaw.isBlank())
                ? BackupDrModels.DEFAULT_RTO_TARGET_MINUTES
                : parseIntOrNull(rtoTargetMinutesRaw);
        if (retentionDays == null
                || rehearsalCadenceDays == null
                || rpoTargetMinutes == null
                || rtoTargetMinutes == null) {
            return seeOther("/district/operations/backups?error=policy_invalid");
        }
        SaveBackupPolicyCommand cmd = new SaveBackupPolicyCommand(
                ticked(enabledRaw),
                backupDirectory,
                scheduleCron,
                retentionDays,
                ticked(verifyChecksumRaw),
                ticked(compressBackupRaw),
                rehearsalCadenceDays,
                encryptionCertificate,
                ticked(requireEncryptionRaw),
                offsiteTargetUri,
                ticked(offsiteImmutableLockRaw),
                rpoTargetMinutes,
                rtoTargetMinutes);
        try {
            backupDrService.savePolicy(ctx.ds(), ctx.actor(), cmd);
            return seeOther("/district/operations/backups?notice=policy_saved");
        } catch (IllegalArgumentException ex) {
            return seeOther("/district/operations/backups?error=policy_invalid");
        }
    }

    @PostMapping("/run")
    public View triggerRun(
            @RequestParam(name = "runKind", defaultValue = BackupDrModels.RUN_KIND_DR_REHEARSAL) String runKind,
            @RequestParam(name = "dryRun", required = false) String dryRunRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        boolean dryRun = ticked(dryRunRaw);
        try {
            BackupRunRow row = backupDrService.triggerBackupRun(ctx.ds(), ctx.actor(), runKind, dryRun);
            String kindParam = urlEncode(row.runKind() == null ? "" : row.runKind());
            String statusParam = urlEncode(row.status() == null ? "" : row.status());
            String durationParam = row.durationMs() == null ? "0" : Long.toString(row.durationMs());
            return seeOther("/district/operations/backups?notice=run_completed&runKind="
                    + kindParam + "&runStatus=" + statusParam + "&durationMs=" + durationParam);
        } catch (IllegalArgumentException ex) {
            return seeOther("/district/operations/backups?error=run_failed");
        }
    }

    @GetMapping("/script.ps1")
    public ResponseEntity<byte[]> downloadScript(
            HttpServletRequest request, HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        String script = backupDrService.generateBackupScript(ctx.ds(), ctx.actor());
        byte[] bytes = script.getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename("hydrogen-sql-backup.ps1", StandardCharsets.UTF_8)
                                .build()
                                .toString())
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .contentLength(bytes.length)
                .body(bytes);
    }

    // ---- Template formatting helpers --------------------------------------------------------------------

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "Not yet recorded";
        }
        return TS_FMT.format(instant.atZone(DISTRICT_ZONE));
    }

    public static String formatSizeMb(BigDecimal mb) {
        if (mb == null) {
            return "0.00 MB";
        }
        return mb.setScale(2, RoundingMode.HALF_UP).toPlainString() + " MB";
    }

    public static String formatBytes(Long bytes) {
        if (bytes == null || bytes < 0) {
            return "—";
        }
        if (bytes < 1024L) {
            return bytes + " B";
        }
        BigDecimal kb = BigDecimal.valueOf(bytes).divide(BigDecimal.valueOf(1024L), 1, RoundingMode.HALF_UP);
        if (bytes < 1024L * 1024L) {
            return kb.toPlainString() + " KB";
        }
        BigDecimal mb = BigDecimal.valueOf(bytes).divide(BigDecimal.valueOf(1024L * 1024L), 2, RoundingMode.HALF_UP);
        return mb.toPlainString() + " MB";
    }

    public static String formatDuration(Long durationMs) {
        if (durationMs == null || durationMs < 0) {
            return "—";
        }
        if (durationMs < 1000L) {
            return durationMs + " ms";
        }
        BigDecimal secs = BigDecimal.valueOf(durationMs).divide(BigDecimal.valueOf(1000L), 2, RoundingMode.HALF_UP);
        return secs.toPlainString() + " s";
    }

    public static String shortHash(String sha256) {
        if (sha256 == null || sha256.isBlank()) {
            return "—";
        }
        String trimmed = sha256.trim();
        return trimmed.length() > 12 ? trimmed.substring(0, 12) : trimmed;
    }

    public static String healthTileClass(String healthStatus) {
        if (healthStatus == null) {
            return "ops-fig--neutral";
        }
        return switch (healthStatus.trim().toLowerCase(Locale.ROOT)) {
            case BackupDrModels.HEALTH_HEALTHY -> "ops-fig--ok";
            case BackupDrModels.HEALTH_ATTENTION -> "ops-fig--warn";
            case BackupDrModels.HEALTH_OVERDUE, BackupDrModels.HEALTH_CRITICAL -> "ops-fig--danger";
            default -> "ops-fig--neutral";
        };
    }

    public static String runKindLabel(String runKind) {
        if (runKind == null || runKind.isBlank()) {
            return "Operation";
        }
        return switch (runKind.trim().toLowerCase(Locale.ROOT)) {
            case BackupDrModels.RUN_KIND_FULL_BACKUP -> "Full Backup";
            case BackupDrModels.RUN_KIND_DIFF_BACKUP -> "Differential Backup";
            case BackupDrModels.RUN_KIND_LOG_BACKUP -> "Log Backup (PITR)";
            case BackupDrModels.RUN_KIND_VERIFY_ONLY -> "DB Integrity Verify";
            case BackupDrModels.RUN_KIND_DR_REHEARSAL -> "DR Rehearsal";
            default -> runKind.replace('_', ' ');
        };
    }

    public static String runStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case BackupDrModels.STATUS_SUCCEEDED -> "Succeeded";
            case BackupDrModels.REHEARSAL_STATUS_PASSED -> "Passed";
            case BackupDrModels.STATUS_SIMULATED -> "Simulated / Verified";
            case BackupDrModels.STATUS_RUNNING -> "Running";
            case BackupDrModels.STATUS_FAILED -> "Failed";
            default -> status.replace('_', ' ');
        };
    }

    public static String runStatusChipClass(String status) {
        if (status == null || status.isBlank()) {
            return "";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case BackupDrModels.STATUS_SUCCEEDED, BackupDrModels.REHEARSAL_STATUS_PASSED -> "b3c-chip--ok";
            case BackupDrModels.STATUS_SIMULATED, BackupDrModels.STATUS_RUNNING -> "b3c-chip--info";
            case BackupDrModels.STATUS_FAILED -> "b3c-chip--alert";
            default -> "";
        };
    }

    public static String runStatusIcon(String status) {
        if (status == null || status.isBlank()) {
            return "info";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case BackupDrModels.STATUS_SUCCEEDED, BackupDrModels.REHEARSAL_STATUS_PASSED -> "check_circle";
            case BackupDrModels.STATUS_SIMULATED -> "verified";
            case BackupDrModels.STATUS_RUNNING -> "schedule";
            case BackupDrModels.STATUS_FAILED -> "error";
            default -> "info";
        };
    }

    // ---- Internal helpers -------------------------------------------------------------------------------

    private Context resolveContext(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to manage district backups.");
        }
        DataSource ds = pools.primaryFor(tenant);
        return new Context(tenant, ds, id.longValue());
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static boolean ticked(String raw) {
        if (raw == null) {
            return false;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return "true".equals(normalized) || "on".equals(normalized) || "1".equals(normalized) || "yes".equals(normalized);
    }

    private static Integer parseIntOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Long parseNonNegativeLongOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long val = Long.parseLong(raw.trim());
            return val >= 0 ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String urlEncode(String raw) {
        return URLEncoder.encode(raw == null ? "" : raw, StandardCharsets.UTF_8);
    }

    private static String noticeMessage(String code, String runKind, String runStatus, String durationMsRaw) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "policy_saved" -> "Backup policy and DR rehearsal schedule saved.";
            case "run_completed" -> {
                String kindLabel = runKindLabel(runKind);
                String statusLabel = runStatusLabel(runStatus);
                Long durationMs = parseNonNegativeLongOrNull(durationMsRaw);
                String durationText = durationMs != null ? " in " + formatDuration(durationMs) : "";
                yield kindLabel + " finished (" + statusLabel + ")" + durationText + ".";
            }
            default -> null;
        };
    }

    private static String errorMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "policy_invalid" ->
                    "Unable to save backup policy. Verify directory path, cron schedule, retention (7-365 days), "
                            + "rehearsal cadence (1-180 days), encryption certificate identifier, offsite URI, "
                            + "RPO (15-10080 min), and RTO (15-4320 min).";
            case "run_failed" -> "Unable to trigger the requested backup or DR operation.";
            default -> null;
        };
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long actor) {}
}
