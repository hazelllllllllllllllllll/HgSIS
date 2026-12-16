@import java.util.List
@import org.hydrogen.domain.counseling.CounselingAccessService.StudentCounselingAccess
@import org.hydrogen.domain.counseling.CounselingModels.ResolvedCounselor
@import org.hydrogen.domain.counseling.CounselingPhase2Models.MtssPlanDetail
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.enrollment.Student
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentCounselingAccess access
@param ResolvedCounselor assignedCounselor = null
@param MtssPlanDetail detail
@param List<SchoolOption> schools = List.of()
@param Long selectedSchoolId = null
@param boolean canOpenCaseload = false
@param boolean canOpenEws = false
@param boolean canOpenMtss = true
@param boolean canOpenEdp = false
@param boolean canOpenReferrals = false
@param boolean canOpenRules = false
@param boolean canManageMtss = false
@param boolean canRefer = false
@param String todayIso = ""
@param String notice = null
@param String error = null
!{var plan = detail.plan();}
!{var chart = detail.trendChart();}
@template.layout.b3c_shell(
    pageTitle = "MTSS intervention plan",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Counseling",
    extraCss = "/css/students.css,/css/counseling.css",
    stepper = @`<a class="b3c-step" href="/counseling/mtss">‹ MTSS interventions</a>`,
    recordHeader = @`
        @template.layout.student_header(
            displayName = student.displayName(),
            generationCode = student.generationCode(),
            sisId = student.sisId(),
            stateId = student.stateStudentId(),
            gradeLevel = student.gradeLevel(),
            schoolName = student.schoolName(),
            status = student.status(),
            statusLabel = student.statusLabel(),
            preferredName = student.preferredFirstName(),
            compact = true,
            extraMeta = @`
                @if (assignedCounselor != null)
                    Counselor <b data-pii-blur="true">${assignedCounselor.counselorName()}</b>
                @else
                    Counselor <b>Unassigned</b>
                @endif
            `,
            extraFlags = @`
                <span class="b3c-chip ${"tier_3".equals(plan.tier()) ? "b3c-chip--warn" : "b3c-chip--info"}" data-pii-blur="true">MTSS ${plan.tierLabel()} · ${plan.domainLabel()}</span>
                @if (plan.isIrip())
                    <span class="b3c-chip b3c-chip--info">IRIP active</span>
                @endif
            `,
            actions = @`
                <a class="app-button app-button--standard" href="/counseling/mtss/${plan.planId()}/irip.pdf">@template.layout.icon(name = "download")Download packet (PDF)</a>
                @if (plan.isIrip())
                    <a class="app-button app-button--main" href="/counseling/mtss/${plan.planId()}/irip-print">@template.layout.icon(name = "description")Family IRIP notice</a>
                @endif
            `
        )
    `,
    pivots = @`
        @template.counseling.pivots(
            current = "mtss",
            canOpenCaseload = canOpenCaseload,
            canOpenEws = canOpenEws,
            canOpenMtss = canOpenMtss,
            canOpenEdp = canOpenEdp,
            canOpenReferrals = canOpenReferrals,
            canOpenRules = canOpenRules
        )
    `,
    main = @`
        <div class="cns-page cns-touch">
            @if (error != null && !error.isBlank())
                <div class="cns-banner cns-banner--danger" role="alert"><p class="cns-banner__title">${error}</p></div>
            @elseif (notice != null && !notice.isBlank())
                <div class="cns-banner cns-banner--ok" role="status"><p class="cns-banner__title">${notice}</p></div>
            @elseif (plan.isIrip() && plan.iripDaysRemaining() != null && plan.iripParentNotifiedOn() == null && plan.iripDaysRemaining() < 0)
                <div class="cns-banner cns-banner--danger" role="alert">
                    <div>
                        <p class="cns-banner__title">Michigan IRIP 30-day deadline passed (<span class="b3c-num">${Math.abs(plan.iripDaysRemaining())}</span> days overdue)</p>
                        <p class="cns-banner__text">MCL 380.1280f requires written family notification and a Read-at-Home plan.</p>
                    </div>
                    <a class="app-button app-button--standard" href="/counseling/mtss/${plan.planId()}/irip-print">Open family IRIP notice</a>
                </div>
            @elseif (plan.isIrip() && plan.iripDaysRemaining() != null && plan.iripParentNotifiedOn() == null && plan.iripDaysRemaining() <= 7)
                <div class="cns-banner cns-banner--warn" role="status">
                    <div>
                        <p class="cns-banner__title">Michigan IRIP due in <span class="b3c-num">${plan.iripDaysRemaining()}</span> days (<span class="b3c-num">${plan.iripDeadlineOn().toString()}</span>)</p>
                        <p class="cns-banner__text">Complete written family notification and Read-at-Home plan delivery.</p>
                    </div>
                    <a class="app-button app-button--standard" href="/counseling/mtss/${plan.planId()}/irip-print">Open family IRIP notice</a>
                </div>
            @elseif (plan.isIrip() && plan.iripParentNotifiedOn() != null && plan.iripReadAtHomeProvided())
                <div class="cns-banner cns-banner--ok" role="status">
                    <p class="cns-banner__title">Michigan IRIP complete · parent notified <span class="b3c-num">${plan.iripParentNotifiedOn().toString()}</span></p>
                </div>
            @endif

            <div class="b3c-cols">
                <div class="cns-page">
                    <%-- 1. Goal & classroom supports --%>
                    <section class="b3c-box" aria-labelledby="mtss-goal-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="mtss-goal-title">Goal and classroom supports</h2>
                            <span class="b3c-chip">${plan.statusLabel()}</span>
                        </div>
                        <dl class="cns-dl">
                            <div>
                                <dt>Tier and domain</dt>
                                <dd>${plan.tierLabel()} · ${plan.domainLabel()}</dd>
                            </div>
                            <div>
                                <dt>Metric</dt>
                                <dd>${plan.metricName()} (${plan.metricUnit()})</dd>
                            </div>
                            <div>
                                <dt>Baseline to target</dt>
                                <dd class="b3c-num">${plan.baselineScore() != null ? plan.baselineScore().toPlainString() : "—"} to ${plan.targetScore() != null ? plan.targetScore().toPlainString() : "—"} ${plan.metricUnit()}</dd>
                            </div>
                            <div>
                                <dt>Schedule and cadence</dt>
                                <dd class="b3c-num">${plan.startsOn() != null ? plan.startsOn().toString() : "—"} to ${plan.targetEndOn() != null ? plan.targetEndOn().toString() : "Ongoing"} · Every ${plan.monitoringCadenceDays()} days</dd>
                            </div>
                            <div>
                                <dt>Measurable goal</dt>
                                <dd data-pii-blur="true">${plan.goalStatement()}</dd>
                            </div>
                            <div>
                                <dt>Intervention strategy</dt>
                                <dd data-pii-blur="true">${plan.strategySummary()}</dd>
                            </div>
                            <div>
                                <dt>Classroom supports summary</dt>
                                <dd data-pii-blur="true">${plan.classroomSupportsSummary() != null ? plan.classroomSupportsSummary() : "None entered yet"}
                                    <span class="cns-subline">Tier 1 · visible to classroom teachers@if (plan.appliesToHostSchools()) · <span class="b3c-chip b3c-chip--info">Shared with host / CTE school</span>@endif</span>
                                </dd>
                            </div>
                        </dl>

                        @if (canManageMtss)
                            <details class="cns-disclosure">
                                <summary class="app-button app-button--standard">Edit plan details</summary>
                                <form class="cns-disclosure__panel" method="post" action="/counseling/mtss/${plan.planId()}">
                                    @template.layout.csrf()
                                    <div class="cns-form-grid">
                                        <div class="app-field">
                                            <label class="app-field__label" for="ep-tier">Tier</label>
                                            <select class="app-field__select" id="ep-tier" name="tier">
                                                <option value="tier_2" selected="${"tier_2".equals(plan.tier())}">Tier 2</option>
                                                <option value="tier_3" selected="${"tier_3".equals(plan.tier())}">Tier 3</option>
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ep-status">Status</label>
                                            <select class="app-field__select" id="ep-status" name="status">
                                                <option value="draft" selected="${"draft".equals(plan.status())}">Draft</option>
                                                <option value="active" selected="${"active".equals(plan.status())}">Active</option>
                                                <option value="met_goal" selected="${"met_goal".equals(plan.status())}">Goal met</option>
                                                <option value="escalated" selected="${"escalated".equals(plan.status())}">Escalated</option>
                                                <option value="discontinued" selected="${"discontinued".equals(plan.status())}">Discontinued</option>
                                            </select>
                                        </div>
                                        <div class="app-field cns-form-grid__full">
                                            <label class="app-field__label" for="ep-goal">Measurable goal</label>
                                            <textarea class="app-field__input app-field__input--multiline" id="ep-goal" name="goalStatement" rows="2" required>${plan.goalStatement()}</textarea>
                                        </div>
                                        <div class="app-field cns-form-grid__full">
                                            <label class="app-field__label" for="ep-strategy">Intervention strategy</label>
                                            <textarea class="app-field__input app-field__input--multiline" id="ep-strategy" name="strategySummary" rows="2" required>${plan.strategySummary()}</textarea>
                                        </div>
                                        <div class="app-field cns-form-grid__full">
                                            <label class="app-field__label" for="ep-classroom">Classroom supports summary</label>
                                            <textarea class="app-field__input app-field__input--multiline" id="ep-classroom" name="classroomSupportsSummary" rows="2">${plan.classroomSupportsSummary() != null ? plan.classroomSupportsSummary() : ""}</textarea>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ep-baseline">Baseline score</label>
                                            <input class="app-field__input b3c-num" id="ep-baseline" name="baselineScore" type="text" inputmode="decimal" value="${plan.baselineScore() != null ? plan.baselineScore().toPlainString() : ""}">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ep-target">Target score</label>
                                            <input class="app-field__input b3c-num" id="ep-target" name="targetScore" type="text" inputmode="decimal" value="${plan.targetScore() != null ? plan.targetScore().toPlainString() : ""}">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ep-cadence">Cadence (days)</label>
                                            <input class="app-field__input b3c-num" id="ep-cadence" name="monitoringCadenceDays" type="number" inputmode="numeric" min="1" max="90" value="${plan.monitoringCadenceDays()}">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ep-end">Target end date</label>
                                            <input class="app-field__input b3c-num" id="ep-end" name="targetEndOn" type="date" value="${plan.targetEndOn() != null ? plan.targetEndOn().toString() : ""}">
                                        </div>
                                        <label class="app-check cns-form-grid__full">
                                            <input class="app-check__input" type="checkbox" name="appliesToHostSchools" value="true" checked="${plan.appliesToHostSchools()}">
                                            Share classroom supports summary with host or CTE school
                                        </label>
                                    </div>
                                    <div class="cns-actions-row">
                                        <button type="submit" class="app-button app-button--main">Save plan</button>
                                    </div>
                                </form>
                            </details>
                        @endif
                    </section>

                    <%-- 2. Michigan Read by Grade Three IRIP (MCL 380.1280f) --%>
                    @if (plan.isIrip())
                        <section class="b3c-box" aria-labelledby="mtss-irip-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="mtss-irip-title">Michigan Read by Grade Three IRIP (MCL 380.1280f)</h2>
                                <span class="b3c-box__meta">30-calendar-day statutory deadline</span>
                            </div>
                            @if (canManageMtss)
                                <form method="post" action="/counseling/mtss/${plan.planId()}">
                                    @template.layout.csrf()
                                    <input type="hidden" name="appliesToHostSchools" value="${plan.appliesToHostSchools() ? "true" : "false"}">
                                    <div class="cns-form-grid">
                                        <div class="app-field">
                                            <label class="app-field__label" for="irip-identified">Identified on</label>
                                            <input class="app-field__input b3c-num" id="irip-identified" name="iripIdentifiedOn" type="date" value="${plan.iripIdentifiedOn() != null ? plan.iripIdentifiedOn().toString() : ""}">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="irip-deadline">30-day statutory deadline</label>
                                            <output class="app-field__input b3c-num" id="irip-deadline">${plan.iripDeadlineOn() != null ? plan.iripDeadlineOn().toString() : "Not set"}</output>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="irip-focus">Literacy focus area</label>
                                            <select class="app-field__select" id="irip-focus" name="iripFocusArea">
                                                <option value="">Select focus area</option>
                                                <option value="phonemic_awareness" selected="${"phonemic_awareness".equals(plan.iripFocusArea())}">Phonemic awareness</option>
                                                <option value="phonics" selected="${"phonics".equals(plan.iripFocusArea())}">Phonics</option>
                                                <option value="fluency" selected="${"fluency".equals(plan.iripFocusArea())}">Fluency</option>
                                                <option value="vocabulary" selected="${"vocabulary".equals(plan.iripFocusArea())}">Vocabulary</option>
                                                <option value="comprehension" selected="${"comprehension".equals(plan.iripFocusArea())}">Comprehension</option>
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="irip-notified">Parent notified on</label>
                                            <input class="app-field__input b3c-num" id="irip-notified" name="iripParentNotifiedOn" type="date" value="${plan.iripParentNotifiedOn() != null ? plan.iripParentNotifiedOn().toString() : ""}">
                                        </div>
                                        <label class="app-check cns-form-grid__full">
                                            <input class="app-check__input" type="checkbox" name="iripReadAtHomeProvided" value="true" checked="${plan.iripReadAtHomeProvided()}">
                                            Read-at-Home plan provided to parent or guardian
                                        </label>
                                    </div>
                                    <div class="cns-actions-row">
                                        <a class="app-button app-button--standard" href="/counseling/mtss/${plan.planId()}/irip-print">Print family notice</a>
                                        <a class="app-button app-button--standard" href="/counseling/mtss/${plan.planId()}/irip-print?lang=es">Español</a>
                                        <a class="app-button app-button--standard" href="/counseling/mtss/${plan.planId()}/irip-print?lang=ar">العربية</a>
                                        <a class="app-button app-button--standard" href="/counseling/mtss/${plan.planId()}/irip-print?lang=bn">বাংলা</a>
                                        <button type="submit" class="app-button app-button--main">Save IRIP details</button>
                                    </div>
                                </form>
                            @else
                                <dl class="cns-dl">
                                    <div><dt>Identified on</dt><dd class="b3c-num">${plan.iripIdentifiedOn() != null ? plan.iripIdentifiedOn().toString() : "—"}</dd></div>
                                    <div><dt>30-day deadline</dt><dd class="b3c-num">${plan.iripDeadlineOn() != null ? plan.iripDeadlineOn().toString() : "—"}</dd></div>
                                    <div><dt>Literacy focus</dt><dd>${plan.focusAreaLabel()}</dd></div>
                                    <div><dt>Parent notified</dt><dd class="b3c-num">${plan.iripParentNotifiedOn() != null ? plan.iripParentNotifiedOn().toString() : "Pending"}</dd></div>
                                </dl>
                            @endif
                        </section>
                    @endif

                    <%-- 3. Progress-monitoring probes & server-rendered flat SVG trend chart --%>
                    <section class="b3c-box" aria-labelledby="mtss-probes-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="mtss-probes-title">Progress-monitoring probes and trend</h2>
                            <span class="b3c-box__meta b3c-num">${detail.probes().size()} ${detail.probes().size() == 1 ? "probe" : "probes"}</span>
                        </div>

                        @if (canManageMtss)
                            <form method="post" action="/counseling/mtss/${plan.planId()}/probes">
                                @template.layout.csrf()
                                <div class="cns-form-grid">
                                    <div class="app-field">
                                        <label class="app-field__label" for="pr-date">Probe date</label>
                                        <input class="app-field__input b3c-num" id="pr-date" name="recordedOn" type="date" value="${todayIso}" required>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="pr-score">Score (${plan.metricUnit()})</label>
                                        <input class="app-field__input b3c-num" id="pr-score" name="scoreValue" type="text" inputmode="decimal" placeholder="64.00" required>
                                    </div>
                                    <div class="app-field cns-form-grid__full">
                                        <label class="app-field__label" for="pr-note">Observation note</label>
                                        <input class="app-field__input" id="pr-note" name="observationNote" type="text" maxlength="500" placeholder="Optional probe observation">
                                    </div>
                                </div>
                                <div class="cns-actions-row">
                                    <button type="submit" class="app-button app-button--main">Record probe</button>
                                </div>
                            </form>
                        @endif

                        @if (chart.hasData())
                            <figure class="cns-chart">
                                <svg class="cns-svg" viewBox="0 0 640 240" role="img" aria-labelledby="cns-chart-title cns-chart-desc">
                                    <title id="cns-chart-title">${chart.titleText()}</title>
                                    <desc id="cns-chart-desc">${chart.descText()}</desc>
                                    @for (var gl : chart.gridLines())
                                        <line class="cns-svg__grid" x1="56" y1="${gl.y()}" x2="616" y2="${gl.y()}"/>
                                        <text class="cns-svg__label" x="48" y="${gl.y() + 4}" text-anchor="end">${gl.label()}</text>
                                    @endfor
                                    <line class="cns-svg__axis" x1="56" y1="204" x2="616" y2="204"/>
                                    <line class="cns-svg__axis" x1="56" y1="24" x2="56" y2="204"/>
                                    <text class="cns-svg__label" x="56" y="224" text-anchor="start">${chart.startDateLabel()}</text>
                                    <text class="cns-svg__label" x="616" y="224" text-anchor="end">${chart.endDateLabel()}</text>
                                    @if (chart.hasAimline())
                                        <line class="cns-svg__aimline" x1="${chart.aimX1()}" y1="${chart.aimY1()}" x2="${chart.aimX2()}" y2="${chart.aimY2()}" stroke-dasharray="4 4"/>
                                    @endif
                                    @if (!chart.polylinePoints().isEmpty())
                                        <polyline class="cns-svg__actual" points="${chart.polylinePoints()}"/>
                                    @endif
                                    @for (var pt : chart.points())
                                        <rect class="cns-svg__pt ${pt.cssModifier()}" x="${pt.rectX()}" y="${pt.rectY()}" width="6" height="6"/>
                                    @endfor
                                </svg>
                                <figcaption class="cns-chart-legend">
                                    @if (chart.hasAimline())
                                        <span><i class="cns-swatch cns-swatch--aim" aria-hidden="true"></i>Aimline (<span class="b3c-num">${chart.baselineScore().toPlainString()}</span> to <span class="b3c-num">${chart.targetScore().toPlainString()}</span>)</span>
                                    @endif
                                    <span><i class="cns-swatch cns-swatch--actual" aria-hidden="true"></i>Actual probes (${chart.metricUnit()})</span>
                                </figcaption>
                            </figure>
                        @endif

                        @if (detail.probes().isEmpty())
                            <p class="b3c-note">No progress-monitoring probes recorded yet.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Progress monitoring probe data table">
                                <table class="b3c-table-wide cns-stack">
                                    <caption class="b3c-sr-only">Progress monitoring probe data</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Date</th>
                                            <th scope="col" class="b3c-table-wide__num">Score</th>
                                            <th scope="col" class="b3c-table-wide__num">Aimline</th>
                                            <th scope="col">Trend</th>
                                            <th scope="col">Observation</th>
                                            @if (canManageMtss)
                                                <th scope="col">Actions</th>
                                            @endif
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var pr : detail.probes())
                                            <tr>
                                                <td class="b3c-num" data-label="Date">${pr.recordedOn().toString()}</td>
                                                <td class="b3c-table-wide__num b3c-num" data-label="Score">${pr.scoreValue().toPlainString()}</td>
                                                <td class="b3c-table-wide__num b3c-num" data-label="Aimline">${pr.targetAimlineValue() != null ? pr.targetAimlineValue().toPlainString() : "—"}</td>
                                                <td data-label="Trend">
                                                    @if ("above_aimline".equals(pr.trendStatus()))
                                                        <span class="b3c-chip b3c-chip--ok">Above aimline</span>
                                                    @elseif ("on_aimline".equals(pr.trendStatus()))
                                                        <span class="b3c-chip b3c-chip--info">On aimline</span>
                                                    @elseif ("below_aimline".equals(pr.trendStatus()))
                                                        <span class="b3c-chip b3c-chip--warn">Below aimline</span>
                                                    @else
                                                        <span class="b3c-chip">Flat</span>
                                                    @endif
                                                </td>
                                                <td data-label="Observation" data-pii-blur="true">${pr.observationNote() != null ? pr.observationNote() : "—"}</td>
                                                @if (canManageMtss)
                                                    <td class="b3c-table-wide__actions" data-label="Actions">
                                                        <form class="cns-inline-form" method="post" action="/counseling/mtss/${plan.planId()}/probes/${pr.id()}/void">
                                                            @template.layout.csrf()
                                                            <button type="submit" class="app-button app-button--text">Void</button>
                                                        </form>
                                                    </td>
                                                @endif
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>

                    <%-- 4. Delivery fidelity log --%>
                    <section class="b3c-box" aria-labelledby="mtss-fidelity-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="mtss-fidelity-title">Delivery fidelity log</h2>
                            <span class="b3c-box__meta b3c-num">${detail.totalDeliveredMinutes()} / ${detail.totalPlannedMinutes()} min delivered</span>
                        </div>
                        @if (canManageMtss)
                            <form method="post" action="/counseling/mtss/${plan.planId()}/fidelity">
                                @template.layout.csrf()
                                <div class="cns-form-grid">
                                    <div class="app-field">
                                        <label class="app-field__label" for="fid-date">Session date</label>
                                        <input class="app-field__input b3c-num" id="fid-date" name="sessionDate" type="date" value="${todayIso}" required>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="fid-att">Attendance</label>
                                        <select class="app-field__select" id="fid-att" name="studentAttendance" required>
                                            <option value="present">Present</option>
                                            <option value="absent">Absent</option>
                                            <option value="tardy">Tardy</option>
                                            <option value="session_cancelled">Session cancelled</option>
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="fid-plan">Planned minutes</label>
                                        <input class="app-field__input b3c-num" id="fid-plan" name="plannedMinutes" type="number" inputmode="numeric" min="1" max="480" value="30" required>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="fid-deliv">Delivered minutes</label>
                                        <input class="app-field__input b3c-num" id="fid-deliv" name="deliveredMinutes" type="number" inputmode="numeric" min="0" max="480" value="30" required>
                                    </div>
                                    <label class="app-check cns-form-grid__full">
                                        <input class="app-check__input" type="checkbox" name="fidelityMet" value="true" checked>
                                        Fidelity met (intervention delivered as designed)
                                    </label>
                                    <div class="app-field cns-form-grid__full">
                                        <label class="app-field__label" for="fid-notes">Session notes</label>
                                        <input class="app-field__input" id="fid-notes" name="notes" type="text" maxlength="500">
                                    </div>
                                </div>
                                <div class="cns-actions-row">
                                    <button type="submit" class="app-button app-button--main">Log session</button>
                                </div>
                            </form>
                        @endif

                        @if (detail.fidelityLogs().isEmpty())
                            <p class="b3c-note">No delivery fidelity sessions logged yet.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Delivery fidelity sessions">
                                <table class="b3c-table-wide cns-stack">
                                    <caption class="b3c-sr-only">Delivery fidelity sessions</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Date</th>
                                            <th scope="col" class="b3c-table-wide__num">Planned</th>
                                            <th scope="col" class="b3c-table-wide__num">Delivered</th>
                                            <th scope="col">Attendance</th>
                                            <th scope="col">Fidelity</th>
                                            <th scope="col">Provider</th>
                                            <th scope="col">Notes</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var fl : detail.fidelityLogs())
                                            <tr>
                                                <td class="b3c-num" data-label="Date">${fl.sessionDate().toString()}</td>
                                                <td class="b3c-table-wide__num b3c-num" data-label="Planned">${fl.plannedMinutes()} min</td>
                                                <td class="b3c-table-wide__num b3c-num" data-label="Delivered">${fl.deliveredMinutes()} min</td>
                                                <td data-label="Attendance"><span class="b3c-chip">${fl.attendanceLabel()}</span></td>
                                                <td data-label="Fidelity">
                                                    @if (fl.fidelityMet())
                                                        <span class="b3c-chip b3c-chip--ok">Met</span>
                                                    @else
                                                        <span class="b3c-chip b3c-chip--warn">Not met</span>
                                                    @endif
                                                </td>
                                                <td data-label="Provider">${fl.providerName()}</td>
                                                <td data-label="Notes" data-pii-blur="true">${fl.notes() != null ? fl.notes() : "—"}</td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>
                </div>

                <%-- Side column: Plan metrics, Team, Child Find referral handoff --%>
                <aside class="cns-page" aria-label="Intervention metrics and handoff">
                    <dl class="b3c-figures cns-figures--side" aria-label="Plan metrics">
                        <div class="${detail.fidelityDeliveryPct() == null ? "" : (detail.fidelityDeliveryPct().doubleValue() >= 80.0 ? "cns-fig--ok" : (detail.fidelityDeliveryPct().doubleValue() >= 60.0 ? "cns-fig--warn" : "cns-fig--danger"))}">
                            <dt>Fidelity delivered</dt>
                            <dd class="b3c-num">${detail.fidelityDeliveryPct() != null ? detail.fidelityDeliveryPct().toPlainString() + "%" : "—"}</dd>
                        </div>
                        <div>
                            <dt>Probes logged</dt>
                            <dd class="b3c-num">${detail.probes().size()}</dd>
                        </div>
                        <div class="${plan.probeOverdue() ? "cns-fig--danger" : ""}">
                            <dt>Days since probe</dt>
                            <dd class="b3c-num">${plan.daysSinceLastProbe()}</dd>
                        </div>
                        <div>
                            <dt>Weeks in tier</dt>
                            <dd class="b3c-num">${detail.weeksInTier()}</dd>
                        </div>
                    </dl>

                    <section class="b3c-box" aria-labelledby="mtss-team-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="mtss-team-title">Intervention team</h2>
                        </div>
                        <ul class="cns-team-list">
                            @for (var member : detail.team())
                                <li>
                                    <span>${member.staffName()} <span class="b3c-chip">${member.staffRoleLabel()}</span></span>
                                    @if (canManageMtss)
                                        <form class="cns-inline-form" method="post" action="/counseling/mtss/${plan.planId()}/staff/${member.id()}/end">
                                            @template.layout.csrf()
                                            <button type="submit" class="app-button app-button--text">End</button>
                                        </form>
                                    @endif
                                </li>
                            @endfor
                        </ul>
                        @if (canManageMtss && !detail.availableStaff().isEmpty())
                            <form method="post" action="/counseling/mtss/${plan.planId()}/staff">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="team-user">Add staff member</label>
                                    <select class="app-field__select" id="team-user" name="userId" required>
                                        @for (var st : detail.availableStaff())
                                            <option value="${st.userId()}">${st.displayName()}</option>
                                        @endfor
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="team-role">Role</label>
                                    <select class="app-field__select" id="team-role" name="staffRole" required>
                                        <option value="co_interventionist">Co-interventionist</option>
                                        <option value="lead_interventionist">Lead interventionist</option>
                                        <option value="counselor">Counselor</option>
                                        <option value="classroom_teacher">Classroom teacher</option>
                                        <option value="social_worker">Social worker</option>
                                    </select>
                                </div>
                                <div class="cns-actions-row">
                                    <button type="submit" class="app-button app-button--standard">Add</button>
                                </div>
                            </form>
                        @endif
                    </section>

                    @if (canRefer)
                        <section class="b3c-box" aria-labelledby="mtss-refer-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="mtss-refer-title">Child Find / Special Ed referral</h2>
                            </div>
                            <p class="b3c-note">Captures active tier, duration, fidelity %, and all probe points as a frozen evidence snapshot for Section 504 or IDEA evaluation. Tier-3 confidential counselor notes are never included.</p>
                            <form method="post" action="/counseling/mtss/${plan.planId()}/child-find-referral">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="cf-type">Referral type</label>
                                    <select class="app-field__select" id="cf-type" name="referralType" required>
                                        <option value="iep_evaluation">IDEA IEP evaluation</option>
                                        <option value="plan_504">Section 504 evaluation</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="cf-concern">Concern summary</label>
                                    <textarea class="app-field__input app-field__input--multiline" id="cf-concern" name="concernSummary" rows="3" required placeholder="Summarize intervention response and evaluation concern"></textarea>
                                </div>
                                <div class="cns-actions-row">
                                    <button type="submit" class="app-button app-button--standard">Refer for 504 / IEP evaluation</button>
                                </div>
                            </form>
                        </section>
                    @endif
                </aside>
            </div>
        </div>
    `
)
