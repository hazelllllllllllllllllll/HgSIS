@import java.util.List
@import org.hydrogen.domain.standards.StandardsModels.CourseMapping
@import org.hydrogen.domain.standards.StandardsModels.CourseOption
@import org.hydrogen.domain.standards.StandardsModels.DomainRow
@import org.hydrogen.domain.standards.StandardsModels.FrameworkRow
@import org.hydrogen.domain.standards.StandardsModels.StandardRow
@import org.hydrogen.domain.standards.StandardsModels.TranslationCoverage
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param long schoolYearId
@param List<FrameworkRow> frameworks
@param Long selectedFrameworkId
@param TranslationCoverage coverage
@param List<DomainRow> domains
@param Long selectedDomainId
@param List<StandardRow> standards
@param List<DomainRow> allDomains
@param List<CourseOption> courses
@param List<CourseMapping> mappings
@param String packName
@param String notice = null
@param String error = null
@template.layout.district_admin_shell(
    pageTitle = "Standards Catalog",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Gradebook",
    activeSection = "standards",
    heading = "Standards Catalog and Course Mapping",
    stepper = @`<span class="b3c-list-meta">K-5 frameworks, translations and course-to-domain mapping</span>`,
    extraCss = "/css/students.css,/css/standards.css",
    main = @`
        <div class="std-page">
            @if (notice != null && !notice.isBlank())
                <div class="std-banner std-banner--ok" role="status"><p class="std-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="std-banner std-banner--danger" role="alert"><p class="std-banner__title">${error}</p></div>
            @endif

            <section class="b3c-box" aria-labelledby="cat-import-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="cat-import-title">Import standards</h2></div>
                <div class="std-bar">
                    <form class="std-inline-form" method="post" action="/district/standards/import-pack">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolYearId" value="${schoolYearId}">
                        <button type="submit" class="app-button app-button--main">Import ${packName}</button>
                    </form>
                    <a class="app-button app-button--standard" href="/district/standards/export.csv">Export all as CSV</a>
                </div>
                <form class="std-form-grid" method="post" action="/district/standards/import-csv" enctype="multipart/form-data">
                    @template.layout.csrf()
                    <input type="hidden" name="schoolYearId" value="${schoolYearId}">
                    <div class="app-field">
                        <label class="app-field__label" for="cat-csv">District standards CSV</label>
                        <input class="app-field__input" id="cat-csv" type="file" name="file" accept=".csv,text/csv" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cat-mode">Action</label>
                        <select class="app-field__select" id="cat-mode" name="mode">
                            <option value="preview">Validate only (preview)</option>
                            <option value="commit">Validate and import</option>
                        </select>
                    </div>
                    <div class="std-form-grid__full">
                        <p class="std-grid__hint">Header: grade_level,domain_code,domain_name_en,standard_code,label_en,label_es,label_ar,label_bn,sort_order. Nothing is imported when any row fails validation.</p>
                    </div>
                    <div class="std-form-actions">
                        <button type="submit" class="app-button app-button--main">Run CSV import</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="cat-fw-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="cat-fw-title">Frameworks</h2></div>
                @if (frameworks.isEmpty())
                    <p class="b3c-box__empty">No frameworks yet. Import the state pack above to create grade K-5 domains and reporting standards.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Standards frameworks table">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Standards frameworks</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Code</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">Name</th>
                                    <th scope="col" class="b3c-table-wide__num">Domains</th>
                                    <th scope="col" class="b3c-table-wide__num">Standards</th>
                                    <th scope="col">Rollup</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (FrameworkRow f : frameworks)
                                    <tr>
                                        <td><a href="/district/standards?frameworkId=${f.id()}">${f.code()}</a></td>
                                        <td class="b3c-num">${f.gradeLevel()}</td>
                                        <td>${f.name()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${f.domainCount()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${f.standardCount()}</td>
                                        <td class="b3c-num">${f.rollupMethod()} (${f.decayRecentWeightPct().toPlainString()}%)</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (selectedFrameworkId != null)
                <section class="b3c-box b3c-box--flush" aria-labelledby="cat-domains-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cat-domains-title">Domains and translations</h2>
                        @if (coverage != null)
                            <span class="b3c-chip b3c-chip--info">Translation coverage: ${coverage.pill()}</span>
                        @endif
                    </div>
                    @if (domains.isEmpty())
                        <p class="b3c-box__empty">No domains are configured in this framework yet.</p>
                    @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Domains and translations table">
                        <table class="b3c-table-wide b3c-table--paired">
                            <caption class="b3c-sr-only">Standards domains and translations</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Domain</th>
                                    <th scope="col">Kind</th>
                                    <th scope="col" class="b3c-table-wide__actions">Translations (es / ar / bn)</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (DomainRow d : domains)
                                    !{String rowKey = "dom-tr-" + d.id();}
                                    <tr class="b3c-inline-row" data-inline-row="${rowKey}">
                                        <td><a href="/district/standards?frameworkId=${selectedFrameworkId}&amp;domainId=${d.id()}">${d.code()}</a> ${d.nameEn()} <span class="b3c-quiet b3c-num">(${d.standardCount()})</span></td>
                                        <td>${d.domainKind()}</td>
                                        <td class="b3c-table-wide__actions">
                                            <span class="b3c-inline-actions">
                                                <button type="button" class="app-button app-button--text" data-inline-edit-toggle="${rowKey}" aria-expanded="false" aria-controls="dom-tr-panel-${d.id()}">@template.layout.icon(name = "edit")Edit translations</button>
                                            </span>
                                        </td>
                                    </tr>
                                    <tr id="dom-tr-panel-${d.id()}" class="b3c-inline-panel" data-inline-panel="${rowKey}" data-inline-owner="${rowKey}" hidden>
                                        <td colspan="3">
                                            <div class="b3c-inline-panel__wrap">
                                                <div class="b3c-inline-panel__head">
                                                    <span class="b3c-inline-panel__title">Domain translations · ${d.code()} ${d.nameEn()}</span>
                                                    <span class="b3c-inline-panel__meta">Spanish, Arabic, and Bengali family-facing labels</span>
                                                </div>
                                                <form method="post" action="/district/standards/translations" data-inline-form="${rowKey}">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="entityType" value="domain">
                                                    <input type="hidden" name="entityId" value="${d.id()}">
                                                    <input type="hidden" name="frameworkId" value="${selectedFrameworkId}">
                                                    <input type="hidden" name="domainId" value="${d.id()}">
                                                    <div class="b3c-inline-grid">
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="dom-es-${d.id()}">Spanish (es)</label>
                                                            <input class="app-field__input" id="dom-es-${d.id()}" type="text" name="es" lang="es" value="${d.translations().getOrDefault("es", "")}">
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="dom-ar-${d.id()}">Arabic (ar)</label>
                                                            <input class="app-field__input" id="dom-ar-${d.id()}" type="text" name="ar" lang="ar" dir="rtl" value="${d.translations().getOrDefault("ar", "")}">
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="dom-bn-${d.id()}">Bengali (bn)</label>
                                                            <input class="app-field__input" id="dom-bn-${d.id()}" type="text" name="bn" lang="bn" value="${d.translations().getOrDefault("bn", "")}">
                                                        </div>
                                                    </div>
                                                    <div class="b3c-inline-panel__foot">
                                                        <span class="b3c-inline-hint">Enter to save · Esc to cancel</span>
                                                        <button type="button" class="app-button app-button--standard b3c-inline-btn" data-inline-edit-cancel="${rowKey}">Cancel</button>
                                                        <button type="submit" class="app-button app-button--main b3c-inline-btn">@template.layout.icon(name = "save")Save</button>
                                                    </div>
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

                @if (selectedDomainId != null)
                    <section class="b3c-box b3c-box--flush" aria-labelledby="cat-std-title">
                        <div class="b3c-box__head"><h2 class="b3c-box__title" id="cat-std-title">Reporting standards</h2></div>
                        @if (standards.isEmpty())
                            <p class="b3c-box__empty">No reporting standards are configured in this domain yet.</p>
                        @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Reporting standards table">
                            <table class="b3c-table-wide b3c-table--paired">
                                <caption class="b3c-sr-only">Reporting standards</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Code</th>
                                        <th scope="col">State reference</th>
                                        <th scope="col">Label (en)</th>
                                        <th scope="col" class="b3c-table-wide__actions">Translations (es / ar / bn)</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (StandardRow s : standards)
                                        !{String rowKey = "std-tr-" + s.id();}
                                        <tr class="b3c-inline-row" data-inline-row="${rowKey}">
                                            <td class="b3c-num">${s.code()}</td>
                                            <td class="b3c-num">${s.stateRefCode() == null ? "—" : s.stateRefCode()}</td>
                                            <td>${s.labelEn()}</td>
                                            <td class="b3c-table-wide__actions">
                                                <span class="b3c-inline-actions">
                                                    <button type="button" class="app-button app-button--text" data-inline-edit-toggle="${rowKey}" aria-expanded="false" aria-controls="std-tr-panel-${s.id()}">@template.layout.icon(name = "edit")Edit translations</button>
                                                </span>
                                            </td>
                                        </tr>
                                        <tr id="std-tr-panel-${s.id()}" class="b3c-inline-panel" data-inline-panel="${rowKey}" data-inline-owner="${rowKey}" hidden>
                                            <td colspan="4">
                                                <div class="b3c-inline-panel__wrap">
                                                    <div class="b3c-inline-panel__head">
                                                        <span class="b3c-inline-panel__title">Standard translations · ${s.code()}</span>
                                                        <span class="b3c-inline-panel__meta">${s.labelEn()}</span>
                                                    </div>
                                                    <form method="post" action="/district/standards/translations" data-inline-form="${rowKey}">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="entityType" value="standard">
                                                        <input type="hidden" name="entityId" value="${s.id()}">
                                                        <input type="hidden" name="frameworkId" value="${selectedFrameworkId}">
                                                        <input type="hidden" name="domainId" value="${selectedDomainId}">
                                                        <div class="b3c-inline-grid">
                                                            <div class="app-field">
                                                                <label class="app-field__label" for="std-es-${s.id()}">Spanish (es)</label>
                                                                <input class="app-field__input" id="std-es-${s.id()}" type="text" name="es" lang="es" value="${s.translations().getOrDefault("es", "")}">
                                                            </div>
                                                            <div class="app-field">
                                                                <label class="app-field__label" for="std-ar-${s.id()}">Arabic (ar)</label>
                                                                <input class="app-field__input" id="std-ar-${s.id()}" type="text" name="ar" lang="ar" dir="rtl" value="${s.translations().getOrDefault("ar", "")}">
                                                            </div>
                                                            <div class="app-field">
                                                                <label class="app-field__label" for="std-bn-${s.id()}">Bengali (bn)</label>
                                                                <input class="app-field__input" id="std-bn-${s.id()}" type="text" name="bn" lang="bn" value="${s.translations().getOrDefault("bn", "")}">
                                                            </div>
                                                        </div>
                                                        <div class="b3c-inline-panel__foot">
                                                            <span class="b3c-inline-hint">Enter to save · Esc to cancel</span>
                                                            <button type="button" class="app-button app-button--standard b3c-inline-btn" data-inline-edit-cancel="${rowKey}">Cancel</button>
                                                            <button type="submit" class="app-button app-button--main b3c-inline-btn">@template.layout.icon(name = "save")Save</button>
                                                        </div>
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
                @endif
            @endif

            <section class="b3c-box" aria-labelledby="cat-map-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="cat-map-title">Course to domain mapping</h2></div>
                <form class="std-form-grid" method="post" action="/district/standards/mappings">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="map-course">Course</label>
                        <select class="app-field__select" id="map-course" name="courseId" required>
                            @for (CourseOption c : courses)
                                <option value="${c.id()}">${c.courseCode()} - ${c.title()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="map-domain">Domain</label>
                        <select class="app-field__select" id="map-domain" name="domainId" required>
                            @for (DomainRow d : allDomains)
                                <option value="${d.id()}">${d.frameworkCode()} / ${d.nameEn()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="map-grade">Applies to grade (blank means every student)</label>
                        <input class="app-field__input" id="map-grade" type="text" name="gradeLevel" maxlength="2" placeholder="e.g. 2">
                    </div>
                    <div class="std-form-actions">
                        <button type="submit" class="app-button app-button--main">Map course</button>
                    </div>
                </form>
                @if (!mappings.isEmpty())
                    <div class="std-table-wrap">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Course to standards framework mappings</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Course</th>
                                    <th scope="col">Framework</th>
                                    <th scope="col">Domain</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (CourseMapping m : mappings)
                                    <tr>
                                        <td>${m.courseCode()} - ${m.courseTitle()}</td>
                                        <td>${m.frameworkCode()}</td>
                                        <td>${m.domainName()}</td>
                                        <td class="b3c-num">${m.appliesToGradeLevel() == null ? "All" : m.appliesToGradeLevel()}</td>
                                        <td class="b3c-table-wide__actions">
                                            <form class="std-inline-form" method="post" action="/district/standards/mappings/${m.id()}/remove">
                                                @template.layout.csrf()
                                                <button type="submit" class="app-button app-button--danger app-button--text">Remove</button>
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
