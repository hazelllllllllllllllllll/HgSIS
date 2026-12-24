@import org.hydrogen.web.security.AdminImpersonationController.ImpersonationPage
@param ImpersonationPage page
@template.layout.district_admin_shell(
    pageTitle = "View As (Impersonation)",
    districtName = page.districtName(),
    schoolName = "District administration",
    privacyBlurred = page.privacyBlurred(),
    currentPath = "/district/impersonate",
    activeModule = "District Settings",
    activeSection = "impersonate",
    heading = "View As (Impersonation)",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.eligibleUsers().size()}</b> eligible users</span>`,
    extraCss = "/css/students.css",
    main = @`
        <p class="b3c-note b3c-note--lead">
            Temporarily view Hydrogen SIS as an eligible staff member, family member, or student to verify permissions and troubleshoot issues.
            Every session has a 60-minute hard limit and records both identities in the FERPA access log.
            District administrators, users with impersonation privileges, and sealed Tier-3B compartment holders cannot be impersonated.
        </p>

        @if (page.error() != null)
            <p class="sx-problems" role="alert">${page.error()}</p>
        @endif
        @if (page.notice() != null)
            <p class="sx-notice" role="status">${page.notice()}</p>
        @endif

        @if (page.activeImpersonation() != null)
            !{var active = page.activeImpersonation();}
            <section class="b3c-box imp-active-card" aria-labelledby="imp-active-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="imp-active-title">Active impersonation session</h2>
                    <span class="b3c-box__meta">Expires <span class="b3c-num">${page.activeExpiresAtText()}</span></span>
                </div>
                <p class="imp-active-card__summary">
                    Currently viewing as <strong>${active.effectiveUser().displayName()}</strong> (${active.targetRoleSummary()})
                    as <strong>${active.realDisplayName()}</strong>. Reason: ${active.reason()}
                </p>
                <form method="post" action="/district/impersonate/stop">
                    @template.layout.csrf()
                    <button type="submit" class="app-button app-button--main">
                        @template.layout.icon(name = "stop")
                        Stop viewing as ${active.effectiveUser().displayName()}
                    </button>
                </form>
            </section>
        @else
            <section class="b3c-box" aria-labelledby="imp-picker-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="imp-picker-title">Start a View As session</h2>
                    <span class="b3c-box__meta">60-minute limit · Shortcut: Ctrl+Shift+U</span>
                </div>

                <form class="imp-search" method="get" action="/district/impersonate" role="search">
                    <div class="imp-search__field">
                        <label for="imp-search">Search eligible users by name or email</label>
                        <input id="imp-search" name="q" type="search" value="${page.query()}" placeholder="Search name or email" autocomplete="off">
                    </div>
                    <div class="imp-search__actions">
                        <button type="submit" class="app-button app-button--standard">
                            @template.layout.icon(name = "search")
                            Filter
                        </button>
                        @if (!page.query().isBlank())
                            <a class="app-button app-button--text" href="/district/impersonate">Clear</a>
                        @endif
                    </div>
                </form>

                @if (page.eligibleUsers().isEmpty())
                    <p class="b3c-box__empty">We couldn't find any eligible people matching that search. Try a different name or email.</p>
                @else
                    <form class="imp-start-form" method="post" action="/district/impersonate/start">
                        @template.layout.csrf()
                        <input type="hidden" name="q" value="${page.query()}">

                        <div class="imp-reason">
                            <label for="imp-reason">Audit reason (required, 5 to 300 characters)</label>
                            <input id="imp-reason"
                                   name="reason"
                                   type="text"
                                   required
                                   minlength="5"
                                   maxlength="300"
                                   value="${page.reasonInput()}"
                                   placeholder="Example: Verify teacher gradebook permissions for support ticket #412">
                        </div>

                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide imp-users-table" data-no-row-select>
                                <caption class="b3c-sr-only">Eligible users for View As impersonation</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Select</th>
                                        <th scope="col">User</th>
                                        <th scope="col">Email</th>
                                        <th scope="col">Roles</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var user : page.eligibleUsers())
                                        !{boolean checked = page.selectedTargetUserId() != null && page.selectedTargetUserId().longValue() == user.userId();}
                                        !{String radioId = "imp-user-" + user.userId();}
                                        <tr>
                                            <td class="imp-users-table__select">
                                                <input id="${radioId}"
                                                       class="app-check__input imp-user-radio"
                                                       type="radio"
                                                       name="targetUserId"
                                                       value="${user.userId()}"
                                                       required
                                                       checked="${checked}">
                                            </td>
                                            <th scope="row">
                                                <label class="imp-user-label" for="${radioId}">${user.displayName()}</label>
                                            </th>
                                            <td>${user.email()}</td>
                                            <td>
                                                <div class="imp-roles">
                                                    @if (user.roleLabels().isEmpty())
                                                        <span class="b3c-chip">No active roles</span>
                                                    @else
                                                        @for (var roleLabel : user.roleLabels())
                                                            <span class="b3c-chip">${roleLabel}</span>
                                                        @endfor
                                                    @endif
                                                </div>
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>

                        <div class="imp-start-form__actions">
                            <button type="submit" class="app-button app-button--main">
                                @template.layout.icon(name = "visibility")
                                Start viewing as selected user
                            </button>
                        </div>
                    </form>
                @endif
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="imp-audit-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="imp-audit-title">Recent impersonation audit log</h2>
                <span class="b3c-box__meta">Append-only FERPA ledger</span>
            </div>
            @if (page.recentSessions().isEmpty())
                <p class="b3c-box__empty">No impersonation sessions have been logged in this district yet.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide" data-no-row-select>
                        <caption class="b3c-sr-only">Recent impersonation sessions audit log</caption>
                        <thead>
                            <tr>
                                <th scope="col">Started</th>
                                <th scope="col">Administrator</th>
                                <th scope="col">Viewed As</th>
                                <th scope="col">Reason</th>
                                <th scope="col">Status</th>
                                <th scope="col">Ended</th>
                                <th scope="col">IP Address</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var row : page.recentSessions())
                                <tr>
                                    <td class="b3c-num">${row.startedAtText()}</td>
                                    <td>
                                        <span class="imp-actor-name">${row.actorName()}</span>
                                        <span class="imp-actor-email">${row.actorEmail()}</span>
                                    </td>
                                    <td>
                                        <span class="imp-actor-name">${row.targetName()}</span>
                                        <span class="imp-actor-email">${row.targetEmail()}</span>
                                    </td>
                                    <td>${row.reason()}</td>
                                    <td>
                                        <span class="imp-status imp-status--${row.statusTone()}">${row.statusLabel()}</span>
                                    </td>
                                    <td class="b3c-num">${row.endedAtText()}</td>
                                    <td class="b3c-num">${row.ipAddress()}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>
    `
)
