@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.lockers.LockerParkingModels.ParkingFeeCatalogOption
@import org.hydrogen.domain.lockers.LockerParkingModels.ParkingLotView
@import org.hydrogen.domain.lockers.LockerParkingModels.ParkingPermitView
@import org.hydrogen.domain.lockers.LockerParkingModels.SchoolAccess
@import org.hydrogen.web.parking.ParkingAdminController
@import org.hydrogen.web.parking.ParkingAdminController.StudentChoice
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param List<ParkingLotView> lots
@param List<ParkingLotView> activeLots
@param List<ParkingPermitView> permits
@param List<ParkingFeeCatalogOption> feeCatalogItems
@param boolean feesModuleActive
@param List<StudentChoice> students
@param Long selectedLotId = null
@param String selectedStatus = "active"
@param String query = ""
@param int totalCapacity = 0
@param int activePermitsCount = 0
@param int availableSpots = 0
@param long fullLotsCount = 0L
@param String notice = null
@param String error = null
!{String schoolQuery = "?schoolId=" + selectedSchoolId;}
@template.layout.b3c_shell(
    pageTitle = "Parking Permits",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Parking",
    heading = "Parking Permits",
    stepper = @`<span class="b3c-list-meta">Active permits · <b class="b3c-num">${activePermitsCount}</b> / <b class="b3c-num">${totalCapacity}</b> spots · <b class="b3c-num">${lots.size()}</b> lots</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/parking/lots${schoolQuery}">Parking lots &amp; capacity</a>`,
    pivots = @`
        @template.layout.pivot(label = "Permits", href = "/parking" + schoolQuery, current = true)
        @template.layout.pivot(label = "Parking lots", href = "/parking/lots" + schoolQuery, current = false)
    `,
    extraCss = "/css/students.css,/css/parking.css",
    main = @`
        <div class="pk-page">
            @if (notice != null && !notice.isBlank())
                <div class="pk-banner pk-banner--ok" role="status">
                    <div><p class="pk-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="pk-banner pk-banner--danger" role="alert">
                    <div><p class="pk-banner__title">${error}</p></div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Parking capacity summary">
                <div class="pk-fig--accent">
                    <dt>Active permits</dt>
                    <dd class="b3c-num">${activePermitsCount}</dd>
                    <dd class="pk-fig__sub">Issued across active lots</dd>
                </div>
                <div>
                    <dt>Total capacity</dt>
                    <dd class="b3c-num">${totalCapacity}</dd>
                    <dd class="pk-fig__sub"><span class="b3c-num">${activeLots.size()}</span> active ${activeLots.size() == 1 ? "lot" : "lots"}</dd>
                </div>
                <div class="${totalCapacity > 0 && availableSpots == 0 ? "pk-fig--danger" : "pk-fig--ok"}">
                    <dt>Available spots</dt>
                    <dd class="b3c-num">${availableSpots}</dd>
                    <dd class="pk-fig__sub">${totalCapacity > 0 && availableSpots == 0 ? "All active lots full" : "Open for new permits"}</dd>
                </div>
                <div class="${fullLotsCount > 0 ? "pk-fig--warn" : "pk-fig--ok"}">
                    <dt>Lots at capacity</dt>
                    <dd class="b3c-num">${fullLotsCount}</dd>
                    <dd class="pk-fig__sub">Capacity-enforced issuance</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/parking">
                @if (schools.size() > 1)
                    <div class="app-field pk-filter-field">
                        <label class="app-field__label" for="pk-school-filter">Building</label>
                        <select class="app-field__select" id="pk-school-filter" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @else
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif
                <div class="app-field pk-filter-field">
                    <label class="app-field__label" for="pk-lot-filter">Parking lot</label>
                    <select class="app-field__select" id="pk-lot-filter" name="lotId">
                        <option value="">All lots</option>
                        @for (var lot : lots)
                            <option value="${lot.id()}" selected="${selectedLotId != null && selectedLotId == lot.id()}">${lot.lotCode()} · ${lot.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field pk-filter-field">
                    <label class="app-field__label" for="pk-status-filter">Status</label>
                    <select class="app-field__select" id="pk-status-filter" name="status">
                        <option value="active" selected="${"active".equals(selectedStatus)}">Active</option>
                        <option value="revoked" selected="${"revoked".equals(selectedStatus)}">Revoked</option>
                        <option value="expired" selected="${"expired".equals(selectedStatus)}">Expired</option>
                        <option value="all" selected="${"all".equals(selectedStatus)}">All statuses</option>
                    </select>
                </div>
                <div class="app-field pk-filter-field--wide">
                    <label class="app-field__label" for="pk-search-q">Search plate, permit #, or student</label>
                    <input class="app-field__input" id="pk-search-q" type="search" name="q"
                           value="${query}" maxlength="120" placeholder="License plate, permit #, student name or ID" autocomplete="off">
                </div>
                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Search</button>
                @if (!query.isBlank() || selectedLotId != null || !"active".equals(selectedStatus))
                    <a class="app-button app-button--standard" href="/parking${schoolQuery}">Clear</a>
                @endif
            </form>

            <div class="${access.canManageParking() ? "pk-columns" : "pk-page"}">
                @if (access.canManageParking())
                    <section class="b3c-box" aria-labelledby="pk-issue-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="pk-issue-title">Issue parking permit</h2>
                            <span class="b3c-box__meta">${schoolName}</span>
                        </div>
                        @if (activeLots.isEmpty())
                            <p class="b3c-box__empty">No active parking lots are configured for this building yet. <a href="/parking/lots${schoolQuery}">Create a parking lot</a> before issuing permits.</p>
                        @else
                            <form class="pk-form-grid" method="post" action="/parking/permits/issue" autocomplete="off">
                                @template.layout.csrf()
                                <input type="hidden" name="schoolId" value="${selectedSchoolId}">

                                <div class="app-field">
                                    <label class="app-field__label" for="pk-issue-student">Student</label>
                                    <select class="app-field__select" id="pk-issue-student" name="studentId">
                                        <option value="">Select active student…</option>
                                        @for (var st : students)
                                            <option value="${st.id()}">${st.displayName()} · ${st.sisId()}${st.gradeLevel() != null && !st.gradeLevel().isBlank() ? " · Gr " + st.gradeLevel() : ""}</option>
                                        @endfor
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="pk-issue-sis">Or enter student ID</label>
                                    <input class="app-field__input b3c-num" id="pk-issue-sis" type="text" name="sisId"
                                           maxlength="64" placeholder="Local student ID">
                                </div>

                                <div class="app-field">
                                    <label class="app-field__label" for="pk-issue-lot">Parking lot</label>
                                    <select class="app-field__select" id="pk-issue-lot" name="lotId" required>
                                        <option value="">Choose lot…</option>
                                        @for (var lot : activeLots)
                                            <option value="${lot.id()}" disabled="${lot.availableSpots() == 0}">
                                                ${lot.lotCode()} · ${lot.name()} (${lot.availableSpots()} of ${lot.capacity()} open${lot.availableSpots() == 0 ? " — FULL" : ""})
                                            </option>
                                        @endfor
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="pk-issue-number">Permit number</label>
                                    <input class="app-field__input b3c-num" id="pk-issue-number" type="text" name="permitNumber"
                                           maxlength="32" required placeholder="e.g. P-2026-001">
                                </div>

                                <div class="app-field">
                                    <label class="app-field__label" for="pk-issue-plate">License plate</label>
                                    <input class="app-field__input b3c-num" id="pk-issue-plate" type="text" name="licensePlate"
                                           maxlength="24" required placeholder="e.g. ABC-1234">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="pk-issue-year">Vehicle year (optional)</label>
                                    <input class="app-field__input b3c-num" id="pk-issue-year" type="number" name="vehicleYear"
                                           min="1950" max="2100" placeholder="e.g. 2021">
                                </div>

                                <div class="app-field">
                                    <label class="app-field__label" for="pk-issue-make">Make (optional)</label>
                                    <input class="app-field__input" id="pk-issue-make" type="text" name="vehicleMake"
                                           maxlength="60" placeholder="e.g. Honda">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="pk-issue-model">Model (optional)</label>
                                    <input class="app-field__input" id="pk-issue-model" type="text" name="vehicleModel"
                                           maxlength="60" placeholder="e.g. Civic">
                                </div>

                                <div class="app-field">
                                    <label class="app-field__label" for="pk-issue-color">Color (optional)</label>
                                    <input class="app-field__input" id="pk-issue-color" type="text" name="vehicleColor"
                                           maxlength="40" placeholder="e.g. Silver">
                                </div>
                                @if (!feeCatalogItems.isEmpty())
                                    <div class="app-field">
                                        <label class="app-field__label" for="pk-issue-fee-cat">Parking fee item (optional)</label>
                                        <select class="app-field__select" id="pk-issue-fee-cat" name="feeCatalogId">
                                            <option value="">Use lot default fee item</option>
                                            @for (var item : feeCatalogItems)
                                                <option value="${item.id()}">${item.title()} (${ParkingAdminController.formatUsd(item.defaultAmount())})</option>
                                            @endfor
                                        </select>
                                    </div>
                                @else
                                    <div class="app-field">
                                        <label class="app-field__label" for="pk-issue-fee-amt">Fee amount override (optional)</label>
                                        <input class="app-field__input b3c-num" id="pk-issue-fee-amt" type="text" inputmode="decimal"
                                               name="feeAmountOverride" maxlength="16" placeholder="e.g. 35.00">
                                    </div>
                                @endif

                                @if (!feeCatalogItems.isEmpty())
                                    <div class="app-field">
                                        <label class="app-field__label" for="pk-issue-fee-override">Fee amount override (optional)</label>
                                        <input class="app-field__input b3c-num" id="pk-issue-fee-override" type="text" inputmode="decimal"
                                               name="feeAmountOverride" maxlength="16" placeholder="Leave blank for catalog default">
                                    </div>
                                @endif

                                <div class="pk-form-grid__full pk-check-row">
                                    <label class="app-check" for="pk-issue-assess-fee">
                                        <input class="app-check__input" id="pk-issue-assess-fee" type="checkbox" name="assessFee" value="true">
                                        <span>Assess parking fee</span>
                                    </label>
                                    <span class="b3c-quiet">
                                        @if (feesModuleActive)
                                            Posts an idempotent parking charge to the student fee ledger.
                                        @else
                                            Fees module is currently inactive; permit will be recorded without billing.
                                        @endif
                                    </span>
                                </div>

                                <div class="pk-form-actions">
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "badge")Issue permit</button>
                                </div>
                            </form>
                        @endif
                    </section>
                @endif

                <section class="b3c-box" aria-labelledby="pk-lots-overview-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="pk-lots-overview-title">Lot capacity</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${lots.size()}</span> ${lots.size() == 1 ? "lot" : "lots"}</span>
                    </div>
                    @if (lots.isEmpty())
                        <p class="b3c-box__empty">No parking lots configured for ${schoolName}.</p>
                    @else
                        <div class="pk-lot-grid">
                            @for (var lot : lots)
                                !{int pctBucket = ParkingAdminController.capacityBucket(lot.activePermitCount(), lot.capacity());
                                  boolean isFull = lot.active() && lot.capacity() > 0 && lot.availableSpots() == 0;
                                  boolean isWarn = lot.active() && !isFull && pctBucket >= 80;}
                                <article class="pk-lot-card${!lot.active() ? " pk-lot-card--inactive" : (isFull ? " pk-lot-card--full" : (isWarn ? " pk-lot-card--warn" : ""))}">
                                    <div class="pk-lot-card__head">
                                        <h3 class="pk-lot-card__name">${lot.name()}</h3>
                                        <span class="pk-lot-card__count b3c-num">${lot.activePermitCount()} / ${lot.capacity()}</span>
                                    </div>
                                    <div class="pk-meter${isFull ? " pk-meter--full" : (isWarn ? " pk-meter--warn" : "")}"
                                         role="progressbar" aria-label="${lot.name()} capacity"
                                         aria-valuemin="0" aria-valuemax="${lot.capacity()}" aria-valuenow="${lot.activePermitCount()}">
                                        <div class="pk-meter__fill pk-pct--${pctBucket}"></div>
                                    </div>
                                    <div class="pk-lot-card__meta">
                                        <span class="b3c-num">${lot.lotCode()}</span>
                                        <span>· <span class="b3c-num">${lot.availableSpots()}</span> open</span>
                                        @if (lot.defaultFeeAmount() != null)
                                            <span>· Fee <span class="b3c-num">${ParkingAdminController.formatUsd(lot.defaultFeeAmount())}</span></span>
                                        @endif
                                        @if (!lot.active())
                                            <span class="b3c-chip b3c-chip--warn">Inactive</span>
                                        @elseif (isFull)
                                            <span class="b3c-chip b3c-chip--alert">Full</span>
                                        @endif
                                    </div>
                                </article>
                            @endfor
                        </div>
                    @endif
                </section>
            </div>

            <section class="b3c-box b3c-box--flush" aria-labelledby="pk-permits-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pk-permits-title">Student parking permits</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${permits.size()}</span> matching ${permits.size() == 1 ? "permit" : "permits"}</span>
                </div>
                @if (permits.isEmpty())
                    <p class="b3c-box__empty">No parking permits match the current filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Student parking permits">
                        <table class="b3c-table-wide pk-stack">
                            <caption class="b3c-sr-only">Student parking permits for ${schoolName}</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Permit #</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Lot</th>
                                    <th scope="col">License plate</th>
                                    <th scope="col">Vehicle</th>
                                    <th scope="col">Issued</th>
                                    <th scope="col">Fee status</th>
                                    <th scope="col">Status</th>
                                    @if (access.canManageParking())
                                        <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                    @endif
                                </tr>
                            </thead>
                            <tbody>
                                @for (var p : permits)
                                    !{boolean isActive = "active".equalsIgnoreCase(p.status());
                                      boolean feePosted = "posted".equalsIgnoreCase(p.feeSyncStatus());}
                                    <tr>
                                        <td class="b3c-num" data-label="Permit #"><strong>${p.permitNumber()}</strong></td>
                                        <td data-label="Student">
                                            <a href="/students/${p.studentId()}/record" data-pii-blur><strong>${p.studentName()}</strong></a>
                                            @if (p.studentSisId() != null && !p.studentSisId().isBlank())
                                                <span class="b3c-quiet"> · <span class="b3c-num" data-pii-blur>${p.studentSisId()}</span></span>
                                            @endif
                                            @if (p.studentGradeLevel() != null && !p.studentGradeLevel().isBlank())
                                                <span class="b3c-quiet"> · Gr ${p.studentGradeLevel()}</span>
                                            @endif
                                        </td>
                                        <td data-label="Lot">${p.lotName()} <span class="b3c-quiet b3c-num">(${p.lotCode()})</span></td>
                                        <td data-label="License plate"><span class="pk-plate" data-pii-blur>${p.licensePlate()}</span></td>
                                        <td data-label="Vehicle">${!p.vehicleSummary().isBlank() ? p.vehicleSummary() : "—"}</td>
                                        <td class="b3c-num" data-label="Issued">${ParkingAdminController.formatIssuedDate(p.issuedAt())}</td>
                                        <td data-label="Fee status"><span class="b3c-chip ${ParkingAdminController.feeSyncChipClass(p.feeSyncStatus())}">${ParkingAdminController.feeSyncLabel(p.feeSyncStatus())}</span></td>
                                        <td data-label="Status">
                                            <span class="b3c-chip ${ParkingAdminController.statusChipClass(p.status())}">${ParkingAdminController.statusLabel(p.status())}</span>
                                            @if (!isActive && p.revokedReason() != null && !p.revokedReason().isBlank())
                                                <div class="b3c-quiet">${p.revokedReason()}</div>
                                            @endif
                                        </td>
                                        @if (access.canManageParking())
                                            <td class="b3c-table-wide__actions" data-label="Actions">
                                                @if (isActive)
                                                    <details class="pk-revoke-details">
                                                        <summary class="app-button app-button--standard">Revoke</summary>
                                                        <form class="pk-revoke-panel pk-form-grid" method="post" action="/parking/permits/${p.id()}/revoke" autocomplete="off">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                            <div class="app-field pk-form-grid__full">
                                                                <label class="app-field__label" for="pk-revoke-reason-${p.id()}">Revocation reason</label>
                                                                <input class="app-field__input" id="pk-revoke-reason-${p.id()}" type="text" name="reason"
                                                                       maxlength="300" required placeholder="e.g. Student withdrew or parking violation">
                                                            </div>
                                                            @if (feePosted)
                                                                <div class="pk-form-grid__full">
                                                                    <label class="app-check" for="pk-revoke-void-${p.id()}">
                                                                        <input class="app-check__input" id="pk-revoke-void-${p.id()}" type="checkbox" name="voidUnpaidFee" value="true">
                                                                        <span>Void unpaid parking fee</span>
                                                                    </label>
                                                                </div>
                                                            @endif
                                                            <div class="pk-form-actions">
                                                                <button type="submit" class="app-button app-button--main">Confirm revoke</button>
                                                            </div>
                                                        </form>
                                                    </details>
                                                @else
                                                    <span class="b3c-quiet">—</span>
                                                @endif
                                            </td>
                                        @endif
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
