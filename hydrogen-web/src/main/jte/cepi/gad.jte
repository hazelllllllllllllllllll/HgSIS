@import java.util.List
@import org.hydrogen.domain.cepi.CepiCompletenessModels.GadCohortRowView
@import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiDashboardSnapshot
@import org.hydrogen.web.cepi.CepiWorkbenchController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param CepiDashboardSnapshot snapshot
@param List<GadCohortRowView> cohorts
@param List<Integer> availableCohortYears
@param Integer selectedCohortYear = null
@param GadCohortRowView editingRow = null
@param String notice = null
@param String error = null
!{
    int totalRows = cohorts != null ? cohorts.size() : 0;
    int verifiedCount = cohorts == null ? 0 : (int) cohorts.stream().filter(GadCohortRowView::verified).count();
    int graduatedOrOnTrack = cohorts == null ? 0 : (int) cohorts.stream()
            .filter(row -> "graduated".equalsIgnoreCase(row.cohortOutcome())
                    || "on_track".equalsIgnoreCase(row.cohortOutcome()))
            .count();
    int dropoutOrUnverified = cohorts == null ? 0 : (int) cohorts.stream()
            .filter(row -> "dropout".equalsIgnoreCase(row.cohortOutcome()) || !row.verified())
            .count();
    String reviewTileClass = dropoutOrUnverified > 0 ? "cepi-fig--warn" : "cepi-fig--ok";
}

