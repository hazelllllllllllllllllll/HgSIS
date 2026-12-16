@import java.util.Locale
@import org.hydrogen.domain.printing.PrintStudioModels.OptionItem
@import org.hydrogen.domain.printing.PrintStudioModels.PrintStudioSnapshot
@import org.hydrogen.domain.printing.PrintStudioModels.StudioStudentPreview
@import org.hydrogen.web.ui.shell.UiShellContext
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param PrintStudioSnapshot snapshot
@param Long selectedSchoolId = null
@param String selectedGrade = ""
@param String selectedHomeroom = ""
@param String searchQuery = ""
@param String defaultSchoolYearLabel = ""
@param boolean canViewReportCardPackets = false
@param String notice = null
@param String error = null
!{
    var terms = UiShellContext.terminology();
    int initialsFallbackCount = Math.max(0, snapshot.totalMatched() - snapshot.matchedWithPhotos());
    String activeGrade = selectedGrade == null ? "" : selectedGrade.trim();
    String activeHomeroom = selectedHomeroom == null ? "" : selectedHomeroom.trim();
    String activeSearch = searchQuery == null ? "" : searchQuery.trim();
    boolean isFiltered = selectedSchoolId != null || !activeGrade.isEmpty() || !activeHomeroom.isEmpty() || !activeSearch.isEmpty();
    String resolvedSchoolLabel = schoolName;
    if (selectedSchoolId != null) {
        String idStr = selectedSchoolId.toString();
        for (OptionItem opt : snapshot.schools()) {
            if (idStr.equals(opt.value())) {
                resolvedSchoolLabel = opt.label();
                break;
            }
        }
    }
    final String finalSchoolLabel = resolvedSchoolLabel;
}
@template.layout.b3c_shell(
    pageTitle = "Print Studio · CR80 Photo ID Badges",
    districtName = districtName,
    schoolName = finalSchoolLabel,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    heading = "Bulk Print Center",
    extraCss = extraCss,
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${snapshot.totalMatched()}</b> matched students · CR80 Photo ID Badges</span>`,
    pivots = @`@template.printing.pivots(current = "badges", canViewReportCardPackets = canViewReportCardPackets)`,
    main = @`
        <div class="ps-page">
            @if (notice != null && !notice.isBlank())
                <div class="ps-banner ps-banner--ok" role="status" data-toast>
                    <div class="ps-banner__body">
                        @template.layout.icon(name = "check_circle")
                        <div>
                            <p class="ps-banner__title">${notice}</p>
                        </div>
                    </div>
                </div>
            @endif

            @if (error != null && !error.isBlank())
                <div class="ps-banner ps-banner--danger" role="alert">
                    <div class="ps-banner__body">
                        @template.layout.icon(name = "error")
                        <div>
                            <p class="ps-banner__title">${error}</p>
                        </div>
                    </div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="CR80 Photo ID Badge summary">
                <div class="ps-fig--accent">
                    <dt>Matched Students</dt>
                    <dd class="b3c-num">${snapshot.totalMatched()}</dd>
                </div>
                <div class="${snapshot.matchedWithPhotos() > 0 ? "ps-fig--ok" : "ps-fig--neutral"}">
                    <dt>Students With Portraits</dt>
                    <dd class="b3c-num">${snapshot.matchedWithPhotos()}</dd>
                </div>
                <div class="ps-fig--neutral">
                    <dt>Initials Fallback</dt>
                    <dd class="b3c-num">${initialsFallbackCount}</dd>
                </div>
            </dl>

            <section class="b3c-box" aria-labelledby="ps-badges-options-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ps-badges-options-title">@template.layout.icon(name = "badge")CR80 Photo ID Badge Options &amp; Download</h2>
                    <span class="b3c-box__meta">Standard CR80 (3.375 in x 2.125 in) badge PDF</span>
                </div>

                <form method="post" action="/printing/badges/pdf" class="ps-form-grid" data-no-boost>
                    @template.layout.csrf()
                    @if (selectedSchoolId != null)<input type="hidden" name="schoolId" value="${selectedSchoolId}">@endif
                    @if (!activeGrade.isEmpty())<input type="hidden" name="grade" value="${activeGrade}">@endif
                    @if (!activeHomeroom.isEmpty())<input type="hidden" name="homeroom" value="${activeHomeroom}">@endif
                    @if (!activeSearch.isEmpty())<input type="hidden" name="q" value="${activeSearch}">@endif

                    <div class="ps-field">
                        <label class="ps-field__label" for="ps-badge-layout">Card Stock Layout</label>
                        <select class="ps-select" id="ps-badge-layout" name="layoutMode">
                            <option value="SHEET_8UP" selected="true">8-up Letter Sheet (2 x 4 CR80 cut grid)</option>
                            <option value="SINGLE_CR80">Single CR80 Thermal PVC Card Stock (1 per page)</option>
                        </select>
                        <p class="ps-field__hint">Choose 8-up Letter for cardstock cutters or Single CR80 for direct PVC card printers.</p>
                    </div>

                    <div class="ps-field">
                        <label class="ps-field__label" for="ps-badge-year">School Year Label</label>
                        <input class="ps-input b3c-num"
                               id="ps-badge-year"
                               name="schoolYearLabel"
                               type="text"
                               value="${defaultSchoolYearLabel != null ? defaultSchoolYearLabel : ""}"
                               placeholder="e.g. 2026-27"
                               maxlength="40"
                               autocomplete="off">
                        <p class="ps-field__hint">Printed in the badge header alongside the district name.</p>
                    </div>

                    <fieldset class="ps-fieldset ps-form-grid__full">
                        <legend class="ps-fieldset__legend">Card Elements</legend>
                        <div class="ps-check-group">
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="includeBarcode" value="true" checked="true">
                                <span>Include Code-39 ${terms.localIdLabel()} barcode for cafeteria &amp; library scanners</span>
                            </label>
                        </div>
                    </fieldset>

                    <div class="ps-form-actions">
                        <span class="ps-form-actions__summary">
                            Generates CR80 Photo ID Badges for up to <b class="b3c-num">${snapshot.totalMatched()}</b> matched student(s). Students without portraits render a crisp initials badge.
                        </span>
                        <div class="ps-form-actions__buttons">
                            <button type="submit" class="app-button app-button--main" disabled="${snapshot.totalMatched() == 0}">
                                @template.layout.icon(name = "picture_as_pdf")Download Photo ID Badges PDF
                            </button>
                        </div>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="ps-badges-preview-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ps-badges-preview-title">@template.layout.icon(name = "groups")Matched Student Preview</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${snapshot.matchedStudents().size()}</span> shown of <span class="b3c-num">${snapshot.totalMatched()}</span> matched</span>
                </div>

                <form method="get" action="/printing/badges" class="b3c-filter ps-filter" role="search" aria-label="Filter students for Photo ID Badges">
                    <div class="ps-field ps-field--compact">
                        <label class="ps-field__label" for="ps-b-school">${terms.buildingSingular()}</label>
                        <select class="ps-select" id="ps-b-school" name="schoolId">
                            <option value="" selected="${selectedSchoolId == null}">All accessible</option>
                            @for (OptionItem opt : snapshot.schools())
                                <option value="${opt.value()}" selected="${selectedSchoolId != null && selectedSchoolId.toString().equals(opt.value())}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="ps-field ps-field--compact">
                        <label class="ps-field__label" for="ps-b-grade">Grade</label>
                        <select class="ps-select" id="ps-b-grade" name="grade">
                            <option value="" selected="${activeGrade.isEmpty()}">All grades</option>
                            @for (OptionItem opt : snapshot.grades())
                                <option value="${opt.value()}" selected="${opt.value().equals(activeGrade)}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="ps-field ps-field--compact">
                        <label class="ps-field__label" for="ps-b-homeroom">${terms.homeroomLabel()}</label>
                        <select class="ps-select" id="ps-b-homeroom" name="homeroom">
                            <option value="" selected="${activeHomeroom.isEmpty()}">All homerooms</option>
                            @for (OptionItem opt : snapshot.homerooms())
                                <option value="${opt.value()}" selected="${opt.value().equals(activeHomeroom)}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="ps-field ps-field--search">
                        <label class="ps-field__label" for="ps-b-q">Search</label>
                        <input class="ps-input" id="ps-b-q" type="search" name="q" value="${activeSearch}" placeholder="Student name or ${terms.localIdLabel()}" autocomplete="off">
                    </div>
                    <div class="ps-filter__actions">
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "search")Filter</button>
                        @if (isFiltered)
                            <a class="app-button app-button--text" href="/printing/badges">Reset</a>
                        @endif
                    </div>
                </form>

                @if (snapshot.matchedStudents().isEmpty())
                    <p class="b3c-box__empty">No students match the selected badge filters. Adjust the filter criteria above or reset to include all accessible students.</p>
                @else
                    <div class="b3c-box__scroll ps-table-scroll" tabindex="0" role="region" aria-label="Matched students for CR80 Photo ID Badges">
                        <table class="b3c-table-wide ps-table" data-no-row-select>
                            <caption class="b3c-sr-only">Matched students ready for Photo ID Badge printing</caption>
                            <thead>
                                <tr>
                                    <th scope="col">${terms.localIdLabel()}</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">${terms.buildingSingular()}</th>
                                    <th scope="col">${terms.homeroomLabel()}</th>
                                    <th scope="col">Portrait Status</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (StudioStudentPreview st : snapshot.matchedStudents())
                                    <tr>
                                        <td class="b3c-num"><span data-pii-blur>${!st.localId().isBlank() ? st.localId() : "Not on file"}</span></td>
                                        <th scope="row"><a href="/students/${st.studentId()}"><span data-pii-blur>${st.fullName()}</span></a></th>
                                        <td class="b3c-num">${!st.gradeLevel().isBlank() ? st.gradeLevel() : "—"}</td>
                                        <td>${st.schoolName()}</td>
                                        <td>${!st.homeroom().isBlank() ? st.homeroom() : "Unassigned"}</td>
                                        <td>
                                            @if (st.hasPhoto())
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "photo_camera")Portrait Ready</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "person")Initials Fallback</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                    <p class="ps-table-foot">Showing ${snapshot.matchedStudents().size()} of ${snapshot.totalMatched()} matched students — all ${snapshot.totalMatched()} are included in the PDF.</p>
                @endif
            </section>
        </div>
    `
)
