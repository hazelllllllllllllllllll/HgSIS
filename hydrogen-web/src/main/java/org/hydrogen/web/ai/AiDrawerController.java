package org.hydrogen.web.ai;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.ai.AiAssistantService;
import org.hydrogen.domain.ai.AiAvailability;
import org.hydrogen.domain.ai.AiConversation;
import org.hydrogen.domain.ai.AiDistrictSettings;
import org.hydrogen.domain.ai.AiException;
import org.hydrogen.domain.ai.AiMessage;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

/**
 * Web controller for the separable Ask AI drawer, SSE response stream, and district AI settings page.
 *
 * <p>Has zero imports or dependencies on any concrete AI vendor JAR; interacts strictly with
 * {@link AiAssistantService}. When no {@code AiProvider} JAR is on the classpath, {@code GET /ai} renders
 * the unavailable state and all prompt/stream routes fail closed with {@code 503 Service Unavailable}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class AiDrawerController {

    private static final long SSE_TIMEOUT_MS = 60_000L;
    private static final int STREAM_CHUNK_SIZE = 48;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AiAssistantService ai;
    private final TenantPoolManager pools;

    public AiDrawerController(AiAssistantService ai, TenantPoolManager pools) {
        this.ai = Objects.requireNonNull(ai, "ai");
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    // ---- Ask AI drawer & conversations ------------------------------------------------------------------

    @GetMapping("/ai")
    @AuditsStudentAccess("ai.drawer.view")
    public String drawer(
            @RequestParam(name = "conversationId", required = false) Long conversationId,
            @RequestParam(name = "newReport", required = false) Boolean newReport,
            @RequestParam(name = "area", required = false) String area,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        RequestCtx ctx = requireAiUser(request, response);
        AiConversation activeConversation = null;
        List<AiMessage> messages = List.of();
        if (conversationId != null) {
            try {
                activeConversation = ai.getConversation(ctx.ds(), ctx.userId(), conversationId);
                messages = ai.listMessages(ctx.ds(), ctx.userId(), conversationId);
            } catch (AiException e) {
                throw new ResponseStatusException(statusOf(e), e.getMessage(), e);
            }
        }
        boolean newReportMode = Boolean.TRUE.equals(newReport) && activeConversation == null;
        String areaLabel = newReportMode ? formatReportAreaLabel(area) : "";
        String draftPrompt = newReportMode ? buildReportPromptStarter(area, areaLabel) : "";
        return renderDrawer(
                ctx, model, request, activeConversation, messages, draftPrompt, null, notice(request),
                newReportMode, areaLabel);
    }

    @PostMapping("/ai/conversations")
    @AuditsStudentAccess("ai.conversation.post")
    public String postConversation(
            @RequestParam(name = "prompt", defaultValue = "") String prompt,
            @RequestParam(name = "conversationId", required = false) Long conversationId,
            @RequestParam(name = "contextJson", required = false) String contextJson,
            @RequestParam(name = "defer", defaultValue = "false") boolean defer,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        RequestCtx ctx = requireAiUser(request, response);
        try {
            AiConversation saved = ai.submitUserPrompt(
                    ctx.tenant(), ctx.ds(), ctx.userId(), conversationId, prompt, contextJson, !defer);
            response.setHeader("X-Conversation-Id", Long.toString(saved.id()));
            return redirect(request, "/ai?conversationId=" + saved.id());
        } catch (AiException e) {
            if (e.kind() == AiException.Kind.NOT_FOUND) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
            }
            response.setStatus(statusOf(e).value());
            AiConversation active = null;
            List<AiMessage> messages = List.of();
            if (conversationId != null) {
                try {
                    active = ai.getConversation(ctx.ds(), ctx.userId(), conversationId);
                    messages = ai.listMessages(ctx.ds(), ctx.userId(), conversationId);
                } catch (AiException ignored) {
                    active = null;
                }
            }
            return renderDrawer(ctx, model, request, active, messages, prompt, e.getMessage(), null, false, "");
        }
    }

    @GetMapping(path = "/ai/conversations/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @ResponseBody
    @AuditsStudentAccess("ai.conversation.stream")
    public SseEmitter streamConversation(
            @PathVariable("id") long conversationId,
            HttpServletRequest request,
            HttpServletResponse response) {
        RequestCtx ctx = requireAiUser(request, response);
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Vary", "Cookie");

        AiMessage assistant;
        try {
            assistant = ai.completePendingTurn(ctx.tenant(), ctx.ds(), ctx.userId(), conversationId);
        } catch (AiException e) {
            throw new ResponseStatusException(statusOf(e), e.getMessage(), e);
        }

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        Thread.ofVirtual()
                .name("ai-sse-" + ctx.tenant().slug() + "-" + conversationId)
                .start(() -> emitAssistantStream(emitter, assistant));
        return emitter;
    }

    private static void emitAssistantStream(SseEmitter emitter, AiMessage assistant) {
        try {
            emitter.send(SseEmitter.event().comment(" keep-alive"));
            String content = assistant.content();
            for (int offset = 0; offset < content.length(); offset += STREAM_CHUNK_SIZE) {
                String chunk = content.substring(offset, Math.min(content.length(), offset + STREAM_CHUNK_SIZE));
                Map<String, Object> tokenFrame = new LinkedHashMap<>();
                tokenFrame.put("conversationId", assistant.conversationId());
                tokenFrame.put("messageId", assistant.id());
                tokenFrame.put("delta", chunk);
                emitter.send(SseEmitter.event()
                        .id(assistant.id() + "-" + offset)
                        .name("token")
                        .data(JSON.writeValueAsString(tokenFrame)));
            }
            if (assistant.sqlProvenanceJson() != null && !assistant.sqlProvenanceJson().isBlank()) {
                emitter.send(SseEmitter.event()
                        .id(assistant.id() + "-provenance")
                        .name("provenance")
                        .data(assistant.sqlProvenanceJson()));
            }
            Map<String, Object> messageFrame = new LinkedHashMap<>();
            messageFrame.put("conversationId", assistant.conversationId());
            messageFrame.put("messageId", assistant.id());
            messageFrame.put("role", assistant.role());
            messageFrame.put("content", content);
            emitter.send(SseEmitter.event()
                    .id(Long.toString(assistant.id()))
                    .name("message")
                    .data(JSON.writeValueAsString(messageFrame)));
            emitter.send(SseEmitter.event().name("done").data("[DONE]"));
            emitter.complete();
        } catch (IOException | RuntimeException ignored) {
            emitter.complete();
        }
    }

    // ---- District AI settings (admin) -------------------------------------------------------------------

    public record SettingsForm(
            boolean enabled,
            String providerId,
            String awsRegion,
            String dailyTokenCap,
            String monthlyBudgetCents,
            String perUserHourlyCap,
            boolean haikuWhyEnabled) {

        static SettingsForm from(AiDistrictSettings s) {
            return new SettingsForm(
                    s.enabled(),
                    s.providerId() == null ? "" : s.providerId(),
                    s.awsRegion() == null ? "" : s.awsRegion(),
                    s.dailyTokenCap() == null ? "" : s.dailyTokenCap().toString(),
                    s.monthlyBudgetCents() == null ? "" : s.monthlyBudgetCents().toString(),
                    s.perUserHourlyCap() == null ? "" : s.perUserHourlyCap().toString(),
                    s.haikuWhyEnabled());
        }
    }

    @GetMapping("/district/ai-settings")
    @NonStudentEndpoint("District AI configuration and ZDR status")
    public String aiSettings(
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        RequestCtx ctx = requireDistrictAdmin(request, response);
        AiDistrictSettings settings = ai.getDistrictSettings(ctx.ds());
        return renderSettings(ctx, model, request, settings, SettingsForm.from(settings), null, notice(request));
    }

    @PostMapping("/district/ai-settings")
    @NonStudentEndpoint("District AI settings update")
    public String saveAiSettings(
            @RequestParam(name = "enabled", defaultValue = "false") boolean enabled,
            @RequestParam(name = "providerId", defaultValue = "") String providerId,
            @RequestParam(name = "awsRegion", defaultValue = "") String awsRegion,
            @RequestParam(name = "dailyTokenCap", defaultValue = "") String dailyTokenCap,
            @RequestParam(name = "monthlyBudgetCents", defaultValue = "") String monthlyBudgetCents,
            @RequestParam(name = "perUserHourlyCap", defaultValue = "") String perUserHourlyCap,
            @RequestParam(name = "haikuWhyEnabled", defaultValue = "false") boolean haikuWhyEnabled,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        RequestCtx ctx = requireDistrictAdmin(request, response);
        SettingsForm form = new SettingsForm(
                enabled,
                providerId,
                awsRegion,
                dailyTokenCap,
                monthlyBudgetCents,
                perUserHourlyCap,
                haikuWhyEnabled);
        try {
            ai.updateDistrictSettings(
                    ctx.ds(),
                    ctx.userId(),
                    new AiAssistantService.UpdateAiSettingsRequest(
                            enabled,
                            providerId,
                            awsRegion,
                            parseOptionalLong("Daily token cap", dailyTokenCap),
                            parseOptionalInt("Monthly budget (cents)", monthlyBudgetCents),
                            parseOptionalInt("Per-user hourly cap", perUserHourlyCap),
                            haikuWhyEnabled));
            return redirect(request, "/district/ai-settings?saved");
        } catch (AiException e) {
            response.setStatus(statusOf(e).value());
            return renderSettings(
                    ctx, model, request, ai.getDistrictSettings(ctx.ds()), form, e.getMessage(), null);
        }
    }

    // ---- Rendering & request helpers --------------------------------------------------------------------

    private String renderDrawer(
            RequestCtx ctx,
            Model model,
            HttpServletRequest request,
            AiConversation activeConversation,
            List<AiMessage> messages,
            String draftPrompt,
            String error,
            String notice,
            boolean newReportMode,
            String newReportAreaLabel) {
        AiAvailability availability = ai.availability(ctx.ds());
        List<AiConversation> conversations = ai.listConversations(ctx.ds(), ctx.userId());
        model.addAttribute("availability", availability);
        model.addAttribute("conversations", conversations);
        model.addAttribute("activeConversation", activeConversation);
        model.addAttribute("messages", messages);
        model.addAttribute("draftPrompt", draftPrompt == null ? "" : draftPrompt);
        model.addAttribute("isDistrictAdmin", ai.isDistrictAdmin(ctx.ds(), ctx.userId()));
        model.addAttribute("newReportMode", newReportMode);
        model.addAttribute("newReportAreaLabel", newReportAreaLabel == null ? "" : newReportAreaLabel);
        shell(
                model,
                ctx,
                request,
                activeConversation == null ? "/ai" : "/ai?conversationId=" + activeConversation.id(),
                error,
                notice);
        return "ai/drawer";
    }

    private static String formatReportAreaLabel(String area) {
        if (area == null || area.isBlank()) {
            return "";
        }
        String key = area.trim().toLowerCase(Locale.ROOT);
        return switch (key) {
            case "students", "enrollment", "student-records" -> "Students & Enrollment";
            case "attendance" -> "Attendance";
            case "gradebook", "grades", "academics" -> "Gradebook & Academics";
            case "scheduling", "schedule" -> "Scheduling";
            case "report-cards", "reportcards", "transcripts" -> "Report Cards & Transcripts";
            case "sped", "special-ed", "special-programs" -> "Special Education";
            case "cafeteria", "nutrition" -> "Cafeteria & Nutrition";
            case "fees", "finance", "billing" -> "Fees & Payments";
            case "discipline", "behavior" -> "Discipline & Behavior";
            case "counseling", "mtss" -> "Counseling & MTSS";
            case "health" -> "Health & Clinic";
            case "transportation", "buses" -> "Transportation";
            case "staff", "hr" -> "Staff & HR";
            case "assets", "devices" -> "Devices & Assets";
            case "data", "reports" -> "Data & Reports";
            default -> {
                String cleaned = key.replace('-', ' ').replace('_', ' ').trim();
                if (cleaned.isEmpty()) {
                    yield "";
                }
                StringBuilder sb = new StringBuilder(cleaned.length());
                boolean cap = true;
                for (int i = 0; i < cleaned.length(); i++) {
                    char c = cleaned.charAt(i);
                    if (Character.isWhitespace(c)) {
                        cap = true;
                        sb.append(' ');
                    } else if (cap) {
                        sb.append(Character.toUpperCase(c));
                        cap = false;
                    } else {
                        sb.append(c);
                    }
                }
                yield sb.toString();
            }
        };
    }

    private static String buildReportPromptStarter(String area, String areaLabel) {
        String key = area == null ? "" : area.trim().toLowerCase(Locale.ROOT);
        return switch (key) {
            case "attendance" ->
                    "Create an attendance summary report showing daily attendance rates and chronic absence counts by school and grade level.";
            case "students", "enrollment", "student-records" ->
                    "Create an enrollment summary report showing active student counts by school and grade level.";
            case "gradebook", "grades", "academics" ->
                    "Create a grade distribution report showing current term marks and missing-assignment counts by course.";
            case "scheduling", "schedule" ->
                    "Create a scheduling summary report showing section enrollment counts and class sizes by school.";
            case "sped", "special-ed", "special-programs" ->
                    "Create a special education summary showing active IEP and Section 504 plan counts and upcoming annual reviews.";
            case "cafeteria", "nutrition" ->
                    "Create a cafeteria summary report showing meal participation counts and account balance totals by school.";
            case "fees", "finance", "billing" ->
                    "Create a fees summary report showing billed, collected, and outstanding balances by school and category.";
            case "discipline", "behavior" ->
                    "Create a discipline summary report showing incident counts by category and school for the current school year.";
            default -> areaLabel == null || areaLabel.isBlank()
                    ? "Create a summary report showing key metrics and trends across my active schools."
                    : "Create a " + areaLabel + " summary report showing key metrics and trends across my active schools.";
        };
    }

    private String renderSettings(
            RequestCtx ctx,
            Model model,
            HttpServletRequest request,
            AiDistrictSettings settings,
            SettingsForm form,
            String error,
            String notice) {
        model.addAttribute("settings", settings);
        model.addAttribute("availability", ai.availability(ctx.ds()));
        model.addAttribute("form", form);
        shell(model, ctx, request, "/district/ai-settings", error, notice);
        return "ai/settings";
    }

    private static void shell(
            Model model,
            RequestCtx ctx,
            HttpServletRequest request,
            String currentPath,
            String error,
            String notice) {
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", currentPath);
        model.addAttribute("error", error);
        model.addAttribute("notice", notice);
    }

    private static String notice(HttpServletRequest request) {
        if (request.getParameter("saved") != null) {
            return "District AI settings were saved.";
        }
        return null;
    }

    private static String redirect(HttpServletRequest request, String path) {
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:" + path;
    }

    private record RequestCtx(long userId, TenantDescriptor tenant, DataSource ds) {}

    private RequestCtx requireAiUser(HttpServletRequest request, HttpServletResponse response) {
        RequestCtx base = baseContext(request, response);
        if (!ai.mayUseAi(base.ds(), base.userId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return base;
    }

    private RequestCtx requireDistrictAdmin(HttpServletRequest request, HttpServletResponse response) {
        RequestCtx base = baseContext(request, response);
        if (!ai.isDistrictAdmin(base.ds(), base.userId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return base;
    }

    private RequestCtx baseContext(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Vary", "Cookie");
        if (!(request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        return new RequestCtx(id.longValue(), tenant, pools.primaryFor(tenant));
    }

    private static HttpStatus statusOf(AiException e) {
        return switch (e.kind()) {
            case UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
            case FORBIDDEN -> HttpStatus.FORBIDDEN;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case INVALID -> HttpStatus.BAD_REQUEST;
            case CAP_EXCEEDED -> HttpStatus.TOO_MANY_REQUESTS;
        };
    }

    private static Long parseOptionalLong(String label, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            throw new AiException(AiException.Kind.INVALID, label + " must be a whole number.");
        }
    }

    private static Integer parseOptionalInt(String label, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            throw new AiException(AiException.Kind.INVALID, label + " must be a whole number.");
        }
    }
}
