@import java.util.List
@import org.hydrogen.domain.assets.AssetAccessService.DeskAccess
@import org.hydrogen.domain.assets.AssetModels
@import org.hydrogen.domain.assets.AssetModels.InventoryPageView
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess access
@param InventoryPageView page
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param String selectedCategory = ""
@param String selectedState = ""
@param Long selectedModelId = null
@param boolean loanerPoolOnly = false
@param boolean warrantySoon = false
@param boolean overdueOnly = false
@param String query = ""
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Assets · Inventory",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Assets",
    heading = "Inventory",
    stepper = @`<span class="b3c-list-meta">Fleet catalog · <b>${schoolName}</b></span>`,
    headerActions = @`
        @if (access.canManageCatalog())
            <a class="app-button app-button--standard" href="#ast-import-csv">Import CSV</a>
            <a class="app-button app-button--main" href="#ast-add-asset">@template.layout.icon(name = "add")Add asset</a>
        @endif
    `,
    pivots = @`@template.assets.pivots(access = access, current = "inventory")`,
    extraCss = "/css/assets.css",
    main = @`
        <div class="ast-page">
            @if (notice != null && !notice.isBlank())
                <div class="ast-banner ast-banner--ok" role="status"><p class="ast-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="ast-banner ast-banner--danger" role="alert"><p class="ast-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Fleet summary">
                <div>
                    <dt>Total assets</dt>
                    <dd class="b3c-num">${page.kpis().totalAssets()}</dd>
                </div>
                <div class="ast-fig--ok">
                    <dt>In stock</dt>
                    <dd class="b3c-num">${page.kpis().inStock()}</dd>
                </div>
                <div>
                    <dt>Checked out</dt>
                    <dd class="b3c-num">${page.kpis().checkedOut()}</dd>
                </div>
                <div>
                    <dt>Active loaners</dt>
                    <dd class="b3c-num">${page.kpis().activeLoaners()}</dd>
                </div>
                <div class="ast-fig--warn">
                    <dt>In repair</dt>
                    <dd class="b3c-num">${page.kpis().inRepair()}</dd>
                </div>
                <div class="ast-fig--danger">
                    <dt>Lost or stolen</dt>
                    <dd class="b3c-num">${page.kpis().lostOrStolen()}</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/assets/inventory">
                <div class="app-field ast-filter-field">
                    <label class="app-field__label" for="inv-school">School</label>
                    <select class="app-field__select" id="inv-school" name="schoolId">
                        <option value="">All schools</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.equals(sc.id())}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field ast-filter-field">
                    <label class="app-field__label" for="inv-cat">Category</label>
                    <select class="app-field__select" id="inv-cat" name="category">
                        <option value="">All categories</option>
                        <option value="chromebook" selected="${"chromebook".equals(selectedCategory)}">Chromebook</option>
                        <option value="ipad" selected="${"ipad".equals(selectedCategory)}">iPad</option>
                        <option value="laptop" selected="${"laptop".equals(selectedCategory)}">Managed PC laptop</option>
                        <option value="hotspot" selected="${"hotspot".equals(selectedCategory)}">Hotspot</option>
                        <option value="charger" selected="${"charger".equals(selectedCategory)}">Charger</option>
                        <option value="textbook" selected="${"textbook".equals(selectedCategory)}">Textbook</option>
                        <option value="instrument" selected="${"instrument".equals(selectedCategory)}">Instrument</option>
                        <option value="calculator" selected="${"calculator".equals(selectedCategory)}">Calculator</option>
                        <option value="athletic_gear" selected="${"athletic_gear".equals(selectedCategory)}">Athletic gear</option>
                    </select>
                </div>
                <div class="app-field ast-filter-field">
                    <label class="app-field__label" for="inv-state">State</label>
                    <select class="app-field__select" id="inv-state" name="state">
                        <option value="">All states</option>
                        <option value="in_stock" selected="${"in_stock".equals(selectedState)}">In stock</option>
                        <option value="checked_out" selected="${"checked_out".equals(selectedState)}">Checked out</option>
                        <option value="loaner" selected="${"loaner".equals(selectedState)}">Loaner</option>
                        <option value="in_repair" selected="${"in_repair".equals(selectedState)}">In repair</option>
                        <option value="lost" selected="${"lost".equals(selectedState)}">Lost</option>
                        <option value="stolen" selected="${"stolen".equals(selectedState)}">Stolen</option>
                        <option value="retired" selected="${"retired".equals(selectedState)}">Retired</option>
                    </select>
                </div>
                <div class="app-field ast-filter-field">
                    <label class="app-field__label" for="inv-model">Model</label>
                    <select class="app-field__select" id="inv-model" name="modelId">
                        <option value="">All models</option>
                        @for (var m : page.models())
                            <option value="${m.id()}" selected="${selectedModelId != null && selectedModelId.equals(m.id())}">${m.displayTitle()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field ast-filter-field">
                    <label class="app-field__label" for="inv-q">Search tag, serial, ISBN or ID</label>
                    <input class="app-field__input" id="inv-q" name="q" type="search" value="${query}" placeholder="CB-04193">
                </div>
                <label class="app-check">
                    <input class="app-check__input" type="checkbox" name="loanerPool" value="true" checked="${loanerPoolOnly}">
                    <span>Loaner pool only</span>
                </label>
                <label class="app-check">
                    <input class="app-check__input" type="checkbox" name="warrantySoon" value="true" checked="${warrantySoon}">
                    <span>Warranty ends in 60 days</span>
                </label>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="ast-inv-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ast-inv-table-title">Tracked assets</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${page.assets().size()}</span> shown${overdueOnly ? " · overdue loaners" : ""}</span>
                </div>
                @if (page.assets().isEmpty())
                    <p class="b3c-box__empty">No assets match the current filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Tracked assets table">
                        <table class="b3c-table-wide ast-stack">
                            <caption class="b3c-sr-only">Tracked assets</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Asset tag</th>
                                    <th scope="col">Model</th>
                                    <th scope="col">Category</th>
                                    <th scope="col">State</th>
                                    <th scope="col">Holder or location</th>
                                    <th scope="col">School</th>
                                    <th scope="col">Warranty ends</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var a : page.assets())
                                    <tr>
                                        <td data-label="Asset tag"><a class="b3c-num" href="/assets/items/${a.id()}">${a.assetTag()}</a></td>
                                        <td data-label="Model">${a.modelDisplay()}</td>
                                        <td data-label="Category">${AssetModels.categoryLabel(a.category())}</td>
                                        <td data-label="State">
                                            <span class="b3c-chip ${"in_stock".equals(a.lifecycleState()) ? "b3c-chip--ok" : ("in_repair".equals(a.lifecycleState()) ? "b3c-chip--warn" : (("lost".equals(a.lifecycleState()) || "stolen".equals(a.lifecycleState())) ? "b3c-chip--alert" : "b3c-chip--info"))}">${AssetModels.stateLabel(a.lifecycleState())}</span>
                                        </td>
                                        <td data-label="Holder or location">
                                            @if (a.currentStudentName() != null)
                                                <span data-pii-blur="true">${a.currentStudentName()}</span>
                                                <span class="b3c-quiet b3c-num" data-pii-blur="true">${a.currentStudentSisId()}</span>
                                            @elseif (a.storageLocation() != null)
                                                ${a.storageLocation()}
                                            @else
                                                <span class="b3c-quiet">In stock</span>
                                            @endif
                                        </td>
                                        <td data-label="School">${a.currentSchoolName()}</td>
                                        <td data-label="Warranty ends" class="b3c-num">${a.warrantyExpiresOn() != null ? a.warrantyExpiresOn().toString() : "-"}</td>
                                        <td data-label="Actions" class="b3c-table-wide__actions">
                                            <a class="app-button app-button--text" href="/assets/items/${a.id()}">Open</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (access.canManageCatalog())
                <div class="b3c-forms">
                    <section class="b3c-box" id="ast-add-asset" aria-labelledby="ast-add-asset-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ast-add-asset-title">Add asset</h2>
                            <span class="b3c-box__meta">Serialized or barcoded item</span>
                        </div>
                        <form method="post" action="/assets/inventory/items" class="ast-form-grid">
                            @template.layout.csrf()
                            <div class="app-field">
                                <label class="app-field__label" for="new-asset-tag">Asset tag</label>
                                <input class="app-field__input b3c-num" id="new-asset-tag" name="assetTag" type="text" required placeholder="CB-04193">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="new-asset-serial">Serial number</label>
                                <input class="app-field__input b3c-num" id="new-asset-serial" name="serialNumber" type="text" placeholder="5CD2194K8Q">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="new-asset-model">Model</label>
                                <select class="app-field__select" id="new-asset-model" name="modelId" required>
                                    @for (var m : page.models())
                                        <option value="${m.id()}">${m.displayTitle()} (${AssetModels.categoryLabel(m.category())})</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="new-asset-school">Home school</label>
                                <select class="app-field__select" id="new-asset-school" name="homeSchoolId" required>
                                    @for (var sc : schools)
                                        <option value="${sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="new-asset-funding">Funding source</label>
                                <input class="app-field__input" id="new-asset-funding" name="fundingSource" type="text" placeholder="General Fund or ESSER">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="new-asset-loc">Storage location</label>
                                <input class="app-field__input" id="new-asset-loc" name="storageLocation" type="text" placeholder="Cart 4B">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="new-asset-purch">Purchased on</label>
                                <input class="app-field__input b3c-num" id="new-asset-purch" name="purchasedOn" type="date">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="new-asset-warr">Warranty expires on</label>
                                <input class="app-field__input b3c-num" id="new-asset-warr" name="warrantyExpiresOn" type="date">
                            </div>
                            <label class="app-check ast-form-grid__full">
                                <input class="app-check__input" type="checkbox" name="loanerPool" value="true">
                                <span>Include in loaner pool</span>
                            </label>
                            <div class="ast-form-actions">
                                <button type="submit" class="app-button app-button--main">Add asset</button>
                            </div>
                        </form>
                    </section>

                    <section class="b3c-box" aria-labelledby="ast-add-model-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ast-add-model-title">Add catalog model</h2>
                            <span class="b3c-box__meta">Shared across buildings</span>
                        </div>
                        <form method="post" action="/assets/inventory/models" class="ast-form-grid">
                            @template.layout.csrf()
                            <div class="app-field">
                                <label class="app-field__label" for="new-m-cat">Category</label>
                                <select class="app-field__select" id="new-m-cat" name="category" required>
                                    <option value="chromebook">Chromebook</option>
                                    <option value="ipad">iPad</option>
                                    <option value="laptop">Managed PC laptop</option>
                                    <option value="hotspot">Hotspot</option>
                                    <option value="charger">Charger</option>
                                    <option value="textbook">Textbook</option>
                                    <option value="instrument">Instrument</option>
                                    <option value="calculator">Calculator</option>
                                    <option value="athletic_gear">Athletic gear</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="new-m-mfg">Manufacturer or publisher</label>
                                <input class="app-field__input" id="new-m-mfg" name="manufacturer" type="text" placeholder="HP">
                            </div>
                            <div class="app-field ast-form-grid__full">
                                <label class="app-field__label" for="new-m-name">Model or title</label>
                                <input class="app-field__input" id="new-m-name" name="modelName" type="text" required placeholder="Chromebook 11 G9 EE">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="new-m-repl">Replacement cost ($)</label>
                                <input class="app-field__input b3c-num" id="new-m-repl" name="replacementDollars" type="text" inputmode="decimal" value="285.00">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="new-m-chg">Charger cost ($)</label>
                                <input class="app-field__input b3c-num" id="new-m-chg" name="chargerDollars" type="text" inputmode="decimal" value="35.00">
                            </div>
                            <div class="app-field ast-form-grid__full">
                                <label class="app-field__label" for="new-m-isbn">ISBN-13 (optional for textbooks)</label>
                                <input class="app-field__input b3c-num" id="new-m-isbn" name="isbn13" type="text">
                            </div>
                            <div class="ast-form-actions">
                                <button type="submit" class="app-button app-button--standard">Save model</button>
                            </div>
                        </form>
                    </section>
                </div>

                <section class="b3c-box" id="ast-import-csv" aria-labelledby="ast-import-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ast-import-title">Bulk import catalog CSV</h2>
                        <span class="b3c-box__meta">Headers: asset_tag, serial_number, category, manufacturer, model_name, replacement_cost_dollars</span>
                    </div>
                    <form method="post" action="/assets/inventory/import" enctype="multipart/form-data" class="ast-form-grid">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="imp-school">Target school</label>
                            <select class="app-field__select" id="imp-school" name="schoolId" required>
                                @for (var sc : schools)
                                    <option value="${sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="imp-file">Catalog CSV file</label>
                            <input class="app-field__input" id="imp-file" name="file" type="file" accept=".csv" required>
                        </div>
                        <div class="ast-form-actions">
                            <button type="submit" class="app-button app-button--standard">Import CSV</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
