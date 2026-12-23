@import java.math.BigDecimal
@import java.math.RoundingMode
@import java.time.ZoneId
@import java.time.format.DateTimeFormatter
@import java.util.Locale
@import org.hydrogen.domain.home.BriefingModels.BriefingSnapshotSummary
@import org.hydrogen.domain.home.BriefingModels.LunchSummary
@import org.hydrogen.domain.home.BriefingModels.PrincipalBriefing
@import org.hydrogen.domain.home.BriefingModels.SpikeMetric
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PrincipalBriefing briefing
@param ZoneId timeZone
@param String notice = null
@param String error = null
!{var cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();
  var zone = timeZone != null ? timeZone : ZoneId.systemDefault();
  var dayFmt = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.US);
  var timeFmt = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
  var stampFmt = DateTimeFormatter.ofPattern("h:mm a z", Locale.US);
  String dateIso = briefing.briefingDate().toString();
  String dateLabel = dayFmt.format(briefing.briefingDate());
  String generatedLabel = stampFmt.format(briefing.generatedAt().atZone(zone));
  var school = briefing.school();
  long schoolId = school.schoolId();
  boolean isElementary = school.isElementaryAmPm();
  int unsubmittedCount = briefing.unsubmittedSections().size();
  int uncoveredCount = briefing.uncoveredSubs().size();
  int moversCount = briefing.chronicMovers().size();
  SpikeMetric clinic = briefing.clinicSpikes();
  SpikeMetric behavior = briefing.behaviorSpikes();
  LunchSummary lunch = briefing.lunchSummary();
  BriefingSnapshotSummary snapshot = briefing.latestSnapshot();
  Integer subPct = briefing.attendanceSubmissionPercent();
  String unsubmittedTone = unsubmittedCount == 0 ? "ok" : (unsubmittedCount >= 4 ? "alert" : "warn");
  String uncoveredTone = uncoveredCount == 0 ? "ok" : "alert";
  String moversTone = moversCount == 0 ? "ok" : (moversCount >= 5 ? "alert" : "warn");
  String spikeTone = (clinic.spike() || behavior.spike()) ? "alert" : ((clinic.todayCount() > 0 || behavior.todayCount() > 0) ? "info" : "ok");
  String lunchTone = !lunch.lunchCountEnabled() ? "neutral" : (lunch.expectedRooms() > 0 && lunch.submittedRooms() >= lunch.expectedRooms() ? "ok" : (lunch.pastCutoff() ? "warn" : "info"));
  String kitchenHref = (lunch.kitchenRollupHref() != null && !lunch.kitchenRollupHref().isBlank()) ? lunch.kitchenRollupHref() : "/cafeteria/kitchen-rollup?schoolId=" + schoolId + "&date=" + dateIso;
  int lunchProgressMax = Math.max(1, lunch.expectedRooms());
  int lunchProgressVal = Math.min(lunchProgressMax, Math.max(0, lunch.submittedRooms()));
  String clinicAvgLabel = clinic.baselineDailyAvg().setScale(1, RoundingMode.HALF_UP).toPlainString();
  String clinicDeltaLabel = (clinic.deltaFromBaseline().compareTo(BigDecimal.ZERO) >= 0 ? "+" : "") + clinic.deltaFromBaseline().setScale(1, RoundingMode.HALF_UP).toPlainString();
  String behaviorAvgLabel = behavior.baselineDailyAvg().setScale(1, RoundingMode.HALF_UP).toPlainString();
  String behaviorDeltaLabel = (behavior.deltaFromBaseline().compareTo(BigDecimal.ZERO) >= 0 ? "+" : "") + behavior.deltaFromBaseline().setScale(1, RoundingMode.HALF_UP).toPlainString();}
