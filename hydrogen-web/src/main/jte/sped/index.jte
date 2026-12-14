@import java.util.List
@import org.hydrogen.domain.sped.SupportPlanSummary
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<SupportPlanSummary> plans
@param String statusFilter
@param String planTypeFilter
@param String notice
<%-- The caseload: saved views of the status as lower-case pivots, a one-row filter, and a full-width table. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Ed · IEP & 504 Caseload",
    districtName = districtName,
    schoolName = "Special Education",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    heading = "IEP & 504 Caseload",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${plans.size()}</b> permitted plan(s)</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/students">Browse students</a>`,
    pivots = @`
        @template.layout.pivot(label = "Active plans", href = "/sped?status=active&planType=" + planTypeFilter, current = "active".equalsIgnoreCase(statusFilter))
        @template.layout.pivot(label = "Draft plans", href = "/sped?status=draft&planType=" + planTypeFilter, current = "draft".equalsIgnoreCase(statusFilter))
        @template.layout.pivot(label = "All permitted plans", href = "/sped?status=all&planType=" + planTypeFilter, current = "all".equalsIgnoreCase(statusFilter))
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/sped.css">
        <div class="tier-page">
            @if (notice != null && !notice.isBlank())
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <p class="b3c-note">Only plans within your active caseload, explicit grants or school reach appear here.</p>

            <form method="get" action="/sped" class="b3c-filter" role="search" aria-label="Filter plans">
                <div class="sx-field">
                    <label for="sped-status-filter">Status</label>
                    <select id="sped-status-filter" name="status">
                        <option value="active" selected="${"active".equalsIgnoreCase(statusFilter)}">Active</option>
                        <option value="draft" selected="${"draft".equalsIgnoreCase(statusFilter)}">Draft</option>
                        <option value="transferred_in" selected="${"transferred_in".equalsIgnoreCase(statusFilter)}">Transferred In</option>
                        <option value="expired" selected="${"expired".equalsIgnoreCase(statusFilter)}">Expired</option>
                        <option value="exited" selected="${"exited".equalsIgnoreCase(statusFilter)}">Exited</option>
                        <option value="all" selected="${"all".equalsIgnoreCase(statusFilter)}">All</option>
                    </select>
                </div>
                <div class="sx-field">
                    <label for="sped-type-filter">Plan Type</label>
                    <select id="sped-type-filter" name="planType">
                        <option value="all" selected="${"all".equalsIgnoreCase(planTypeFilter)}">All Types</option>
                        <option value="iep" selected="${"iep".equalsIgnoreCase(planTypeFilter)}">IEP</option>
                        <option value="plan_504" selected="${"plan_504".equalsIgnoreCase(planTypeFilter)}">Section 504</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            @if (plans.isEmpty())
                <p class="b3c-note">No permitted IEP or Section 504 plans match the selected filters.</p>
            @else
                <section class="b3c-box b3c-box--flush" aria-labelledby="sped-plans-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="sped-plans-title">Permitted support plans</h2><span class="b3c-box__meta b3c-num">${plans.size()} shown</span></div>
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Permitted IEP and Section 504 plans</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Student no.</th>
                                    <th scope="col">Home school</th>
                                    <th scope="col">Plan</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Annual review due</th>
                                    <th scope="col">Re-eval due</th>
                                    <th scope="col">Case manager</th>
                                    <th scope="col">Counts</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var plan : plans)
                                    <tr>
                                        <td class="admin-list__name">
                                            <a href="/students/${plan.studentId()}/sped?planId=${plan.id()}"><span data-pii-blur>${plan.studentDisplayName()}</span></a>
                                        </td>
                                        <td class="b3c-num"><span data-pii-blur>${plan.studentSisId()}</span></td>
                                        <td>${plan.schoolName()}</td>
                                        <td><span class="b3c-chip b3c-chip--plan">${plan.planTypeLabel()}</span></td>
                                        <td>
                                            @if ("active".equalsIgnoreCase(plan.status()))
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")${plan.statusLabel()}</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")${plan.statusLabel()}</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${plan.annualReviewDueOn() != null ? plan.annualReviewDueOn().toString() : "—"}</td>
                                        <td class="b3c-num">${plan.reevalDueOn() != null ? plan.reevalDueOn().toString() : "—"}</td>
                                        <td>${plan.caseManagerName() != null ? plan.caseManagerName() : "Unassigned"}</td>
                                        <td class="b3c-num">${plan.activeAccommodationCount()} acc · ${plan.activeGoalCount()} goals · ${plan.activeServiceCount()} svc</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                </section>
            @endif
        </div>
    `
)
