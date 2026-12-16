@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.health.HealthPhase2Models.MedicationsDashboardView
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param MedicationsDashboardView dashboard
@param List<SchoolOption> schools
@param Long selectedSchoolId
@param boolean canManageScreenings = false
@param String notice = null
@param String error = null
!{var kpis = dashboard.kpis();}
@template.layout.b3c_shell(
    pageTitle = "School Health · Medications & MAR",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Health",
    heading = "School Health & Clinic",
    stepper = @`<span class="b3c-list-meta">Medication orders, inventory and the append-only administration record${dashboard.requireRnCosign() ? " · RN co-sign required for new orders" : ""}</span>`,
    pivots = @`@template.health.pivots(current = "medications", canViewClinicOps = true, canManageScreenings = canManageScreenings)`,
    extraCss = "/css/students.css,/css/health.css",
    main = @`
        <div class="hlth-page">
            @if (notice != null && !notice.isBlank())
                <div class="hlth-banner hlth-banner--ok" role="status"><p class="hlth-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="hlth-banner hlth-banner--danger" role="alert"><p class="hlth-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Medication metrics">
                <div>
                    <dt>Active orders</dt>
                    <dd class="b3c-num">${kpis.activeOrderCount()}</dd>
                    <dd class="hlth-fig__sub"><span class="b3c-num">${kpis.marTodayCount()}</span> MAR entries today</dd>
                </div>
                <div class="${kpis.pendingCosignCount() > 0 ? "hlth-fig--warn" : "hlth-fig--ok"}">
                    <dt>Awaiting RN co-sign</dt>
                    <dd class="b3c-num">${kpis.pendingCosignCount()}</dd>
                    <dd class="hlth-fig__sub">${dashboard.requireRnCosign() ? "Required by district setting" : "Not required"}</dd>
                </div>
                <div class="${kpis.lowStockCount() > 0 ? "hlth-fig--danger" : "hlth-fig--ok"}">
                    <dt>Low-stock lots</dt>
                    <dd class="b3c-num">${kpis.lowStockCount()}</dd>
                    <dd class="hlth-fig__sub">At or below threshold</dd>
                </div>
                <div class="${kpis.expiringLotCount() > 0 ? "hlth-fig--warn" : "hlth-fig--ok"}">
                    <dt>Lots expiring in 30 days</dt>
                    <dd class="b3c-num">${kpis.expiringLotCount()}</dd>
                    <dd class="hlth-fig__sub">Includes lots already expired</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/health/medications">
                <div class="app-field hlth-filter-field">
                    <label class="app-field__label" for="med-school">Building</label>
                    <select class="app-field__select" id="med-school" name="schoolId">
                        <option value="">All assigned buildings</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <span class="hlth-filter-note">${dashboard.controlledWitnessRequired() ? "Controlled doses need a second MAR-authorized witness." : "Controlled-dose witness is optional."}</span>
            </form>

            @if (!dashboard.inventoryAlerts().isEmpty())
                <div class="hlth-banner hlth-banner--warn" role="status">
                    <div>
                        <p class="hlth-banner__title">${dashboard.inventoryAlerts().size()} inventory lot(s) are low, expiring, or expired</p>
                        <p class="hlth-banner__text">Review the lots flagged in the inventory table below.</p>
                    </div>
                </div>
            @endif

            @if (!dashboard.pendingCosignOrders().isEmpty())
                <section class="b3c-box b3c-box--flush" aria-labelledby="med-pending-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="med-pending-title">Orders awaiting RN co-sign</h2>
                        <span class="b3c-box__meta b3c-num">${dashboard.pendingCosignOrders().size()} order(s)</span>
                    </div>
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Orders awaiting RN co-sign">
                        <table class="b3c-table-wide hlth-stack">
                            <caption class="b3c-sr-only">Medication orders awaiting RN co-sign</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Order</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Medication</th>
                                    <th scope="col">Schedule</th>
                                    <th scope="col" class="b3c-table-wide__actions">Co-sign</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var o : dashboard.pendingCosignOrders())
                                    <tr>
                                        <td class="b3c-num" data-label="Order">#${o.orderId()}</td>
                                        <td class="admin-list__name" data-label="Student"><a href="/students/${o.studentId()}/health" data-pii-blur="true">${o.studentDisplayName()}</a></td>
                                        <td data-label="Medication">${o.medicationName()} · ${o.dosageText()}
                                            @if (o.controlled())
                                                <span class="b3c-chip b3c-chip--alert">Controlled</span>
                                            @endif
                                        </td>
                                        <td data-label="Schedule">${o.scheduleType().replace("_", " ")} · ${o.route().replace("_", " ")}</td>
                                        <td class="b3c-table-wide__actions" data-label="Co-sign">
                                            @if (dashboard.canCosign())
                                                <form class="hlth-inline-form" method="post" action="/health/medications/orders/${o.orderId()}/cosign">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--main">RN co-sign</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">Waiting for an RN</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="med-active-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="med-active-title">Active medication orders</h2>
                    <span class="b3c-box__meta b3c-num">${dashboard.activeOrders().size()} order(s)</span>
                </div>
                @if (dashboard.activeOrders().isEmpty())
                    <p class="b3c-box__empty">No active medication orders.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Active medication orders">
                        <table class="b3c-table-wide hlth-stack">
                            <caption class="b3c-sr-only">Active medication orders</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Order</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Medication</th>
                                    <th scope="col">Schedule</th>
                                    <th scope="col">Dates</th>
                                    <th scope="col">Prescriber</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var o : dashboard.activeOrders())
                                    <tr>
                                        <td class="b3c-num" data-label="Order">#${o.orderId()}</td>
                                        <td class="admin-list__name" data-label="Student">
                                            <a href="/students/${o.studentId()}/health" data-pii-blur="true">${o.studentDisplayName()}</a>
                                            <div class="b3c-quiet"><span class="b3c-num" data-pii-blur="true">${o.studentSisId()}</span> · ${o.schoolName()}</div>
                                        </td>
                                        <td data-label="Medication">${o.medicationName()} · ${o.dosageText()}
                                            @if (o.controlled())
                                                <span class="b3c-chip b3c-chip--alert">Controlled</span>
                                            @endif
                                        </td>
                                        <td data-label="Schedule">
                                            ${o.scheduleType().replace("_", " ")} · ${o.route().replace("_", " ")}
                                            @if (o.prnIndication() != null)
                                                <div class="b3c-quiet">${o.prnIndication()}</div>
                                            @endif
                                        </td>
                                        <td class="b3c-num" data-label="Dates">${o.startsOn() == null ? "—" : o.startsOn().toString()} to ${o.expiresOn() == null ? "open" : o.expiresOn().toString()}</td>
                                        <td data-label="Prescriber">${o.prescriberName() == null ? "—" : o.prescriberName()}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (dashboard.canManageOrders())
                <section class="b3c-box" aria-labelledby="med-new-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="med-new-title">New medication order</h2>
                    </div>
                    <form class="hlth-form-grid" method="post" action="/health/medications/orders">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="mo-sis">Student ID</label>
                            <input class="app-field__input" id="mo-sis" type="text" name="sisId" maxlength="64" required autocomplete="off">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mo-name">Medication</label>
                            <input class="app-field__input" id="mo-name" type="text" name="medicationName" maxlength="200" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mo-dose">Dosage</label>
                            <input class="app-field__input" id="mo-dose" type="text" name="dosageText" maxlength="100" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mo-route">Route</label>
                            <select class="app-field__select" id="mo-route" name="route" required>
                                <option value="oral">Oral</option>
                                <option value="inhaled">Inhaled</option>
                                <option value="injected_auto">Auto-injector</option>
                                <option value="topical">Topical</option>
                                <option value="other">Other</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mo-type">Schedule type</label>
                            <select class="app-field__select" id="mo-type" name="scheduleType" required>
                                <option value="scheduled">Scheduled</option>
                                <option value="prn">As needed (PRN)</option>
                                <option value="emergency_rescue">Emergency rescue</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mo-times">Scheduled times (comma separated)</label>
                            <input class="app-field__input" id="mo-times" type="text" name="scheduleTimes" placeholder="08:30, 12:15" maxlength="500">
                        </div>
                        <div class="app-field hlth-form-grid__full">
                            <label class="app-field__label" for="mo-prn">PRN indication</label>
                            <input class="app-field__input" id="mo-prn" type="text" name="prnIndication" maxlength="300">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mo-prescriber">Prescriber</label>
                            <input class="app-field__input" id="mo-prescriber" type="text" name="prescriberName" maxlength="200">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mo-consent">Parent consent on</label>
                            <input class="app-field__input b3c-num" id="mo-consent" type="date" name="parentConsentOn">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mo-start">Starts on</label>
                            <input class="app-field__input b3c-num" id="mo-start" type="date" name="startsOn">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mo-end">Expires on</label>
                            <input class="app-field__input b3c-num" id="mo-end" type="date" name="expiresOn">
                        </div>
                        <div class="hlth-form-grid__full hlth-check-group">
                            <label class="app-check" for="mo-ctrl">
                                <input class="app-check__input" id="mo-ctrl" type="checkbox" name="controlled" value="true">
                                <span>Controlled substance</span>
                            </label>
                            <label class="app-check" for="mo-self">
                                <input class="app-check__input" id="mo-self" type="checkbox" name="selfCarryAuthorized" value="true">
                                <span>Self-carry authorized</span>
                            </label>
                            <label class="app-check" for="mo-emerg">
                                <input class="app-check__input" id="mo-emerg" type="checkbox" name="emergencyOverrideAllowed" value="true">
                                <span>Emergency override allowed</span>
                            </label>
                        </div>
                        <div class="hlth-form-actions">
                            <button type="submit" class="app-button app-button--main">Save order</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="med-inv-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="med-inv-title">Medication inventory</h2>
                    <span class="b3c-box__meta b3c-num">${dashboard.inventory().size()} lot(s)</span>
                </div>
                @if (dashboard.inventory().isEmpty())
                    <p class="b3c-box__empty">No medication inventory has been received.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Medication inventory">
                        <table class="b3c-table-wide hlth-stack">
                            <caption class="b3c-sr-only">Medication inventory lots</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Lot</th>
                                    <th scope="col">Medication</th>
                                    <th scope="col">On hand</th>
                                    <th scope="col">Expires</th>
                                    <th scope="col">Storage</th>
                                    <th scope="col">Status</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var l : dashboard.inventory())
                                    <tr>
                                        <td class="b3c-num" data-label="Lot">#${l.inventoryId()}${l.lotNumber() == null ? "" : " · " + l.lotNumber()}</td>
                                        <td data-label="Medication">${l.medicationName()}
                                            @if (l.controlled())
                                                <span class="b3c-chip b3c-chip--alert">Controlled</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num" data-label="On hand">${l.quantityLabel()}</td>
                                        <td class="b3c-num" data-label="Expires">${l.expiresOn().toString()}</td>
                                        <td data-label="Storage">${l.storageLocation()} · ${l.schoolName()}</td>
                                        <td data-label="Status">
                                            @if (l.lowStock())
                                                <span class="b3c-chip b3c-chip--alert">Low stock</span>
                                            @endif
                                            @if (l.expiringSoon())
                                                <span class="b3c-chip b3c-chip--warn">Expiring</span>
                                            @endif
                                            @if (!l.lowStock() && !l.expiringSoon())
                                                <span class="b3c-chip b3c-chip--ok">OK</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (dashboard.canAdminister())
                <section class="b3c-box" aria-labelledby="med-recv-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="med-recv-title">Receive inventory</h2>
                        <span class="b3c-box__meta">Creates a new lot, or adds to an existing lot, and logs it in the ledger</span>
                    </div>
                    <form class="hlth-form-grid" method="post" action="/health/medications/inventory">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="inv-school">Building</label>
                            <select class="app-field__select" id="inv-school" name="schoolId" required>
                                @for (var sc : schools)
                                    <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="inv-existing">Add to existing lot</label>
                            <select class="app-field__select" id="inv-existing" name="existingInventoryId">
                                <option value="">New lot</option>
                                @for (var l : dashboard.inventory())
                                    <option value="${l.inventoryId()}">Lot #${l.inventoryId()} · ${l.medicationName()} · ${l.quantityLabel()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="inv-name">Medication (new lot)</label>
                            <input class="app-field__input" id="inv-name" type="text" name="medicationName" maxlength="200">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="inv-lot">Lot number</label>
                            <input class="app-field__input" id="inv-lot" type="text" name="lotNumber" maxlength="64">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="inv-exp">Expires on (new lot)</label>
                            <input class="app-field__input b3c-num" id="inv-exp" type="date" name="expiresOn">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="inv-store">Storage location (new lot)</label>
                            <input class="app-field__input" id="inv-store" type="text" name="storageLocation" maxlength="120">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="inv-unit">Unit (new lot)</label>
                            <input class="app-field__input" id="inv-unit" type="text" name="unitLabel" placeholder="tablet" maxlength="32">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="inv-qty">Quantity received</label>
                            <input class="app-field__input b3c-num" id="inv-qty" type="number" name="quantity" step="0.01" min="0.01" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="inv-low">Low-stock threshold</label>
                            <input class="app-field__input b3c-num" id="inv-low" type="number" name="lowStockThreshold" step="0.01" min="0">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="inv-order">Reserve for order #</label>
                            <input class="app-field__input b3c-num" id="inv-order" type="number" name="medicationOrderId" min="1">
                        </div>
                        <div class="hlth-form-grid__full hlth-check-group">
                            <label class="app-check" for="inv-ctrl">
                                <input class="app-check__input" id="inv-ctrl" type="checkbox" name="controlled" value="true">
                                <span>Controlled substance</span>
                            </label>
                        </div>
                        <div class="hlth-form-actions">
                            <button type="submit" class="app-button app-button--main">Receive</button>
                        </div>
                    </form>
                </section>

                <section class="b3c-box" aria-labelledby="med-mar-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="med-mar-title">Record administration</h2>
                        <span class="b3c-box__meta">Entries are permanent; corrections are added as amendments</span>
                    </div>
                    <form class="hlth-form-grid" method="post" action="/health/medications/mar">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="mar-order">Medication order</label>
                            <select class="app-field__select" id="mar-order" name="orderId" required>
                                @for (var o : dashboard.activeOrders())
                                    <option value="${o.orderId()}">Order #${o.orderId()} · ${o.medicationName()} · ${o.dosageText()}${o.controlled() ? " · controlled" : ""}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mar-lot">Inventory lot</label>
                            <select class="app-field__select" id="mar-lot" name="inventoryId">
                                <option value="">No inventory lot</option>
                                @for (var l : dashboard.inventory())
                                    <option value="${l.inventoryId()}">Lot #${l.inventoryId()} · ${l.medicationName()} · ${l.quantityLabel()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mar-outcome">Outcome</label>
                            <select class="app-field__select" id="mar-outcome" name="outcome" required>
                                <option value="given">Given</option>
                                <option value="refused">Refused</option>
                                <option value="absent">Absent</option>
                                <option value="held">Held</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mar-dose">Dose quantity</label>
                            <input class="app-field__input b3c-num" id="mar-dose" type="number" name="doseQuantity" step="0.01" min="0">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mar-witness">Witness user ID (controlled doses)</label>
                            <input class="app-field__input b3c-num" id="mar-witness" type="number" name="witnessUserId" min="1">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mar-notes">Notes</label>
                            <input class="app-field__input" id="mar-notes" type="text" name="notes" maxlength="500">
                        </div>
                        <div class="hlth-form-actions">
                            <button type="submit" class="app-button app-button--main">Record administration</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="med-mar-log-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="med-mar-log-title">Recent administration record</h2>
                    <span class="b3c-box__meta b3c-num">${dashboard.recentMar().size()} latest entries</span>
                </div>
                @if (dashboard.recentMar().isEmpty())
                    <p class="b3c-box__empty">No medication administrations have been recorded.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Recent medication administrations">
                        <table class="b3c-table-wide hlth-stack${dashboard.canAdminister() ? " b3c-table--paired" : ""}">
                            <caption class="b3c-sr-only">Recent medication administration record</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Entry</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Medication</th>
                                    <th scope="col">When</th>
                                    <th scope="col">Outcome</th>
                                    <th scope="col">By</th>
                                    <th scope="col" class="b3c-table-wide__actions">Amend</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var m : dashboard.recentMar())
                                    !{String rowKey = "mar-amend-" + m.marId();}
                                    <tr class="${dashboard.canAdminister() ? "b3c-inline-row" : ""}" data-inline-row="${dashboard.canAdminister() ? rowKey : null}">
                                        <td class="b3c-num" data-label="Entry">#${m.marId()}
                                            @if (m.isAmendment())
                                                <div class="b3c-quiet">amends #${m.amendmentOfId()}</div>
                                            @endif
                                            @if (m.amended())
                                                <div class="b3c-quiet">amended</div>
                                            @endif
                                        </td>
                                        <td class="admin-list__name" data-label="Student"><span data-pii-blur="true">${m.studentDisplayName()}</span></td>
                                        <td data-label="Medication">${m.medicationName()}${m.doseQuantity() == null ? "" : " · " + m.doseQuantity().stripTrailingZeros().toPlainString()}
                                            @if (m.controlled())
                                                <span class="b3c-chip b3c-chip--alert">Controlled</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num" data-label="When">${m.administeredLabel()}</td>
                                        <td data-label="Outcome">
                                            <span class="b3c-chip">${m.outcome().replace("_", " ")}</span>
                                            @if (m.notes() != null)
                                                <div class="b3c-quiet" data-pii-blur="true">${m.notes()}</div>
                                            @endif
                                        </td>
                                        <td data-label="By">${m.administeredByName()}${m.witnessUserId() == null ? "" : " · witnessed"}</td>
                                        <td class="b3c-table-wide__actions" data-label="Amend">
                                            @if (dashboard.canAdminister())
                                                <span class="b3c-inline-actions">
                                                    <button type="button" class="app-button app-button--text" data-inline-edit-toggle="${rowKey}" aria-expanded="false" aria-controls="mar-panel-${m.marId()}">@template.layout.icon(name = "edit")Amend</button>
                                                </span>
                                            @endif
                                        </td>
                                    </tr>
                                    @if (dashboard.canAdminister())
                                        <tr id="mar-panel-${m.marId()}" class="b3c-inline-panel" data-inline-panel="${rowKey}" data-inline-owner="${rowKey}" hidden>
                                            <td colspan="7">
                                                <div class="b3c-inline-panel__wrap">
                                                    <div class="b3c-inline-panel__head">
                                                        <span class="b3c-inline-panel__title">Amend MAR entry #${m.marId()} · ${m.medicationName()}</span>
                                                        <span class="b3c-inline-panel__meta">Original entry remains permanent; amendment is appended</span>
                                                    </div>
                                                    <form method="post" action="/health/medications/mar/${m.marId()}/amend" data-inline-form="${rowKey}">
                                                        @template.layout.csrf()
                                                        <div class="b3c-inline-subbar">
                                                            <div class="app-field b3c-inline-subbar__narrow">
                                                                <label class="app-field__label" for="am-outcome-${m.marId()}">Corrected outcome</label>
                                                                <select class="app-field__select" id="am-outcome-${m.marId()}" name="outcome" required>
                                                                    <option value="error_voided">Entered in error</option>
                                                                    <option value="given">Given</option>
                                                                    <option value="refused">Refused</option>
                                                                    <option value="absent">Absent</option>
                                                                    <option value="held">Held</option>
                                                                </select>
                                                            </div>
                                                            <div class="app-field b3c-inline-subbar__grow">
                                                                <label class="app-field__label" for="am-notes-${m.marId()}">Reason for amendment</label>
                                                                <input class="app-field__input" id="am-notes-${m.marId()}" type="text" name="notes" maxlength="500" required placeholder="Document reason for MAR correction">
                                                            </div>
                                                            <div class="b3c-inline-actions">
                                                                <button type="submit" class="app-button app-button--main b3c-inline-btn">@template.layout.icon(name = "save")Save amendment</button>
                                                                <button type="button" class="app-button app-button--standard b3c-inline-btn" data-inline-edit-cancel="${rowKey}">Cancel</button>
                                                            </div>
                                                        </div>
                                                    </form>
                                                </div>
                                            </td>
                                        </tr>
                                    @endif
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        </div>
    `
)
