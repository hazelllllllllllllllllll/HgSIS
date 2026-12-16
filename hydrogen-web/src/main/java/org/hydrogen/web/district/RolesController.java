package org.hydrogen.web.district;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.roles.AssignableBy;
import org.hydrogen.domain.roles.PermissionCatalog;
import org.hydrogen.domain.roles.Role;
import org.hydrogen.domain.roles.RoleException;
import org.hydrogen.domain.roles.RoleReach;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.domain.roles.RowVersions;
import org.hydrogen.domain.roles.ScopeRule;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.UiShellCache;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;

/**
 * District role administration: the role list, the role editor, and giving roles to people.
 *
 * <ul>
 *   <li>{@code GET /district/roles}, {@code POST /district/roles}: list roles, create a custom role;
 *   <li>{@code GET /district/roles/{id}/edit}, {@code POST /district/roles/{id}/permissions}: one role's
 *       reach and permissions;
 *   <li>{@code POST /district/role-assignments}, {@code POST /district/role-assignments/{id}/end}: give a role
 *       to a person by email, and end an assignment.
 * </ul>
 *
 * <p>The signed-in person comes only from the request attribute sign-in sets
 * ({@link AccessLogInterceptor#USER_ID_ATTRIBUTE}); with none the answer is 401. The pages need a role that
 * can edit roles or manage staff (403 otherwise), and every change is checked again by {@link RoleService},
 * whose refusals are shown on the page they came from, with the matching status.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("District role administration")
public class RolesController {

    private final RoleService roles;
    private final TenantPoolManager pools;
    private final UiShellCache shellCache;

    public RolesController(RoleService roles, TenantPoolManager pools) {
        this(roles, pools, null);
    }

    @Autowired
    public RolesController(
            RoleService roles,
            TenantPoolManager pools,
            ObjectProvider<UiShellCache> shellCacheProvider) {
        this.roles = roles;
        this.pools = pools;
        this.shellCache = shellCacheProvider != null ? shellCacheProvider.getIfAvailable() : null;
    }

    // ---- list and create --------------------------------------------------------------------------------

    @GetMapping("/roles")
    public String rolesShortcut() {
        return "redirect:/district/roles";
    }

    @GetMapping("/district/roles")
    public String index(
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = context(request, response);
        return renderIndex(ctx, model, request, CreateForm.EMPTY, null, notice(request));
    }

    @PostMapping("/district/roles")
    public String create(
            @RequestParam(name = "name", defaultValue = "") String name,
            @RequestParam(name = "description", defaultValue = "") String description,
            @RequestParam(name = "reach", defaultValue = "none") String reach,
            @RequestParam(name = "assignableBy", defaultValue = "district_admins") String assignableBy,
            @RequestParam(name = "scopeRule", defaultValue = "either") String scopeRule,
            @RequestParam(name = "permissions", required = false) List<String> permissions,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = context(request, response);
        Set<String> chosen = permissions == null ? Set.of() : new LinkedHashSet<>(permissions);
        try {
            Role role = roles.createRole(ctx.ds(), ctx.userId(), new RoleService.NewRole(
                    name, description, parseReach(reach), parseScopeRule(scopeRule), parseAssignableBy(assignableBy),
                    chosen));
            evictDistrictNavigationCache(ctx);
            return redirect(request, "/district/roles/" + role.id() + "/edit?created");
        } catch (RoleException e) {
            response.setStatus(statusOf(e).value());
            return renderIndex(ctx, model, request,
                    new CreateForm(name, description, reach, assignableBy, scopeRule, chosen), e.getMessage(), null);
        }
    }

    // ---- one role ------------------------------------------------------------------------------------------

    @GetMapping("/district/roles/{id}/edit")
    public String edit(
            @PathVariable("id") long id, HttpServletRequest request, HttpServletResponse response, Model model) {
        Context ctx = context(request, response);
        Role role = roles.findRole(ctx.ds(), id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return renderEdit(ctx, model, request, role, role.reach().dbValue(), role.permissions(), null, notice(request));
    }

    @PostMapping("/district/roles/{id}/permissions")
    public String savePermissions(
            @PathVariable("id") long id,
            @RequestParam(name = "reach", defaultValue = "none") String reach,
            @RequestParam(name = "permissions", required = false) List<String> permissions,
            @RequestParam(name = "rowVersion", required = false) String rowVersion,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = context(request, response);
        Role role = roles.findRole(ctx.ds(), id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        Set<String> chosen = permissions == null ? Set.of() : new LinkedHashSet<>(permissions);
        try {
            byte[] version;
            if (rowVersion == null || rowVersion.isBlank()) {
                throw new RoleException(RoleException.Kind.INVALID, "The page's version marker is missing. Reload it.");
            }
            try {
                version = RowVersions.fromHex(rowVersion);
            } catch (IllegalArgumentException e) {
                throw new RoleException(RoleException.Kind.INVALID, "The page's version marker is not valid. Reload it.");
            }
            roles.updateRole(ctx.ds(), ctx.userId(), id, parseReach(reach), chosen, version);
            evictDistrictNavigationCache(ctx);
            return redirect(request, "/district/roles/" + id + "/edit?saved");
        } catch (RoleException e) {
            response.setStatus(statusOf(e).value());
            return renderEdit(ctx, model, request, role, reach, chosen, e.getMessage(), null);
        }
    }

    // ---- assignments -------------------------------------------------------------------------------------------

    @PostMapping("/district/role-assignments")
    public String assign(
            @RequestParam(name = "email", defaultValue = "") String email,
            @RequestParam(name = "roleId", required = false) String roleIdText,
            @RequestParam(name = "schoolId", required = false) String schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = context(request, response);
        long roleId = parseId(roleIdText);
        Role role = roles.findRole(ctx.ds(), roleId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        try {
            OptionalLong user = roles.findUserIdByEmail(ctx.ds(), email);
            if (user.isEmpty()) {
                throw new RoleException(RoleException.Kind.INVALID,
                        "No one has the email address \"" + email.trim() + "\" in this district.");
            }
            roles.assignRole(ctx.ds(), ctx.userId(), user.getAsLong(), roleId, parseSchool(schoolId));
            evictDistrictNavigationCache(ctx);
            return redirect(request, "/district/roles/" + roleId + "/edit?assigned");
        } catch (RoleException e) {
            response.setStatus(statusOf(e).value());
            return renderEdit(ctx, model, request, role, role.reach().dbValue(), role.permissions(), e.getMessage(), null);
        }
    }

    @PostMapping("/district/role-assignments/{id}/end")
    public String end(
            @PathVariable("id") long assignmentId,
            @RequestParam(name = "roleId", required = false) String roleIdText,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = context(request, response);
        long roleId = parseId(roleIdText);
        Role role = roles.findRole(ctx.ds(), roleId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        try {
            roles.endAssignment(ctx.ds(), ctx.userId(), assignmentId);
            evictDistrictNavigationCache(ctx);
            return redirect(request, "/district/roles/" + roleId + "/edit?ended");
        } catch (RoleException e) {
            response.setStatus(statusOf(e).value());
            return renderEdit(ctx, model, request, role, role.reach().dbValue(), role.permissions(), e.getMessage(), null);
        }
    }

    // ---- rendering ------------------------------------------------------------------------------------------------

    /** What the index page shows in the create form, kept when a create is refused. */
    public record CreateForm(
            String name, String description, String reach, String assignableBy, String scopeRule,
            Set<String> permissions) {
        static final CreateForm EMPTY = new CreateForm("", "", "none", "district_admins", "either", Set.of());
    }

    private String renderIndex(
            Context ctx, Model model, HttpServletRequest request, CreateForm form, String error, String notice) {
        model.addAttribute("roles", roles.summaries(ctx.ds()));
        model.addAttribute("catalog", roles.catalog(ctx.ds()));
        model.addAttribute("reaches", RoleReach.values());
        model.addAttribute("scopeRules", ScopeRule.values());
        model.addAttribute("assignableByOptions", AssignableBy.values());
        model.addAttribute("form", form);
        model.addAttribute("mayEdit", ctx.mayEdit());
        shell(model, ctx, request, "/district/roles", error, notice);
        return "district/roles_index";
    }

    private String renderEdit(
            Context ctx, Model model, HttpServletRequest request, Role role, String reach, Set<String> chosen,
            String error, String notice) {
        model.addAttribute("role", role);
        model.addAttribute("catalog", roles.catalog(ctx.ds()));
        model.addAttribute("reaches", RoleReach.values());
        model.addAttribute("chosenReach", reach);
        model.addAttribute("chosenPermissions", chosen);
        model.addAttribute("assignments", roles.assignmentsOf(ctx.ds(), role.id()));
        model.addAttribute("schools", roles.schools(ctx.ds()));
        model.addAttribute("mayEdit", ctx.mayEdit());
        model.addAttribute("districtAdminRole", role.key().equals("district_admin"));
        model.addAttribute("lockedKeys", PermissionCatalog.LOCKED_ON_DISTRICT_ADMIN);
        shell(model, ctx, request, "/district/roles/" + role.id() + "/edit", error, notice);
        return "district/role_edit";
    }

    private static void shell(
            Model model, Context ctx, HttpServletRequest request, String path, String error, String notice) {
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", path);
        model.addAttribute("error", error);
        model.addAttribute("notice", notice);
    }

    private static String notice(HttpServletRequest request) {
        if (request.getParameter("created") != null) {
            return "The role was created.";
        }
        if (request.getParameter("saved") != null) {
            return "The role was saved.";
        }
        if (request.getParameter("assigned") != null) {
            return "The role was given.";
        }
        if (request.getParameter("ended") != null) {
            return "The assignment was ended.";
        }
        return null;
    }

    /** A 303 so a refreshed page never re-posts the form. */
    private static String redirect(HttpServletRequest request, String path) {
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:" + path;
    }

    // ---- who is asking ---------------------------------------------------------------------------------------------

    private record Context(long userId, TenantDescriptor tenant, DataSource ds, boolean mayEdit) {}

    private void evictDistrictNavigationCache(Context ctx) {
        if (shellCache != null && ctx != null && ctx.tenant() != null) {
            shellCache.evictDistrictNavigation(ctx.tenant().slug());
        }
    }

    /**
     * The signed-in person and the district. 401 when nobody is signed in; 403 when the person cannot
     * administer roles at all. The response is never cached.
     */
    private Context context(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Vary", "Cookie");
        if (!(request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        if (!roles.mayAdministerRoles(ds, id.longValue())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return new Context(id.longValue(), tenant, ds, roles.mayEditRoles(ds, id.longValue()));
    }

    private static HttpStatus statusOf(RoleException e) {
        return switch (e.kind()) {
            case NOT_ALLOWED, PRIVILEGE_ESCALATION, LOCKED -> HttpStatus.FORBIDDEN;
            case SCOPE_RULE, INVALID -> HttpStatus.BAD_REQUEST;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case DUPLICATE_ASSIGNMENT, LAST_DISTRICT_ADMIN, NAME_TAKEN, STALE -> HttpStatus.CONFLICT;
        };
    }

    // ---- form values ----------------------------------------------------------------------------------------------

    private static RoleReach parseReach(String value) {
        try {
            return RoleReach.fromDb(value);
        } catch (IllegalArgumentException e) {
            throw new RoleException(RoleException.Kind.INVALID, "Choose which students the role reaches.");
        }
    }

    private static ScopeRule parseScopeRule(String value) {
        try {
            return ScopeRule.fromDb(value);
        } catch (IllegalArgumentException e) {
            throw new RoleException(RoleException.Kind.INVALID, "Choose where the role can be given.");
        }
    }

    private static AssignableBy parseAssignableBy(String value) {
        try {
            return AssignableBy.fromDb(value);
        } catch (IllegalArgumentException e) {
            throw new RoleException(RoleException.Kind.INVALID, "Choose who can give the role.");
        }
    }

    /** A required id from a form; checked after sign-in so an anonymous request is always a 401. */
    private static long parseId(String value) {
        try {
            return Long.parseLong(value == null ? "" : value.trim());
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing or invalid id");
        }
    }

    /** Blank means district-wide. */
    private static Long parseSchool(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new RoleException(RoleException.Kind.INVALID, "Choose a school or district-wide.");
        }
    }
}
