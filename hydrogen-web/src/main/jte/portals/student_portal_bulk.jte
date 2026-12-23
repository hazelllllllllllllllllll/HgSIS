@import org.hydrogen.web.portals.StudentPortalAccountPageModels.StudentPortalBulkPage
@import org.hydrogen.web.ui.shell.UiShellContext
@param StudentPortalBulkPage page
!{var terms = UiShellContext.terminology();}
@template.layout.district_admin_shell(
    pageTitle = "Student Portal Logins",
    districtName = page.districtName(),
    schoolName = "District administration",
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Staff",
    activeSection = "staff",
    heading = "Student portal logins",
    headerActions = @`
        <a class="app-button app-button--standard" href="/printing?tab=first-day">@template.layout.icon(name = "description")Print First Day Sheets</a>
    `,
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.enabledAccountsCount()}</b> enabled · <b class="b3c-num">${page.unprovisionedStudentsCount()}</b> unlinked</span>`,
    pivots = @`
        @template.staff.pivots(
            current = "student-portal",
            canViewStaff = page.canViewStaff(),
            canManageInvitations = page.canManageInvitations()
        )
    `,
    extraCss = "/css/staff_admin.css,/css/student_portal_onboarding.css",
    main = @`
        <div class="spo-page">
            @if (page.error() != null)
                <div class="spo-banner spo-banner--danger" role="alert">
                    <div class="spo-banner__body">
                        @template.layout.icon(name = "error")
                        <div>
                            <p class="spo-banner__title">Bulk student portal request could not be completed</p>
                            <p class="spo-banner__text">${page.error()}</p>
                        </div>
                    </div>
                </div>
            @elseif (page.notice() != null)
                <div class="spo-banner spo-banner--ok" role="status">
                    <div class="spo-banner__body">
                        @template.layout.icon(name = "check_circle")
                        <div>
                            <p class="spo-banner__title">${page.notice()}</p>
                        </div>
                    </div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Student portal onboarding summary">
                <div class="${page.unprovisionedStudentsCount() > 0 ? "spo-fig--warn" : "spo-fig--ok"}">
                    <dt>Unprovisioned active students</dt>
                    <dd class="b3c-num">${page.unprovisionedStudentsCount()}</dd>
                </div>
                <div class="spo-fig--ok">
                    <dt>Enabled student logins</dt>
                    <dd class="b3c-num">${page.enabledAccountsCount()}</dd>
                </div>
                <div>
                    <dt>Revoked accounts</dt>
                    <dd class="b3c-num">${page.revokedAccountsCount()}</dd>
                </div>
                <div class="${page.previewExecuted() && page.conflictCount() > 0 ? "spo-fig--danger" : ""}">
                    <dt>${page.previewExecuted() ? "Conflicts in preview" : "Active students"}</dt>
                    <dd class="b3c-num">${page.previewExecuted() ? page.conflictCount() : page.activeStudentsCount()}</dd>
                </div>
            </dl>

            <section class="b3c-box" aria-labelledby="spo-bulk-step1-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="spo-bulk-step1-title">@template.layout.icon(name = "badge")Step 1 · Filter students &amp; build email pattern</h2>
                    <span class="b3c-box__meta">Dry-run preview checks staff, guardian, and student uniqueness before writing any rows</span>
                </div>
                <form method="post" action="/portals/invitations/students/bulk-preview" class="spo-form-grid">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="spo-b-school">School</label>
                        <select class="app-field__select" id="spo-b-school" name="schoolId">
                            <option value="" selected="${page.schoolIdFilter() == null}">All accessible buildings</option>
                            @for (var s : page.schools())
                                <option value="${s.id()}" selected="${page.schoolIdFilter() != null && page.schoolIdFilter().longValue() == s.id()}">${s.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="spo-b-grade">Grade level (optional)</label>
                        <input class="app-field__input"
                               id="spo-b-grade"
                               name="gradeLevel"
                               type="text"
                               value="${page.gradeFilter()}"
                               placeholder="Leave blank for all grades (e.g., 09)"
                               maxlength="10"
                               autocomplete="off">
                    </div>
                    <div class="app-field spo-form-grid__full">
                        <label class="app-field__label" for="spo-b-pattern">Email pattern</label>
                        <input class="app-field__input app-code"
                               id="spo-b-pattern"
                               name="emailPattern"
                               type="text"
                               value="${page.emailPattern()}"
                               placeholder="{sis_id}@students.district.org"
                               required
                               maxlength="240"
                               autocomplete="off">
                        <div class="spo-token-list">
                            <span>Tokens:</span>
                            <code class="app-code">{sis_id}</code>
                            <code class="app-code">{first}</code>
                            <code class="app-code">{last}</code>
                            <code class="app-code">{first_initial}</code>
                            <code class="app-code">{grad_year}</code>
                        </div>
                        <p class="spo-field-hint">Sample output: <code class="app-code">${page.sampleEmailOutput()}</code></p>
                    </div>
                    <div class="app-field spo-form-grid__full">
                        <label class="app-field__label" for="spo-b-overrides">Explicit overrides (optional, one <code class="app-code">sis_id,email</code> per line)</label>
                        <textarea class="app-field__input app-code spo-textarea"
                                  id="spo-b-overrides"
                                  name="overridesText"
                                  placeholder="A-1001,maya.custom@students.district.org">${page.overridesText()}</textarea>
                    </div>
                    <div class="app-check spo-form-grid__full">
                        <input id="spo-b-welcome"
                               class="app-check__input"
                               type="checkbox"
                               name="sendWelcomeEmail"
                               value="true"
                               checked="${page.sendWelcomeEmail() && page.smtpConfigured()}"
                               disabled="${!page.smtpConfigured()}">
                        <label for="spo-b-welcome">Send welcome email to newly provisioned students</label>
                        @if (!page.smtpConfigured())
                            <p class="spo-field-hint">Email relay is not configured; accounts will be provisioned without sending email.</p>
                        @endif
                    </div>
                    <div class="spo-form-actions">
                        <a class="app-button app-button--text" href="/portals/invitations/students">Reset</a>
                        <button type="submit" class="app-button app-button--main">
                            @template.layout.icon(name = "fact_check")Preview batch
                        </button>
                    </div>
                </form>
            </section>

            @if (page.previewExecuted())
                <section class="b3c-box b3c-box--flush" aria-labelledby="spo-bulk-step2-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="spo-bulk-step2-title">@template.layout.icon(name = "fact_check")Step 2 · Dry-run preview</h2>
                        <span class="b3c-box__meta b3c-num">${page.totalMatched()} matched (up to 500 per batch)</span>
                    </div>
                    <div class="spo-summary-bar">
                        <div class="spo-summary-bar__chips">
                            <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check_circle")<span class="b3c-num">${page.readyCount()}</span> Ready</span>
                            <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "how_to_reg")<span class="b3c-num">${page.alreadyEnabledCount()}</span> Already linked</span>
                            <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "error")<span class="b3c-num">${page.conflictCount()}</span> Conflict</span>
                            @if (page.invalidCount() > 0)
                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "warning")<span class="b3c-num">${page.invalidCount()}</span> Invalid</span>
                            @endif
                        </div>
                        <form method="post" action="/portals/invitations/students/bulk-provision" class="spo-inline-form">
                            @template.layout.csrf()
                            <input type="hidden" name="schoolId" value="${page.schoolIdParam()}">
                            <input type="hidden" name="gradeLevel" value="${page.gradeFilter()}">
                            <input type="hidden" name="emailPattern" value="${page.emailPattern()}">
                            <input type="hidden" name="overridesText" value="${page.overridesText()}">
                            @if (page.sendWelcomeEmail() && page.smtpConfigured())
                                <input type="hidden" name="sendWelcomeEmail" value="true">
                            @endif
                            <button type="submit" class="app-button app-button--main" disabled="${page.readyCount() == 0}">
                                @template.layout.icon(name = "group_add")Provision batch (${page.readyCount()} ready)
                            </button>
                        </form>
                    </div>

                    @if (page.previewRows().isEmpty())
                        <p class="b3c-box__empty">No active students matched the selected school and grade filter.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Bulk student portal dry-run preview table">
                            <table class="b3c-table-wide spo-stack">
                                <caption class="b3c-sr-only">Dry-run student portal provisioning preview</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Student</th>
                                        <th scope="col">${terms.localIdLabel()}</th>
                                        <th scope="col">${terms.buildingSingular()} &amp; grade</th>
                                        <th scope="col">Proposed email</th>
                                        <th scope="col">Status</th>
                                        <th scope="col">Action</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var row : page.previewRows())
                                        <tr class="${row.conflict() ? "spo-row--conflict" : ""}">
                                            <th scope="row" data-label="Student"><span data-pii-blur>${row.displayName()}</span></th>
                                            <td class="b3c-num" data-label="${terms.localIdLabel()}"><code class="app-code" data-pii-blur>${row.sisId()}</code></td>
                                            <td data-label="${terms.buildingSingular()} &amp; grade">${row.schoolAndGrade()}</td>
                                            <td data-label="Proposed email"><code class="app-code" data-pii-blur>${row.proposedEmail()}</code></td>
                                            <td data-label="Status">
                                                <span class="${row.chipClass()}">@template.layout.icon(name = row.chipIcon())${row.chipLabel()}</span>
                                                @if (!row.detailText().isEmpty() && !"Ready to provision.".equals(row.detailText()) && !"Already enabled.".equals(row.detailText()))
                                                    <div class="b3c-quiet">${row.detailText()}</div>
                                                @endif
                                            </td>
                                            <td class="b3c-table-wide__actions" data-label="Action">
                                                <a class="app-button app-button--text" href="/students/${row.studentId()}/portal-access">Manage</a>
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="spo-recent-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="spo-recent-title">Recent student portal accounts</h2>
                    <span class="b3c-box__meta b3c-num">${page.recentAccounts().size()} shown</span>
                </div>
                @if (page.recentAccounts().isEmpty())
                    <p class="b3c-box__empty">No student portal accounts have been provisioned yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Recent student portal accounts table">
                        <table class="b3c-table-wide spo-stack">
                            <caption class="b3c-sr-only">Recent student portal accounts and sign-in status</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">${terms.localIdLabel()}</th>
                                    <th scope="col">${terms.buildingSingular()} &amp; grade</th>
                                    <th scope="col">Login email</th>
                                    <th scope="col">Sign-in</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Last sign-in</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var acc : page.recentAccounts())
                                    <tr>
                                        <th scope="row" data-label="Student"><span data-pii-blur>${acc.displayName()}</span></th>
                                        <td class="b3c-num" data-label="${terms.localIdLabel()}"><code class="app-code" data-pii-blur>${acc.sisId()}</code></td>
                                        <td data-label="${terms.buildingSingular()} &amp; grade">${acc.schoolAndGrade()}</td>
                                        <td data-label="Login email"><code class="app-code" data-pii-blur>${acc.email()}</code></td>
                                        <td data-label="Sign-in"><span class="b3c-chip b3c-chip--info">${acc.authModeLabel()}</span></td>
                                        <td data-label="Status">
                                            <span class="${acc.statusChipClass()}">@template.layout.icon(name = acc.statusIcon())${acc.statusLabel()}</span>
                                        </td>
                                        <td class="b3c-num" data-label="Last sign-in">
                                            @if (acc.lastSignInText() != null)
                                                ${acc.lastSignInText()}
                                            @else
                                                <span class="b3c-quiet">Never</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <a class="app-button app-button--text" href="/students/${acc.studentId()}/portal-access">Manage</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        </div>
    `
)
