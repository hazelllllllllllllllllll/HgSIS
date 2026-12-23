@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.pbis.PbisModels.ExpectationRow
@import org.hydrogen.domain.pbis.PbisModels.SchoolAccess
@import org.hydrogen.web.pbis.PbisController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param List<ExpectationRow> expectations
@param String notice = null
@param String error = null
!{final String q = "?schoolId=" + selectedSchoolId;}
!{final long activeCount = expectations.stream().filter(ExpectationRow::active).count();}
@template.layout.b3c_shell(
    pageTitle = "PBIS Expectations",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "PBIS",
    heading = "School PBIS Expectations",
    stepper = @`<span class="b3c-list-meta">${schoolName} · <b class="b3c-num">${activeCount}</b> active · <b class="b3c-num">${expectations.size()}</b> configured</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/pbis/tap${q}">1-Tap Award</a>`,
    pivots = @`
        @template.layout.pivot(label = "Overview", href = "/pbis" + q, current = false)
        @template.layout.pivot(label = "1-Tap Award", href = "/pbis/tap" + q, current = false)
        @template.layout.pivot(label = "School Store", href = "/pbis/store" + q, current = false)
        @template.layout.pivot(label = "Daily CICO", href = "/pbis/cico" + q, current = false)
        @template.layout.pivot(label = "Equity Ratios", href = "/pbis/equity" + q, current = false)
        @template.layout.pivot(label = "Expectations", href = "/pbis/settings" + q, current = true)
    `,
    extraCss = "/css/students.css,/css/pbis.css",
    main = @`
        <div class="pbis-page">
            @if (notice != null && !notice.isBlank())
                <div class="pbis-banner pbis-banner--ok" role="status">
                    <div class="pbis-banner__body"><p class="pbis-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="pbis-banner pbis-banner--danger" role="alert">
                    <div class="pbis-banner__body"><p class="pbis-banner__title">${error}</p></div>
                </div>
            @endif

            @if (schools.size() > 1)
                <form class="b3c-filter" method="get" action="/pbis/settings">
                    <div class="app-field pbis-filter-field">
                        <label class="app-field__label" for="pbis-set-school">School</label>
                        <select class="app-field__select" id="pbis-set-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">Switch school</button>
                </form>
            @endif

            <section class="b3c-box" aria-labelledby="pbis-add-exp-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pbis-add-exp-title">Add school expectation</h2>
                    <span class="b3c-box__meta">Codes are unique per school (e.g. safe, respectful, responsible)</span>
                </div>
                <form class="pbis-form-grid pbis-form-grid--three" method="post" action="/pbis/settings/expectations">
                    @template.layout.csrf()
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                    <div class="app-field">
                        <label class="app-field__label" for="pbis-exp-code">Code</label>
                        <input class="app-field__input" id="pbis-exp-code" type="text" name="code"
                               required maxlength="40" placeholder="e.g. respectful">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="pbis-exp-label">Display label</label>
                        <input class="app-field__input" id="pbis-exp-label" type="text" name="label"
                               required maxlength="120" placeholder="e.g. Be Respectful">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="pbis-exp-pts">Default points</label>
                        <input class="app-field__input b3c-num" id="pbis-exp-pts" type="number" name="defaultPoints"
                               required min="1" max="1000" value="1">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="pbis-exp-color">Badge color</label>
                        <select class="app-field__select" id="pbis-exp-color" name="badgeColor">
                            @for (var c : PbisController.UI_BADGE_COLORS)
                                <option value="${c[0]}">${c[1]}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="pbis-exp-order">Sort order</label>
                        <input class="app-field__input b3c-num" id="pbis-exp-order" type="number" name="sortOrder"
                               min="0" max="9999" value="10">
                    </div>
                    <div class="app-field pbis-form-grid__full">
                        <label class="app-field__label" for="pbis-exp-desc">Description (optional)</label>
                        <input class="app-field__input" id="pbis-exp-desc" type="text" name="description"
                               maxlength="500" placeholder="Observable positive student behaviors for this expectation">
                    </div>
                    <div class="pbis-form-actions">
                        <button type="submit" class="app-button app-button--main">Save expectation</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="pbis-exp-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pbis-exp-list-title">Configured expectations in ${schoolName}</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${expectations.size()}</span> total</span>
                </div>
                @if (expectations.isEmpty())
                    <p class="b3c-box__empty">No PBIS expectations are configured for ${schoolName} yet. Add your first school expectation above.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Configured PBIS expectations">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Configured school PBIS expectations</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Order</th>
                                    <th scope="col">Label</th>
                                    <th scope="col">Code</th>
                                    <th scope="col">Default pts</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var exp : expectations)
                                    !{final String mod = PbisController.badgeCssModifier(exp.badgeColor());}
                                    <tr>
                                        <td class="b3c-num">${exp.sortOrder()}</td>
                                        <td>
                                            <span class="pbis-badge pbis-badge--${mod}">${exp.label()}</span>
                                            @if (exp.description() != null && !exp.description().isBlank())
                                                <div class="b3c-quiet">${exp.description()}</div>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${exp.code()}</td>
                                        <td class="b3c-num"><strong>+${exp.defaultPoints()}</strong></td>
                                        <td>
                                            <span class="b3c-chip ${exp.active() ? "b3c-chip--ok" : "b3c-chip--alert"}">
                                                ${exp.active() ? "Active" : "Inactive"}
                                            </span>
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <form method="post" action="/pbis/settings/expectations" class="pbis-inline-form">
                                                @template.layout.csrf()
                                                <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                <input type="hidden" name="expectationId" value="${exp.id()}">
                                                <input type="hidden" name="toggleActive" value="${!exp.active()}">
                                                <button type="submit" class="app-button app-button--standard">
                                                    ${exp.active() ? "Deactivate" : "Activate"}
                                                </button>
                                            </form>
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
