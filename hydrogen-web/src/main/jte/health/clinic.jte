@import java.time.ZoneId
@import java.time.format.DateTimeFormatter
@import java.util.HashMap
@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.hallpass.HallPassModels.PendingClinicArrivalRow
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
@param List<PendingClinicArrivalRow> expectedClinicArrivals = List.of()
@param boolean canManageScreenings = false
@param String notice = null
@param String error = null
!{var kpis = dashboard.kpis();
  boolean directMode = "direct_excused".equals(dashboard.attendanceDismissalMode()) || "direct_post".equals(dashboard.attendanceDismissalMode());
  List<PendingClinicArrivalRow> clinicArrivals = expectedClinicArrivals != null ? expectedClinicArrivals : List.of();
  DateTimeFormatter clinicTimeFmt = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.of("America/Detroit"));
  Map<Long, Long> epassByVisitId = new HashMap<>();
  long pendingArrivalCount = clinicArrivals.stream()
      .filter(arrival -> "pending_clinic".equals(arrival.clinicArrivalStatus()))
      .count();
  for (var arrival : clinicArrivals) {
      if (arrival.clinicVisitId() != null) {
          epassByVisitId.put(arrival.clinicVisitId(), arrival.passId());
      }
  }}
@template.layout.b3c_shell(
    pageTitle = "School Health · Daily Clinic Log",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Health",
    heading = "School Health & Clinic",
    stepper = @`<span class="b3c-list-meta">Daily Clinic Log · <b class="b3c-num">${dashboard.visitDate().toString()}</b> · Dismissals ${directMode ? "post to attendance directly" : "go to the attendance clerk"}</span>`,
    pivots = @`@template.health.pivots(current = "clinic", canViewClinicOps = true, canManageScreenings = canManageScreenings)`,
    extraCss = "/css/students.css,/css/health.css",
    main = @`
        <div class="hlth-page">
            @if (notice != null && !notice.isBlank())
                <div class="hlth-banner hlth-banner--ok" role="status"><p class="hlth-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="hlth-banner hlth-banner--danger" role="alert"><p class="hlth-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Clinic metrics">
                <div>
                    <dt>In clinic now</dt>
                    <dd class="b3c-num">${kpis.inClinicCount()}</dd>
                    <dd class="hlth-fig__sub">Students currently checked in</dd>
                </div>
                <div class="hlth-fig--ok">
                    <dt>Visits completed</dt>
                    <dd class="b3c-num">${kpis.completedTodayCount()}</dd>
                    <dd class="hlth-fig__sub">On <span class="b3c-num">${dashboard.visitDate().toString()}</span></dd>
                </div>
                <div class="${kpis.sentHomeTodayCount() > 0 ? "hlth-fig--warn" : ""}">
                    <dt>Sent home or transported</dt>
                    <dd class="b3c-num">${kpis.sentHomeTodayCount()}</dd>
                    <dd class="hlth-fig__sub">On <span class="b3c-num">${dashboard.visitDate().toString()}</span></dd>
                </div>
                <div class="${kpis.pendingHandoffCount() > 0 ? "hlth-fig--danger" : "hlth-fig--ok"}">
                    <dt>Attendance handoffs pending</dt>
                    <dd class="b3c-num">${kpis.pendingHandoffCount()}</dd>
                    <dd class="hlth-fig__sub">Waiting on the attendance clerk</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/health/clinic">
                <div class="app-field hlth-filter-field">
                    <label class="app-field__label" for="clinic-school">Building</label>
                    <select class="app-field__select" id="clinic-school" name="schoolId">
                        <option value="">All assigned buildings</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field hlth-filter-field">
                    <label class="app-field__label" for="clinic-date">Completed visits on</label>
                    <input class="app-field__input b3c-num" id="clinic-date" type="date" name="date" value="${dashboard.visitDate().toString()}">
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="clinic-epass-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="clinic-epass-title">Expected Clinic Arrivals</h2>
                    <span class="b3c-box__meta b3c-num">${pendingArrivalCount} en route · ${clinicArrivals.size()} active E-Pass${clinicArrivals.size() == 1 ? "" : "es"}</span>
                </div>
                @if (clinicArrivals.isEmpty())
                    <p class="b3c-box__empty">No students are currently en route to the Health Room via Clinic E-Pass.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Expected Clinic Arrivals">
                        <table class="b3c-table-wide hlth-stack">
                            <caption class="b3c-sr-only">Students with active Clinic E-Passes</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Student ID</th>
                                    <th scope="col">Origin room</th>
                                    <th scope="col">Issued</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__actions">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var arrival : clinicArrivals)
                                    !{boolean isPendingArrival = "pending_clinic".equals(arrival.clinicArrivalStatus());}
                                    <tr>
                                        <td class="admin-list__name" data-label="Student">
                                            <a href="/students/${arrival.studentId()}/health" data-pii-blur="true">${arrival.studentName()}</a>
                                        </td>
                                        <td class="b3c-num" data-label="Student ID"><span data-pii-blur="true">${arrival.studentSisId()}</span></td>
                                        <td data-label="Origin room">${arrival.originRoom() != null && !arrival.originRoom().isBlank() ? arrival.originRoom() : "—"}</td>
                                        <td class="b3c-num" data-label="Issued">${arrival.issuedAt() != null ? clinicTimeFmt.format(arrival.issuedAt()) : "—"}</td>
                                        <td data-label="Status">
                                            @if (isPendingArrival)
                                                <span class="b3c-chip b3c-chip--warn">En route to Health Room</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--ok">Checked in at Health Room</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            @if (isPendingArrival)
                                                <form class="hlth-inline-form" method="post" action="/health/clinic/epass/${arrival.passId()}/receive">
                                                    @template.layout.csrf()
                                                    @if (selectedSchoolId != null && selectedSchoolId > 0)
                                                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                    @endif
                                                    <input type="hidden" name="date" value="${dashboard.visitDate().toString()}">
                                                    <button type="submit" class="app-button app-button--main">Receive in Clinic</button>
                                                </form>
                                            @else
                                                <form class="hlth-inline-form" method="post" action="/health/clinic/epass/${arrival.passId()}/return">
                                                    @template.layout.csrf()
                                                    @if (selectedSchoolId != null && selectedSchoolId > 0)
                                                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                    @endif
                                                    <input type="hidden" name="date" value="${dashboard.visitDate().toString()}">
                                                    <button type="submit" class="app-button app-button--main">Return to Class</button>
                                                </form>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" aria-labelledby="clinic-checkin-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="clinic-checkin-title">Check a student in</h2>
                </div>
                <form class="hlth-form-grid" method="post" action="/health/clinic/check-in">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="ci-sis">Student ID</label>
                        <input class="app-field__input" id="ci-sis" type="text" name="sisId" maxlength="64" required autocomplete="off">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="ci-reason">Reason for visit</label>
                        <select class="app-field__select" id="ci-reason" name="chiefComplaintCode" required>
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
                    <div class="hlth-form-grid hlth-form-grid--three hlth-form-grid__full">
                        <div class="app-field">
                            <label class="app-field__label" for="ci-temp">Temperature (F)</label>
                            <input class="app-field__input b3c-num" id="ci-temp" type="number" name="temperatureF" step="0.1" min="80" max="115">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ci-pulse">Pulse (bpm)</label>
                            <input class="app-field__input b3c-num" id="ci-pulse" type="number" name="pulseBpm" min="20" max="250">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ci-spo2">SpO2 (%)</label>
                            <input class="app-field__input b3c-num" id="ci-spo2" type="number" name="spo2Pct" min="0" max="100">
                        </div>
                    </div>
                    <div class="app-field hlth-form-grid__full">
                        <label class="app-field__label" for="ci-assess">Assessment</label>
                        <textarea class="app-field__input app-field__input--multiline" id="ci-assess" name="assessmentSummary" rows="2" maxlength="1000"></textarea>
                    </div>
                    <div class="hlth-form-actions">
                        <button type="submit" class="app-button app-button--main">Check in</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="clinic-active-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="clinic-active-title">In the clinic now</h2>
                    <span class="b3c-box__meta b3c-num">${dashboard.inClinic().size()} student(s)</span>
                </div>
                @if (dashboard.inClinic().isEmpty())
                    <p class="b3c-box__empty">No students are checked in to the clinic.</p>
                @else
                    <div class="hlth-card-list" role="region" aria-label="Students in the clinic">
                        @for (var v : dashboard.inClinic())
                            !{List<PickupContact> contacts = pickupContacts.getOrDefault(v.studentId(), List.of());}
                            <article class="hlth-card">
                                <div class="hlth-card__head">
                                    <div class="hlth-card__identity">
                                        <a class="hlth-card__name" href="/students/${v.studentId()}/health" data-pii-blur="true">${v.studentDisplayName()}</a>
                                        <div class="hlth-card__meta">
                                            <span class="b3c-num" data-pii-blur="true">${v.studentSisId()}</span>
                                            <span>· Grade ${v.gradeLevel()}</span>
                                            <span>· ${v.schoolName()}</span>
                                            <span>· Checked in <span class="b3c-num">${v.checkedInDateLabel()}</span></span>
                                        </div>
                                    </div>
                                    <div class="hlth-card__facts">
                                        <span class="b3c-chip">${v.complaintLabel()}</span>
                                        <span class="b3c-quiet">${v.vitalsLabel()}</span>
                                    </div>
                                </div>
                                @if (v.assessmentSummary() != null)
                                    <p class="b3c-note" data-pii-blur="true">${v.assessmentSummary()}</p>
                                @endif
                                @if (!contacts.isEmpty())
                                    <details class="hlth-disclosure hlth-disclosure--tight">
                                        <summary class="app-button app-button--text">Pickup contacts (${contacts.size()})</summary>
                                        <ul class="hlth-flat-list">
                                            @for (var c : contacts)
                                                <li>
                                                    <span>
                                                        <strong data-pii-blur="true">${c.displayName()}</strong>
                                                        <span class="b3c-quiet"> (${c.relationship() == null ? "contact" : c.relationship()})</span>
                                                        @if (!c.noContact() && c.phone() != null)
                                                            · <span class="b3c-num" data-pii-blur="true">${c.phone()}</span>
                                                        @endif
                                                    </span>
                                                    <span>
                                                        @if (c.noContact())
                                                            <span class="b3c-chip b3c-chip--alert">No contact</span>
                                                        @elseif (c.pickupAllowed())
                                                            <span class="b3c-chip b3c-chip--ok">Pickup allowed</span>
                                                        @endif
                                                    </span>
                                                </li>
                                            @endfor
                                        </ul>
                                    </details>
                                @endif
                                <form class="hlth-form-grid" method="post" action="/health/clinic/${v.visitId()}/check-out">
                                    @template.layout.csrf()
                                    !{Long linkedEPassId = epassByVisitId.get(v.visitId());}
                                    @if (linkedEPassId != null)
                                        <input type="hidden" name="epassId" value="${linkedEPassId}">
                                    @endif
                                    <div class="app-field">
                                        <label class="app-field__label" for="co-status-${v.visitId()}">Disposition</label>
                                        <select class="app-field__select" id="co-status-${v.visitId()}" name="status" required>
                                            <option value="returned_to_class">Returned to class</option>
                                            <option value="sent_home">Sent home</option>
                                            <option value="ems_transport">EMS transport</option>
                                            <option value="left_other">Left (other)</option>
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="co-guardian-${v.visitId()}">Guardian picking up</label>
                                        <select class="app-field__select" id="co-guardian-${v.visitId()}" name="pickupGuardianId">
                                            <option value="">None / other person</option>
                                            @for (var c : contacts)
                                                @if (c.isGuardian() && !c.noContact())
                                                    <option value="${c.id()}">Priority ${c.priority()} · ${c.relationship() == null ? "Guardian" : c.relationship()}${c.pickupAllowed() ? " · pickup allowed" : ""}</option>
                                                @endif
                                            @endfor
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="co-person-${v.visitId()}">Other person picking up</label>
                                        <input class="app-field__input" id="co-person-${v.visitId()}" type="text" name="pickupPersonName" maxlength="200">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="co-action-${v.visitId()}">Action taken</label>
                                        <input class="app-field__input" id="co-action-${v.visitId()}" type="text" name="actionTaken" maxlength="1000">
                                    </div>
                                    <div class="hlth-form-grid__full hlth-check-group">
                                        <label class="app-check" for="co-id-${v.visitId()}">
                                            <input class="app-check__input" id="co-id-${v.visitId()}" type="checkbox" name="pickupIdVerified" value="true">
                                            <span>Photo ID checked</span>
                                        </label>
                                    </div>
                                    <div class="hlth-form-actions">
                                        <button type="submit" class="app-button app-button--main">Check out</button>
                                    </div>
                                </form>
                            </article>
                        @endfor
                    </div>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="clinic-handoff-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="clinic-handoff-title">Attendance dismissal handoffs</h2>
                    <span class="b3c-box__meta b3c-num">${dashboard.pendingHandoffs().size()} pending</span>
                </div>
                @if (dashboard.pendingHandoffs().isEmpty())
                    <p class="b3c-box__empty">No dismissals are waiting on the attendance clerk.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Pending attendance handoffs">
                        <table class="b3c-table-wide hlth-stack">
                            <caption class="b3c-sr-only">Dismissals waiting on the attendance clerk</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Visit date</th>
                                    <th scope="col">Left clinic</th>
                                    <th scope="col">Disposition</th>
                                    <th scope="col" class="b3c-table-wide__actions">Resolve</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var v : dashboard.pendingHandoffs())
                                    <tr>
                                        <td class="admin-list__name" data-label="Student"><span data-pii-blur="true">${v.studentDisplayName()}</span></td>
                                        <td class="b3c-num" data-label="Visit date">${v.visitDate().toString()}</td>
                                        <td class="b3c-num" data-label="Left clinic">${v.checkedOutLabel()}</td>
                                        <td data-label="Disposition"><span class="b3c-chip b3c-chip--warn">${v.statusLabel()}</span></td>
                                        <td class="b3c-table-wide__actions" data-label="Resolve">
                                            <form class="hlth-inline-form" method="post" action="/health/clinic/${v.visitId()}/handoff">
                                                @template.layout.csrf()
                                                <button type="submit" name="post" value="true" class="app-button app-button--main">Post excused absence</button>
                                                <button type="submit" name="post" value="false" class="app-button app-button--standard">Dismiss</button>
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
                    <span class="b3c-box__meta b3c-num">${dashboard.completedToday().size()} on ${dashboard.visitDate().toString()}</span>
                </div>
                @if (dashboard.completedToday().isEmpty())
                    <p class="b3c-box__empty">No completed visits for this date.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Completed clinic visits">
                        <table class="b3c-table-wide hlth-stack">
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
                                        <td class="admin-list__name" data-label="Student">
                                            <a href="/students/${v.studentId()}/health" data-pii-blur="true">${v.studentDisplayName()}</a>
                                        </td>
                                        <td class="b3c-num" data-label="In">${v.checkedInLabel()}</td>
                                        <td class="b3c-num" data-label="Out">${v.checkedOutLabel()}</td>
                                        <td data-label="Reason">${v.complaintLabel()}</td>
                                        <td data-label="Disposition"><span class="b3c-chip">${v.statusLabel()}</span></td>
                                        <td data-label="Attendance"><span class="b3c-quiet">${v.attendanceHandoffStatus().replace("_", " ")}</span></td>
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
