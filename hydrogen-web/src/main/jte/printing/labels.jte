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
@param boolean canViewReportCardPackets = false
@param String notice = null
@param String error = null
!{
    var terms = UiShellContext.terminology();
    int missingAddressCount = Math.max(0, snapshot.totalMatched() - snapshot.matchedWithAddresses());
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
    pageTitle = "Print Studio · Avery Mailing Labels",
    districtName = districtName,
    schoolName = finalSchoolLabel,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    heading = "Bulk Print Center",
    extraCss = extraCss,
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${snapshot.totalMatched()}</b> matched students · Avery 5160 / 5163 Labels</span>`,
    pivots = @`@template.printing.pivots(current = "labels", canViewReportCardPackets = canViewReportCardPackets)`,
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

            <dl class="b3c-figures" aria-label="Avery mailing labels summary">
                <div class="ps-fig--accent">
                    <dt>Matched Students</dt>
                    <dd class="b3c-num">${snapshot.totalMatched()}</dd>
                </div>
                <div class="${snapshot.matchedWithAddresses() > 0 ? "ps-fig--ok" : "ps-fig--neutral"}">
                    <dt>With Household Address</dt>
                    <dd class="b3c-num">${snapshot.matchedWithAddresses()}</dd>
                </div>
                <div class="${missingAddressCount > 0 ? "ps-fig--warn" : "ps-fig--neutral"}">
                    <dt>Missing Address</dt>
                    <dd class="b3c-num">${missingAddressCount}</dd>
                </div>
            </dl>

            <section class="b3c-box" aria-labelledby="ps-labels-options-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ps-labels-options-title">@template.layout.icon(name = "mail")Avery Mailing Labels Options &amp; Download</h2>
                    <span class="b3c-box__meta">Exact US Letter label geometry for 100% scale printing</span>
                </div>

                <form method="post" action="/printing/labels/pdf" class="ps-form-grid" data-no-boost>
                    @template.layout.csrf()
                    @if (selectedSchoolId != null)<input type="hidden" name="schoolId" value="${selectedSchoolId}">@endif
                    @if (!activeGrade.isEmpty())<input type="hidden" name="grade" value="${activeGrade}">@endif
                    @if (!activeHomeroom.isEmpty())<input type="hidden" name="homeroom" value="${activeHomeroom}">@endif
                    @if (!activeSearch.isEmpty())<input type="hidden" name="q" value="${activeSearch}">@endif

                    <div class="ps-field">
                        <label class="ps-field__label" for="ps-label-format">Label Sheet Stock</label>
                        <select class="ps-select" id="ps-label-format" name="labelFormat">
                            <option value="AVERY_5160" selected="true">Avery 5160 — 30 labels per sheet (3 x 10 · 1 in x 2.625 in)</option>
                            <option value="AVERY_5163">Avery 5163 — 10 labels per sheet (2 x 5 · 2 in x 4 in)</option>
                        </select>
                        <p class="ps-field__hint">Print at Actual Size (100% scale) in your PDF viewer so every label aligns to die-cut edges.</p>
                    </div>

                    <div class="ps-field">
                        <label class="ps-field__label" for="ps-label-mode">Label Content Mode</label>
                        <select class="ps-select" id="ps-label-mode" name="labelMode">
                            <option value="HOUSEHOLD_MAILING" selected="true">Household Mailing (Primary guardian &amp; postal address)</option>
                            <option value="STUDENT_FOLDER">Student Cumulative Folder (Name, ID, grade, school &amp; homeroom)</option>
                        </select>
                        <p class="ps-field__hint">Switch to Student Cumulative Folder to label physical CA-60 folders and welcome packets.</p>
                    </div>

                    <fieldset class="ps-fieldset ps-form-grid__full">
                        <legend class="ps-fieldset__legend">Household Mailing Options</legend>
                        <div class="ps-check-group">
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="skipMissingAddress" value="true" checked>
                                <span>Skip students without a mailing address (${missingAddressCount})</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="deduplicateHouseholds" value="true" checked>
                                <span>One label per household (combine siblings at the same address)</span>
                            </label>
                        </div>
                    </fieldset>

                    <div class="ps-form-actions">
                        <span class="ps-form-actions__summary">
                            <b class="b3c-num">${snapshot.matchedWithAddresses()}</b> students with mailing addresses · <b class="b3c-num">${missingAddressCount}</b> missing
                        </span>
                        <div class="ps-form-actions__buttons">
                            <button type="submit" class="app-button app-button--main" disabled="${snapshot.totalMatched() == 0}">
                                @template.layout.icon(name = "picture_as_pdf")Download Mailing Labels PDF
                            </button>
                        </div>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="ps-labels-preview-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ps-labels-preview-title">@template.layout.icon(name = "folder")Matched Student &amp; Address Preview</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${snapshot.matchedStudents().size()}</span> shown of <span class="b3c-num">${snapshot.totalMatched()}</span> matched</span>
                </div>

                <form method="get" action="/printing/labels" class="b3c-filter ps-filter" role="search" aria-label="Filter students for Mailing Labels">
                    <div class="ps-field ps-field--compact">
                        <label class="ps-field__label" for="ps-l-school">${terms.buildingSingular()}</label>
                        <select class="ps-select" id="ps-l-school" name="schoolId">
                            <option value="" selected="${selectedSchoolId == null}">All accessible</option>
                            @for (OptionItem opt : snapshot.schools())
                                <option value="${opt.value()}" selected="${selectedSchoolId != null && selectedSchoolId.toString().equals(opt.value())}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="ps-field ps-field--compact">
                        <label class="ps-field__label" for="ps-l-grade">Grade</label>
                        <select class="ps-select" id="ps-l-grade" name="grade">
                            <option value="" selected="${activeGrade.isEmpty()}">All grades</option>
                            @for (OptionItem opt : snapshot.grades())
                                <option value="${opt.value()}" selected="${opt.value().equals(activeGrade)}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="ps-field ps-field--compact">
                        <label class="ps-field__label" for="ps-l-homeroom">${terms.homeroomLabel()}</label>
                        <select class="ps-select" id="ps-l-homeroom" name="homeroom">
                            <option value="" selected="${activeHomeroom.isEmpty()}">All homerooms</option>
                            @for (OptionItem opt : snapshot.homerooms())
                                <option value="${opt.value()}" selected="${opt.value().equals(activeHomeroom)}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="ps-field ps-field--search">
                        <label class="ps-field__label" for="ps-l-q">Search</label>
                        <input class="ps-input" id="ps-l-q" type="search" name="q" value="${activeSearch}" placeholder="Student name or ${terms.localIdLabel()}" autocomplete="off">
                    </div>
                    <div class="ps-filter__actions">
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "search")Filter</button>
                        @if (isFiltered)
                            <a class="app-button app-button--text" href="/printing/labels">Reset</a>
                        @endif
                    </div>
                </form>

                @if (snapshot.matchedStudents().isEmpty())
                    <p class="b3c-box__empty">No students match the selected label filters. Adjust the criteria above or reset to view all accessible students.</p>
                @else
                    <div class="b3c-box__scroll ps-table-scroll" tabindex="0" role="region" aria-label="Matched students for Avery Mailing Labels">
                        <table class="b3c-table-wide ps-table" data-no-row-select>
                            <caption class="b3c-sr-only">Matched students and household mailing addresses</caption>
                            <thead>
                                <tr>
                                    <th scope="col">${terms.localIdLabel()}</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">${terms.buildingSingular()}</th>
                                    <th scope="col">Primary Mailing Address</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (StudioStudentPreview st : snapshot.matchedStudents())
                                    <tr>
                                        <td class="b3c-num"><span data-pii-blur>${!st.localId().isBlank() ? st.localId() : "Not on file"}</span></td>
                                        <th scope="row"><a href="/students/${st.studentId()}"><span data-pii-blur>${st.fullName()}</span></a></th>
                                        <td class="b3c-num">${!st.gradeLevel().isBlank() ? st.gradeLevel() : "—"}</td>
                                        <td>${st.schoolName()}</td>
                                        <td>
                                            @if (!st.mailingAddressSummary().isBlank())
                                                <span data-pii-blur>${st.mailingAddressSummary()}</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "warning")Missing Address</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                    <p class="ps-table-foot">Showing ${snapshot.matchedStudents().size()} of ${snapshot.totalMatched()} matched students — full matched set of ${snapshot.totalMatched()} is evaluated for the PDF.</p>
                @endif
            </section>
        </div>
    `
)
