@import java.util.Locale
@import org.hydrogen.domain.printing.StudentPrintPacketModels.OptionItem
@import org.hydrogen.domain.printing.StudentPrintPacketModels.PrintCenterSnapshot
@import org.hydrogen.domain.printing.StudentPrintPacketModels.PrintableStudentPacket
@import org.hydrogen.domain.printing.StudentPrintPacketModels.SortOrder
@import org.hydrogen.web.ui.shell.UiShellContext
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PrintCenterSnapshot snapshot
@param Long selectedSchoolId
@param Long selectedSchoolYearId
@param Long selectedTermId
@param String selectedGrade
@param Long selectedHomeroomId
@param SortOrder selectedSortBy
@param String searchQuery
@param int withSchedulesCount
@param int homeroomGroupCount
@param boolean canViewReportCardPackets
@param String errorMessage = null
!{
    var terms = UiShellContext.terminology();
    String selectedSchoolLabel = "All " + terms.buildingPlural().toLowerCase(Locale.ROOT);
    if (selectedSchoolId != null) {
        String idStr = selectedSchoolId.toString();
        for (OptionItem opt : snapshot.schools()) {
            if (idStr.equals(opt.value())) {
                selectedSchoolLabel = opt.label();
                break;
            }
        }
    }
    String sortLabel = selectedSortBy == SortOrder.GRADE
            ? "Grade"
            : (selectedSortBy == SortOrder.LAST_NAME ? "Last Name" : terms.homeroomLabel());
    String yearQuerySuffix = selectedSchoolYearId != null ? "?schoolYearId=" + selectedSchoolYearId + (selectedTermId != null ? "&termId=" + selectedTermId : "") : (selectedTermId != null ? "?termId=" + selectedTermId : "");
}
@template.layout.b3c_shell(
    pageTitle = "Bulk Print Center · Student Schedules",
    districtName = districtName,
    schoolName = selectedSchoolLabel,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    heading = "Bulk Print Center",
    extraCss = "/css/printing.css",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${snapshot.totalMatched()}</b> matched students · ${snapshot.schoolYearName().isBlank() ? "Current year" : snapshot.schoolYearName()}</span>`,
    pivots = @`@template.printing.pivots(current = "schedules", canViewReportCardPackets = canViewReportCardPackets)`,
    main = @`
        <div class="prt-page">
            @if (errorMessage != null && !errorMessage.isBlank())
                <div class="prt-banner prt-banner--danger" role="alert">
                    <div class="prt-banner__body">
                        @template.layout.icon(name = "error")
                        <div>
                            <p class="prt-banner__title">We couldn't build that print packet right now</p>
                            <p class="prt-banner__text">${errorMessage}</p>
                        </div>
                    </div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Student schedules print summary">
                <div class="prt-fig--accent">
                    <dt>Matched students</dt>
                    <dd class="b3c-num">${snapshot.totalMatched()}</dd>
                </div>
                <div class="${withSchedulesCount > 0 ? "prt-fig--ok" : ""}">
                    <dt>With schedules</dt>
                    <dd class="b3c-num">${withSchedulesCount}</dd>
                </div>
                <div>
                    <dt>${terms.homeroomLabel()} groups</dt>
                    <dd class="b3c-num">${homeroomGroupCount}</dd>
                </div>
            </dl>

            <section class="b3c-box" aria-labelledby="prt-sched-options-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="prt-sched-options-title">@template.layout.icon(name = "article")Packet Options &amp; Print Actions</h2>
                    <span class="b3c-box__meta">Sorted by ${sortLabel}@if (!snapshot.termLabel().isBlank()) · ${snapshot.termLabel()}@endif</span>
                </div>
                <form method="post" action="/printing/schedules/pdf" class="prt-form-grid">
                    @template.layout.csrf()
                    @if (selectedSchoolId != null)<input type="hidden" name="schoolId" value="${selectedSchoolId}">@endif
                    @if (selectedSchoolYearId != null)<input type="hidden" name="schoolYearId" value="${selectedSchoolYearId}">@endif
                    @if (selectedTermId != null)<input type="hidden" name="termId" value="${selectedTermId}">@endif
                    @if (selectedGrade != null && !selectedGrade.isBlank())<input type="hidden" name="gradeLevel" value="${selectedGrade}">@endif
                    @if (selectedHomeroomId != null)<input type="hidden" name="homeroomSectionId" value="${selectedHomeroomId}">@endif
                    <input type="hidden" name="sortBy" value="${selectedSortBy.name()}">
                    @if (searchQuery != null && !searchQuery.isBlank())<input type="hidden" name="q" value="${searchQuery}">@endif

                    <div class="app-field">
                        <label class="app-field__label" for="prt-sched-layout">Page layout</label>
                        <select class="app-field__select" id="prt-sched-layout" name="layoutMode">
                            <option value="ONE_PER_PAGE">1 student per page (Full page)</option>
                            <option value="TWO_UP">2 students per page (Half-sheet, saves paper)</option>
                        </select>
                        <p class="prt-field-hint">Half-sheet mode places two schedules per Letter page with a dashed cut line.</p>
                    </div>

                    <fieldset class="prt-fieldset">
                        <legend class="prt-fieldset__legend">Included sections</legend>
                        <div class="prt-check-group">
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="includeHomeroomDividers" value="true" checked="${selectedSortBy == SortOrder.HOMEROOM}">
                                <span>Insert ${terms.homeroomLabel()} divider sheets</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="includeBusSummary" value="true" checked>
                                <span>Include bus route &amp; stop</span>
                            </label>
                        </div>
                    </fieldset>

                    <div class="prt-form-actions">
                        <span class="prt-form-actions__summary">
                            Bulk packet includes all <b class="b3c-num">${snapshot.totalMatched()}</b> matched student(s) using the filters below.
                        </span>
                        <div class="prt-form-actions__buttons">
                            <button type="submit"
                                    class="app-button app-button--standard"
                                    formaction="/printing/schedules/preview"
                                    formtarget="_blank"
                                    disabled="${snapshot.totalMatched() == 0}">
                                @template.layout.icon(name = "visibility")Browser Print Preview
                            </button>
                            <button type="submit"
                                    class="app-button app-button--main"
                                    disabled="${snapshot.totalMatched() == 0}">
                                @template.layout.icon(name = "picture_as_pdf")Download PDF Packet
                            </button>
                        </div>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="prt-sched-roster-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="prt-sched-roster-title">Matched Students</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${snapshot.students().size()}</span> shown of <span class="b3c-num">${snapshot.totalMatched()}</span> matched</span>
                </div>

                <form method="get" action="/printing" class="prt-filter-bar" role="search" aria-label="Filter students for schedule packet">
                    <div class="app-field">
                        <label class="app-field__label" for="prt-f-school">${terms.buildingSingular()}</label>
                        <select class="app-field__select" id="prt-f-school" name="schoolId">
                            <option value="" selected="${selectedSchoolId == null}">All accessible</option>
                            @for (OptionItem opt : snapshot.schools())
                                <option value="${opt.value()}" selected="${selectedSchoolId != null && selectedSchoolId.toString().equals(opt.value())}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="prt-f-year">School Year</label>
                        <select class="app-field__select" id="prt-f-year" name="schoolYearId">
                            @for (OptionItem opt : snapshot.schoolYears())
                                <option value="${opt.value()}" selected="${selectedSchoolYearId != null && selectedSchoolYearId.toString().equals(opt.value())}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="prt-f-term">${terms.markingPeriodSingular()}</label>
                        <select class="app-field__select" id="prt-f-term" name="termId">
                            <option value="" selected="${selectedTermId == null}">All active terms</option>
                            @for (OptionItem opt : snapshot.terms())
                                <option value="${opt.value()}" selected="${selectedTermId != null && selectedTermId.toString().equals(opt.value())}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="prt-f-grade">Grade</label>
                        <select class="app-field__select" id="prt-f-grade" name="gradeLevel">
                            <option value="" selected="${selectedGrade == null || selectedGrade.isBlank()}">All grades</option>
                            @for (String grade : snapshot.grades())
                                <option value="${grade}" selected="${grade.equals(selectedGrade)}">${grade}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="prt-f-homeroom">${terms.homeroomLabel()}</label>
                        <select class="app-field__select" id="prt-f-homeroom" name="homeroomSectionId">
                            <option value="" selected="${selectedHomeroomId == null}">All homerooms</option>
                            @for (OptionItem opt : snapshot.homerooms())
                                <option value="${opt.value()}" selected="${selectedHomeroomId != null && selectedHomeroomId.toString().equals(opt.value())}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="prt-f-sort">Sort order</label>
                        <select class="app-field__select" id="prt-f-sort" name="sortBy">
                            <option value="HOMEROOM" selected="${selectedSortBy == SortOrder.HOMEROOM}">${terms.homeroomLabel()}</option>
                            <option value="GRADE" selected="${selectedSortBy == SortOrder.GRADE}">Grade</option>
                            <option value="LAST_NAME" selected="${selectedSortBy == SortOrder.LAST_NAME}">Last Name</option>
                        </select>
                    </div>
                    <div class="app-field prt-filter-search">
                        <label class="app-field__label" for="prt-f-q">Search</label>
                        <input class="app-field__input" id="prt-f-q" type="search" name="q" value="${searchQuery != null ? searchQuery : ""}" placeholder="Student name or ${terms.localIdLabel()}" autocomplete="off">
                    </div>
                    <div class="prt-filter-bar__actions">
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "search")Filter</button>
                        <a class="app-button app-button--text" href="/printing">Reset</a>
                    </div>
                </form>

                @if (snapshot.students().isEmpty())
                    <p class="b3c-box__empty">No students match the current print filters. Adjust the filters above or reset to view all accessible students.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Matched students for schedule packet">
                        <table class="b3c-table-wide prt-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Matched students ready for schedule printing</caption>
                            <thead>
                                <tr>
                                    <th scope="col">${terms.localIdLabel()}</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">${terms.buildingSingular()}</th>
                                    <th scope="col">${terms.homeroomLabel()}</th>
                                    <th scope="col" class="b3c-table-wide__num">Classes</th>
                                    <th scope="col" class="b3c-table-wide__actions">Individual Print</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (PrintableStudentPacket st : snapshot.students())
                                    <tr>
                                        <td class="b3c-num" data-label="${terms.localIdLabel()}"><span data-pii-blur>${st.localId() != null && !st.localId().isBlank() ? st.localId() : "Not on file"}</span></td>
                                        <th scope="row" data-label="Student"><a href="/students/${st.studentId()}/schedule"><span data-pii-blur>${st.displayName()}</span></a></th>
                                        <td class="b3c-num" data-label="Grade">${st.gradeLevel() != null && !st.gradeLevel().isBlank() ? st.gradeLevel() : "—"}</td>
                                        <td data-label="${terms.buildingSingular()}">${st.schoolName()}</td>
                                        <td data-label="${terms.homeroomLabel()}">${st.homeroomLabel() != null && !st.homeroomLabel().isBlank() ? st.homeroomLabel() : "Unassigned"}</td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Classes">${st.schedule().size()}</td>
                                        <td class="b3c-table-wide__actions" data-label="Individual Print">
                                            <span class="prt-row-actions">
                                                <a class="app-button app-button--text" href="/students/${st.studentId()}/schedule/pdf${yearQuerySuffix}">@template.layout.icon(name = "picture_as_pdf")PDF</a>
                                                <a class="app-button app-button--text" href="/students/${st.studentId()}/schedule/print${yearQuerySuffix}" target="_blank" rel="noopener">@template.layout.icon(name = "visibility")Preview</a>
                                            </span>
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