@template.layout.b3c_shell(
    pageTitle = "CEPI GAD Cohorts",
    districtName = districtName,
    schoolName = CepiWorkbenchController.schoolContextLabel(snapshot),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "CEPI State Reporting",
    heading = "Graduation & Dropout (GAD) Cohort Audit",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.cepi.pivots(activeTab = "gad")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/state-reporting/cepi">@template.layout.icon(name = "arrow_back")Collections &amp; XML</a>
        @if (snapshot.canManage())
            <form method="post" action="/state-reporting/cepi/gad/sync" class="cepi-inline-form">
                @template.layout.csrf()
                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "sync")Sync Cohorts from Enrollments</button>
            </form>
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

        <dl class="b3c-figures">
            <div class="cepi-fig--accent">
                <dt>Cohort Students</dt>
                <dd class="b3c-num">${totalRows} <small>SY ${snapshot.currentSchoolYearName() != null ? snapshot.currentSchoolYearName() : "Current"}</small></dd>
            </div>
            <div class="cepi-fig--ok">
                <dt>Auditor Verified</dt>
                <dd class="b3c-num">${verifiedCount} <small>Documentation checked</small></dd>
            </div>
            <div class="cepi-fig--indigo">
                <dt>Graduated / On Track</dt>
                <dd class="b3c-num">${graduatedOrOnTrack} <small>4/5/6-year cohort progress</small></dd>
            </div>
            <div class="${reviewTileClass}">
                <dt>Pending / Dropout Review</dt>
                <dd class="b3c-num">${dropoutOrUnverified} <small>Requires cohort verification</small></dd>
            </div>
        </dl>

        <section class="cepi-filter-bar" aria-label="Filter GAD cohorts by graduation year">
            <form method="get" action="/state-reporting/cepi/gad" class="cepi-filter-bar__form">
                <label class="cepi-field cepi-filter-bar__field">
                    <span class="cepi-field__label">Graduation Cohort Year</span>
                    <select class="cepi-select" name="cohortYear">
                        <option value="" selected="${selectedCohortYear == null}">All Cohort Years</option>
                        @if (availableCohortYears != null)
                            @for (Integer yr : availableCohortYears)
                                <option value="${yr}" selected="${selectedCohortYear != null && selectedCohortYear.equals(yr)}">Class of ${yr}</option>
                            @endfor
                        @endif
                    </select>
                </label>
                <div class="cepi-filter-bar__actions">
                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "search")Filter Cohort</button>
                    @if (selectedCohortYear != null)
                        <a class="app-button app-button--standard" href="/state-reporting/cepi/gad">Clear Filter</a>
                    @endif
                </div>
            </form>
            @if (snapshot.canManage())
                <div class="cepi-filter-bar__actions">
                    <form method="post" action="/state-reporting/cepi/gad/sync" class="cepi-inline-form">
                        @template.layout.csrf()
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "sync")Sync from Enrollments</button>
                    </form>
                </div>
            @endif
        </section>

        @if (snapshot.canManage() && editingRow != null)
            <section class="b3c-box" id="edit-cohort" aria-labelledby="cepi-gad-edit-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cepi-gad-edit-title">Update GAD Cohort Outcome</h2>
                    <span class="b3c-box__meta" data-pii-blur>${editingRow.studentName()} · Class of ${editingRow.cohortYear()}</span>
                </div>
                <form method="post" action="/state-reporting/cepi/gad/${editingRow.id()}/update" class="cepi-stack">
                    @template.layout.csrf()
                    @if (selectedCohortYear != null)
                        <input type="hidden" name="cohortYear" value="${selectedCohortYear}">
                    @endif
                    <div class="cepi-form-grid cepi-form-grid--3">
                        <label class="cepi-field">
                            <span class="cepi-field__label">CEPI Exit Status Code</span>
                            <input class="cepi-input" type="text" name="exitStatusCode" maxlength="8" value="${editingRow.cepiExitStatusCode() != null ? editingRow.cepiExitStatusCode() : ""}" placeholder="e.g. 01, 08, 12, 19">
                            <span class="cepi-field__hint">01 Graduated · 08 Transfer · 07 Exempt · 12 Dropout · 19 Continuing.</span>
                        </label>
                        <label class="cepi-field">
                            <span class="cepi-field__label">Cohort Outcome</span>
                            <select class="cepi-select" name="outcome" required>
                                <option value="on_track" selected="${"on_track".equalsIgnoreCase(editingRow.cohortOutcome())}">On Track</option>
                                <option value="graduated" selected="${"graduated".equalsIgnoreCase(editingRow.cohortOutcome())}">Graduated</option>
                                <option value="ged_or_other" selected="${"ged_or_other".equalsIgnoreCase(editingRow.cohortOutcome())}">GED / Other Completer</option>
                                <option value="transfer_verified" selected="${"transfer_verified".equalsIgnoreCase(editingRow.cohortOutcome())}">Transfer Verified</option>
                                <option value="exempt" selected="${"exempt".equalsIgnoreCase(editingRow.cohortOutcome())}">Exempt</option>
                                <option value="dropout" selected="${"dropout".equalsIgnoreCase(editingRow.cohortOutcome())}">Dropout</option>
                            </select>
                        </label>
                        <label class="cepi-field">
                            <span class="cepi-field__label">Transfer / Exemption Evidence Ref</span>
                            <input class="cepi-input" type="text" name="transferEvidenceRef" maxlength="240" value="${editingRow.transferEvidenceRef() != null ? editingRow.transferEvidenceRef() : ""}" placeholder="e.g. Transcript Request #2026-441">
                            <span class="cepi-field__hint">Required before verifying Transfer Verified or Exempt status.</span>
                        </label>
                        <label class="cepi-field cepi-form-grid--full">
                            <span class="cepi-field__label">Auditor Notes (optional)</span>
                            <input class="cepi-input" type="text" name="notes" maxlength="500" value="${editingRow.notes() != null ? editingRow.notes() : ""}" placeholder="e.g. Verified official diploma date and receiving district confirmation">
                        </label>
                    </div>
                    <div class="cepi-checks-row">
                        <label class="cepi-check-label">
                            <input type="checkbox" name="verified" value="true" checked="${editingRow.verified()}">
                            <span>Auditor verified cohort outcome and documentation on file</span>
                        </label>
                    </div>
                    <div class="cepi-form-actions">
                        <span class="cepi-field__hint">Verified rows retain auditor status during subsequent enrollment syncs.</span>
                        <div class="cepi-form-actions__group">
                            <a class="app-button app-button--standard" href="/state-reporting/cepi/gad${selectedCohortYear != null ? "?cohortYear=" + selectedCohortYear : ""}">Cancel</a>
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save Cohort Outcome</button>
                        </div>
                    </div>
                </form>
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="cepi-gad-table-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="cepi-gad-table-title">GAD 4/5/6-Year Cohort Ledger</h2>
                <span class="b3c-box__meta b3c-num">${totalRows} ${totalRows == 1 ? "student" : "students"}</span>
            </div>

            @if (cohorts == null || cohorts.isEmpty())
                <p class="b3c-box__empty">No high-school cohort rows found for this filter. Run Sync Cohorts from Enrollments to derive 4/5/6-year Michigan GAD cohorts.</p>
            @else
                <div class="cepi-table-scroll">
                    <table class="b3c-table-wide cepi-table" data-no-row-select>
                        <caption class="b3c-sr-only">Michigan CEPI GAD cohort ledger</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Local ID &amp; UIC</th>
                                <th scope="col">Building &amp; Grade</th>
                                <th scope="col">Cohort Year</th>
                                <th scope="col">Exit Code</th>
                                <th scope="col">Outcome</th>
                                <th scope="col">Verification &amp; Evidence</th>
                                <th scope="col" class="b3c-table-wide__actions">Actions</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (GadCohortRowView row : cohorts)
                                !{
                                    boolean isEditing = editingRow != null && editingRow.id() == row.id();
                                    String outcomeLower = row.cohortOutcome() == null ? "" : row.cohortOutcome().trim().toLowerCase(java.util.Locale.ROOT);
                                    String outcomeChip = switch (outcomeLower) {
                                        case "graduated", "transfer_verified", "exempt" -> "b3c-chip--ok";
                                        case "on_track", "ged_or_other" -> "b3c-chip--info";
                                        case "dropout" -> "b3c-chip--alert";
                                        default -> "b3c-chip--warn";
                                    };
                                    String editHref = "/state-reporting/cepi/gad?editId=" + row.id()
                                            + (selectedCohortYear != null ? "&cohortYear=" + selectedCohortYear : "")
                                            + "#edit-cohort";
                                }
                                <tr class="${isEditing ? "cepi-row--selected" : ""}">
                                    <th scope="row">
                                        <div class="cepi-cell-stack">
                                            <a class="cepi-link" href="/students/${row.studentId()}" data-pii-blur>${row.studentName()}</a>
                                            @if (row.notes() != null && !row.notes().isBlank())
                                                <span class="cepi-cell-meta">${row.notes()}</span>
                                            @endif
                                        </div>
                                    </th>
                                    <td>
                                        <div class="cepi-cell-stack">
                                            <code class="cepi-code b3c-num" data-pii-blur>${row.localId() != null ? row.localId() : "—"}</code>
                                            <span class="cepi-cell-meta" data-pii-blur>UIC: ${row.uic() != null && !row.uic().isBlank() ? row.uic() : "Missing"}</span>
                                        </div>
                                    </td>
                                    <td>
                                        <div class="cepi-cell-stack">
                                            <span>${row.schoolName() != null && !row.schoolName().isBlank() ? row.schoolName() : "—"}</span>
                                            <span class="cepi-cell-meta">Gr ${row.gradeLevel() != null ? row.gradeLevel() : "—"}@if (row.buildingCode() != null && !row.buildingCode().isBlank()) · EEM ${row.buildingCode()}@endif</span>
                                        </div>
                                    </td>
                                    <td>
                                        <div class="cepi-cell-stack">
                                            <span class="cepi-cell-primary b3c-num">${row.cohortYear()}</span>
                                            <span class="cepi-cell-meta b3c-num">1st 9th: ${CepiWorkbenchController.formatDate(row.firstNinthGradeDate())}</span>
                                        </div>
                                    </td>
                                    <td>
                                        @if (row.cepiExitStatusCode() != null && !row.cepiExitStatusCode().isBlank())
                                            <code class="cepi-code b3c-num">${row.cepiExitStatusCode()}</code>
                                        @else
                                            <span class="b3c-quiet">—</span>
                                        @endif
                                    </td>
                                    <td>
                                        <span class="b3c-chip ${outcomeChip}">${CepiWorkbenchController.formatGadOutcome(row.cohortOutcome())}</span>
                                    </td>
                                    <td>
                                        <div class="cepi-cell-stack">
                                            @if (row.verified())
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "verified")Verified</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")Pending</span>
                                            @endif
                                            @if (row.transferEvidenceRef() != null && !row.transferEvidenceRef().isBlank())
                                                <span class="cepi-cell-meta">Ref: ${row.transferEvidenceRef()}</span>
                                            @endif
                                            @if (row.verified() && row.verifiedAt() != null)
                                                <span class="cepi-cell-meta">${row.verifiedByName() != null ? row.verifiedByName() : "Auditor"} · ${CepiWorkbenchController.formatTimestamp(row.verifiedAt())}</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td class="b3c-table-wide__actions">
                                        @if (snapshot.canManage())
                                            <div class="cepi-row-actions">
                                                <a class="app-button app-button--standard" href="${editHref}">@template.layout.icon(name = "edit")Edit</a>
                                                <details class="cepi-actions">
                                                    <summary class="app-button app-button--standard cepi-actions__trigger">Quick Set @template.layout.icon(name = "expand_more")</summary>
                                                    <div class="cepi-actions__menu">
                                                        <form method="post" action="/state-reporting/cepi/gad/${row.id()}/update" class="cepi-actions__form">
                                                            @template.layout.csrf()
                                                            @if (selectedCohortYear != null)
                                                                <input type="hidden" name="cohortYear" value="${selectedCohortYear}">
                                                            @endif
                                                            <input type="hidden" name="exitStatusCode" value="01">
                                                            <input type="hidden" name="outcome" value="graduated">
                                                            <input type="hidden" name="verified" value="true">
                                                            <button type="submit" class="cepi-actions__item cepi-actions__item--main">@template.layout.icon(name = "school")Mark Graduated (01) &amp; Verify</button>
                                                        </form>
                                                        <form method="post" action="/state-reporting/cepi/gad/${row.id()}/update" class="cepi-actions__form">
                                                            @template.layout.csrf()
                                                            @if (selectedCohortYear != null)
                                                                <input type="hidden" name="cohortYear" value="${selectedCohortYear}">
                                                            @endif
                                                            <input type="hidden" name="exitStatusCode" value="19">
                                                            <input type="hidden" name="outcome" value="on_track">
                                                            <input type="hidden" name="verified" value="true">
                                                            <button type="submit" class="cepi-actions__item">@template.layout.icon(name = "check")Mark On Track (19) &amp; Verify</button>
                                                        </form>
                                                        <div class="cepi-actions__sep" role="separator"></div>
                                                        <form method="post" action="/state-reporting/cepi/gad/${row.id()}/update" class="cepi-actions__form">
                                                            @template.layout.csrf()
                                                            @if (selectedCohortYear != null)
                                                                <input type="hidden" name="cohortYear" value="${selectedCohortYear}">
                                                            @endif
                                                            <input type="hidden" name="exitStatusCode" value="12">
                                                            <input type="hidden" name="outcome" value="dropout">
                                                            <input type="hidden" name="verified" value="false">
                                                            <button type="submit" class="cepi-actions__item cepi-actions__item--danger">@template.layout.icon(name = "flag")Mark Dropout (12)</button>
                                                        </form>
                                                    </div>
                                                </details>
                                            </div>
                                        @else
                                            <span class="b3c-quiet">Read-only</span>
                                        @endif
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
