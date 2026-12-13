@import java.util.List
@import java.util.Set
@import org.hydrogen.domain.roles.AssignableBy
@import org.hydrogen.domain.roles.PermissionCatalog
@import org.hydrogen.domain.roles.PermissionDef
@import org.hydrogen.domain.roles.RoleReach
@import org.hydrogen.domain.roles.RoleSummary
@import org.hydrogen.domain.roles.ScopeRule
@import org.hydrogen.web.district.RolesController.CreateForm
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<RoleSummary> roles
@param PermissionCatalog catalog
@param RoleReach[] reaches
@param ScopeRule[] scopeRules
@param AssignableBy[] assignableByOptions
@param CreateForm form
@param boolean mayEdit
@param String error
@param String notice
@template.layout.b3c_shell(
    pageTitle = "Roles and permissions",
    districtName = districtName,
    schoolName = "District administration",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Roles",
    stepper = @`<span class="b3c-list-meta"><b>${roles.size()}</b> roles</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><span class="b3c-tree-item is-active" aria-current="page">Roles and permissions</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Modules</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Sign-in settings</span></li>
        </ul>
    `,
    main = @`
        <h1 class="b3c-name">Roles and permissions</h1>
        @if (error != null)
            <p class="b3c-flag b3c-flag-warn" role="alert">${error}</p>
        @endif
        @if (notice != null)
            <p class="b3c-flag" role="status">${notice}</p>
        @endif
        <div class="b3c-sec-head"><span>@template.layout.icon(name = "admin_panel_settings")Roles</span><span class="b3c-sec-meta">${districtName}</span></div>
        <table class="b3c-table">
            <caption class="b3c-sr-only">Roles in this district</caption>
            <thead>
                <tr><th scope="col">Role</th><th scope="col">Kind</th><th scope="col">Reach</th><th scope="col">Who can give it</th><th scope="col">Permissions</th><th scope="col">People</th></tr>
            </thead>
            <tbody>
                @for (var summary : roles)
                    !{var role = summary.role();}
                    <tr>
                        <th scope="row"><a href="/district/roles/${role.id()}/edit">${role.name()}</a></th>
                        <td>@if (role.builtIn())Built in@if (role.edited()), edited@endif@else Custom@endif</td>
                        <td>${role.reach().label()}</td>
                        <td>${role.assignableBy().label()}</td>
                        <td class="b3c-num">${role.permissions().size()}</td>
                        <td class="b3c-num">${summary.assigneeCount()}</td>
                    </tr>
                @endfor
            </tbody>
        </table>
        @if (mayEdit)
            <div class="b3c-sec-head" id="new-role"><span>@template.layout.icon(name = "add")New role</span><span class="b3c-sec-meta">Starts with the permissions you tick</span></div>
            <form method="post" action="/district/roles">
                @template.layout.csrf()
                <table class="b3c-table">
                    <tbody>
                        <tr><th scope="row"><label for="role-name">Name</label></th><td><input id="role-name" name="name" type="text" maxlength="100" required value="${form.name()}"></td></tr>
                        <tr><th scope="row"><label for="role-description">Description</label></th><td><input id="role-description" name="description" type="text" maxlength="1000" value="${form.description()}"></td></tr>
                        <tr><th scope="row"><label for="role-reach">Reach</label></th><td>
                            <select id="role-reach" name="reach">
                                @for (var reach : reaches)
                                    <option value="${reach.dbValue()}" selected="${reach.dbValue().equals(form.reach())}">${reach.label()}</option>
                                @endfor
                            </select></td></tr>
                        <tr><th scope="row"><label for="role-scope">Where it can be given</label></th><td>
                            <select id="role-scope" name="scopeRule">
                                @for (var rule : scopeRules)
                                    <option value="${rule.dbValue()}" selected="${rule.dbValue().equals(form.scopeRule())}">${rule.label()}</option>
                                @endfor
                            </select></td></tr>
                        <tr><th scope="row"><label for="role-by">Who can give it</label></th><td>
                            <select id="role-by" name="assignableBy">
                                @for (var by : assignableByOptions)
                                    <option value="${by.dbValue()}" selected="${by.dbValue().equals(form.assignableBy())}">${by.label()}</option>
                                @endfor
                            </select></td></tr>
                    </tbody>
                </table>
                @for (var area : catalog.byArea().entrySet())
                    <fieldset>
                        <legend>${area.getKey()}</legend>
                        @for (PermissionDef permission : area.getValue())
                            <label><input type="checkbox" name="permissions" value="${permission.key()}" checked="${form.permissions().contains(permission.key())}"> ${permission.label()}@if (permission.sensitive()) <span class="b3c-flag b3c-flag-warn">Sensitive</span>@endif</label><br>
                        @endfor
                    </fieldset>
                @endfor
                <button type="submit" class="b3c-primary">Create role</button>
            </form>
        @endif
    `,
    rail = @`
        @if (mayEdit)
            <a class="b3c-primary" href="#new-role">New role</a>
        @endif
        <h2 class="b3c-act-head">About reach</h2>
        <p class="b3c-note">Reach says which students a role covers, at the schools where it is given. A role can only give away what its giver holds.</p>
    `
)
