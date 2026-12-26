@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.kiosk.KioskMode
@import org.hydrogen.domain.kiosk.KioskStationModels.KioskStationView
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param KioskMode[] modes
@param List<KioskStationView> stations
@param long pairedCount = 0L
@param long lockedCount = 0L
@param String issuedCode = null
@param String issuedStationName = null
@param String issuedModeLabel = null
@param String notice = null
@param String error = null

@template.layout.district_admin_shell(
    pageTitle = "Kiosk Stations",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "District Settings",
    activeSection = "kiosks",
    heading = "Kiosk stations",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${pairedCount}</b> paired · <b class="b3c-num">${lockedCount}</b> paused · Open <code>/kiosk</code> on any dedicated device</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/signage">@template.layout.icon(name = "devices")TV Signage Studio</a>
        <a class="app-button app-button--standard" href="/tv/pair" target="_blank" rel="noopener">@template.layout.icon(name = "open_in_new")TV Pairing Screen</a>
        <a class="app-button app-button--standard" href="/kiosk" target="_blank" rel="noopener">@template.layout.icon(name = "open_in_new")Open /kiosk pairing page</a>
        <a class="app-button app-button--main" href="#new-kiosk-station">@template.layout.icon(name = "add")Register station</a>
    `,
    extraCss = "/css/kiosk.css",
    main = @`
        <div class="ds-stack">
            @if (issuedCode != null && !issuedCode.isBlank())
                <section class="ksk-issued-code" role="status" aria-labelledby="ksk-issued-title">
                    <div>
                        <p class="b3c-box__title" id="ksk-issued-title">One-time pairing code for ${issuedStationName} (${issuedModeLabel})</p>
                        <p class="ksk-hint">Open <strong>/kiosk</strong> on the shared iPad or monitor and type this code within 15 minutes. Shown once.</p>
                    </div>
                    <div class="ksk-issued-code__value">${issuedCode}</div>
                </section>
            @endif

            @if (notice != null && !notice.isBlank())
                <div class="ds-banner ds-banner--ok" role="status">
                    @template.layout.icon(name = "check")
                    <span>${notice}</span>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="ds-banner ds-banner--error" role="alert">
                    @template.layout.icon(name = "warning")
                    <span>${error}</span>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Kiosk station summary">
                <div>
                    <dt>Paired stations</dt>
                    <dd class="b3c-num">${pairedCount}</dd>
                </div>
                <div>
                    <dt>Paused</dt>
                    <dd class="b3c-num">${lockedCount}</dd>
                </div>
                <div>
                    <dt>Total registered</dt>
                    <dd class="b3c-num">${stations.size()}</dd>
                </div>
                <div>
                    <dt>Device pairing URL</dt>
                    <dd><code>/kiosk</code> · <code>/tv/pair</code></dd>
                </div>
            </dl>

            <section class="b3c-box b3c-box--flush" aria-labelledby="ksk-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ksk-list-title">Registered kiosk devices</h2>
                    <span class="b3c-box__meta">Isolated from staff sign-in · Single-school, single-mode tokens</span>
                </div>
                @if (stations.isEmpty())
                    <p class="b3c-box__empty">No kiosk stations are registered yet. Add one below to generate a 6-character pairing code.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Registered dedicated kiosk stations</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Station</th>
                                    <th scope="col">Building</th>
                                    <th scope="col">Mode</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Exit PIN</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var st : stations)
                                    <tr>
                                        <td>
                                            <strong>${st.stationName()}</strong>
                                            @if (st.roomLabel() != null && !st.roomLabel().isBlank())
                                                <div class="ksk-hint">Room ${st.roomLabel()}</div>
                                            @endif
                                        </td>
                                        <td>${st.schoolName()}</td>
                                        <td><span class="b3c-chip">${st.mode().label()}</span></td>
                                        <td>
                                            @if (st.isPaired())
                                                <span class="b3c-chip b3c-chip--ok">${st.statusLabel()}</span>
                                            @elseif (st.isLocked())
                                                <span class="b3c-chip b3c-chip--warn">${st.statusLabel()}</span>
                                            @elseif (st.isRevoked())
                                                <span class="b3c-chip b3c-chip--alert">${st.statusLabel()}</span>
                                            @else
                                                <span class="b3c-chip">${st.statusLabel()}</span>
                                            @endif
                                        </td>
                                        <td>${st.hasExitPin() ? "Protected" : "None"}</td>
                                        <td>
                                            <div class="ksk-check-row">
                                                <form method="post" action="/district/kiosks/${st.id()}/reissue">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--standard">New code</button>
                                                </form>
                                                @if (st.isPaired())
                                                    <form method="post" action="/district/kiosks/${st.id()}/lock">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--standard">Pause</button>
                                                    </form>
                                                @elseif (st.isLocked())
                                                    <form method="post" action="/district/kiosks/${st.id()}/unlock">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--main">Resume</button>
                                                    </form>
                                                @endif
                                                @if (!st.isRevoked())
                                                    <form method="post" action="/district/kiosks/${st.id()}/revoke">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--standard">Revoke</button>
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

            <section class="b3c-box" id="new-kiosk-station" aria-labelledby="ksk-new-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ksk-new-title">Register a new kiosk station</h2>
                    <span class="b3c-box__meta">Generates a 6-character pairing code valid for 15 minutes</span>
                </div>
                <form method="post" action="/district/kiosks" class="ksk-stack">
                    @template.layout.csrf()
                    <div class="ksk-form-row">
                        <label class="ksk-field">
                            <span class="ksk-field__label">Station name</span>
                            <input class="ksk-input" type="text" name="stationName" required maxlength="120"
                                   placeholder="e.g. Main Lobby iPad #1">
                        </label>
                        <label class="ksk-field">
                            <span class="ksk-field__label">Building</span>
                            <select class="ksk-select" name="schoolId" required>
                                @for (var sc : schools)
                                    <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </label>
                    </div>
                    <div class="ksk-form-row">
                        <label class="ksk-field">
                            <span class="ksk-field__label">Kiosk mode</span>
                            <select class="ksk-select" name="kioskMode" required>
                                @for (var m : modes)
                                    <option value="${m.key()}">${m.label()} — ${m.description()}</option>
                                @endfor
                            </select>
                        </label>
                        <label class="ksk-field">
                            <span class="ksk-field__label">Room or zone label (optional, e.g. 204 or Main Lobby)</span>
                            <input class="ksk-input" type="text" name="roomLabel" maxlength="40" placeholder="e.g. 204 or Main Lobby">
                        </label>
                        <label class="ksk-field">
                            <span class="ksk-field__label">Exit PIN (optional, 4–8 digits)</span>
                            <input class="ksk-input" type="password" name="exitPin" inputmode="numeric"
                                   maxlength="8" autocomplete="off" placeholder="Optional">
                        </label>
                    </div>
                    <div>
                        <button type="submit" class="app-button app-button--main">
                            @template.layout.icon(name = "tablet")
                            <span>Create station and get pairing code</span>
                        </button>
                    </div>
                </form>
            </section>
        </div>
    `
)
