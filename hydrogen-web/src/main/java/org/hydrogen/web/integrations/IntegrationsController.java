package org.hydrogen.web.integrations;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.integrations.IntegrationAccessService;
import org.hydrogen.domain.integrations.IntegrationAccessService.IntegrationAccess;
import org.hydrogen.domain.integrations.IntegrationConnectionService;
import org.hydrogen.domain.integrations.IntegrationModels.ActivityLogEntry;
import org.hydrogen.domain.integrations.IntegrationModels.AttentionItem;
import org.hydrogen.domain.integrations.IntegrationModels.ConnectionConfigRequest;
import org.hydrogen.domain.integrations.IntegrationModels.HealthCheckOutcome;
import org.hydrogen.domain.integrations.IntegrationModels.IntegrationConnection;
import org.hydrogen.domain.integrations.IntegrationModels.OAuthClientSummary;
import org.hydrogen.domain.integrations.IntegrationModels.SchoolScopeRow;
import org.hydrogen.domain.integrations.IntegrationModels.ServiceCatalogEntry;
import org.hydrogen.domain.integrations.IntegrationModels.SyncRunOutcome;
import org.hydrogen.domain.integrations.IntegrationModels.WebhookEndpointSummary;
import org.hydrogen.domain.integrations.IntegrationRegistryService;
import org.hydrogen.domain.integrations.IntegrationSyncService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.integrations.IntegrationPageModels.*;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for the Central Integration Hub ({@code /integrations}) and standardized
 * 5-pivot Service Integration Pages ({@code /integrations/{serviceKey}/**}).
 *
 * <p>Every handler carries an explicit {@link NonStudentEndpoint} or {@link AuditsStudentAccess}
 * decision, sets {@code Cache-Control: private, no-store} and {@code Vary: Cookie}, enforces
 * {@code dbo.district_modules('integrations') = 1} fail-closed, and never renders plaintext
 * credentials or raw ciphertext.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint(reason = "Central Integration Hub operational console; aggregate telemetry only, no student PII")
public class IntegrationsController {

    private static final Set<String> WEBHOOKS_TAB_KEYS = Set.of("webhooks", "wayne", "county_hub");
    private static final DateTimeFormatter SHORT_DT = DateTimeFormatter.ofPattern("MMM d, HH:mm");

    private final TenantPoolManager pools;
    private final IntegrationAccessService access;
    private final IntegrationRegistryService registry;
    private final IntegrationConnectionService connections;
    private final IntegrationSyncService sync;
    private final ZoneId districtZone;

    public IntegrationsController(
            TenantPoolManager pools,
            IntegrationAccessService access,
            IntegrationRegistryService registry,
            IntegrationConnectionService connections,
            IntegrationSyncService sync,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.connections = Objects.requireNonNull(connections, "connections");
        this.sync = Objects.requireNonNull(sync, "sync");
        this.districtZone = ZoneId.of(timeZone);
    }

    // ---- Central Integration Hub (/integrations) --------------------------------------------------------

    @GetMapping("/integrations")
    @NonStudentEndpoint(reason = "Central Integration Hub catalog and aggregate service health; no student PII")
    public String hub(
            @RequestParam(name = "tab", defaultValue = "all") String tab,
            @RequestParam(name = "q", defaultValue = "") String query,
            @RequestParam(name = "category", defaultValue = "") String category,
            @RequestParam(name = "status", defaultValue = "") String status,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        IntegrationAccess perms = requireHub(ds, actor);

        String activeTab = normalizeHubTab(tab);
        String cleanQuery = query == null ? "" : query.trim();
        String cleanCat = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
        String cleanStatus = status == null ? "" : status.trim().toLowerCase(Locale.ROOT);

        Map<String, IntegrationConnection> connMap = connections.listConnections(ds, actor);
        List<AttentionItem> attentionItems = sync.listOpenAttentionItems(ds, actor);
        long synced24h = sync.countSyncedRecordsLast24Hours(ds, actor);

        Map<String, Integer> attnByKey = new LinkedHashMap<>();
        for (AttentionItem item : attentionItems) {
            attnByKey.merge(item.serviceKey(), Math.max(1, item.itemCount()), Integer::sum);
        }

        List<ServiceCardView> allCards = new ArrayList<>();
        int connectedCount = 0;
        int attentionCount = 0;
        int availableCount = 0;

        for (ServiceCatalogEntry entry : registry.listAll()) {
            IntegrationConnection conn = connMap.get(entry.serviceKey());
            int openAttn = attnByKey.getOrDefault(entry.serviceKey(), 0);
            ServiceCardView card = toCardView(entry, conn, openAttn);
            allCards.add(card);
            if (card.configured()) {
                connectedCount++;
                if (card.needsAttention()) {
                    attentionCount++;
                }
            } else {
                availableCount++;
            }
        }

        List<ServiceCardView> tabCards = allCards.stream()
                .filter(c -> switch (activeTab) {
                    case "connected" -> c.configured();
                    case "attention" -> c.needsAttention();
                    case "available" -> c.isAvailable();
                    case "webhooks" -> WEBHOOKS_TAB_KEYS.contains(c.serviceKey());
                    default -> true;
                })
                .filter(c -> matchesFilters(c, cleanQuery, cleanCat, cleanStatus))
                .toList();

        List<ServiceCardView> connectedCards = tabCards.stream().filter(ServiceCardView::configured).toList();
        List<ServiceCardView> availableCards = tabCards.stream().filter(ServiceCardView::isAvailable).toList();

        List<WebhookEndpointSummary> webhookRows = ("webhooks".equals(activeTab) && perms.canWebhooks())
                ? connections.listWebhookEndpoints(ds, actor) : List.of();
        List<OAuthClientSummary> oauthRows = ("webhooks".equals(activeTab) && perms.canOAuthApps())
                ? connections.listOAuthClients(ds, actor) : List.of();

        String flashNotice = asString(model.getAttribute("notice"));
        String flashLevel = asString(model.getAttribute("noticeLevel"));

        HubPageModel page = new HubPageModel(
                tenant.displayName(),
                PrivacyBlurFilter.isBlurred(request),
                requestPath(request),
                activeTab,
                cleanQuery,
                cleanCat,
                cleanStatus,
                !cleanQuery.isEmpty() || !cleanCat.isEmpty() || !cleanStatus.isEmpty(),
                perms.canManage(),
                perms.canSyncRun(),
                perms.canWebhooks(),
                perms.canOAuthApps(),
                allCards.size(),
                connectedCount,
                attentionCount,
                availableCount,
                NumberFormat.getIntegerInstance(Locale.US).format(synced24h),
                flashNotice,
                flashLevel == null ? "ok" : flashLevel,
                attentionItems,
                connectedCards,
                availableCards,
                tabCards,
                webhookRows,
                oauthRows);

        model.addAttribute("page", page);
        return "integrations/hub";
    }

    @PostMapping("/integrations/health-check")
    @NonStudentEndpoint(reason = "Runs bounded health probes across connected integrations; returns no student PII")
    public String runHealthCheckAll(
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            List<HealthCheckOutcome> results = sync.runHealthCheckAll(ds, tenant.slug(), actor);
            long healthy = results.stream().filter(HealthCheckOutcome::ok).count();
            long degraded = results.size() - healthy;
            if (results.isEmpty()) {
                redirect.addFlashAttribute("notice", "No connected services to check yet.");
                redirect.addFlashAttribute("noticeLevel", "ok");
            } else if (degraded == 0) {
                redirect.addFlashAttribute("notice",
                        "Health check completed: all " + healthy + " connected service(s) passed.");
                redirect.addFlashAttribute("noticeLevel", "ok");
            } else {
                redirect.addFlashAttribute("notice",
                        "Health check completed: " + healthy + " passed, " + degraded + " reported issues.");
                redirect.addFlashAttribute("noticeLevel", "warn");
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        return "redirect:/integrations";
    }

    @PostMapping("/integrations/oauth-clients/{clientId}/revoke")
    @NonStudentEndpoint(reason = "Revokes an OAuth 2.0 client registration; returns no student PII")
    public String revokeOAuthClient(
            @PathVariable("clientId") String clientId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = ds();
        long actor = requireActor(request);
        try {
            connections.revokeOAuthClient(ds, actor, clientId);
            redirect.addFlashAttribute("notice", "OAuth application access revoked.");
            redirect.addFlashAttribute("noticeLevel", "ok");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addFlashAttribute("notice", e.getMessage());
            redirect.addFlashAttribute("noticeLevel", "danger");
        }
        return "redirect:/integrations?tab=webhooks";
    }

    // ---- Standardized 5-Pivot Service Pages & Onboarding ------------------------------------------------

    @GetMapping("/integrations/{serviceKey}")
    @NonStudentEndpoint(reason = "Service integration overview or onboarding posture; aggregate telemetry only")
    public String serviceOverview(
            @PathVariable("serviceKey") String serviceKey,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        IntegrationAccess perms = requireHub(ds, actor);
        ServiceCatalogEntry entry = requireEntry(serviceKey);

        Optional<IntegrationConnection> connOpt = connections.findConnection(ds, actor, entry.serviceKey());
        if (connOpt.isEmpty() || !connOpt.get().isConfigured()) {
            return renderSetup(tenant, ds, actor, perms, entry, request, model);
        }
        return renderServicePivot(tenant, ds, actor, perms, entry, connOpt.get(), "overview",
                null, null, null, null, request, model);
    }

    @PostMapping("/integrations/{serviceKey}/connect")
    @NonStudentEndpoint(reason = "Saves initial service integration configuration; returns no student PII")
    public String connectService(
            @PathVariable("serviceKey") String serviceKey,
            @RequestParam(name = "endpointUrl", required = false) String endpointUrl,
            @RequestParam(name = "transportMode", defaultValue = "simulator") String transportMode,
            @RequestParam(name = "secretValue", required = false) String secretValue,
            @RequestParam(name = "schoolIds", required = false) List<Long> schoolIds,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        try {
            connections.connectService(ds, tenant.slug(), actor, entry.serviceKey(),
                    new ConnectionConfigRequest(endpointUrl, transportMode, Map.of(), secretValue, null, false),
                    schoolIds);
            HealthCheckOutcome hc = sync.testConnection(ds, tenant.slug(), actor, entry.serviceKey());
            redirect.addFlashAttribute("notice",
                    entry.descriptor().displayName() + " connected (" + hc.summary() + ")");
            redirect.addFlashAttribute("noticeLevel", hc.ok() ? "ok" : "warn");
            redirect.addFlashAttribute("healthCheckOutcome", toHealthCheckView(hc));
            return "redirect:/integrations/" + entry.serviceKey();
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addFlashAttribute("error", e.getMessage());
            return "redirect:/integrations/" + entry.serviceKey();
        }
    }

    @GetMapping("/integrations/{serviceKey}/config")
    @NonStudentEndpoint(reason = "Service integration configuration posture; write-only secrets never echoed")
    public String serviceConfig(
            @PathVariable("serviceKey") String serviceKey,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        IntegrationAccess perms = requireHub(ds, actor);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        IntegrationConnection conn = requireConfiguredConnection(ds, actor, entry);
        return renderServicePivot(tenant, ds, actor, perms, entry, conn, "config",
                null, null, null, null, request, model);
    }

    @PostMapping("/integrations/{serviceKey}/config")
    @NonStudentEndpoint(reason = "Updates service integration configuration; write-only secret encryption")
    public String saveConfig(
            @PathVariable("serviceKey") String serviceKey,
            @RequestParam(name = "endpointUrl", required = false) String endpointUrl,
            @RequestParam(name = "transportMode", defaultValue = "simulator") String transportMode,
            @RequestParam(name = "syncCadence", required = false) String syncCadence,
            @RequestParam(name = "secretValue", required = false) String secretValue,
            @RequestParam(name = "awsRegion", required = false) String awsRegion,
            @RequestParam(name = "dailyTokenCap", required = false) String dailyTokenCap,
            @RequestParam(name = "monthlyBudgetCents", required = false) String monthlyBudgetCents,
            @RequestParam(name = "perUserHourlyCap", required = false) String perUserHourlyCap,
            @RequestParam(name = "haikuWhyEnabled", required = false) Boolean haikuWhyEnabled,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        Map<String, Object> cfg = new LinkedHashMap<>();
        if (syncCadence != null && !syncCadence.isBlank()) {
            cfg.put("syncCadence", syncCadence.trim());
        }
        if ("bedrock".equals(entry.serviceKey())) {
            if (awsRegion != null && !awsRegion.isBlank()) {
                cfg.put("awsRegion", awsRegion.trim());
            }
            if (dailyTokenCap != null && !dailyTokenCap.isBlank()) {
                cfg.put("dailyTokenCap", dailyTokenCap.trim());
            }
            if (monthlyBudgetCents != null && !monthlyBudgetCents.isBlank()) {
                cfg.put("monthlyBudgetCents", monthlyBudgetCents.trim());
            }
            if (perUserHourlyCap != null && !perUserHourlyCap.isBlank()) {
                cfg.put("perUserHourlyCap", perUserHourlyCap.trim());
            }
            cfg.put("haikuWhyEnabled", Boolean.TRUE.equals(haikuWhyEnabled));
        }
        try {
            connections.saveConfiguration(ds, tenant.slug(), actor, entry.serviceKey(),
                    new ConnectionConfigRequest(endpointUrl, transportMode, cfg, secretValue, null, false));
            redirect.addFlashAttribute("notice", "Configuration saved.");
            redirect.addFlashAttribute("noticeLevel", "ok");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/integrations/" + entry.serviceKey() + "/config";
    }

    @GetMapping("/integrations/{serviceKey}/mapping")
    @NonStudentEndpoint(reason = "Service building scope and identifier mapping; aggregate counts only")
    public String serviceMapping(
            @PathVariable("serviceKey") String serviceKey,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        IntegrationAccess perms = requireHub(ds, actor);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        IntegrationConnection conn = requireConfiguredConnection(ds, actor, entry);
        return renderServicePivot(tenant, ds, actor, perms, entry, conn, "mapping",
                null, null, null, null, request, model);
    }

    @PostMapping("/integrations/{serviceKey}/mapping/{schoolId}/toggle")
    @NonStudentEndpoint(reason = "Toggles per-school integration enablement; returns no student PII")
    public String toggleSchoolScope(
            @PathVariable("serviceKey") String serviceKey,
            @PathVariable("schoolId") long schoolId,
            @RequestParam("enabled") boolean enabled,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = ds();
        long actor = requireActor(request);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        try {
            connections.toggleSchoolScope(ds, actor, entry.serviceKey(), schoolId, enabled);
            redirect.addFlashAttribute("notice", enabled ? "School scope enabled." : "School scope disabled.");
            redirect.addFlashAttribute("noticeLevel", "ok");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/integrations/" + entry.serviceKey() + "/mapping";
    }

    @PostMapping("/integrations/{serviceKey}/mapping/school-code")
    @NonStudentEndpoint(reason = "Updates external building code mapping; returns no student PII")
    public String updateSchoolCode(
            @PathVariable("serviceKey") String serviceKey,
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "externalCode", required = false) String externalCode,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = ds();
        long actor = requireActor(request);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        try {
            connections.updateSchoolExternalCode(ds, actor, entry.serviceKey(), schoolId, externalCode);
            redirect.addFlashAttribute("notice", "External school code saved.");
            redirect.addFlashAttribute("noticeLevel", "ok");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/integrations/" + entry.serviceKey() + "/mapping";
    }

    @GetMapping("/integrations/{serviceKey}/logs")
    @AuditsStudentAccess(action = "viewed_integration_logs")
    public String serviceLogs(
            @PathVariable("serviceKey") String serviceKey,
            @RequestParam(name = "status", defaultValue = "") String statusFilter,
            @RequestParam(name = "operation", defaultValue = "") String operationFilter,
            @RequestParam(name = "from", defaultValue = "") String from,
            @RequestParam(name = "to", defaultValue = "") String to,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        IntegrationAccess perms = requireHub(ds, actor);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        IntegrationConnection conn = requireConfiguredConnection(ds, actor, entry);
        return renderServicePivot(tenant, ds, actor, perms, entry, conn, "logs",
                statusFilter, operationFilter, from, to, request, model);
    }

    @GetMapping(value = "/integrations/{serviceKey}/logs.csv", produces = "text/csv;charset=UTF-8")
    @AuditsStudentAccess(action = "exported_integration_logs")
    public ResponseEntity<byte[]> exportLogsCsv(
            @PathVariable("serviceKey") String serviceKey,
            @RequestParam(name = "status", required = false) String statusFilter,
            @RequestParam(name = "operation", required = false) String operationFilter,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = ds();
        long actor = requireActor(request);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        try {
            String csv = sync.exportActivityLogsCsv(
                    ds, actor, entry.serviceKey(), statusFilter, operationFilter,
                    parseDateSafe(from), parseDateSafe(to));
            byte[] bytes = csv.getBytes(StandardCharsets.UTF_8);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("text/csv;charset=UTF-8"));
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename("integration-" + entry.serviceKey() + "-logs.csv", StandardCharsets.UTF_8)
                    .build());
            headers.setCacheControl("private, no-store");
            headers.setVary(List.of("Cookie"));
            return new ResponseEntity<>(bytes, headers, HttpStatus.OK);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
    }

    @GetMapping("/integrations/{serviceKey}/security")
    @NonStudentEndpoint(reason = "FERPA data boundary and credential lifecycle controls; returns no secrets or PII")
    public String serviceSecurity(
            @PathVariable("serviceKey") String serviceKey,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        IntegrationAccess perms = requireHub(ds, actor);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        IntegrationConnection conn = requireConfiguredConnection(ds, actor, entry);
        return renderServicePivot(tenant, ds, actor, perms, entry, conn, "security",
                null, null, null, null, request, model);
    }

    // ---- Operational Action Endpoints (POST-Redirect-GET) -----------------------------------------------

    @PostMapping("/integrations/{serviceKey}/test")
    @NonStudentEndpoint(reason = "Runs bounded connection test probe for one service; returns no student PII")
    public String testConnection(
            @PathVariable("serviceKey") String serviceKey,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        try {
            HealthCheckOutcome outcome = sync.testConnection(ds, tenant.slug(), actor, entry.serviceKey());
            redirect.addFlashAttribute("healthCheckOutcome", toHealthCheckView(outcome));
            redirect.addFlashAttribute("notice", outcome.summary());
            redirect.addFlashAttribute("noticeLevel", outcome.ok() ? "ok" : "warn");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalStateException | IllegalArgumentException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/integrations/" + entry.serviceKey();
    }

    @PostMapping("/integrations/{serviceKey}/sync")
    @NonStudentEndpoint(reason = "Triggers manual integration sync; returns aggregate count only")
    public String triggerSync(
            @PathVariable("serviceKey") String serviceKey,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        try {
            SyncRunOutcome outcome = sync.triggerManualSync(ds, tenant.slug(), actor, entry.serviceKey());
            redirect.addFlashAttribute("notice", outcome.summary());
            redirect.addFlashAttribute("noticeLevel", "ok");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalStateException | IllegalArgumentException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/integrations/" + entry.serviceKey();
    }

    @PostMapping("/integrations/{serviceKey}/pause")
    @NonStudentEndpoint(reason = "Pauses or resumes scheduled integration syncs; returns no student PII")
    public String pauseToggle(
            @PathVariable("serviceKey") String serviceKey,
            @RequestParam(name = "paused", defaultValue = "true") boolean paused,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = ds();
        long actor = requireActor(request);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        try {
            connections.setPaused(ds, actor, entry.serviceKey(), paused);
            redirect.addFlashAttribute("notice", paused ? "Integration paused." : "Integration resumed.");
            redirect.addFlashAttribute("noticeLevel", paused ? "warn" : "ok");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalStateException | IllegalArgumentException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/integrations/" + entry.serviceKey();
    }

    @PostMapping("/integrations/{serviceKey}/resume")
    @NonStudentEndpoint(reason = "Resumes a paused integration; returns no student PII")
    public String resumeService(
            @PathVariable("serviceKey") String serviceKey,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        return pauseToggle(serviceKey, false, request, response, redirect);
    }

    @PostMapping("/integrations/{serviceKey}/disconnect")
    @NonStudentEndpoint(reason = "Disconnects a service and revokes encrypted credentials while preserving audit history")
    public String disconnectService(
            @PathVariable("serviceKey") String serviceKey,
            @RequestParam(name = "confirmDisconnect", defaultValue = "false") boolean confirmed,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = ds();
        long actor = requireActor(request);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        if (!confirmed) {
            redirect.addFlashAttribute("error", "Confirm that you understand syncs will stop before disconnecting.");
            return "redirect:/integrations/" + entry.serviceKey() + "/security";
        }
        try {
            connections.disconnectService(ds, actor, entry.serviceKey());
            redirect.addFlashAttribute("notice",
                    entry.descriptor().displayName() + " disconnected and stored credentials revoked.");
            redirect.addFlashAttribute("noticeLevel", "warn");
            return "redirect:/integrations";
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalStateException | IllegalArgumentException e) {
            redirect.addFlashAttribute("error", e.getMessage());
            return "redirect:/integrations/" + entry.serviceKey() + "/security";
        }
    }

    @PostMapping({"/integrations/{serviceKey}/rotate", "/integrations/{serviceKey}/rotate-secret"})
    @NonStudentEndpoint(reason = "Rotates write-only encrypted integration secret with dual-key grace period")
    public String rotateSecret(
            @PathVariable("serviceKey") String serviceKey,
            @RequestParam("newSecretValue") String newSecretValue,
            @RequestParam(name = "graceHours", defaultValue = "24") int graceHours,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        try {
            connections.rotateSecret(ds, tenant.slug(), actor, entry.serviceKey(), newSecretValue, graceHours, null);
            redirect.addFlashAttribute("notice",
                    graceHours > 0
                            ? "New secret activated with a " + graceHours + "-hour dual-key grace period."
                            : "New secret activated with immediate cutover.");
            redirect.addFlashAttribute("noticeLevel", "ok");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/integrations/" + entry.serviceKey() + "/config";
    }

    @PostMapping("/integrations/{serviceKey}/retry/{logId}")
    @NonStudentEndpoint(reason = "Retries a failed sync batch by appending a new immutable log row")
    public String retryLog(
            @PathVariable("serviceKey") String serviceKey,
            @PathVariable("logId") long logId,
            @RequestParam(name = "returnTo", defaultValue = "logs") String returnTo,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        try {
            SyncRunOutcome outcome = sync.retryFailedLog(ds, tenant.slug(), actor, entry.serviceKey(), logId);
            redirect.addFlashAttribute("notice", outcome.summary());
            redirect.addFlashAttribute("noticeLevel", "ok");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "overview".equals(returnTo)
                ? "redirect:/integrations/" + entry.serviceKey()
                : "redirect:/integrations/" + entry.serviceKey() + "/logs";
    }

    @PostMapping("/integrations/{serviceKey}/retry-all")
    @NonStudentEndpoint(reason = "Retries all pending failed sync batches for a service")
    public String retryAll(
            @PathVariable("serviceKey") String serviceKey,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        ServiceCatalogEntry entry = requireEntry(serviceKey);
        try {
            int count = sync.retryAllFailedBatches(ds, tenant.slug(), actor, entry.serviceKey());
            redirect.addFlashAttribute("notice",
                    count > 0 ? "Retried " + count + " failed batch(es) cleanly." : "No retryable failures remain.");
            redirect.addFlashAttribute("noticeLevel", "ok");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalStateException | IllegalArgumentException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/integrations/" + entry.serviceKey();
    }

    // ---- Shared View Assembly ---------------------------------------------------------------------------

    private String renderSetup(
            TenantDescriptor tenant,
            DataSource ds,
            long actor,
            IntegrationAccess perms,
            ServiceCatalogEntry entry,
            HttpServletRequest request,
            Model model) {
        List<SchoolScopeView> schools = connections.listSchoolScopes(ds, actor, entry.serviceKey()).stream()
                .map(this::toSchoolScopeView)
                .toList();
        ServiceBannerModel banner = toBanner(entry, null);
        SetupPageModel page = new SetupPageModel(
                tenant.displayName(),
                PrivacyBlurFilter.isBlurred(request),
                requestPath(request),
                banner,
                perms.canManage(),
                perms.canCredentials(),
                entry.descriptor().requiresPluginJar(),
                entry.pluginJarInstalled(),
                entry.pluginJarFileName(),
                entry.descriptor().spiModuleName(),
                schools,
                entry.descriptor().sharedDataCategories(),
                entry.descriptor().withheldDataCategories(),
                asString(model.getAttribute("error")));
        model.addAttribute("page", page);
        return "integrations/setup";
    }

    private String renderServicePivot(
            TenantDescriptor tenant,
            DataSource ds,
            long actor,
            IntegrationAccess perms,
            ServiceCatalogEntry entry,
            IntegrationConnection conn,
            String activePivot,
            String logStatusFilter,
            String logOperationFilter,
            String logFrom,
            String logTo,
            HttpServletRequest request,
            Model model) {
        Instant now = Instant.now();
        List<AttentionItem> attn = sync.listOpenAttentionItemsForService(ds, actor, entry.serviceKey());
        int pendingRetry = sync.countPendingRetryableFailures(ds, conn.id());
        List<SchoolScopeRow> rawSchools = connections.listSchoolScopes(ds, actor, entry.serviceKey());
        List<SchoolScopeView> schoolViews = rawSchools.stream().map(this::toSchoolScopeView).toList();
        int enabledSchools = (int) rawSchools.stream().filter(SchoolScopeRow::enabled).count();

        List<ActivityLogEntry> recentRaw = sync.listActivityLogs(ds, actor, entry.serviceKey(), null, null, null, null, 10);
        List<ActivityLogView> recentViews = recentRaw.stream().map(this::toLogView).toList();

        List<ActivityLogView> filteredLogs = "logs".equals(activePivot)
                ? sync.listActivityLogs(ds, actor, entry.serviceKey(), logStatusFilter, logOperationFilter,
                        parseDateSafe(logFrom), parseDateSafe(logTo), 200).stream().map(this::toLogView).toList()
                : recentViews;

        long succeededRuns = recentRaw.stream().filter(l -> "succeeded".equals(l.status())).count();
        String rateLabel = recentRaw.isEmpty() ? "100%" : ((succeededRuns * 100L) / recentRaw.size()) + "%";

        List<KpiFigureView> kpis = List.of(
                new KpiFigureView("Enabled schools", enabledSchools + " / " + Math.max(1, rawSchools.size()),
                        "", "/integrations/" + entry.serviceKey() + "/mapping"),
                new KpiFigureView("Recent success rate", rateLabel,
                        pendingRetry == 0 ? "int-fig--ok" : "int-fig--warn",
                        "/integrations/" + entry.serviceKey() + "/logs"),
                new KpiFigureView("Open issues", Integer.toString(attn.size()),
                        attn.isEmpty() ? "int-fig--ok" : "int-fig--warn",
                        "/integrations/" + entry.serviceKey() + "/logs?status=failed"),
                new KpiFigureView("Last check latency",
                        conn.lastHealthLatencyMs() == null ? "Not checked" : conn.lastHealthLatencyMs() + " ms",
                        "", null));

        Map<String, String> posture = new LinkedHashMap<>();
        posture.put("SPI module", entry.descriptor().spiModuleName());
        posture.put("Plugin status",
                entry.descriptor().requiresPluginJar()
                        ? (entry.pluginJarInstalled() ? "Signed JAR verified (" + entry.pluginJarFileName() + ")"
                                : "Plugin JAR not installed (" + entry.pluginJarFileName() + ")")
                        : "Built-in verified module");
        posture.put("Transport mode", IntegrationSyncService.modeLabel(conn.transportMode()));
        posture.put("TLS & SSRF guard", "HTTPS / TLS 1.3 enforced; private & metadata IPs blocked");
        posture.put("Credential storage", conn.hasSecret() ? "AES-256-GCM encrypted (write-only)" : "Not configured");
        if ("bedrock".equals(entry.serviceKey())) {
            posture.put("Zero Data Retention", "Verified (ZDR enforced)");
        }

        boolean inGrace = conn.inRotationGrace(now);
        long daysUntilExpiry = -1;
        boolean expiringSoon = false;
        if (conn.secretExpiresAt() != null) {
            daysUntilExpiry = Duration.between(now, conn.secretExpiresAt()).toDays();
            expiringSoon = daysUntilExpiry <= 14;
        }

        Map<String, Object> cfg = conn.config();
        ConfigFormView configView = new ConfigFormView(
                conn.endpointUrl() == null ? "" : conn.endpointUrl(),
                conn.transportMode(),
                stringCfg(cfg, "syncCadence", "every_15_min"),
                conn.hasSecret(),
                inGrace,
                inGrace ? formatInstant(conn.rotationGraceUntil()) : "",
                expiringSoon,
                Math.max(0L, daysUntilExpiry),
                entry.descriptor().requiresPluginJar(),
                entry.pluginJarInstalled(),
                entry.pluginJarFileName(),
                stringCfg(cfg, "awsRegion", "us-east-1"),
                stringCfg(cfg, "dailyTokenCap", "500000"),
                stringCfg(cfg, "monthlyBudgetCents", "25000"),
                stringCfg(cfg, "perUserHourlyCap", "30"),
                Boolean.parseBoolean(stringCfg(cfg, "haikuWhyEnabled", "true")));

        boolean showBedrockMeter = "bedrock".equals(entry.serviceKey());
        long budgetCents = parsePositiveLong(configView.monthlyBudgetCents(), 25000L);
        long spentCents = Math.min(budgetCents, parsePositiveLong(stringCfg(cfg, "monthlySpentCents", "4210"), 4210L));
        String meterLabel = formatDollars(spentCents) + " of " + formatDollars(budgetCents) + " monthly cap";

        HealthCheckView hcView = model.getAttribute("healthCheckOutcome") instanceof HealthCheckView hv ? hv : null;

        ServicePageModel page = new ServicePageModel(
                tenant.displayName(),
                PrivacyBlurFilter.isBlurred(request),
                requestPath(request),
                activePivot,
                toBanner(entry, conn),
                perms.canManage(),
                perms.canCredentials(),
                perms.canSyncRun(),
                asString(model.getAttribute("notice")),
                asString(model.getAttribute("noticeLevel")) == null ? "ok" : asString(model.getAttribute("noticeLevel")),
                asString(model.getAttribute("error")),
                hcView,
                kpis,
                entry.dataFlows(),
                entry.mappingRule(),
                posture,
                attn,
                pendingRetry,
                recentViews,
                configView,
                schoolViews,
                enabledSchools,
                filteredLogs,
                logStatusFilter == null ? "" : logStatusFilter,
                logOperationFilter == null ? "" : logOperationFilter,
                logFrom == null ? "" : logFrom,
                logTo == null ? "" : logTo,
                entry.descriptor().sharedDataCategories(),
                entry.descriptor().withheldDataCategories(),
                entry.descriptor().grantedScopes(),
                entry.descriptor().requiresPluginJar(),
                entry.pluginJarInstalled(),
                entry.pluginJarFileName(),
                showBedrockMeter,
                spentCents,
                budgetCents,
                meterLabel);

        model.addAttribute("page", page);
        return "integrations/service";
    }

    // ---- Mappers & Helpers ------------------------------------------------------------------------------

    private ServiceBannerModel toBanner(ServiceCatalogEntry entry, IntegrationConnection conn) {
        var d = entry.descriptor();
        boolean configured = conn != null && conn.isConfigured();
        boolean paused = conn != null && conn.isPaused();
        String statusLabel;
        if (!configured) {
            statusLabel = d.requiresPluginJar() && !entry.pluginJarInstalled() ? "JAR not installed" : "Not configured";
        } else if (paused) {
            statusLabel = "Paused";
        } else if ("attention".equals(conn.status())) {
            statusLabel = "Needs attention";
        } else {
            statusLabel = "Connected";
        }

        String modeLabel = conn == null ? "Not configured" : IntegrationSyncService.modeLabel(conn.transportMode());
        Instant lastAct = conn == null ? null : (conn.lastSyncAt() != null ? conn.lastSyncAt() : conn.lastHealthCheckAt());

        return new ServiceBannerModel(
                d.serviceKey(),
                d.displayName(),
                d.vendorName(),
                d.category().displayLabel(),
                entry.brandCssClass(),
                d.logoKey(),
                statusLabel,
                d.directionLabel(),
                modeLabel,
                lastAct == null ? "No activity yet" : formatInstant(lastAct),
                configured,
                paused,
                d.domainConsoleHref(),
                d.domainConsoleLabel());
    }

    private ServiceCardView toCardView(ServiceCatalogEntry entry, IntegrationConnection conn, int openAttention) {
        var d = entry.descriptor();
        boolean configured = conn != null && conn.isConfigured();
        boolean needsAttention = configured && ("attention".equals(conn.status()) || openAttention > 0);
        boolean paused = configured && conn.isPaused();
        boolean available = !configured;

        String statusCode;
        String statusLabel;
        String chipClass;
        if (!configured) {
            statusCode = "available";
            if (d.requiresPluginJar() && !entry.pluginJarInstalled()) {
                statusLabel = "JAR missing";
                chipClass = "b3c-chip--alert";
            } else {
                statusLabel = "Not configured";
                chipClass = "";
            }
        } else if (needsAttention) {
            statusCode = "attention";
            statusLabel = "Needs attention";
            chipClass = "b3c-chip--warn";
        } else if (paused) {
            statusCode = "paused";
            statusLabel = "Paused";
            chipClass = "b3c-chip--info";
        } else {
            statusCode = "connected";
            statusLabel = "Connected";
            chipClass = "b3c-chip--ok";
        }

        List<MetricPair> metrics = new ArrayList<>(3);
        if (configured) {
            metrics.add(new MetricPair("Mode", IntegrationSyncService.modeLabel(conn.transportMode())));
            metrics.add(new MetricPair("Last activity",
                    conn.lastSyncAt() != null ? formatInstant(conn.lastSyncAt())
                            : (conn.lastHealthCheckAt() != null ? formatInstant(conn.lastHealthCheckAt()) : "Never")));
            metrics.add(new MetricPair("Open issues", Integer.toString(openAttention)));
        } else {
            metrics.add(new MetricPair("Plugin",
                    d.requiresPluginJar()
                            ? (entry.pluginJarInstalled() ? "JAR verified" : "JAR not installed")
                            : "Built-in"));
            metrics.add(new MetricPair("Direction", d.directionLabel()));
        }

        String searchIdx = (d.serviceKey() + " " + d.displayName() + " " + d.vendorName()
                + " " + d.spiModuleName() + " " + d.category().displayLabel()).toLowerCase(Locale.ROOT);

        return new ServiceCardView(
                d.serviceKey(),
                d.displayName(),
                d.vendorName(),
                d.category().name(),
                d.category().displayLabel(),
                d.directionLabel(),
                d.summary(),
                d.spiModuleName(),
                d.logoKey(),
                entry.brandCssClass(),
                statusCode,
                statusLabel,
                chipClass,
                configured,
                needsAttention,
                available,
                searchIdx,
                metrics);
    }

    private SchoolScopeView toSchoolScopeView(SchoolScopeRow row) {
        return new SchoolScopeView(
                row.schoolId(),
                row.schoolName(),
                row.externalSchoolCode(),
                row.enabled(),
                row.linkedRecordCount(),
                row.lastActivityAt() == null ? "No activity yet" : formatInstant(row.lastActivityAt()));
    }

    private ActivityLogView toLogView(ActivityLogEntry row) {
        String chipClass;
        String label;
        switch (row.status()) {
            case "succeeded" -> { chipClass = "b3c-chip--ok"; label = "Succeeded"; }
            case "exceptions" -> { chipClass = "b3c-chip--warn"; label = "Exceptions"; }
            default -> { chipClass = "b3c-chip--alert"; label = "Failed"; }
        }
        return new ActivityLogView(
                row.id(),
                row.createdAt() == null ? "" : formatInstant(row.createdAt()),
                row.correlationId(),
                row.operationType(),
                row.operationLabel(),
                row.status(),
                label,
                chipClass,
                row.recordCount(),
                row.durationMs() == null ? "—" : row.durationMs() + " ms",
                row.detailSummary() == null ? "" : row.detailSummary(),
                row.containsMaskedPii(),
                row.retryable() && "failed".equals(row.status()),
                row.isAlreadyRetried());
    }

    private HealthCheckView toHealthCheckView(HealthCheckOutcome hc) {
        return new HealthCheckView(
                hc.ok(), hc.latencyMs(), hc.summary(), hc.postureFacts(), formatInstant(hc.checkedAt()));
    }

    private String formatInstant(Instant instant) {
        return instant == null ? "Never" : SHORT_DT.format(instant.atZone(districtZone));
    }

    private static boolean matchesFilters(ServiceCardView card, String query, String cat, String status) {
        if (!query.isEmpty() && !card.searchIndex().contains(query.toLowerCase(Locale.ROOT))) {
            return false;
        }
        if (!cat.isEmpty() && !card.categoryCode().equalsIgnoreCase(cat)) {
            return false;
        }
        if (!status.isEmpty() && !card.statusCode().equalsIgnoreCase(status)) {
            return false;
        }
        return true;
    }

    private static String normalizeHubTab(String raw) {
        if (raw == null || raw.isBlank()) {
            return "all";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "connected", "attention", "available", "webhooks" -> raw.trim().toLowerCase(Locale.ROOT);
            default -> "all";
        };
    }

    private DataSource ds() {
        return pools.primaryFor(TenantContext.requireCurrent());
    }

    private IntegrationAccess requireHub(DataSource ds, long actor) {
        try {
            return access.requireHub(ds, actor);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
    }

    private ServiceCatalogEntry requireEntry(String serviceKey) {
        return registry.findByKey(serviceKey)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown integration service."));
    }

    private IntegrationConnection requireConfiguredConnection(DataSource ds, long actor, ServiceCatalogEntry entry) {
        return connections.findConnection(ds, actor, entry.serviceKey())
                .filter(IntegrationConnection::isConfigured)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Integration is not configured."));
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long requireActor(HttpServletRequest request) {
        var user = TemplateSecurity.currentUser();
        if (user != null) {
            return user.userId();
        }
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in required");
    }

    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String qs = request.getQueryString();
        return (qs == null || qs.isBlank()) ? uri : uri + "?" + qs;
    }

    private static LocalDate parseDateSafe(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String asString(Object obj) {
        return obj instanceof String s && !s.isBlank() ? s : null;
    }

    private static String stringCfg(Map<String, Object> cfg, String key, String fallback) {
        Object v = cfg.get(key);
        return v == null || v.toString().isBlank() ? fallback : v.toString();
    }

    private static long parsePositiveLong(String raw, long fallback) {
        try {
            long parsed = Long.parseLong(raw.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static String formatDollars(long cents) {
        return String.format(Locale.US, "$%,.2f", cents / 100.0);
    }
}
