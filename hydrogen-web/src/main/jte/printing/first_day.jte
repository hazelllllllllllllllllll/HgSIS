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
@param int portalReadyCount
@param int preProvisioningCount
@param String defaultPortalUrl
@param String defaultSchoolPhone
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
    String yearQuerySuffix = selectedSchoolYearId != null ? "?schoolYearId=" + selectedSchoolYearId + (selectedTermId != null ? "&termId=" + selectedTermId : "") : (selectedTermId != null ? "?termId=" + selectedTermId : "");
}
@template.layout.b3c_shell(
    pageTitle = "Bulk Print Center · First Day Sheets",
    districtName = districtName,
    schoolName = selectedSchoolLabel,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    heading = "Bulk Print Center",
    extraCss = "/css/printing.css",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${snapshot.totalMatched()}</b> matched students · ${snapshot.schoolYearName().isBlank() ? "Current year" : snapshot.schoolYearName()}</span>`,
    pivots = @`@template.printing.pivots(current = "first-day", canViewReportCardPackets = canViewReportCardPackets)`,
    main = @`
        <div class="prt-page">
            @if (errorMessage != null && !errorMessage.isBlank())
                <div class="prt-banner prt-banner--danger" role="alert">
                    <div class="prt-banner__body">
                        @template.layout.icon(name = "error")
                        <div>
                            <p class="prt-banner__title">We couldn't build First Day Sheets right now</p>
                            <p class="prt-banner__text">${errorMessage}</p>
                        </div>
                    </div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="First Day Sheets print summary">
                <div class="prt-fig--accent">
                    <dt>Matched students</dt>
                    <dd class="b3c-num">${snapshot.totalMatched()}</dd>
                </div>
                <div class="${portalReadyCount > 0 ? "prt-fig--ok" : ""}">
                    <dt>Portal logins ready</dt>
                    <dd class="b3c-num">${portalReadyCount}</dd>
                </div>
                <div class="${preProvisioningCount > 0 ? "prt-fig--warn" : ""}">
                    <dt>Pre-provisioning (no login yet)</dt>
                    <dd class="b3c-num">${preProvisioningCount}</dd>
                </div>
            </dl>

            <section class="b3c-box" aria-labelledby="prt-fd-options-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="prt-fd-options-title">@template.layout.icon(name = "description")First Day Sheet Content &amp; Onboarding Options</h2>
                    <span class="b3c-box__meta">All-in-one welcome sheet with schedule, dismissal summary, and portal sign-in guide</span>
                </div>
                <form method="post" action="/printing/first-day/pdf" class="prt-form-grid">
                    @template.layout.csrf()
                    @if (selectedSchoolId != null)<input type="hidden" name="schoolId" value="${selectedSchoolId}">@endif
                    @if (selectedSchoolYearId != null)<input type="hidden" name="schoolYearId" value="${selectedSchoolYearId}">@endif
                    @if (selectedTermId != null)<input type="hidden" name="termId" value="${selectedTermId}">@endif
                    @if (selectedGrade != null && !selectedGrade.isBlank())<input type="hidden" name="gradeLevel" value="${selectedGrade}">@endif
                    @if (selectedHomeroomId != null)<input type="hidden" name="homeroomSectionId" value="${selectedHomeroomId}">@endif
                    <input type="hidden" name="sortBy" value="${selectedSortBy.name()}">
                    @if (searchQuery != null && !searchQuery.isBlank())<input type="hidden" name="q" value="${searchQuery}">@endif

                    <fieldset class="prt-fieldset prt-form-grid__full">
                        <legend class="prt-fieldset__legend">Sections to include on each student handout</legend>
                        <div class="prt-check-group">
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="includeSchedule" value="true" checked>
                                <span>Include daily class schedule</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="includeBusSummary" value="true" checked>
                                <span>Include bus / dismissal summary</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="includeLoginGuide" value="true" checked>
                                <span>Include "How to Log In" portal guide</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="includeAppBox" value="true" checked>
                                <span>Include "Get the Mobile App" box (Coming Soon)</span>
                            </label>
                        </div>
                    </fieldset>

                    <div class="app-field">
                        <label class="app-field__label" for="prt-fd-heading">Welcome heading</label>
                        <input class="app-field__input"
                               id="prt-fd-heading"
                               name="welcomeHeading"
                               type="text"
                               value="Welcome to School · First Day Sheet"
                               maxlength="120"
                               autocomplete="off">
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="prt-fd-portal">Portal web address</label>
                        <input class="app-field__input app-code"
                               id="prt-fd-portal"
                               name="portalUrl"
                               type="text"
                               value="${defaultPortalUrl}"
                               maxlength="240"
                               autocomplete="off">
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="prt-fd-phone">School phone (optional)</label>
                        <input class="app-field__input"
                               id="prt-fd-phone"
                               name="schoolPhone"
                               type="text"
                               value="${defaultSchoolPhone}"
                               placeholder="(555) 010-2000"
                               maxlength="60"
                               autocomplete="off">
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="prt-fd-attendance">Attendance line (optional)</label>
                        <input class="app-field__input"
                               id="prt-fd-attendance"
                               name="attendanceLine"
                               type="text"
                               value=""
                               placeholder="(555) 010-2001"
                               maxlength="60"
                               autocomplete="off">
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="prt-fd-app-title">Mobile app box title</label>
                        <input class="app-field__input"
                               id="prt-fd-app-title"
                               name="appBoxTitle"
                               type="text"
                               value="Hydrogen Mobile App — Coming Soon"
                               maxlength="120"
                               autocomplete="off">
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="prt-fd-app-msg">Mobile app message</label>
                        <input class="app-field__input"
                               id="prt-fd-app-msg"
                               name="appBoxMessage"
                               type="text"
                               value="Our mobile app for iOS and Android is on the way. Until it launches, open the portal link on your phone and tap Add to Home Screen."
                               maxlength="280"
                               autocomplete="off">
                    </div>

                    <div class="app-field prt-form-grid__full">
                        <label class="app-field__label" for="prt-fd-message">Welcome message for students &amp; families</label>
                        <textarea class="app-field__input prt-textarea"
                                  id="prt-fd-message"
                                  name="welcomeMessage"
                                  maxlength="500">Welcome back! Keep this sheet handy during your first week to check your classes, room numbers, dismissal bus route, and Student Portal sign-in instructions.</textarea>
                    </div>

                    <div class="prt-form-actions">
                        <span class="prt-form-actions__summary">
                            Generates one personalized First Day Sheet per page for all <b class="b3c-num">${snapshot.totalMatched()}</b> matched student(s).
                        </span>
                        <div class="prt-form-actions__buttons">
                            <button type="submit"
                                    class="app-button app-button--standard"
                                    formaction="/printing/first-day/preview"
                                    formtarget="_blank"
                                    disabled="${snapshot.totalMatched() == 0}">
                                @template.layout.icon(name = "visibility")Browser Print Preview
                            </button>
                            <button type="submit"
                                    class="app-button app-button--main"
                                    disabled="${snapshot.totalMatched() == 0}">
                                @template.layout.icon(name = "picture_as_pdf")Download First Day PDFs
                            </button>
                        </div>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="prt-fd-roster-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="prt-fd-roster-title">Matched Students</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${snapshot.students().size()}</span> shown of <span class="b3c-num">${snapshot.totalMatched()}</span> matched</span>
                </div>

                <form method="get" action="/printing" class="prt-filter-bar" role="search" aria-label="Filter students for First Day Sheets">
                    <input type="hidden" name="tab" value="first-day">
                    <div class="app-field">
                        <label class="app-field__label" for="prt-fd-school">${terms.buildingSingular()}</label>
                        <select class="app-field__select" id="prt-fd-school" name="schoolId">
                            <option value="" selected="${selectedSchoolId == null}">All accessible</option>
                            @for (OptionItem opt : snapshot.schools())
                                <option value="${opt.value()}" selected="${selectedSchoolId != null && selectedSchoolId.toString().equals(opt.value())}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="prt-fd-year">School Year</label>
                        <select class="app-field__select" id="prt-fd-year" name="schoolYearId">
                            @for (OptionItem opt : snapshot.schoolYears())
                                <option value="${opt.value()}" selected="${selectedSchoolYearId != null && selectedSchoolYearId.toString().equals(opt.value())}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="prt-fd-term">${terms.markingPeriodSingular()}</label>
                        <select class="app-field__select" id="prt-fd-term" name="termId">
                            <option value="" selected="${selectedTermId == null}">All active terms</option>
                            @for (OptionItem opt : snapshot.terms())
                                <option value="${opt.value()}" selected="${selectedTermId != null && selectedTermId.toString().equals(opt.value())}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="prt-fd-grade">Grade</label>
                        <select class="app-field__select" id="prt-fd-grade" name="gradeLevel">
                            <option value="" selected="${selectedGrade == null || selectedGrade.isBlank()}">All grades</option>
                            @for (String grade : snapshot.grades())
                                <option value="${grade}" selected="${grade.equals(selectedGrade)}">${grade}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="prt-fd-homeroom">${terms.homeroomLabel()}</label>
                        <select class="app-field__select" id="prt-fd-homeroom" name="homeroomSectionId">
                            <option value="" selected="${selectedHomeroomId == null}">All homerooms</option>
                            @for (OptionItem opt : snapshot.homerooms())
                                <option value="${opt.value()}" selected="${selectedHomeroomId != null && selectedHomeroomId.toString().equals(opt.value())}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="prt-fd-sort">Sort order</label>
                        <select class="app-field__select" id="prt-fd-sort" name="sortBy">
                            <option value="HOMEROOM" selected="${selectedSortBy == SortOrder.HOMEROOM}">${terms.homeroomLabel()}</option>
                            <option value="GRADE" selected="${selectedSortBy == SortOrder.GRADE}">Grade</option>
                            <option value="LAST_NAME" selected="${selectedSortBy == SortOrder.LAST_NAME}">Last Name</option>
                        </select>
                    </div>
                    <div class="app-field prt-filter-search">
                        <label class="app-field__label" for="prt-fd-q">Search</label>
                        <input class="app-field__input" id="prt-fd-q" type="search" name="q" value="${searchQuery != null ? searchQuery : ""}" placeholder="Student name or ${terms.localIdLabel()}" autocomplete="off">
                    </div>
                    <div class="prt-filter-bar__actions">
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "search")Filter</button>
                        <a class="app-button app-button--text" href="/printing?tab=first-day">Reset</a>
                    </div>
                </form>

                @if (snapshot.students().isEmpty())
                    <p class="b3c-box__empty">No students match the current print filters. Adjust the filters above or reset to view all accessible students.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Matched students for First Day Sheets">
                        <table class="b3c-table-wide prt-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Matched students ready for First Day Sheet printing</caption>
                            <thead>
                                <tr>
                                    <th scope="col">${terms.localIdLabel()}</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">${terms.homeroomLabel()}</th>
                                    <th scope="col" class="b3c-table-wide__num">Classes</th>
                                    <th scope="col">Portal Login</th>
                                    <th scope="col" class="b3c-table-wide__actions">Individual Print</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (PrintableStudentPacket st : snapshot.students())
                                    <tr>
                                        <td class="b3c-num" data-label="${terms.localIdLabel()}"><span data-pii-blur>${st.localId() != null && !st.localId().isBlank() ? st.localId() : "Not on file"}</span></td>
                                        <th scope="row" data-label="Student"><a href="/students/${st.studentId()}/portal-access"><span data-pii-blur>${st.displayName()}</span></a></th>
                                        <td class="b3c-num" data-label="Grade">${st.gradeLevel() != null && !st.gradeLevel().isBlank() ? st.gradeLevel() : "—"}</td>
                                        <td data-label="${terms.homeroomLabel()}">${st.homeroomLabel() != null && !st.homeroomLabel().isBlank() ? st.homeroomLabel() : "Unassigned"}</td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Classes">${st.schedule().size()}</td>
                                        <td data-label="Portal Login">
                                            @if (st.portalProvisioned())
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check_circle")Provisioned</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")Pending</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Individual Print">
                                            <span class="prt-row-actions">
                                                <a class="app-button app-button--text" href="/students/${st.studentId()}/first-day-sheet/pdf${yearQuerySuffix}">@template.layout.icon(name = "picture_as_pdf")First Day PDF</a>
                                                <a class="app-button app-button--text" href="/students/${st.studentId()}/first-day-sheet/print${yearQuerySuffix}" target="_blank" rel="noopener">@template.layout.icon(name = "visibility")Preview</a>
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
