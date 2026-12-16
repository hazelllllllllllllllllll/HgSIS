@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.fees.FeeAccessService.DeskAccess
@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeeModels.CatalogItem
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess desk
@param List<SchoolOption> schools
@param Long selectedSchoolId
@param String activePivot
@param String notice
@param String error
@param List<CatalogItem> items
@template.layout.b3c_shell(
    pageTitle = "Fee catalog",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Fee catalog",
    stepper = @`<span class="b3c-list-meta">Michigan MPSAM Fund 11 and Fund 29 catalog · <b>${schoolName}</b></span>`,
    pivots = @`@template.fees.pivots(desk = desk, activePivot = activePivot)`,
    extraCss = "/css/fees.css",
    main = @`
        <div class="fee-page">
            @if (notice != null && !notice.isBlank())
                <div class="fee-banner fee-banner--ok" role="status"><p class="fee-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="fee-banner fee-banner--danger" role="alert"><p class="fee-banner__title">${error}</p></div>
            @endif

            <div class="b3c-cols">
                <section class="b3c-box b3c-box--flush">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Catalog items</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${items.size()}</span> item(s)</span>
                    </div>
                    @if (items.isEmpty())
                        <p class="b3c-box__empty">No fee catalog items configured yet.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Fee catalog items">
                            <table class="b3c-table-wide fee-stack">
                                <caption class="b3c-sr-only">Fee catalog items</caption>
                                <thead>
                                <tr>
                                    <th scope="col">Code</th>
                                    <th scope="col">Title</th>
                                    <th scope="col">Category</th>
                                    <th scope="col">Fund</th>
                                    <th scope="col">GL revenue</th>
                                    <th scope="col">Amount</th>
                                    <th scope="col">Actions</th>
                                </tr>
                                </thead>
                                <tbody>
                                @for (var c : items)
                                    <tr>
                                        <td data-label="Code" class="b3c-num">${c.itemCode()}</td>
                                        <td data-label="Title">
                                            ${c.title()}
                                            @if (c.hasMichiganCourseFeeAdvisory())
                                                <span class="b3c-quiet"> · Mich. Const. Art. VIII § 2 optional/consumable advisory</span>
                                            @endif
                                        </td>
                                        <td data-label="Category">${c.feeCategory()}</td>
                                        <td data-label="Fund" class="b3c-num">Fund ${c.fundCode()}</td>
                                        <td data-label="GL revenue" class="b3c-num">${c.glRevenueAccount()}</td>
                                        <td data-label="Amount" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(c.defaultAmount())}</td>
                                        <td data-label="Actions" class="b3c-table-wide__actions">
                                            @if (c.courseId() != null && desk.canAssessCharges())
                                                <form class="fee-inline-form" method="post" action="/fees/catalog/${c.id()}/batch-assess">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--text">Batch assess course</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">${c.active() ? "Active" : "Inactive"}</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

                @if (desk.canManageCatalog())
                    <section class="b3c-box">
                        <div class="b3c-box__head"><h2 class="b3c-box__title">Add catalog item</h2></div>
                        <form method="post" action="/fees/catalog">
                            @template.layout.csrf()
                            <div class="app-field">
                                <label class="app-field__label" for="cat-school">Scope</label>
                                <select class="app-field__select" id="cat-school" name="schoolId">
                                    <option value="">District-wide</option>
                                    @for (var sc : schools)
                                        <option value="${sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="cat-code">Item code</label>
                                <input class="app-field__input b3c-num" id="cat-code" name="itemCode" required placeholder="ATH-VARSITY">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="cat-title">Title</label>
                                <input class="app-field__input" id="cat-title" name="title" required placeholder="Varsity Athletic Participation">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="cat-kind">Category</label>
                                <select class="app-field__select" id="cat-kind" name="feeCategory" required>
                                    <option value="athletics">Athletics</option>
                                    <option value="course_lab">Course or lab consumable</option>
                                    <option value="device_damage">Device damage or repair</option>
                                    <option value="device_protection">Device protection plan</option>
                                    <option value="library_textbook">Library or textbook fine</option>
                                    <option value="ap_ib_exam">AP or IB exam</option>
                                    <option value="field_trip">Field trip</option>
                                    <option value="activity_club">Student activity or club</option>
                                    <option value="parking">Parking permit</option>
                                    <option value="other">Other</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="cat-amt">Default amount</label>
                                <input class="app-field__input b3c-num" id="cat-amt" name="defaultAmount" inputmode="decimal" required placeholder="175.00">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="cat-fund">MPSAM fund (Fund 25 not allowed)</label>
                                <select class="app-field__select" id="cat-fund" name="fundCode" required>
                                    <option value="11">Fund 11 · General Fund</option>
                                    <option value="29">Fund 29 · Student / School Activity (GASB 84)</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="cat-gl">GL revenue account (optional, defaults by category)</label>
                                <input class="app-field__input b3c-num" id="cat-gl" name="glRevenueAccount" placeholder="11-0181-0000-000-0000-00000">
                            </div>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="waiverEligible" value="true" checked>
                                <span>Eligible for automatic district fee adjustments</span>
                            </label>
                            <div class="app-field">
                                <label class="app-field__label" for="cat-basis">Michigan fee basis note (optional)</label>
                                <input class="app-field__input" id="cat-basis" name="michiganFeeBasisNote" placeholder="Voluntary extracurricular participation">
                            </div>
                            <div class="fee-form-actions">
                                <button type="submit" class="app-button app-button--main">Create catalog item</button>
                            </div>
                        </form>
                    </section>
                @endif
            </div>
        </div>
    `
)
