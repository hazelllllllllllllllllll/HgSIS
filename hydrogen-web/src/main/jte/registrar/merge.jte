@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.registrar.RegistrarDataOpsModels.DuplicateCandidatePair
@import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergeDashboard
@import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergeLogRow
@import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergePreview
@import org.hydrogen.web.registrar.RegistrarDataOpsController
@import org.hydrogen.web.registrar.RegistrarDataOpsController.StudentPickerOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param StudentMergeDashboard dashboard
@param List<StudentPickerOption> studentOptions
@param Long survivorId = null
@param Long retiredId = null
@param StudentMergePreview preview = null
@param String notice = null
@param String error = null
!{
    int duplicateCount = dashboard.suggestedDuplicates() != null ? dashboard.suggestedDuplicates().size() : 0;
    int historyCount = dashboard.mergeHistory() != null ? dashboard.mergeHistory().size() : 0;
    int scopedStudentCount = studentOptions != null ? studentOptions.size() : 0;
    int previewTotalRows = preview != null && preview.childCountsToMove() != null
            ? preview.childCountsToMove().values().stream().mapToInt(Integer::intValue).sum()
            : 0;
    String cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();
}
@template.layout.b3c_shell(
    pageTitle = "Duplicate Student Merge",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Registrar",
    heading = "Duplicate Student Merge",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.registrar.pivots(activeTab = "merge")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/students">@template.layout.icon(name = "groups")Student Directory</a>
    `,
    main = @`
    <div class="rg-page">
        @if (notice != null && !notice.isBlank())
            <div class="b3c-banner b3c-banner--ok" role="status" data-toast>
                @template.layout.icon(name = "check_circle")
                <span>${notice}</span>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="b3c-banner b3c-banner--danger" role="alert">
                @template.layout.icon(name = "error")
                <span>${error}</span>
            </div>
        @endif

        <dl class="b3c-figures" aria-label="Duplicate merge overview">
            <div class="${duplicateCount > 0 ? "rg-fig--warn" : "rg-fig--ok"}">
                <dt>Possible Duplicates</dt>
                <dd class="b3c-num">${duplicateCount} <small>flagged candidate pairs</small></dd>
            </div>
            <div class="rg-fig--accent">
                <dt>Completed Merges</dt>
                <dd class="b3c-num">${historyCount} <small>audited merges on file</small></dd>
            </div>
            <div class="rg-fig--indigo">
                <dt>Scoped Active Students</dt>
                <dd class="b3c-num">${scopedStudentCount} <small>available to compare</small></dd>
            </div>
        </dl>

        <section class="b3c-box b3c-box--flush" aria-labelledby="merge-candidates-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="merge-candidates-title">@template.layout.icon(name = "compare_arrows")Suggested Possible Duplicates</h2>
                <span class="b3c-box__meta b3c-num">${duplicateCount} candidate ${duplicateCount == 1 ? "pair" : "pairs"}</span>
            </div>
            @if (dashboard.suggestedDuplicates() == null || dashboard.suggestedDuplicates().isEmpty())
                <p class="b3c-box__empty">No automatic duplicate student pairs detected. Use the manual merge picker below to compare any two records.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide" data-no-row-select>
                        <caption class="b3c-sr-only">Suggested duplicate student record pairs</caption>
                        <thead>
                            <tr>
                                <th scope="col">Primary Student (Keep)</th>
                                <th scope="col">Possible Duplicate (Retire)</th>
                                <th scope="col">Match Reason</th>
                                <th scope="col" class="b3c-table-wide__actions">Action</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (DuplicateCandidatePair pair : dashboard.suggestedDuplicates())
                                <tr>
                                    <th scope="row">
                                        <a href="/students/${pair.primaryStudentId()}/record" data-pii-blur>${pair.primaryName()}</a>
                                        <span class="b3c-quiet b3c-num" data-pii-blur> · ${pair.primaryLocalId() != null ? pair.primaryLocalId() : "No ID"} · ${pair.primarySchoolName()} (Gr ${pair.primaryGrade() != null ? pair.primaryGrade() : "—"})</span>
                                    </th>
                                    <td>
                                        <a href="/students/${pair.duplicateStudentId()}/record" data-pii-blur>${pair.duplicateName()}</a>
                                        <span class="b3c-quiet b3c-num" data-pii-blur> · ${pair.duplicateLocalId() != null ? pair.duplicateLocalId() : "No ID"} · ${pair.duplicateSchoolName()} (Gr ${pair.duplicateGrade() != null ? pair.duplicateGrade() : "—"})</span>
                                    </td>
                                    <td><span class="b3c-chip b3c-chip--warn">${pair.matchReason()}</span></td>
                                    <td class="b3c-table-wide__actions">
                                        <a class="app-button app-button--standard" href="/registrar/merge?survivorId=${pair.primaryStudentId()}&retiredId=${pair.duplicateStudentId()}#merge-preview">@template.layout.icon(name = "compare_arrows")Compare &amp; Preview</a>
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <section class="b3c-box" aria-labelledby="merge-picker-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="merge-picker-title">@template.layout.icon(name = "search")Side-by-Side Merge Picker</h2>
                <span class="b3c-box__meta">Select the surviving student record and the duplicate record to preview before committing</span>
            </div>
            <p class="b3c-note">Merging retires the duplicate record and moves child records to survivor in a single transaction.</p>
            <form method="get" action="/registrar/merge" class="b3c-inline-grid b3c-inline-grid--2">
                <div class="app-field" data-student-picker data-picker-placeholder="Filter survivor by name or Local ID">
                    <label class="app-field__label" for="merge-survivor-select">Keep (survivor)</label>
                    <select id="merge-survivor-select" class="app-field__select" name="survivorId" required data-pii-blur>
                        <option value="">Choose surviving student</option>
                        @for (StudentPickerOption st : studentOptions)
                            <option value="${st.studentId()}" data-school-id="${st.schoolId()}" selected="${survivorId != null && survivorId.longValue() == st.studentId()}">${st.displayName()} · ${st.localId() != null ? st.localId() : "No ID"}@if (st.gradeLevel() != null && !st.gradeLevel().isBlank()) · Gr ${st.gradeLevel()}@endif</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field" data-student-picker data-picker-placeholder="Filter duplicate by name or Local ID">
                    <label class="app-field__label" for="merge-retired-select">Retire (duplicate)</label>
                    <select id="merge-retired-select" class="app-field__select" name="retiredId" required data-pii-blur>
                        <option value="">Choose duplicate student to retire</option>
                        @for (StudentPickerOption st : studentOptions)
                            <option value="${st.studentId()}" data-school-id="${st.schoolId()}" selected="${retiredId != null && retiredId.longValue() == st.studentId()}">${st.displayName()} · ${st.localId() != null ? st.localId() : "No ID"}@if (st.gradeLevel() != null && !st.gradeLevel().isBlank()) · Gr ${st.gradeLevel()}@endif</option>
                        @endfor
                    </select>
                </div>
                <div class="b3c-inline-grid__full b3c-actions-row">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "compare_arrows")Preview Transactional Merge</button>
                    @if (survivorId != null || retiredId != null)
                        <a class="app-button app-button--standard" href="/registrar/merge">Reset Selection</a>
                    @endif
                </div>
            </form>
        </section>

        @if (preview != null)
            <section class="b3c-box" id="merge-preview" aria-labelledby="merge-preview-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="merge-preview-title">@template.layout.icon(name = "fact_check")Preview &amp; Confirm Transactional Merge</h2>
                    <span class="b3c-chip ${preview.canExecute() ? "b3c-chip--ok" : "b3c-chip--alert"}">${preview.canExecute() ? "Ready to Execute" : "Blocked — Review Warnings"}</span>
                </div>

                @if (preview.warnings() != null && !preview.warnings().isEmpty())
                    <div class="b3c-banner b3c-banner--warn" role="alert">
                        @template.layout.icon(name = "warning")
                        <div>
                            <strong>Review warnings before merging:</strong>
                            <ul>
                                @for (String warn : preview.warnings())
                                    <li>${warn}</li>
                                @endfor
                            </ul>
                        </div>
                    </div>
                @endif

                <div class="b3c-forms">
                    <div class="b3c-box">
                        <div class="b3c-box__head b3c-box__head--ok">
                            <h3 class="b3c-box__title">Survivor Record (Kept)</h3>
                            <span class="b3c-chip b3c-chip--ok">Primary</span>
                        </div>
                        <table class="b3c-table">
                            <caption class="b3c-sr-only">Survivor student record summary</caption>
                            <tbody>
                                <tr><th scope="row">Student</th><td data-pii-blur><a href="/students/${preview.survivorStudentId()}/record">${preview.survivorName()}</a></td></tr>
                                <tr><th scope="row">Local ID</th><td class="b3c-num" data-pii-blur>${preview.survivorLocalId() != null ? preview.survivorLocalId() : "—"}</td></tr>
                                <tr><th scope="row">State UIC</th><td class="b3c-num" data-pii-blur>${preview.survivorStateId() != null && !preview.survivorStateId().isBlank() ? preview.survivorStateId() : "Not on file"}</td></tr>
                                <tr><th scope="row">School &amp; Grade</th><td>${preview.survivorSchoolName()} · Grade <span class="b3c-num">${preview.survivorGrade() != null ? preview.survivorGrade() : "—"}</span></td></tr>
                            </tbody>
                        </table>
                    </div>

                    <div class="b3c-box">
                        <div class="b3c-box__head b3c-box__head--action">
                            <h3 class="b3c-box__title">Duplicate Record (Retired)</h3>
                            <span class="b3c-chip b3c-chip--alert">Will Retire</span>
                        </div>
                        <table class="b3c-table">
                            <caption class="b3c-sr-only">Duplicate student record summary</caption>
                            <tbody>
                                <tr><th scope="row">Student</th><td data-pii-blur><a href="/students/${preview.retiredStudentId()}/record">${preview.retiredName()}</a></td></tr>
                                <tr><th scope="row">Local ID</th><td class="b3c-num" data-pii-blur>${preview.retiredLocalId() != null ? preview.retiredLocalId() : "—"}</td></tr>
                                <tr><th scope="row">State UIC</th><td class="b3c-num" data-pii-blur>${preview.retiredStateId() != null && !preview.retiredStateId().isBlank() ? preview.retiredStateId() : "Not on file"}</td></tr>
                                <tr><th scope="row">School &amp; Grade</th><td>${preview.retiredSchoolName()} · Grade <span class="b3c-num">${preview.retiredGrade() != null ? preview.retiredGrade() : "—"}</span></td></tr>
                            </tbody>
                        </table>
                    </div>
                </div>

                <div class="b3c-box__head">
                    <h3 class="b3c-box__title">Child Records to Reassign</h3>
                    <span class="b3c-box__meta b3c-num">${previewTotalRows} total linked ${previewTotalRows == 1 ? "row" : "rows"}</span>
                </div>
                @if (preview.childCountsToMove() == null || preview.childCountsToMove().isEmpty())
                    <p class="b3c-note">No dependent child table rows need reassignment; only the duplicate student profile will be retired and linked in the merge audit log.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide" data-no-row-select>
                            <caption class="b3c-sr-only">Table-by-table child row counts moved during merge</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Related Record Table</th>
                                    <th scope="col" class="b3c-table-wide__num">Rows to Reassign</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (Map.Entry<String, Integer> entry : preview.childCountsToMove().entrySet())
                                    <tr>
                                        <th scope="row">${RegistrarDataOpsController.formatTableLabel(entry.getKey())}</th>
                                        <td class="b3c-table-wide__num b3c-num">${entry.getValue()}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif

                @if (preview.canExecute() && dashboard.canMerge())
                    <form method="post" action="/registrar/merge/execute" class="b3c-inline-grid">
                        @template.layout.csrf()
                        <input type="hidden" name="survivorStudentId" value="${preview.survivorStudentId()}">
                        <input type="hidden" name="retiredStudentId" value="${preview.retiredStudentId()}">
                        <div class="app-field b3c-inline-grid__full">
                            <label class="app-field__label" for="merge-reason">Audit reason for merge</label>
                            <input id="merge-reason" class="app-field__input" type="text" name="reason" maxlength="300" placeholder="e.g., Verified identical birth date and guardian record; consolidating duplicate pre-enrollment profile" required>
                        </div>
                        <div class="b3c-inline-grid__full b3c-inline-panel__foot">
                            <span class="b3c-inline-hint">Executes inside a single SQL transaction, reassigns linked records, retires the duplicate, and writes an immutable audit log entry.</span>
                            <button type="submit" class="app-button app-button--main app-button--danger">@template.layout.icon(name = "compare_arrows")Confirm &amp; Execute Merge</button>
                        </div>
                    </form>
                @endif
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="merge-history-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="merge-history-title">@template.layout.icon(name = "history")Merge Audit History</h2>
                <span class="b3c-box__meta b3c-num">${historyCount} ${historyCount == 1 ? "entry" : "entries"}</span>
            </div>
            @if (dashboard.mergeHistory() == null || dashboard.mergeHistory().isEmpty())
                <p class="b3c-box__empty">No student record merges have been executed yet.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide" data-no-row-select>
                        <caption class="b3c-sr-only">Student merge audit log history</caption>
                        <thead>
                            <tr>
                                <th scope="col">Merged At</th>
                                <th scope="col">Survivor Student</th>
                                <th scope="col">Retired Duplicate</th>
                                <th scope="col">Merged By</th>
                                <th scope="col">Summary</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (StudentMergeLogRow row : dashboard.mergeHistory())
                                <tr>
                                    <td class="b3c-num">${RegistrarDataOpsController.formatTimestamp(row.mergedAt())}</td>
                                    <th scope="row"><a href="/students/${row.survivorStudentId()}/record" data-pii-blur>${row.survivorName()}</a></th>
                                    <td data-pii-blur>${row.retiredName()} <span class="b3c-quiet b3c-num">(${row.retiredLocalId() != null ? row.retiredLocalId() : "#" + row.retiredStudentId()})</span></td>
                                    <td>${row.mergedByName() != null ? row.mergedByName() : "Staff"}</td>
                                    <td class="b3c-num">${row.summaryJson() != null ? row.summaryJson() : "—"}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <script src="/js/student_picker.js" defer nonce="${cspNonce}"></script>
    </div>
    `
)