@template.layout.b3c_shell(
    pageTitle = "Morning Briefing",
    districtName = districtName,
    schoolName = school.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Morning Briefing",
    heading = "Morning Briefing",
    stepper = @`<span class="b3c-list-meta">Updated <b class="b3c-num">${generatedLabel}</b></span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/attendance/clerk?schoolId=${schoolId}&amp;date=${dateIso}">Attendance desk</a>
        <a class="app-button app-button--quiet" href="/home">Back to Home</a>
    `,
    extraCss = "/css/students.css,/css/principal_briefing.css",
    main = @`
        <div class="pb-page">
            @if (notice != null && !notice.isBlank())
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            <section class="pb-toolbar" aria-label="Briefing scope and baseline">
                <form method="get" action="/home/briefing" class="pb-filter-form">
                    @if (briefing.availableSchools().size() > 1)
                        <div class="pb-field">
                            <label class="pb-field__label" for="pb-school">Building</label>
                            <select id="pb-school" name="schoolId" class="pb-field__select" data-pb-auto-submit>
                                @for (var opt : briefing.availableSchools())
                                    <option value="${opt.schoolId()}" selected="${opt.schoolId() == schoolId}">${opt.schoolName()}</option>
                                @endfor
                            </select>
                        </div>
                    @else
                        <input type="hidden" name="schoolId" value="${schoolId}">
                    @endif
                    <div class="pb-field">
                        <label class="pb-field__label" for="pb-date">Briefing date</label>
                        <input id="pb-date" type="date" name="date" class="pb-field__input b3c-num" value="${dateIso}">
                    </div>
                    <button type="submit" class="pb-btn pb-btn--primary">Apply</button>
                    <a class="pb-btn" href="/home/briefing?schoolId=${schoolId}">Today</a>
                </form>

                <div class="pb-toolbar__snapshot">
                    @if (snapshot != null)
                        !{String snapTime = stampFmt.format(snapshot.capturedAt().atZone(zone));}
                        <span class="pb-snapshot-meta" data-pb-snapshot-stamp>
                            @template.layout.icon(name = "fact_check")
                            <span>Baseline saved <b class="b3c-num">${snapTime}</b>@if (snapshot.capturedByName() != null && !snapshot.capturedByName().isBlank()) by ${snapshot.capturedByName()}@endif</span>
                        </span>
                    @else
                        <span class="pb-snapshot-meta">No baseline snapshot saved for ${dateLabel} yet</span>
                    @endif
                    @if (briefing.canCaptureSnapshot())
                        <form method="post" action="/home/briefing/snapshot" class="pb-inline-form">
                            @template.layout.csrf()
                            <input type="hidden" name="schoolId" value="${schoolId}">
                            <input type="hidden" name="date" value="${dateIso}">
                            <button type="submit" class="pb-btn">Capture baseline snapshot</button>
                        </form>
                    @endif
                </div>
            </section>

            <nav class="pb-kpi-strip" aria-label="8:30 AM building pulse">
                <a class="pb-kpi pb-kpi--${unsubmittedTone}" href="#panel-rollcall">
                    <span class="pb-kpi__label">Unsubmitted roll-calls</span>
                    <strong class="pb-kpi__value b3c-num">${unsubmittedCount}</strong>
                    <span class="pb-kpi__meta b3c-num">${briefing.submittedAttendanceSections()} of ${briefing.expectedAttendanceSections()} submitted@if (subPct != null) (${subPct}%)@endif</span>
                </a>
                <a class="pb-kpi pb-kpi--${uncoveredTone}" href="#panel-substitutes">
                    <span class="pb-kpi__label">Uncovered substitutes</span>
                    <strong class="pb-kpi__value b3c-num">${uncoveredCount}</strong>
                    <span class="pb-kpi__meta">${uncoveredCount == 0 ? "All classes covered" : "Needs coverage follow-up"}</span>
                </a>
                <a class="pb-kpi pb-kpi--${moversTone}" href="#panel-chronic">
                    <span class="pb-kpi__label">Overnight chronic movers</span>
                    <strong class="pb-kpi__value b3c-num">${moversCount}</strong>
                    <span class="pb-kpi__meta">${moversCount == 0 ? "No new threshold crossings" : "Crossed attendance tier"}</span>
                </a>
                <a class="pb-kpi pb-kpi--${spikeTone}" href="#panel-spikes">
                    <span class="pb-kpi__label">Clinic &amp; behavior today</span>
                    <strong class="pb-kpi__value b3c-num">${clinic.todayCount()} / ${behavior.todayCount()}</strong>
                    <span class="pb-kpi__meta">${(clinic.spike() || behavior.spike()) ? "Above 14-day baseline" : "Within 14-day baseline"}</span>
                </a>
                <a class="pb-kpi pb-kpi--${lunchTone}" href="#panel-lunch">
                    <span class="pb-kpi__label">Building lunch count</span>
                    <strong class="pb-kpi__value b3c-num">${lunch.totalMeals()}</strong>
                    <span class="pb-kpi__meta b3c-num">${lunch.submittedRooms()} of ${lunch.expectedRooms()} rooms reported</span>
                </a>
            </nav>

            <div class="pb-grid">
                <%-- Panel 1: Unsubmitted Roll-Calls + 1-click Nudge + Elementary quick link --%>
                <section id="panel-rollcall" class="pb-panel pb-panel--wide" aria-labelledby="pb-rollcall-title">
                    <div class="pb-panel__head">
                        <div class="pb-panel__title-group">
                            <h2 id="pb-rollcall-title" class="pb-panel__title">1. Unsubmitted Roll-Calls</h2>
                            <span class="pb-badge pb-badge--${unsubmittedTone} b3c-num">${unsubmittedCount} open</span>
                            @if (isElementary)
                                <span class="pb-badge pb-badge--info">Elementary AM/PM</span>
                            @endif
                        </div>
                        <div class="pb-panel__head-actions">
                            @if (school.amRollcallCutoff() != null)
                                <span class="pb-panel__meta">Cutoff <b class="b3c-num">${timeFmt.format(school.amRollcallCutoff())}</b></span>
                            @endif
                            <a class="pb-panel__link" href="/attendance/clerk?schoolId=${schoolId}&amp;date=${dateIso}">Open attendance desk</a>
                        </div>
                    </div>
                    @if (briefing.unsubmittedSections().isEmpty())
                        <p class="pb-panel__empty">We are all caught up — every scheduled class for ${school.schoolName()} has submitted attendance for ${dateLabel}.</p>
                    @else
                        <div class="pb-panel__subbar">
                            <div class="pb-search-group">
                                <label class="b3c-sr-only" for="pb-rollcall-filter">Filter unsubmitted classes by teacher, course, or room</label>
                                <input id="pb-rollcall-filter" type="search" class="pb-search-input"
                                       placeholder="Filter by teacher, class, period, or room (press F)"
                                       autocomplete="off" data-pb-filter>
                            </div>
                            <span class="pb-panel__meta b3c-num" data-pb-filter-count>${unsubmittedCount} of ${unsubmittedCount} shown</span>
                        </div>
                        <div class="pb-panel__scroll">
                            <table class="pb-table" data-no-row-select>
                                <caption class="b3c-sr-only">Unsubmitted roll-calls for ${school.schoolName()} on ${dateLabel}</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Period &amp; Start</th>
                                        <th scope="col">Class &amp; Room</th>
                                        <th scope="col">Teacher</th>
                                        <th scope="col" class="pb-table__num">Roster</th>
                                        <th scope="col">Status</th>
                                        <th scope="col" class="pb-table__actions">Actions</th>
                                    </tr>
                                </thead>
                                <tbody data-pb-filter-list>
                                    @for (var item : briefing.unsubmittedSections())
                                        !{String teacherLabel = (item.teacherNames() != null && !item.teacherNames().isBlank()) ? item.teacherNames() : "Unassigned";
                                          String periodLabel = (item.periodCode() != null && !item.periodCode().isBlank()) ? item.periodCode() : (isElementary ? "Homeroom" : "All day");
                                          String startLabel = item.startsAt() != null ? timeFmt.format(item.startsAt()) : "—";
                                          String rollHref = isElementary ? "/attendance/elementary/" + item.sectionId() + "?date=" + dateIso : ((item.attendanceHref() != null && !item.attendanceHref().isBlank()) ? item.attendanceHref() : "/attendance/sections/" + item.sectionId() + "?date=" + dateIso);
                                          String searchKey = (item.courseCode() != null ? item.courseCode() : "") + " " + (item.courseTitle() != null ? item.courseTitle() : "") + " " + teacherLabel + " " + periodLabel + " " + (item.room() != null ? item.room() : "");
                                          long cooldownMins = Math.max(1L, (item.cooldownSecondsRemaining() + 59L) / 60L);
                                          String cooldownIso = item.nudgeOnCooldown() && item.cooldownSecondsRemaining() > 0 ? briefing.generatedAt().plusSeconds(item.cooldownSecondsRemaining()).toString() : "";}
                                        <tr data-pb-row data-pb-search="${searchKey}">
                                            <td>
                                                <span class="pb-cell-primary b3c-num">${periodLabel}</span>
                                                <span class="pb-cell-meta b3c-num">${startLabel}</span>
                                            </td>
                                            <th scope="row">
                                                <span class="pb-cell-primary">${item.courseTitle()} <span class="b3c-num">(${item.courseCode()} §${item.sectionNumber()})</span></span>
                                                @if (item.room() != null && !item.room().isBlank())
                                                    <span class="pb-cell-meta">Room ${item.room()}</span>
                                                @endif
                                            </th>
                                            <td>${teacherLabel}</td>
                                            <td class="pb-table__num b3c-num">${item.enrolledCount()}</td>
                                            <td>
                                                @if (item.pastCutoff())
                                                    <span class="pb-badge pb-badge--alert">Past cutoff</span>
                                                @else
                                                    <span class="pb-badge pb-badge--warn">Pending</span>
                                                @endif
                                                @if (item.lastNudgedAt() != null)
                                                    <span class="pb-cell-meta b3c-num">Nudged ${timeFmt.format(item.lastNudgedAt().atZone(zone))}</span>
                                                @endif
                                            </td>
                                            <td class="pb-table__actions">
                                                <div class="pb-row-actions">
                                                    <a class="pb-btn" href="${rollHref}">${isElementary ? "Elementary roll-call" : "Open roll"}</a>
                                                    @if (briefing.canNudge())
                                                        <form method="post" action="/home/briefing/nudge" class="pb-inline-form" data-pb-nudge-form>
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="schoolId" value="${schoolId}">
                                                            <input type="hidden" name="sectionId" value="${item.sectionId()}">
                                                            <input type="hidden" name="date" value="${dateIso}">
                                                            @if (item.nudgeOnCooldown())
                                                                <button type="submit" class="pb-btn pb-btn--cooldown" disabled
                                                                        data-pb-nudge-btn
                                                                        data-pb-cooldown-until="${cooldownIso}">Nudged (${cooldownMins}m left)</button>
                                                            @else
                                                                <button type="submit" class="pb-btn pb-btn--nudge" data-pb-nudge-btn>Nudge teacher</button>
                                                            @endif
                                                        </form>
                                                    @endif
                                                </div>
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                        <p class="pb-panel__empty" data-pb-filter-empty hidden>No unsubmitted classes match that filter.</p>
                    @endif
                </section>

                <%-- Panel 2: Uncovered Substitute Gaps --%>
                <section id="panel-substitutes" class="pb-panel" aria-labelledby="pb-subs-title">
                    <div class="pb-panel__head">
                        <div class="pb-panel__title-group">
                            <h2 id="pb-subs-title" class="pb-panel__title">2. Uncovered Substitute Gaps</h2>
                            <span class="pb-badge pb-badge--${uncoveredTone} b3c-num">${uncoveredCount} open</span>
                        </div>
                        <a class="pb-panel__link" href="/substitutes">Open substitutes</a>
                    </div>
                    @if (briefing.uncoveredSubs().isEmpty())
                        <p class="pb-panel__empty">We have every absence covered — no unfilled substitute gaps or unredeemed day passes right now.</p>
                    @else
                        <div class="pb-panel__scroll">
                            <table class="pb-table" data-no-row-select>
                                <caption class="b3c-sr-only">Uncovered substitute assignments for ${school.schoolName()} on ${dateLabel}</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Absent staff</th>
                                        <th scope="col">Coverage</th>
                                        <th scope="col">Sections</th>
                                        <th scope="col" class="pb-table__actions">Action</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var sub : briefing.uncoveredSubs())
                                        !{String subHref = (sub.substitutesHref() != null && !sub.substitutesHref().isBlank()) ? sub.substitutesHref() : "/substitutes";
                                          String subBadgeTone = "unfilled".equalsIgnoreCase(sub.coverageTier()) ? "alert" : "warn";}
                                        <tr>
                                            <th scope="row">
                                                <span class="pb-cell-primary">${sub.absentTeacherName()}</span>
                                                @if (sub.reasonKind() != null && !sub.reasonKind().isBlank())
                                                    <span class="pb-cell-meta">${sub.reasonKind()}</span>
                                                @endif
                                            </th>
                                            <td>
                                                <span class="pb-badge pb-badge--${subBadgeTone}">${sub.statusLabel()}</span>
                                                @if (sub.coverageSpan() != null && !sub.coverageSpan().isBlank())
                                                    <span class="pb-cell-meta">${sub.coverageSpan()}</span>
                                                @endif
                                            </td>
                                            <td>
                                                <span class="pb-cell-primary b3c-num">${sub.affectedSectionCount()} ${sub.affectedSectionCount() == 1 ? "class" : "classes"}</span>
                                                @if (sub.sectionSummary() != null && !sub.sectionSummary().isBlank())
                                                    <span class="pb-cell-meta">${sub.sectionSummary()}</span>
                                                @endif
                                            </td>
                                            <td class="pb-table__actions">
                                                <a class="pb-btn" href="${subHref}">Assign cover</a>
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

                <%-- Panel 3: Overnight Chronic-Absence Movers (blur-protected student names) --%>
                <section id="panel-chronic" class="pb-panel" aria-labelledby="pb-chronic-title">
                    <div class="pb-panel__head">
                        <div class="pb-panel__title-group">
                            <h2 id="pb-chronic-title" class="pb-panel__title">3. Overnight Chronic-Absence Movers</h2>
                            <span class="pb-badge pb-badge--${moversTone} b3c-num">${moversCount} ${moversCount == 1 ? "student" : "students"}</span>
                        </div>
                        <a class="pb-panel__link" href="/attendance/truancy?schoolId=${schoolId}">Truancy tracker</a>
                    </div>
                    @if (briefing.chronicMovers().isEmpty())
                        <p class="pb-panel__empty">No students crossed a chronic-absence or attendance tier threshold since the prior school day.</p>
                    @else
                        <div class="pb-panel__scroll">
                            <table class="pb-table" data-no-row-select>
                                <caption class="b3c-sr-only">Students who crossed chronic-absence thresholds overnight</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Student</th>
                                        <th scope="col">Grade</th>
                                        <th scope="col">Threshold</th>
                                        <th scope="col" class="pb-table__num">Absence rate</th>
                                        <th scope="col" class="pb-table__num">Unexcused</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var mover : briefing.chronicMovers())
                                        !{String studentHref = (mover.studentHref() != null && !mover.studentHref().isBlank()) ? mover.studentHref() : "/students/" + mover.studentId();
                                          String curPct = mover.absenceRatePct() != null ? mover.absenceRatePct().setScale(1, RoundingMode.HALF_UP).toPlainString() + "%" : "—";
                                          String prevPct = mover.priorAbsenceRatePct() != null ? mover.priorAbsenceRatePct().setScale(1, RoundingMode.HALF_UP).toPlainString() + "%" : null;
                                          String unexcusedLabel = mover.unexcusedDays() != null ? mover.unexcusedDays().setScale(1, RoundingMode.HALF_UP).toPlainString() + "d" : "0.0d";}
                                        <tr>
                                            <th scope="row">
                                                <a class="pb-student-link" href="${studentHref}"><span data-pii-blur>${mover.displayName()}</span></a>
                                                @if (mover.sisId() != null && !mover.sisId().isBlank())
                                                    <span class="pb-cell-meta b3c-num" data-pii-blur>${mover.sisId()}</span>
                                                @endif
                                            </th>
                                            <td class="b3c-num">${mover.gradeLevel() != null ? mover.gradeLevel() : "—"}</td>
                                            <td><span class="pb-badge pb-badge--warn">${mover.crossedThreshold()}</span></td>
                                            <td class="pb-table__num">
                                                <span class="pb-cell-primary b3c-num">${curPct}</span>
                                                @if (prevPct != null)
                                                    <span class="pb-cell-meta b3c-num">prev ${prevPct}</span>
                                                @endif
                                            </td>
                                            <td class="pb-table__num">
                                                <span class="pb-cell-primary b3c-num">${unexcusedLabel}</span>
                                                <span class="pb-cell-meta b3c-num">${mover.enrolledDays()}d enrolled</span>
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

                <%-- Panel 4: Clinic & Behavior Spike Deltas vs 14-day Baseline (Aggregate Counts Only) --%>
                <section id="panel-spikes" class="pb-panel" aria-labelledby="pb-spikes-title">
                    <div class="pb-panel__head">
                        <div class="pb-panel__title-group">
                            <h2 id="pb-spikes-title" class="pb-panel__title">4. Clinic &amp; Behavior Spikes</h2>
                            <span class="pb-badge pb-badge--${spikeTone}">${(clinic.spike() || behavior.spike()) ? "Spike flagged" : "Steady"}</span>
                        </div>
                        <span class="pb-panel__meta">vs 14-day daily average</span>
                    </div>
                    <div class="pb-panel__body">
                        <div class="pb-spike-grid">
                            <article class="pb-spike-card${clinic.spike() ? " pb-spike-card--spike" : (clinic.deltaFromBaseline().compareTo(BigDecimal.ZERO) > 0 ? " pb-spike-card--elevated" : "")}">
                                <div class="pb-spike-card__top">
                                    <h3 class="pb-spike-card__title">Health Clinic Visits</h3>
                                    <span class="pb-badge pb-badge--${clinic.spike() ? "alert" : "neutral"}">${clinic.spike() ? "Spike" : "Normal"}</span>
                                </div>
                                <div class="pb-spike-card__numbers">
                                    <strong class="pb-spike-card__today b3c-num">${clinic.todayCount()}</strong>
                                    <span class="pb-spike-card__baseline b3c-num">today · ${clinicAvgLabel}/day avg</span>
                                </div>
                                <p class="pb-spike-card__delta b3c-num">Delta: <strong>${clinicDeltaLabel}</strong> (${clinic.baselineDaysSampled()} instructional ${clinic.baselineDaysSampled() == 1 ? "day" : "days"} sampled)</p>
                            </article>

                            <article class="pb-spike-card${behavior.spike() ? " pb-spike-card--spike" : (behavior.deltaFromBaseline().compareTo(BigDecimal.ZERO) > 0 ? " pb-spike-card--elevated" : "")}">
                                <div class="pb-spike-card__top">
                                    <h3 class="pb-spike-card__title">Behavior Incidents</h3>
                                    <span class="pb-badge pb-badge--${behavior.spike() ? "alert" : "neutral"}">${behavior.spike() ? "Spike" : "Normal"}</span>
                                </div>
                                <div class="pb-spike-card__numbers">
                                    <strong class="pb-spike-card__today b3c-num">${behavior.todayCount()}</strong>
                                    <span class="pb-spike-card__baseline b3c-num">today · ${behaviorAvgLabel}/day avg</span>
                                </div>
                                <p class="pb-spike-card__delta b3c-num">Delta: <strong>${behaviorDeltaLabel}</strong> (${behavior.baselineDaysSampled()} instructional ${behavior.baselineDaysSampled() == 1 ? "day" : "days"} sampled)</p>
                            </article>
                        </div>
                        <p class="pb-privacy-note">We show aggregate building counts only here — clinical notes and student health details remain sealed.</p>
                    </div>
                </section>

                <%-- Panel 5: Building Lunch Totals --%>
                <section id="panel-lunch" class="pb-panel" aria-labelledby="pb-lunch-title">
                    <div class="pb-panel__head">
                        <div class="pb-panel__title-group">
                            <h2 id="pb-lunch-title" class="pb-panel__title">5. Building Lunch Totals</h2>
                            <span class="pb-badge pb-badge--${lunchTone} b3c-num">${lunch.totalMeals()} meals</span>
                        </div>
                        <a class="pb-panel__link" href="${kitchenHref}">Kitchen rollup</a>
                    </div>
                    <div class="pb-panel__body">
                        @if (!lunch.lunchCountEnabled() && lunch.submittedRooms() == 0 && lunch.totalMeals() == 0)
                            <p class="pb-panel__empty">Daily classroom lunch counts are not turned on for ${school.schoolName()} yet. We can still review cafeteria prep in the <a class="pb-panel__link" href="${kitchenHref}">Kitchen rollup</a>.</p>
                        @else
                            <div class="pb-lunch-summary">
                                <div class="pb-lunch-progress-head">
                                    <span class="b3c-num"><strong>${lunch.submittedRooms()}</strong> of <strong>${lunch.expectedRooms()}</strong> rooms submitted</span>
                                    @if (lunch.cutoffTime() != null)
                                        <span class="b3c-num">Kitchen cutoff ${timeFmt.format(lunch.cutoffTime())}@if (lunch.pastCutoff()) · Past cutoff@endif</span>
                                    @endif
                                </div>
                                <progress class="pb-progress-bar" value="${lunchProgressVal}" max="${lunchProgressMax}" aria-label="Rooms submitted for lunch count"></progress>

                                <div class="pb-lunch-grid" role="list" aria-label="Meal choices">
                                    <div class="pb-lunch-tile" role="listitem">
                                        <span class="pb-lunch-tile__label">Hot</span>
                                        <strong class="pb-lunch-tile__count b3c-num">${lunch.hotTotal()}</strong>
                                    </div>
                                    <div class="pb-lunch-tile" role="listitem">
                                        <span class="pb-lunch-tile__label">Cold</span>
                                        <strong class="pb-lunch-tile__count b3c-num">${lunch.coldTotal()}</strong>
                                    </div>
                                    <div class="pb-lunch-tile" role="listitem">
                                        <span class="pb-lunch-tile__label">Sack</span>
                                        <strong class="pb-lunch-tile__count b3c-num">${lunch.sackTotal()}</strong>
                                    </div>
                                    <div class="pb-lunch-tile" role="listitem">
                                        <span class="pb-lunch-tile__label">Milk</span>
                                        <strong class="pb-lunch-tile__count b3c-num">${lunch.milkTotal()}</strong>
                                    </div>
                                    <div class="pb-lunch-tile" role="listitem">
                                        <span class="pb-lunch-tile__label">Home</span>
                                        <strong class="pb-lunch-tile__count b3c-num">${lunch.homeTotal()}</strong>
                                    </div>
                                </div>

                                <div class="pb-lunch-footer">
                                    <span class="b3c-num">Total served choices: <strong>${lunch.totalMeals()}</strong> · Absent excluded: <strong>${lunch.excludedAbsentCount()}</strong></span>
                                    @if (lunch.lastSubmittedAt() != null)
                                        <span class="b3c-num">Last room update ${stampFmt.format(lunch.lastSubmittedAt().atZone(zone))}</span>
                                    @endif
                                </div>
                            </div>
                        @endif
                    </div>
                </section>
            </div>
        </div>
        <script src="/js/principal_briefing.js" defer nonce="${cspNonce}"></script>
    `
)
