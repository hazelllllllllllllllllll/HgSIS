@import org.hydrogen.domain.kiosk.KioskStationModels.ResolvedStation
@import org.hydrogen.domain.transportation.DailyDismissalModels.LiveDismissalBoardView
@param ResolvedStation station
@param LiveDismissalBoardView board = null
@param String notice = null
@param String error = null
@template.layout.kiosk_shell(
    pageTitle = "Daily Dismissal Board",
    districtName = station.districtName(),
    station = station,
    autoRefresh = true,
    main = @`
        <div class="ksk-stack">
            @if (notice != null && !notice.isBlank())
                <div class="ksk-banner ksk-banner--ok" role="status">
                    @template.layout.icon(name = "check")
                    <span>${notice}</span>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="ksk-banner ksk-banner--error" role="alert">
                    @template.layout.icon(name = "warning")
                    <span>${error}</span>
                </div>
            @endif

            @if (board == null)
                <section class="ksk-card">
                    <div class="ksk-card__head">
                        <h1 class="ksk-card__title">Daily dismissal board</h1>
                    </div>
                    <div class="ksk-card__body">
                        <p class="ksk-hint">No dismissal schedule is active for this building today. This screen refreshes every 20 seconds.</p>
                    </div>
                </section>
            @else
                <dl class="b3c-figures" aria-label="Dismissal summary">
                    <div>
                        <dt>Car riders remaining</dt>
                        <dd class="b3c-num">${board.carRiderRemainingCount()} / ${board.carRiderTotalCount()}</dd>
                    </div>
                    <div>
                        <dt>Bus riders boarded</dt>
                        <dd class="b3c-num">${board.busBoardedCount()} / ${board.busTotalCount()}</dd>
                    </div>
                    <div>
                        <dt>Changed today</dt>
                        <dd class="b3c-num">${board.changedTodayCount()}</dd>
                    </div>
                    <div>
                        <dt>Bus passes</dt>
                        <dd class="b3c-num">${board.busPassCount()}</dd>
                    </div>
                </dl>

                <div class="ksk-grid-2">
                    <section class="ksk-card" aria-labelledby="ksk-dis-car">
                        <div class="ksk-card__head">
                            <h1 class="ksk-card__title" id="ksk-dis-car">Car rider pickup line</h1>
                        </div>
                        <div class="ksk-card__body">
                            @if (board.carRiderGroups().isEmpty())
                                <p class="ksk-hint">No car riders queued right now.</p>
                            @else
                                <div class="b3c-box__scroll">
                                    <table class="b3c-table-wide">
                                        <caption class="b3c-sr-only">Car rider pickup queue</caption>
                                        <thead>
                                            <tr>
                                                <th scope="col">Tag</th>
                                                <th scope="col">Student</th>
                                                <th scope="col">Action</th>
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for (var grp : board.carRiderGroups())
                                                @for (var st : grp.students())
                                                    <tr>
                                                        <td class="b3c-num"><strong>${grp.hangtagCode()}</strong></td>
                                                        <td>${st.studentDisplayName()}</td>
                                                        <td>
                                                            <form method="post" action="/kiosk/dismissal/release">
                                                                @template.layout.csrf()
                                                                <input type="hidden" name="studentId" value="${st.studentId()}">
                                                                <button type="submit" class="app-button app-button--standard">Release</button>
                                                            </form>
                                                        </td>
                                                    </tr>
                                                @endfor
                                            @endfor
                                        </tbody>
                                    </table>
                                </div>
                            @endif
                        </div>
                    </section>

                    <section class="ksk-card" aria-labelledby="ksk-dis-bus">
                        <div class="ksk-card__head ksk-card__head--slate">
                            <h2 class="ksk-card__title" id="ksk-dis-bus">Bus loading status</h2>
                        </div>
                        <div class="ksk-card__body">
                            @if (board.busRoutes().isEmpty())
                                <p class="ksk-hint">No bus routes scheduled for this building today.</p>
                            @else
                                <div class="b3c-box__scroll">
                                    <table class="b3c-table-wide">
                                        <caption class="b3c-sr-only">Bus route boarding counts</caption>
                                        <thead>
                                            <tr>
                                                <th scope="col">Bus / Route</th>
                                                <th scope="col">Boarded</th>
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for (var bus : board.busRoutes())
                                                <tr>
                                                    <td><strong>${bus.routeCode()}</strong> · ${bus.routeName()}</td>
                                                    <td class="b3c-num">${bus.boardedCount()} / ${bus.activeRiderCount()}</td>
                                                </tr>
                                            @endfor
                                        </tbody>
                                    </table>
                                </div>
                            @endif
                        </div>
                    </section>
                </div>
            @endif
        </div>
    `
)
