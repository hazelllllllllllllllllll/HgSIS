@import java.util.List
@import org.hydrogen.domain.sped.SupportPlanSummary
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<SupportPlanSummary> plans
@param String statusFilter
@param String planTypeFilter
@param String notice
@template.layout.b3c_shell(
    pageTitle = "Special Ed · IEP & 504 Caseload",
    districtName = districtName,
    schoolName = "Special Education",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    heading = "IEP & 504 Caseload",
    stepper = @`<span class="b3c-sec-meta">${plans.size()} permitted plan(s)</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item@if ("active".equalsIgnoreCase(statusFilter)) is-active@endif" href="/sped?status=active&amp;planType=${planTypeFilter}">Active Plans</a></li>
            <li><a class="b3c-tree-item@if ("draft".equalsIgnoreCase(statusFilter)) is-active@endif" href="/sped?status=draft&amp;planType=${planTypeFilter}">Draft Plans</a></li>
            <li><a class="b3c-tree-item@if ("all".equalsIgnoreCase(statusFilter)) is-active@endif" href="/sped?status=all&amp;planType=${planTypeFilter}">All Permitted Plans</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            @if (notice != null && !notice.isBlank())
                <div class="b3c-flag" role="status">${notice}</div>
            @endif

            <div class="b3c-sec-head">
                <span>@template.layout.icon(name = "accessibility_new") Permitted Support Plans</span>
                <span class="b3c-sec-meta">Scoped strictly to your active IDEA/FERPA caseload and school reach</span>
            </div>

            <form method="get" action="/sped" class="sx-filter-bar">
                <label for="sped-status-filter">Status</label>
                <select id="sped-status-filter" name="status">
                    <option value="active" selected="${"active".equalsIgnoreCase(statusFilter)}">Active</option>
                    <option value="draft" selected="${"draft".equalsIgnoreCase(statusFilter)}">Draft</option>
                    <option value="transferred_in" selected="${"transferred_in".equalsIgnoreCase(statusFilter)}">Transferred In</option>
                    <option value="expired" selected="${"expired".equalsIgnoreCase(statusFilter)}">Expired</option>
                    <option value="exited" selected="${"exited".equalsIgnoreCase(statusFilter)}">Exited</option>
                    <option value="all" selected="${"all".equalsIgnoreCase(statusFilter)}">All</option>
                </select>
                <label for="sped-type-filter">Plan Type</label>
                <select id="sped-type-filter" name="planType">
                    <option value="all" selected="${"all".equalsIgnoreCase(planTypeFilter)}">All Types</option>
                    <option value="iep" selected="${"iep".equalsIgnoreCase(planTypeFilter)}">IEP</option>
                    <option value="plan_504" selected="${"plan_504".equalsIgnoreCase(planTypeFilter)}">Section 504</option>
                </select>
                <button type="submit" class="b3c-primary">Filter</button>
            </form>

            @if (plans.isEmpty())
                <p class="b3c-note">No permitted IEP or Section 504 plans match the selected filters.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">SIS ID</th>
                                <th scope="col">Home School</th>
                                <th scope="col">Plan</th>
                                <th scope="col">Status</th>
                                <th scope="col">Annual Review Due</th>
                                <th scope="col">Re-eval Due</th>
                                <th scope="col">Case Manager</th>
                                <th scope="col">Counts</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var plan : plans)
                                <tr>
                                    <td>
                                        <a href="/students/${plan.studentId()}/sped?planId=${plan.id()}">
                                            <span data-pii-blur>${plan.studentDisplayName()}</span>
                                        </a>
                                    </td>
                                    <td class="b3c-num"><span data-pii-blur>${plan.studentSisId()}</span></td>
                                    <td>${plan.schoolName()}</td>
                                    <td><span class="b3c-flag">${plan.planTypeLabel()}</span></td>
                                    <td>
                                        <span class="b3c-flag@if (!"active".equalsIgnoreCase(plan.status())) b3c-flag-warn@endif">${plan.statusLabel()}</span>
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
            @endif
        </div>
    `,
    rail = @`
        <h2 class="b3c-act-head">IDEA &amp; FERPA Tiers</h2>
        <p class="b3c-note">Only plans within your active caseload, explicit grants, or school reach appear here. Clinical notes are stored encrypted at rest and require Tier 3 clearance.</p>
        <ul class="b3c-act-list">
            <li><a class="b3c-act-link" href="/students">Browse Students</a></li>
        </ul>
    `
)
