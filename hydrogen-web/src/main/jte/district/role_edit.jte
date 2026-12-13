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
@template.layout.b3c_shell(
    pageTitle = role.name(),
    districtName = districtName,
    schoolName = "District administration",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Roles",
    stepper = @`<a class="b3c-step" href="/district/roles">‹ All roles</a>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/district/roles">Roles and permissions</a></li>
            <li><span class="b3c-tree-item is-active" aria-current="page">${role.name()}</span></li>
        </ul>
    `,
    main = @`
        <h1 class="b3c-name">${role.name()}</h1>
        <p class="b3c-ids">@if (role.builtIn())Built-in role@if (role.edited()), edited@endif@else Custom role@endif · ${role.assignableBy().label()} · ${role.scopeRule().label()}</p>
        @if (role.description() != null)
            <p class="b3c-note">${role.description()}</p>
        @endif
        @if (error != null)
            <p class="b3c-flag b3c-flag-warn" role="alert">${error}</p>
        @endif
        @if (notice != null)
            <p class="b3c-flag" role="status">${notice}</p>
        @endif

        <div class="b3c-sec-head"><span>Reach and permissions</span><span class="b3c-sec-meta">${chosenPermissions.size()} of ${catalog.all().size()} permissions</span></div>
        <form method="post" action="/district/roles/${role.id()}/permissions">
            @template.layout.csrf()
            <input type="hidden" name="rowVersion" value="${role.rowVersionHex()}">
            <p>
                <label for="role-reach">Reach</label>
                <select id="role-reach" name="reach" disabled="${!mayEdit || districtAdminRole}">
                    @for (var reach : reaches)
                        <option value="${reach.dbValue()}" selected="${reach.dbValue().equals(chosenReach)}">${reach.label()}</option>
                    @endfor
                </select>
                @if (districtAdminRole)
                    <input type="hidden" name="reach" value="${role.reach().dbValue()}">
                @endif
            </p>
            @for (var area : catalog.byArea().entrySet())
                <fieldset>
                    <legend>${area.getKey()}</legend>
                    @for (PermissionDef permission : area.getValue())
                        <label><input type="checkbox" name="permissions" value="${permission.key()}" checked="${chosenPermissions.contains(permission.key())}" disabled="${!mayEdit}"> ${permission.label()}@if (permission.sensitive()) <span class="b3c-flag b3c-flag-warn">Sensitive</span>@endif@if (districtAdminRole && lockedKeys.contains(permission.key())) <span class="b3c-flag">Always on</span>@endif</label><br>
                    @endfor
                </fieldset>
            @endfor
            @if (mayEdit)
                <button type="submit" class="b3c-primary">Save role</button>
            @else
                <p class="b3c-note">You can see this role, but not change it.</p>
            @endif
        </form>

        <div class="b3c-sec-head"><span>People with this role</span><span class="b3c-sec-meta">${assignments.size()}</span></div>
        @if (assignments.isEmpty())
            <p class="b3c-note">No one has this role yet.</p>
        @else
            <table class="b3c-table">
                <caption class="b3c-sr-only">People with this role</caption>
                <thead><tr><th scope="col">Person</th><th scope="col">Where</th><th scope="col">Source</th><th scope="col"><span class="b3c-sr-only">Action</span></th></tr></thead>
                <tbody>
                    @for (RoleAssignment assignment : assignments)
                        <tr>
                            <th scope="row"><span data-pii-blur>${assignment.userName()}</span> <span class="b3c-note" data-pii-blur>${assignment.userEmail()}</span></th>
                            <td>@if (assignment.schoolName() != null)${assignment.schoolName()}@else District-wide@endif</td>
                            <td>@if (assignment.fromSync())From the roster provider@else Given here@endif</td>
                            <td>
                                @if (!assignment.fromSync())
                                    <form method="post" action="/district/role-assignments/${assignment.id()}/end">
                                        @template.layout.csrf()
                                        <input type="hidden" name="roleId" value="${role.id()}">
                                        <button type="submit" class="b3c-tool">End</button>
                                    </form>
                                @endif
                            </td>
                        </tr>
                    @endfor
                </tbody>
            </table>
        @endif

        <div class="b3c-sec-head" id="give-role"><span>Give this role</span><span class="b3c-sec-meta">By email address</span></div>
        <form method="post" action="/district/role-assignments">
            @template.layout.csrf()
            <input type="hidden" name="roleId" value="${role.id()}">
            <table class="b3c-table">
                <tbody>
                    <tr><th scope="row"><label for="give-email">Email address</label></th><td><input id="give-email" name="email" type="email" required></td></tr>
                    <tr><th scope="row"><label for="give-school">Where</label></th><td>
                        <select id="give-school" name="schoolId">
                            <option value="">District-wide</option>
                            @for (SchoolRef school : schools)
                                <option value="${school.id()}">${school.name()}</option>
                            @endfor
                        </select></td></tr>
                </tbody>
            </table>
            <button type="submit" class="b3c-primary">Give role</button>
        </form>
    `,
    rail = @`
        <a class="b3c-primary" href="#give-role">Give this role</a>
        <h2 class="b3c-act-head">Roles</h2>
        <ul class="b3c-act-list">
            <li><a class="b3c-act-link" href="/district/roles">All roles</a></li>
        </ul>
    `
)
