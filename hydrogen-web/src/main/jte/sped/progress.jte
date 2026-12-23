@import java.util.List
@import org.hydrogen.domain.sped.PlanGoal
@import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.GoalProgressReport
@import org.hydrogen.domain.sped.SupportPlanSummary
@import org.hydrogen.web.sped.SpedLabels
@import org.hydrogen.web.sped.SpedProgressController.GradingPeriodOption
@import org.hydrogen.web.sped.SpedProgressController.SchoolOption
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<GradingPeriodOption> gradingPeriods
@param Long selectedGradingPeriodId
@param List<SchoolOption> schools
@param Long selectedSchoolId
@param String statusFilter
@param List<GoalProgressReport> reports
@param List<SupportPlanSummary> visiblePlans
@param SupportPlanSummary selectedPlan
@param List<PlanGoal> selectedPlanGoals
@param int draftCount
@param int readyCount
@param int publishedCount
@param int insufficientCount
@param boolean canPublish = false
@param String notice = null
@param boolean canViewCaseload = true
@param boolean canViewCompliance = true
@param boolean canViewReferrals = false
@param boolean canViewMdr = false
@param boolean canViewServices = false
@param boolean canViewProgress = true
@param boolean canViewMedicaid = false
@param boolean canViewEl = false
@param boolean canViewPrograms = false
@param boolean canViewStability = false
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = false
@param boolean canManageSettings = false
<%-- Periodic IEP / Section 504 goal progress report matrix, entry cards, batch portal release, and PDF downloads. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Ed · Goal Progress Reports",
    districtName = districtName,
    schoolName = "Special Education",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    heading = "Goal progress reports",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${reports.size()}</b> report(s) · <b class="b3c-num">${publishedCount}</b> published</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="#progress-entry-section">@template.layout.icon(name = "edit_note")Record goal progress</a>
        @if (canPublish && selectedGradingPeriodId != null && selectedSchoolId != null)
            <button type="submit" form="sped-publish-batch-form" class="app-button app-button--main">@template.layout.icon(name = "send")Publish batch to portal</button>
        @endif
    `,
    pivots = @`
        @template.sped.pivots(
            current = "progress",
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

            <dl class="b3c-figures" aria-label="Goal progress summary">
                <div>
                    <dt>Draft reports</dt>
                    <dd class="b3c-num">${draftCount}</dd>
                </div>
                <div class="${readyCount > 0 ? "sped-fig--ok" : ""}">
                    <dt>Ready to publish</dt>
                    <dd class="b3c-num">${readyCount}</dd>
                </div>
                <div class="${insufficientCount > 0 ? "sped-fig--warn" : "sped-fig--ok"}">
                    <dt>Insufficient progress goals</dt>
                    <dd class="b3c-num">${insufficientCount}</dd>
                </div>
                <div class="sped-fig--ok">
                    <dt>Published to families</dt>
                    <dd class="b3c-num">${publishedCount}</dd>
                </div>
            </dl>

            <form method="get" action="/sped/progress" class="b3c-filter" role="search" aria-label="Filter goal progress reports">
                <div class="app-field">
                    <label class="app-field__label" for="gp-period">Grading period</label>
                    <select id="gp-period" class="app-field__select" name="gradingPeriodId">
                        @for (var gp : gradingPeriods)
                            <option value="${gp.id()}" selected="${selectedGradingPeriodId != null && selectedGradingPeriodId.longValue() == gp.id()}">${gp.code()} · ${gp.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="gp-status">Status</label>
                    <select id="gp-status" class="app-field__select" name="status">
                        <option value="all" selected="${"all".equalsIgnoreCase(statusFilter)}">All statuses</option>
                        <option value="draft" selected="${"draft".equalsIgnoreCase(statusFilter)}">Draft</option>
                        <option value="ready" selected="${"ready".equalsIgnoreCase(statusFilter)}">Ready</option>
                        <option value="published" selected="${"published".equalsIgnoreCase(statusFilter)}">Published</option>
                    </select>
                </div>
                @if (!visiblePlans.isEmpty())
                    <div class="app-field">
                        <label class="app-field__label" for="gp-plan">Active student plan to edit</label>
                        <select id="gp-plan" class="app-field__select" name="planId">
                            @for (var p : visiblePlans)
                                <option value="${p.id()}" selected="${selectedPlan != null && selectedPlan.id() == p.id()}">${p.studentDisplayName()} (${SpedLabels.planType(p.planType())})</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--text" href="/sped/progress">Reset</a>
            </form>

            @if (canPublish && selectedGradingPeriodId != null && !schools.isEmpty())
                <section class="b3c-box" aria-labelledby="gp-publish-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="gp-publish-title">Batch publish to Family Portal</h2>
                        <span class="b3c-box__meta">Renders flat zero-egress PDFs, records SHA-256 checksums, and releases reports to eligible guardians and adult students</span>
                    </div>
                    <form id="sped-publish-batch-form" method="post" action="/sped/progress/publish-batch" class="sped-form-grid">
                        @template.layout.csrf()
                        <input type="hidden" name="gradingPeriodId" value="${selectedGradingPeriodId}">
                        <div class="app-field">
                            <label class="app-field__label" for="pub-school">School</label>
                            <select id="pub-school" class="app-field__select" name="schoolId" required>
                                @for (var sch : schools)
                                    <option value="${sch.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sch.id()}">${sch.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pub-lang">PDF packet language</label>
                            <select id="pub-lang" class="app-field__select" name="languageCode">
                                <option value="en">English (en)</option>
                                <option value="es">Español (es)</option>
                            </select>
                        </div>
                        <div class="sped-actions-row sped-form-grid__full">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "send")Publish ready reports to portal</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="gp-matrix-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="gp-matrix-title">Grading-period goal progress matrix</h2>
                    <span class="b3c-box__meta b3c-num">${reports.size()} report(s)</span>
                </div>
                @if (reports.isEmpty())
                    <p class="b3c-box__empty">No goal progress reports recorded for this grading period yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="gp-matrix-title">
                        <table class="b3c-table-wide sped-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Goal progress reports for selected grading period</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Period</th>
                                    <th scope="col">Goals entered</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Portal viewing</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var r : reports)
                                    <tr>
                                        <td class="admin-list__name" data-label="Student">
                                            <span data-pii-blur>${r.studentDisplayName()}</span>
                                            <span class="sped-subline"><span class="b3c-num" data-pii-blur>${r.studentSisId()}</span> · ${r.schoolName()}</span>
                                        </td>
                                        <td class="b3c-num" data-label="Period">${r.gradingPeriodCode()}</td>
                                        <td class="b3c-num" data-label="Goals entered">${r.entries().size()} goal(s)</td>
                                        <td data-label="Status">
                                            @if (r.isPublished())
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check_circle")Published</span>
                                            @elseif ("ready".equalsIgnoreCase(r.status()))
                                                <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "task_alt")Ready</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "edit")Draft</span>
                                            @endif
                                        </td>
                                        <td data-label="Portal viewing">
                                            @if (r.guardianViewedAt() != null)
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "verified")Viewed <span class="b3c-num">${r.guardianViewedAt().toString().substring(0, 10)}</span></span>
                                            @elseif (r.publishedToPortal())
                                                <span class="b3c-chip">Awaiting family view</span>
                                            @else
                                                Not published
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <a class="app-button app-button--text" href="/students/${r.studentId()}/sped/progress/${r.id()}/pdf?lang=en">@template.layout.icon(name = "picture_as_pdf")PDF (EN)</a>
                                            <a class="app-button app-button--text" href="/students/${r.studentId()}/sped/progress/${r.id()}/pdf?lang=es">@template.layout.icon(name = "language")PDF (ES)</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section id="progress-entry-section" class="b3c-box sped-touch" aria-labelledby="gp-entry-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="gp-entry-title">Enter periodic goal progress</h2>
                    @if (selectedPlan != null)
                        <span class="b3c-box__meta"><span data-pii-blur>${selectedPlan.studentDisplayName()}</span> · ${SpedLabels.planType(selectedPlan.planType())}</span>
                    @endif
                </div>
                @if (selectedPlan == null || selectedGradingPeriodId == null)
                    <p class="b3c-note">Select an active support plan and grading period above to enter goal progress ratings.</p>
                @elseif (selectedPlanGoals.isEmpty())
                    <p class="b3c-note">This support plan has no active annual goals yet. Add measurable goals on the student plan workspace first.</p>
                @else
                    <form method="post" action="/students/${selectedPlan.studentId()}/sped/plans/${selectedPlan.id()}/progress">
                        @template.layout.csrf()
                        <input type="hidden" name="gradingPeriodId" value="${selectedGradingPeriodId}">
                        <div class="sped-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="pe-status">Report status</label>
                                <select id="pe-status" class="app-field__select" name="status" required>
                                    <option value="draft">Save as draft</option>
                                    <option value="ready">Mark ready for batch portal publish</option>
                                </select>
                            </div>
                        </div>
                        <fieldset>
                            <legend>Annual goals for this grading period</legend>
                            <ul class="sped-session-list">
                                @for (var goal : selectedPlanGoals)
                                    <li class="sped-session-card">
                                        <input type="hidden" name="goalIds" value="${goal.id()}">
                                        <div class="sped-session-card__head">
                                            <div>
                                                <strong>${goal.domain()}</strong>
                                                <span class="sped-subline" data-pii-blur>${goal.goalText()}</span>
                                            </div>
                                            @if (goal.targetCriteria() != null && !goal.targetCriteria().isBlank())
                                                <span class="b3c-chip">Target: ${goal.targetCriteria()}</span>
                                            @endif
                                        </div>
                                        <div class="sped-form-grid">
                                            <div class="app-field">
                                                <label class="app-field__label" for="pc-${goal.id()}">Progress rating</label>
                                                <select id="pc-${goal.id()}" class="app-field__select" name="progressCode_${goal.id()}">
                                                    <option value="">Skip this goal</option>
                                                    <option value="mastered">Mastered</option>
                                                    <option value="sufficient_progress">Sufficient progress</option>
                                                    <option value="emerging_progress">Emerging progress</option>
                                                    <option value="insufficient_progress">Insufficient progress</option>
                                                    <option value="not_introduced">Not yet introduced</option>
                                                </select>
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="ps-${goal.id()}">Probe score (optional)</label>
                                                <input id="ps-${goal.id()}" class="app-field__input b3c-num" type="number" step="0.01" inputmode="decimal" name="probeScoreValue_${goal.id()}">
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="pu-${goal.id()}">Probe unit (optional)</label>
                                                <input id="pu-${goal.id()}" class="app-field__input" type="text" name="probeScoreUnit_${goal.id()}" maxlength="40" placeholder="e.g. wpm or % accuracy">
                                            </div>
                                            <div class="app-field sped-form-grid__full">
                                                <label class="app-field__label" for="pn-${goal.id()}">Evidence and family-friendly narrative</label>
                                                <textarea id="pn-${goal.id()}" class="app-field__input app-field__input--multiline" name="narrative_${goal.id()}" rows="2" maxlength="2000" data-pii-blur></textarea>
                                            </div>
                                        </div>
                                    </li>
                                @endfor
                            </ul>
                        </fieldset>
                        <div class="sped-actions-row">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save goal progress report</button>
                        </div>
                    </form>
                @endif
            </section>
        </div>
    `
)
