@import java.math.BigDecimal
@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceComplianceDashboard
@import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceComplianceRow
@import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceDeliverySession
@import org.hydrogen.web.sped.SpedLabels
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param ServiceComplianceDashboard dashboard
@param List<ServiceComplianceRow> rows
@param List<ServiceDeliverySession> recentSessions
@param BigDecimal overallFulfillmentPct
@param String fromDate
@param String toDate
@param boolean belowTargetOnly
@param String today
@param boolean canCosign = false
@param String notice = null
@param boolean canViewCaseload = true
@param boolean canViewCompliance = true
@param boolean canViewReferrals = false
@param boolean canViewMdr = false
@param boolean canViewServices = true
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
@param boolean canViewEl = false
@param boolean canViewPrograms = false
@param boolean canViewStability = false
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = false
@param boolean canManageSettings = false
<%-- Related-service delivery compliance variance desk and tablet-friendly single/group session logger. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Ed · Service Logs",
    districtName = districtName,
    schoolName = "Special Education",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    heading = "Service delivery logs",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${rows.size()}</b> prescribed service line(s) · <b class="b3c-num">${overallFulfillmentPct.toPlainString()}%</b> delivered</span>`,
    headerActions = @`
        @if (canCosign)
            <a class="app-button app-button--standard" href="/sped/services/cosign">@template.layout.icon(name = "supervisor_account")Co-sign queue (<span class="b3c-num">${dashboard.pendingCosignCount()}</span>)</a>
        @endif
        <a class="app-button app-button--main" href="#service-session-logger">@template.layout.icon(name = "add")Log service session</a>
    `,
    pivots = @`
        @template.sped.pivots(
            current = "services",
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

            @if (dashboard.belowTargetCount() > 0 || dashboard.pendingCosignCount() > 0)
                <div class="sped-banner sped-banner--warn" role="status">
                    <div>
                        <p class="sped-banner__title">Service delivery attention items</p>
                        <p class="sped-banner__text">
                            <span class="b3c-num">${dashboard.belowTargetCount()}</span> service line(s) are below target or owe makeup minutes, and
                            <span class="b3c-num">${dashboard.pendingCosignCount()}</span> supervised session(s) await clinical co-sign.
                        </p>
                    </div>
                    @if (canCosign && dashboard.pendingCosignCount() > 0)
                        <a class="app-button app-button--standard" href="/sped/services/cosign">@template.layout.icon(name = "rate_review")Open co-sign queue</a>
                    @endif
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Service delivery compliance summary">
                <div class="${overallFulfillmentPct.compareTo(new BigDecimal("95.0")) >= 0 ? "sped-fig--ok" : (overallFulfillmentPct.compareTo(new BigDecimal("80.0")) >= 0 ? "sped-fig--warn" : "sped-fig--danger")}">
                    <dt>Overall fulfillment</dt>
                    <dd class="b3c-num">${overallFulfillmentPct.toPlainString()}%</dd>
                </div>
                <div class="${dashboard.belowTargetCount() > 0 ? "sped-fig--danger" : "sped-fig--ok"}">
                    <dt>Lines below target</dt>
                    <dd class="b3c-num">${dashboard.belowTargetCount()}</dd>
                </div>
                <div class="${dashboard.totalMakeupOwedMinutes().compareTo(BigDecimal.ZERO) > 0 ? "sped-fig--warn" : "sped-fig--ok"}">
                    <dt>Makeup minutes owed</dt>
                    <dd class="b3c-num">${dashboard.totalMakeupOwedMinutes().toPlainString()} min</dd>
                </div>
                <div class="${dashboard.pendingCosignCount() > 0 ? "sped-fig--warn" : ""}">
                    <dt>Pending co-sign</dt>
                    <dd class="b3c-num">${dashboard.pendingCosignCount()}</dd>
                </div>
            </dl>

            <nav class="sped-subnav" aria-label="Service delivery sections">
                <a class="app-button app-button--main" href="/sped/services" aria-current="page">@template.layout.icon(name = "timer")Compliance meter</a>
                <a class="app-button app-button--standard" href="#service-session-logger">@template.layout.icon(name = "group")Single / group logger</a>
                @if (canCosign)
                    <a class="app-button app-button--standard" href="/sped/services/cosign">@template.layout.icon(name = "supervisor_account")Supervisor co-sign queue</a>
                @endif
            </nav>

            <form method="get" action="/sped/services" class="b3c-filter" role="search" aria-label="Filter service delivery compliance">
                <div class="app-field">
                    <label class="app-field__label" for="svc-from">From date</label>
                    <input id="svc-from" class="app-field__input b3c-num" type="date" name="fromDate" value="${fromDate}">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="svc-to">To date</label>
                    <input id="svc-to" class="app-field__input b3c-num" type="date" name="toDate" value="${toDate}">
                </div>
                <label class="app-check">
                    <input class="app-check__input" type="checkbox" name="belowTargetOnly" value="true" checked="${belowTargetOnly}">
                    <span>Below target or makeup owed only</span>
                </label>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--text" href="/sped/services">Reset</a>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="svc-compliance-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="svc-compliance-title">Prescribed vs. delivered compliance variance</h2>
                    <span class="b3c-box__meta b3c-num">${rows.size()} active service line(s)</span>
                </div>
                @if (rows.isEmpty())
                    <p class="b3c-box__empty">No active related-service prescriptions match the current filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="svc-compliance-title">
                        <table class="b3c-table-wide sped-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Prescribed versus delivered service minutes compliance</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Service &amp; provider</th>
                                    <th scope="col">Prescribed</th>
                                    <th scope="col">Delivered</th>
                                    <th scope="col">Fulfillment</th>
                                    <th scope="col">Variance / makeup</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : rows)
                                    !{int pctInt = Math.max(0, Math.min(100, row.compliancePct().intValue()));
                                      String meterMod = pctInt >= 95 ? "sped-progress--ok" : (pctInt >= 80 ? "sped-progress--warn" : "sped-progress--danger");}
                                    <tr>
                                        <td class="admin-list__name" data-label="Student">
                                            <a href="/students/${row.studentId()}/sped?planId=${row.supportPlanId()}"><span data-pii-blur>${row.studentDisplayName()}</span></a>
                                            <span class="sped-subline"><span class="b3c-num" data-pii-blur>${row.studentSisId()}</span> · ${row.schoolName()}</span>
                                        </td>
                                        <td data-label="Service &amp; provider">
                                            <strong>${row.serviceType()}</strong>
                                            <span class="sped-subline">${row.primaryProviderName() != null ? row.primaryProviderName() : "Assigned provider"} · <span class="b3c-num">${row.sessionCount()}</span> session(s)</span>
                                        </td>
                                        <td class="b3c-num" data-label="Prescribed">${row.prescribedMinutesPerPeriod().toPlainString()} min ${SpedLabels.serviceFrequency(row.frequencyUnit())}</td>
                                        <td class="b3c-num" data-label="Delivered">${row.deliveredMinutes().toPlainString()} min</td>
                                        <td data-label="Fulfillment">
                                            <div class="sped-meter">
                                                <progress class="sped-progress ${meterMod}" value="${pctInt}" max="100" aria-label="${row.compliancePct().toPlainString()} percent fulfilled"></progress>
                                                <span class="b3c-num">${row.compliancePct().toPlainString()}%</span>
                                            </div>
                                        </td>
                                        <td data-label="Variance / makeup">
                                            <span class="b3c-num">${row.varianceMinutes().toPlainString()} min</span>
                                            @if (row.makeupOwedMinutes().compareTo(BigDecimal.ZERO) > 0)
                                                <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "warning")<span class="b3c-num">${row.makeupOwedMinutes().toPlainString()}</span> min owed</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")0 min owed</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <a class="app-button app-button--text" href="/students/${row.studentId()}/sped?planId=${row.supportPlanId()}">Open plan</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section id="service-session-logger" class="b3c-box sped-touch" aria-labelledby="svc-logger-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="svc-logger-title">Single or group service session logger</h2>
                    <span class="b3c-box__meta">Select one student for an individual session or multiple students to log a linked group session</span>
                </div>
                @if (dashboard.rows().isEmpty())
                    <p class="b3c-note">No active service prescriptions are available in your caseload to log sessions against.</p>
                @else
                    <form method="post" action="/sped/services/sessions">
                        @template.layout.csrf()
                        <div class="sped-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="log-date">Session date</label>
                                <input id="log-date" class="app-field__input b3c-num" type="date" name="sessionDate" value="${today}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="log-mode">Delivery mode</label>
                                <select id="log-mode" class="app-field__select" name="deliveryMode" required>
                                    <option value="individual">Individual</option>
                                    <option value="small_group">Small group</option>
                                    <option value="push_in">Push-in classroom</option>
                                    <option value="consult">Indirect / consult</option>
                                    <option value="teletherapy">Teletherapy</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="log-start">Start time</label>
                                <input id="log-start" class="app-field__input b3c-num" type="time" name="startTimeLocal">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="log-end">End time</label>
                                <input id="log-end" class="app-field__input b3c-num" type="time" name="endTimeLocal">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="log-default-mins">Default duration (minutes)</label>
                                <input id="log-default-mins" class="app-field__input b3c-num" type="number" step="0.5" min="0" max="480" inputmode="decimal" name="deliveredMinutes" value="30">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="log-default-cpt">Default CPT / HCPCS code (optional)</label>
                                <input id="log-default-cpt" class="app-field__input b3c-num" type="text" name="cptHcpcsCode" maxlength="16" placeholder="e.g. 92507 or 92508">
                            </div>
                        </div>

                        <fieldset>
                            <legend>Students in this session</legend>
                            <ul class="sped-session-list">
                                @for (var row : dashboard.rows())
                                    <li class="sped-session-card">
                                        <div class="sped-session-card__head">
                                            <label class="app-check">
                                                <input class="app-check__input" type="checkbox" name="selectedServiceKeys" value="${row.supportPlanId()}:${row.planServiceMinutesId()}">
                                                <strong data-pii-blur>${row.studentDisplayName()}</strong>
                                            </label>
                                            <span class="sped-subline">
                                                <span class="b3c-num" data-pii-blur>${row.studentSisId()}</span> · ${row.serviceType()} · <span class="b3c-num">${row.prescribedMinutesPerPeriod().toPlainString()} min ${SpedLabels.serviceFrequency(row.frequencyUnit())}</span>
                                            </span>
                                        </div>
                                        <div class="sped-form-grid">
                                            <div class="app-field">
                                                <label class="app-field__label" for="st-${row.planServiceMinutesId()}">Outcome</label>
                                                <select id="st-${row.planServiceMinutesId()}" class="app-field__select" name="status_${row.planServiceMinutesId()}">
                                                    <option value="delivered">Delivered</option>
                                                    <option value="partial">Partial</option>
                                                    <option value="student_absent">Student absent</option>
                                                    <option value="provider_absent">Provider absent</option>
                                                    <option value="school_closed">School closed</option>
                                                    <option value="field_trip_testing">Field trip or testing</option>
                                                    <option value="refused">Student refused</option>
                                                </select>
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="min-${row.planServiceMinutesId()}">Minutes delivered</label>
                                                <input id="min-${row.planServiceMinutesId()}" class="app-field__input b3c-num" type="number" step="0.5" min="0" max="480" inputmode="decimal" name="minutes_${row.planServiceMinutesId()}" placeholder="Uses default duration">
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="owed-${row.planServiceMinutesId()}">Makeup owed (minutes)</label>
                                                <input id="owed-${row.planServiceMinutesId()}" class="app-field__input b3c-num" type="number" step="0.5" min="0" max="480" inputmode="decimal" name="makeupOwed_${row.planServiceMinutesId()}" value="0">
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="icd-${row.planServiceMinutesId()}">ICD-10 code (optional)</label>
                                                <input id="icd-${row.planServiceMinutesId()}" class="app-field__input b3c-num" type="text" name="icd10_${row.planServiceMinutesId()}" maxlength="16" placeholder="e.g. F80.9">
                                            </div>
                                            <div class="app-field sped-form-grid__full">
                                                <label class="app-field__label" for="note-${row.planServiceMinutesId()}">Objective session note</label>
                                                <textarea id="note-${row.planServiceMinutesId()}" class="app-field__input app-field__input--multiline" name="note_${row.planServiceMinutesId()}" rows="2" maxlength="1000" data-pii-blur></textarea>
                                            </div>
                                        </div>
                                    </li>
                                @endfor
                            </ul>
                        </fieldset>

                        <div class="sped-sticky-bar">
                            <span class="b3c-note">All selected students save atomically; multi-student entries share a linked group session key.</span>
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save service session</button>
                        </div>
                    </form>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="svc-recent-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="svc-recent-title">Recent logged sessions</h2>
                    <span class="b3c-box__meta b3c-num">${recentSessions.size()} session(s)</span>
                </div>
                @if (recentSessions.isEmpty())
                    <p class="b3c-box__empty">No recent non-voided related-service sessions found.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="svc-recent-title">
                        <table class="b3c-table-wide sped-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Recent logged related-service sessions</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Date</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Service &amp; mode</th>
                                    <th scope="col">Delivered</th>
                                    <th scope="col">Co-sign</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var s : recentSessions)
                                    <tr>
                                        <td class="b3c-num" data-label="Date">${s.sessionDate() != null ? s.sessionDate().toString() : "—"}</td>
                                        <td class="admin-list__name" data-label="Student">
                                            <span data-pii-blur>${s.studentDisplayName()}</span>
                                            <span class="sped-subline b3c-num" data-pii-blur>${s.studentSisId()}</span>
                                        </td>
                                        <td data-label="Service &amp; mode">
                                            ${s.serviceType()} · ${SpedLabels.serviceSetting(s.deliveryMode())}
                                            @if (s.groupSize() > 1)
                                                <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "group")Group of <span class="b3c-num">${s.groupSize()}</span></span>
                                            @endif
                                        </td>
                                        <td class="b3c-num" data-label="Delivered">${s.deliveredMinutes().toPlainString()} min (${SpedLabels.deliveryStatus(s.sessionStatus())})</td>
                                        <td data-label="Co-sign">
                                            @if ("cosigned".equalsIgnoreCase(s.cosignStatus()))
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "verified")${SpedLabels.deliveryStatus(s.cosignStatus())}</span>
                                            @elseif ("pending_cosign".equalsIgnoreCase(s.cosignStatus()))
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "hourglass_empty")${SpedLabels.deliveryStatus(s.cosignStatus())}</span>
                                            @elseif ("returned_for_revision".equalsIgnoreCase(s.cosignStatus()))
                                                <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "undo")${SpedLabels.deliveryStatus(s.cosignStatus())}</span>
                                            @else
                                                <span class="b3c-chip">Not required</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <form method="post" action="/sped/services/sessions/${s.id()}/void" class="sped-inline-form">
                                                @template.layout.csrf()
                                                <input type="hidden" name="voidReason" value="Voided from Service Delivery Desk">
                                                <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "block")Void</button>
                                            </form>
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
