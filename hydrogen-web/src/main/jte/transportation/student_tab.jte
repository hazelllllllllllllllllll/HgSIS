@import java.time.ZoneId
@import java.time.format.DateTimeFormatter
@import java.util.List
@import java.util.Locale
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.transportation.TransportationModels
@import org.hydrogen.domain.transportation.TransportationModels.AlternateAddressView
@import org.hydrogen.domain.transportation.TransportationModels.RidershipScanRecord
@import org.hydrogen.domain.transportation.TransportationModels.StudentTransportationView
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentTransportationView view
@param List<SchoolOption> schools
@param String notice = null
@param String error = null
@param AlternateAddressView alternateAddress = null
@param RidershipScanRecord latestScan = null
!{var acc = view.access();
  var prof = view.profile();
  DateTimeFormatter scanTimeFmt = DateTimeFormatter.ofPattern("h:mm a", Locale.US).withZone(ZoneId.of("America/Detroit"));
  String scanEvRaw = latestScan != null && latestScan.eventType() != null ? latestScan.eventType().trim().toLowerCase(Locale.ROOT) : "";
  boolean scanExited = "exit".equals(scanEvRaw) || "exited".equals(scanEvRaw) || "off".equals(scanEvRaw) || "dropoff".equals(scanEvRaw) || "alight".equals(scanEvRaw);
  String scanAction = scanExited ? "Exited" : ("board".equals(scanEvRaw) || "boarded".equals(scanEvRaw) || "on".equals(scanEvRaw) || "pickup".equals(scanEvRaw) || scanEvRaw.isEmpty() ? "Boarded" : Character.toUpperCase(scanEvRaw.charAt(0)) + scanEvRaw.substring(1).replace('_', ' '));
  String scanBus = latestScan != null && latestScan.busNumber() != null && !latestScan.busNumber().isBlank()
          ? "Bus #" + latestScan.busNumber()
          : (latestScan != null && latestScan.routeCode() != null && !latestScan.routeCode().isBlank() ? "Route " + latestScan.routeCode() : "Bus");
  String scanTime = latestScan != null && latestScan.scannedAt() != null ? scanTimeFmt.format(latestScan.scannedAt()) : null;
  int altAmMask = alternateAddress != null ? alternateAddress.altAmDaysMask() : 0;
  int altPmMask = alternateAddress != null ? alternateAddress.altPmDaysMask() : 0;
  boolean hasAltAm = alternateAddress != null && alternateAddress.altAmAddressLine1() != null && !alternateAddress.altAmAddressLine1().isBlank();
  boolean hasAltPm = alternateAddress != null && alternateAddress.altPmAddressLine1() != null && !alternateAddress.altPmAddressLine1().isBlank();
  boolean hasAltCaregiver = alternateAddress != null
          && ((alternateAddress.altCaregiverName() != null && !alternateAddress.altCaregiverName().isBlank())
                  || (alternateAddress.altCaregiverPhone() != null && !alternateAddress.altCaregiverPhone().isBlank()));}
