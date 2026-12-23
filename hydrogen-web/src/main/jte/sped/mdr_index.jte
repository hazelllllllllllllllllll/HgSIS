@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedMdrReview
@import org.hydrogen.web.sped.SpedLabels
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<SpedMdrReview> reviews
@param String statusFilter
@param int openCount
@param int thresholdReachedCount
@param int completedCount
@param int manifestationCount
@param String notice
@param boolean canViewCaseload = true
@param boolean canViewCompliance = true
@param boolean canViewReferrals = false
@param boolean canViewMdr = true
@param boolean canViewServices = false
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
@param boolean canViewEl = false
@param boolean canViewPrograms = false
@param boolean canViewStability = false
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = false
@param boolean canManageSettings = false
<%-- IDEA Manifestation Determination Review (MDR) queue and V014 10-day removal threshold monitor. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Ed · MDR & Behavior",
    districtName = districtName,
    schoolName = "Special Education",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    heading = "MDR and behavior supports",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${reviews.size()}</b> MDR review(s)</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/sped/deadlines">@template.layout.icon(name = "timer")Compliance deadlines</a>`,
    pivots = @`
        @template.sped.pivots(
            current = "mdr",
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

            @if (thresholdReachedCount > 0)
                <div class="sped-banner sped-banner--danger" role="status">
                    <div>
                        <p class="sped-banner__title">10-day removal threshold reached (Discipline V014)</p>
                        <p class="sped-banner__text">
                            <span class="b3c-num">${thresholdReachedCount}</span> student(s) reached 10 or more cumulative removal days and require a Manifestation Determination Review within 10 school days.
                        </p>
                    </div>
                    <a class="app-button app-button--standard" href="/sped/mdr?status=open">@template.layout.icon(name = "policy")Filter open MDRs</a>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="MDR and behavior summary">
                <div class="${openCount > 0 ? "sped-fig--danger" : "sped-fig--ok"}">
                    <dt>Active MDR clocks</dt>
                    <dd class="b3c-num">${openCount}</dd>
                </div>
                <div class="${thresholdReachedCount > 0 ? "sped-fig--danger" : "sped-fig--ok"}">
                    <dt>At 10+ removal days</dt>
                    <dd class="b3c-num">${thresholdReachedCount}</dd>
                </div>
                <div class="${manifestationCount > 0 ? "sped-fig--warn" : ""}">
                    <dt>Determined manifestation</dt>
                    <dd class="b3c-num">${manifestationCount}</dd>
                </div>
                <div class="sped-fig--ok">
                    <dt>Completed MDRs</dt>
                    <dd class="b3c-num">${completedCount}</dd>
                </div>
            </dl>

            <form method="get" action="/sped/mdr" class="b3c-filter" role="search" aria-label="Filter MDR reviews">
                <div class="app-field">
                    <label class="app-field__label" for="mdr-status-filter">Status</label>
                    <select id="mdr-status-filter" class="app-field__select" name="status">
                        <option value="all" selected="${"all".equalsIgnoreCase(statusFilter)}">All statuses</option>
                        <option value="open" selected="${"open".equalsIgnoreCase(statusFilter)}">Open</option>
                        <option value="scheduled" selected="${"scheduled".equalsIgnoreCase(statusFilter)}">Scheduled</option>
                        <option value="completed" selected="${"completed".equalsIgnoreCase(statusFilter)}">Completed</option>
                        <option value="cancelled" selected="${"cancelled".equalsIgnoreCase(statusFilter)}">Cancelled</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--text" href="/sped/mdr">Reset</a>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="mdr-queue-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="mdr-queue-title">Manifestation Determination Reviews</h2>
                    <span class="b3c-box__meta b3c-num">${reviews.size()} review(s)</span>
                </div>
                @if (reviews.isEmpty())
                    <p class="b3c-box__empty">No Manifestation Determination Reviews match the current filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="mdr-queue-title">
                        <table class="b3c-table-wide sped-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Manifestation Determination Review queue</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Trigger basis</th>
                                    <th scope="col">Cumulative removals</th>
                                    <th scope="col">MDR due date</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Outcome</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var m : reviews)
                                    <tr>
                                        <td class="admin-list__name" data-label="Student">
                                            <span data-pii-blur>${m.studentDisplayName()}</span>
                                            <span class="sped-subline"><span class="b3c-num" data-pii-blur>${m.studentSisId()}</span> · ${m.schoolName()}</span>
                                        </td>
                                        <td data-label="Trigger basis">${SpedLabels.humanizeFallback(m.triggerBasis())}</td>
                                        <td class="b3c-num" data-label="Cumulative removals">${m.cumulativeRemovalDays().toPlainString()} days</td>
                                        <td class="b3c-num" data-label="MDR due date">${m.mdrDueOn() != null ? m.mdrDueOn().toString() : "—"}</td>
                                        <td data-label="Status">
                                            @if ("completed".equalsIgnoreCase(m.status()))
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Completed</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "warning")${SpedLabels.deadlineStatus(m.status())}</span>
                                            @endif
                                        </td>
                                        <td data-label="Outcome">
                                            @if (Boolean.TRUE.equals(m.isManifestation()))
                                                <span class="b3c-chip b3c-chip--warn">Manifestation</span>
                                            @elseif (Boolean.FALSE.equals(m.isManifestation()))
                                                <span class="b3c-chip b3c-chip--info">Not a manifestation</span>
                                            @else
                                                Pending
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <a class="app-button app-button--text" href="/students/${m.studentId()}/sped/mdr/${m.id()}">Open MDR</a>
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
