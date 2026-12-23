@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsModels.ComplianceDashboardSummary
@import org.hydrogen.domain.sped.SpecialProgramsModels.ComplianceDeadlineItem
@import org.hydrogen.web.sped.SpedLabels
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param ComplianceDashboardSummary dashboard
@param List<ComplianceDeadlineItem> items
@param String urgencyFilter
@param String typeFilter
@param String notice
@param boolean canViewCaseload = true
@param boolean canViewCompliance = true
@param boolean canViewReferrals = false
@param boolean canViewMdr = false
@param boolean canViewServices = false
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
@param boolean canManageSettings = false
@param boolean canViewEl = false
@param boolean canViewPrograms = false
@param boolean canViewStability = false
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = false
<%-- Compliance deadlines command ledger across annual IEP/504 reviews, triennials, referrals, evaluations, and MDRs. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Ed · Compliance & Clocks",
    districtName = districtName,
    schoolName = "Special Education",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    heading = "Compliance and clocks",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${items.size()}</b> deadline item(s)</span>`,
    headerActions = @`
        @if (canManageSettings)
            <a class="app-button app-button--standard" href="/sped/settings">@template.layout.icon(name = "settings")Settings</a>
        @endif
        @if (canViewReferrals)
            <a class="app-button app-button--main" href="/sped/referrals">@template.layout.icon(name = "add")Referrals &amp; evaluations</a>
        @endif
    `,
    pivots = @`
        @template.sped.pivots(
            current = "compliance",
            canViewCaseload = canViewCaseload,
            canViewCompliance = canViewCompliance,
            canViewReferrals = canViewReferrals,
            canViewMdr = canViewMdr,
            canViewServices = canViewServices,
            canViewProgress = canViewProgress,
            canViewMedicaid = canViewMedicaid,
            canViewEl = canViewEl,
            canViewPrograms = canViewPrograms,
            canViewStability = canViewStability,
            canViewMyReceipts = canViewMyReceipts,
            canViewReceiptAudit = canViewReceiptAudit,
            canManageSettings = canManageSettings
        )
    `,
    extraCss = "/css/students.css,/css/sped.css",
    main = @`
        <div class="tier-page">
            @if (notice != null && !notice.isBlank())
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            @if (dashboard.overdueCount() > 0 || dashboard.openMdrCount() > 0)
                <div class="sped-banner sped-banner--danger" role="status">
                    <div>
                        <p class="sped-banner__title">Overdue statutory clocks or active MDR hearings</p>
                        <p class="sped-banner__text">
                            <span class="b3c-num">${dashboard.overdueCount()}</span> overdue item(s) and
                            <span class="b3c-num">${dashboard.openMdrCount()}</span> open MDR review(s) within your scope.
                        </p>
                    </div>
                    <a class="app-button app-button--standard" href="/sped/deadlines?urgency=overdue">@template.layout.icon(name = "error")Filter overdue</a>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Compliance deadline summary">
                <div class="${dashboard.overdueCount() > 0 ? "sped-fig--danger" : "sped-fig--ok"}">
                    <dt>Overdue items</dt>
                    <dd class="b3c-num">${dashboard.overdueCount()}</dd>
                </div>
                <div class="${dashboard.due30Count() > 0 ? "sped-fig--warn" : "sped-fig--ok"}">
                    <dt>Due in 30 days</dt>
                    <dd class="b3c-num">${dashboard.due30Count()}</dd>
                </div>
                <div>
                    <dt>Due in 31–60 days</dt>
                    <dd class="b3c-num">${dashboard.due60Count()}</dd>
                </div>
                <div class="${dashboard.openMdrCount() > 0 ? "sped-fig--danger" : "sped-fig--ok"}">
                    <dt>Open MDR clocks</dt>
                    <dd class="b3c-num">${dashboard.openMdrCount()}</dd>
                </div>
                <div>
                    <dt>Open referrals / evals</dt>
                    <dd class="b3c-num">${dashboard.openReferralsCount()} / ${dashboard.openEvaluationsCount()}</dd>
                </div>
            </dl>

            <nav class="sped-subnav" aria-label="Deadline urgency views">
                <a class="app-button ${"all".equals(urgencyFilter) ? "app-button--main" : "app-button--standard"}" href="/sped/deadlines?urgency=all&amp;type=${typeFilter}" aria-current="${"all".equals(urgencyFilter) ? "page" : null}">All deadlines</a>
                <a class="app-button ${"overdue".equals(urgencyFilter) ? "app-button--main" : "app-button--standard"}" href="/sped/deadlines?urgency=overdue&amp;type=${typeFilter}" aria-current="${"overdue".equals(urgencyFilter) ? "page" : null}">Overdue</a>
                <a class="app-button ${"due_30".equals(urgencyFilter) ? "app-button--main" : "app-button--standard"}" href="/sped/deadlines?urgency=due_30&amp;type=${typeFilter}" aria-current="${"due_30".equals(urgencyFilter) ? "page" : null}">Due in 30 days</a>
                <a class="app-button ${"due_60".equals(urgencyFilter) ? "app-button--main" : "app-button--standard"}" href="/sped/deadlines?urgency=due_60&amp;type=${typeFilter}" aria-current="${"due_60".equals(urgencyFilter) ? "page" : null}">Due in 60 days</a>
                <a class="app-button ${"on_track".equals(urgencyFilter) ? "app-button--main" : "app-button--standard"}" href="/sped/deadlines?urgency=on_track&amp;type=${typeFilter}" aria-current="${"on_track".equals(urgencyFilter) ? "page" : null}">On track</a>
            </nav>

            <form method="get" action="/sped/deadlines" class="b3c-filter" role="search" aria-label="Filter compliance deadlines">
                <div class="app-field">
                    <label class="app-field__label" for="dl-urgency">Urgency</label>
                    <select id="dl-urgency" class="app-field__select" name="urgency">
                        <option value="all" selected="${"all".equals(urgencyFilter)}">All bands</option>
                        <option value="overdue" selected="${"overdue".equals(urgencyFilter)}">Overdue</option>
                        <option value="due_30" selected="${"due_30".equals(urgencyFilter)}">Due in 30 days</option>
                        <option value="due_60" selected="${"due_60".equals(urgencyFilter)}">Due in 60 days</option>
                        <option value="on_track" selected="${"on_track".equals(urgencyFilter)}">On track</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="dl-type">Clock type</label>
                    <select id="dl-type" class="app-field__select" name="type">
                        <option value="all" selected="${"all".equals(typeFilter)}">All clock types</option>
                        <option value="annual_review" selected="${"annual_review".equals(typeFilter)}">Annual IEP / 504 review</option>
                        <option value="triennial_reeval" selected="${"triennial_reeval".equals(typeFilter)}">3-year re-evaluation</option>
                        <option value="referral_response" selected="${"referral_response".equals(typeFilter)}">10-day referral notice</option>
                        <option value="evaluation_due" selected="${"evaluation_due".equals(typeFilter)}">MARSE 30-day evaluation</option>
                        <option value="mdr_hearing" selected="${"mdr_hearing".equals(typeFilter)}">MDR 10-day hearing</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--text" href="/sped/deadlines">Reset</a>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="deadlines-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="deadlines-table-title">Statutory compliance ledger</h2>
                    <span class="b3c-box__meta b3c-num">${items.size()} shown · sorted by due date</span>
                </div>
                @if (items.isEmpty())
                    <p class="b3c-box__empty">No compliance clocks match the current filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="deadlines-table-title">
                        <table class="b3c-table-wide sped-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Statutory compliance deadline ledger</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Clock type</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">School</th>
                                    <th scope="col">Due date</th>
                                    <th scope="col">Clock status</th>
                                    <th scope="col">Record status</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var item : items)
                                    <tr>
                                        <td data-label="Clock type">${SpedLabels.deadlineType(item.deadlineType())}</td>
                                        <td class="admin-list__name" data-label="Student">
                                            <span data-pii-blur>${item.studentDisplayName()}</span>
                                            <span class="sped-subline b3c-num" data-pii-blur>${item.studentSisId()}</span>
                                        </td>
                                        <td data-label="School">${item.schoolName()}</td>
                                        <td class="b3c-num" data-label="Due date">${item.dueOn() != null ? item.dueOn().toString() : "—"}</td>
                                        <td data-label="Clock status">
                                            @if ("overdue".equalsIgnoreCase(item.urgencyBand()))
                                                <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "error")<span class="b3c-num">${Math.abs(item.daysRemaining())}</span> day(s) overdue</span>
                                            @elseif ("due_30".equalsIgnoreCase(item.urgencyBand()))
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")<span class="b3c-num">${item.daysRemaining()}</span> day(s) left</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "timer")<span class="b3c-num">${item.daysRemaining()}</span> day(s) left</span>
                                            @endif
                                        </td>
                                        <td data-label="Record status">${SpedLabels.deadlineStatus(item.status())}</td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            @if ("evaluation_due".equalsIgnoreCase(item.deadlineType()))
                                                <a class="app-button app-button--text" href="/students/${item.studentId()}/sped/evaluations/${item.entityId()}">Open evaluation</a>
                                            @elseif ("mdr_hearing".equalsIgnoreCase(item.deadlineType()))
                                                <a class="app-button app-button--text" href="/students/${item.studentId()}/sped/mdr/${item.entityId()}">Open MDR</a>
                                            @elseif ("referral_response".equalsIgnoreCase(item.deadlineType()))
                                                <a class="app-button app-button--text" href="/sped/referrals">Open referral</a>
                                            @elseif (item.supportPlanId() != null)
                                                <a class="app-button app-button--text" href="/students/${item.studentId()}/sped?planId=${item.supportPlanId()}">Open plan</a>
                                            @else
                                                <a class="app-button app-button--text" href="/students/${item.studentId()}/sped">Open student</a>
                                            @endif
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
