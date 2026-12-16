@import java.util.List
@import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiDashboardSnapshot
@import org.hydrogen.domain.cepi.CepiWorkbenchModels.EemEntityView
@import org.hydrogen.web.cepi.CepiWorkbenchController
@import org.hydrogen.web.cepi.CepiWorkbenchController.SchoolOption
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param CepiDashboardSnapshot snapshot
@param List<EemEntityView> entities
@param List<SchoolOption> schools
@param String notice = null
@param String error = null

@template.layout.b3c_shell(
    pageTitle = "CEPI EEM Entities",
    districtName = districtName,
    schoolName = CepiWorkbenchController.schoolContextLabel(snapshot),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "CEPI State Reporting",
    heading = "Educational Entity Master (EEM) Catalog",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.cepi.pivots(activeTab = "eem")`,
    headerActions = @`
        @if (snapshot.canManage())
            <form method="post" action="/state-reporting/cepi/eem/sync-schools" class="cepi-inline-form">
                @template.layout.csrf()
                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "sync")Sync from District Buildings</button>
            </form>
            <a class="app-button app-button--main" href="#upsert-eem-entity">@template.layout.icon(name = "add")Add / Update EEM Entity</a>
        @endif
    `,
    main = @`
    <div class="cepi-page">
        @if (notice != null && !notice.isBlank())
            <div class="cepi-banner cepi-banner--ok" role="status" data-toast>
                <div class="cepi-banner__body">
                    @template.layout.icon(name = "check")
                    <div>
                        <p class="cepi-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="cepi-banner cepi-banner--danger" role="alert">
                <div class="cepi-banner__body">
                    @template.layout.icon(name = "warning")
                    <div>
                        <p class="cepi-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <section class="cepi-callout" aria-labelledby="cepi-eem-sync-title">
            <div class="cepi-callout__copy">
                <h2 class="cepi-callout__title" id="cepi-eem-sync-title">@template.layout.icon(name = "school")Michigan Educational Entity Master (EEM) Alignment</h2>
                <p class="cepi-callout__text">Maintain 5-digit district and building codes used in CEPI MSDS, TSDL, Early Childhood, and REP XML submissions. Syncing pulls current district and building codes directly from district topology.</p>
            </div>
            @if (snapshot.canManage())
                <div class="cepi-callout__actions">
                    <form method="post" action="/state-reporting/cepi/eem/sync-schools" class="cepi-inline-form">
                        @template.layout.csrf()
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "sync")Sync from District Buildings</button>
                    </form>
                </div>
            @endif
        </section>

        <section class="b3c-box b3c-box--flush" aria-labelledby="cepi-eem-table-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="cepi-eem-table-title">EEM Entity Catalog</h2>
                <span class="b3c-box__meta b3c-num">${entities != null ? entities.size() : 0} entities</span>
            </div>

            @if (entities == null || entities.isEmpty())
                <p class="b3c-box__empty">No EEM entities registered yet. Sync from district buildings or add an entity code below.</p>
            @else
                <div class="cepi-table-scroll">
                    <table class="b3c-table-wide cepi-table" data-no-row-select>
                        <caption class="b3c-sr-only">EEM entities</caption>
                        <thead>
                            <tr>
                                <th scope="col">Entity Code</th>
                                <th scope="col">Entity Name</th>
                                <th scope="col">Entity Type</th>
                                <th scope="col">Parent District</th>
                                <th scope="col">Linked Building</th>
                                <th scope="col">Grade Range</th>
                                <th scope="col">Status</th>
                                <th scope="col">Updated</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (EemEntityView entity : entities)
                                <tr>
                                    <th scope="row"><code class="cepi-code b3c-num">${entity.entityCode()}</code></th>
                                    <td><span class="cepi-cell-primary">${entity.entityName()}</span></td>
                                    <td><span class="b3c-chip">${CepiWorkbenchController.formatEntityType(entity.entityType())}</span></td>
                                    <td>
                                        @if (entity.parentDistrictCode() != null && !entity.parentDistrictCode().isBlank())
                                            <code class="cepi-code b3c-num">${entity.parentDistrictCode()}</code>
                                        @else
                                            <span class="b3c-quiet">—</span>
                                        @endif
                                    </td>
                                    <td>${entity.schoolName() != null && !entity.schoolName().isBlank() ? entity.schoolName() : "—"}</td>
                                    <td class="b3c-num">${entity.gradeRange() != null && !entity.gradeRange().isBlank() ? entity.gradeRange() : "—"}</td>
                                    <td>
                                        @if (entity.active())
                                            <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                                        @else
                                            <span class="b3c-chip">Inactive</span>
                                        @endif
                                    </td>
                                    <td class="b3c-num">${CepiWorkbenchController.formatTimestamp(entity.updatedAt())}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        @if (snapshot.canManage())
            <section class="b3c-box" id="upsert-eem-entity" aria-labelledby="cepi-eem-form-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cepi-eem-form-title">Add or Update EEM Entity</h2>
                    <span class="b3c-box__meta">Matching entity codes update in place</span>
                </div>
                <form method="post" action="/state-reporting/cepi/eem" class="cepi-stack">
                    @template.layout.csrf()
                    <div class="cepi-form-grid cepi-form-grid--3">
                        <label class="cepi-field">
                            <span class="cepi-field__label">EEM Entity Code</span>
                            <input class="cepi-input" type="text" name="entityCode" required maxlength="16" placeholder="e.g. 05400">
                            <span class="cepi-field__hint">5-digit Michigan CEPI EEM code.</span>
                        </label>
                        <label class="cepi-field">
                            <span class="cepi-field__label">Entity Name</span>
                            <input class="cepi-input" type="text" name="entityName" required maxlength="200" placeholder="e.g. Oakridge High School">
                        </label>
                        <label class="cepi-field">
                            <span class="cepi-field__label">Entity Type</span>
                            <select class="cepi-select" name="entityType" required>
                                <option value="school_building">School Building</option>
                                <option value="lea_district">District (LEA)</option>
                                <option value="psa_district">Public School Academy (PSA)</option>
                                <option value="isd">ISD / ESA</option>
                                <option value="program">Program / Center</option>
                            </select>
                        </label>
                        <label class="cepi-field">
                            <span class="cepi-field__label">Parent District Code (optional)</span>
                            <input class="cepi-input" type="text" name="parentDistrictCode" maxlength="16" value="${snapshot.districtEemCode() != null ? snapshot.districtEemCode() : ""}" placeholder="e.g. 82140">
                        </label>
                        <label class="cepi-field">
                            <span class="cepi-field__label">Linked District School (optional)</span>
                            <select class="cepi-select" name="schoolId">
                                <option value="">None (external or district-level)</option>
                                @for (SchoolOption school : schools)
                                    <option value="${school.id()}">${school.name()}@if (school.stateSchoolCode() != null && !school.stateSchoolCode().isBlank()) (${school.stateSchoolCode()})@endif</option>
                                @endfor
                            </select>
                        </label>
                        <label class="cepi-field">
                            <span class="cepi-field__label">Grade Range (optional)</span>
                            <input class="cepi-input" type="text" name="gradeRange" maxlength="32" placeholder="e.g. 09-12 or K-05">
                        </label>
                    </div>
                    <div class="cepi-checks-row">
                        <label class="cepi-check-label">
                            <input type="checkbox" name="active" value="true" checked>
                            <span>Active in Michigan EEM reporting catalog</span>
                        </label>
                    </div>
                    <div class="cepi-form-actions">
                        <span class="cepi-field__hint">Active EEM entity mappings are verified automatically during CEPI pre-flight XML validation.</span>
                        <div class="cepi-form-actions__group">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save EEM Entity</button>
                        </div>
                    </div>
                </form>
            </section>
        @endif
    </div>
    `
)
