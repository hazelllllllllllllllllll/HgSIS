@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.signage.TvSignageModels.EmergencyOverrideView
@import org.hydrogen.domain.signage.TvSignageModels.MdmEnrollmentTokenView
@import org.hydrogen.domain.signage.TvSignageModels.PairedTvScreenView
@import org.hydrogen.domain.signage.TvSignageModels.SchoolBrandingView
@import org.hydrogen.domain.signage.TvSignageModels.SignageDeckSummary
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param Long brandingSchoolId = null
@param SchoolBrandingView branding
@param List<SignageDeckSummary> decks
@param List<PairedTvScreenView> pairedTvs
@param List<EmergencyOverrideView> activeEmergencies
@param List<MdmEnrollmentTokenView> mdmTokens
@param long activeMdmCount = 0L
@param boolean centralPairingAvailable = false
@param String publicOrigin = ""
@param String issuedMdmToken = null
@param String issuedMdmLabel = null
@param String issuedMdmSchool = null
@param String claimedStationName = null
@param String claimedSchoolName = null
@param String notice = null
@param String error = null

@template.layout.b3c_shell(
    pageTitle = "TV Signage Studio",
    heading = "Hallway TV Signage Studio",
    districtName = districtName,
    schoolName = "Campus Signage",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "TV Signage",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${pairedTvs.size()}</b> TVs · <b class="b3c-num">${decks.size()}</b> slide decks · <b class="b3c-num">${activeEmergencies.size()}</b> active alerts</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/tv/pair" target="_blank" rel="noopener">
            @template.layout.icon(name = "open_in_new")
            <span>Open TV Pairing Screen</span>
        </a>
        <a class="app-button app-button--main" href="#new-slide-deck">
            @template.layout.icon(name = "add")
            <span>New Slide Deck</span>
        </a>
    `,
    extraCss = "/css/signage-studio.css",
    main = @`
        <div class="sg-hub">
            @if (!activeEmergencies.isEmpty())
                <section class="sg-alert-stack" aria-label="Active emergency TV takeovers">
                    @for (var em : activeEmergencies)
                        <div class="sg-emergency-banner" role="alert">
                            <div class="sg-emergency-banner__body">
                                <div class="sg-emergency-banner__meta">
                                    <span class="sg-level-badge sg-level-badge--${em.alertLevel()}">${em.alertLevel().toUpperCase()}</span>
                                    <span>${em.schoolName()}</span>
                                    <span>Activated by ${em.activatedByName()}</span>
                                </div>
                                <strong class="sg-emergency-banner__title">${em.headline()}</strong>
                                <p class="sg-emergency-banner__copy">${em.instructions()}</p>
                            </div>
                            <form method="post" action="/signage/emergency/${em.id()}/clear">
                                @template.layout.csrf()
                                <button type="submit" class="app-button app-button--main sg-btn-clear-alert">
                                    @template.layout.icon(name = "check")
                                    <span>Clear Alert</span>
                                </button>
                            </form>
                        </div>
                    @endfor
                </section>
            @endif

            @if (issuedMdmToken != null && !issuedMdmToken.isBlank())
                <section class="sg-token-spotlight" role="status" aria-labelledby="sg-mdm-issued-title">
                    <div>
                        <h2 class="b3c-box__title" id="sg-mdm-issued-title">One-time MDM enrollment token — ${issuedMdmLabel} (${issuedMdmSchool})</h2>
                        <p class="sg-hint">Paste this key into your MDM Managed App Config for automatic zero-touch TV enrollment. Shown once.</p>
                    </div>
                    <code class="sg-token-spotlight__code">${issuedMdmToken}</code>
                </section>
            @endif

            @if (claimedStationName != null && !claimedStationName.isBlank())
                <div class="sg-banner sg-banner--ok" role="status">
                    @template.layout.icon(name = "check_circle")
                    <span>Paired <strong>${claimedStationName}</strong> at ${claimedSchoolName}. The screen will begin live signage playback within seconds.</span>
                </div>
            @endif

            @if (notice != null && !notice.isBlank())
                <div class="sg-banner sg-banner--ok" role="status">
                    @template.layout.icon(name = "check")
                    <span>${notice}</span>
                </div>
            @endif

            @if (error != null && !error.isBlank())
                <div class="sg-banner sg-banner--error" role="alert">
                    @template.layout.icon(name = "warning")
                    <span>${error}</span>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="TV signage fleet summary">
                <div>
                    <dt>Paired TV screens</dt>
                    <dd class="b3c-num">${pairedTvs.size()}</dd>
                </div>
                <div>
                    <dt>Slide decks</dt>
                    <dd class="b3c-num">${decks.size()}</dd>
                </div>
                <div>
                    <dt>Active emergencies</dt>
                    <dd class="b3c-num">${activeEmergencies.size()}</dd>
                </div>
                <div>
                    <dt>Active MDM tokens</dt>
                    <dd class="b3c-num">${activeMdmCount}</dd>
                </div>
            </dl>

            <!-- 1. Claim a Hallway TV (Zero-URL Central Pairing) -->
            <section class="b3c-box" id="claim-tv" aria-labelledby="sg-claim-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="sg-claim-title">Claim a hallway TV</h2>
                    <span class="b3c-box__meta">Zero-URL pairing · Open <a href="/tv/pair" target="_blank" rel="noopener">/tv/pair</a> on any hallway display</span>
                </div>
                @if (!centralPairingAvailable)
                    <div class="sg-banner sg-banner--warn" role="status">
                        @template.layout.icon(name = "info")
                        <span>Central multi-school pairing storage is not active in this environment. Configure the central ops database to enable 6-character TV pairing codes.</span>
                    </div>
                @endif
                <form method="post" action="/signage/tvs/claim" class="sg-form-stack">
                    @template.layout.csrf()
                    <div class="sg-form-grid sg-form-grid--claim">
                        <label class="sg-field">
                            <span class="sg-field__label">6-character TV code</span>
                            <input class="sg-input sg-code-input" type="text" name="pairingCode" required maxlength="9"
                                   autocomplete="off" placeholder="K7M-4NP">
                        </label>
                        <label class="sg-field">
                            <span class="sg-field__label">School</span>
                            <select class="sg-select" name="schoolId" required>
                                @for (var sc : schools)
                                    <option value="${sc.id()}" selected="${brandingSchoolId != null && brandingSchoolId == sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </label>
                        <label class="sg-field">
                            <span class="sg-field__label">Display name</span>
                            <input class="sg-input" type="text" name="stationName" maxlength="120" placeholder="e.g. Main Lobby North TV">
                        </label>
                        <label class="sg-field">
                            <span class="sg-field__label">Room or hallway label</span>
                            <input class="sg-input" type="text" name="roomLabel" maxlength="40" placeholder="e.g. Lobby / Cafeteria">
                        </label>
                        <label class="sg-field">
                            <span class="sg-field__label">Initial slide deck</span>
                            <select class="sg-select" name="deckId">
                                <option value="">School default deck</option>
                                @for (var d : decks)
                                    <option value="${d.id()}">${d.name()} (${d.zoneLabel()})</option>
                                @endfor
                            </select>
                        </label>
                    </div>
                    <div class="sg-form-actions">
                        <button type="submit" class="app-button app-button--main">
                            @template.layout.icon(name = "devices")
                            <span>Claim TV Screen</span>
                        </button>
                        <span class="sg-hint">Pairs directly to <code>${publicOrigin}</code> with a revocable device token.</span>
                    </div>
                </form>
            </section>

            <!-- 2. Slide Decks -->
            <section class="b3c-box" id="slide-decks" aria-labelledby="sg-decks-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="sg-decks-title">Slide decks</h2>
                    <span class="b3c-box__meta">Visual 16:9 decks with live FERPA-safe SIS widgets</span>
                </div>

                @if (decks.isEmpty())
                    <p class="b3c-box__empty">No slide decks yet. Create your first hallway deck below to launch the 3-pane Slide Studio.</p>
                @else
                    <div class="sg-deck-grid">
                        @for (var deck : decks)
                            <article class="sg-deck-card">
                                <div class="sg-deck-card__head">
                                    <span class="sg-zone-pill">${deck.zoneLabel()}</span>
                                    <span class="sg-deck-card__scope">${deck.schoolName()}</span>
                                </div>
                                <h3 class="sg-deck-card__title">${deck.name()}</h3>
                                @if (deck.description() != null && !deck.description().isBlank())
                                    <p class="sg-deck-card__desc">${deck.description()}</p>
                                @else
                                    <p class="sg-deck-card__desc sg-hint">16:9 hallway rotation deck</p>
                                @endif
                                <dl class="sg-deck-card__stats">
                                    <div>
                                        <dt>Slides</dt>
                                        <dd class="b3c-num">${deck.slideCount()}</dd>
                                    </div>
                                    <div>
                                        <dt>Assigned TVs</dt>
                                        <dd class="b3c-num">${deck.assignedTvCount()}</dd>
                                    </div>
                                    <div>
                                        <dt>Default pace</dt>
                                        <dd class="b3c-num">${deck.defaultSlideSeconds()}s</dd>
                                    </div>
                                </dl>
                                <div class="sg-deck-card__foot">
                                    <a class="app-button app-button--main" href="/signage/decks/${deck.id()}">
                                        @template.layout.icon(name = "view_module")
                                        <span>Open Slide Studio</span>
                                    </a>
                                </div>
                            </article>
                        @endfor
                    </div>
                @endif

                <div class="sg-divider" id="new-slide-deck">
                    <h3 class="sg-subheading">Create a new slide deck</h3>
                    <form method="post" action="/signage/decks" class="sg-form-stack">
                        @template.layout.csrf()
                        <div class="sg-form-grid">
                            <label class="sg-field">
                                <span class="sg-field__label">Deck name</span>
                                <input class="sg-input" type="text" name="name" required maxlength="120" placeholder="e.g. Main Lobby Daily Loop">
                            </label>
                            <label class="sg-field">
                                <span class="sg-field__label">Zone label</span>
                                <input class="sg-input" type="text" name="zoneLabel" maxlength="60" value="Main Lobby" placeholder="e.g. Cafeteria, Gym, Commons">
                            </label>
                            <label class="sg-field">
                                <span class="sg-field__label">School scope</span>
                                <select class="sg-select" name="schoolId">
                                    <option value="">All schools (District-wide)</option>
                                    @for (var sc : schools)
                                        <option value="${sc.id()}" selected="${brandingSchoolId != null && brandingSchoolId == sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </label>
                            <label class="sg-field">
                                <span class="sg-field__label">Default seconds per slide</span>
                                <input class="sg-input b3c-num" type="number" name="defaultSlideSeconds" min="5" max="180" value="15">
                            </label>
                        </div>
                        <div class="sg-form-grid sg-form-grid--2">
                            <label class="sg-field">
                                <span class="sg-field__label">Description (optional)</span>
                                <input class="sg-input" type="text" name="description" maxlength="400" placeholder="What appears on displays assigned to this deck">
                            </label>
                            <label class="sg-check-field">
                                <input type="checkbox" name="seedStarterSlides" value="true" checked>
                                <span>Seed starter slides (Today on Campus 2×2 dashboard + PBIS &amp; Honor Roll)</span>
                            </label>
                        </div>
                        <div class="sg-form-actions">
                            <button type="submit" class="app-button app-button--main">
                                @template.layout.icon(name = "add")
                                <span>Create Deck &amp; Open Studio</span>
                            </button>
                        </div>
                    </form>
                </div>
            </section>

            <!-- 3. Paired TV Screens -->
            <section class="b3c-box b3c-box--flush" id="paired-tvs" aria-labelledby="sg-tvs-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="sg-tvs-title">Paired TV screens</h2>
                    <span class="b3c-box__meta">Switch slide decks live without touching a remote control</span>
                </div>
                @if (pairedTvs.isEmpty())
                    <p class="b3c-box__empty">No hallway TV screens are paired yet. Open <code>/tv/pair</code> on a screen and claim its 6-character code above.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Paired hallway TV signage screens</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Screen</th>
                                    <th scope="col">Building</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Assigned slide deck</th>
                                    <th scope="col">Last seen (UTC)</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var tv : pairedTvs)
                                    <tr>
                                        <td>
                                            <strong>${tv.stationName()}</strong>
                                            @if (tv.roomLabel() != null && !tv.roomLabel().isBlank())
                                                <div class="sg-hint">${tv.roomLabel()}</div>
                                            @endif
                                        </td>
                                        <td>${tv.schoolName()}</td>
                                        <td>
                                            @if ("paired".equals(tv.status()))
                                                <span class="b3c-chip b3c-chip--ok">Paired</span>
                                            @elseif ("locked".equals(tv.status()))
                                                <span class="b3c-chip b3c-chip--warn">Paused</span>
                                            @elseif ("revoked".equals(tv.status()))
                                                <span class="b3c-chip b3c-chip--alert">Revoked</span>
                                            @else
                                                <span class="b3c-chip">${tv.status()}</span>
                                            @endif
                                        </td>
                                        <td>
                                            <form method="post" action="/signage/tvs/${tv.stationId()}/deck" class="sg-inline-form">
                                                @template.layout.csrf()
                                                <label class="b3c-sr-only" for="sg-tv-deck-${tv.stationId()}">Deck for ${tv.stationName()}</label>
                                                <select class="sg-select sg-select--compact" id="sg-tv-deck-${tv.stationId()}" name="deckId">
                                                    <option value="">School default</option>
                                                    @for (var d : decks)
                                                        <option value="${d.id()}" selected="${tv.signageDeckId() != null && tv.signageDeckId() == d.id()}">${d.name()}</option>
                                                    @endfor
                                                </select>
                                                <button type="submit" class="app-button app-button--standard">Assign</button>
                                            </form>
                                        </td>
                                        <td class="b3c-num">${tv.lastSeenAt() != null ? tv.lastSeenAt().toString().substring(0, 16).replace("T", " ") : "Pending"}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <!-- 4. School Branding Kit -->
            <section class="b3c-box" id="school-branding" aria-labelledby="sg-branding-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="sg-branding-title">School branding kit</h2>
                    <span class="b3c-box__meta">Shared logo, colors, scrolling ticker, corner clock, and FERPA honor roll rules</span>
                </div>

                @if (!schools.isEmpty())
                    <form method="get" action="/signage" class="sg-inline-form sg-branding-picker">
                        <label class="sg-field__label" for="sg-brand-school-select">School:</label>
                        <select class="sg-select sg-select--compact" id="sg-brand-school-select" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${brandingSchoolId != null && brandingSchoolId == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                        <button type="submit" class="app-button app-button--standard">Load school</button>
                    </form>

                    <form method="post" action="/signage/branding" class="sg-form-stack">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${branding.schoolId()}">
                        <div class="sg-form-grid">
                            <label class="sg-field">
                                <span class="sg-field__label">Primary color (hex)</span>
                                <input class="sg-input b3c-num" type="text" name="primaryColor" maxlength="7"
                                       value="${branding.primaryColor()}" placeholder="#1B365D">
                            </label>
                            <label class="sg-field">
                                <span class="sg-field__label">Accent color (hex)</span>
                                <input class="sg-input b3c-num" type="text" name="accentColor" maxlength="7"
                                       value="${branding.accentColor()}" placeholder="#0072C6">
                            </label>
                            <label class="sg-field">
                                <span class="sg-field__label">Default background theme</span>
                                <select class="sg-select" name="bgTheme">
                                    <option value="dark" selected="${"dark".equals(branding.bgTheme())}">Dark hallway canvas</option>
                                    <option value="light" selected="${"light".equals(branding.bgTheme())}">Light daylight canvas</option>
                                    <option value="school_brand" selected="${"school_brand".equals(branding.bgTheme())}">School primary brand</option>
                                </select>
                            </label>
                            <label class="sg-field">
                                <span class="sg-field__label">Logo text / crest label</span>
                                <input class="sg-input" type="text" name="logoText" maxlength="80"
                                       value="${branding.logoText() != null ? branding.logoText() : ""}" placeholder="e.g. ALDER RIDGE HIGH">
                            </label>
                        </div>

                        <div class="sg-form-grid sg-form-grid--2">
                            <label class="sg-field">
                                <span class="sg-field__label">Logo image URL (optional, local path or https)</span>
                                <input class="sg-input" type="text" name="logoUrl" maxlength="500"
                                       value="${branding.logoUrl() != null ? branding.logoUrl() : ""}" placeholder="/img/crest.png">
                            </label>
                            <label class="sg-field">
                                <span class="sg-field__label">Bottom ticker message</span>
                                <input class="sg-input" type="text" name="tickerText" maxlength="500"
                                       value="${branding.tickerText() != null ? branding.tickerText() : ""}" placeholder="Schoolwide hallway ticker text">
                            </label>
                        </div>

                        <div class="sg-check-group">
                            <label class="sg-check-field">
                                <input type="checkbox" name="tickerEnabled" value="true" checked="${branding.tickerEnabled()}">
                                <span>Show bottom ticker bar</span>
                            </label>
                            <label class="sg-check-field">
                                <input type="checkbox" name="showClockCorner" value="true" checked="${branding.showClockCorner()}">
                                <span>Show live corner clock</span>
                            </label>
                            <label class="sg-check-field">
                                <input type="checkbox" name="showPeriodCorner" value="true" checked="${branding.showPeriodCorner()}">
                                <span>Show current period countdown</span>
                            </label>
                            <label class="sg-check-field">
                                <input type="checkbox" name="showHonorRollLastInitialOnly" value="true" checked="${branding.showHonorRollLastInitialOnly()}">
                                <span>FERPA Honor Roll: First name + last initial only (directory opt-outs and protected records are always excluded)</span>
                            </label>
                        </div>

                        <div class="sg-form-actions">
                            <button type="submit" class="app-button app-button--main">
                                @template.layout.icon(name = "save")
                                <span>Save Branding Kit</span>
                            </button>
                        </div>
                    </form>
                @else
                    <p class="b3c-box__empty">Add an active school before configuring branding settings.</p>
                @endif
            </section>

            <!-- 5. Emergency TV Takeover & MDM Fleet Tokens -->
            <div class="sg-split-2">
                <section class="b3c-box" id="emergency-takeover" aria-labelledby="sg-emergency-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="sg-emergency-title">Emergency TV takeover</h2>
                        <span class="b3c-box__meta">Overrides all slides on targeted hallway screens</span>
                    </div>
                    <form method="post" action="/signage/emergency" class="sg-form-stack">
                        @template.layout.csrf()
                        <div class="sg-form-grid sg-form-grid--2">
                            <label class="sg-field">
                                <span class="sg-field__label">Target screens</span>
                                <select class="sg-select" name="schoolId">
                                    <option value="">All district TVs</option>
                                    @for (var sc : schools)
                                        <option value="${sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </label>
                            <label class="sg-field">
                                <span class="sg-field__label">Alert level</span>
                                <select class="sg-select" name="alertLevel" required>
                                    <option value="hold">HOLD — In your room or area</option>
                                    <option value="secure">SECURE — Get inside, lock outside doors</option>
                                    <option value="lockdown">LOCKDOWN — Locks, lights, out of sight</option>
                                    <option value="evacuate">EVACUATE — Move to announced location</option>
                                    <option value="shelter">SHELTER — Hazard and safety strategy</option>
                                    <option value="weather">WEATHER — Severe weather advisory</option>
                                    <option value="dismissal">DISMISSAL — Delayed or modified dismissal</option>
                                    <option value="info">INFO — Urgent building notice</option>
                                </select>
                            </label>
                        </div>
                        <label class="sg-field">
                            <span class="sg-field__label">Headline</span>
                            <input class="sg-input" type="text" name="headline" required maxlength="160" placeholder="e.g. HOLD IN CLASSROOMS">
                        </label>
                        <label class="sg-field">
                            <span class="sg-field__label">Instructions displayed on screen</span>
                            <textarea class="sg-textarea" name="instructions" required maxlength="1000" rows="3"
                                      placeholder="Clear, direct instructions for students and staff."></textarea>
                        </label>
                        <div class="sg-form-actions">
                            <button type="submit" class="app-button app-button--main sg-btn-emergency">
                                @template.layout.icon(name = "warning")
                                <span>Trigger Emergency Override</span>
                            </button>
                        </div>
                    </form>
                </section>

                <section class="b3c-box" id="mdm-tokens" aria-labelledby="sg-mdm-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="sg-mdm-title">MDM fleet enrollment tokens</h2>
                        <span class="b3c-box__meta">Zero-touch Managed App Config provisioning</span>
                    </div>

                    <form method="post" action="/signage/mdm-tokens" class="sg-form-stack">
                        @template.layout.csrf()
                        <div class="sg-form-grid sg-form-grid--2">
                            <label class="sg-field">
                                <span class="sg-field__label">School</span>
                                <select class="sg-select" name="schoolId" required>
                                    @for (var sc : schools)
                                        <option value="${sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </label>
                            <label class="sg-field">
                                <span class="sg-field__label">Default slide deck</span>
                                <select class="sg-select" name="deckId">
                                    <option value="">School default</option>
                                    @for (var d : decks)
                                        <option value="${d.id()}">${d.name()}</option>
                                    @endfor
                                </select>
                            </label>
                        </div>
                        <label class="sg-field">
                            <span class="sg-field__label">Fleet label</span>
                            <input class="sg-input" type="text" name="label" required maxlength="120" placeholder="e.g. North Wing Apple TV Fleet">
                        </label>
                        <div class="sg-form-actions">
                            <button type="submit" class="app-button app-button--standard">
                                @template.layout.icon(name = "lock")
                                <span>Issue Building Token</span>
                            </button>
                        </div>
                    </form>

                    @if (mdmTokens.isEmpty())
                        <p class="b3c-box__empty">No MDM building tokens issued yet.</p>
                    @else
                        <div class="b3c-box__scroll sg-mdm-table-wrap">
                            <table class="b3c-table-wide">
                                <caption class="b3c-sr-only">Issued MDM zero-touch TV enrollment tokens</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Label</th>
                                        <th scope="col">School</th>
                                        <th scope="col">Status</th>
                                        <th scope="col">Action</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var tok : mdmTokens)
                                        <tr>
                                            <td>
                                                <strong>${tok.label()}</strong>
                                                @if (tok.deckName() != null && !tok.deckName().isBlank())
                                                    <div class="sg-hint">Deck: ${tok.deckName()}</div>
                                                @endif
                                            </td>
                                            <td>${tok.schoolName()}</td>
                                            <td>
                                                @if (tok.active())
                                                    <span class="b3c-chip b3c-chip--ok">Active</span>
                                                @else
                                                    <span class="b3c-chip b3c-chip--alert">Revoked</span>
                                                @endif
                                            </td>
                                            <td>
                                                @if (tok.active())
                                                    <form method="post" action="/signage/mdm-tokens/${tok.id()}/revoke">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--standard">Revoke</button>
                                                    </form>
                                                @else
                                                    <span class="sg-hint">Revoked</span>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            </div>
        </div>
    `
)
