@import java.time.LocalDate
@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.discipline.DisciplineModels.StudentOption
@import org.hydrogen.domain.discipline.SeclusionRestraintModels.SeclusionRestraintDeskView
@import org.hydrogen.domain.discipline.SeclusionRestraintModels.StaffObserverOption
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param SeclusionRestraintDeskView desk
@param List<SchoolOption> schools
@param List<StudentOption> students
@param List<StaffObserverOption> observers
@param Map<String, String> eventKinds
@param Map<String, String> prohibitedKinds
@param Map<String, String> eipStatuses
@param String todayIso
@param String notice = null
@param String error = null
@param Long preselectedIncidentId = null
!{var metrics = desk.metrics();}
!{LocalDate todayDate = LocalDate.parse(todayIso);}
@template.layout.b3c_shell(
    pageTitle = "Seclusion & Restraint (MCL 380.1307)",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Discipline",
    heading = "Emergency Seclusion & Restraint (MCL 380.1307)",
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

            @if (metrics.prohibitedEscalationsCount() > 0)
                <div class="disc-alert" role="alert">
                    <p class="disc-alert__title">@template.layout.icon(name = "warning") Urgent Compliance Escalation: ${metrics.prohibitedEscalationsCount()} Prohibited Practice Event(s)</p>
                    <p>Prone, mechanical, chemical, or corporal holds are strictly prohibited under MCL 380.1307b. Immediate district review and parent notification are required.</p>
                </div>
            @endif

            <div class="b3c-figures">
                <div class="b3c-fig">
                    <span class="b3c-fig__lbl">Logged Events</span>
                    <span class="b3c-fig__val b3c-num">${metrics.totalEvents()}</span>
                    <span class="b3c-quiet">${metrics.seclusionCount()} seclusion · ${metrics.restraintCount()} restraint</span>
                </div>
                <div class="b3c-fig${metrics.overdueWrittenReportsCount() > 0 ? " disc-fig--danger" : " disc-fig--ok"}">
                    <span class="b3c-fig__lbl">Overdue Written Reports</span>
                    <span class="b3c-fig__val b3c-num">${metrics.overdueWrittenReportsCount()}</span>
                    <span class="b3c-quiet">Due min(next school day, +7d)</span>
                </div>
                <div class="b3c-fig${metrics.prohibitedEscalationsCount() > 0 ? " disc-fig--danger" : " disc-fig--ok"}">
                    <span class="b3c-fig__lbl">Prohibited Escalations</span>
                    <span class="b3c-fig__val b3c-num">${metrics.prohibitedEscalationsCount()}</span>
                    <span class="b3c-quiet">MCL 380.1307b guard</span>
                </div>
                <div class="b3c-fig${metrics.eipRequiredEventsCount() > 0 ? " disc-fig--warn" : " disc-fig--ok"}">
                    <span class="b3c-fig__lbl">Active EIPs / Pattern Flags</span>
                    <span class="b3c-fig__val b3c-num">${metrics.activeEipCount()} / ${metrics.eipRequiredEventsCount()}</span>
                    <span class="b3c-quiet">EIP required at 2+ events</span>
                </div>
            </div>

            <div class="disc-filters">
                <a class="app-button app-button--standard" href="/discipline/seclusion-restraint/export.csv">@template.layout.icon(name = "download")Export Annual MCL 380.1307f Disaggregated CSV</a>
            </div>

            <section class="b3c-box b3c-box--flush" aria-labelledby="sr-events-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="sr-events-title">Emergency Seclusion &amp; Restraint Events</h2>
                    <span class="b3c-box__meta b3c-num">${desk.events().size()} recorded</span>
                </div>
                @if (desk.events().isEmpty())
                    <p class="b3c-box__empty">No emergency seclusion or restraint events logged in your scope.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Seclusion and restraint event log">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Seclusion and restraint event log</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Event / Student</th>
                                    <th scope="col">Kind &amp; Duration</th>
                                    <th scope="col">Observation &amp; Safety</th>
                                    <th scope="col">Parent Notice Timers</th>
                                    <th scope="col">Debrief &amp; EIP</th>
                                    <th scope="col">Statutory Report PDF</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var ev : desk.events())
                                    <tr>
                                        <td class="admin-list__name">
                                            <strong class="b3c-num">SR-${ev.id()}</strong>
                                            <span data-pii-blur>${ev.studentDisplayName()}</span>
                                            <span class="b3c-quiet b3c-num" data-pii-blur> · ${ev.studentSisId()}</span>
                                            <div class="b3c-quiet">${ev.schoolName()}</div>
                                        </td>
                                        <td>
                                            <strong>${ev.eventKindLabel()}</strong>
                                            <div class="b3c-num b3c-quiet">${ev.durationMinutes()} min</div>
                                            @if (ev.prohibitedPracticeFlagged())
                                                <span class="b3c-chip b3c-chip--warn">PROHIBITED: ${ev.prohibitedPracticeLabel()}</span>
                                            @endif
                                        </td>
                                        <td>
                                            @if (ev.continuousObservationVerified())
                                                <span class="b3c-chip b3c-chip--ok">Observation Verified</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">Unverified</span>
                                            @endif
                                            <div class="b3c-quiet">Observer: ${ev.observerName()}</div>
                                        </td>
                                        <td>
                                            <div>
                                                Verbal:
                                                @if (ev.parentVerbalNoticeAt() != null)
                                                    <span class="b3c-chip b3c-chip--ok">Notified</span>
                                                @elseif (desk.canManage())
                                                    <form method="post" action="/discipline/seclusion-restraint/${ev.id()}/verbal-notice" class="disc-inline-form">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--standard">Log Verbal Notice</button>
                                                    </form>
                                                @else
                                                    <span class="b3c-chip b3c-chip--warn">Pending</span>
                                                @endif
                                            </div>
                                            <div>
                                                Written Due: <strong class="b3c-num">${ev.writtenReportDueOn().toString()}</strong>
                                                @if (ev.writtenReportSentAt() != null)
                                                    <span class="b3c-chip b3c-chip--ok">Sent</span>
                                                @elseif (ev.writtenReportOverdue(todayDate))
                                                    <span class="b3c-chip b3c-chip--warn">Overdue</span>
                                                @endif
                                                @if (ev.writtenReportSentAt() == null && desk.canManage())
                                                    <form method="post" action="/discipline/seclusion-restraint/${ev.id()}/written-report-sent" class="disc-inline-form">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--standard">Mark Sent</button>
                                                    </form>
                                                @endif
                                            </div>
                                        </td>
                                        <td>
                                            @if (ev.eipRequired())
                                                <span class="b3c-chip b3c-chip--warn">EIP Required (2+ Pattern)</span>
                                            @endif
                                            @if (ev.debriefCompletedOn() != null)
                                                <span class="b3c-chip b3c-chip--ok">Debriefed <span class="b3c-num">${ev.debriefCompletedOn().toString()}</span></span>
                                            @elseif (desk.canManage())
                                                <form method="post" action="/discipline/seclusion-restraint/${ev.id()}/debrief" class="disc-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="debriefCompletedOn" value="${todayIso}">
                                                    <input type="text" name="debriefNotes" placeholder="Debrief summary" aria-label="Debrief summary" required>
                                                    <button type="submit" class="app-button app-button--standard">Log Debrief</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">Debrief pending</span>
                                            @endif
                                        </td>
                                        <td>
                                            <a class="app-button app-button--standard" href="/discipline/seclusion-restraint/${ev.id()}/report.pdf">@template.layout.icon(name = "picture_as_pdf")Parent Report PDF</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (desk.canManage())
                <section class="b3c-box" aria-labelledby="sr-new-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="sr-new-title">Log Emergency Seclusion or Restraint Event</h2>
                        <span class="b3c-box__meta">Computes MCL 380.1307d notice timer and EIP pattern flag</span>
                    </div>
                    <form method="post" action="/discipline/seclusion-restraint" class="disc-form-grid">
                        @template.layout.csrf()
                        @if (preselectedIncidentId != null)
                            <input type="hidden" name="disciplineIncidentId" value="${preselectedIncidentId}">
                        @endif
                        <div class="sx-field">
                            <label for="sr-school">School</label>
                            <select id="sr-school" name="schoolId" required>
                                @for (var sc : schools)
                                    <option value="${sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="sr-student">Student</label>
                            <select id="sr-student" name="studentId" required>
                                @for (var st : students)
                                    <option value="${st.id()}">${st.displayName()} (${st.sisId()})</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="sr-kind">Emergency Intervention Kind</label>
                            <select id="sr-kind" name="eventKind" required>
                                @for (var k : eventKinds.entrySet())
                                    <option value="${k.getKey()}">${k.getValue()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="sr-observer">Continuous Adult Observer</label>
                            <select id="sr-observer" name="observerUserId" required>
                                @for (var obs : observers)
                                    <option value="${obs.id()}">${obs.displayName()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="sr-start">Start Time (UTC ISO, e.g. ${todayIso}T14:00)</label>
                            <input id="sr-start" type="datetime-local" name="occurredAt" required>
                        </div>
                        <div class="sx-field">
                            <label for="sr-end">End Time (UTC ISO)</label>
                            <input id="sr-end" type="datetime-local" name="endedAt" required>
                        </div>
                        <div class="sx-field">
                            <label for="sr-prohibited">Prohibited Practice Escalation Check (MCL 380.1307b)</label>
                            <select id="sr-prohibited" name="prohibitedPracticeKind">
                                @for (var pk : prohibitedKinds.entrySet())
                                    <option value="${pk.getKey()}">${pk.getValue()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="sr-verbal">Same-Day Parent Verbal Notice Time (optional)</label>
                            <input id="sr-verbal" type="datetime-local" name="parentVerbalNoticeAt">
                        </div>
                        <div class="disc-checks disc-form-grid__full">
                            <label for="sr-obs-check">
                                <input id="sr-obs-check" type="checkbox" name="continuousObservationVerified" value="true" checked>
                                Continuous adult visual observation verified for entire duration (MCL 380.1307c)
                            </label>
                        </div>
                        <div class="sx-field disc-form-grid__full">
                            <label for="sr-justification">Emergency Justification (Imminent Physical Harm Description)</label>
                            <textarea id="sr-justification" name="emergencyJustification" rows="3" maxlength="1000" required></textarea>
                        </div>
                        <div class="sx-actions disc-form-grid__full">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Record Seclusion / Restraint Event</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="eip-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="eip-list-title">Emergency Intervention Plans (MCL 380.1307c)</h2>
                    <span class="b3c-box__meta b3c-num">${desk.plans().size()} plan(s)</span>
                </div>
                @if (desk.plans().isEmpty())
                    <p class="b3c-box__empty">No Emergency Intervention Plans recorded yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Emergency Intervention Plans">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Emergency Intervention Plans</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Developed</th>
                                    <th scope="col">Consultation &amp; Medical Review</th>
                                    <th scope="col">Summary</th>
                                    <th scope="col">Status</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var eip : desk.plans())
                                    <tr>
                                        <td class="admin-list__name">
                                            <span data-pii-blur>${eip.studentDisplayName()}</span>
                                            <span class="b3c-quiet b3c-num" data-pii-blur> · ${eip.studentSisId()}</span>
                                            <div class="b3c-quiet">${eip.schoolName()}</div>
                                        </td>
                                        <td class="b3c-num">${eip.developedOn().toString()}</td>
                                        <td>
                                            <span class="b3c-chip${eip.parentConsulted() ? " b3c-chip--ok" : " b3c-chip--warn"}">Parent ${eip.parentConsulted() ? "Consulted" : "Pending"}</span>
                                            <span class="b3c-chip${eip.medicalReviewCompleted() ? " b3c-chip--ok" : " b3c-chip--warn"}">Medical ${eip.medicalReviewCompleted() ? "Reviewed" : "Pending"}</span>
                                        </td>
                                        <td><span data-pii-blur>${eip.planSummary()}</span></td>
                                        <td>
                                            @if (desk.canManage())
                                                <form method="post" action="/discipline/seclusion-restraint/eip/${eip.id()}/status" class="disc-inline-form">
                                                    @template.layout.csrf()
                                                    <select name="status" aria-label="EIP status">
                                                        @for (var st : eipStatuses.entrySet())
                                                            <option value="${st.getKey()}" selected="${st.getKey().equals(eip.status())}">${st.getValue()}</option>
                                                        @endfor
                                                    </select>
                                                    <button type="submit" class="app-button app-button--standard">Update</button>
                                                </form>
                                            @else
                                                <span class="b3c-chip">${eip.statusLabel()}</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (desk.canManage())
                <section class="b3c-box" aria-labelledby="eip-new-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="eip-new-title">Author Emergency Intervention Plan</h2>
                        <span class="b3c-box__meta">Required upon pattern of 2+ events in a school year</span>
                    </div>
                    <form method="post" action="/discipline/seclusion-restraint/eip" class="disc-form-grid">
                        @template.layout.csrf()
                        <div class="sx-field">
                            <label for="eip-school">School</label>
                            <select id="eip-school" name="schoolId" required>
                                @for (var sc : schools)
                                    <option value="${sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="eip-student">Student</label>
                            <select id="eip-student" name="studentId" required>
                                @for (var st : students)
                                    <option value="${st.id()}">${st.displayName()} (${st.sisId()})</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="eip-date">Developed Date</label>
                            <input id="eip-date" type="date" name="developedOn" value="${todayIso}" required>
                        </div>
                        <div class="disc-checks">
                            <label for="eip-parent">
                                <input id="eip-parent" type="checkbox" name="parentConsulted" value="true">
                                Parent / guardian consulted
                            </label>
                            <label for="eip-medical">
                                <input id="eip-medical" type="checkbox" name="medicalReviewCompleted" value="true">
                                Medical contraindications reviewed
                            </label>
                        </div>
                        <div class="sx-field disc-form-grid__full">
                            <label for="eip-summary">Emergency Intervention Plan Summary &amp; De-Escalation Protocol</label>
                            <textarea id="eip-summary" name="planSummary" rows="3" maxlength="2000" required></textarea>
                        </div>
                        <div class="sx-actions disc-form-grid__full">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save Emergency Intervention Plan</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
