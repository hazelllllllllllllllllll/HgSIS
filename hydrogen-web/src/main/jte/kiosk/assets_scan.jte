@import java.util.List
@import org.hydrogen.domain.assets.AssetModels.BorrowerLookupResult
@import org.hydrogen.domain.assets.AssetModels.KioskSessionTally
@import org.hydrogen.domain.assets.AssetModels.RecentScanRow
@import org.hydrogen.domain.kiosk.KioskStationModels.ResolvedStation
@param ResolvedStation station
@param KioskSessionTally tally = null
@param List<RecentScanRow> recentScans = List.of()
@param String borrowerQuery = ""
@param List<BorrowerLookupResult> borrowers = List.of()
@param String notice = null
@param String error = null
@template.layout.kiosk_shell(
    pageTitle = "Device Barcode Scan Kiosk",
    districtName = station.districtName(),
    station = station,
    main = @`
        <div class="ksk-stack">
            @if (notice != null && !notice.isBlank())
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

            @if (tally != null)
                <dl class="b3c-figures" aria-label="Today's barcode scan totals">
                    <div>
                        <dt>Checked out today</dt>
                        <dd class="b3c-num">${tally.checkedOut()}</dd>
                    </div>
                    <div>
                        <dt>Returned today</dt>
                        <dd class="b3c-num">${tally.returned()}</dd>
                    </div>
                    <div>
                        <dt>Damage flagged</dt>
                        <dd class="b3c-num">${tally.damageFlagged()}</dd>
                    </div>
                    <div>
                        <dt>Audit verified</dt>
                        <dd class="b3c-num">${tally.auditVerified()}</dd>
                    </div>
                </dl>
            @endif

            <div class="ksk-grid-2">
                <section class="ksk-card" aria-labelledby="ksk-ast-out">
                    <div class="ksk-card__head">
                        <h1 class="ksk-card__title" id="ksk-ast-out">Check out device</h1>
                    </div>
                    <div class="ksk-card__body">
                        <form method="get" action="/kiosk/assets-scan" class="ksk-form-row">
                            <label class="ksk-field">
                                <span class="ksk-field__label">1. Find student</span>
                                <input class="ksk-input" type="search" name="borrowerQuery" value="${borrowerQuery}"
                                       autocomplete="off" placeholder="Student name or ID">
                            </label>
                            <button type="submit" class="app-button app-button--standard ksk-btn-touch">Search</button>
                        </form>

                        @if (!borrowers.isEmpty())
                            <form method="post" action="/kiosk/assets-scan/checkout" class="ksk-stack">
                                @template.layout.csrf()
                                <label class="ksk-field">
                                    <span class="ksk-field__label">2. Select student</span>
                                    <select class="ksk-select" name="studentId" required>
                                        @for (var b : borrowers)
                                            <option value="${b.studentId()}">${b.firstName()} ${b.lastName()} (${b.sisId()})</option>
                                        @endfor
                                    </select>
                                </label>
                                <label class="ksk-field">
                                    <span class="ksk-field__label">3. Scan asset barcode / tag</span>
                                    <input class="ksk-input" type="text" name="assetBarcode" required autocomplete="off" placeholder="CB-1042">
                                </label>
                                <div class="ksk-check-row">
                                    <label class="ksk-check-label"><input type="checkbox" name="chargerIssued" value="true" checked><span>Charger included</span></label>
                                    <label class="ksk-check-label"><input type="checkbox" name="caseIssued" value="true"><span>Case included</span></label>
                                </div>
                                <button type="submit" class="app-button app-button--main ksk-btn-touch ksk-btn-full">Check out device</button>
                            </form>
                        @endif
                    </div>
                </section>

                <section class="ksk-card" aria-labelledby="ksk-ast-in">
                    <div class="ksk-card__head ksk-card__head--green">
                        <h2 class="ksk-card__title" id="ksk-ast-in">Collect / return device</h2>
                    </div>
                    <div class="ksk-card__body">
                        <form method="post" action="/kiosk/assets-scan/collect" class="ksk-stack">
                            @template.layout.csrf()
                            <label class="ksk-field">
                                <span class="ksk-field__label">Scan returned asset barcode</span>
                                <input class="ksk-input" type="text" name="assetBarcode" required autocomplete="off" placeholder="CB-1042">
                            </label>
                            <label class="ksk-field">
                                <span class="ksk-field__label">Condition</span>
                                <select class="ksk-select" name="conditionHotkey">
                                    <option value="1" selected>1 · Good condition</option>
                                    <option value="2">2 · Fair / minor wear</option>
                                    <option value="3">3 · Needs repair</option>
                                </select>
                            </label>
                            <label class="ksk-check-label">
                                <input type="checkbox" name="chargerReturned" value="true" checked>
                                <span>Charger returned</span>
                            </label>
                            <button type="submit" class="app-button app-button--main ksk-btn-touch ksk-btn-full">Record return</button>
                        </form>
                    </div>
                </section>
            </div>

            @if (!recentScans.isEmpty())
                <section class="ksk-card" aria-labelledby="ksk-ast-recent">
                    <div class="ksk-card__head ksk-card__head--slate">
                        <h2 class="ksk-card__title" id="ksk-ast-recent">Recent scans</h2>
                    </div>
                    <div class="ksk-card__body">
                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide">
                                <caption class="b3c-sr-only">Recent barcode scans at this station</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Asset tag</th>
                                        <th scope="col">Borrower</th>
                                        <th scope="col">Event</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var row : recentScans)
                                        <tr>
                                            <td class="b3c-num"><strong>${row.assetTag()}</strong></td>
                                            <td>${row.borrowerName()}</td>
                                            <td>${row.summary()}</td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    </div>
                </section>
            @endif
        </div>
    `
)
