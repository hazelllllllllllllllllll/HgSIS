@import java.time.ZoneId
@import java.time.format.DateTimeFormatter
@import java.util.Locale
@import java.util.Map
@import org.hydrogen.domain.transportation.DailyDismissalModels.PortalDismissalView
@import org.hydrogen.domain.transportation.TransportationModels.RidershipScanRecord
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalDismissalView view
@param String notice = null
@param String error = null
@param PortalChromeModel portalChrome = null
@param Map<Long, RidershipScanRecord> latestScans = Map.of()
!{DateTimeFormatter scanTimeFmt = DateTimeFormatter.ofPattern("h:mm a", Locale.US).withZone(ZoneId.of("America/Detroit"));
  RidershipScanRecord latestScan = latestScans != null ? latestScans.get(view.studentId()) : null;}
@template.layout.portal_shell(
    pageTitle = "Family Portal · Daily dismissal",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = "Family Portal",
    extraCss = "/css/transportation.css",
    main = @`
        @template.portals.nav(
            studentId = view.studentId(),
            studentDisplayName = view.studentDisplayName(),
            gradeLevel = view.gradeLevel(),
            schoolName = view.schoolName(),
            sisId = view.sisId(),
            activeTab = "attendance",
            portalChrome = portalChrome
        )

        <nav class="pt-subtabs" aria-label="Attendance and dismissal sections">
            <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}/attendance">
                @template.layout.icon(name = "event_available")Attendance
            </a>
            <a class="app-button app-button--main" href="/portal/students/${view.studentId()}/dismissal" aria-current="page">
                @template.layout.icon(name = "route")Daily Dismissal
            </a>
        </nav>

        <div class="trn-page trn-touch">
            @if (notice != null && !notice.isBlank())
                <div class="trn-banner trn-banner--ok" role="status">
                    <div><p class="trn-banner__title">${notice}</p></div>
                </div>
            @elseif (error != null && !error.isBlank())
                <div class="trn-banner trn-banner--danger" role="alert">
                    <div><p class="trn-banner__title">${error}</p></div>
                </div>
            @elseif (view.cutoff().pastCutoff())
                <div class="trn-banner trn-banner--danger" role="status">
                    <div>
                        <p class="trn-banner__title">Dismissal changes are closed for today after <span class="b3c-num">${view.cutoff().cutoffTimeLabel()}</span></p>
                        <p class="trn-banner__text">
                            @if (view.cutoff().deskPhone() != null && !view.cutoff().deskPhone().isBlank())
                                Call ${view.schoolName()} Front Desk at <span class="b3c-num">${view.cutoff().deskPhone()}</span> for urgent changes.
                            @else
                                Contact ${view.schoolName()} Front Desk directly for urgent changes.
                            @endif
                        </p>
                    </div>
                </div>
            @elseif (view.cutoff().approachingCutoff())
                <div class="trn-banner trn-banner--warn" role="status">
                    <div>
                        <p class="trn-banner__title">Cutoff in <span class="b3c-num">${view.cutoff().minutesRemaining()}</span> minutes · submit now or call the Front Desk</p>
                        <p class="trn-banner__text">Today's dismissal cutoff is <span class="b3c-num">${view.cutoff().cutoffTimeLabel()}</span></p>
                    </div>
                </div>
            @else
                <div class="trn-banner" role="status">
                    <div>
                        <p class="trn-banner__title">Today's dismissal cutoff is <span class="b3c-num">${view.cutoff().cutoffTimeLabel()}</span></p>
                        <p class="trn-banner__text"><span class="b3c-num">${view.cutoff().minutesRemaining()}</span> minutes remaining to submit a change</p>
                    </div>
                </div>
            @endif

            <section class="b3c-box" aria-labelledby="pt-plan-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pt-plan-title">Today's dismissal plan</h2>
                    <span class="b3c-box__meta b3c-num">${view.todayLabel()}</span>
                </div>
                <p>
                    <strong>${view.todayPlan().resolvedModeLabel()}</strong>
                    @if (view.todayPlan().isBusRider() && view.todayPlan().routeCode() != null)
                        · Bus ${view.todayPlan().busNumber() != null ? view.todayPlan().busNumber() : view.todayPlan().routeCode()}
                        @if (view.todayPlan().stopDescription() != null) · ${view.todayPlan().stopDescription()}@endif
                    @endif
                    @if (view.todayPlan().busPassCode() != null)
                        <span class="b3c-chip b3c-chip--ok" data-pii-blur>Approved · Bus pass ${view.todayPlan().busPassCode()}</span>
                    @elseif (view.todayPlan().changedToday())
                        <span class="b3c-chip b3c-chip--ok">Approved change active</span>
                    @endif
                    @if (latestScan != null)
                        !{String ptScanEv = latestScan.eventType() != null ? latestScan.eventType().trim().toLowerCase(Locale.ROOT) : "";
                          boolean ptScanExited = "exit".equals(ptScanEv) || "exited".equals(ptScanEv) || "off".equals(ptScanEv) || "dropoff".equals(ptScanEv) || "alight".equals(ptScanEv);
                          String ptScanAction = ptScanExited ? "Exited" : "Boarded";
                          String ptScanBus = latestScan.busNumber() != null && !latestScan.busNumber().isBlank() ? "Bus #" + latestScan.busNumber() : (latestScan.routeCode() != null && !latestScan.routeCode().isBlank() ? "Route " + latestScan.routeCode() : "Bus");
                          String ptScanTime = latestScan.scannedAt() != null ? scanTimeFmt.format(latestScan.scannedAt()) : null;}
                        <span class="b3c-chip ${ptScanExited ? "b3c-chip--info" : "b3c-chip--ok"}" data-pii-blur="true">@template.layout.icon(name = "qr_code_scanner")${ptScanAction} ${ptScanBus}@if (ptScanTime != null) · <span class="b3c-num">${ptScanTime}</span>@endif</span>
                    @endif
                </p>

                @if (!view.todayRequests().isEmpty())
                    <h3 class="trn-subhead">Today's submitted requests</h3>
                    <ul class="trn-flat-list">
                        @for (var req : view.todayRequests())
                            <li>
                                <div>
                                    <strong>${req.targetModeLabel()}</strong>
                                    <span class="b3c-quiet"> · Submitted <span class="b3c-num">${req.submittedTimeLabel()}</span></span>
                                </div>
                                <div>
                                    @if ("approved".equals(req.status()))
                                        <span class="b3c-chip b3c-chip--ok">Approved</span>
                                    @elseif ("pending".equals(req.status()))
                                        <span class="b3c-chip b3c-chip--info">Pending Front Desk review</span>
                                    @elseif ("denied".equals(req.status()))
                                        <span class="b3c-chip b3c-chip--alert">Not approved</span>
                                    @else
                                        <span class="b3c-chip">${req.status()}</span>
                                    @endif
                                </div>
                            </li>
                        @endfor
                    </ul>
                @endif
            </section>

            <section class="b3c-box" aria-labelledby="pt-change-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pt-change-title">Request today's dismissal change</h2>
                    <span class="b3c-box__meta">${view.canSubmitChange() ? "Open until " : "Closed"}@if (view.canSubmitChange())<span class="b3c-num">${view.cutoff().cutoffTimeLabel()}</span>@endif</span>
                </div>

                <form method="post" action="/portal/students/${view.studentId()}/dismissal" class="trn-form-grid" data-trn-override-form>
                    @template.layout.csrf()
                    <fieldset class="trn-form-grid__full trn-mode-fieldset">
                        <legend>How is your child going home today?</legend>
                        <div class="app-field">
                            <label class="app-field__label" for="pt-mode">Dismissal mode</label>
                            <select class="app-field__select" id="pt-mode" name="targetMode"
                                    disabled="${!view.canSubmitChange()}" required data-trn-mode-select>
                                <option value="carline">Car-rider line</option>
                                <option value="parent_pickup">Parent pickup</option>
                                <option value="walker">Walker</option>
                                <option value="aftercare">Aftercare</option>
                                <option value="bus">Single-day bus pass (school approval needed)</option>
                            </select>
                        </div>
                    </fieldset>

                    <div class="app-field trn-form-grid__full" data-trn-bus-fields hidden>
                        <label class="app-field__label" for="pt-route">Requested PM bus route</label>
                        <select class="app-field__select" id="pt-route" name="routeId" disabled="${!view.canSubmitChange()}">
                            <option value="">Select PM bus route</option>
                            @for (var r : view.schoolPmRoutes())
                                <option value="${r.id()}">${r.routeCode()} · Bus ${r.busNumber() != null ? r.busNumber() : "—"} — ${r.routeName()}</option>
                            @endfor
                        </select>
                        <p class="b3c-quiet">Bus passes always require Front Desk approval to verify seat capacity and stop safety.</p>
                    </div>

                    <div class="app-field trn-form-grid__full" data-trn-pickup-fields>
                        <label class="app-field__label" for="pt-pickup-name">Pickup adult name (photo ID required at Front Desk)</label>
                        <input class="app-field__input" id="pt-pickup-name" type="text" name="pickupPersonName"
                               maxlength="200" disabled="${!view.canSubmitChange()}" data-pii-blur>
                    </div>

                    <div class="app-field trn-form-grid__full">
                        <label class="app-field__label" for="pt-note">Note for school (optional)</label>
                        <textarea class="app-field__input app-field__input--multiline" id="pt-note"
                                  name="reasonNote" rows="3" maxlength="500"
                                  disabled="${!view.canSubmitChange()}"></textarea>
                    </div>

                    <div class="trn-form-actions">
                        <button type="submit" class="app-button app-button--main" disabled="${!view.canSubmitChange()}">Submit dismissal change</button>
                    </div>
                </form>
            </section>
        </div>
        <script src="/js/dismissal_board.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `
)
