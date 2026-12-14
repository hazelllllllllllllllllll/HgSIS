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
    headerActions = @`
        <a class="app-button app-button--outlined" href="/health/mcir">MCIR Compliance</a>
        <a class="app-button app-button--main" href="/health/clinic">Daily Clinic Log</a>
    `,
    stepper = @`<span class="b3c-list-meta">Medication orders, inventory and the append-only administration record${dashboard.requireRnCosign() ? " · RN co-sign required for new orders" : ""}</span>`,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/health.css">
        <div class="hlth-page">
            @if (notice != null && !notice.isBlank())
                <div class="hlth-banner hlth-banner--ok" role="status"><p class="hlth-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="hlth-banner hlth-banner--danger" role="alert"><p class="hlth-banner__title">${error}</p></div>
            @endif

            <dl class="hlth-kpi-grid" aria-label="Medication metrics">
                <div class="hlth-kpi hlth-kpi--teal">
                    <dt>Active orders</dt>
                    <dd class="b3c-num">${kpis.activeOrderCount()}</dd>
                    <p class="hlth-kpi__sub">${kpis.marTodayCount()} MAR entries today</p>
                </div>
                <div class="hlth-kpi ${kpis.pendingCosignCount() > 0 ? "hlth-kpi--warn" : "hlth-kpi--ok"}">
                    <dt>Awaiting RN co-sign</dt>
                    <dd class="b3c-num">${kpis.pendingCosignCount()}</dd>
                    <p class="hlth-kpi__sub">${dashboard.requireRnCosign() ? "Required by district setting" : "Not required"}</p>
                </div>
                <div class="hlth-kpi ${kpis.lowStockCount() > 0 ? "hlth-kpi--danger" : "hlth-kpi--ok"}">
                    <dt>Low-stock lots</dt>
                    <dd class="b3c-num">${kpis.lowStockCount()}</dd>
                    <p class="hlth-kpi__sub">At or below threshold</p>
                </div>
                <div class="hlth-kpi ${kpis.expiringLotCount() > 0 ? "hlth-kpi--warn" : "hlth-kpi--ok"}">
                    <dt>Lots expiring in 30 days</dt>
                    <dd class="b3c-num">${kpis.expiringLotCount()}</dd>
                    <p class="hlth-kpi__sub">Includes lots already expired</p>
                </div>
            </dl>

            <div class="hlth-bar">
                <form class="hlth-filters" method="get" action="/health/medications">
                    <label for="med-school">Building</label>
                    <select id="med-school" name="schoolId">
                        <option value="">All assigned buildings</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                    <button type="submit" class="app-button app-button--raised">Apply</button>
                </form>
                <span class="b3c-quiet">${dashboard.controlledWitnessRequired() ? "Controlled doses need a second MAR-authorized witness." : "Controlled-dose witness is optional."}</span>
            </div>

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
                        <span class="b3c-box__meta">${dashboard.pendingCosignOrders().size()} order(s)</span>
                    </div>
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Orders awaiting RN co-sign">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Medication orders awaiting RN co-sign</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Order</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Medication</th>
                                    <th scope="col">Schedule</th>
                                    <th scope="col">Co-sign</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var o : dashboard.pendingCosignOrders())
                                    <tr>
                                        <td class="b3c-num">#${o.orderId()}</td>
                                        <td class="admin-list__name"><a href="/students/${o.studentId()}/health" data-pii-blur="true">${o.studentDisplayName()}</a></td>
                                        <td>${o.medicationName()} · ${o.dosageText()}
                                            @if (o.controlled())
                                                <span class="b3c-chip hlth-chip--incomplete">Controlled</span>
                                            @endif
                                        </td>
                                        <td>${o.scheduleType().replace("_", " ")} · ${o.route().replace("_", " ")}</td>
                                        <td>
                                            @if (dashboard.canCosign())
                                                <form class="hlth-inline-form" method="post" action="/health/medications/orders/${o.orderId()}/cosign">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--raised">RN co-sign</button>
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
                    <span class="b3c-box__meta">${dashboard.activeOrders().size()} order(s)</span>
                </div>
                @if (dashboard.activeOrders().isEmpty())
                    <p class="b3c-box__empty">No active medication orders.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Active medication orders">
                        <table class="b3c-table-wide">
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
                                        <td class="b3c-num">#${o.orderId()}</td>
                                        <td class="admin-list__name">
                                            <a href="/students/${o.studentId()}/health" data-pii-blur="true">${o.studentDisplayName()}</a>
                                            <div class="b3c-quiet"><span data-pii-blur="true">${o.studentSisId()}</span> · ${o.schoolName()}</div>
                                        </td>
                                        <td>${o.medicationName()} · ${o.dosageText()}
                                            @if (o.controlled())
                                                <span class="b3c-chip hlth-chip--incomplete">Controlled</span>
                                            @endif
                                        </td>
                                        <td>
                                            ${o.scheduleType().replace("_", " ")} · ${o.route().replace("_", " ")}
                                            @if (o.prnIndication() != null)
                                                <div class="b3c-quiet">${o.prnIndication()}</div>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${o.startsOn() == null ? "—" : o.startsOn().toString()} to ${o.expiresOn() == null ? "open" : o.expiresOn().toString()}</td>
                                        <td>${o.prescriberName() == null ? "—" : o.prescriberName()}</td>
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
                        <div>
                            <label for="mo-sis">Student SIS ID</label>
                            <input id="mo-sis" type="text" name="sisId" maxlength="64" required autocomplete="off">
                        </div>
                        <div>
                            <label for="mo-name">Medication</label>
                            <input id="mo-name" type="text" name="medicationName" maxlength="200" required>
                        </div>
                        <div>
                            <label for="mo-dose">Dosage</label>
                            <input id="mo-dose" type="text" name="dosageText" maxlength="100" required>
                        </div>
                        <div>
                            <label for="mo-route">Route</label>
                            <select id="mo-route" name="route" required>
                                <option value="oral">Oral</option>
                                <option value="inhaled">Inhaled</option>
                                <option value="injected_auto">Auto-injector</option>
                                <option value="topical">Topical</option>
                                <option value="other">Other</option>
                            </select>
                        </div>
                        <div>
                            <label for="mo-type">Schedule type</label>
                            <select id="mo-type" name="scheduleType" required>
                                <option value="scheduled">Scheduled</option>
                                <option value="prn">As needed (PRN)</option>
                                <option value="emergency_rescue">Emergency rescue</option>
                            </select>
                        </div>
                        <div>
                            <label for="mo-times">Scheduled times (comma separated)</label>
                            <input id="mo-times" type="text" name="scheduleTimes" placeholder="08:30, 12:15" maxlength="500">
                        </div>
                        <div class="hlth-form-grid__full">
                            <label for="mo-prn">PRN indication</label>
                            <input id="mo-prn" type="text" name="prnIndication" maxlength="300">
                        </div>
                        <div>
                            <label for="mo-prescriber">Prescriber</label>
                            <input id="mo-prescriber" type="text" name="prescriberName" maxlength="200">
                        </div>
                        <div>
                            <label for="mo-consent">Parent consent on</label>
                            <input id="mo-consent" type="date" name="parentConsentOn">
                        </div>
                        <div>
                            <label for="mo-start">Starts on</label>
                            <input id="mo-start" type="date" name="startsOn">
                        </div>
                        <div>
                            <label for="mo-end">Expires on</label>
                            <input id="mo-end" type="date" name="expiresOn">
                        </div>
                        <div class="hlth-form-grid__full">
                            <label for="mo-ctrl"><input id="mo-ctrl" type="checkbox" name="controlled" value="true"> Controlled substance</label>
                            <label for="mo-self"><input id="mo-self" type="checkbox" name="selfCarryAuthorized" value="true"> Self-carry authorized</label>
                            <label for="mo-emerg"><input id="mo-emerg" type="checkbox" name="emergencyOverrideAllowed" value="true"> Emergency override allowed</label>
                        </div>
                        <div class="hlth-form-grid__full">
                            <button type="submit" class="app-button app-button--main">Save order</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="med-inv-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="med-inv-title">Medication inventory</h2>
                    <span class="b3c-box__meta">${dashboard.inventory().size()} lot(s)</span>
                </div>
                @if (dashboard.inventory().isEmpty())
                    <p class="b3c-box__empty">No medication inventory has been received.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Medication inventory">
                        <table class="b3c-table-wide">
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
                                        <td class="b3c-num">#${l.inventoryId()}${l.lotNumber() == null ? "" : " · " + l.lotNumber()}</td>
                                        <td>${l.medicationName()}
                                            @if (l.controlled())
                                                <span class="b3c-chip hlth-chip--incomplete">Controlled</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${l.quantityLabel()}</td>
                                        <td class="b3c-num">${l.expiresOn().toString()}</td>
                                        <td>${l.storageLocation()} · ${l.schoolName()}</td>
                                        <td>
                                            @if (l.lowStock())
                                                <span class="b3c-chip hlth-chip--incomplete">Low stock</span>
                                            @endif
                                            @if (l.expiringSoon())
                                                <span class="b3c-chip hlth-chip--provisional">Expiring</span>
                                            @endif
                                            @if (!l.lowStock() && !l.expiringSoon())
                                                <span class="b3c-chip hlth-chip--complete">OK</span>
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
                        <div>
                            <label for="inv-school">Building</label>
                            <select id="inv-school" name="schoolId" required>
                                @for (var sc : schools)
                                    <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div>
                            <label for="inv-existing">Add to existing lot</label>
                            <select id="inv-existing" name="existingInventoryId">
                                <option value="">New lot</option>
                                @for (var l : dashboard.inventory())
                                    <option value="${l.inventoryId()}">Lot #${l.inventoryId()} · ${l.medicationName()} · ${l.quantityLabel()}</option>
                                @endfor
                            </select>
                        </div>
                        <div>
                            <label for="inv-name">Medication (new lot)</label>
                            <input id="inv-name" type="text" name="medicationName" maxlength="200">
                        </div>
                        <div>
                            <label for="inv-lot">Lot number</label>
                            <input id="inv-lot" type="text" name="lotNumber" maxlength="64">
                        </div>
                        <div>
                            <label for="inv-exp">Expires on (new lot)</label>
                            <input id="inv-exp" type="date" name="expiresOn">
                        </div>
                        <div>
                            <label for="inv-store">Storage location (new lot)</label>
                            <input id="inv-store" type="text" name="storageLocation" maxlength="120">
                        </div>
                        <div>
                            <label for="inv-unit">Unit (new lot)</label>
                            <input id="inv-unit" type="text" name="unitLabel" placeholder="tablet" maxlength="32">
                        </div>
                        <div>
                            <label for="inv-qty">Quantity received</label>
                            <input id="inv-qty" type="number" name="quantity" step="0.01" min="0.01" required>
                        </div>
                        <div>
                            <label for="inv-low">Low-stock threshold</label>
                            <input id="inv-low" type="number" name="lowStockThreshold" step="0.01" min="0">
                        </div>
                        <div>
                            <label for="inv-order">Reserve for order #</label>
                            <input id="inv-order" type="number" name="medicationOrderId" min="1">
                        </div>
                        <div class="hlth-form-grid__full">
                            <label for="inv-ctrl"><input id="inv-ctrl" type="checkbox" name="controlled" value="true"> Controlled substance</label>
                        </div>
                        <div class="hlth-form-grid__full">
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
                        <div>
                            <label for="mar-order">Medication order</label>
                            <select id="mar-order" name="orderId" required>
                                @for (var o : dashboard.activeOrders())
                                    <option value="${o.orderId()}">Order #${o.orderId()} · ${o.medicationName()} · ${o.dosageText()}${o.controlled() ? " · controlled" : ""}</option>
                                @endfor
                            </select>
                        </div>
                        <div>
                            <label for="mar-lot">Inventory lot</label>
                            <select id="mar-lot" name="inventoryId">
                                <option value="">No inventory lot</option>
                                @for (var l : dashboard.inventory())
                                    <option value="${l.inventoryId()}">Lot #${l.inventoryId()} · ${l.medicationName()} · ${l.quantityLabel()}</option>
                                @endfor
                            </select>
                        </div>
                        <div>
                            <label for="mar-outcome">Outcome</label>
                            <select id="mar-outcome" name="outcome" required>
                                <option value="given">Given</option>
                                <option value="refused">Refused</option>
                                <option value="absent">Absent</option>
                                <option value="held">Held</option>
                            </select>
                        </div>
                        <div>
                            <label for="mar-dose">Dose quantity</label>
                            <input id="mar-dose" type="number" name="doseQuantity" step="0.01" min="0">
                        </div>
                        <div>
                            <label for="mar-witness">Witness user ID (controlled doses)</label>
                            <input id="mar-witness" type="number" name="witnessUserId" min="1">
                        </div>
                        <div>
                            <label for="mar-notes">Notes</label>
                            <input id="mar-notes" type="text" name="notes" maxlength="500">
                        </div>
                        <div class="hlth-form-grid__full">
                            <button type="submit" class="app-button app-button--main">Record administration</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="med-mar-log-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="med-mar-log-title">Recent administration record</h2>
                    <span class="b3c-box__meta">${dashboard.recentMar().size()} latest entries</span>
                </div>
                @if (dashboard.recentMar().isEmpty())
                    <p class="b3c-box__empty">No medication administrations have been recorded.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Recent medication administrations">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Recent medication administration record</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Entry</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Medication</th>
                                    <th scope="col">When</th>
                                    <th scope="col">Outcome</th>
                                    <th scope="col">By</th>
                                    <th scope="col">Amend</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var m : dashboard.recentMar())
                                    <tr>
                                        <td class="b3c-num">#${m.marId()}
                                            @if (m.isAmendment())
                                                <div class="b3c-quiet">amends #${m.amendmentOfId()}</div>
                                            @endif
                                            @if (m.amended())
                                                <div class="b3c-quiet">amended</div>
                                            @endif
                                        </td>
                                        <td class="admin-list__name"><span data-pii-blur="true">${m.studentDisplayName()}</span></td>
                                        <td>${m.medicationName()}${m.doseQuantity() == null ? "" : " · " + m.doseQuantity().stripTrailingZeros().toPlainString()}
                                            @if (m.controlled())
                                                <span class="b3c-chip hlth-chip--incomplete">Controlled</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${m.administeredLabel()}</td>
                                        <td>
                                            <span class="b3c-chip">${m.outcome().replace("_", " ")}</span>
                                            @if (m.notes() != null)
                                                <div class="b3c-quiet">${m.notes()}</div>
                                            @endif
                                        </td>
                                        <td>${m.administeredByName()}${m.witnessUserId() == null ? "" : " · witnessed"}</td>
                                        <td>
                                            @if (dashboard.canAdminister())
                                                <form class="hlth-inline-form" method="post" action="/health/medications/mar/${m.marId()}/amend">
                                                    @template.layout.csrf()
                                                    <label class="b3c-sr-only" for="am-outcome-${m.marId()}">Corrected outcome</label>
                                                    <select id="am-outcome-${m.marId()}" name="outcome" required>
                                                        <option value="error_voided">Entered in error</option>
                                                        <option value="given">Given</option>
                                                        <option value="refused">Refused</option>
                                                        <option value="absent">Absent</option>
                                                        <option value="held">Held</option>
                                                    </select>
                                                    <label class="b3c-sr-only" for="am-notes-${m.marId()}">Reason for amendment</label>
                                                    <input id="am-notes-${m.marId()}" type="text" name="notes" placeholder="Reason" maxlength="500" required>
                                                    <button type="submit" class="app-button app-button--outlined">Amend</button>
                                                </form>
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
    `
)
