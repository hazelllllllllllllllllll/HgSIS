@import java.util.List
@import java.util.Set
@import org.hydrogen.domain.roles.PermissionCatalog
@import org.hydrogen.domain.roles.PermissionDef
@import org.hydrogen.domain.roles.Role
@import org.hydrogen.domain.roles.RoleAssignment
@import org.hydrogen.domain.roles.RoleReach
@import org.hydrogen.domain.roles.SchoolRef
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Role role
@param PermissionCatalog catalog
@param RoleReach[] reaches
@param String chosenReach
@param Set<String> chosenPermissions
@param List<RoleAssignment> assignments
@param List<SchoolRef> schools
@param boolean mayEdit
@param boolean districtAdminRole
@param Set<String> lockedKeys
@param String error
@param String notice
@template.layout.district_admin_shell(
    pageTitle = role.name(),
    districtName = districtName,
    schoolName = "District administration",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Roles",
    activeSection = "roles",
    stepper = @`<a class="b3c-step" href="/district/roles">‹ All roles</a>`,
    heading = role.name(),
    extraCss = "/css/students.css",
    main = @`
        <p class="b3c-ids b3c-ids--lead"><span>@if (role.builtIn())<span class="b3c-chip">System@if (role.edited()), edited@endif</span>@else Custom role@endif</span><span>${role.assignableBy().label()}</span><span>${role.scopeRule().label()}</span></p>
        @if (role.description() != null)
            <p class="b3c-note">${role.description()}</p>
        @endif
        @if (error != null)
            <p class="sx-problems" role="alert">${error}</p>
        @endif
        @if (notice != null)
            <p class="sx-notice" role="status">${notice}</p>
        @endif

        <form method="post" action="/district/roles/${role.id()}/permissions">
            @template.layout.csrf()
            <input type="hidden" name="rowVersion" value="${role.rowVersionHex()}">
            <section class="b3c-box" aria-labelledby="perms-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="perms-title">Student access &amp; permissions</h2><span class="b3c-box__meta"><span class="b3c-num">${chosenPermissions.size()}</span> of <span class="b3c-num">${catalog.all().size()}</span> permissions</span></div>
                <div class="sx-form">
                    <div class="sx-field">
                        <label for="role-reach">Student Access</label>
                        <select id="role-reach" name="reach" disabled="${!mayEdit || districtAdminRole}">
                            @for (var reach : reaches)
                                <option value="${reach.dbValue()}" selected="${reach.dbValue().equals(chosenReach)}">${reach.label()}</option>
                            @endfor
                        </select>
                        @if (districtAdminRole)
                            <input type="hidden" name="reach" value="${role.reach().dbValue()}">
                        @endif
                    </div>
                </div>
                <div class="b3c-perms">
                    @for (var area : catalog.byArea().entrySet())
                        <fieldset>
                            <legend>${area.getKey()}</legend>
                            @for (PermissionDef permission : area.getValue())
                                <label><input type="checkbox" class="app-check__input" name="permissions" value="${permission.key()}" checked="${chosenPermissions.contains(permission.key())}" disabled="${!mayEdit}"> ${permission.label()}@if (permission.sensitive()) <span class="b3c-chip b3c-chip--warn">Sensitive</span>@endif@if (districtAdminRole && lockedKeys.contains(permission.key())) <span class="b3c-chip">Always on</span>@endif</label>
                            @endfor
                        </fieldset>
                    @endfor
                </div>
                @if (mayEdit)
                    <div class="sx-actions">
                        <button type="submit" class="app-button app-button--main">Save role</button>
                    </div>
                @else
                    <p class="b3c-note">You can see this role, but not change it.</p>
                @endif
            </section>
        </form>

        <section class="b3c-box b3c-box--flush" aria-labelledby="people-title">
            <div class="b3c-box__head"><h2 class="b3c-box__title" id="people-title">People with this role</h2><span class="b3c-box__meta b3c-num">${assignments.size()}</span></div>
            @if (assignments.isEmpty())
                <p class="b3c-box__empty">No one has this role yet.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">People with this role</caption>
                        <thead><tr><th scope="col">Person</th><th scope="col">Where</th><th scope="col">Source</th><th scope="col"><span class="b3c-sr-only">Action</span></th></tr></thead>
                        <tbody>
                            @for (RoleAssignment assignment : assignments)
                                <tr>
                                    <th scope="row"><span data-pii-blur>${assignment.userName()}</span> <span class="b3c-quiet" data-pii-blur>${assignment.userEmail()}</span></th>
                                    <td>@if (assignment.schoolName() != null)${assignment.schoolName()}@else District-wide@endif</td>
                                    <td>@if (assignment.fromSync())From the roster provider@else Given here@endif</td>
                                    <td class="b3c-table-wide__actions">
                                        @if (!assignment.fromSync())
                                            <form method="post" action="/district/role-assignments/${assignment.id()}/end" class="sx-inline">
                                                @template.layout.csrf()
                                                <input type="hidden" name="roleId" value="${role.id()}">
                                                <button type="submit" class="app-button app-button--standard app-button--danger">End</button>
                                            </form>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <section class="b3c-box" id="give-role" aria-labelledby="give-title">
            <div class="b3c-box__head"><h2 class="b3c-box__title" id="give-title">Give this role</h2><span class="b3c-box__meta">By email address</span></div>
            <form method="post" action="/district/role-assignments">
                @template.layout.csrf()
                <input type="hidden" name="roleId" value="${role.id()}">
                <div class="sx-form">
                    <div class="sx-field">
                        <label for="give-email">Email address</label>
                        <input id="give-email" name="email" type="email" required>
                    </div>
                    <div class="sx-field">
                        <label for="give-school">Where</label>
                        <select id="give-school" name="schoolId">
                            <option value="">District-wide</option>
                            @for (SchoolRef school : schools)
                                <option value="${school.id()}">${school.name()}</option>
                            @endfor
                        </select>
                    </div>
                </div>
                <div class="sx-actions">
                    <button type="submit" class="app-button app-button--main">Give role</button>
                </div>
            </form>
        </section>
    `
)
