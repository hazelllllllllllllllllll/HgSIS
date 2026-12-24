@import java.util.List
@import org.hydrogen.domain.hallpass.HallPassModels.ActivePassView
@import org.hydrogen.domain.hallpass.HallPassModels.CampusFreezeState
@import org.hydrogen.domain.hallpass.HallPassModels.DestinationOccupancyRow
@import org.hydrogen.domain.kiosk.KioskStationModels.ResolvedStation
@import org.hydrogen.web.hallpass.HallPassController.StudentChoice
@param ResolvedStation station
@param List<ActivePassView> activePasses = List.of()
@param List<DestinationOccupancyRow> destinations = List.of()
@param List<StudentChoice> students = List.of()
@param CampusFreezeState freezeState = null
@param String notice = null
@param String error = null
!{boolean frozen = freezeState != null && freezeState.active();}
@template.layout.kiosk_shell(
    pageTitle = "Hall Pass Kiosk",
    districtName = station.districtName(),
    station = station,
    main = @`
        <div class="ksk-stack">
            @if (frozen)
                <div class="ksk-banner ksk-banner--warn" role="alert">
                    @template.layout.icon(name = "warning")
                    <span>Hall passes are paused right now. Please remain in class. Returning students can still tap Sign back in below.</span>
                </div>
            @endif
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

            <div class="ksk-grid-2">
                <section class="ksk-card" aria-labelledby="ksk-hp-out">
                    <div class="ksk-card__head">
                        <h1 class="ksk-card__title" id="ksk-hp-out">Start a hall pass</h1>
                    </div>
                    <div class="ksk-card__body">
                        @if (frozen)
                            <p class="ksk-hint">New hall passes will resume once the hallway hold is lifted.</p>
                        @elseif (students.isEmpty() || destinations.isEmpty())
                            <p class="ksk-hint">We couldn't find active students or destinations for this building yet.</p>
                        @else
                            <form method="post" action="/kiosk/hall-pass/issue" class="ksk-stack">
                                @template.layout.csrf()
                                <label class="ksk-field">
                                    <span class="ksk-field__label">1. Select your name</span>
                                    <select class="ksk-select" name="studentId" required>
                                        <option value="">Choose student…</option>
                                        @for (var st : students)
                                            <option value="${st.id()}">${st.displayName()} (${st.sisId()})</option>
                                        @endfor
                                    </select>
                                </label>
                                <div class="ksk-field">
                                    <span class="ksk-field__label">2. Tap your destination</span>
                                    <div class="ksk-dest-grid">
                                        @for (var dest : destinations)
                                            <button type="submit"
                                                    name="destinationId"
                                                    value="${dest.id()}"
                                                    class="ksk-dest-btn"
                                                    disabled="${dest.atCapacity()}">
                                                <span class="ksk-dest-btn__name">${dest.name()}</span>
                                                <span class="ksk-dest-btn__meta">
                                                    @if (dest.atCapacity())
                                                        Full (${dest.activeCount()}/${dest.maxConcurrentOccupancy()})
                                                    @else
                                                        ${dest.activeCount()}/${dest.maxConcurrentOccupancy()} out · ${dest.maxDurationMinutes()} min
                                                    @endif
                                                </span>
                                            </button>
                                        @endfor
                                    </div>
                                </div>
                            </form>
                        @endif
                    </div>
                </section>

                <section class="ksk-card" aria-labelledby="ksk-hp-in">
                    <div class="ksk-card__head ksk-card__head--green">
                        <h2 class="ksk-card__title" id="ksk-hp-in">Currently out (${activePasses.size()})</h2>
                    </div>
                    <div class="ksk-card__body">
                        @if (activePasses.isEmpty())
                            <p class="ksk-hint">Everyone is in class — no active hall passes.</p>
                        @else
                            <div class="b3c-box__scroll">
                                <table class="b3c-table-wide">
                                    <caption class="b3c-sr-only">Active student hall passes</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Student</th>
                                            <th scope="col">Destination</th>
                                            <th scope="col">Return</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var p : activePasses)
                                            <tr>
                                                <td><strong>${p.studentName()}</strong></td>
                                                <td>${p.destinationName()}</td>
                                                <td>
                                                    <form method="post" action="/kiosk/hall-pass/${p.id()}/return">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--main">Sign back in</button>
                                                    </form>
                                                </td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </div>
                </section>
            </div>
        </div>
    `
)
