@import java.math.BigDecimal
@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.AccommodationReceiptAuditMatrix
@import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.PlanReceiptAuditRow
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param AccommodationReceiptAuditMatrix matrix
@param List<PlanReceiptAuditRow> plans
@param int pendingAssignments
@param boolean onlyIncomplete
@param boolean canAcknowledgeOwn = false
@param String notice = null
@param boolean canViewCaseload = true
@param boolean canViewCompliance = true
@param boolean canViewReferrals = false
@param boolean canViewMdr = false
@param boolean canViewServices = false
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
@param boolean canViewEl = false
@param boolean canViewPrograms = false
@param boolean canViewStability = false
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = true
@param boolean canManageSettings = false
<%-- Case-manager and director teacher accommodation read-receipt compliance audit matrix. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Ed · Accommodation Receipts Audit",
    districtName = districtName,
    schoolName = "Special Education",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    heading = "Accommodation read-receipts audit",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${matrix.overallCompliancePct().toPlainString()}%</b> acknowledged · <b class="b3c-num">${plans.size()}</b> plan(s)</span>`,
    headerActions = @`
        @if (canAcknowledgeOwn)
            <a class="app-button app-button--standard" href="/sped/accommodations/my-receipts">@template.layout.icon(name = "how_to_reg")My receipts</a>
        @endif
        <a class="app-button app-button--standard" href="/sped/deadlines">@template.layout.icon(name = "timer")Compliance deadlines</a>
    `,
    pivots = @`
        @template.sped.pivots(
            current = "receipts-audit",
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

            <dl class="b3c-figures" aria-label="Accommodation receipts compliance summary">
                <div class="${matrix.overallCompliancePct().compareTo(new BigDecimal("100.00")) >= 0 ? "sped-fig--ok" : (matrix.overallCompliancePct().compareTo(new BigDecimal("80.00")) >= 0 ? "sped-fig--warn" : "sped-fig--danger")}">
                    <dt>Overall acknowledgment rate</dt>
                    <dd class="b3c-num">${matrix.overallCompliancePct().toPlainString()}%</dd>
                </div>
                <div>
                    <dt>Active plans audited</dt>
                    <dd class="b3c-num">${matrix.totalPlans()}</dd>
                </div>
                <div class="sped-fig--ok">
                    <dt>Fully acknowledged plans</dt>
                    <dd class="b3c-num">${matrix.fullyAcknowledgedPlans()}</dd>
                </div>
                <div class="${pendingAssignments > 0 ? "sped-fig--warn" : "sped-fig--ok"}">
                    <dt>Pending teacher receipts</dt>
                    <dd class="b3c-num">${pendingAssignments}</dd>
                </div>
            </dl>

            <nav class="sped-subnav" aria-label="Audit filter shortcuts">
                <a class="app-button ${!onlyIncomplete ? "app-button--main" : "app-button--standard"}" href="/sped/accommodations/audit" aria-current="${!onlyIncomplete ? "page" : null}">All active plans</a>
                <a class="app-button ${onlyIncomplete ? "app-button--main" : "app-button--standard"}" href="/sped/accommodations/audit?onlyIncomplete=true" aria-current="${onlyIncomplete ? "page" : null}">Pending acknowledgments only</a>
            </nav>

            <section class="b3c-box b3c-box--flush" aria-labelledby="audit-matrix-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="audit-matrix-title">Per-plan teacher acknowledgment ledger</h2>
                    <span class="b3c-box__meta">Revision SHA-256 resets acknowledgment automatically whenever accommodations change</span>
                </div>
                @if (plans.isEmpty())
                    <p class="b3c-box__empty">No active plans match the selected audit filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="audit-matrix-title">
                        <table class="b3c-table-wide sped-stack">
                            <caption class="b3c-sr-only">Per-plan teacher accommodation read-receipt compliance</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Plan</th>
                                    <th scope="col">Compliance</th>
                                    <th scope="col">Assigned teachers</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var plan : plans)
                                    !{int pctInt = Math.max(0, Math.min(100, plan.compliancePct().intValue()));
                                      String meterMod = pctInt >= 100 ? "sped-progress--ok" : (pctInt >= 75 ? "sped-progress--warn" : "sped-progress--danger");}
                                    <tr>
                                        <td class="admin-list__name" data-label="Student">
                                            <a href="/students/${plan.studentId()}/sped?planId=${plan.supportPlanId()}"><span data-pii-blur>${plan.studentDisplayName()}</span></a>
                                            <span class="sped-subline"><span class="b3c-num" data-pii-blur>${plan.studentSisId()}</span> · ${plan.schoolName()}</span>
                                        </td>
                                        <td data-label="Plan">
                                            <span class="b3c-chip">${"plan_504".equalsIgnoreCase(plan.planType()) ? "Section 504" : "IEP"}</span>
                                            <span class="sped-subline b3c-num">${plan.activeAccommodationCount()} accommodation(s)</span>
                                        </td>
                                        <td data-label="Compliance">
                                            <div class="sped-meter">
                                                <progress class="sped-progress ${meterMod}" value="${pctInt}" max="100" aria-label="${plan.compliancePct().toPlainString()} percent acknowledged"></progress>
                                                <span class="b3c-num">${plan.acknowledgedTeacherCount()} / ${plan.assignedTeacherCount()} (${plan.compliancePct().toPlainString()}%)</span>
                                            </div>
                                        </td>
                                        <td data-label="Assigned teachers">
                                            @if (plan.teachers().isEmpty())
                                                <span class="sped-subline">No active section teachers</span>
                                            @else
                                                <ul class="sped-checklist">
                                                    @for (var t : plan.teachers())
                                                        <li>
                                                            <span>${t.teacherDisplayName()} · ${t.courseTitle()}</span>
                                                            @if (t.acknowledgedCurrentRevision())
                                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Reviewed</span>
                                                            @elseif (t.lastAcknowledgedSha256() != null)
                                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")Re-ack needed</span>
                                                            @else
                                                                <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "hourglass_empty")Pending</span>
                                                            @endif
                                                        </li>
                                                    @endfor
                                                </ul>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <a class="app-button app-button--text" href="/students/${plan.studentId()}/sped?planId=${plan.supportPlanId()}">Open plan</a>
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