@template.layout.b3c_shell(
    pageTitle = "Student record · Transportation",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/students.css,/css/transportation.css",
    stepper = @`<a class="b3c-step" href="/students/${student.id()}/record">‹ Student Record</a>`,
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
            compact = true
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), current = "transportation")`,
    main = @`
        <div class="trn-page">
            @if (notice != null && !notice.isBlank())
                <div class="trn-banner trn-banner--ok" role="status"><p class="trn-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="trn-banner trn-banner--danger" role="alert"><p class="trn-banner__title">${error}</p></div>
            @endif

            <section class="b3c-box" aria-labelledby="stu-trn-profile-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stu-trn-profile-title">Eligibility &amp; bus accommodations</h2>
                    <span class="b3c-box__meta">${view.schoolYearName()} · operational profile</span>
                </div>

                @if (latestScan != null)
                    <div class="trn-export-row">
                        <span class="b3c-chip ${scanExited ? "b3c-chip--info" : "b3c-chip--ok"}" data-pii-blur="true">@template.layout.icon(name = "qr_code_scanner")${scanAction} ${scanBus}@if (scanTime != null) · <span class="b3c-num">${scanTime}</span>@endif</span>
                        @if (latestScan.stopDescription() != null && !latestScan.stopDescription().isBlank())
                            <span class="b3c-quiet" data-pii-blur="true">${latestScan.stopDescription()}</span>
                        @endif
                    </div>
                @endif

                <dl class="b3c-figures b3c-figures--spaced" aria-label="Student transportation profile">
                    !{String eligRaw = prof != null && prof.eligibilityStatus() != null ? prof.eligibilityStatus() : "eligible";
                      String eligLabel = switch (eligRaw) {
                          case "eligible" -> "Eligible";
                          case "walk_zone" -> "Walk zone";
                          case "school_of_choice_ineligible" -> "School of Choice (ineligible)";
                          case "parent_opt_out" -> "Parent opt-out";
                          case "iep_mandated" -> "IEP mandated";
                          case "cte_shuttle" -> "CTE shuttle";
                          case "pending_review" -> "Pending review";
                          default -> eligRaw.isBlank() ? "Eligible" : Character.toUpperCase(eligRaw.charAt(0)) + eligRaw.substring(1).replace('_', ' ');
                      };
                      String amRaw = prof != null && prof.defaultAmMode() != null ? prof.defaultAmMode() : "bus";
                      String pmRaw = prof != null && prof.defaultPmMode() != null ? prof.defaultPmMode() : "bus";
                      String amLabel = amRaw.isBlank() ? "Bus" : Character.toUpperCase(amRaw.charAt(0)) + amRaw.substring(1).replace('_', ' ');
                      String pmLabel = pmRaw.isBlank() ? "Bus" : Character.toUpperCase(pmRaw.charAt(0)) + pmRaw.substring(1).replace('_', ' ');}
                    <div>
                        <dt>Eligibility</dt>
                        <dd>${eligLabel}</dd>
                        <dd class="trn-fig__sub">Operational routing status</dd>
                    </div>
                    <div>
                        <dt>Default AM / PM</dt>
                        <dd>${amLabel} / ${pmLabel}</dd>
                        <dd class="trn-fig__sub">
                            @if (prof != null && prof.carlineTagCode() != null)
                                Carline <span class="b3c-num" data-pii-blur="true">#${prof.carlineTagCode()}</span>
                            @else
                                No carline tag
                            @endif
                        </dd>
                    </div>
                    <div class="${view.iepSpecializedTransportRequired() ? "trn-fig--warn" : "trn-fig--ok"}">
                        <dt>IEP specialized transport</dt>
                        <dd>${view.iepSpecializedTransportRequired() ? "Mandated" : "None"}</dd>
                        <dd class="trn-fig__sub">Read-only from active IEP</dd>
                    </div>
                    <div class="${prof != null && prof.manualLock() ? "trn-fig--warn" : "trn-fig--ok"}">
                        <dt>Vendor overwrite lock</dt>
                        <dd>${prof != null && prof.manualLock() ? "Locked" : "Unlocked"}</dd>
                        <dd class="trn-fig__sub">${prof != null && prof.handToHandRequired() ? "Hand-to-hand release required" : "Standard release"}</dd>
                    </div>
                </dl>

                @if (!view.healthAlerts().isEmpty())
                    <div class="trn-banner trn-banner--danger trn-banner--spaced" role="status">
                        <div>
                            <p class="trn-banner__title">Active transportation life-safety health alerts</p>
                            <p class="trn-banner__text">
                                @for (var ha : view.healthAlerts())
                                    <strong>${ha.chipLabel()}</strong>: ${ha.actionSummary()}
                                @endfor
                            </p>
                        </div>
                    </div>
                @endif

                @if (acc.canEditAssignments())
                    <details class="trn-disclosure">
                        <summary class="app-button app-button--standard">Edit operational profile</summary>
                        <div class="trn-disclosure__panel">
                            <form class="trn-form-grid" method="post" action="/students/${student.id()}/transportation/profile">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="prof-elig">Eligibility status</label>
                                    <select class="app-field__select" id="prof-elig" name="eligibilityStatus">
                                        <option value="eligible" selected="${prof == null || "eligible".equals(prof.eligibilityStatus())}">Eligible</option>
                                        <option value="walk_zone" selected="${prof != null && "walk_zone".equals(prof.eligibilityStatus())}">Walk zone</option>
                                        <option value="school_of_choice_ineligible" selected="${prof != null && "school_of_choice_ineligible".equals(prof.eligibilityStatus())}">School of Choice (ineligible)</option>
                                        <option value="parent_opt_out" selected="${prof != null && "parent_opt_out".equals(prof.eligibilityStatus())}">Parent opt-out</option>
                                        <option value="iep_mandated" selected="${prof != null && "iep_mandated".equals(prof.eligibilityStatus())}">IEP mandated</option>
                                        <option value="cte_shuttle" selected="${prof != null && "cte_shuttle".equals(prof.eligibilityStatus())}">CTE shuttle</option>
                                        <option value="pending_review" selected="${prof != null && "pending_review".equals(prof.eligibilityStatus())}">Pending review</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="prof-tag">Carline tag code</label>
                                    <input class="app-field__input" id="prof-tag" type="text" name="carlineTagCode" value="${prof != null && prof.carlineTagCode() != null ? prof.carlineTagCode() : ""}" maxlength="24">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="prof-am">Default AM mode</label>
                                    <select class="app-field__select" id="prof-am" name="defaultAmMode">
                                        <option value="bus" selected="${prof == null || "bus".equals(prof.defaultAmMode())}">Bus</option>
                                        <option value="carline" selected="${prof != null && "carline".equals(prof.defaultAmMode())}">Carline</option>
                                        <option value="walker" selected="${prof != null && "walker".equals(prof.defaultAmMode())}">Walker</option>
                                        <option value="parent_pickup" selected="${prof != null && "parent_pickup".equals(prof.defaultAmMode())}">Parent pickup</option>
                                        <option value="aftercare" selected="${prof != null && "aftercare".equals(prof.defaultAmMode())}">Aftercare</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="prof-pm">Default PM mode</label>
                                    <select class="app-field__select" id="prof-pm" name="defaultPmMode">
                                        <option value="bus" selected="${prof == null || "bus".equals(prof.defaultPmMode())}">Bus</option>
                                        <option value="carline" selected="${prof != null && "carline".equals(prof.defaultPmMode())}">Carline</option>
                                        <option value="walker" selected="${prof != null && "walker".equals(prof.defaultPmMode())}">Walker</option>
                                        <option value="parent_pickup" selected="${prof != null && "parent_pickup".equals(prof.defaultPmMode())}">Parent pickup</option>
                                        <option value="aftercare" selected="${prof != null && "aftercare".equals(prof.defaultPmMode())}">Aftercare</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="prof-flags">Bus accommodations (comma-separated)</label>
                                    <input class="app-field__input" id="prof-flags" type="text" name="accommodationFlags" placeholder="curb_to_curb, front_seat, wheelchair_lift" value="${prof != null ? String.join(", ", prof.accommodationFlags()) : ""}">
                                </div>
                                <div class="trn-check-group">
                                    <label class="app-check" for="prof-h2h">
                                        <input class="app-check__input" id="prof-h2h" type="checkbox" name="handToHandRequired" value="true" checked="${prof != null && prof.handToHandRequired()}">
                                        <span>Hand-to-hand stop release required</span>
                                    </label>
                                    <label class="app-check" for="prof-lock">
                                        <input class="app-check__input" id="prof-lock" type="checkbox" name="manualLock" value="true" checked="${prof != null && prof.manualLock()}">
                                        <span>Manual lock (prevent vendor CSV overwrite)</span>
                                    </label>
                                </div>
                                <div class="trn-form-actions">
                                    <button type="submit" class="app-button app-button--main">Save profile</button>
                                </div>
                            </form>
                        </div>
                    </details>
                @endif
            </section>

            <section class="b3c-box" aria-labelledby="stu-trn-assign-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stu-trn-assign-title">Recurring route &amp; stop schedule</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${view.assignments().size()}</span> ${view.assignments().size() == 1 ? "assignment" : "assignments"}</span>
                </div>
                @if (view.assignments().isEmpty())
                    <p class="b3c-box__empty">No bus route assignments recorded for this school year.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Recurring route and stop assignments</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Leg</th>
                                    <th scope="col">Route and bus</th>
                                    <th scope="col">Stop and time</th>
                                    <th scope="col">Days</th>
                                    <th scope="col">Effective</th>
                                    <th scope="col">Lock / source</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var a : view.assignments())
                                    !{String legLabel = switch (a.legType() != null ? a.legType() : "") {
                                        case "am" -> "AM";
                                        case "pm" -> "PM";
                                        case "midday_shuttle" -> "Mid-Day Shuttle";
                                        case "late_bus" -> "Late Bus";
                                        default -> a.legType() == null || a.legType().isBlank() ? "" : Character.toUpperCase(a.legType().charAt(0)) + a.legType().substring(1).replace('_', ' ');
                                    };
                                    String srcLabel = a.source() == null || a.source().isBlank() ? "" : Character.toUpperCase(a.source().charAt(0)) + a.source().substring(1).replace('_', ' ');}
                                    <tr>
                                        <td><span class="b3c-chip">${legLabel}</span></td>
                                        <td><strong>${a.routeCode()}</strong> · ${a.routeName()} @if (a.busNumber() != null)<span class="b3c-quiet">(Bus ${a.busNumber()})</span>@endif</td>
                                        <td>${a.stopDescription() != null ? a.stopDescription() : "—"} @if (a.scheduledTime() != null)<span class="b3c-num b3c-quiet">(${a.scheduledTime().toString()})</span>@endif</td>
                                        <td><span class="b3c-chip b3c-chip--info">${a.daysLabel()}</span></td>
                                        <td class="b3c-num">${a.effectiveFrom().toString()}@if (a.effectiveTo() != null) – ${a.effectiveTo().toString()}@endif</td>
                                        <td>
                                            ${srcLabel}
                                            @if (a.manualLock())
                                                <span class="b3c-chip b3c-chip--warn">Locked</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif

                @if (acc.canEditAssignments() && !view.availableRoutes().isEmpty())
                    <details class="trn-disclosure">
                        <summary class="app-button app-button--standard">Assign route</summary>
                        <div class="trn-disclosure__panel">
                            <form class="trn-form-grid" method="post" action="/students/${student.id()}/transportation/assignments">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="asg-leg">Leg</label>
                                    <select class="app-field__select" id="asg-leg" name="legType" required>
                                        <option value="am">AM</option>
                                        <option value="pm">PM</option>
                                        <option value="midday_shuttle">Mid-Day Shuttle</option>
                                        <option value="late_bus">Late Bus</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="asg-route">Route</label>
                                    <select class="app-field__select" id="asg-route" name="routeId" required>
                                        @for (var r : view.availableRoutes())
                                            <option value="${r.id()}">${r.routeCode()} (${r.legType()}) — ${r.routeName()}</option>
                                        @endfor
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="asg-days">Days (31=Mon-Fri, 21=MWF, 10=TuTh)</label>
                                    <input class="app-field__input b3c-num" id="asg-days" type="text" name="daysMask" value="31" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="asg-from">Effective from</label>
                                    <input class="app-field__input b3c-num" id="asg-from" type="date" name="effectiveFrom">
                                </div>
                                <div class="trn-form-grid__full trn-check-group">
                                    <label class="app-check" for="asg-lock">
                                        <input class="app-check__input" id="asg-lock" type="checkbox" name="manualLock" value="true">
                                        <span>Lock against vendor CSV overwrite</span>
                                    </label>
                                </div>
                                <div class="trn-form-actions">
                                    <button type="submit" class="app-button app-button--main">Save route assignment</button>
                                </div>
                            </form>
                        </div>
                    </details>
                @endif
            </section>

            <section class="b3c-box" aria-labelledby="stu-trn-altaddr-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stu-trn-altaddr-title">Alternate AM / PM daycare &amp; split-custody address</h2>
                    <span class="b3c-box__meta">Included in contractor routing exports</span>
                </div>

                @if (!hasAltAm && !hasAltPm && !hasAltCaregiver)
                    <p class="b3c-box__empty">No alternate daycare or split-custody address on file.</p>
                @else
                    <ul class="trn-flat-list">
                        @if (hasAltAm)
                            <li>
                                <span>
                                    <strong>AM pickup:</strong>
                                    <span data-pii-blur="true">${alternateAddress.altAmAddressLine1()}@if (alternateAddress.altAmCity() != null && !alternateAddress.altAmCity().isBlank()), ${alternateAddress.altAmCity()}@endif@if (alternateAddress.altAmPostalCode() != null && !alternateAddress.altAmPostalCode().isBlank()) <span class="b3c-num">${alternateAddress.altAmPostalCode()}</span>@endif</span>
                                </span>
                                @if (altAmMask > 0)
                                    <span class="b3c-chip b3c-chip--info">${TransportationModels.formatDaysMask(altAmMask)}</span>
                                @endif
                            </li>
                        @endif
                        @if (hasAltPm)
                            <li>
                                <span>
                                    <strong>PM drop-off:</strong>
                                    <span data-pii-blur="true">${alternateAddress.altPmAddressLine1()}@if (alternateAddress.altPmCity() != null && !alternateAddress.altPmCity().isBlank()), ${alternateAddress.altPmCity()}@endif@if (alternateAddress.altPmPostalCode() != null && !alternateAddress.altPmPostalCode().isBlank()) <span class="b3c-num">${alternateAddress.altPmPostalCode()}</span>@endif</span>
                                </span>
                                @if (altPmMask > 0)
                                    <span class="b3c-chip b3c-chip--info">${TransportationModels.formatDaysMask(altPmMask)}</span>
                                @endif
                            </li>
                        @endif
                        @if (hasAltCaregiver)
                            <li>
                                <span>
                                    <strong>Alternate caregiver:</strong>
                                    @if (alternateAddress.altCaregiverName() != null && !alternateAddress.altCaregiverName().isBlank())
                                        <span data-pii-blur="true">${alternateAddress.altCaregiverName()}</span>
                                    @endif
                                    @if (alternateAddress.altCaregiverPhone() != null && !alternateAddress.altCaregiverPhone().isBlank())
                                        · <span class="b3c-num" data-pii-blur="true">${alternateAddress.altCaregiverPhone()}</span>
                                    @endif
                                </span>
                            </li>
                        @endif
                    </ul>
                @endif

                @if (acc.canEditAssignments())
                    <h3 class="trn-subhead">Update alternate daycare / split-custody schedule</h3>
                    <form class="trn-form-grid" method="post" action="/students/${student.id()}/transportation/alternate-address">
                        @template.layout.csrf()
                        <div class="app-field trn-form-grid__full">
                            <label class="app-field__label" for="alt-am-street">AM alternate street address</label>
                            <input class="app-field__input" id="alt-am-street" type="text" name="altAmAddressLine1"
                                   value="${alternateAddress != null && alternateAddress.altAmAddressLine1() != null ? alternateAddress.altAmAddressLine1() : ""}"
                                   maxlength="200" placeholder="410 Maple Daycare Dr">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="alt-am-city">AM city</label>
                            <input class="app-field__input" id="alt-am-city" type="text" name="altAmCity"
                                   value="${alternateAddress != null && alternateAddress.altAmCity() != null ? alternateAddress.altAmCity() : ""}"
                                   maxlength="100">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="alt-am-zip">AM ZIP code</label>
                            <input class="app-field__input b3c-num" id="alt-am-zip" type="text" name="altAmPostalCode"
                                   value="${alternateAddress != null && alternateAddress.altAmPostalCode() != null ? alternateAddress.altAmPostalCode() : ""}"
                                   maxlength="20">
                        </div>
                        <div class="trn-form-grid__full trn-check-group">
                            <span class="app-field__label">AM alternate days</span>
                            <label class="app-check" for="alt-am-mon">
                                <input class="app-check__input" id="alt-am-mon" type="checkbox" name="altAmDays" value="1" checked="${(altAmMask & 1) != 0}">
                                <span>Mon</span>
                            </label>
                            <label class="app-check" for="alt-am-tue">
                                <input class="app-check__input" id="alt-am-tue" type="checkbox" name="altAmDays" value="2" checked="${(altAmMask & 2) != 0}">
                                <span>Tue</span>
                            </label>
                            <label class="app-check" for="alt-am-wed">
                                <input class="app-check__input" id="alt-am-wed" type="checkbox" name="altAmDays" value="4" checked="${(altAmMask & 4) != 0}">
                                <span>Wed</span>
                            </label>
                            <label class="app-check" for="alt-am-thu">
                                <input class="app-check__input" id="alt-am-thu" type="checkbox" name="altAmDays" value="8" checked="${(altAmMask & 8) != 0}">
                                <span>Thu</span>
                            </label>
                            <label class="app-check" for="alt-am-fri">
                                <input class="app-check__input" id="alt-am-fri" type="checkbox" name="altAmDays" value="16" checked="${(altAmMask & 16) != 0}">
                                <span>Fri</span>
                            </label>
                        </div>

                        <div class="app-field trn-form-grid__full">
                            <label class="app-field__label" for="alt-pm-street">PM alternate street address</label>
                            <input class="app-field__input" id="alt-pm-street" type="text" name="altPmAddressLine1"
                                   value="${alternateAddress != null && alternateAddress.altPmAddressLine1() != null ? alternateAddress.altPmAddressLine1() : ""}"
                                   maxlength="200" placeholder="720 Cedar Aftercare Way">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="alt-pm-city">PM city</label>
                            <input class="app-field__input" id="alt-pm-city" type="text" name="altPmCity"
                                   value="${alternateAddress != null && alternateAddress.altPmCity() != null ? alternateAddress.altPmCity() : ""}"
                                   maxlength="100">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="alt-pm-zip">PM ZIP code</label>
                            <input class="app-field__input b3c-num" id="alt-pm-zip" type="text" name="altPmPostalCode"
                                   value="${alternateAddress != null && alternateAddress.altPmPostalCode() != null ? alternateAddress.altPmPostalCode() : ""}"
                                   maxlength="20">
                        </div>
                        <div class="trn-form-grid__full trn-check-group">
                            <span class="app-field__label">PM alternate days</span>
                            <label class="app-check" for="alt-pm-mon">
                                <input class="app-check__input" id="alt-pm-mon" type="checkbox" name="altPmDays" value="1" checked="${(altPmMask & 1) != 0}">
                                <span>Mon</span>
                            </label>
                            <label class="app-check" for="alt-pm-tue">
                                <input class="app-check__input" id="alt-pm-tue" type="checkbox" name="altPmDays" value="2" checked="${(altPmMask & 2) != 0}">
                                <span>Tue</span>
                            </label>
                            <label class="app-check" for="alt-pm-wed">
                                <input class="app-check__input" id="alt-pm-wed" type="checkbox" name="altPmDays" value="4" checked="${(altPmMask & 4) != 0}">
                                <span>Wed</span>
                            </label>
                            <label class="app-check" for="alt-pm-thu">
                                <input class="app-check__input" id="alt-pm-thu" type="checkbox" name="altPmDays" value="8" checked="${(altPmMask & 8) != 0}">
                                <span>Thu</span>
                            </label>
                            <label class="app-check" for="alt-pm-fri">
                                <input class="app-check__input" id="alt-pm-fri" type="checkbox" name="altPmDays" value="16" checked="${(altPmMask & 16) != 0}">
                                <span>Fri</span>
                            </label>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="alt-cg-name">Daycare / caregiver name</label>
                            <input class="app-field__input" id="alt-cg-name" type="text" name="altCaregiverName"
                                   value="${alternateAddress != null && alternateAddress.altCaregiverName() != null ? alternateAddress.altCaregiverName() : ""}"
                                   maxlength="120">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="alt-cg-phone">Daycare / caregiver phone</label>
                            <input class="app-field__input b3c-num" id="alt-cg-phone" type="tel" name="altCaregiverPhone"
                                   value="${alternateAddress != null && alternateAddress.altCaregiverPhone() != null ? alternateAddress.altCaregiverPhone() : ""}"
                                   maxlength="40">
                        </div>
                        <div class="trn-form-actions">
                            <button type="submit" class="app-button app-button--main">Save alternate address</button>
                        </div>
                    </form>
                @endif
            </section>

            <section class="b3c-box" aria-labelledby="stu-trn-pickup-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stu-trn-pickup-title">Authorized stop-pickup contacts</h2>
                </div>
                @if (view.pickupContacts().isEmpty())
                    <p class="b3c-box__empty">No guardian or pickup contacts on file.</p>
                @else
                    <ul class="trn-flat-list">
                        @for (var c : view.pickupContacts())
                            <li>
                                <span>
                                    <strong data-pii-blur="true">${c.name()}</strong>
                                    @if (c.relationship() != null) <span class="b3c-quiet">(${c.relationship()})</span>@endif
                                    @if (c.phone() != null) · <span class="b3c-num" data-pii-blur="true">${c.phone()}</span>@endif
                                </span>
                                @if (c.custodyRestricted())
                                    <span class="b3c-chip b3c-chip--alert">Do not release</span>
                                @endif
                            </li>
                        @endfor
                    </ul>
                @endif
            </section>

            @if (acc.canAccessConfidential())
                <section class="b3c-box" aria-labelledby="stu-trn-tier3-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="stu-trn-tier3-title">Confidential McKinney-Vento &amp; Foster Care transport</h2>
                        <span class="b3c-box__meta">Tier 3 · restricted</span>
                    </div>
                    <div class="trn-banner trn-banner--teal trn-banner--spaced" role="note">
                        <div>
                            <p class="trn-banner__title">Confidential McKinney-Vento &amp; Foster Care arrangements</p>
                            <p class="trn-banner__text">AES-256-GCM encrypted at rest · every view is logged · liaison only, never exposed to rosters, vendors, or AI</p>
                        </div>
                    </div>
                    @if (view.confidentialArrangements().isEmpty())
                        <p class="b3c-box__empty">No confidential school-of-origin transportation arrangements on file.</p>
                    @else
                        <div class="trn-note-list">
                            @for (var ca : view.confidentialArrangements())
                                !{String caProg = "mckinney_vento".equals(ca.programType()) ? "McKinney-Vento" : ("foster_care".equals(ca.programType()) ? "Foster Care" : (ca.programType() == null || ca.programType().isBlank() ? "" : Character.toUpperCase(ca.programType().charAt(0)) + ca.programType().substring(1).replace('_', ' ')));
                                  String caArr = ca.arrangementType() == null || ca.arrangementType().isBlank() ? "" : Character.toUpperCase(ca.arrangementType().charAt(0)) + ca.arrangementType().substring(1).replace('_', ' ');}
                                <article class="trn-note-card">
                                    <div class="trn-note-card__head">
                                        <strong>${caProg} · ${caArr}</strong>
                                        <span class="b3c-quiet">Origin: ${ca.schoolOfOriginName()} · Effective <span class="b3c-num">${ca.effectiveFrom().toString()}</span> · ${ca.kekVersion() != null ? ca.kekVersion() : "metadata"}</span>
                                    </div>
                                    @if (ca.notesPlaintext() != null && !ca.notesPlaintext().isBlank())
                                        <p class="trn-note-card__body" data-pii-blur="true">${ca.notesPlaintext()}</p>
                                    @endif
                                </article>
                            @endfor
                        </div>
                    @endif

                    <form class="trn-form-grid" method="post" action="/students/${student.id()}/transportation/confidential">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="conf-prog">Program</label>
                            <select class="app-field__select" id="conf-prog" name="programType" required>
                                <option value="mckinney_vento">McKinney-Vento</option>
                                <option value="foster_care">Foster Care</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="conf-arr">Arrangement</label>
                            <select class="app-field__select" id="conf-arr" name="arrangementType" required>
                                <option value="district_bus">District bus</option>
                                <option value="shared_district">Shared neighboring district</option>
                                <option value="rideshare_cab">Alternate carrier / cab</option>
                                <option value="parent_reimbursement">Parent mileage reimbursement</option>
                                <option value="transit_pass">Transit pass</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="conf-origin">School of origin</label>
                            <select class="app-field__select" id="conf-origin" name="schoolOfOriginId">
                                @for (var sc : schools)
                                    <option value="${sc.id()}" selected="${sc.id() == student.schoolId()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="conf-cost">Monthly cost estimate ($)</label>
                            <input class="app-field__input b3c-num" id="conf-cost" type="number" step="0.01" min="0" name="monthlyCostEstimate">
                        </div>
                        <div class="app-field trn-form-grid__full">
                            <label class="app-field__label" for="conf-notes">Encrypted pickup &amp; liaison notes (never exposed to rosters, vendors, or AI)</label>
                            <textarea class="app-field__input app-field__input--multiline" id="conf-notes" name="notes" rows="3"></textarea>
                        </div>
                        <div class="trn-form-actions">
                            <button type="submit" class="app-button app-button--main">Encrypt &amp; save arrangement</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
