@import java.util.List
@import org.hydrogen.domain.district.DistrictSettingsModels.CampusSummary
@import org.hydrogen.domain.district.DistrictSettingsModels.SchoolSummary
@import org.hydrogen.domain.district.DistrictSettingsModels.SettingsOverviewMetrics
@import org.hydrogen.domain.enrollment.Problem
@import org.hydrogen.web.ui.shell.UiShellContext
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param SettingsOverviewMetrics metrics
@param List<SchoolSummary> schools
@param List<CampusSummary> campuses
@param List<Problem> problems
@param String notice = null
!{var terms = UiShellContext.terminology();}

@template.layout.district_admin_shell(
    pageTitle = terms.buildingPlural(),
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "District Settings",
    activeSection = "schools",
    heading = "Buildings + " + terms.buildingPlural().toLowerCase(java.util.Locale.ROOT),
    extraCss = extraCss,
    stepper = @``,
    headerActions = @``,
    main = @`
    <div class="ds-stack">
        @if (notice != null && !notice.isBlank())
            <div class="ds-banner ds-banner--ok" role="status">
                @template.layout.icon(name = "check")
                <span>${notice}</span>
            </div>
        @endif

        @if (problems != null && !problems.isEmpty())
            <div class="ds-banner ds-banner--error" role="alert">
                @template.layout.icon(name = "warning")
                <div>
                    <div>Could not save school or campus changes:</div>
                    <ul class="ds-errors-list">
                        @for (var problem : problems)
                            <li>${problem.message()}</li>
                        @endfor
                    </ul>
                </div>
            </div>
        @endif

        <dl class="b3c-figures">
            <div>
                <dt>Active ${terms.buildingPlural()}</dt>
                <dd>${metrics.activeSchools()}</dd>
            </div>
            <div>
                <dt>Archived ${terms.buildingPlural()}</dt>
                <dd>${metrics.archivedSchools()}</dd>
            </div>
            <div>
                <dt>Shared campuses</dt>
                <dd>${metrics.activeCampuses()}</dd>
            </div>
            <div>
                <dt>Active students</dt>
                <dd>${metrics.activeStudents()}</dd>
            </div>
        </dl>

        <section class="b3c-box b3c-box--flush">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title">${terms.buildingPlural()}</h2>
                <span class="b3c-box__meta">${schools.size()} total</span>
            </div>
            @if (schools.isEmpty())
                <p class="b3c-box__empty">No ${terms.buildingPlural().toLowerCase(java.util.Locale.ROOT)} are configured yet. Add your first ${terms.buildingSingular().toLowerCase(java.util.Locale.ROOT)} below.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">District buildings</caption>
                            <thead>
                                <tr>
                                    <th scope="col">${terms.buildingSingular()}</th>
                                    <th scope="col">Building type</th>
                                    <th scope="col">State / EEM code</th>
                                    <th scope="col">Campus</th>
                                    <th scope="col">LMS / Track</th>
                                    <th scope="col" class="ds-num">Students</th>
                                    <th scope="col" class="ds-num">Staff</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var s : schools)
                                    <tr>
                                        <td><strong>${s.name()}</strong></td>
                                        <td>${s.entityTypeLabel()}</td>
                                        <td>
                                            @if (s.stateSchoolCode() != null && !s.stateSchoolCode().isBlank())
                                                <span class="ds-code">${s.stateSchoolCode()}</span>
                                            @else
                                                <span class="ds-field__hint">Not set</span>
                                            @endif
                                        </td>
                                        <td>${s.campusName() != null ? s.campusName() : "—"}</td>
                                        <td>
                                            @if (s.lmsEnabled())
                                                <span class="ds-pill ds-pill--active">${s.lmsDisplayLabel()}</span>
                                            @else
                                                <span class="ds-pill">${s.lmsDisplayLabel()}</span>
                                            @endif
                                        </td>
                                        <td class="ds-num">${s.activeStudentCount()}</td>
                                        <td class="ds-num">${s.assignedStaffCount()}</td>
                                        <td>
                                            @if (s.active())
                                                <span class="ds-pill ds-pill--active">Active</span>
                                            @else
                                                <span class="ds-pill ds-pill--inactive">Archived</span>
                                            @endif
                                        </td>
                                        <td>
                                            <div class="ds-row-actions">
                                                <details class="ds-edit-details">
                                                    <summary class="app-button app-button--standard">@template.layout.icon(name = "edit")Edit</summary>
                                                    <div class="ds-edit-panel">
                                                        <form method="post" action="/district/settings/schools/${s.id()}" class="ds-stack">
                                                            @template.layout.csrf()
                                                            <label class="ds-field">
                                                                <span class="ds-field__label">School name</span>
                                                                <input class="ds-input" type="text" name="name" value="${s.name()}" maxlength="200" required>
                                                            </label>
                                                            <label class="ds-field">
                                                                <span class="ds-field__label">Entity type</span>
                                                                <select class="ds-select" name="entityType">
                                                                    <option value="lea_school" selected="${"lea_school".equals(s.entityType())}">Regular LEA School</option>
                                                                    <option value="unique_education_provider" selected="${"unique_education_provider".equals(s.entityType())}">Unique Education Provider (CTE / Center)</option>
                                                                    <option value="early_college" selected="${"early_college".equals(s.entityType())}">Early / Middle College</option>
                                                                </select>
                                                            </label>
                                                            <label class="ds-field">
                                                                <span class="ds-field__label">State / EEM building code</span>
                                                                <input class="ds-input" type="text" name="stateSchoolCode" value="${s.stateSchoolCode() != null ? s.stateSchoolCode() : ""}" maxlength="20">
                                                            </label>
                                                            <label class="ds-field">
                                                                <span class="ds-field__label">Shared campus</span>
                                                                <select class="ds-select" name="campusId">
                                                                    <option value="">None (standalone building)</option>
                                                                    @for (var c : campuses)
                                                                        <option value="${c.id()}" selected="${s.campusId() != null && s.campusId().equals(c.id())}">${c.name()}</option>
                                                                    @endfor
                                                                </select>
                                                            </label>
                                                            <div class="ds-actions">
                                                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save school</button>
                                                            </div>
                                                        </form>
                                                    </div>
                                                </details>

                                                <form method="post" action="/district/settings/schools/${s.id()}/toggle" class="ds-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="active" value="${!s.active()}">
                                                    @if (s.active())
                                                        <button type="submit" class="app-button app-button--text">Archive</button>
                                                    @else
                                                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "restore")Reactivate</button>
                                                    @endif
                                                </form>
                                            </div>
                                        </td>
                                    </tr>
                                @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <section class="b3c-box">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title">Add a School or Building</h2>
                <span class="b3c-box__meta">Available immediately in enrollment, attendance, and staff assignments</span>
            </div>
            <div class="b3c-box__body">
                <form method="post" action="/district/settings/schools" class="ds-stack">
                    @template.layout.csrf()
                    <div class="ds-form-grid">
                        <label class="ds-field">
                            <span class="ds-field__label">School name</span>
                            <input class="ds-input" type="text" name="name" maxlength="200" required placeholder="e.g. Maple Ridge Middle School">
                        </label>
                        <label class="ds-field">
                            <span class="ds-field__label">Building type</span>
                            <select class="ds-select" name="entityType">
                                <option value="lea_school" selected="true">Regular LEA School</option>
                                <option value="unique_education_provider">Unique Education Provider (CTE / Center)</option>
                                <option value="early_college">Early / Middle College</option>
                            </select>
                        </label>
                        <label class="ds-field">
                            <span class="ds-field__label">State / EEM building code (optional)</span>
                            <input class="ds-input" type="text" name="stateSchoolCode" maxlength="20" placeholder="e.g. 04125">
                        </label>
                        <label class="ds-field">
                            <span class="ds-field__label">Shared campus (optional)</span>
                            <select class="ds-select" name="campusId">
                                <option value="">None (standalone building)</option>
                                @for (var c : campuses)
                                    <option value="${c.id()}">${c.name()}</option>
                                @endfor
                            </select>
                        </label>
                    </div>
                    <div class="ds-actions">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add school</button>
                    </div>
                </form>
            </div>
        </section>

        <section class="b3c-box b3c-box--flush">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title">Shared Campuses</h2>
                <span class="b3c-box__meta">Optional multi-building groupings for shared passing times &amp; TSDL reporting</span>
            </div>
            @if (campuses.isEmpty())
                <p class="b3c-box__empty">No shared campuses are configured yet. Add one below if multiple buildings share a campus.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Shared campuses</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Campus</th>
                                    <th scope="col" class="ds-num">Passing minutes</th>
                                    <th scope="col">TSDL mode</th>
                                    <th scope="col" class="ds-num">Schools</th>
                                    <th scope="col">Edit</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var c : campuses)
                                    <tr>
                                        <td><strong>${c.name()}</strong></td>
                                        <td class="ds-num">${c.passingMinutes() != null ? c.passingMinutes() + " min" : "—"}</td>
                                        <td>${c.tsdlModeLabel()}</td>
                                        <td class="ds-num">${c.schoolCount()}</td>
                                        <td>
                                            <details class="ds-edit-details">
                                                <summary class="app-button app-button--standard">@template.layout.icon(name = "edit")Edit</summary>
                                                <div class="ds-edit-panel">
                                                    <form method="post" action="/district/settings/campuses/${c.id()}" class="ds-stack">
                                                        @template.layout.csrf()
                                                        <label class="ds-field">
                                                            <span class="ds-field__label">Campus name</span>
                                                            <input class="ds-input" type="text" name="name" value="${c.name()}" maxlength="200" required>
                                                        </label>
                                                        <label class="ds-field">
                                                            <span class="ds-field__label">Passing minutes (0-120)</span>
                                                            <input class="ds-input" type="number" name="passingMinutes" min="0" max="120" value="${c.passingMinutes() != null ? String.valueOf(c.passingMinutes()) : ""}">
                                                        </label>
                                                        <label class="ds-field">
                                                            <span class="ds-field__label">TSDL reporting mode</span>
                                                            <select class="ds-select" name="tsdlReportingMode">
                                                                <option value="" selected="${c.tsdlReportingMode() == null || c.tsdlReportingMode().isBlank()}">Not set</option>
                                                                <option value="single_entry_pepe" selected="${"single_entry_pepe".equals(c.tsdlReportingMode())}">Single-Entry PEPE</option>
                                                                <option value="multi_entry_facility" selected="${"multi_entry_facility".equals(c.tsdlReportingMode())}">Multi-Entry Facility</option>
                                                            </select>
                                                        </label>
                                                        <div class="ds-actions">
                                                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save campus</button>
                                                        </div>
                                                    </form>
                                                </div>
                                            </details>
                                        </td>
                                    </tr>
                                @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <section class="b3c-box">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title">Add a Shared Campus</h2>
                <span class="b3c-box__meta">Group multiple buildings for shared passing times &amp; TSDL reporting</span>
            </div>
            <div class="b3c-box__body">
                <form method="post" action="/district/settings/campuses" class="ds-stack">
                    @template.layout.csrf()
                    <div class="ds-form-grid--3">
                        <label class="ds-field">
                            <span class="ds-field__label">New campus name</span>
                            <input class="ds-input" type="text" name="name" maxlength="200" required placeholder="e.g. Main K-12 Campus">
                        </label>
                        <label class="ds-field">
                            <span class="ds-field__label">Passing minutes (optional)</span>
                            <input class="ds-input" type="number" name="passingMinutes" min="0" max="120" placeholder="5">
                        </label>
                        <label class="ds-field">
                            <span class="ds-field__label">TSDL reporting mode</span>
                            <select class="ds-select" name="tsdlReportingMode">
                                <option value="">Not set</option>
                                <option value="single_entry_pepe">Single-Entry PEPE</option>
                                <option value="multi_entry_facility">Multi-Entry Facility</option>
                            </select>
                        </label>
                    </div>
                    <div class="ds-actions">
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add")Add campus</button>
                    </div>
                </form>
            </div>
        </section>
    </div>
    `
)
