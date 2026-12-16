@import java.time.ZoneId
@import java.time.format.DateTimeFormatter
@import java.util.List
@import java.util.Locale
@import java.util.Map
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.transportation.DailyDismissalModels.LiveDismissalBoardView
@import org.hydrogen.domain.transportation.TransportationModels.RidershipScanRecord
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param LiveDismissalBoardView board
@param String activeView
@param String modeFilter = ""
@param Long homeroomId = null
@param boolean changedOnly = false
@param String searchQuery = ""
@param boolean waitingOnly = false
@param String notice = null
@param String error = null
@param Map<Long, RidershipScanRecord> latestScans = Map.of()
!{DateTimeFormatter scanTimeFmt = DateTimeFormatter.ofPattern("h:mm a", Locale.US).withZone(ZoneId.of("America/Detroit"));}
@template.layout.b3c_shell(
    pageTitle = "Daily dismissal",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Transportation",
    heading = "Daily dismissal",
    focusMode = true,
    stepper = @`<span class="b3c-list-meta"><b>${schoolName}</b> · <span class="b3c-num">${board.todayLabel()}</span> · Cutoff <b class="b3c-num">${board.cutoff().cutoffTimeLabel()}</b></span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/dismissal?schoolId=${board.schoolId()}&amp;view=passes">Bus passes (<span class="b3c-num">${board.busPassCount()}</span>)</a>
        <a class="app-button app-button--main" href="/dismissal/override?schoolId=${board.schoolId()}">@template.layout.icon(name = "add")Log Front Desk change</a>
    `,
    pivots = @`
        @if (board.canTransportDesk())
            @template.layout.pivot(label = "Routes", href = "/transportation?tab=routes&schoolId=" + board.schoolId())
            @template.layout.pivot(label = "Changes", href = "/transportation?tab=changes&schoolId=" + board.schoolId())
        @endif
        @if (board.canSync())
            @template.layout.pivot(label = "Sync", href = "/transportation?tab=sync&schoolId=" + board.schoolId())
        @endif
        @if (board.canCompliance())
            @template.layout.pivot(label = "Compliance", href = "/transportation?tab=compliance&schoolId=" + board.schoolId())
        @endif
        @template.layout.pivot(label = "Dismissal", href = "/dismissal?schoolId=" + board.schoolId(), current = true)
    `,
    extraCss = "/css/students.css,/css/transportation.css",
    main = @`
        <div class="trn-page trn-dismissal trn-touch" data-trn-dismissal-board>
            @if (notice != null && !notice.isBlank())
                <div class="trn-banner trn-banner--ok" role="status">
                    <div><p class="trn-banner__title">${notice}</p></div>
                </div>
            @elseif (error != null && !error.isBlank())
                <div class="trn-banner trn-banner--danger" role="alert">
                    <div><p class="trn-banner__title">${error}</p></div>
                </div>
            @elseif (board.cutoff().pastCutoff())
                <div class="trn-banner trn-banner--danger" role="status">
                    <div>
                        <p class="trn-banner__title">Past <span class="b3c-num">${board.cutoff().cutoffTimeLabel()}</span> cutoff · Portal submissions closed</p>
                        <p class="trn-banner__text">New changes require Front Desk override permission</p>
                    </div>
                    @if (board.canOverrideCutoff())
                        <a class="app-button app-button--standard" href="/dismissal/override?schoolId=${board.schoolId()}">Log override</a>
                    @endif
                </div>
            @elseif (board.cutoff().approachingCutoff())
                <div class="trn-banner trn-banner--warn" role="status">
                    <div>
                        <p class="trn-banner__title">Cutoff in <span class="b3c-num">${board.cutoff().minutesRemaining()}</span> minutes · <span class="b3c-num">${board.pendingRequestCount()}</span> requests awaiting approval</p>
                        <p class="trn-banner__text">Review pending portal requests before <span class="b3c-num">${board.cutoff().cutoffTimeLabel()}</span></p>
                    </div>
                    <a class="app-button app-button--standard" href="/dismissal?schoolId=${board.schoolId()}&amp;view=pending">Review pending</a>
                </div>
            @else
                <div class="trn-banner" role="status">
                    <div>
                        <p class="trn-banner__title">Portal dismissal changes open</p>
                        <p class="trn-banner__text">Cutoff at <span class="b3c-num">${board.cutoff().cutoffTimeLabel()}</span> · <span class="b3c-num">${board.cutoff().minutesRemaining()}</span> minutes remaining</p>
                    </div>
                    @if (schools.size() > 1)
                        <form method="get" action="/dismissal" class="trn-inline-form">
                            <input type="hidden" name="view" value="${activeView}">
                            <label class="b3c-sr-only" for="trn-board-school">Building</label>
                            <select class="app-field__select" id="trn-board-school" name="schoolId">
                                @for (var sc : schools)
                                    <option value="${sc.id()}" selected="${sc.id() == board.schoolId()}">${sc.name()}</option>
                                @endfor
                            </select>
                            <button type="submit" class="app-button app-button--standard">Switch</button>
                        </form>
                    @endif
                </div>
            @endif

            <nav class="trn-subnav" aria-label="Daily dismissal views">
                <a class="app-button ${"board".equals(activeView) ? "app-button--main" : "app-button--standard"}"
                   aria-current="${"board".equals(activeView) ? "page" : null}"
                   href="/dismissal?schoolId=${board.schoolId()}&amp;view=board">Live board</a>
                <a class="app-button ${"carline".equals(activeView) ? "app-button--main" : "app-button--standard"}"
                   aria-current="${"carline".equals(activeView) ? "page" : null}"
                   href="/dismissal?schoolId=${board.schoolId()}&amp;view=carline">Car-rider line</a>
                <a class="app-button ${"bus".equals(activeView) ? "app-button--main" : "app-button--standard"}"
                   aria-current="${"bus".equals(activeView) ? "page" : null}"
                   href="/dismissal?schoolId=${board.schoolId()}&amp;view=bus">Bus-loading queue</a>
                <a class="app-button ${"pending".equals(activeView) ? "app-button--main" : "app-button--standard"}"
                   aria-current="${"pending".equals(activeView) ? "page" : null}"
                   href="/dismissal?schoolId=${board.schoolId()}&amp;view=pending">Pending requests (<span class="b3c-num">${board.pendingRequestCount()}</span>)</a>
                <a class="app-button ${"passes".equals(activeView) ? "app-button--main" : "app-button--standard"}"
                   aria-current="${"passes".equals(activeView) ? "page" : null}"
                   href="/dismissal?schoolId=${board.schoolId()}&amp;view=passes">Bus passes</a>
                @if (board.canManageSettings())
                    <a class="app-button ${"settings".equals(activeView) ? "app-button--main" : "app-button--standard"}"
                       aria-current="${"settings".equals(activeView) ? "page" : null}"
                       href="/dismissal?schoolId=${board.schoolId()}&amp;view=settings">School settings</a>
                @endif
            </nav>

            <dl class="b3c-figures" aria-label="Daily dismissal metrics">
                <div class="${board.changedTodayCount() > 0 ? "trn-fig--warn" : ""}">
                    <dt>Changed today</dt>
                    <dd class="b3c-num">${board.changedTodayCount()}</dd>
                    <dd class="trn-fig__sub">Approved overrides &amp; passes</dd>
                </div>
                <div class="${board.pendingRequestCount() > 0 ? "trn-fig--danger" : "trn-fig--ok"}">
                    <dt>Pending requests</dt>
                    <dd class="b3c-num">${board.pendingRequestCount()}</dd>
                    <dd class="trn-fig__sub">Awaiting Front Desk review</dd>
                </div>
                <div>
                    <dt>Car-rider remaining</dt>
                    <dd class="b3c-num">${board.carRiderRemainingCount()}</dd>
                    <dd class="trn-fig__sub">Of <span class="b3c-num">${board.carRiderTotalCount()}</span> scheduled</dd>
                </div>
                <div class="trn-fig--ok">
                    <dt>Bus riders boarded</dt>
                    <dd class="b3c-num">${board.busBoardedCount()} / ${board.busTotalCount()}</dd>
                    <dd class="trn-fig__sub">Active PM bus riders</dd>
                </div>
                <div>
                    <dt>Left early or absent</dt>
                    <dd class="b3c-num">${board.leftEarlyOrAbsentCount()}</dd>
                    <dd class="trn-fig__sub">Front Desk, Health, Attendance</dd>
                </div>
            </dl>

            @if ("carline".equals(activeView))
                <section class="b3c-box" aria-labelledby="trn-carline-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="trn-carline-title">Car-rider line queue</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${board.carRiderRemainingCount()}</span> waiting</span>
                    </div>
                    <form method="get" action="/dismissal" class="b3c-filter">
                        <input type="hidden" name="schoolId" value="${board.schoolId()}">
                        <input type="hidden" name="view" value="carline">
                        <div class="app-field trn-filter-field">
                            <label class="app-field__label" for="trn-tag-search">Hangtag or student name</label>
                            <input class="app-field__input trn-tag-search" id="trn-tag-search" type="search" name="q"
                                   value="${searchQuery}" placeholder="Enter hangtag or last name" autocomplete="off"
                                   data-trn-carline-filter>
                        </div>
                        <label class="app-check" for="trn-waiting-only">
                            <input class="app-check__input" id="trn-waiting-only" type="checkbox" name="waitingOnly" value="true" checked="${waitingOnly}">
                            <span>Waiting only</span>
                        </label>
                        <button type="submit" class="app-button app-button--standard">Filter</button>
                    </form>

                    @if (board.carRiderGroups().isEmpty())
                        <p class="b3c-box__empty">No car-rider students match this filter.</p>
                    @else
                        <ul class="trn-queue-list" data-trn-queue-list>
                            @for (var group : board.carRiderGroups())
                                @for (var s : group.students())
                                    <li class="trn-queue-card${s.isCompleted() ? " trn-queue-card--done" : ""}"
                                        data-trn-search-text="${group.hangtagCode()} ${s.studentDisplayName()} ${s.sisId()}">
                                        <div class="trn-queue-card__left">
                                            <div class="trn-hangtag b3c-num" data-pii-blur="true">
                                                ${group.hasHangtag() ? "#" + group.hangtagCode() : "CAR"}
                                            </div>
                                            <div class="trn-queue-card__info">
                                                <p class="trn-queue-card__name"><a href="/students/${s.studentId()}/record" data-pii-blur="true">${s.studentDisplayName()}</a></p>
                                                <div class="b3c-quiet">
                                                    Grade ${s.gradeLevel() != null ? s.gradeLevel() : "—"} · ${s.homeroomLabel()}
                                                    @if (s.pickupPersonName() != null)
                                                        · Pickup: <span data-pii-blur="true">${s.pickupPersonName()}</span>
                                                    @endif
                                                </div>
                                                <div class="trn-queue-card__chips">
                                                    @if (s.changedToday())
                                                        <span class="b3c-chip b3c-chip--warn">Changed today</span>
                                                    @endif
                                                    @if (s.handToHandRequired())
                                                        <span class="b3c-chip b3c-chip--info">Hand-to-hand ID check</span>
                                                    @endif
                                                    @if (s.hasDoNotReleaseContact())
                                                        <a class="b3c-chip b3c-chip--alert" href="/students/${s.studentId()}/guardians">Do not release contact on file · verify ID</a>
                                                    @endif
                                                    !{RidershipScanRecord carScan = latestScans != null ? latestScans.get(s.studentId()) : null;}
                                                    @if (carScan != null)
                                                        !{String carScanEv = carScan.eventType() != null ? carScan.eventType().trim().toLowerCase(Locale.ROOT) : "";
                                                          boolean carScanExited = "exit".equals(carScanEv) || "exited".equals(carScanEv) || "off".equals(carScanEv) || "dropoff".equals(carScanEv) || "alight".equals(carScanEv);
                                                          String carScanAction = carScanExited ? "Exited" : "Boarded";
                                                          String carScanBus = carScan.busNumber() != null && !carScan.busNumber().isBlank() ? "Bus #" + carScan.busNumber() : (carScan.routeCode() != null && !carScan.routeCode().isBlank() ? "Route " + carScan.routeCode() : "Bus");
                                                          String carScanTime = carScan.scannedAt() != null ? scanTimeFmt.format(carScan.scannedAt()) : null;}
                                                        <span class="b3c-chip ${carScanExited ? "b3c-chip--info" : "b3c-chip--ok"}" data-pii-blur="true">@template.layout.icon(name = "qr_code_scanner")${carScanAction} ${carScanBus}@if (carScanTime != null) · <span class="b3c-num">${carScanTime}</span>@endif</span>
                                                    @endif
                                                </div>
                                            </div>
                                        </div>
                                        <div class="trn-queue-card__actions">
                                            @if (s.isCompleted())
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Released <span class="b3c-num">${s.liveStateTimeLabel() != null ? s.liveStateTimeLabel() : ""}</span></span>
                                                <form method="post" action="/dismissal/undo" class="trn-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="schoolId" value="${board.schoolId()}">
                                                    <input type="hidden" name="studentId" value="${s.studentId()}">
                                                    <input type="hidden" name="view" value="carline">
                                                    @if (!searchQuery.isEmpty())<input type="hidden" name="q" value="${searchQuery}">@endif
                                                    @if (waitingOnly)<input type="hidden" name="waitingOnly" value="true">@endif
                                                    <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "undo")Undo</button>
                                                </form>
                                            @else
                                                <form method="post" action="/dismissal/release" class="trn-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="schoolId" value="${board.schoolId()}">
                                                    <input type="hidden" name="studentId" value="${s.studentId()}">
                                                    <input type="hidden" name="view" value="carline">
                                                    @if (!searchQuery.isEmpty())<input type="hidden" name="q" value="${searchQuery}">@endif
                                                    @if (waitingOnly)<input type="hidden" name="waitingOnly" value="true">@endif
                                                    @if (s.pickupGuardianId() != null)
                                                        <input type="hidden" name="pickupGuardianId" value="${s.pickupGuardianId()}">
                                                    @endif
                                                    @if (s.pickupPersonName() != null)
                                                        <input type="hidden" name="pickupPersonName" value="${s.pickupPersonName()}">
                                                    @endif
                                                    <button type="submit" class="app-button app-button--main trn-release-btn">Release</button>
                                                </form>
                                            @endif
                                        </div>
                                    </li>
                                @endfor
                            @endfor
                        </ul>
                    @endif
                </section>

            @elseif ("bus".equals(activeView))
                <section class="b3c-box" aria-labelledby="trn-bus-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="trn-bus-title">Bus-loading queue</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${board.busRoutes().size()}</span> PM route(s)</span>
                    </div>
                    @if (board.busRoutes().isEmpty())
                        <p class="b3c-box__empty">No active PM bus routes configured for this building.</p>
                    @else
                        <nav class="trn-subnav" aria-label="PM bus routes">
                            @for (var r : board.busRoutes())
                                !{boolean isCurrentRoute = board.activeBusQueue() != null && board.activeBusQueue().route().routeId() == r.routeId();}
                                <a class="app-button ${isCurrentRoute ? "app-button--main" : "app-button--standard"}"
                                   aria-current="${isCurrentRoute ? "page" : null}"
                                   href="/dismissal?schoolId=${board.schoolId()}&amp;view=bus&amp;routeId=${r.routeId()}">
                                    Bus ${r.busNumber() != null ? r.busNumber() : r.routeCode()}
                                    (<span class="b3c-num">${r.boardedCount()}/${r.activeRiderCount()}</span>)
                                    @if (r.allBoarded())
                                        · Done
                                    @endif
                                </a>
                            @endfor
                        </nav>

                        @if (board.activeBusQueue() != null)
                            !{var bq = board.activeBusQueue();}
                            @if (!bq.removedToday().isEmpty())
                                <details class="trn-disclosure">
                                    <summary class="app-button app-button--standard">
                                        <span class="b3c-num">${bq.removedToday().size()}</span> rider(s) not boarding today
                                    </summary>
                                    <div class="trn-disclosure__panel">
                                        <ul class="trn-flat-list">
                                            @for (var rem : bq.removedToday())
                                                <li>
                                                    <a href="/students/${rem.studentId()}/record" data-pii-blur="true"><strong>${rem.studentDisplayName()}</strong></a>
                                                    <span class="b3c-chip b3c-chip--warn">${rem.resolvedModeLabel()}</span>
                                                </li>
                                            @endfor
                                        </ul>
                                    </div>
                                </details>
                            @endif

                            @if (bq.addedViaBusPass().isEmpty() && bq.scheduledRiders().isEmpty())
                                <p class="b3c-box__empty">No active PM riders scheduled for this bus today.</p>
                            @else
                                <ul class="trn-queue-list">
                                    @for (var rider : bq.addedViaBusPass())
                                        <li class="trn-queue-card${rider.isCompleted() ? " trn-queue-card--done" : ""}">
                                            <div class="trn-queue-card__left">
                                                <div class="trn-queue-card__info">
                                                    <p class="trn-queue-card__name"><a href="/students/${rider.studentId()}/record" data-pii-blur="true">${rider.studentDisplayName()}</a></p>
                                                    <div class="b3c-quiet">
                                                        Grade ${rider.gradeLevel() != null ? rider.gradeLevel() : "—"} · ${rider.homeroomLabel()}
                                                        @if (rider.stopDescription() != null) · ${rider.stopDescription()}@endif
                                                    </div>
                                                    <div class="trn-queue-card__chips">
                                                        <span class="b3c-chip b3c-chip--info" data-pii-blur="true">Bus pass ${rider.busPassCode()}</span>
                                                        @if (rider.handToHandRequired())
                                                            <span class="b3c-chip b3c-chip--warn">Hand-to-hand</span>
                                                        @endif
                                                        @for (var f : rider.accommodationFlags())
                                                            <span class="b3c-chip">${f}</span>
                                                        @endfor
                                                        !{RidershipScanRecord bpScan = latestScans != null ? latestScans.get(rider.studentId()) : null;}
                                                        @if (bpScan != null)
                                                            !{String bpScanEv = bpScan.eventType() != null ? bpScan.eventType().trim().toLowerCase(Locale.ROOT) : "";
                                                              boolean bpScanExited = "exit".equals(bpScanEv) || "exited".equals(bpScanEv) || "off".equals(bpScanEv) || "dropoff".equals(bpScanEv) || "alight".equals(bpScanEv);
                                                              String bpScanAction = bpScanExited ? "Exited" : "Boarded";
                                                              String bpScanBus = bpScan.busNumber() != null && !bpScan.busNumber().isBlank() ? "Bus #" + bpScan.busNumber() : (bpScan.routeCode() != null && !bpScan.routeCode().isBlank() ? "Route " + bpScan.routeCode() : "Bus");
                                                              String bpScanTime = bpScan.scannedAt() != null ? scanTimeFmt.format(bpScan.scannedAt()) : null;}
                                                            <span class="b3c-chip ${bpScanExited ? "b3c-chip--info" : "b3c-chip--ok"}" data-pii-blur="true">@template.layout.icon(name = "qr_code_scanner")${bpScanAction} ${bpScanBus}@if (bpScanTime != null) · <span class="b3c-num">${bpScanTime}</span>@endif</span>
                                                        @endif
                                                    </div>
                                                </div>
                                            </div>
                                            <div class="trn-queue-card__actions">
                                                @if (rider.isCompleted())
                                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Boarded <span class="b3c-num">${rider.liveStateTimeLabel() != null ? rider.liveStateTimeLabel() : ""}</span></span>
                                                    <form method="post" action="/dismissal/undo" class="trn-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="schoolId" value="${board.schoolId()}">
                                                        <input type="hidden" name="studentId" value="${rider.studentId()}">
                                                        <input type="hidden" name="routeId" value="${bq.route().routeId()}">
                                                        <input type="hidden" name="view" value="bus">
                                                        <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "undo")Undo</button>
                                                    </form>
                                                @else
                                                    <form method="post" action="/dismissal/board" class="trn-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="schoolId" value="${board.schoolId()}">
                                                        <input type="hidden" name="studentId" value="${rider.studentId()}">
                                                        <input type="hidden" name="routeId" value="${bq.route().routeId()}">
                                                        <input type="hidden" name="view" value="bus">
                                                        <button type="submit" class="app-button app-button--main trn-release-btn">Boarded</button>
                                                    </form>
                                                @endif
                                            </div>
                                        </li>
                                    @endfor

                                    @for (var rider : bq.scheduledRiders())
                                        <li class="trn-queue-card${rider.isCompleted() ? " trn-queue-card--done" : ""}">
                                            <div class="trn-queue-card__left">
                                                <div class="trn-queue-card__info">
                                                    <p class="trn-queue-card__name"><a href="/students/${rider.studentId()}/record" data-pii-blur="true">${rider.studentDisplayName()}</a></p>
                                                    <div class="b3c-quiet">
                                                        Grade ${rider.gradeLevel() != null ? rider.gradeLevel() : "—"} · ${rider.homeroomLabel()}
                                                        @if (rider.stopDescription() != null) · ${rider.stopDescription()}@endif
                                                    </div>
                                                    <div class="trn-queue-card__chips">
                                                        @if (rider.handToHandRequired())
                                                            <span class="b3c-chip b3c-chip--warn">Hand-to-hand</span>
                                                        @endif
                                                        @for (var f : rider.accommodationFlags())
                                                            <span class="b3c-chip">${f}</span>
                                                        @endfor
                                                        !{RidershipScanRecord schedScan = latestScans != null ? latestScans.get(rider.studentId()) : null;}
                                                        @if (schedScan != null)
                                                            !{String schedScanEv = schedScan.eventType() != null ? schedScan.eventType().trim().toLowerCase(Locale.ROOT) : "";
                                                              boolean schedScanExited = "exit".equals(schedScanEv) || "exited".equals(schedScanEv) || "off".equals(schedScanEv) || "dropoff".equals(schedScanEv) || "alight".equals(schedScanEv);
                                                              String schedScanAction = schedScanExited ? "Exited" : "Boarded";
                                                              String schedScanBus = schedScan.busNumber() != null && !schedScan.busNumber().isBlank() ? "Bus #" + schedScan.busNumber() : (schedScan.routeCode() != null && !schedScan.routeCode().isBlank() ? "Route " + schedScan.routeCode() : "Bus");
                                                              String schedScanTime = schedScan.scannedAt() != null ? scanTimeFmt.format(schedScan.scannedAt()) : null;}
                                                            <span class="b3c-chip ${schedScanExited ? "b3c-chip--info" : "b3c-chip--ok"}" data-pii-blur="true">@template.layout.icon(name = "qr_code_scanner")${schedScanAction} ${schedScanBus}@if (schedScanTime != null) · <span class="b3c-num">${schedScanTime}</span>@endif</span>
                                                        @endif
                                                    </div>
                                                </div>
                                            </div>
                                            <div class="trn-queue-card__actions">
                                                @if (rider.isCompleted())
                                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Boarded <span class="b3c-num">${rider.liveStateTimeLabel() != null ? rider.liveStateTimeLabel() : ""}</span></span>
                                                    <form method="post" action="/dismissal/undo" class="trn-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="schoolId" value="${board.schoolId()}">
                                                        <input type="hidden" name="studentId" value="${rider.studentId()}">
                                                        <input type="hidden" name="routeId" value="${bq.route().routeId()}">
                                                        <input type="hidden" name="view" value="bus">
                                                        <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "undo")Undo</button>
                                                    </form>
                                                @else
                                                    <form method="post" action="/dismissal/board" class="trn-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="schoolId" value="${board.schoolId()}">
                                                        <input type="hidden" name="studentId" value="${rider.studentId()}">
                                                        <input type="hidden" name="routeId" value="${bq.route().routeId()}">
                                                        <input type="hidden" name="view" value="bus">
                                                        <button type="submit" class="app-button app-button--main trn-release-btn">Boarded</button>
                                                    </form>
                                                @endif
                                            </div>
                                        </li>
                                    @endfor
                                </ul>
                            @endif
                        @endif
                    @endif
                </section>

            @elseif ("pending".equals(activeView))
                <section class="b3c-box b3c-box--flush" aria-labelledby="trn-pending-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="trn-pending-title">Pending dismissal requests</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${board.pendingExceptions().size()}</span> awaiting review</span>
                    </div>
                    @if (board.pendingExceptions().isEmpty())
                        <p class="b3c-box__empty">No pending dismissal requests for today.</p>
                    @else
                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide trn-stack">
                                <caption class="b3c-sr-only">Pending dismissal change requests</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Submitted</th>
                                        <th scope="col">Student</th>
                                        <th scope="col">Requested mode</th>
                                        <th scope="col">Pickup or route</th>
                                        <th scope="col">Note</th>
                                        <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var ex : board.pendingExceptions())
                                        <tr>
                                            <td data-label="Submitted" class="b3c-num">${ex.submittedTimeLabel()}</td>
                                            <td data-label="Student">
                                                <a href="/students/${ex.studentId()}/record" data-pii-blur="true"><strong>${ex.studentDisplayName()}</strong></a>
                                                <span class="b3c-quiet"> · Grade ${ex.gradeLevel() != null ? ex.gradeLevel() : "—"}</span>
                                            </td>
                                            <td data-label="Requested mode">
                                                @if ("bus".equals(ex.targetMode()))
                                                    <span class="b3c-chip b3c-chip--warn">Single-day bus pass</span>
                                                @else
                                                    <span class="b3c-chip b3c-chip--info">${ex.targetModeLabel()}</span>
                                                @endif
                                            </td>
                                            <td data-label="Pickup or route">
                                                @if (ex.routeCode() != null)
                                                    ${ex.routeCode()}@if (ex.stopDescription() != null) · ${ex.stopDescription()}@endif
                                                @elseif (ex.pickupPersonName() != null)
                                                    <span data-pii-blur="true">${ex.pickupPersonName()}</span>
                                                @else
                                                    —
                                                @endif
                                            </td>
                                            <td data-label="Note">${ex.reasonNote() != null ? ex.reasonNote() : "—"}</td>
                                            <td data-label="Actions" class="b3c-table-wide__actions">
                                                <div class="trn-inline-form">
                                                    <form method="post" action="/dismissal/exceptions/${ex.id()}/approve" class="trn-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="schoolId" value="${board.schoolId()}">
                                                        <button type="submit" class="app-button app-button--text">Approve</button>
                                                    </form>
                                                    <form method="post" action="/dismissal/exceptions/${ex.id()}/deny" class="trn-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="schoolId" value="${board.schoolId()}">
                                                        <button type="submit" class="app-button app-button--text">Deny</button>
                                                    </form>
                                                </div>
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

            @elseif ("passes".equals(activeView))
                <section class="b3c-box b3c-box--flush" aria-labelledby="trn-passes-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="trn-passes-title">Single-day bus passes issued today</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${board.busPassesToday().size()}</span> pass(es)</span>
                    </div>
                    @if (board.busPassesToday().isEmpty())
                        <p class="b3c-box__empty">No single-day bus passes have been issued today.</p>
                    @else
                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide trn-stack">
                                <caption class="b3c-sr-only">Single-day bus passes issued today</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Pass code</th>
                                        <th scope="col">Student</th>
                                        <th scope="col">Approved route &amp; stop</th>
                                        <th scope="col">Approved by</th>
                                        <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var pass : board.busPassesToday())
                                        <tr>
                                            <td data-label="Pass code" class="b3c-num" data-pii-blur="true">${pass.busPassCode()}</td>
                                            <td data-label="Student"><a href="/students/${pass.studentId()}/record" data-pii-blur="true"><strong>${pass.studentDisplayName()}</strong></a></td>
                                            <td data-label="Route">
                                                ${pass.routeCode() != null ? pass.routeCode() : "Bus"}
                                                @if (pass.stopDescription() != null) · ${pass.stopDescription()}@endif
                                            </td>
                                            <td data-label="Approved by">${pass.reviewedByName() != null ? pass.reviewedByName() : "Front Desk"}</td>
                                            <td data-label="Actions" class="b3c-table-wide__actions">
                                                <a class="app-button app-button--text" href="/dismissal/passes/${pass.id()}/pdf" target="_blank">@template.layout.icon(name = "download")Print pass (PDF)</a>
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

            @elseif ("settings".equals(activeView) && board.canManageSettings())
                !{var stg = board.settings();}
                <section class="b3c-box" aria-labelledby="trn-settings-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="trn-settings-title">School dismissal settings</h2>
                        <span class="b3c-box__meta">${stg.schoolName()}</span>
                    </div>
                    <form method="post" action="/dismissal/settings" class="trn-form-grid">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${board.schoolId()}">
                        <div class="app-field">
                            <label class="app-field__label" for="stg-cutoff">Daily dismissal cutoff time</label>
                            <input class="app-field__input b3c-num" id="stg-cutoff" type="time" name="cutoffTime"
                                   value="${stg.cutoffTime() != null ? stg.cutoffTime().toString() : "13:30"}" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stg-bell">Release bell time</label>
                            <input class="app-field__input b3c-num" id="stg-bell" type="time" name="releaseBellTime"
                                   value="${stg.releaseBellTime() != null ? stg.releaseBellTime().toString() : "15:15"}">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stg-aftercare">Aftercare label</label>
                            <input class="app-field__input" id="stg-aftercare" type="text" name="aftercareLabel"
                                   value="${stg.aftercareLabel()}" maxlength="80">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stg-phone">Front Desk phone (shown after cutoff)</label>
                            <input class="app-field__input" id="stg-phone" type="text" name="deskPhone"
                                   value="${stg.deskPhone() != null ? stg.deskPhone() : ""}" maxlength="30">
                        </div>
                        <div class="trn-form-grid__full trn-check-group">
                            <label class="app-check" for="stg-allow-portal">
                                <input class="app-check__input" id="stg-allow-portal" type="checkbox" name="allowPortalChanges" value="true" checked="${stg.allowPortalChanges()}">
                                <span>Allow parent portal dismissal changes before cutoff</span>
                            </label>
                            <label class="app-check" for="stg-auto-approve">
                                <input class="app-check__input" id="stg-auto-approve" type="checkbox" name="autoApproveNonBusPortalChanges" value="true" checked="${stg.autoApproveNonBusPortalChanges()}">
                                <span>Auto-approve non-bus portal changes (bus passes always require Front Desk review)</span>
                            </label>
                            <label class="app-check" for="stg-carline">
                                <input class="app-check__input" id="stg-carline" type="checkbox" name="carlineTagsEnabled" value="true" checked="${stg.carlineTagsEnabled()}">
                                <span>Enable car-rider hangtag grouping</span>
                            </label>
                        </div>
                        <div class="trn-form-actions">
                            <button type="submit" class="app-button app-button--main">Save school settings</button>
                        </div>
                    </form>
                </section>

            @else
                <form class="b3c-filter" method="get" action="/dismissal">
                    <input type="hidden" name="schoolId" value="${board.schoolId()}">
                    <input type="hidden" name="view" value="board">
                    <div class="app-field trn-filter-field">
                        <label class="app-field__label" for="brd-mode">Dismissal mode</label>
                        <select class="app-field__select" id="brd-mode" name="mode">
                            <option value="" selected="${modeFilter.isEmpty()}">All modes</option>
                            <option value="bus" selected="${"bus".equals(modeFilter)}">Bus</option>
                            <option value="carline" selected="${"carline".equals(modeFilter)}">Car-rider line</option>
                            <option value="walker" selected="${"walker".equals(modeFilter)}">Walker</option>
                            <option value="aftercare" selected="${"aftercare".equals(modeFilter)}">Aftercare</option>
                            <option value="parent_pickup" selected="${"parent_pickup".equals(modeFilter)}">Parent pickup</option>
                            <option value="left_early_front_desk" selected="${"left_early_front_desk".equals(modeFilter)}">Left early · Front Desk</option>
                            <option value="sent_home_health" selected="${"sent_home_health".equals(modeFilter)}">Sent home · Health</option>
                            <option value="absent_today" selected="${"absent_today".equals(modeFilter)}">Absent today</option>
                        </select>
                    </div>
                    <div class="app-field trn-filter-field">
                        <label class="app-field__label" for="brd-hr">Homeroom</label>
                        <select class="app-field__select" id="brd-hr" name="homeroomId">
                            <option value="">All homerooms</option>
                            @for (var hr : board.homerooms())
                                <option value="${hr.sectionId()}" selected="${homeroomId != null && homeroomId == hr.sectionId()}">${hr.teacherName()} · ${hr.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <label class="app-check" for="brd-changed">
                        <input class="app-check__input" id="brd-changed" type="checkbox" name="changedOnly" value="true" checked="${changedOnly}">
                        <span>Changed today only</span>
                    </label>
                    <button type="submit" class="app-button app-button--standard">Apply</button>
                </form>

                <section class="b3c-box b3c-box--flush" aria-labelledby="trn-live-board-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="trn-live-board-title">Today's resolved PM dismissal plan</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${board.allPlans().size()}</span> student(s)</span>
                    </div>
                    @if (board.allPlans().isEmpty())
                        <p class="b3c-box__empty">No students match this filter.</p>
                    @else
                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide trn-stack">
                                <caption class="b3c-sr-only">Today's dismissal plans</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Student</th>
                                        <th scope="col">Homeroom</th>
                                        <th scope="col">Today's resolved plan</th>
                                        <th scope="col">Status and source</th>
                                        <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var p : board.allPlans())
                                        <tr>
                                            <td data-label="Student">
                                                <a href="/students/${p.studentId()}/record" data-pii-blur="true"><strong>${p.studentDisplayName()}</strong></a>
                                                <span class="b3c-quiet"> · Grade ${p.gradeLevel() != null ? p.gradeLevel() : "—"}</span>
                                                @if (p.changedToday() || p.departedEarlyOrAbsent())
                                                    <div class="b3c-quiet">Was: ${p.baselinePlanLabel()}</div>
                                                @endif
                                            </td>
                                            <td data-label="Homeroom">${p.homeroomLabel()}</td>
                                            <td data-label="Resolved plan">
                                                <strong>${p.resolvedModeLabel()}</strong>
                                                @if (p.isBusRider() && p.routeCode() != null)
                                                    · Bus ${p.busNumber() != null ? p.busNumber() : p.routeCode()}
                                                    @if (p.stopDescription() != null) · ${p.stopDescription()}@endif
                                                @elseif (p.carlineTagCode() != null && !p.carlineTagCode().isBlank() && p.isCarRider())
                                                    · Tag <span class="b3c-num" data-pii-blur="true">#${p.carlineTagCode()}</span>
                                                @endif
                                                @if (p.pickupPersonName() != null && p.isCarRider())
                                                    <div class="b3c-quiet">Pickup: <span data-pii-blur="true">${p.pickupPersonName()}</span></div>
                                                @endif
                                            </td>
                                            <td data-label="Status">
                                                @if (p.departedEarlyOrAbsent())
                                                    <span class="b3c-chip b3c-chip--alert">${p.departureBadge()}</span>
                                                @elseif (p.busPassCode() != null)
                                                    <span class="b3c-chip b3c-chip--info" data-pii-blur="true">Bus pass ${p.busPassCode()}</span>
                                                @elseif (p.afterCutoffOverride())
                                                    <span class="b3c-chip b3c-chip--warn">Front Desk override</span>
                                                @elseif (p.changedToday())
                                                    <span class="b3c-chip b3c-chip--warn">Changed today</span>
                                                @else
                                                    <span class="b3c-chip">${p.resolutionTierLabel()}</span>
                                                @endif
                                                @if (p.isCompleted())
                                                    <span class="b3c-chip b3c-chip--ok">${"boarded".equals(p.liveState()) ? "Boarded" : "Released"} <span class="b3c-num">${p.liveStateTimeLabel() != null ? p.liveStateTimeLabel() : ""}</span></span>
                                                @endif
                                                !{RidershipScanRecord boardScan = latestScans != null ? latestScans.get(p.studentId()) : null;}
                                                @if (boardScan != null)
                                                    !{String boardScanEv = boardScan.eventType() != null ? boardScan.eventType().trim().toLowerCase(Locale.ROOT) : "";
                                                      boolean boardScanExited = "exit".equals(boardScanEv) || "exited".equals(boardScanEv) || "off".equals(boardScanEv) || "dropoff".equals(boardScanEv) || "alight".equals(boardScanEv);
                                                      String boardScanAction = boardScanExited ? "Exited" : "Boarded";
                                                      String boardScanBus = boardScan.busNumber() != null && !boardScan.busNumber().isBlank() ? "Bus #" + boardScan.busNumber() : (boardScan.routeCode() != null && !boardScan.routeCode().isBlank() ? "Route " + boardScan.routeCode() : "Bus");
                                                      String boardScanTime = boardScan.scannedAt() != null ? scanTimeFmt.format(boardScan.scannedAt()) : null;}
                                                    <span class="b3c-chip ${boardScanExited ? "b3c-chip--info" : "b3c-chip--ok"}" data-pii-blur="true">@template.layout.icon(name = "qr_code_scanner")${boardScanAction} ${boardScanBus}@if (boardScanTime != null) · <span class="b3c-num">${boardScanTime}</span>@endif</span>
                                                @endif
                                            </td>
                                            <td data-label="Actions" class="b3c-table-wide__actions">
                                                <div class="trn-inline-form">
                                                    @if (p.busPassCode() != null && p.exceptionId() != null)
                                                        <a class="app-button app-button--text" href="/dismissal/passes/${p.exceptionId()}/pdf" target="_blank">Print pass</a>
                                                    @endif
                                                    @if (p.exceptionId() != null && !p.departedEarlyOrAbsent())
                                                        <form method="post" action="/dismissal/exceptions/${p.exceptionId()}/cancel" class="trn-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="schoolId" value="${board.schoolId()}">
                                                            <input type="hidden" name="view" value="board">
                                                            @if (!modeFilter.isEmpty())<input type="hidden" name="mode" value="${modeFilter}">@endif
                                                            @if (homeroomId != null)<input type="hidden" name="homeroomId" value="${homeroomId}">@endif
                                                            @if (changedOnly)<input type="hidden" name="changedOnly" value="true">@endif
                                                            <button type="submit" class="app-button app-button--text">Revert</button>
                                                        </form>
                                                    @endif
                                                </div>
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            @endif
        </div>
        <script src="/js/dismissal_board.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `
)
