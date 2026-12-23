@import java.util.List
@import org.hydrogen.domain.assets.AssetAccessService.DeskAccess
@import org.hydrogen.domain.assets.AssetModels.CollectionSessionView
@import org.hydrogen.domain.assets.AssetModels.KioskSessionTally
@import org.hydrogen.domain.assets.AssetModels.RecentScanRow
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess access
@param String mode
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param List<CollectionSessionView> sessions
@param Long selectedSessionId = null
@param List<RecentScanRow> recentScans
@param KioskSessionTally tally
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "loaner_swap".equals(mode) ? "Scan · Loaner swap" : "Assets · Scan kiosk",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Assets",
    heading = "Scan",
    focusMode = true,
    stepper = @`<span class="b3c-list-meta">Barcode kiosk · <b>${schoolName}</b></span>`,
    headerActions = @`
        @if (selectedSessionId != null)
            <a class="app-button app-button--standard" href="/assets/sessions/${selectedSessionId}/checklist/pdf">Print checklist (PDF)</a>
        @endif
    `,
    pivots = @`@template.assets.pivots(access = access, current = "scan")`,
    extraCss = "/css/assets.css",
    main = @`
        <div class="ast-page" data-ast-kiosk="true" data-ast-mode="${mode}">
            <nav class="ast-subnav" aria-label="Kiosk mode">
                <a class="app-button ${"checkout".equals(mode) ? "app-button--main" : "app-button--standard"}"
                   href="/assets/scan?mode=checkout"
                   aria-current="${"checkout".equals(mode) ? "page" : null}">Checkout</a>
                <a class="app-button ${"collection".equals(mode) ? "app-button--main" : "app-button--standard"}"
                   href="/assets/scan?mode=collection"
                   aria-current="${"collection".equals(mode) ? "page" : null}">Collection</a>
                <a class="app-button ${"loaner_swap".equals(mode) ? "app-button--main" : "app-button--standard"}"
                   href="/assets/scan?mode=loaner_swap"
                   aria-current="${"loaner_swap".equals(mode) ? "page" : null}">Loaner swap</a>
                <a class="app-button ${"audit".equals(mode) ? "app-button--main" : "app-button--standard"}"
                   href="/assets/scan?mode=audit"
                   aria-current="${"audit".equals(mode) ? "page" : null}">Audit</a>
            </nav>

            <div class="b3c-filter">
                <div class="app-field ast-filter-field">
                    <label class="app-field__label" for="ast-session-select">Session</label>
                    <select class="app-field__select" id="ast-session-select" name="sessionId">
                        <option value="">No session selected</option>
                        @for (var s : sessions)
                            <option value="${s.id()}" selected="${selectedSessionId != null && selectedSessionId.equals(s.id())}">${s.title()} · ${s.schoolName()}</option>
                        @endfor
                    </select>
                </div>
                <label class="app-check">
                    <input class="app-check__input" type="checkbox" id="ast-rapid-fire" checked>
                    <span>Rapid-fire auto-submit</span>
                </label>
                <label class="app-check">
                    <input class="app-check__input" type="checkbox" id="ast-sound" checked>
                    <span>Sound</span>
                </label>
            </div>

            @if (notice != null && !notice.isBlank())
                <div class="ast-banner ast-banner--ok" role="status"><p class="ast-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="ast-banner ast-banner--danger" role="alert"><p class="ast-banner__title">${error}</p></div>
            @endif

            <div class="b3c-cols">
                <section class="b3c-box ast-touch" aria-label="Active scan lane">
                    <div class="ast-banner ast-banner--ok" role="status" aria-live="polite" data-ast-result="true" hidden>
                        <div>
                            <p class="ast-banner__title" data-ast-result-title="true"></p>
                            <p class="ast-banner__text" data-ast-result-text="true"></p>
                        </div>
                        <div class="ast-banner__actions" data-ast-result-actions="true"></div>
                    </div>

                    @if ("checkout".equals(mode))
                        <form id="ast-checkout-form" method="post" action="/assets/scan/checkout">
                            @template.layout.csrf()
                            <input type="hidden" id="ast-student-id" name="studentId" value="">
                            <div class="app-field ast-step">
                                <label class="app-field__label" for="ast-student-barcode">1 · Scan student ID</label>
                                <input class="app-field__input ast-scan-input" id="ast-student-barcode" name="studentBarcode"
                                       type="text" autocomplete="off" autofocus data-pii-blur="true"
                                       placeholder="Scan student barcode or type Student ID">
                                <div class="ast-borrower-match" data-ast-borrower-match="true" hidden></div>
                            </div>

                            <div class="app-field ast-step">
                                <label class="app-field__label" for="ast-asset-barcode">2 · Scan asset tag or serial</label>
                                <input class="app-field__input ast-scan-input" id="ast-asset-barcode" name="assetBarcode"
                                       type="text" autocomplete="off"
                                       placeholder="Scan device tag or serial number">
                            </div>

                            <div class="ast-kiosk-options">
                                <div class="ast-kiosk-checks">
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" id="ast-charger-issued" name="chargerIssued" value="true" checked>
                                        <span>Charger issued</span>
                                    </label>
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" id="ast-case-issued" name="caseIssued" value="true">
                                        <span>Case issued</span>
                                    </label>
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" id="ast-multi-item" value="true">
                                        <span>Keep student selected (multi-item)</span>
                                    </label>
                                </div>
                                <fieldset>
                                    <legend class="app-field__label">Assignment kind</legend>
                                    <div class="app-radio-row">
                                        <label class="app-check">
                                            <input class="app-check__input" type="radio" name="assignmentKind" value="primary_1to1" checked>
                                            <span>Primary 1:1</span>
                                        </label>
                                        <label class="app-check">
                                            <input class="app-check__input" type="radio" name="assignmentKind" value="daily_loaner">
                                            <span>Daily loaner (due 3:00 PM)</span>
                                        </label>
                                        <label class="app-check">
                                            <input class="app-check__input" type="radio" name="assignmentKind" value="textbook_course">
                                            <span>Textbook</span>
                                        </label>
                                    </div>
                                </fieldset>
                            </div>

                            <div class="ast-form-actions">
                                <button type="button" class="app-button app-button--standard" data-ast-clear-borrower="true">Clear (Esc)</button>
                                <button type="submit" class="app-button app-button--main">Check out</button>
                            </div>
                        </form>
                    @elseif ("collection".equals(mode))
                        <form id="ast-collection-form" method="post" action="/assets/scan/collect">
                            @template.layout.csrf()
                            <input type="hidden" id="ast-condition-hotkey" name="conditionHotkey" value="1">
                            <div class="app-field ast-step">
                                <label class="app-field__label" for="ast-collect-barcode">Scan asset tag or serial</label>
                                <input class="app-field__input ast-scan-input" id="ast-collect-barcode" name="assetBarcode"
                                       type="text" autocomplete="off" autofocus
                                       placeholder="Device-only scan for rapid collection">
                            </div>

                            <p class="app-field__label">Condition hotkey (press 1 through 6 before scanning)</p>
                            <div class="ast-hotkeys" role="group" aria-label="Return condition hotkeys">
                                <button type="button" class="app-button app-button--main" data-ast-hotkey="1" aria-pressed="true"><kbd class="b3c-kbd">1</kbd> Good</button>
                                <button type="button" class="app-button app-button--standard" data-ast-hotkey="2" aria-pressed="false"><kbd class="b3c-kbd">2</kbd> Missing charger</button>
                                <button type="button" class="app-button app-button--standard" data-ast-hotkey="3" aria-pressed="false"><kbd class="b3c-kbd">3</kbd> Cracked screen</button>
                                <button type="button" class="app-button app-button--standard" data-ast-hotkey="4" aria-pressed="false"><kbd class="b3c-kbd">4</kbd> Missing keys</button>
                                <button type="button" class="app-button app-button--standard" data-ast-hotkey="5" aria-pressed="false"><kbd class="b3c-kbd">5</kbd> Liquid damage</button>
                                <button type="button" class="app-button app-button--standard" data-ast-hotkey="6" aria-pressed="false"><kbd class="b3c-kbd">6</kbd> Hold for inspection</button>
                            </div>

                            <div class="ast-form-actions">
                                <button type="submit" class="app-button app-button--main">Record return</button>
                            </div>
                        </form>
                    @elseif ("loaner_swap".equals(mode))
                        <fieldset class="ast-step">
                            <legend class="app-field__label">Swap direction</legend>
                            <div class="app-radio-row">
                                <label class="app-check">
                                    <input class="app-check__input" type="radio" name="swapDirection" value="swap_out" checked data-ast-swap-dir="out">
                                    <span>Swap out loaner for broken device</span>
                                </label>
                                <label class="app-check">
                                    <input class="app-check__input" type="radio" name="swapDirection" value="swap_back" data-ast-swap-dir="back">
                                    <span>Swap back repaired device</span>
                                </label>
                            </div>
                        </fieldset>

                        <form id="ast-swap-form" method="post" action="/assets/scan/loaner-swap" data-ast-swap-panel="out">
                            @template.layout.csrf()
                            <div class="app-field ast-step">
                                <label class="app-field__label" for="ast-broken-barcode">1 · Scan broken primary device</label>
                                <input class="app-field__input ast-scan-input" id="ast-broken-barcode" name="brokenAssetBarcode"
                                       type="text" autocomplete="off" autofocus
                                       placeholder="Scan primary device tag or serial">
                            </div>

                            <p class="app-field__label">Damage code hotkey</p>
                            <div class="ast-hotkeys" role="group" aria-label="Swap damage hotkeys">
                                <button type="button" class="app-button app-button--main" data-ast-swap-damage="cracked_screen" aria-pressed="true"><kbd class="b3c-kbd">3</kbd> Cracked screen</button>
                                <button type="button" class="app-button app-button--standard" data-ast-swap-damage="missing_keys" aria-pressed="false"><kbd class="b3c-kbd">4</kbd> Missing keys</button>
                                <button type="button" class="app-button app-button--standard" data-ast-swap-damage="water_damage" aria-pressed="false"><kbd class="b3c-kbd">5</kbd> Liquid damage</button>
                                <button type="button" class="app-button app-button--standard" data-ast-swap-damage="other" aria-pressed="false"><kbd class="b3c-kbd">6</kbd> Other / hold</button>
                            </div>

                            <div class="app-field ast-step">
                                <label class="app-field__label" for="ast-swap-damage">Damage code</label>
                                <select class="app-field__select" id="ast-swap-damage" name="damageCode">
                                    <option value="cracked_screen">Cracked screen</option>
                                    <option value="missing_keys">Missing keys</option>
                                    <option value="water_damage">Liquid damage</option>
                                    <option value="broken_hinge">Broken hinge</option>
                                    <option value="battery_charging">Battery or charging</option>
                                    <option value="hardware_failure">Hardware failure</option>
                                    <option value="other">Other damage</option>
                                </select>
                            </div>
                            <div class="app-field ast-step">
                                <label class="app-field__label" for="ast-loaner-barcode">2 · Scan pool loaner tag</label>
                                <input class="app-field__input ast-scan-input" id="ast-loaner-barcode" name="loanerAssetBarcode"
                                       type="text" autocomplete="off"
                                       placeholder="Scan available pool loaner tag">
                            </div>
                            <div class="ast-form-actions">
                                <button type="submit" class="app-button app-button--main">Commit loaner swap</button>
                            </div>
                        </form>

                        <form id="ast-swap-back-form" method="post" action="/assets/scan/swap-back" data-ast-swap-panel="back" class="ast-disclosure">
                            @template.layout.csrf()
                            <p class="ast-swap-prompt">Swap back: return temporary pool loaner to stock and re-issue repaired primary device in one atomic transaction.</p>
                            <div class="app-field ast-step">
                                <label class="app-field__label" for="ast-sb-primary">1 · Scan repaired primary device</label>
                                <input class="app-field__input ast-scan-input" id="ast-sb-primary" name="primaryAssetBarcode"
                                       type="text" autocomplete="off"
                                       placeholder="Scan repaired device tag or serial">
                            </div>
                            <div class="app-field ast-step">
                                <label class="app-field__label" for="ast-sb-loaner">2 · Scan returning swap loaner</label>
                                <input class="app-field__input ast-scan-input" id="ast-sb-loaner" name="loanerAssetBarcode"
                                       type="text" autocomplete="off"
                                       placeholder="Scan returning loaner tag">
                            </div>
                            <div class="app-field ast-step">
                                <label class="app-field__label" for="ast-sb-notes">Resolution notes (optional)</label>
                                <input class="app-field__input" id="ast-sb-notes" name="resolutionNotes" type="text" placeholder="Verified display and keyboard">
                            </div>
                            <div class="ast-form-actions">
                                <button type="submit" class="app-button app-button--main">Complete swap-back</button>
                            </div>
                        </form>
                    @else
                        <form id="ast-audit-form" method="post" action="/assets/scan/audit">
                            @template.layout.csrf()
                            <div class="ast-form-grid">
                                <div class="app-field">
                                    <label class="app-field__label" for="ast-audit-school">Building</label>
                                    <select class="app-field__select" id="ast-audit-school" name="schoolId">
                                        @for (var sc : schools)
                                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.equals(sc.id())}">${sc.name()}</option>
                                        @endfor
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="ast-audit-location">Storage location</label>
                                    <input class="app-field__input" id="ast-audit-location" name="storageLocation" type="text" placeholder="Cart 4B or Media Center Vault">
                                </div>
                                <div class="app-field ast-form-grid__full">
                                    <label class="app-field__label" for="ast-audit-barcode">Scan asset tag or serial</label>
                                    <input class="app-field__input ast-scan-input" id="ast-audit-barcode" name="assetBarcode"
                                           type="text" autocomplete="off" autofocus
                                           placeholder="Scan each shelf item to verify location">
                                </div>
                                <div class="ast-form-actions">
                                    <button type="submit" class="app-button app-button--main">Verify item</button>
                                </div>
                            </div>
                        </form>
                    @endif

                    <details class="ast-disclosure">
                        <summary>Start a new distribution or collection session</summary>
                        <form method="post" action="/assets/scan/sessions" class="ast-form-grid">
                            @template.layout.csrf()
                            <div class="app-field">
                                <label class="app-field__label" for="ast-new-sess-school">School</label>
                                <select class="app-field__select" id="ast-new-sess-school" name="schoolId" required>
                                    @for (var sc : schools)
                                        <option value="${sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="ast-new-sess-kind">Session kind</label>
                                <select class="app-field__select" id="ast-new-sess-kind" name="sessionKind">
                                    <option value="distribution">August distribution</option>
                                    <option value="collection">June collection</option>
                                    <option value="inventory_audit">Inventory audit</option>
                                </select>
                            </div>
                            <div class="app-field ast-form-grid__full">
                                <label class="app-field__label" for="ast-new-sess-title">Title</label>
                                <input class="app-field__input" id="ast-new-sess-title" name="title" type="text" required placeholder="Fall 2026 distribution">
                            </div>
                            <div class="ast-form-actions">
                                <button type="submit" class="app-button app-button--standard">Create session</button>
                            </div>
                        </form>
                    </details>
                </section>

                <aside class="b3c-box" aria-label="Recent scans">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Recent scans</h2>
                        <span class="b3c-box__meta">Today</span>
                    </div>

                    <dl class="b3c-figures" aria-label="Session tally">
                        <div>
                            <dt>Checked out</dt>
                            <dd class="b3c-num" data-ast-tally="checked_out">${tally.checkedOut()}</dd>
                        </div>
                        <div class="ast-fig--ok">
                            <dt>Returned</dt>
                            <dd class="b3c-num" data-ast-tally="returned">${tally.returned()}</dd>
                        </div>
                        <div class="ast-fig--warn">
                            <dt>Damage flagged</dt>
                            <dd class="b3c-num" data-ast-tally="damage">${tally.damageFlagged()}</dd>
                        </div>
                        <div class="ast-fig--danger">
                            <dt>Errors</dt>
                            <dd class="b3c-num" data-ast-tally="errors">0</dd>
                        </div>
                    </dl>

                    @if (recentScans.isEmpty())
                        <p class="b3c-box__empty" data-ast-recent-empty="true">No scans recorded yet today.</p>
                    @endif
                    <ol class="ast-scans" data-ast-recent-list="true">
                        @for (var scan : recentScans)
                            <li>
                                <div class="ast-scans__head">
                                    <span class="b3c-num">${scan.occurredAt() != null ? scan.occurredAt().toString().substring(11, 19) : ""}</span>
                                    <strong class="b3c-num">${scan.assetTag()}</strong>
                                    @if (scan.borrowerName() != null && !scan.borrowerName().isBlank())
                                        <span data-pii-blur="true">${scan.borrowerName()}</span>
                                    @endif
                                    <span class="b3c-chip ${"warn".equals(scan.tone()) ? "b3c-chip--warn" : "b3c-chip--ok"}">${scan.eventType().replace('_', ' ')}</span>
                                </div>
                                <p class="ast-scans__meta">${scan.modelDisplay()}${scan.summary() != null ? " · " + scan.summary() : ""}</p>
                            </li>
                        @endfor
                    </ol>

                    <div class="ast-box-foot">
                        <button type="button" class="app-button app-button--standard" data-ast-undo="true" disabled>
                            <kbd class="b3c-kbd">Ctrl Z</kbd> Undo last scan
                        </button>
                    </div>
                </aside>
            </div>
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/islands/assets_kiosk.js")}" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `
)
