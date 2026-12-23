@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.lockers.LockerParkingModels.ParkingFeeCatalogOption
@import org.hydrogen.domain.lockers.LockerParkingModels.ParkingLotView
@import org.hydrogen.domain.lockers.LockerParkingModels.SchoolAccess
@import org.hydrogen.web.parking.ParkingAdminController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param List<ParkingLotView> lots
@param List<ParkingFeeCatalogOption> feeCatalogItems
@param boolean feesModuleActive
@param String notice = null
@param String error = null
!{String schoolQuery = "?schoolId=" + selectedSchoolId;}
@template.layout.b3c_shell(
    pageTitle = "Parking Lots",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Parking",
    heading = "Parking Lots & Capacity",
    stepper = @`<span class="b3c-list-meta">Building configuration · <b class="b3c-num">${lots.size()}</b> ${lots.size() == 1 ? "lot" : "lots"}</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/parking${schoolQuery}">Back to permits</a>`,
    pivots = @`
        @template.layout.pivot(label = "Permits", href = "/parking" + schoolQuery, current = false)
        @template.layout.pivot(label = "Parking lots", href = "/parking/lots" + schoolQuery, current = true)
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

            @if (schools.size() > 1)
                <form class="b3c-filter" method="get" action="/parking/lots">
                    <div class="app-field pk-filter-field">
                        <label class="app-field__label" for="pk-lots-school">Building</label>
                        <select class="app-field__select" id="pk-lots-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">Switch building</button>
                </form>
            @endif

            @if (access.canManageParking())
                <section class="b3c-box" aria-labelledby="pk-lot-create-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="pk-lot-create-title">Add parking lot</h2>
                        <span class="b3c-box__meta">${schoolName}</span>
                    </div>
                    <form class="pk-form-grid pk-form-grid--three" method="post" action="/parking/lots" autocomplete="off">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                        <input type="hidden" name="activeSubmitted" value="true">

                        <div class="app-field">
                            <label class="app-field__label" for="lot-code">Lot code</label>
                            <input class="app-field__input b3c-num" id="lot-code" type="text" name="lotCode"
                                   maxlength="32" required placeholder="e.g. NORTH">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="lot-name">Lot name</label>
                            <input class="app-field__input" id="lot-name" type="text" name="name"
                                   maxlength="120" required placeholder="e.g. North Student Lot">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="lot-capacity">Capacity (spots)</label>
                            <input class="app-field__input b3c-num" id="lot-capacity" type="number" name="capacity"
                                   min="0" max="10000" value="100" required>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="lot-fee-catalog">Default parking fee item (optional)</label>
                            @if (!feeCatalogItems.isEmpty())
                                <select class="app-field__select" id="lot-fee-catalog" name="defaultFeeCatalogId">
                                    <option value="">None (manual or no fee)</option>
                                    @for (var item : feeCatalogItems)
                                        <option value="${item.id()}">${item.title()} (${ParkingAdminController.formatUsd(item.defaultAmount())})</option>
                                    @endfor
                                </select>
                            @else
                                <input class="app-field__input" id="lot-fee-catalog" type="text" disabled
                                       value="${feesModuleActive ? "No active parking fee catalog items" : "Fees module inactive"}">
                            @endif
                        </div>

                        <div class="pk-form-grid__full pk-check-row">
                            <label class="app-check" for="lot-active">
                                <input class="app-check__input" id="lot-active" type="checkbox" name="active" value="true" checked>
                                <span>Active (available for permit issuance)</span>
                            </label>
                        </div>

                        <div class="pk-form-actions">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Save parking lot</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="pk-lot-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pk-lot-list-title">Configured parking lots</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${lots.size()}</span> total</span>
                </div>
                @if (lots.isEmpty())
                    <p class="b3c-box__empty">No parking lots have been configured for ${schoolName}.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Configured parking lots">
                        <table class="b3c-table-wide pk-stack">
                            <caption class="b3c-sr-only">Configured parking lots and capacity for ${schoolName}</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Code</th>
                                    <th scope="col">Lot name</th>
                                    <th scope="col">Occupancy</th>
                                    <th scope="col">Open spots</th>
                                    <th scope="col">Default fee</th>
                                    <th scope="col">Status</th>
                                    @if (access.canManageParking())
                                        <th scope="col" class="b3c-table-wide__actions">Update</th>
                                    @endif
                                </tr>
                            </thead>
                            <tbody>
                                @for (var lot : lots)
                                    !{int pctBucket = ParkingAdminController.capacityBucket(lot.activePermitCount(), lot.capacity());
                                      boolean isFull = lot.active() && lot.capacity() > 0 && lot.availableSpots() == 0;
                                      boolean isWarn = lot.active() && !isFull && pctBucket >= 80;}
                                    <tr>
                                        <td class="b3c-num" data-label="Code"><strong>${lot.lotCode()}</strong></td>
                                        <td data-label="Lot name">${lot.name()}</td>
                                        <td data-label="Occupancy">
                                            <span class="b3c-num">${lot.activePermitCount()} / ${lot.capacity()}</span>
                                            <div class="pk-meter${isFull ? " pk-meter--full" : (isWarn ? " pk-meter--warn" : "")}"
                                                 role="progressbar" aria-label="${lot.name()} occupancy"
                                                 aria-valuemin="0" aria-valuemax="${lot.capacity()}" aria-valuenow="${lot.activePermitCount()}">
                                                <div class="pk-meter__fill pk-pct--${pctBucket}"></div>
                                            </div>
                                        </td>
                                        <td class="b3c-num" data-label="Open spots">${lot.availableSpots()}</td>
                                        <td data-label="Default fee">
                                            @if (lot.defaultFeeCatalogTitle() != null)
                                                ${lot.defaultFeeCatalogTitle()}
                                                @if (lot.defaultFeeAmount() != null)
                                                    <span class="b3c-quiet b3c-num">(${ParkingAdminController.formatUsd(lot.defaultFeeAmount())})</span>
                                                @endif
                                            @else
                                                <span class="b3c-quiet">None</span>
                                            @endif
                                        </td>
                                        <td data-label="Status">
                                            <span class="b3c-chip ${lot.active() ? (isFull ? "b3c-chip--alert" : "b3c-chip--ok") : "b3c-chip--warn"}">
                                                ${!lot.active() ? "Inactive" : (isFull ? "Full" : "Active")}
                                            </span>
                                        </td>
                                        @if (access.canManageParking())
                                            <td class="b3c-table-wide__actions" data-label="Update">
                                                <details class="pk-revoke-details">
                                                    <summary class="app-button app-button--standard">Edit</summary>
                                                    <form class="pk-revoke-panel pk-form-grid" method="post" action="/parking/lots" autocomplete="off">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                        <input type="hidden" name="id" value="${lot.id()}">
                                                        <input type="hidden" name="activeSubmitted" value="true">

                                                        <div class="app-field">
                                                            <label class="app-field__label" for="edit-code-${lot.id()}">Code</label>
                                                            <input class="app-field__input b3c-num" id="edit-code-${lot.id()}" type="text"
                                                                   name="lotCode" value="${lot.lotCode()}" maxlength="32" required>
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="edit-name-${lot.id()}">Name</label>
                                                            <input class="app-field__input" id="edit-name-${lot.id()}" type="text"
                                                                   name="name" value="${lot.name()}" maxlength="120" required>
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="edit-cap-${lot.id()}">Capacity</label>
                                                            <input class="app-field__input b3c-num" id="edit-cap-${lot.id()}" type="number"
                                                                   name="capacity" min="${lot.activePermitCount()}" max="10000"
                                                                   value="${lot.capacity()}" required>
                                                        </div>
                                                        @if (!feeCatalogItems.isEmpty())
                                                            <div class="app-field">
                                                                <label class="app-field__label" for="edit-fee-${lot.id()}">Default fee</label>
                                                                <select class="app-field__select" id="edit-fee-${lot.id()}" name="defaultFeeCatalogId">
                                                                    <option value="">None</option>
                                                                    @for (var item : feeCatalogItems)
                                                                        <option value="${item.id()}" selected="${lot.defaultFeeCatalogId() != null && lot.defaultFeeCatalogId().equals(item.id())}">
                                                                            ${item.title()} (${ParkingAdminController.formatUsd(item.defaultAmount())})
                                                                        </option>
                                                                    @endfor
                                                                </select>
                                                            </div>
                                                        @endif
                                                        <div class="pk-form-grid__full">
                                                            <label class="app-check" for="edit-active-${lot.id()}">
                                                                <input class="app-check__input" id="edit-active-${lot.id()}" type="checkbox"
                                                                       name="active" value="true" checked="${lot.active()}">
                                                                <span>Active</span>
                                                            </label>
                                                        </div>
                                                        <div class="pk-form-actions">
                                                            <button type="submit" class="app-button app-button--main">Save changes</button>
                                                        </div>
                                                    </form>
                                                </details>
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
