@import org.hydrogen.domain.assets.AssetAccessService.DeskAccess
@import org.hydrogen.domain.assets.AssetModels
@import org.hydrogen.domain.assets.AssetModels.AssetDetailView
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess access
@param AssetDetailView asset
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Assets · " + asset.assetTag(),
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Assets",
    heading = asset.assetTag(),
    stepper = @`<span class="b3c-list-meta">${asset.model().displayTitle()} · <b>${asset.currentSchoolName()}</b></span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/assets/inventory">Back to inventory</a>`,
    pivots = @`@template.assets.pivots(access = access, current = "inventory")`,
    main = @`
        <link rel="stylesheet" href="/css/assets.css">
        <div class="ast-page">
            @if (notice != null && !notice.isBlank())
                <div class="ast-banner ast-banner--ok" role="status"><p class="ast-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="ast-banner ast-banner--danger" role="alert"><p class="ast-banner__title">${error}</p></div>
            @endif

            <div class="b3c-cols">
                <div class="ast-page">
                    <section class="b3c-box" aria-labelledby="ast-identity-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ast-identity-title">Identity</h2>
                            <span class="b3c-chip ${"in_stock".equals(asset.lifecycleState()) ? "b3c-chip--ok" : ("in_repair".equals(asset.lifecycleState()) ? "b3c-chip--warn" : (("lost".equals(asset.lifecycleState()) || "stolen".equals(asset.lifecycleState())) ? "b3c-chip--alert" : "b3c-chip--info"))}">${AssetModels.stateLabel(asset.lifecycleState())}</span>
                        </div>
                        <dl class="ast-dl">
                            <div><dt>Asset tag</dt><dd class="b3c-num">${asset.assetTag()}</dd></div>
                            <div><dt>Serial number</dt><dd class="b3c-num">${asset.serialNumber() != null ? asset.serialNumber() : "-"}</dd></div>
                            <div><dt>Model</dt><dd>${asset.model().displayTitle()}</dd></div>
                            <div><dt>Category</dt><dd>${AssetModels.categoryLabel(asset.category())}</dd></div>
                            <div><dt>Home school</dt><dd>${asset.homeSchoolName()}</dd></div>
                            <div><dt>Current school</dt><dd>${asset.currentSchoolName()}</dd></div>
                            <div><dt>Purchased</dt><dd class="b3c-num">${asset.purchasedOn() != null ? asset.purchasedOn().toString() : "-"}</dd></div>
                            <div><dt>Warranty expires</dt><dd class="b3c-num">${asset.warrantyExpiresOn() != null ? asset.warrantyExpiresOn().toString() : "-"}</dd></div>
                            <div><dt>Funding source</dt><dd>${asset.fundingSource() != null ? asset.fundingSource() : "-"}</dd></div>
                            <div><dt>Condition</dt><dd>${asset.conditionGrade()}</dd></div>
                            <div><dt>Storage location</dt><dd>${asset.storageLocation() != null ? asset.storageLocation() : "-"}</dd></div>
                            <div><dt>Replacement value</dt><dd class="b3c-num">${AssetModels.formatCents(asset.model().defaultReplacementCostCents())}</dd></div>
                        </dl>
                    </section>

                    <section class="b3c-box" aria-labelledby="ast-custody-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ast-custody-title">Chain of custody</h2>
                            <span class="b3c-box__meta">Append-only ledger</span>
                        </div>
                        @if (asset.custodyEvents().isEmpty())
                            <p class="b3c-box__empty">No custody events recorded.</p>
                        @else
                            <ol class="ast-timeline">
                                @for (var ev : asset.custodyEvents())
                                    <li>
                                        <div class="ast-timeline__head">
                                            <strong>${ev.eventType().replace('_', ' ')}</strong>
                                            <span class="b3c-num b3c-quiet">${ev.occurredAt() != null ? ev.occurredAt().toString().substring(0, 19).replace('T', ' ') + " UTC" : ""}</span>
                                        </div>
                                        <p class="ast-timeline__detail">
                                            ${ev.summary() != null ? ev.summary() : ""}
                                            @if (ev.actorDisplayName() != null)
                                                 · ${ev.actorDisplayName()}
                                            @endif
                                        </p>
                                    </li>
                                @endfor
                            </ol>
                        @endif
                    </section>
                </div>

                <aside class="ast-page">
                    <section class="b3c-box" aria-labelledby="ast-current-custody-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ast-current-custody-title">Current custody</h2>
                        </div>
                        @if (asset.activeAssignment() == null)
                            <p class="b3c-box__empty">Not currently checked out.</p>
                            @if ("lost".equals(asset.lifecycleState()) || "stolen".equals(asset.lifecycleState()))
                                @if (access.canMdmDeviceActions() || access.canManageCatalog())
                                    <form method="post" action="/assets/items/${asset.id()}/recover" class="ast-box-foot">
                                        @template.layout.csrf()
                                        <button type="submit" class="app-button app-button--main">Mark recovered</button>
                                    </form>
                                @endif
                            @endif
                        @else
                            !{var cur = asset.activeAssignment();}
                            <dl class="ast-dl">
                                <div>
                                    <dt>Borrower</dt>
                                    <dd><span data-pii-blur="true">${cur.studentDisplayName() != null ? cur.studentDisplayName() : "Staff borrower"}</span></dd>
                                </div>
                                <div>
                                    <dt>Student ID</dt>
                                    <dd class="b3c-num"><span data-pii-blur="true">${cur.studentSisId() != null ? cur.studentSisId() : "-"}</span></dd>
                                </div>
                                <div>
                                    <dt>Checked out</dt>
                                    <dd class="b3c-num">${cur.checkedOutAt() != null ? cur.checkedOutAt().toString().substring(0, 10) : "-"}</dd>
                                </div>
                                <div>
                                    <dt>Due date</dt>
                                    <dd class="b3c-num">${cur.dueOn() != null ? cur.dueOn().toString() : "End of year"}</dd>
                                </div>
                                <div>
                                    <dt>Accessories</dt>
                                    <dd>${cur.chargerIssued() ? "Charger" : "No charger"}${cur.caseIssued() ? " · Case" : ""}</dd>
                                </div>
                                <div>
                                    <dt>Kind</dt>
                                    <dd>${AssetModels.assignmentKindLabel(cur.assignmentKind())}</dd>
                                </div>
                            </dl>
                            <div class="ast-box-foot">
                                @if (access.canKioskScan())
                                    <form method="post" action="/assets/items/${asset.id()}/return" class="ast-inline-form">
                                        @template.layout.csrf()
                                        <input type="hidden" name="assetTag" value="${asset.assetTag()}">
                                        <input type="hidden" name="conditionHotkey" value="1">
                                        <button type="submit" class="app-button app-button--main">Return</button>
                                    </form>
                                    <a class="app-button app-button--standard" href="/assets/scan?mode=loaner_swap">Open repair</a>
                                @endif
                                <a class="app-button app-button--text" href="/assets/assignments/${cur.assignmentId()}/receipt/pdf">Print receipt (PDF)</a>
                            </div>
                        @endif
                    </section>

                    @if (access.canMdmDeviceActions() && !"lost".equals(asset.lifecycleState()) && !"stolen".equals(asset.lifecycleState()))
                        <section class="b3c-box" aria-label="Lost or stolen actions">
                            <details>
                                <summary>Mark lost or stolen</summary>
                                <form method="post" action="/assets/items/${asset.id()}/lost-stolen" class="ast-page">
                                    @template.layout.csrf()
                                    <div class="app-field">
                                        <label class="app-field__label" for="lost-state">Reason</label>
                                        <select class="app-field__select" id="lost-state" name="targetState">
                                            <option value="lost">Lost</option>
                                            <option value="stolen">Stolen</option>
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="lost-police">Police report number</label>
                                        <input class="app-field__input" id="lost-police" name="policeReportNumber" type="text">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="lost-note">Notes</label>
                                        <input class="app-field__input" id="lost-note" name="note" type="text">
                                    </div>
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" name="requestMdmDisable" value="true">
                                        <span>Emit remote-disable webhook (device IDs only)</span>
                                    </label>
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" name="confirmed" value="true" required>
                                        <span>I confirm this device is lost or stolen</span>
                                    </label>
                                    <div>
                                        <button type="submit" class="app-button app-button--danger">Mark lost or stolen</button>
                                    </div>
                                </form>
                            </details>
                        </section>
                    @endif
                </aside>
            </div>
        </div>
    `
)
