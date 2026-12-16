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
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${roles.size()}</b> roles</span>`,
    heading = "Roles and permissions",
    headerActions = @`
        @if (mayEdit)
            <a class="app-button app-button--main" href="#new-role">@template.layout.icon(name = "add")New role</a>
        @endif
    `,
    pivots = @`@template.district.roles_pivots(current = "roles")`,
    extraCss = "/css/students.css",
    main = @`
        <p class="b3c-note b3c-note--lead">Student Access controls which students a role can see within its assigned buildings or tracks. A user can only assign permissions they already hold.</p>
        @if (error != null)
            <p class="sx-problems" role="alert">${error}</p>
        @endif
        @if (notice != null)
            <p class="sx-notice" role="status">${notice}</p>
        @endif
        <section class="b3c-box b3c-box--flush" aria-labelledby="roles-title">
            <div class="b3c-box__head"><h2 class="b3c-box__title" id="roles-title">Roles</h2><span class="b3c-box__meta">${districtName}</span></div>
            @if (roles.isEmpty())
                <p class="b3c-box__empty">No roles are configured for this district.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Roles in this district</caption>
                        <thead>
                            <tr><th scope="col">Role</th><th scope="col">Type</th><th scope="col">Student Access</th><th scope="col">Assignable By</th><th scope="col" class="b3c-table-wide__num">Permissions</th><th scope="col" class="b3c-table-wide__num">People</th></tr>
                        </thead>
                        <tbody>
                            @for (var summary : roles)
                                !{var role = summary.role();}
                                <tr>
                                    <th scope="row"><a href="/district/roles/${role.id()}/edit">${role.name()}</a></th>
                                    <td>@if (role.builtIn())<span class="b3c-chip">System@if (role.edited()), edited@endif</span>@else Custom@endif</td>
                                    <td>${role.reach().label()}</td>
                                    <td>${role.assignableBy().label()}</td>
                                    <td class="b3c-table-wide__num b3c-num">${role.permissions().size()}</td>
                                    <td class="b3c-table-wide__num b3c-num">${summary.assigneeCount()}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>
        @if (mayEdit)
            <section class="b3c-box" id="new-role" aria-labelledby="new-role-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="new-role-title">New role</h2><span class="b3c-box__meta">Starts with the permissions you tick</span></div>
                <form method="post" action="/district/roles">
                    @template.layout.csrf()
                    <div class="sx-form">
                        <div class="sx-field">
                            <label for="role-name">Name</label>
                            <input id="role-name" name="name" type="text" maxlength="100" required value="${form.name()}">
                        </div>
                        <div class="sx-field">
                            <label for="role-description">Description</label>
                            <input id="role-description" name="description" type="text" maxlength="1000" value="${form.description()}">
                        </div>
                        <div class="sx-field">
                            <label for="role-reach">Student Access</label>
                            <select id="role-reach" name="reach">
                                @for (var reach : reaches)
                                    <option value="${reach.dbValue()}" selected="${reach.dbValue().equals(form.reach())}">${reach.label()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="role-scope">Where it can be given</label>
                            <select id="role-scope" name="scopeRule">
                                @for (var rule : scopeRules)
                                    <option value="${rule.dbValue()}" selected="${rule.dbValue().equals(form.scopeRule())}">${rule.label()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="role-by">Who can give it</label>
                            <select id="role-by" name="assignableBy">
                                @for (var by : assignableByOptions)
                                    <option value="${by.dbValue()}" selected="${by.dbValue().equals(form.assignableBy())}">${by.label()}</option>
                                @endfor
                            </select>
                        </div>
                    </div>
                    <div class="b3c-perms">
                        @for (var area : catalog.byArea().entrySet())
                            <fieldset>
                                <legend>${area.getKey()}</legend>
                                @for (PermissionDef permission : area.getValue())
                                    !{String permId = "perm-" + permission.key().replace('.', '-').replace('_', '-');}
                                    <div class="app-check">
                                        <input type="checkbox" id="${permId}" class="app-check__input" name="permissions" value="${permission.key()}" checked="${form.permissions().contains(permission.key())}">
                                        <label for="${permId}"><span>${permission.label()}</span>@if (permission.sensitive()) <span class="b3c-chip b3c-chip--warn">Sensitive</span>@endif</label>
                                    </div>
                                @endfor
                            </fieldset>
                        @endfor
                    </div>
                    <div class="sx-actions">
                        <button type="submit" class="app-button app-button--main">Create role</button>
                    </div>
                </form>
            </section>
        @endif
    `
)
