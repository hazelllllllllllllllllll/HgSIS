@import org.hydrogen.domain.signage.TvSignageModels.SchoolBrandingView
@import org.hydrogen.domain.signage.TvSignageModels.SignageDeckDetail
@import org.hydrogen.domain.signage.TvSignageModels.SignageSlideView
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SignageDeckDetail detail
@param SchoolBrandingView branding
@param Long activeSlideId = null
@param String todayIso
@param String deckJson
@param String slidesJson
@param String brandingJson
@param String liveDataJson
@param String notice = null
@param String error = null
!{
    var csrf = org.hydrogen.web.security.TemplateSecurity.csrf();
    var cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();
    final var deck = detail.deck();
    final SignageSlideView initialSlide = detail.slides().stream()
            .filter(s -> activeSlideId != null && s.id() == activeSlideId)
            .findFirst()
            .orElse(detail.slides().isEmpty() ? null : detail.slides().get(0));
}
@template.layout.b3c_shell(
    pageTitle = deck.name() + " · Slide Studio",
    heading = deck.name(),
    districtName = districtName,
    schoolName = deck.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "TV Signage",
    focusMode = true,
    stepper = @`<span class="b3c-list-meta"><span class="sg-zone-pill">${deck.zoneLabel()}</span> · <b class="b3c-num" data-sg-slide-count>${detail.slides().size()}</b> slides · <b class="b3c-num">${deck.assignedTvCount()}</b> assigned TVs</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/signage">
            @template.layout.icon(name = "arrow_back")
            <span>Back to Signage Hub</span>
        </a>
    `,
    extraCss = "/css/signage-studio.css",
    main = @`
        <div class="sg-studio"
             data-sg-studio
             data-deck-id="${deck.id()}"
             data-active-slide-id="${initialSlide != null ? initialSlide.id() : 0}"
             data-today="${todayIso}"
             data-deck-json="${deckJson}"
             data-slides-json="${slidesJson}"
             data-branding-json="${brandingJson}"
             data-live-json="${liveDataJson}"
             data-csrf-token="${csrf != null ? csrf.token() : ""}"
             data-csrf-param="${csrf != null ? csrf.parameterName() : "_csrf"}"
             data-csrf-header="X-CSRF-TOKEN">

            @if (notice != null && !notice.isBlank())
                <div class="sg-banner sg-banner--ok" role="status" data-sg-status-banner>
                    @template.layout.icon(name = "check")
                    <span data-sg-status-text>${notice}</span>
                </div>
            @elseif (error != null && !error.isBlank())
                <div class="sg-banner sg-banner--error" role="alert" data-sg-status-banner>
                    @template.layout.icon(name = "warning")
                    <span data-sg-status-text>${error}</span>
                </div>
            @else
                <div class="sg-banner sg-banner--ok" role="status" data-sg-status-banner hidden>
                    @template.layout.icon(name = "check")
                    <span data-sg-status-text></span>
                </div>
            @endif

            <!-- Top Studio Toolbar -->
            <div class="sg-toolbar" role="toolbar" aria-label="Slide Studio toolbar">
                <div class="sg-toolbar__meta">
                    <span class="sg-zone-pill">${deck.zoneLabel()}</span>
                    <span class="sg-dirty-badge" data-sg-dirty-badge>Saved</span>
                </div>

                <div class="sg-palette" role="group" aria-label="Insert canvas block">
                    <button type="button" class="sg-tool-btn" data-sg-add-kind="heading">+ Heading</button>
                    <button type="button" class="sg-tool-btn" data-sg-add-kind="text">+ Text</button>
                    <button type="button" class="sg-tool-btn" data-sg-add-kind="image">+ Image</button>
                    <button type="button" class="sg-tool-btn" data-sg-add-kind="qr">+ QR Code</button>
                    <button type="button" class="sg-tool-btn" data-sg-add-kind="countdown">+ Countdown</button>
                    <span class="sg-palette__sep" aria-hidden="true"></span>
                    <button type="button" class="sg-tool-btn sg-tool-btn--widget" data-sg-add-kind="widget_bell_schedule">+ Bell Schedule</button>
                    <button type="button" class="sg-tool-btn sg-tool-btn--widget" data-sg-add-kind="widget_announcements">+ Announcements</button>
                    <button type="button" class="sg-tool-btn sg-tool-btn--widget" data-sg-add-kind="widget_cafeteria_menu">+ Cafeteria Menu</button>
                    <button type="button" class="sg-tool-btn sg-tool-btn--widget" data-sg-add-kind="widget_pbis_points">+ PBIS Points</button>
                    <button type="button" class="sg-tool-btn sg-tool-btn--widget" data-sg-add-kind="widget_honor_roll">+ Honor Roll</button>
                    <button type="button" class="sg-tool-btn sg-tool-btn--widget" data-sg-add-kind="widget_athletics">+ Athletics</button>
                    <button type="button" class="sg-tool-btn sg-tool-btn--widget" data-sg-add-kind="widget_bus_dismissal">+ Bus / Dismissal</button>
                    <button type="button" class="sg-tool-btn sg-tool-btn--widget" data-sg-add-kind="widget_attendance_stat">+ Attendance Goal</button>
                </div>

                <div class="sg-toolbar__actions">
                    <button type="button" class="app-button app-button--standard" data-sg-grid-toggle aria-pressed="true">Grid</button>
                    <button type="button" class="app-button app-button--standard" data-sg-present-toggle aria-pressed="false">
                        @template.layout.icon(name = "play_arrow")
                        <span>Present Preview</span>
                    </button>
                    <button type="button" class="app-button app-button--main" data-sg-save>
                        @template.layout.icon(name = "save")
                        <span>Save Slide</span>
                    </button>
                </div>
            </div>

            <!-- 3-Pane Visual Slide Studio -->
            <div class="sg-workspace">
                <!-- Left Pane: Filmstrip -->
                <aside class="sg-filmstrip" aria-label="Slide filmstrip">
                    <div class="sg-pane-head">
                        <h2 class="sg-pane-title">Slides</h2>
                        <details class="sg-new-slide-menu" data-sg-new-slide-details>
                            <summary class="app-button app-button--main sg-btn-sm">+ New Slide</summary>
                            <div class="sg-template-popover">
                                <p class="sg-template-popover__head">Pick a starter layout</p>
                                <form method="post" action="/signage/decks/${deck.id()}/slides" class="sg-template-list" data-sg-create-slide-form>
                                    @template.layout.csrf()
                                    <button type="submit" name="layoutTemplate" value="dashboard_2x2" class="sg-template-item" data-sg-template="dashboard_2x2">
                                        <strong>2×2 Live Dashboard</strong>
                                        <span>Bell schedule, announcements, menu, attendance</span>
                                    </button>
                                    <button type="submit" name="layoutTemplate" value="hero_poster" class="sg-template-item" data-sg-template="hero_poster">
                                        <strong>Hero Poster + QR</strong>
                                        <span>Headline banner, details copy, scannable QR</span>
                                    </button>
                                    <button type="submit" name="layoutTemplate" value="split_live" class="sg-template-item" data-sg-template="split_live">
                                        <strong>Split Live Spotlight</strong>
                                        <span>PBIS points standings + FERPA honor roll</span>
                                    </button>
                                    <button type="submit" name="layoutTemplate" value="full_photo" class="sg-template-item" data-sg-template="full_photo">
                                        <strong>Full Photo + Caption</strong>
                                        <span>Large image showcase with bottom title bar</span>
                                    </button>
                                    <button type="submit" name="layoutTemplate" value="canvas" class="sg-template-item" data-sg-template="canvas">
                                        <strong>Blank 12×8 Canvas</strong>
                                        <span>Freeform heading + announcements starter</span>
                                    </button>
                                </form>
                            </div>
                        </details>
                    </div>

                    <div class="sg-filmstrip__list" data-sg-filmstrip-list>
                        @for (int i = 0; i < detail.slides().size(); i++)
                            !{var sl = detail.slides().get(i);}
                            <div class="sg-thumb${initialSlide != null && sl.id() == initialSlide.id() ? " is-active" : ""}" data-sg-thumb-id="${sl.id()}">
                                <a class="sg-thumb__link" href="/signage/decks/${deck.id()}?slideId=${sl.id()}">
                                    <span class="sg-thumb__num b3c-num">${i + 1}</span>
                                    <div class="sg-thumb__preview">
                                        <span class="sg-thumb__preview-title">${sl.title()}</span>
                                    </div>
                                </a>
                                <div class="sg-thumb__meta">
                                    <span class="sg-thumb__title">${sl.title()}</span>
                                    <span class="sg-thumb__badges">
                                        <span class="sg-mini-pill b3c-num">${sl.durationSeconds()}s</span>
                                        <span class="sg-mini-pill">${sl.enabled() ? "Active" : "Off"}</span>
                                    </span>
                                </div>
                            </div>
                        @endfor
                    </div>
                </aside>

                <!-- Center Pane: 16:9 Interactive 12x8 Canvas -->
                <section class="sg-stage-wrap" aria-label="16:9 slide canvas">
                    <div class="sg-present-bar" data-sg-present-bar hidden>
                        <div class="sg-present-bar__left">
                            <span class="sg-zone-pill">Present Preview</span>
                            <strong data-sg-present-label>${initialSlide != null ? initialSlide.title() : deck.name()}</strong>
                        </div>
                        <div class="sg-present-bar__controls">
                            <button type="button" class="app-button app-button--standard" data-sg-present-prev>Prev</button>
                            <button type="button" class="app-button app-button--standard" data-sg-present-play aria-pressed="false">Auto-play</button>
                            <button type="button" class="app-button app-button--standard" data-sg-present-next>Next</button>
                            <button type="button" class="app-button app-button--main" data-sg-present-exit>Exit Preview</button>
                        </div>
                    </div>

                    <div class="sg-stage-bar" data-sg-stage-bar>
                        <span class="sg-stage-bar__title" data-sg-stage-title>${initialSlide != null ? initialSlide.title() : "No slides in this deck"}</span>
                        <span class="sg-stage-bar__hint">1:1 TV text scale · 12×8 snap grid · Drag block to move · Corner resizes · Arrow keys nudge · Del removes</span>
                    </div>

                    <div class="sg-stage-frame">
                        <div class="sg-stage sg-bg-charcoal sg-theme-light sg-show-grid" data-sg-stage tabindex="0" aria-label="Slide stage">
                            <div class="sg-stage__hud">
                                <div class="sg-hud-brand">
                                    <span class="sg-hud-brand__logo" data-sg-hud-logo>${branding.logoText() != null && !branding.logoText().isBlank() ? branding.logoText() : branding.schoolName()}</span>
                                    <span class="sg-hud-brand__zone">${deck.zoneLabel()}</span>
                                </div>
                                <div class="sg-hud-right">
                                    <span class="sg-hud-period" data-sg-hud-period hidden="${!branding.showPeriodCorner()}"></span>
                                    <span class="sg-hud-clock b3c-num" data-sg-hud-clock hidden="${!branding.showClockCorner()}">--:--</span>
                                </div>
                            </div>

                            <div class="sg-stage__body" data-sg-stage-body>
                                <div class="sg-grid-guides" aria-hidden="true" data-sg-grid-guides></div>
                                <div class="sg-canvas-grid" data-sg-canvas></div>
                            </div>

                            <div class="sg-stage__ticker" data-sg-stage-ticker hidden="${!branding.tickerEnabled()}">
                                <span class="sg-stage__ticker-badge">LIVE</span>
                                <span class="sg-stage__ticker-text" data-sg-ticker-text>${branding.tickerText() != null ? branding.tickerText() : ""}</span>
                            </div>
                        </div>
                    </div>
                </section>

                <!-- Right Pane: Block & Slide Inspector -->
                <aside class="sg-inspector" aria-label="Block and slide inspector">
                    <!-- Block Inspector -->
                    <section class="sg-inspector-card" aria-labelledby="sg-block-insp-title">
                        <div class="sg-pane-head">
                            <h2 class="sg-pane-title" id="sg-block-insp-title">Selected block</h2>
                            <button type="button" class="app-button app-button--standard sg-btn-sm" data-sg-remove-block hidden>Remove</button>
                        </div>

                        <p class="sg-inspector-empty" data-sg-block-empty>Click any block on the 16:9 canvas to edit its content, size, position, or accent color.</p>

                        <div class="sg-inspector-fields" data-sg-block-fields hidden>
                            <label class="sg-field">
                                <span class="sg-field__label">Block type</span>
                                <select class="sg-select sg-select--compact" data-sg-el-field="kind">
                                    <option value="heading">Heading Banner</option>
                                    <option value="text">Text Card</option>
                                    <option value="image">Image Block</option>
                                    <option value="qr">QR Code Callout</option>
                                    <option value="countdown">Event Countdown</option>
                                    <option value="widget_bell_schedule">Live: Bell Schedule</option>
                                    <option value="widget_announcements">Live: Announcements</option>
                                    <option value="widget_cafeteria_menu">Live: Cafeteria Menu</option>
                                    <option value="widget_pbis_points">Live: PBIS Points</option>
                                    <option value="widget_honor_roll">Live: Honor Roll (FERPA)</option>
                                    <option value="widget_athletics">Live: Athletics</option>
                                    <option value="widget_bus_dismissal">Live: Bus / Dismissal</option>
                                    <option value="widget_attendance_stat">Live: Attendance Goal</option>
                                </select>
                            </label>

                            <label class="sg-field">
                                <span class="sg-field__label">Title</span>
                                <input class="sg-input sg-input--compact" type="text" maxlength="160" data-sg-el-field="title">
                            </label>

                            <label class="sg-field">
                                <span class="sg-field__label">Body / subtitle</span>
                                <textarea class="sg-textarea sg-textarea--compact" rows="3" maxlength="1000" data-sg-el-field="body"></textarea>
                            </label>

                            <div class="sg-field">
                                <span class="sg-field__label">Text alignment</span>
                                <div class="sg-seg-group" role="group" aria-label="Text alignment">
                                    <button type="button" class="sg-seg-btn" data-sg-align="left">Left</button>
                                    <button type="button" class="sg-seg-btn" data-sg-align="center">Center</button>
                                    <button type="button" class="sg-seg-btn" data-sg-align="right">Right</button>
                                </div>
                            </div>

                            <div class="sg-field">
                                <span class="sg-field__label">Text size (matches TV)</span>
                                <div class="sg-seg-group sg-seg-group--4" role="group" aria-label="Text size">
                                    <button type="button" class="sg-seg-btn" data-sg-size="sm">Small</button>
                                    <button type="button" class="sg-seg-btn" data-sg-size="md">Medium</button>
                                    <button type="button" class="sg-seg-btn" data-sg-size="lg">Large</button>
                                    <button type="button" class="sg-seg-btn" data-sg-size="xl">XL</button>
                                </div>
                            </div>

                            <label class="sg-field" data-sg-wrap-image hidden>
                                <span class="sg-field__label">Image URL</span>
                                <input class="sg-input sg-input--compact" type="text" maxlength="500" placeholder="/img/campus-event.jpg" data-sg-el-field="imageUrl">
                            </label>

                            <label class="sg-field" data-sg-wrap-qr hidden>
                                <span class="sg-field__label">QR destination URL</span>
                                <input class="sg-input sg-input--compact" type="text" maxlength="500" placeholder="/sign-in" data-sg-el-field="qrUrl">
                            </label>

                            <label class="sg-field" data-sg-wrap-countdown hidden>
                                <span class="sg-field__label">Target date (YYYY-MM-DD)</span>
                                <input class="sg-input sg-input--compact" type="date" data-sg-el-field="targetIsoDate">
                            </label>

                            <div class="sg-xywh-grid">
                                <label class="sg-field">
                                    <span class="sg-field__label">X (0–11)</span>
                                    <input class="sg-input sg-input--compact b3c-num" type="number" min="0" max="11" data-sg-el-num="x">
                                </label>
                                <label class="sg-field">
                                    <span class="sg-field__label">Y (0–7)</span>
                                    <input class="sg-input sg-input--compact b3c-num" type="number" min="0" max="7" data-sg-el-num="y">
                                </label>
                                <label class="sg-field">
                                    <span class="sg-field__label">W (2–12)</span>
                                    <input class="sg-input sg-input--compact b3c-num" type="number" min="2" max="12" data-sg-el-num="w">
                                </label>
                                <label class="sg-field">
                                    <span class="sg-field__label">H (1–8)</span>
                                    <input class="sg-input sg-input--compact b3c-num" type="number" min="1" max="8" data-sg-el-num="h">
                                </label>
                            </div>

                            <div class="sg-field">
                                <span class="sg-field__label">Accent bar</span>
                                <div class="sg-swatch-row" data-sg-accent-swatches>
                                    <button type="button" class="sg-swatch sg-swatch--none" data-sg-accent-val="" title="No accent" aria-label="No accent"></button>
                                    <button type="button" class="sg-swatch sg-swatch--blue" data-sg-accent-val="#0072C6" title="Blue" aria-label="Blue"></button>
                                    <button type="button" class="sg-swatch sg-swatch--navy" data-sg-accent-val="#1B365D" title="Navy" aria-label="Navy"></button>
                                    <button type="button" class="sg-swatch sg-swatch--indigo" data-sg-accent-val="#2B579A" title="Indigo" aria-label="Indigo"></button>
                                    <button type="button" class="sg-swatch sg-swatch--green" data-sg-accent-val="#107C10" title="Green" aria-label="Green"></button>
                                    <button type="button" class="sg-swatch sg-swatch--amber" data-sg-accent-val="#9A5B00" title="Amber" aria-label="Amber"></button>
                                    <button type="button" class="sg-swatch sg-swatch--red" data-sg-accent-val="#C50F1F" title="Red" aria-label="Red"></button>
                                    <button type="button" class="sg-swatch sg-swatch--purple" data-sg-accent-val="#5C2D91" title="Purple" aria-label="Purple"></button>
                                    <button type="button" class="sg-swatch sg-swatch--slate" data-sg-accent-val="#647687" title="Slate" aria-label="Slate"></button>
                                </div>
                            </div>
                        </div>
                    </section>

                    <!-- Slide Settings Inspector -->
                    <section class="sg-inspector-card" aria-labelledby="sg-slide-insp-title">
                        <div class="sg-pane-head">
                            <h2 class="sg-pane-title" id="sg-slide-insp-title">Slide settings</h2>
                        </div>
                        <form method="post"
                              action="${initialSlide != null ? "/signage/decks/" + deck.id() + "/slides/" + initialSlide.id() + "/save" : "/signage/decks/" + deck.id() + "/slides"}"
                              class="sg-inspector-fields"
                              data-sg-slide-form>
                            @template.layout.csrf()
                            <input type="hidden" name="layoutTemplate" value="${initialSlide != null ? initialSlide.layoutTemplate() : "canvas"}" data-sg-slide-field="layoutTemplate">
                            <input type="hidden" name="backgroundColor" value="${initialSlide != null ? initialSlide.backgroundColor() : "#111827"}" data-sg-slide-field="backgroundColor">
                            <input type="hidden" name="elementsJson" value="${initialSlide != null ? initialSlide.elementsJson() : "[]"}" data-sg-slide-elements>

                            <label class="sg-field">
                                <span class="sg-field__label">Slide title</span>
                                <input class="sg-input sg-input--compact" type="text" name="title" required maxlength="120"
                                       value="${initialSlide != null ? initialSlide.title() : ""}" data-sg-slide-field="title">
                            </label>

                            <div class="sg-xywh-grid sg-xywh-grid--2">
                                <label class="sg-field">
                                    <span class="sg-field__label">Duration (5–180s)</span>
                                    <input class="sg-input sg-input--compact b3c-num" type="number" name="durationSeconds" min="5" max="180"
                                           value="${initialSlide != null ? initialSlide.durationSeconds() : 15}" data-sg-slide-field="durationSeconds">
                                </label>
                                <label class="sg-field">
                                    <span class="sg-field__label">Text theme</span>
                                    <select class="sg-select sg-select--compact" name="textTheme" data-sg-slide-field="textTheme">
                                        <option value="light" selected="${initialSlide == null || "light".equals(initialSlide.textTheme())}">Light text</option>
                                        <option value="dark" selected="${initialSlide != null && "dark".equals(initialSlide.textTheme())}">Dark text</option>
                                    </select>
                                </label>
                            </div>

                            <div class="sg-field">
                                <span class="sg-field__label">Canvas background</span>
                                <div class="sg-swatch-row" data-sg-bg-swatches>
                                    <button type="button" class="sg-swatch sg-swatch--bg-charcoal" data-sg-bg-val="#111827" data-sg-bg-theme="light" title="Dark Slate" aria-label="Dark Slate"></button>
                                    <button type="button" class="sg-swatch sg-swatch--bg-navy" data-sg-bg-val="#1B365D" data-sg-bg-theme="light" title="School Navy" aria-label="School Navy"></button>
                                    <button type="button" class="sg-swatch sg-swatch--bg-blue" data-sg-bg-val="#0072C6" data-sg-bg-theme="light" title="Primary Blue" aria-label="Primary Blue"></button>
                                    <button type="button" class="sg-swatch sg-swatch--bg-green" data-sg-bg-val="#1A5C38" data-sg-bg-theme="light" title="Forest Green" aria-label="Forest Green"></button>
                                    <button type="button" class="sg-swatch sg-swatch--bg-purple" data-sg-bg-val="#4A2474" data-sg-bg-theme="light" title="Deep Purple" aria-label="Deep Purple"></button>
                                    <button type="button" class="sg-swatch sg-swatch--bg-slate" data-sg-bg-val="#262626" data-sg-bg-theme="light" title="Graphite" aria-label="Graphite"></button>
                                    <button type="button" class="sg-swatch sg-swatch--bg-white" data-sg-bg-val="#FFFFFF" data-sg-bg-theme="dark" title="Crisp White" aria-label="Crisp White"></button>
                                    <button type="button" class="sg-swatch sg-swatch--bg-paper" data-sg-bg-val="#F4F4F4" data-sg-bg-theme="dark" title="Soft Paper" aria-label="Soft Paper"></button>
                                </div>
                            </div>

                            <label class="sg-check-field">
                                <input type="checkbox" name="enabled" value="true" checked="${initialSlide == null || initialSlide.enabled()}" data-sg-slide-field="enabled">
                                <span>Slide enabled in rotation</span>
                            </label>

                            <div class="sg-xywh-grid sg-xywh-grid--2">
                                <label class="sg-field">
                                    <span class="sg-field__label">Publish start</span>
                                    <input class="sg-input sg-input--compact" type="date" name="publishStartOn"
                                           value="${initialSlide != null && initialSlide.publishStartOn() != null ? initialSlide.publishStartOn().toString() : ""}"
                                           data-sg-slide-field="publishStartOn">
                                </label>
                                <label class="sg-field">
                                    <span class="sg-field__label">Publish end</span>
                                    <input class="sg-input sg-input--compact" type="date" name="publishEndOn"
                                           value="${initialSlide != null && initialSlide.publishEndOn() != null ? initialSlide.publishEndOn().toString() : ""}"
                                           data-sg-slide-field="publishEndOn">
                                </label>
                            </div>

                            <button type="submit" class="app-button app-button--main sg-btn-full">Save Slide</button>
                        </form>
                    </section>
                </aside>
            </div>
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/signage-studio.js")}" defer nonce="${cspNonce}"></script>
    `
)
