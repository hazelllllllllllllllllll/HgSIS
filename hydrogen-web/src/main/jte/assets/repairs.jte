@import java.util.List
@import org.hydrogen.domain.assets.AssetAccessService.DeskAccess
@import org.hydrogen.domain.assets.AssetModels
@import org.hydrogen.domain.assets.AssetPhase2Models
@import org.hydrogen.domain.assets.AssetPhase2Models.RepairQueueView
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess access
@param RepairQueueView queue
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param String bucket = "open"
@param String selectedDamageCode = ""
@param String selectedSeverity = ""
@param String query = ""
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Repairs",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Assets",
    heading = "Repairs",
    focusMode = access.reachNoneOnly(),
    stepper = @`<span class="b3c-list-meta">Repair queue · <b>${schoolName}</b> · SLA <b class="b3c-num">${queue.kpis().slaDays()}</b> days</span>`,
    headerActions = @`
        @if (access.canKioskScan())
            <a class="app-button app-button--standard" href="/assets/scan?mode=loaner_swap">Loaner-swap kiosk</a>
        @endif
        <a class="app-button app-button--main" href="#ast-open-repair">@template.layout.icon(name = "add")New repair ticket</a>
    `,
    pivots = @`@template.assets.pivots(access = access, current = "repairs")`,
    extraCss = "/css/assets.css",
    main = @`
        <div class="ast-page">
            <nav class="ast-subnav" aria-label="Repair queue views">
                <a class="app-button ${"open".equals(bucket) ? "app-button--main" : "app-button--standard"}"
                   href="/assets/repairs?bucket=open"
                   aria-current="${"open".equals(bucket) ? "page" : null}">Open</a>
                <a class="app-button ${"awaiting_parts".equals(bucket) ? "app-button--main" : "app-button--standard"}"
                   href="/assets/repairs?bucket=awaiting_parts"
                   aria-current="${"awaiting_parts".equals(bucket) ? "page" : null}">Awaiting parts</a>
                <a class="app-button ${"repaired_ready".equals(bucket) ? "app-button--main" : "app-button--standard"}"
                   href="/assets/repairs?bucket=repaired_ready"
                   aria-current="${"repaired_ready".equals(bucket) ? "page" : null}">Ready for swap-back</a>
                <a class="app-button ${"pending_assessment".equals(bucket) ? "app-button--main" : "app-button--standard"}"
                   href="/assets/repairs?bucket=pending_assessment"
                   aria-current="${"pending_assessment".equals(bucket) ? "page" : null}">Pending assessment</a>
                <a class="app-button ${"closed".equals(bucket) ? "app-button--main" : "app-button--standard"}"
                   href="/assets/repairs?bucket=closed"
                   aria-current="${"closed".equals(bucket) ? "page" : null}">Closed</a>
            </nav>

            @if (notice != null && !notice.isBlank())
                <div class="ast-banner ast-banner--ok" role="status"><p class="ast-banner__title">${notice}</p></div>
            @elseif (error != null && !error.isBlank())
                <div class="ast-banner ast-banner--danger" role="alert"><p class="ast-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Repair queue summary">
                <div>
                    <dt>Open tickets</dt>
                    <dd class="b3c-num">${queue.kpis().openTickets()}</dd>
                </div>
                <div class="${queue.kpis().pastSlaCount() > 0 ? "ast-fig--danger" : "ast-fig--ok"}">
                    <dt>Past SLA (&gt; <span class="b3c-num">${queue.kpis().slaDays()}</span>d)</dt>
                    <dd class="b3c-num">${queue.kpis().pastSlaCount()}</dd>
                </div>
                <div class="${queue.kpis().awaitingSwapBack() > 0 ? "ast-fig--warn" : "ast-fig--ok"}">
                    <dt>Awaiting swap-back</dt>
                    <dd class="b3c-num">${queue.kpis().awaitingSwapBack()}</dd>
                </div>
                <div class="ast-fig--ok">
                    <dt>Closed this month</dt>
                    <dd class="b3c-num">${queue.kpis().closedThisMonth()}</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/assets/repairs">
                <input type="hidden" name="bucket" value="${bucket}">
                <div class="app-field ast-filter-field">
                    <label class="app-field__label" for="rep-school">School</label>
                    <select class="app-field__select" id="rep-school" name="schoolId">
                        <option value="">All schools</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.equals(sc.id())}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field ast-filter-field">
                    <label class="app-field__label" for="rep-dmg">Damage code</label>
                    <select class="app-field__select" id="rep-dmg" name="damageCode">
                        <option value="">All damage codes</option>
                        <option value="cracked_screen" selected="${"cracked_screen".equals(selectedDamageCode)}">Cracked screen</option>
                        <option value="missing_keys" selected="${"missing_keys".equals(selectedDamageCode)}">Missing keys</option>
                        <option value="water_damage" selected="${"water_damage".equals(selectedDamageCode)}">Liquid damage</option>
                        <option value="broken_hinge" selected="${"broken_hinge".equals(selectedDamageCode)}">Broken hinge</option>
                        <option value="battery_charging" selected="${"battery_charging".equals(selectedDamageCode)}">Battery or charging</option>
                        <option value="missing_charger" selected="${"missing_charger".equals(selectedDamageCode)}">Missing charger</option>
                        <option value="hardware_failure" selected="${"hardware_failure".equals(selectedDamageCode)}">Hardware failure</option>
                        <option value="textbook_damage" selected="${"textbook_damage".equals(selectedDamageCode)}">Textbook damage</option>
                        <option value="other" selected="${"other".equals(selectedDamageCode)}">Other damage</option>
                    </select>
                </div>
                <div class="app-field ast-filter-field">
                    <label class="app-field__label" for="rep-sev">Severity</label>
                    <select class="app-field__select" id="rep-sev" name="severity">
                        <option value="">All severities</option>
                        <option value="minor" selected="${"minor".equals(selectedSeverity)}">Minor</option>
                        <option value="moderate" selected="${"moderate".equals(selectedSeverity)}">Moderate</option>
                        <option value="major" selected="${"major".equals(selectedSeverity)}">Major</option>
                        <option value="total_loss" selected="${"total_loss".equals(selectedSeverity)}">Total loss</option>
                    </select>
                </div>
                <div class="app-field ast-filter-field">
                    <label class="app-field__label" for="rep-q">Search ticket, tag or student</label>
                    <input class="app-field__input" id="rep-q" name="q" type="search" value="${query}" placeholder="REP-2026 or CB-04193">
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="ast-repairs-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ast-repairs-table-title">Repair tickets</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${queue.tickets().size()}</span> shown</span>
                </div>
                @if (queue.tickets().isEmpty())
                    <p class="b3c-box__empty">No repair tickets match the current view.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Repair tickets table">
                        <table class="b3c-table-wide ast-stack">
                            <caption class="b3c-sr-only">Repair tickets</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Ticket</th>
                                    <th scope="col">Device tag</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Damage code</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Opened</th>
                                    <th scope="col">Age (days)</th>
                                    <th scope="col">Swap loaner</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var t : queue.tickets())
                                    <tr>
                                        <td data-label="Ticket"><a class="b3c-num" href="/assets/repairs/${t.id()}">${t.ticketNumber()}</a></td>
                                        <td data-label="Device tag">
                                            <a class="b3c-num" href="/assets/items/${t.assetId()}">${t.assetTag()}</a>
                                            <span class="b3c-quiet">${t.modelDisplay()}</span>
                                        </td>
                                        <td data-label="Student">
                                            @if (t.studentDisplayName() != null)
                                                <span data-pii-blur="true">${t.studentDisplayName()}</span>
                                                <span class="b3c-quiet b3c-num" data-pii-blur="true">${t.studentSisId()}</span>
                                            @else
                                                <span class="b3c-quiet">Unassigned</span>
                                            @endif
                                        </td>
                                        <td data-label="Damage code">${AssetModels.damageCodeLabel(t.damageCode())}</td>
                                        <td data-label="Status">
                                            <span class="b3c-chip ${"closed".equals(t.status()) ? "b3c-chip--ok" : (("awaiting_parts".equals(t.status()) || "repaired_ready".equals(t.status())) ? "b3c-chip--warn" : (("diagnosed".equals(t.status()) || "sent_to_vendor".equals(t.status())) ? "b3c-chip--info" : ""))}">${AssetPhase2Models.repairStatusLabel(t.status())}</span>
                                        </td>
                                        <td data-label="Opened" class="b3c-num">${t.reportedAt() != null ? t.reportedAt().toString().substring(0, 10) : "-"}</td>
                                        <td data-label="Age (days)" class="b3c-table-wide__num b3c-num">
                                            ${t.ageDays()}
                                            @if (t.pastSla())
                                                <span class="b3c-chip b3c-chip--alert">Past SLA</span>
                                            @endif
                                        </td>
                                        <td data-label="Swap loaner">
                                            @if (t.swapLoanerTag() != null)
                                                <span class="b3c-chip b3c-num">${t.swapLoanerTag()}</span>
                                            @else
                                                <span class="b3c-quiet">-</span>
                                            @endif
                                        </td>
                                        <td data-label="Actions" class="b3c-table-wide__actions">
                                            <a class="app-button app-button--text" href="/assets/repairs/${t.id()}">Open</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" id="ast-open-repair" aria-labelledby="ast-open-repair-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ast-open-repair-title">Open repair ticket</h2>
                    <span class="b3c-box__meta">Moves device to in repair and logs custody event</span>
                </div>
                <form method="post" action="/assets/repairs" class="ast-form-grid">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="new-rep-tag">Asset tag or serial</label>
                        <input class="app-field__input b3c-num" id="new-rep-tag" name="assetBarcode" type="text" required placeholder="CB-04193">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="new-rep-dmg">Damage code</label>
                        <select class="app-field__select" id="new-rep-dmg" name="damageCode">
                            <option value="cracked_screen">Cracked screen</option>
                            <option value="missing_keys">Missing keys</option>
                            <option value="water_damage">Liquid damage</option>
                            <option value="broken_hinge">Broken hinge</option>
                            <option value="battery_charging">Battery or charging</option>
                            <option value="missing_charger">Missing charger</option>
                            <option value="hardware_failure">Hardware failure</option>
                            <option value="textbook_damage">Textbook damage</option>
                            <option value="other">Other damage</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="new-rep-sev">Severity</label>
                        <select class="app-field__select" id="new-rep-sev" name="severity">
                            <option value="minor">Minor</option>
                            <option value="moderate" selected>Moderate</option>
                            <option value="major">Major</option>
                            <option value="total_loss">Total loss</option>
                        </select>
                    </div>
                    <div class="app-field ast-form-grid__full">
                        <label class="app-field__label" for="new-rep-notes">Initial diagnosis notes</label>
                        <textarea class="app-field__input app-field__input--multiline" id="new-rep-notes" name="diagnosisNotes" rows="2" placeholder="Describe visible damage or hardware fault"></textarea>
                    </div>
                    <div class="ast-form-actions">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "build")Open repair ticket</button>
                    </div>
                </form>
            </section>
        </div>
    `
)
