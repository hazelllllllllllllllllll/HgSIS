@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.health.HealthPhase2Models.ClinicDashboardView
@import org.hydrogen.domain.health.HealthPhase2Models.PickupContact
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param ClinicDashboardView dashboard
@param Map<Long, List<PickupContact>> pickupContacts
@param List<SchoolOption> schools
@param Long selectedSchoolId
@param String notice = null
@param String error = null
!{var kpis = dashboard.kpis();}
!{boolean directMode = "direct_excused".equals(dashboard.attendanceDismissalMode()) || "direct_post".equals(dashboard.attendanceDismissalMode());}
@template.layout.b3c_shell(
    pageTitle = "School Health · Daily Clinic Log",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Health",
    heading = "School Health & Clinic",
    headerActions = @`
        <a class="app-button app-button--outlined" href="/health/mcir">MCIR Compliance</a>
        <a class="app-button app-button--main" href="/health/medications">Medications &amp; MAR</a>
    `,
    stepper = @`<span class="b3c-list-meta">Daily Clinic Log · ${dashboard.visitDate().toString()} · Dismissals ${directMode ? "post to attendance directly" : "go to the attendance clerk"}</span>`,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/health.css">
        <div class="hlth-page">
            @if (notice != null && !notice.isBlank())
                <div class="hlth-banner hlth-banner--ok" role="status"><p class="hlth-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="hlth-banner hlth-banner--danger" role="alert"><p class="hlth-banner__title">${error}</p></div>
            @endif

            <dl class="hlth-kpi-grid" aria-label="Clinic metrics">
                <div class="hlth-kpi hlth-kpi--teal">
                    <dt>In clinic now</dt>
                    <dd class="b3c-num">${kpis.inClinicCount()}</dd>
                    <p class="hlth-kpi__sub">Students currently checked in</p>
                </div>
                <div class="hlth-kpi hlth-kpi--ok">
                    <dt>Visits completed</dt>
                    <dd class="b3c-num">${kpis.completedTodayCount()}</dd>
                    <p class="hlth-kpi__sub">On ${dashboard.visitDate().toString()}</p>
                </div>
                <div class="hlth-kpi hlth-kpi--warn">
                    <dt>Sent home or transported</dt>
                    <dd class="b3c-num">${kpis.sentHomeTodayCount()}</dd>
                    <p class="hlth-kpi__sub">On ${dashboard.visitDate().toString()}</p>
                </div>
                <div class="hlth-kpi ${kpis.pendingHandoffCount() > 0 ? "hlth-kpi--danger" : "hlth-kpi--ok"}">
                    <dt>Attendance handoffs pending</dt>
                    <dd class="b3c-num">${kpis.pendingHandoffCount()}</dd>
                    <p class="hlth-kpi__sub">Waiting on the attendance clerk</p>
                </div>
            </dl>

            <div class="hlth-bar">
                <form class="hlth-filters" method="get" action="/health/clinic">
                    <label for="clinic-school">Building</label>
                    <select id="clinic-school" name="schoolId">
                        <option value="">All assigned buildings</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                    <label for="clinic-date">Completed visits on</label>
                    <input id="clinic-date" type="date" name="date" value="${dashboard.visitDate().toString()}">
                    <button type="submit" class="app-button app-button--raised">Apply</button>
                </form>
            </div>

            <section class="b3c-box" aria-labelledby="clinic-checkin-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="clinic-checkin-title">Check a student in</h2>
                </div>
                <form class="hlth-form-grid" method="post" action="/health/clinic/check-in">
                    @template.layout.csrf()
                    <div>
                        <label for="ci-sis">Student SIS ID</label>
                        <input id="ci-sis" type="text" name="sisId" maxlength="64" required autocomplete="off">
                    </div>
                    <div>
                        <label for="ci-reason">Reason for visit</label>
                        <select id="ci-reason" name="chiefComplaintCode" required>
                            <option value="headache">Headache</option>
                            <option value="stomachache">Stomachache</option>
                            <option value="fever_illness">Fever or illness</option>
                            <option value="injury">Injury</option>
                            <option value="nosebleed">Nosebleed</option>
                            <option value="breathing_asthma">Breathing or asthma</option>
                            <option value="medication">Medication</option>
                            <option value="other">Other</option>
                        </select>
                    </div>
                    <div>
                        <label for="ci-temp">Temperature (F)</label>
                        <input id="ci-temp" type="number" name="temperatureF" step="0.1" min="80" max="115">
                    </div>
                    <div>
                        <label for="ci-pulse">Pulse (bpm)</label>
                        <input id="ci-pulse" type="number" name="pulseBpm" min="20" max="250">
                    </div>
                    <div>
                        <label for="ci-spo2">SpO2 (%)</label>
                        <input id="ci-spo2" type="number" name="spo2Pct" min="0" max="100">
                    </div>
                    <div class="hlth-form-grid__full">
                        <label for="ci-assess">Assessment</label>
                        <textarea id="ci-assess" name="assessmentSummary" rows="2" maxlength="1000"></textarea>
                    </div>
                    <div class="hlth-form-grid__full">
                        <button type="submit" class="app-button app-button--main">Check in</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="clinic-active-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="clinic-active-title">In the clinic now</h2>
                    <span class="b3c-box__meta">${dashboard.inClinic().size()} student(s)</span>
                </div>
                @if (dashboard.inClinic().isEmpty())
                    <p class="b3c-box__empty">No students are checked in to the clinic.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Students in the clinic">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Students currently in the clinic</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Since</th>
                                    <th scope="col">Reason</th>
                                    <th scope="col">Vitals</th>
                                    <th scope="col">Check out</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var v : dashboard.inClinic())
                                    !{List<PickupContact> contacts = pickupContacts.getOrDefault(v.studentId(), List.of());}
                                    <tr>
                                        <td class="admin-list__name">
                                            <a href="/students/${v.studentId()}/health" data-pii-blur="true">${v.studentDisplayName()}</a>
                                            <div class="b3c-quiet"><span data-pii-blur="true">${v.studentSisId()}</span> · ${v.gradeLevel()} · ${v.schoolName()}</div>
                                            @if (!contacts.isEmpty())
                                                <details>
                                                    <summary class="b3c-quiet">Pickup contacts</summary>
                                                    <ul>
                                                        @for (var c : contacts)
                                                            <li>
                                                                <span data-pii-blur="true">${c.displayName()}</span>
                                                                (${c.relationship() == null ? "contact" : c.relationship()})
                                                                @if (c.noContact())
                                                                    <span class="b3c-chip hlth-chip--incomplete">No contact</span>
                                                                @else
                                                                    <span data-pii-blur="true">${c.phone() == null ? "" : c.phone()}</span>
                                                                    @if (c.pickupAllowed())
                                                                        <span class="b3c-chip hlth-chip--complete">Pickup allowed</span>
                                                                    @endif
                                                                @endif
                                                            </li>
                                                        @endfor
                                                    </ul>
                                                </details>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${v.checkedInDateLabel()}</td>
                                        <td>
                                            <span class="b3c-chip">${v.complaintLabel()}</span>
                                            @if (v.assessmentSummary() != null)
                                                <div class="b3c-quiet">${v.assessmentSummary()}</div>
                                            @endif
                                        </td>
                                        <td>${v.vitalsLabel()}</td>
                                        <td>
                                            <form class="hlth-inline-form" method="post" action="/health/clinic/${v.visitId()}/check-out">
                                                @template.layout.csrf()
                                                <label class="b3c-sr-only" for="co-status-${v.visitId()}">Disposition</label>
                                                <select id="co-status-${v.visitId()}" name="status" required>
                                                    <option value="returned_to_class">Returned to class</option>
                                                    <option value="sent_home">Sent home</option>
                                                    <option value="ems_transport">EMS transport</option>
                                                    <option value="left_other">Left (other)</option>
                                                </select>
                                                <label class="b3c-sr-only" for="co-guardian-${v.visitId()}">Guardian picking up</label>
                                                <select id="co-guardian-${v.visitId()}" name="pickupGuardianId">
                                                    <option value="">Guardian picking up</option>
                                                    @for (var c : contacts)
                                                        @if (c.isGuardian() && !c.noContact())
                                                            <option value="${c.id()}">Priority ${c.priority()} · ${c.relationship() == null ? "Guardian" : c.relationship()}${c.pickupAllowed() ? " · pickup allowed" : ""}</option>
                                                        @endif
                                                    @endfor
                                                </select>
                                                <label class="b3c-sr-only" for="co-person-${v.visitId()}">Other person picking up</label>
                                                <input id="co-person-${v.visitId()}" type="text" name="pickupPersonName" placeholder="Other pickup person" maxlength="200">
                                                <label for="co-id-${v.visitId()}"><input id="co-id-${v.visitId()}" type="checkbox" name="pickupIdVerified" value="true"> ID checked</label>
                                                <label class="b3c-sr-only" for="co-action-${v.visitId()}">Action taken</label>
                                                <input id="co-action-${v.visitId()}" type="text" name="actionTaken" placeholder="Action taken" maxlength="1000">
                                                <button type="submit" class="app-button app-button--raised">Check out</button>
                                            </form>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="clinic-handoff-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="clinic-handoff-title">Attendance dismissal handoffs</h2>
                    <span class="b3c-box__meta">${dashboard.pendingHandoffs().size()} pending</span>
                </div>
                @if (dashboard.pendingHandoffs().isEmpty())
                    <p class="b3c-box__empty">No dismissals are waiting on the attendance clerk.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Pending attendance handoffs">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Dismissals waiting on the attendance clerk</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Visit date</th>
                                    <th scope="col">Left clinic</th>
                                    <th scope="col">Disposition</th>
                                    <th scope="col">Resolve</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var v : dashboard.pendingHandoffs())
                                    <tr>
                                        <td class="admin-list__name"><span data-pii-blur="true">${v.studentDisplayName()}</span></td>
                                        <td class="b3c-num">${v.visitDate().toString()}</td>
                                        <td class="b3c-num">${v.checkedOutLabel()}</td>
                                        <td><span class="b3c-chip b3c-chip--warn">${v.statusLabel()}</span></td>
                                        <td>
                                            <form class="hlth-inline-form" method="post" action="/health/clinic/${v.visitId()}/handoff">
                                                @template.layout.csrf()
                                                <button type="submit" name="post" value="true" class="app-button app-button--raised">Post excused absence</button>
                                                <button type="submit" name="post" value="false" class="app-button app-button--outlined">Dismiss</button>
                                            </form>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="clinic-done-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="clinic-done-title">Completed visits</h2>
                    <span class="b3c-box__meta">${dashboard.completedToday().size()} on ${dashboard.visitDate().toString()}</span>
                </div>
                @if (dashboard.completedToday().isEmpty())
                    <p class="b3c-box__empty">No completed visits for this date.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Completed clinic visits">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Completed clinic visits</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">In</th>
                                    <th scope="col">Out</th>
                                    <th scope="col">Reason</th>
                                    <th scope="col">Disposition</th>
                                    <th scope="col">Attendance</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var v : dashboard.completedToday())
                                    <tr>
                                        <td class="admin-list__name">
                                            <a href="/students/${v.studentId()}/health" data-pii-blur="true">${v.studentDisplayName()}</a>
                                        </td>
                                        <td class="b3c-num">${v.checkedInLabel()}</td>
                                        <td class="b3c-num">${v.checkedOutLabel()}</td>
                                        <td>${v.complaintLabel()}</td>
                                        <td><span class="b3c-chip">${v.statusLabel()}</span></td>
                                        <td><span class="b3c-quiet">${v.attendanceHandoffStatus().replace("_", " ")}</span></td>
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
