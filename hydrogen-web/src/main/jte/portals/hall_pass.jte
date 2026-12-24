@import java.time.ZoneId
@import java.time.format.DateTimeFormatter
@import java.util.List
@import org.hydrogen.domain.hallpass.HallPassModels.ActivePassView
@import org.hydrogen.domain.hallpass.HallPassModels.CampusFreezeState
@import org.hydrogen.domain.hallpass.HallPassModels.DestinationOccupancyRow
@import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView
@import org.hydrogen.web.portals.PortalChromeModel
@import org.hydrogen.web.portals.StudentPortalHallPassController
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param StudentPortalView view
@param PortalChromeModel portalChrome = null
@param boolean moduleEnabled = true
@param ActivePassView activePass = null
@param CampusFreezeState freezeState = null
@param List<DestinationOccupancyRow> selfDestinations = List.of()
@param String notice = null
@param String error = null
!{DateTimeFormatter timeFmt = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.of("America/Detroit"));
  boolean isFrozen = freezeState != null && freezeState.active();
  List<DestinationOccupancyRow> destinations = selfDestinations != null ? selfDestinations : List.of();}
@template.layout.portal_shell(
    pageTitle = "Student Portal · Hall Pass",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = "Student Portal",
    studentViewer = true,
    extraCss = "/css/hallpass.css",
    main = @`
        @template.portals.nav(
            studentId = view.studentId(),
            studentDisplayName = view.studentDisplayName(),
            gradeLevel = view.gradeLevel(),
            schoolName = view.schoolName(),
            sisId = view.sisId(),
            activeTab = "hall_pass",
            portalChrome = portalChrome,
            showHallPass = true
        )

        <div class="hp-page">
            @if (notice != null && !notice.isBlank())
                <div class="hp-banner hp-banner--ok" role="status">
                    <div class="hp-banner__body">
                        <p class="hp-banner__title">${notice}</p>
                    </div>
                </div>
            @endif

            @if (error != null && !error.isBlank())
                <div class="hp-banner hp-banner--danger" role="alert">
                    <div class="hp-banner__body">
                        <p class="hp-banner__title">${error}</p>
                    </div>
                </div>
            @endif

            @if (isFrozen)
                <section class="hp-freeze-banner" role="alert" aria-labelledby="pt-hp-freeze-title">
                    <div class="hp-freeze-banner__body">
                        <p class="hp-freeze-banner__eyebrow">Campus Pass Freeze</p>
                        <h2 class="hp-freeze-banner__title" id="pt-hp-freeze-title">Hall passes are currently paused for your building</h2>
                        <p class="hp-freeze-banner__meta">
                            We can't issue new hall passes right now. Please stay in class until passes resume.
                            @if (freezeState.reason() != null && !freezeState.reason().isBlank())
                                ${freezeState.reason()}
                            @endif
                        </p>
                    </div>
                </section>
            @endif

            @if (!moduleEnabled)
                <section class="b3c-box" aria-labelledby="pt-hp-disabled-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="pt-hp-disabled-title">Digital Hall Pass</h2>
                    </div>
                    <p class="b3c-note">Digital Hall Pass isn't turned on for your school yet.</p>
                </section>
            @elseif (activePass != null)
                !{String clinicLabel = activePass.neutralClinicStatusLabel();
                  boolean overdue = activePass.isOverdue();
                  String timerClass = overdue ? "hp-timer--overdue" : (activePass.remainingSeconds() <= 120 ? "hp-timer--warn" : "hp-timer--ok");
                  long expectedEpoch = activePass.expectedReturnAt() != null ? activePass.expectedReturnAt().getEpochSecond() : 0L;
                  long issuedEpoch = activePass.issuedAt() != null ? activePass.issuedAt().getEpochSecond() : 0L;}
                <section class="b3c-box${overdue ? " hp-row--overdue" : ""}" aria-labelledby="pt-hp-active-title" data-hp-pass-row="true">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="pt-hp-active-title">Active hall pass</h2>
                        <span class="b3c-chip ${overdue ? "b3c-chip--alert" : "b3c-chip--ok"}" data-hp-status-chip="true" data-hp-status="${activePass.status()}">
                            ${overdue ? "Overdue" : "Active"}
                        </span>
                    </div>

                    <dl class="pt-dl">
                        <div>
                            <dt>Destination</dt>
                            <dd>${activePass.destinationName()}</dd>
                        </div>
                        @if (activePass.originRoom() != null && !activePass.originRoom().isBlank())
                            <div>
                                <dt>Origin room</dt>
                                <dd>${activePass.originRoom()}</dd>
                            </div>
                        @endif
                        <div>
                            <dt>Issued at</dt>
                            <dd class="b3c-num">${activePass.issuedAt() != null ? timeFmt.format(activePass.issuedAt()) : "—"}</dd>
                        </div>
                        <div>
                            <dt>Expected return</dt>
                            <dd class="b3c-num">${activePass.expectedReturnAt() != null ? timeFmt.format(activePass.expectedReturnAt()) : "—"}</dd>
                        </div>
                        <div>
                            <dt>Return timer</dt>
                            <dd>
                                <span class="hp-timer ${timerClass}" data-expected-return-epoch="${expectedEpoch}">
                                    ${StudentPortalHallPassController.formatTimerBadge(activePass.remainingSeconds())}
                                </span>
                            </dd>
                        </div>
                        <div>
                            <dt>Elapsed</dt>
                            <dd class="b3c-num"><span data-issued-at-epoch="${issuedEpoch}">In hall</span></dd>
                        </div>
                        @if (clinicLabel != null && !clinicLabel.isBlank())
                            <div>
                                <dt>Health Room status</dt>
                                <dd>
                                    <span class="hp-clinic-tag${"arrived_clinic".equals(activePass.clinicArrivalStatus()) ? " hp-clinic-tag--arrived" : ""}">
                                        ${clinicLabel}
                                    </span>
                                </dd>
                            </div>
                        @endif
                    </dl>

                    <p class="b3c-note">Return to your classroom when finished so staff can close your pass.</p>
                </section>
                <script src="/js/hallpass-timer.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
            @else
                <section class="b3c-box" aria-labelledby="pt-hp-request-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="pt-hp-request-title">Request a hall pass</h2>
                        <span class="b3c-box__meta">Self-service passes</span>
                    </div>

                    @if (isFrozen)
                        <p class="b3c-note">Self-service pass requests are unavailable while a campus freeze is active.</p>
                    @elseif (destinations.isEmpty())
                        <p class="b3c-box__empty">No self-service hall pass destinations are currently open. Ask your teacher to issue a pass.</p>
                    @else
                        <form method="post" action="/portal/students/${view.studentId()}/hall-pass/request" class="hp-page">
                            @template.layout.csrf()
                            <div class="app-field">
                                <label class="app-field__label" for="pt-hp-origin-room">Current room (optional)</label>
                                <input class="app-field__input" id="pt-hp-origin-room" type="text" name="originRoom" maxlength="40" autocomplete="off" placeholder="e.g. Room 204">
                            </div>

                            <div class="hp-dest-grid" role="group" aria-label="Available destinations">
                                @for (var dest : destinations)
                                    !{int bucket = StudentPortalHallPassController.occupancyBucket(dest.activeCount(), dest.maxConcurrentOccupancy());
                                      boolean atCap = dest.atCapacity();
                                      String cardClass = atCap ? " hp-dest-card--full" : (bucket >= 75 ? " hp-dest-card--warn" : "");
                                      String meterClass = atCap ? " hp-meter--full" : (bucket >= 75 ? " hp-meter--warn" : "");}
                                    <article class="hp-dest-card${cardClass}">
                                        <div class="hp-dest-card__head">
                                            <h3 class="hp-dest-card__name">${dest.name()}</h3>
                                            <span class="hp-dest-card__count b3c-num">${dest.activeCount()} / ${dest.maxConcurrentOccupancy()}</span>
                                        </div>
                                        <div class="hp-meter${meterClass}" aria-hidden="true">
                                            <div class="hp-meter__fill hp-pct--${bucket}"></div>
                                        </div>
                                        <div class="hp-dest-card__meta">
                                            <span class="b3c-num">${dest.maxDurationMinutes()} min max</span>
                                            @if (dest.isClinicHandoff())
                                                <span>· Health Room</span>
                                            @endif
                                        </div>
                                        <button type="submit"
                                                name="destinationId"
                                                value="${dest.id()}"
                                                class="app-button ${atCap ? "app-button--standard" : "app-button--main"}"
                                                disabled="${atCap}">
                                            ${atCap ? "At capacity" : "Request pass"}
                                        </button>
                                    </article>
                                @endfor
                            </div>
                        </form>
                    @endif
                </section>
            @endif
        </div>
    `
)
