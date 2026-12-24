@import java.util.List
@import org.hydrogen.domain.kiosk.KioskStationModels.ResolvedStation
@import org.hydrogen.domain.visitors.VisitorModels.VisitorRow
@param ResolvedStation station
@param List<VisitorRow> activeVisitors = List.of()
@param String badgeCode = null
@param String notice = null
@param String error = null
@template.layout.kiosk_shell(
    pageTitle = "Visitor Check-In",
    districtName = station.districtName(),
    station = station,
    main = @`
        <div class="ksk-stack">
            @if (badgeCode != null && !badgeCode.isBlank())
                <div class="ksk-badge-callout" role="status">
                    <p class="ksk-hint">Welcome! Your visitor badge code is</p>
                    <p class="ksk-badge-callout__code">${badgeCode}</p>
                </div>
            @elseif (notice != null && !notice.isBlank())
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
                <section class="ksk-card" aria-labelledby="ksk-vis-in">
                    <div class="ksk-card__head">
                        <h1 class="ksk-card__title" id="ksk-vis-in">Visitor sign-in</h1>
                    </div>
                    <div class="ksk-card__body">
                        <form method="post" action="/kiosk/visitors/check-in" class="ksk-stack">
                            @template.layout.csrf()
                            <div class="ksk-form-row">
                                <label class="ksk-field">
                                    <span class="ksk-field__label">First name</span>
                                    <input class="ksk-input" type="text" name="firstName" required maxlength="80" autocomplete="off">
                                </label>
                                <label class="ksk-field">
                                    <span class="ksk-field__label">Last name</span>
                                    <input class="ksk-input" type="text" name="lastName" required maxlength="80" autocomplete="off">
                                </label>
                            </div>
                            <label class="ksk-field">
                                <span class="ksk-field__label">Visit type</span>
                                <select class="ksk-select" name="visitorType">
                                    <option value="guardian">Parent / guardian</option>
                                    <option value="volunteer">Volunteer</option>
                                    <option value="contractor">Contractor / vendor</option>
                                    <option value="substitute">Substitute staff</option>
                                    <option value="drop_off">Drop-off / delivery</option>
                                    <option value="guest" selected>Guest / visitor</option>
                                </select>
                            </label>
                            <div class="ksk-form-row">
                                <label class="ksk-field">
                                    <span class="ksk-field__label">Destination</span>
                                    <input class="ksk-input" type="text" name="destination" required maxlength="120" value="Main Office">
                                </label>
                                <label class="ksk-field">
                                    <span class="ksk-field__label">Person visiting (optional)</span>
                                    <input class="ksk-input" type="text" name="hostStaffName" maxlength="120" autocomplete="off">
                                </label>
                            </div>
                            <label class="ksk-field">
                                <span class="ksk-field__label">Organization (optional)</span>
                                <input class="ksk-input" type="text" name="organization" maxlength="120" autocomplete="off">
                            </label>
                            <button type="submit" class="app-button app-button--main ksk-btn-touch ksk-btn-full">
                                @template.layout.icon(name = "how_to_reg")
                                <span>Sign in</span>
                            </button>
                        </form>
                    </div>
                </section>

                <section class="ksk-card" aria-labelledby="ksk-vis-out">
                    <div class="ksk-card__head ksk-card__head--slate">
                        <h2 class="ksk-card__title" id="ksk-vis-out">Sign out (${activeVisitors.size()} on campus)</h2>
                    </div>
                    <div class="ksk-card__body">
                        @if (activeVisitors.isEmpty())
                            <p class="ksk-hint">No visitors are currently signed in.</p>
                        @else
                            <div class="b3c-box__scroll">
                                <table class="b3c-table-wide">
                                    <caption class="b3c-sr-only">Active visitors signed into this building</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Visitor</th>
                                            <th scope="col">Badge</th>
                                            <th scope="col">Action</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var v : activeVisitors)
                                            <tr>
                                                <td><strong>${v.firstName()} ${v.lastName()}</strong></td>
                                                <td class="b3c-num">${v.badgeCode()}</td>
                                                <td>
                                                    <form method="post" action="/kiosk/visitors/${v.id()}/check-out">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--standard">Sign out</button>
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
