@import org.hydrogen.domain.printing.PrintStudioModels.LetterTemplateRow
@import org.hydrogen.domain.printing.PrintStudioModels.OptionItem
@import org.hydrogen.domain.printing.PrintStudioModels.PrintStudioSnapshot
@import org.hydrogen.domain.printing.PrintStudioModels.StudioStudentPreview
@import org.hydrogen.web.printing.PrintStudioController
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
@param long selectedTemplateId = 0L
@param String defaultReturnAddress = ""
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
    pageTitle = "Print Studio · Mail-Merge Letters",
    districtName = districtName,
    schoolName = finalSchoolLabel,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    heading = "Bulk Print Center",
    extraCss = extraCss,
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${snapshot.totalMatched()}</b> matched recipients · #10 Envelope Mail-Merge</span>`,
    pivots = @`@template.printing.pivots(current = "letters", canViewReportCardPackets = canViewReportCardPackets)`,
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

            <dl class="b3c-figures" aria-label="Mail-merge letter summary">
                <div class="ps-fig--accent">
                    <dt>Matched Recipients</dt>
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

            <section class="b3c-box" aria-labelledby="ps-letters-generator-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ps-letters-generator-title">@template.layout.icon(name = "description")Batch Mail-Merge Letter Generator</h2>
                    <span class="b3c-box__meta">Formatted 1 letter per page for standard #10 envelope address cutouts</span>
                </div>

                <form method="post" action="/printing/letters/pdf" class="ps-form-grid" data-no-boost>
                    @template.layout.csrf()
                    @if (selectedSchoolId != null)<input type="hidden" name="schoolId" value="${selectedSchoolId}">@endif
                    @if (!activeGrade.isEmpty())<input type="hidden" name="grade" value="${activeGrade}">@endif
                    @if (!activeHomeroom.isEmpty())<input type="hidden" name="homeroom" value="${activeHomeroom}">@endif
                    @if (!activeSearch.isEmpty())<input type="hidden" name="q" value="${activeSearch}">@endif

                    <div class="ps-field ps-form-grid__full">
                        <label class="ps-field__label" for="ps-letter-template">Saved Letter Template</label>
                        <select class="ps-select" id="ps-letter-template" name="templateId">
                            <option value="0" selected="${selectedTemplateId == 0L}">Custom letter only (use subject &amp; body below)</option>
                            @for (LetterTemplateRow tpl : snapshot.letterTemplates())
                                <option value="${tpl.id()}" selected="${selectedTemplateId == tpl.id()}">${tpl.name()} (${PrintStudioController.categoryLabel(tpl.category())})</option>
                            @endfor
                        </select>
                        <p class="ps-field__hint">Leave custom subject and body blank to render the selected saved template verbatim with merge tokens substituted.</p>
                    </div>

                    <div class="ps-token-bar ps-form-grid__full" aria-label="Available merge tokens">
                        <span class="ps-token-bar__label">Merge Tokens:</span>
                        <code class="ps-token-chip">{{student_name}}</code>
                        <code class="ps-token-chip">{{guardian_name}}</code>
                        <code class="ps-token-chip">{{school_name}}</code>
                        <code class="ps-token-chip">{{grade_level}}</code>
                        <code class="ps-token-chip">{{local_id}}</code>
                        <code class="ps-token-chip">{{homeroom}}</code>
                        <code class="ps-token-chip">{{date}}</code>
                    </div>

                    <div class="ps-field ps-form-grid__full">
                        <label class="ps-field__label" for="ps-letter-custom-subject">Custom Subject Override (Optional)</label>
                        <input class="ps-input"
                               id="ps-letter-custom-subject"
                               name="customSubject"
                               type="text"
                               maxlength="200"
                               placeholder="Leave blank to use the saved template subject line"
                               autocomplete="off">
                    </div>

                    <div class="ps-field ps-form-grid__full">
                        <label class="ps-field__label" for="ps-letter-custom-body">Custom Body Override (Optional)</label>
                        <textarea class="ps-textarea ps-textarea--letter"
                                  id="ps-letter-custom-body"
                                  name="customBody"
                                  maxlength="20000"
                                  placeholder="Leave blank to use the saved template body. Separate paragraphs with a blank line."></textarea>
                    </div>

                    <div class="ps-field">
                        <label class="ps-field__label" for="ps-letter-return">Return Address Block</label>
                        <textarea class="ps-textarea"
                                  id="ps-letter-return"
                                  name="returnAddress"
                                  maxlength="500">${defaultReturnAddress != null ? defaultReturnAddress : ""}</textarea>
                        <p class="ps-field__hint">Printed in the top-left return address area for #10 envelope folding.</p>
                    </div>

                    <div class="ps-field">
                        <label class="ps-field__label" for="ps-letter-sig-name">Principal / Sender Signature Name</label>
                        <input class="ps-input"
                               id="ps-letter-sig-name"
                               name="signatureName"
                               type="text"
                               maxlength="120"
                               placeholder="e.g. Jordan Taylor"
                               autocomplete="off">
                        <label class="ps-field__label" for="ps-letter-sig-title">Signature Title</label>
                        <input class="ps-input"
                               id="ps-letter-sig-title"
                               name="signatureTitle"
                               type="text"
                               maxlength="120"
                               placeholder="e.g. Principal"
                               autocomplete="off">
                    </div>

                    <fieldset class="ps-fieldset ps-form-grid__full">
                        <legend class="ps-fieldset__legend">Recipient Address Filtering</legend>
                        <div class="ps-check-group">
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="skipMissingAddress" value="true" checked>
                                <span>Skip students without a mailing address (${missingAddressCount})</span>
                            </label>
                        </div>
                    </fieldset>

                    <div class="ps-form-actions">
                        <span class="ps-form-actions__summary">
                            <b class="b3c-num">${snapshot.matchedWithAddresses()}</b> recipients with mailing addresses · <b class="b3c-num">${missingAddressCount}</b> missing
                        </span>
                        <div class="ps-form-actions__buttons">
                            <button type="submit" class="app-button app-button--main" disabled="${snapshot.totalMatched() == 0}">
                                @template.layout.icon(name = "picture_as_pdf")Download Mail-Merge Letters PDF
                            </button>
                        </div>
                    </div>
                </form>
            </section>

            <details class="ps-drawer">
                <summary class="ps-drawer__summary">
                    <span class="ps-drawer__title">@template.layout.icon(name = "edit_note")Manage Saved Templates</span>
                    <span class="ps-drawer__meta"><span class="b3c-num">${snapshot.letterTemplates().size()}</span> active template(s) @template.layout.icon(name = "expand_more")</span>
                </summary>
                <div class="ps-drawer__body">
                    @if (!snapshot.letterTemplates().isEmpty())
                        <div class="ps-template-list">
                            @for (LetterTemplateRow tpl : snapshot.letterTemplates())
                                <div class="ps-template-card">
                                    <div class="ps-template-card__info">
                                        <span class="ps-template-card__name">${tpl.name()}</span>
                                        <span class="ps-template-card__meta">
                                            <code class="ps-code">${tpl.templateKey()}</code>
                                            · ${PrintStudioController.categoryLabel(tpl.category())}
                                            · Subject: ${tpl.subjectLine()}
                                        </span>
                                    </div>
                                    <div class="ps-template-card__actions">
                                        <a class="app-button app-button--standard" href="/printing/letters?templateId=${tpl.id()}">Select</a>
                                        <form method="post" action="/printing/letters/templates/${tpl.id()}/delete" class="ps-inline-form">
                                            @template.layout.csrf()
                                            <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "delete")Archive</button>
                                        </form>
                                    </div>
                                </div>
                            @endfor
                        </div>
                    @endif

                    <form method="post" action="/printing/letters/templates" class="ps-form-grid">
                        @template.layout.csrf()

                        <div class="ps-field">
                            <label class="ps-field__label" for="ps-tpl-name">Template Title</label>
                            <input class="ps-input" id="ps-tpl-name" name="name" type="text" maxlength="140" required placeholder="e.g. Fall Open House Invitation" autocomplete="off">
                        </div>

                        <div class="ps-field">
                            <label class="ps-field__label" for="ps-tpl-key">Template Key (Slug)</label>
                            <input class="ps-input app-code" id="ps-tpl-key" name="templateKey" type="text" maxlength="64" required placeholder="e.g. fall-open-house" autocomplete="off">
                            <p class="ps-field__hint">Lowercase letters, digits, hyphens, or underscores (2-64 characters).</p>
                        </div>

                        <div class="ps-field">
                            <label class="ps-field__label" for="ps-tpl-category">Category</label>
                            <select class="ps-select" id="ps-tpl-category" name="category">
                                <option value="welcome">Welcome</option>
                                <option value="attendance">Attendance</option>
                                <option value="academic">Academic</option>
                                <option value="enrollment">Enrollment</option>
                                <option value="general" selected="true">General</option>
                            </select>
                        </div>

                        <div class="ps-field">
                            <label class="ps-field__label" for="ps-tpl-subject">Subject Line</label>
                            <input class="ps-input" id="ps-tpl-subject" name="subjectLine" type="text" maxlength="200" required placeholder="Welcome {{student_name}} to {{school_name}}" autocomplete="off">
                        </div>

                        <div class="ps-field ps-form-grid__full">
                            <label class="ps-field__label" for="ps-tpl-body">Letter Body Template</label>
                            <textarea class="ps-textarea ps-textarea--letter" id="ps-tpl-body" name="bodyTemplate" maxlength="20000" required placeholder="Dear {{guardian_name}},&#10;&#10;We look forward to seeing {{student_name}} at {{school_name}}."></textarea>
                        </div>

                        <div class="ps-form-grid__full">
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="includeReturnAddress" value="true" checked="true">
                                <span>Include return address block for #10 envelope mailings</span>
                            </label>
                        </div>

                        <div class="ps-form-actions">
                            <span class="ps-form-actions__summary">Saved templates are audited and immediately selectable for all Print Studio staff.</span>
                            <div class="ps-form-actions__buttons">
                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save Letter Template</button>
                            </div>
                        </div>
                    </form>
                </div>
            </details>

            <section class="b3c-box b3c-box--flush" aria-labelledby="ps-letters-preview-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ps-letters-preview-title">@template.layout.icon(name = "groups")Matched Recipient Preview</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${snapshot.matchedStudents().size()}</span> shown of <span class="b3c-num">${snapshot.totalMatched()}</span> matched</span>
                </div>

                <form method="get" action="/printing/letters" class="b3c-filter ps-filter" role="search" aria-label="Filter recipients for Mail-Merge Letters">
                    @if (selectedTemplateId > 0L)<input type="hidden" name="templateId" value="${selectedTemplateId}">@endif
                    <div class="ps-field ps-field--compact">
                        <label class="ps-field__label" for="ps-m-school">${terms.buildingSingular()}</label>
                        <select class="ps-select" id="ps-m-school" name="schoolId">
                            <option value="" selected="${selectedSchoolId == null}">All accessible</option>
                            @for (OptionItem opt : snapshot.schools())
                                <option value="${opt.value()}" selected="${selectedSchoolId != null && selectedSchoolId.toString().equals(opt.value())}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="ps-field ps-field--compact">
                        <label class="ps-field__label" for="ps-m-grade">Grade</label>
                        <select class="ps-select" id="ps-m-grade" name="grade">
                            <option value="" selected="${activeGrade.isEmpty()}">All grades</option>
                            @for (OptionItem opt : snapshot.grades())
                                <option value="${opt.value()}" selected="${opt.value().equals(activeGrade)}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="ps-field ps-field--compact">
                        <label class="ps-field__label" for="ps-m-homeroom">${terms.homeroomLabel()}</label>
                        <select class="ps-select" id="ps-m-homeroom" name="homeroom">
                            <option value="" selected="${activeHomeroom.isEmpty()}">All homerooms</option>
                            @for (OptionItem opt : snapshot.homerooms())
                                <option value="${opt.value()}" selected="${opt.value().equals(activeHomeroom)}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="ps-field ps-field--search">
                        <label class="ps-field__label" for="ps-m-q">Search</label>
                        <input class="ps-input" id="ps-m-q" type="search" name="q" value="${activeSearch}" placeholder="Student name or ${terms.localIdLabel()}" autocomplete="off">
                    </div>
                    <div class="ps-filter__actions">
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "search")Filter</button>
                        @if (isFiltered)
                            <a class="app-button app-button--text" href="/printing/letters">Reset</a>
                        @endif
                    </div>
                </form>

                @if (snapshot.matchedStudents().isEmpty())
                    <p class="b3c-box__empty">No recipients match the current filters. Adjust the filters above or reset to include all accessible students.</p>
                @else
                    <div class="b3c-box__scroll ps-table-scroll" tabindex="0" role="region" aria-label="Matched recipients for Mail-Merge Letters">
                        <table class="b3c-table-wide ps-table" data-no-row-select>
                            <caption class="b3c-sr-only">Matched students ready for batch mail-merge letters</caption>
                            <thead>
                                <tr>
                                    <th scope="col">${terms.localIdLabel()}</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">${terms.buildingSingular()}</th>
                                    <th scope="col">${terms.homeroomLabel()}</th>
                                    <th scope="col">Household Mailing Address</th>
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
                    <p class="ps-table-foot">Showing ${snapshot.matchedStudents().size()} of ${snapshot.totalMatched()} matched recipients — full matched set of ${snapshot.totalMatched()} is evaluated for the PDF.</p>
                @endif
            </section>
        </div>
    `
)
