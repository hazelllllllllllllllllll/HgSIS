@import java.util.List
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.OpenShiftView
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.PosMenuItem
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.PosStudentCard
@import org.hydrogen.domain.kiosk.KioskStationModels.ResolvedStation
@param ResolvedStation station
@param OpenShiftView openShift = null
@param String query = ""
@param String mealPeriod = "lunch"
@param PosStudentCard activeStudent = null
@param List<PosStudentCard> matches = List.of()
@param List<PosMenuItem> menuItems = List.of()
@param String notice = null
@param String error = null
@template.layout.kiosk_shell(
    pageTitle = "Cafeteria POS Register",
    districtName = station.districtName(),
    station = station,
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

            @if (openShift == null)
                <div class="ksk-pair-wrap">
                    <section class="ksk-card" aria-labelledby="ksk-pos-shift">
                        <div class="ksk-card__head">
                            <h1 class="ksk-card__title" id="ksk-pos-shift">Open cafeteria register shift</h1>
                        </div>
                        <div class="ksk-card__body">
                            <p class="ksk-hint">No register shift is open for <strong>${station.stationName()}</strong> yet.</p>
                            <form method="post" action="/kiosk/pos/open-shift" class="ksk-stack">
                                @template.layout.csrf()
                                <label class="ksk-field">
                                    <span class="ksk-field__label">Meal period</span>
                                    <select class="ksk-select" name="mealPeriod">
                                        <option value="breakfast" selected="${"breakfast".equals(mealPeriod)}">Breakfast</option>
                                        <option value="lunch" selected="${"lunch".equals(mealPeriod)}">Lunch</option>
                                    </select>
                                </label>
                                <button type="submit" class="app-button app-button--main ksk-btn-touch ksk-btn-full">
                                    @template.layout.icon(name = "shopping_bag")
                                    <span>Open shift</span>
                                </button>
                            </form>
                        </div>
                    </section>
                </div>
            @else
                <div class="ksk-grid-2">
                    <section class="ksk-card" aria-labelledby="ksk-pos-lookup">
                        <div class="ksk-card__head">
                            <h1 class="ksk-card__title" id="ksk-pos-lookup">Look up student</h1>
                        </div>
                        <div class="ksk-card__body">
                            <form method="get" action="/kiosk/pos" class="ksk-form-row">
                                <input type="hidden" name="mealPeriod" value="${mealPeriod}">
                                <label class="ksk-field">
                                    <span class="ksk-field__label">Student name, ID, or PIN</span>
                                    <input class="ksk-input" type="search" name="q" value="${query}"
                                           autofocus autocomplete="off" placeholder="Scan badge or type name / PIN">
                                </label>
                                <button type="submit" class="app-button app-button--main ksk-btn-touch">Find</button>
                            </form>

                            @if (!matches.isEmpty())
                                <div class="b3c-box__scroll">
                                    <table class="b3c-table-wide">
                                        <caption class="b3c-sr-only">Matching students</caption>
                                        <thead>
                                            <tr>
                                                <th scope="col">Student</th>
                                                <th scope="col">Grade</th>
                                                <th scope="col">Select</th>
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for (var st : matches)
                                                <tr>
                                                    <td><strong>${st.displayName()}</strong></td>
                                                    <td class="b3c-num">${st.gradeLevel()}</td>
                                                    <td>
                                                        <a class="app-button app-button--standard" href="/kiosk/pos?studentId=${st.studentId()}&amp;mealPeriod=${mealPeriod}">Select</a>
                                                    </td>
                                                </tr>
                                            @endfor
                                        </tbody>
                                    </table>
                                </div>
                            @endif
                        </div>
                    </section>

                    <section class="ksk-card" aria-labelledby="ksk-pos-ring">
                        <div class="ksk-card__head ksk-card__head--green">
                            <h2 class="ksk-card__title" id="ksk-pos-ring">
                                @if (activeStudent != null)
                                    ${activeStudent.displayName()}
                                @else
                                    Tap meal item
                                @endif
                            </h2>
                        </div>
                        <div class="ksk-card__body">
                            @if (activeStudent == null)
                                <p class="ksk-hint">Look up a student on the left to ring up a meal.</p>
                            @elseif (menuItems.isEmpty())
                                <p class="ksk-hint">No active menu items are configured for ${mealPeriod}.</p>
                            @else
                                <form method="post" action="/kiosk/pos/sale" class="ksk-stack">
                                    @template.layout.csrf()
                                    <input type="hidden" name="shiftId" value="${openShift.shiftId()}">
                                    <input type="hidden" name="studentId" value="${activeStudent.studentId()}">
                                    <input type="hidden" name="mealPeriod" value="${mealPeriod}">
                                    <label class="ksk-check-label">
                                        <input type="checkbox" name="allergyConfirmed" value="true">
                                        <span>Confirm allergy review (if flagged)</span>
                                    </label>
                                    <div class="ksk-menu-grid">
                                        @for (var item : menuItems)
                                            <button type="submit" name="menuItemId" value="${item.menuItemId()}" class="ksk-dest-btn">
                                                <span class="ksk-dest-btn__name">${item.displayName()}</span>
                                                <span class="ksk-dest-btn__meta">$${item.payableDollars()}</span>
                                            </button>
                                        @endfor
                                    </div>
                                </form>
                            @endif
                        </div>
                    </section>
                </div>
            @endif
        </div>
    `
)
