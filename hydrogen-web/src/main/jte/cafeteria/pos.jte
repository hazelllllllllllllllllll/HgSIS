@import java.util.List
@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.HomeroomOption
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.OpenShiftView
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.PosMenuItem
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.PosStudentCard
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param List<SchoolOption> visibleSchools
@param long activeSchoolId
@param String mealPeriod
@param OpenShiftView openShift = null
@param String searchQuery = ""
@param List<PosStudentCard> matches
@param PosStudentCard activeStudent = null
@param List<PosMenuItem> menuItems
@param List<HomeroomOption> homerooms
@param Long selectedHomeroomId = null
@param List<PosStudentCard> homeroomRoster
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Serving line POS",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Serving line POS",
    focusMode = true,
    stepper = @`
        <span class="b3c-list-meta">
            <b>${schoolName}</b> · ${"breakfast".equals(mealPeriod) ? "Breakfast" : "Lunch"}
            @if (openShift != null)
                · ${openShift.terminalLabel()}
            @else
                · No open shift
            @endif
            · <span class="b3c-chip" data-caf-sync-pill>Online · <span class="b3c-num" data-caf-queued-count>0</span> queued</span>
        </span>
    `,
    headerActions = @`
        @if (openShift != null)
            <a class="app-button app-button--standard" href="/cafeteria/shifts">Close shift</a>
        @endif
    `,
    pivots = @`
        @template.cafeteria.subnav(
            current = "pos",
            section = "pivots",
            posEnabled = deskAccess.posEnabled(),
            canOperatePos = deskAccess.canOperatePos(),
            canAccounts = deskAccess.canViewAccounts(),
            canVoidAdjust = deskAccess.canVoidAdjust(),
            canMenus = deskAccess.canManageMenus(),
            canViewTier3 = deskAccess.canViewEligibilityConfidential(),
            canManageTier3 = deskAccess.canManageEligibility(),
            canCep = deskAccess.canCepAudit(),
            canClaims = deskAccess.canClaimsAndGl(),
            canSettings = deskAccess.canManageSettings())
    `,
    extraCss = "/css/cafeteria.css",
    main = @`
        <div class="caf-page caf-touch"
             data-caf-pos-root
             data-caf-school-id="${activeSchoolId}"
             data-caf-shift-id="${openShift != null ? openShift.shiftId() : 0}"
             data-caf-meal-period="${mealPeriod}">

            <div class="caf-banner caf-banner--warn" role="status" data-caf-offline-banner hidden>
                <div>
                    <p class="caf-banner__title">@template.layout.icon(name = "cloud_off")Offline mode · sales saved on this device</p>
                    <p class="caf-banner__text" data-caf-offline-text>Sales queued locally and syncing automatically when connection returns</p>
                </div>
                <button type="button" class="app-button app-button--standard" data-caf-sync-now>@template.layout.icon(name = "sync")Sync now</button>
            </div>

            <div class="caf-banner caf-banner--danger" role="alert" data-caf-reauth-banner hidden>
                <div>
                    <p class="caf-banner__title">Sign in again to flush queued sales</p>
                    <p class="caf-banner__text">Your queued sales remain safely stored on this device</p>
                </div>
                <a class="app-button app-button--standard" href="/sign-in">Reconnect session</a>
            </div>

            @if (notice != null && !notice.isBlank())
                <div class="caf-banner caf-banner--ok" role="status"><p class="caf-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="caf-banner caf-banner--danger" role="alert"><p class="caf-banner__title">${error}</p></div>
            @endif

            @if (openShift == null)
                <section class="b3c-box" aria-labelledby="open-shift-heading">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="open-shift-heading">Open serving-line shift</h2>
                        <span class="b3c-box__meta">Required before ringing meals</span>
                    </div>
                    <form method="post" action="/cafeteria/shifts/open" class="caf-form-grid">
                        @template.layout.csrf()
                        <input type="hidden" name="returnTo" value="pos">
                        <div class="app-field">
                            <label class="app-field__label" for="pos-open-school">School</label>
                            <select class="app-field__select" id="pos-open-school" name="schoolId">
                                @for (var sc : visibleSchools)
                                    <option value="${sc.id()}" selected="${sc.id() == activeSchoolId}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pos-open-terminal">Line or terminal label</label>
                            <input class="app-field__input" id="pos-open-terminal" name="terminalLabel" type="text" value="Line 1" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pos-open-period">Meal period</label>
                            <select class="app-field__select" id="pos-open-period" name="mealPeriod">
                                <option value="breakfast" selected="${"breakfast".equals(mealPeriod)}">Breakfast</option>
                                <option value="lunch" selected="${!"breakfast".equals(mealPeriod)}">Lunch</option>
                                <option value="all_day">All day</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pos-open-float">Opening cash float ($)</label>
                            <input class="app-field__input b3c-num" id="pos-open-float" name="openingFloatDollars" type="text" inputmode="decimal" value="50.00" required>
                        </div>
                        <div class="caf-form-actions caf-form-grid__full">
                            <button type="submit" class="app-button app-button--main">Open shift and start serving</button>
                        </div>
                    </form>
                </section>
            @endif

            <div class="caf-pos">
                <section class="b3c-box" aria-labelledby="pos-lookup-heading">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="pos-lookup-heading">Lookup and menu</h2>
                        <div class="caf-chip-row">
                            <a class="app-button ${"breakfast".equals(mealPeriod) ? "app-button--main" : "app-button--standard"}" href="/cafeteria/pos?schoolId=${activeSchoolId}&amp;mealPeriod=breakfast">Breakfast</a>
                            <a class="app-button ${!"breakfast".equals(mealPeriod) ? "app-button--main" : "app-button--standard"}" href="/cafeteria/pos?schoolId=${activeSchoolId}&amp;mealPeriod=lunch">Lunch</a>
                        </div>
                    </div>

                    <form method="get" action="/cafeteria/pos" class="caf-lookup" data-caf-lookup-form>
                        <input type="hidden" name="schoolId" value="${activeSchoolId}">
                        <input type="hidden" name="mealPeriod" value="${mealPeriod}">
                        <div class="app-field">
                            <label class="app-field__label" for="caf-scan-input">Badge barcode, lunch PIN, or student name</label>
                            <div class="caf-lookup__row">
                                <input id="caf-scan-input"
                                       class="app-field__input caf-scan-input"
                                       name="q"
                                       type="search"
                                       value="${searchQuery}"
                                       placeholder="Scan badge, enter PIN, or type name"
                                       autocomplete="off"
                                       data-pii-blur="true"
                                       data-caf-scan-input>
                                <button type="submit" class="app-button app-button--main caf-touch-btn">@template.layout.icon(name = "search")Find</button>
                            </div>
                        </div>
                    </form>

                    <div class="caf-subnav" role="tablist" aria-label="Register input mode">
                        <button type="button" class="app-button app-button--main" data-caf-mode-tab="menu" aria-pressed="true">Menu grid</button>
                        <button type="button" class="app-button app-button--standard" data-caf-mode-tab="keypad" aria-pressed="false">PIN pad</button>
                        <button type="button" class="app-button app-button--standard" data-caf-mode-tab="homeroom" aria-pressed="false">Homeroom grid</button>
                    </div>

                    @if (matches.size() > 1)
                        <div class="caf-menu-group" aria-label="Matching students">
                            <p class="caf-menu-group__title">Matching students</p>
                            <div class="caf-roster-grid">
                                @for (var st : matches)
                                    <a class="caf-roster-tile" href="/cafeteria/pos?schoolId=${activeSchoolId}&amp;mealPeriod=${mealPeriod}&amp;studentId=${st.studentId()}">
                                        <span class="caf-monogram">${st.initials()}</span>
                                        <span>
                                            <strong data-pii-blur="true">${st.displayName()}</strong><br>
                                            <span class="b3c-quiet">Grade ${st.gradeLevel()} · <span class="b3c-num" data-pii-blur="true">${st.sisId()}</span></span>
                                        </span>
                                    </a>
                                @endfor
                            </div>
                        </div>
                    @endif

                    <div data-caf-panel="menu">
                        <div class="caf-menu-group">
                            <p class="caf-menu-group__title">Reimbursable meals and items</p>
                            @if (menuItems.isEmpty())
                                <p class="b3c-box__empty">No active menu items configured for this meal period.</p>
                            @else
                                <div class="caf-menu-grid" data-caf-menu-grid>
                                    @for (var item : menuItems)
                                        <button type="button"
                                                class="caf-item-btn${item.allergenConflict() ? " caf-item-btn--allergen" : ""}"
                                                data-caf-add-item="${item.menuItemId()}"
                                                data-caf-item-name="${item.displayName()}"
                                                data-caf-item-price-cents="${item.reimbursable() ? 0 : item.payableCents()}"
                                                data-caf-item-reimbursable="${item.reimbursable() ? "true" : "false"}"
                                                aria-disabled="${item.allergenConflict() ? "true" : "false"}">
                                            @if (item.allergenConflict())
                                                <span class="caf-allergen-tag">Allergen</span>
                                            @endif
                                            <span class="caf-item-btn__name">${item.displayName()}</span>
                                            @if (item.reimbursable())
                                                <span class="caf-item-btn__price">Reimbursable meal</span>
                                            @else
                                                <span class="caf-item-btn__price b3c-num">${CafeteriaPhase2Models.formatUsd(item.payableCents())}</span>
                                            @endif
                                        </button>
                                    @endfor
                                </div>
                            @endif
                        </div>
                    </div>

                    <div data-caf-panel="keypad" hidden>
                        <div class="caf-keypad" role="group" aria-label="Student lunch PIN pad">
                            <button type="button" class="app-button app-button--standard b3c-num" data-caf-pin-key="1">1</button>
                            <button type="button" class="app-button app-button--standard b3c-num" data-caf-pin-key="2">2</button>
                            <button type="button" class="app-button app-button--standard b3c-num" data-caf-pin-key="3">3</button>
                            <button type="button" class="app-button app-button--standard b3c-num" data-caf-pin-key="4">4</button>
                            <button type="button" class="app-button app-button--standard b3c-num" data-caf-pin-key="5">5</button>
                            <button type="button" class="app-button app-button--standard b3c-num" data-caf-pin-key="6">6</button>
                            <button type="button" class="app-button app-button--standard b3c-num" data-caf-pin-key="7">7</button>
                            <button type="button" class="app-button app-button--standard b3c-num" data-caf-pin-key="8">8</button>
                            <button type="button" class="app-button app-button--standard b3c-num" data-caf-pin-key="9">9</button>
                            <button type="button" class="app-button app-button--standard" data-caf-pin-back aria-label="Backspace">@template.layout.icon(name = "backspace")</button>
                            <button type="button" class="app-button app-button--standard b3c-num" data-caf-pin-key="0">0</button>
                            <button type="button" class="app-button app-button--main" data-caf-pin-go>Enter</button>
                        </div>
                    </div>

                    <div data-caf-panel="homeroom" hidden>
                        @if (homerooms.isEmpty())
                            <p class="b3c-box__empty">No active homerooms found for this school.</p>
                        @else
                            <div class="caf-subnav">
                                @for (var hr : homerooms)
                                    <a class="app-button ${selectedHomeroomId != null && selectedHomeroomId == hr.sectionId() ? "app-button--main" : "app-button--standard"}"
                                       href="/cafeteria/pos?schoolId=${activeSchoolId}&amp;mealPeriod=${mealPeriod}&amp;homeroomId=${hr.sectionId()}">${hr.room()} · ${hr.teacherName()}</a>
                                @endfor
                            </div>
                            @if (!homeroomRoster.isEmpty())
                                <div class="caf-roster-grid">
                                    @for (var st : homeroomRoster)
                                        !{boolean served = "breakfast".equals(mealPeriod) ? st.servedBreakfastToday() : st.servedLunchToday();}
                                        <a class="caf-roster-tile" href="/cafeteria/pos?schoolId=${activeSchoolId}&amp;mealPeriod=${mealPeriod}&amp;studentId=${st.studentId()}">
                                            <span class="caf-monogram">${st.initials()}</span>
                                            <span>
                                                <strong data-pii-blur="true">${st.displayName()}</strong><br>
                                                @if (served)
                                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Served</span>
                                                @else
                                                    <span class="b3c-quiet">Grade ${st.gradeLevel()}</span>
                                                @endif
                                            </span>
                                        </a>
                                    @endfor
                                </div>
                            @endif
                        @endif
                    </div>
                </section>

                <section class="b3c-box" aria-labelledby="pos-student-heading" data-caf-student-pane>
                    <h2 class="visually-hidden" id="pos-student-heading">Active student and tray</h2>
                    @if (activeStudent == null)
                        <p class="b3c-box__empty" data-caf-empty-student>Scan a student badge, enter a lunch PIN, or choose a homeroom tile to begin.</p>
                    @else
                        !{boolean mealServed = "breakfast".equals(mealPeriod) ? activeStudent.servedBreakfastToday() : activeStudent.servedLunchToday();}
                        <div class="caf-student-head" data-caf-active-student="${activeStudent.studentId()}" data-caf-bystander-privacy="true" data-caf-balance-cents="${activeStudent.balanceCents()}">
                            <span class="caf-monogram">${activeStudent.initials()}</span>
                            <div class="caf-student-head__meta">
                                <p class="caf-student-head__name" data-pii-blur="true">${activeStudent.displayName()}</p>
                                <p class="b3c-quiet">
                                    Grade ${activeStudent.gradeLevel()}
                                    @if (!activeStudent.homeroomLabel().isBlank())
                                        · Room ${activeStudent.homeroomLabel()}
                                    @endif
                                    · <span class="b3c-num" data-pii-blur="true">${activeStudent.sisId()}</span>
                                </p>
                                @if (mealServed)
                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Meal served</span>
                                @else
                                    <span class="b3c-chip">Meal not claimed</span>
                                @endif
                            </div>
                            <div class="caf-student-head__bal b3c-num" data-caf-balance-display>${CafeteriaPhase2Models.formatUsd(activeStudent.balanceCents())}</div>
                        </div>

                        @if (activeStudent.severeAllergyHardStop())
                            <div class="caf-banner caf-banner--danger" role="alert" aria-live="assertive" data-caf-allergy-banner>
                                <div>
                                    <p class="caf-banner__title">@template.layout.icon(name = "warning")Allergy safety check required</p>
                                    <p class="caf-banner__text">
                                        @for (var flag : activeStudent.allergyFlags())
                                            <span>${flag.label()}</span>
                                        @endfor
                                    </p>
                                </div>
                                <button type="button" class="app-button app-button--standard caf-touch-btn" data-caf-confirm-allergy>Confirm tray checked safe</button>
                            </div>
                        @endif

                        @if (activeStudent.parentCashierNote() != null && !activeStudent.parentCashierNote().isBlank())
                            <div class="caf-note-strip">
                                <strong>Family note:</strong> ${activeStudent.parentCashierNote()}
                            </div>
                        @endif

                        <form method="post" action="/cafeteria/pos/sale" data-caf-sale-form>
                            @template.layout.csrf()
                            <input type="hidden" name="schoolId" value="${activeSchoolId}">
                            <input type="hidden" name="shiftId" value="${openShift != null ? openShift.shiftId() : 0}">
                            <input type="hidden" name="studentId" value="${activeStudent.studentId()}">
                            <input type="hidden" name="mealPeriod" value="${mealPeriod}">
                            <input type="hidden" name="clientTxnUuid" value="" data-caf-txn-uuid>

                            @if (activeStudent.severeAllergyHardStop())
                                <label class="app-check caf-allergy-check">
                                    <input class="app-check__input" type="checkbox" name="allergyConfirmed" value="true" data-caf-allergy-checkbox>
                                    <span>I confirmed this tray is safe for all active allergy alerts</span>
                                </label>
                            @endif

                            <div class="app-field">
                                <label class="app-field__label" for="pos-fallback-item">Tray item</label>
                                <select class="app-field__select" id="pos-fallback-item" name="menuItemId">
                                    @for (var item : menuItems)
                                        @if (item.reimbursable())
                                            <option value="${item.menuItemId()}">${item.displayName()}</option>
                                        @else
                                            <option value="${item.menuItemId()}">${item.displayName()} (${CafeteriaPhase2Models.formatUsd(item.payableCents())})</option>
                                        @endif
                                    @endfor
                                </select>
                            </div>

                            <ul class="caf-tray-list" data-caf-tray-list></ul>

                            <div class="caf-tray-foot">
                                <div class="caf-tray-totals">
                                    <span>Total</span>
                                    <strong class="b3c-num" data-caf-tray-total>$0.00</strong>
                                </div>
                                <div class="caf-tray-actions">
                                    <button type="submit" name="tenderType" value="account" class="app-button app-button--main" data-caf-charge-btn disabled="${openShift == null || activeStudent.severeAllergyHardStop()}">Charge account</button>
                                    <button type="submit" name="tenderType" value="cash" class="app-button app-button--standard" data-caf-cash-btn disabled="${openShift == null || activeStudent.severeAllergyHardStop()}">Cash</button>
                                </div>
                                <div class="caf-tray-secondary">
                                    <button type="button" class="app-button app-button--text" data-caf-clear-tray>Clear tray</button>
                                </div>
                            </div>
                        </form>
                    @endif
                </section>
            </div>
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/islands/cafeteria_pos.js")}" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `
)
