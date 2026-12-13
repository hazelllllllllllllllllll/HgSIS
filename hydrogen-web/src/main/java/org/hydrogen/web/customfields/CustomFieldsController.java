package org.hydrogen.web.customfields;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.customfields.CustomFieldDataType;
import org.hydrogen.domain.customfields.CustomFieldDefinition;
import org.hydrogen.domain.customfields.CustomFieldEntityType;
import org.hydrogen.domain.customfields.CustomFieldException;
import org.hydrogen.domain.customfields.CustomFieldService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * District custom field definition administration ({@code /district/custom-fields}).
 *
 * <p>Manages schema metadata only ({@code dbo.custom_field_definitions}) and never renders student data.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("District custom fields schema administration")
public class CustomFieldsController {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private final CustomFieldService customFields;
    private final TenantPoolManager pools;

    public CustomFieldsController(CustomFieldService customFields, TenantPoolManager pools) {
        this.customFields = Objects.requireNonNull(customFields, "customFields");
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    public record CreateFieldForm(
            String entityType,
            String fieldKey,
            String label,
            String fieldType,
            String optionsText,
            boolean required,
            boolean searchable,
            String sortOrder) {

        static final CreateFieldForm EMPTY =
                new CreateFieldForm("student", "", "", "text", "", false, false, "0");
    }

    @GetMapping("/district/custom-fields")
    public String index(
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        RequestCtx ctx = requireAdmin(request, response);
        return renderIndex(ctx, model, request, CreateFieldForm.EMPTY, null, notice(request));
    }

    @PostMapping("/district/custom-fields")
    public String create(
            @RequestParam(name = "entityType", defaultValue = "student") String entityType,
            @RequestParam(name = "fieldKey", defaultValue = "") String fieldKey,
            @RequestParam(name = "label", defaultValue = "") String label,
            @RequestParam(name = "fieldType", defaultValue = "text") String fieldType,
            @RequestParam(name = "options", defaultValue = "") String options,
            @RequestParam(name = "optionsJson", required = false) String optionsJson,
            @RequestParam(name = "required", defaultValue = "false") boolean required,
            @RequestParam(name = "searchable", defaultValue = "false") boolean searchable,
            @RequestParam(name = "sortOrder", defaultValue = "0") String sortOrder,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        RequestCtx ctx = requireAdmin(request, response);
        CreateFieldForm form = new CreateFieldForm(
                entityType, fieldKey, label, fieldType, options, required, searchable, sortOrder);
        try {
            int parsedOrder = parseSortOrder(sortOrder);
            List<String> parsedOptions = parseOptions(options, optionsJson);
            customFields.createDefinition(
                    ctx.ds(),
                    ctx.userId(),
                    new CustomFieldService.CreateCustomFieldRequest(
                            CustomFieldEntityType.fromDb(entityType),
                            fieldKey,
                            label,
                            CustomFieldDataType.fromDb(fieldType),
                            parsedOptions,
                            required,
                            searchable,
                            parsedOrder));
            return redirect(request, "/district/custom-fields?created");
        } catch (CustomFieldException e) {
            response.setStatus(statusOf(e).value());
            return renderIndex(ctx, model, request, form, e.getMessage(), null);
        }
    }

    @PostMapping("/district/custom-fields/{id}/deactivate")
    public String deactivate(
            @PathVariable("id") long definitionId,
            HttpServletRequest request,
            HttpServletResponse response) {
        RequestCtx ctx = requireAdmin(request, response);
        try {
            customFields.deactivateDefinition(ctx.ds(), ctx.userId(), definitionId);
            return redirect(request, "/district/custom-fields?deactivated");
        } catch (CustomFieldException e) {
            throw new ResponseStatusException(statusOf(e), e.getMessage(), e);
        }
    }

    // ---- Rendering & helpers ----------------------------------------------------------------------------

    private String renderIndex(
            RequestCtx ctx,
            Model model,
            HttpServletRequest request,
            CreateFieldForm form,
            String error,
            String notice) {
        List<CustomFieldDefinition> definitions = customFields.listDefinitions(ctx.ds(), null, false);
        model.addAttribute("definitions", definitions);
        model.addAttribute("entityTypes", CustomFieldEntityType.values());
        model.addAttribute("fieldTypes", CustomFieldDataType.values());
        model.addAttribute("form", form);
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/district/custom-fields");
        model.addAttribute("error", error);
        model.addAttribute("notice", notice);
        return "customfields/index";
    }

    private static List<String> parseOptions(String commaOrLineSeparated, String rawJson) {
        if (rawJson != null && !rawJson.isBlank()) {
            try {
                List<String> parsed = JSON.readValue(rawJson, STRING_LIST);
                return parsed == null ? List.of() : List.copyOf(parsed);
            } catch (RuntimeException e) {
                throw new CustomFieldException(
                        CustomFieldException.Kind.INVALID,
                        "optionsJson must be a JSON array of option strings.",
                        e);
            }
        }
        if (commaOrLineSeparated == null || commaOrLineSeparated.isBlank()) {
            return List.of();
        }
        List<String> items = new ArrayList<>();
        for (String piece : commaOrLineSeparated.split("[,\r\n]+")) {
            if (!piece.isBlank()) {
                items.add(piece.trim());
            }
        }
        return List.copyOf(items);
    }

    private static int parseSortOrder(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new CustomFieldException(CustomFieldException.Kind.INVALID, "Sort order must be an integer.");
        }
    }

    private static String notice(HttpServletRequest request) {
        if (request.getParameter("created") != null) {
            return "The custom field was created.";
        }
        if (request.getParameter("deactivated") != null) {
            return "The custom field was deactivated.";
        }
        return null;
    }

    private static String redirect(HttpServletRequest request, String path) {
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:" + path;
    }

    private record RequestCtx(long userId, TenantDescriptor tenant, DataSource ds) {}

    private RequestCtx requireAdmin(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Vary", "Cookie");
        if (!(request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        if (!customFields.isDistrictAdmin(ds, id.longValue())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return new RequestCtx(id.longValue(), tenant, ds);
    }

    private static HttpStatus statusOf(CustomFieldException e) {
        return switch (e.kind()) {
            case FORBIDDEN -> HttpStatus.FORBIDDEN;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case INVALID -> HttpStatus.BAD_REQUEST;
            case DUPLICATE -> HttpStatus.CONFLICT;
        };
    }
}
