@import java.util.List
@import java.util.Set
@import org.hydrogen.domain.sped.SpecialProgramsModels.ComplianceDashboardSummary
@import org.hydrogen.domain.sped.SupportPlanSummary
@import org.hydrogen.web.sped.SpedLabels
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<SupportPlanSummary> plans
@param Set<Long> writablePlanIds = Set.of()
@param String statusFilter
@param String planTypeFilter
@param String q = ""
@param boolean mine = false
@param String notice
@param ComplianceDashboardSummary complianceSummary = null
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
!{long iepCount = plans.stream().filter(p -> "iep".equalsIgnoreCase(p.planType())).count();
  long plan504Count = plans.stream().filter(p -> "plan_504".equalsIgnoreCase(p.planType())).count();}
<%-- Special Education caseload desk with flat Compliance Deadlines KPI summary, filter form, and module pivots. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Ed · Caseload & Plans",
    districtName = districtName,
    schoolName = "Special Education",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    extraCss = "/css/students.css,/css/sped.css",
    heading = "Caseload and plans",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${plans.size()}</b> permitted ${plans.size() == 1 ? "plan" : "plans"}</span>`,
    headerActions = @`
        @if (canManageSettings)
            <a class="app-button app-button--standard" href="/sped/settings">@template.layout.icon(name = "settings")Settings</a>
        @endif
        @if (canViewReferrals)
            <a class="app-button app-button--main" href="/sped/referrals">@template.layout.icon(name = "add")Referrals &amp; evaluations</a>
        @else
            <a class="app-button app-button--standard" href="/students">Browse students</a>
        @endif
    `,
    pivots = @`
        @template.sped.pivots(
            current = "caseload",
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
    main = @`
        <div class="tier-page">
            @if (notice != null && !notice.isBlank())
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            @if (complianceSummary != null && (complianceSummary.overdueCount() > 0 || complianceSummary.openMdrCount() > 0))
                <div class="sped-banner sped-banner--danger" role="status">
                    <div>
                        <p class="sped-banner__title">Statutory deadlines require immediate action</p>
                        <p class="sped-banner__text">
                            <span class="b3c-num">${complianceSummary.overdueCount()}</span> overdue ${complianceSummary.overdueCount() == 1 ? "clock" : "clocks"} and
                            <span class="b3c-num">${complianceSummary.openMdrCount()}</span> active MDR ${complianceSummary.openMdrCount() == 1 ? "clock" : "clocks"}.
                        </p>
                    </div>
                    <a class="app-button app-button--standard" href="/sped/deadlines?urgency=overdue">@template.layout.icon(name = "timer")Open compliance deadlines</a>
                </div>
            @endif

            @if (complianceSummary != null)
                <dl class="b3c-figures" aria-label="Caseload and deadline summary">
                    <div class="${complianceSummary.overdueCount() > 0 ? "sped-fig--danger" : "sped-fig--ok"}">
                        <dt>Overdue clocks</dt>
                        <dd class="b3c-num">${complianceSummary.overdueCount()}</dd>
                    </div>
                    <div class="${complianceSummary.due30Count() > 0 ? "sped-fig--warn" : "sped-fig--ok"}">
                        <dt>Due in 30 days</dt>
                        <dd class="b3c-num">${complianceSummary.due30Count()}</dd>
                    </div>
                    <div>
                        <dt>Visible plans</dt>
                        <dd class="b3c-num">${plans.size()} <small class="b3c-num">${iepCount} IEP · ${plan504Count} 504</small></dd>
                    </div>
                    <div class="${complianceSummary.openReferralsCount() + complianceSummary.openEvaluationsCount() > 0 ? "sped-fig--warn" : ""}">
                        <dt>Open referrals &amp; evals</dt>
                        <dd class="b3c-num">${complianceSummary.openReferralsCount()} / ${complianceSummary.openEvaluationsCount()}</dd>
                    </div>
                </dl>
            @endif

            <p class="b3c-note">Only plans within your active caseload, explicit grants, or school reach appear here.</p>

            <form method="get" action="/sped" class="b3c-filter" role="search" aria-label="Filter plans">
                <div class="app-field">
                    <label class="app-field__label" for="sped-q-filter">Search</label>
                    <input id="sped-q-filter" class="app-field__input" type="search" name="q" value="${q}" placeholder="Student name, ID, or case manager" autocomplete="off">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="sped-status-filter">Status</label>
                    <select id="sped-status-filter" class="app-field__select" name="status">
                        <option value="active" selected="${"active".equalsIgnoreCase(statusFilter)}">Active</option>
                        <option value="draft" selected="${"draft".equalsIgnoreCase(statusFilter)}">Draft</option>
                        <option value="transferred_in" selected="${"transferred_in".equalsIgnoreCase(statusFilter)}">Transferred in</option>
                        <option value="expired" selected="${"expired".equalsIgnoreCase(statusFilter)}">Expired</option>
                        <option value="exited" selected="${"exited".equalsIgnoreCase(statusFilter)}">Exited</option>
                        <option value="all" selected="${"all".equalsIgnoreCase(statusFilter)}">All</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="sped-type-filter">Plan type</label>
                    <select id="sped-type-filter" class="app-field__select" name="planType">
                        <option value="all" selected="${"all".equalsIgnoreCase(planTypeFilter)}">All types</option>
                        <option value="iep" selected="${"iep".equalsIgnoreCase(planTypeFilter)}">IEP</option>
                        <option value="plan_504" selected="${"plan_504".equalsIgnoreCase(planTypeFilter)}">Section 504</option>
                    </select>
                </div>
                <label class="app-check">
                    <input class="app-check__input" type="checkbox" name="mine" value="true" checked="${mine}">
                    <span>My caseload only</span>
                </label>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--text" href="/sped">Reset</a>
            </form>

            @if (plans.isEmpty())
                <p class="b3c-note">No permitted IEP or Section 504 plans match the selected filters.</p>
            @else
                <section class="b3c-box b3c-box--flush" aria-labelledby="sped-plans-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="sped-plans-title">Permitted support plans</h2>
                        <span class="b3c-box__meta b3c-num">${plans.size()} shown</span>
                    </div>
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="sped-plans-title">
                        <table class="b3c-table-wide sped-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Permitted IEP and Section 504 plans</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Student ID</th>
                                    <th scope="col">Home school</th>
                                    <th scope="col">Plan</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Annual review due</th>
                                    <th scope="col">Re-eval due</th>
                                    <th scope="col">Case manager</th>
                                    <th scope="col">Counts</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var plan : plans)
                                    !{final boolean canWritePlan = writablePlanIds.contains(plan.id());}
                                    <tr>
                                        <td class="admin-list__name" data-label="Student">
                                            <a href="/students/${plan.studentId()}/sped?planId=${plan.id()}"><span data-pii-blur>${plan.studentDisplayName()}</span></a>
                                        </td>
                                        <td class="b3c-num" data-label="Student ID"><span data-pii-blur>${plan.studentSisId()}</span></td>
                                        <td data-label="Home school">${plan.schoolName()}</td>
                                        <td data-label="Plan"><span class="b3c-chip b3c-chip--plan">${SpedLabels.planType(plan.planType())}</span></td>
                                        <td data-label="Status">
                                            @if ("active".equalsIgnoreCase(plan.status()))
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")${SpedLabels.planStatus(plan.status())}</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")${SpedLabels.planStatus(plan.status())}</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num" data-label="Annual review due">${plan.annualReviewDueOn() != null ? plan.annualReviewDueOn().toString() : "—"}</td>
                                        <td class="b3c-num" data-label="Re-eval due">${plan.reevalDueOn() != null ? plan.reevalDueOn().toString() : "—"}</td>
                                        <td data-label="Case manager">${plan.caseManagerName() != null ? plan.caseManagerName() : "Unassigned"}</td>
                                        <td class="b3c-num" data-label="Counts">${plan.activeAccommodationCount()} acc · ${plan.activeGoalCount()} ${plan.activeGoalCount() == 1 ? "goal" : "goals"} · ${plan.activeServiceCount()} svc</td>
                                        <td class="b3c-table-wide__actions" data-label="Actions">
                                            @if (canWritePlan)
                                                <a class="app-button app-button--standard" href="/students/${plan.studentId()}/sped/plans/${plan.id()}/write">@template.layout.icon(name = "edit_note")${"plan_504".equalsIgnoreCase(plan.planType()) ? "Write 504" : "Write IEP"}</a>
                                            @endif
                                            <a class="app-button app-button--text" href="/students/${plan.studentId()}/sped?planId=${plan.id()}">Overview</a>
                                        </td>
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
