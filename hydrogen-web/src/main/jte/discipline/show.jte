@import java.util.Map
@import org.hydrogen.domain.discipline.DisciplineModels.IncidentDetail
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param IncidentDetail detail
@param boolean canManage
@param Map<String, String> actionTypes
@param Map<String, String> statuses
@param Map<String, String> notificationMethods
@param String todayIso
@param String notice = null
@param String error = null
@param Map<Long, String> actionStatuses = Map.of()
!{var inc = detail.incident();}
@template.layout.b3c_shell(
    pageTitle = "Incident " + inc.incidentNumber(),
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Discipline",
    heading = "Incident " + inc.incidentNumber(),
    stepper = @`<a class="b3c-step" href="/discipline">‹ Discipline Console</a>`,
    extraCss = "/css/students.css,/css/discipline.css",
    main = @`
        <div class="disc-page">
            @if (notice != null && !notice.isBlank())
                <div class="sx-notice" role="status">${notice}</div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            @if (inc.ideaMdrRequired())
                <div class="disc-alert" role="alert">
                    <p class="disc-alert__title">IDEA Manifestation Determination Review (MDR) required</p>
                    <p>A student with an active IEP or 504 plan has reached 10.00 or more cumulative school-year removal days. Coordinate with the Special Education team within 10 school days under 34 CFR 300.530.</p>
                </div>
            @endif

            <section class="b3c-box" aria-labelledby="inc-summary-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="inc-summary-title">${inc.behaviorLabel()}</h2>
                    <span class="b3c-box__meta">
                        <span class="b3c-chip">${inc.statusLabel()}</span>
                        <span class="b3c-chip${!"minor".equals(inc.severity()) ? " b3c-chip--warn" : ""}">${inc.severityLabel()}</span>
                        @if (inc.seclusionUsed())<span class="b3c-chip b3c-chip--warn">Seclusion (PA 394)</span>@endif
                        @if (inc.restraintUsed())<span class="b3c-chip b3c-chip--warn">Restraint (PA 394)</span>@endif
                        @if (inc.seclusionUsed() || inc.restraintUsed())
                            <a class="app-button app-button--standard" href="/discipline/seclusion-restraint?incidentId=${inc.id()}">MCL 380.1307 Log</a>
                        @endif
                    </span>
                </div>
                <p class="disc-meta">
                    <span>Date: <strong class="b3c-num">${inc.occurredOn().toString()}</strong>@if (inc.occurredTime() != null) at <span class="b3c-num">${inc.occurredTime()}</span>@endif</span>
                    <span>School: <strong>${inc.schoolName()}</strong></span>
                    <span>Location: <strong>${inc.locationLabel()}</strong></span>
                    <span>Logged by: <strong>${detail.reportedByName()}</strong></span>
                </p>
                <p class="disc-summary-text" data-pii-blur>${inc.summary()}</p>

                @if (canManage)
                    <form method="post" action="/discipline/${inc.id()}/status" class="disc-inline-form disc-inline-form--spaced">
                        @template.layout.csrf()
                        <label for="inc-status">Status:</label>
                        <select id="inc-status" name="status">
                            @for (var st : statuses.entrySet())
                                <option value="${st.getKey()}" selected="${st.getKey().equals(inc.status())}">${st.getValue()}</option>
                            @endfor
                        </select>
                        <button type="submit" class="app-button app-button--standard">Update status</button>
                    </form>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="inc-participants-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="inc-participants-title">Participants &amp; family contact</h2>
                    <span class="b3c-box__meta b3c-num">${detail.participants().size()} student(s)</span>
                </div>
                <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Incident participants">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Incident participants</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Role</th>
                                <th scope="col">Support Plan / YTD Removal</th>
                                <th scope="col">Parent Notification</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var p : detail.participants())
                                <tr>
                                    <td class="admin-list__name">
                                        <a href="/students/${p.studentId()}/discipline" data-pii-blur>${p.studentDisplayName()}</a>
                                        <span class="b3c-quiet b3c-num" data-pii-blur> · ${p.sisId()}</span>
                                    </td>
                                    <td><span class="b3c-chip">${p.roleLabel()}</span></td>
                                    <td>
                                        <span class="b3c-num">${p.cumulativeRemovalDaysYtd().toPlainString()} days YTD</span>
                                        @if (p.hasActiveSupportPlan())
                                            <span class="b3c-chip b3c-chip--plan">${p.activePlanType().toUpperCase()}</span>
                                        @endif
                                        @if (p.ideaMdrThresholdReached())
                                            <span class="b3c-chip b3c-chip--warn">10-day MDR</span>
                                        @endif
                                    </td>
                                    <td>
                                        @if (p.parentNotified())
                                            <span class="b3c-chip b3c-chip--ok">Notified (${p.notificationMethodLabel()})</span>
                                        @elseif (canManage)
                                            <form method="post" action="/discipline/${inc.id()}/participants/${p.id()}/notify" class="disc-inline-form">
                                                @template.layout.csrf()
                                                <select name="method" aria-label="Notification method">
                                                    @for (var m : notificationMethods.entrySet())
                                                        <option value="${m.getKey()}">${m.getValue()}</option>
                                                    @endfor
                                                </select>
                                                <button type="submit" class="app-button app-button--standard">Mark notified</button>
                                            </form>
                                        @else
                                            <span class="b3c-quiet">Pending</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="inc-actions-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="inc-actions-title">Actions &amp; restorative dispositions</h2>
                    <span class="b3c-box__meta b3c-num">${detail.actions().size()} recorded</span>
                </div>
                @if (detail.actions().isEmpty())
                    <p class="b3c-box__empty">No disciplinary or restorative actions recorded yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Recorded actions">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Recorded disciplinary and restorative actions</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Action</th>
                                    <th scope="col" class="b3c-table-wide__num">Removal days</th>
                                    <th scope="col">Dates</th>
                                    <th scope="col">IDEA MDR</th>
                                    <th scope="col">Restorative plan / notes</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var a : detail.actions())
                                    <tr>
                                        <td class="admin-list__name"><span data-pii-blur>${a.studentDisplayName()}</span></td>
                                        <td><strong>${a.actionTypeLabel()}</strong></td>
                                        <td class="b3c-table-wide__num b3c-num">${a.removalDays().toPlainString()}</td>
                                        <td class="b3c-num">@if (a.startsOn() != null)${a.startsOn().toString()}@if (a.endsOn() != null) → ${a.endsOn().toString()}@endif@else —@endif</td>
                                        <td>
                                            !{String actStatus = actionStatuses.getOrDefault(a.id(), "executed");}
                                            @if (a.ideaMdrRequired())
                                                @if (a.ideaMdrCompletedOn() != null)
                                                    <span class="b3c-chip b3c-chip--ok">Completed <span class="b3c-num">${a.ideaMdrCompletedOn().toString()}</span></span>
                                                    @if ("reversed_manifestation".equals(actStatus))
                                                        <span class="b3c-chip">Reversed (Manifestation)</span>
                                                    @elseif ("iaes_45d".equals(actStatus))
                                                        <span class="b3c-chip b3c-chip--warn">45-Day IAES</span>
                                                    @endif
                                                @else
                                                    @if ("iaes_45d".equals(actStatus))
                                                        <span class="b3c-chip b3c-chip--warn">45-Day IAES</span>
                                                    @elseif ("pending_mdr_hold".equals(actStatus))
                                                        <span class="b3c-chip b3c-chip--warn">Pending MDR Hold</span>
                                                    @else
                                                        <span class="b3c-chip b3c-chip--warn">MDR Required</span>
                                                    @endif
                                                    <a class="app-button app-button--standard" href="/students/${a.studentId()}/sped">SpEd MDR Workflow</a>
                                                @endif
                                            @else
                                                <span class="b3c-quiet">—</span>
                                            @endif
                                        </td>
                                        <td><span data-pii-blur>${a.restorativePlan() != null ? a.restorativePlan() : "—"}</span></td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (canManage && !detail.participants().isEmpty())
                <section class="b3c-box" aria-labelledby="add-action-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="add-action-title">Record action or restorative disposition</h2>
                        <span class="b3c-box__meta">Automatically checks IDEA 10-day MDR threshold</span>
                    </div>
                    <form method="post" action="/discipline/${inc.id()}/actions" class="disc-form-grid">
                        @template.layout.csrf()
                        <div class="sx-field">
                            <label for="act-student">Student</label>
                            <select id="act-student" name="studentId" required>
                                @for (var p : detail.participants())
                                    <option value="${p.studentId()}">${p.studentDisplayName()} (${p.sisId()})</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="act-type">Action type</label>
                            <select id="act-type" name="actionType" required>
                                @for (var t : actionTypes.entrySet())
                                    <option value="${t.getKey()}">${t.getValue()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="act-days">Removal days (0.00 for restorative / non-removal)</label>
                            <input id="act-days" type="text" name="removalDays" value="0.00" required>
                        </div>
                        <div class="sx-field">
                            <label for="act-start">Start date (optional)</label>
                            <input id="act-start" type="date" name="startsOn" value="${todayIso}">
                        </div>
                        <div class="sx-field">
                            <label for="act-end">End date (optional)</label>
                            <input id="act-end" type="date" name="endsOn">
                        </div>
                        <div class="sx-field disc-form-grid__full">
                            <label for="act-plan">Restorative plan / disposition details</label>
                            <textarea id="act-plan" name="restorativePlan" rows="2" maxlength="1000"></textarea>
                        </div>
                        <div class="sx-actions disc-form-grid__full">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Record action</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
