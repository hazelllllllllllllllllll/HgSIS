@import java.util.List
@import org.hydrogen.domain.assessments.AssessmentModels.AssessmentDashboard
@import org.hydrogen.domain.assessments.AssessmentModels.AssessmentFamily
@import org.hydrogen.domain.assessments.AssessmentModels.AssessmentImportBatchRow
@import org.hydrogen.domain.assessments.AssessmentModels.AssessmentImportResult
@import org.hydrogen.domain.assessments.AssessmentModels.AssessmentScoreRow
@import org.hydrogen.domain.assessments.AssessmentModels.FamilyProficiencySummary
@import org.hydrogen.domain.assessments.AssessmentModels.ProficiencyLevel
@import org.hydrogen.domain.assessments.AssessmentModels.Rbg3AlertRow
@import org.hydrogen.domain.assessments.AssessmentModels.SchoolOption
@import org.hydrogen.web.assessments.AssessmentsController
@import org.hydrogen.web.assessments.AssessmentsController.StudentPickerOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param AssessmentDashboard dashboard
@param List<StudentPickerOption> studentOptions
@param AssessmentFamily[] families
@param ProficiencyLevel[] proficiencyLevels
@param Long filterSchoolId = null
@param String filterFamily = ""
@param String filterSubject = ""
@param String filterProficiency = ""
@param AssessmentImportResult lastImportResult = null
@param String notice = null
@param String error = null
@param String todayDate = ""
!{
    String activeFamily = filterFamily == null ? "" : filterFamily.trim();
    String activeSubject = filterSubject == null ? "" : filterSubject.trim();
    String activeProficiency = filterProficiency == null ? "" : filterProficiency.trim();
    boolean isFiltered = filterSchoolId != null
            || !activeFamily.isEmpty()
            || !activeSubject.isEmpty()
            || !activeProficiency.isEmpty();
    int recentBatchCount = dashboard.recentBatches() != null ? dashboard.recentBatches().size() : 0;
    int scoreCount = dashboard.scores() != null ? dashboard.scores().size() : 0;
    int rbg3QueueCount = dashboard.rbg3Alerts() != null ? dashboard.rbg3Alerts().size() : 0;
    String cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();
}
@template.layout.b3c_shell(
    pageTitle = "Longitudinal Assessments",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Assessments",
    heading = "Longitudinal Assessments",
    extraCss = extraCss,
    stepper = @``,
    headerActions = @`
        <a class="app-button app-button--standard" href="/counseling/interventions">@template.layout.icon(name = "psychology")MTSS &amp; IRIP Plans</a>
        <a class="app-button app-button--standard" href="/students">@template.layout.icon(name = "groups")Student Directory</a>
    `,
    main = @`
    <div class="ac-page">
        @if (notice != null && !notice.isBlank())
            <div class="ac-banner ac-banner--ok" role="status" data-toast>
                <div class="ac-banner__body">
                    @template.layout.icon(name = "check_circle")
                    <span>${notice}</span>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="ac-banner ac-banner--danger" role="alert">
                <div class="ac-banner__body">
                    @template.layout.icon(name = "error")
                    <span>${error}</span>
                </div>
            </div>
        @endif

        <dl class="b3c-figures" aria-label="Assessment repository overview">
            <div class="ac-fig--accent">
                <dt>Total Scores</dt>
                <dd class="b3c-num">${dashboard.totalScores()} <small>matching longitudinal results</small></dd>
            </div>
            <div class="ac-fig--ok">
                <dt>Proficient / Advanced %</dt>
                <dd class="b3c-num">${AssessmentsController.formatPct(dashboard.overallProficientPct())} <small>proficient or above</small></dd>
            </div>
            <div class="${dashboard.openRbg3AlertsCount() > 0 ? "ac-fig--warn" : "ac-fig--ok"}">
                <dt>Open Read by Grade 3 Alerts</dt>
                <dd class="b3c-num">${dashboard.openRbg3AlertsCount()} <small>${dashboard.openRbg3AlertsCount() == 1 ? "student needs IRIP" : "students need IRIP"}</small></dd>
            </div>
            <div class="ac-fig--indigo">
                <dt>Recent Imports</dt>
                <dd class="b3c-num">${recentBatchCount} <small>CSV import batches</small></dd>
            </div>
        </dl>

        <section class="b3c-box b3c-box--flush" aria-labelledby="rbg3-queue-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="rbg3-queue-title">@template.layout.icon(name = "warning")Read by Grade Three (RBG3) Action Queue</h2>
                <span class="b3c-box__meta b3c-num">${dashboard.openRbg3AlertsCount()} open · ${rbg3QueueCount} total flagged K–3 reading ${rbg3QueueCount == 1 ? "assessment" : "assessments"}</span>
            </div>
            @if (dashboard.rbg3Alerts() == null || dashboard.rbg3Alerts().isEmpty())
                <p class="b3c-box__empty">No K–3 reading assessments are currently flagged under Michigan Read by Grade Three (MCL 380.1280f).</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table-wide" data-no-row-select>
                        <caption class="b3c-sr-only">Read by Grade Three flagged assessments and IRIP actions</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">School &amp; Grade</th>
                                <th scope="col">Assessment</th>
                                <th scope="col">Date</th>
                                <th scope="col" class="b3c-table-wide__num">Score / %ile</th>
                                <th scope="col">Proficiency</th>
                                <th scope="col">IRIP Status</th>
                                <th scope="col" class="b3c-table-wide__actions">Action</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (Rbg3AlertRow alert : dashboard.rbg3Alerts())
                                <tr>
                                    <th scope="row">
                                        <a class="ac-link" href="/students/${alert.studentId()}/assessments" data-pii-blur>${alert.studentName()}</a>
                                        <span class="b3c-quiet b3c-num" data-pii-blur> · ${alert.localId() != null ? alert.localId() : "#" + alert.studentId()}</span>
                                    </th>
                                    <td>${alert.schoolName()} · Gr <span class="b3c-num">${alert.gradeLevel() != null ? alert.gradeLevel() : "—"}</span></td>
                                    <td>${alert.familyLabel()} <span class="b3c-quiet">· ${alert.subjectArea()}</span></td>
                                    <td class="b3c-num">${alert.administeredOn() != null ? alert.administeredOn().toString() : "—"}</td>
                                    <td class="b3c-table-wide__num b3c-num">
                                        ${AssessmentsController.formatScore(alert.scaleScore())}
                                        @if (alert.percentile() != null)
                                            <span class="b3c-quiet"> · ${alert.percentile()}%ile</span>
                                        @endif
                                    </td>
                                    <td><span class="b3c-chip b3c-chip--alert">${alert.proficiencyLabel()}</span></td>
                                    <td>
                                        @if (alert.hasActiveIrip())
                                            <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check_circle")Active IRIP</span>
                                        @else
                                            <span class="b3c-chip b3c-chip--warn">IRIP Needed</span>
                                        @endif
                                    </td>
                                    <td class="b3c-table-wide__actions">
                                        @if (alert.hasActiveIrip())
                                            <a class="app-button app-button--standard" href="/counseling/interventions">@template.layout.icon(name = "open_in_new")View IRIP in MTSS</a>
                                        @elseif (dashboard.canManage())
                                            <form method="post" action="/assessments/${alert.assessmentId()}/create-irip">
                                                @template.layout.csrf()
                                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "library_add")Create IRIP Plan</button>
                                            </form>
                                        @else
                                            <span class="b3c-quiet">Awaiting specialist</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        @if (dashboard.familySummaries() != null && !dashboard.familySummaries().isEmpty())
            <section class="b3c-box" aria-labelledby="family-summary-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="family-summary-title">@template.layout.icon(name = "trending_up")Proficiency Breakdown by Assessment Family</h2>
                    <span class="b3c-box__meta b3c-num">${dashboard.familySummaries().size()} active ${dashboard.familySummaries().size() == 1 ? "family" : "families"}</span>
                </div>
                <div class="ac-tier-strip">
                    @for (FamilyProficiencySummary fam : dashboard.familySummaries())
                        <a class="ac-tier-pill" href="/assessments?family=${fam.familyDbValue()}">
                            <span><strong>${fam.familyLabel()}</strong></span>
                            <span class="ac-tier-pill__count b3c-num">${AssessmentsController.formatPct(fam.proficientPct())}</span>
                            <span class="b3c-quiet b3c-num">(${fam.advancedCount() + fam.proficientCount()}/${fam.totalCount()})</span>
                        </a>
                    @endfor
                </div>
            </section>
        @endif

        @if (dashboard.canManage())
            <section class="b3c-box" aria-labelledby="csv-import-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="csv-import-title">@template.layout.icon(name = "upload_file")CSV Bulk Importer</h2>
                    <span class="b3c-box__meta">Supports M-STEP, PSAT / SAT, MI-Access, WIDA ACCESS, NWEA MAP, i-Ready, DIBELS, and Local Benchmark CSV files</span>
                </div>

                <form method="post" action="/assessments/import" enctype="multipart/form-data" data-no-boost class="ac-form-grid">
                    @template.layout.csrf()
                    <div class="ac-field">
                        <label class="ac-field__label" for="import-family">Assessment Family</label>
                        <select id="import-family" class="ac-select" name="assessmentFamily" required>
                            @for (AssessmentFamily fam : families)
                                <option value="${fam.dbValue()}">${fam.displayLabel()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="ac-field">
                        <label class="ac-field__label" for="import-csv-file">Vendor Score File (.csv)</label>
                        <input id="import-csv-file" class="ac-input" type="file" name="file" accept=".csv,text/csv" required>
                    </div>
                    <div class="ac-form-grid__full ac-form-actions">
                        <span class="ac-field__hint">Matches students by Local ID (<code>sis_id</code> / <code>StudentID</code>) or State UIC (<code>StateID</code>). Dry-run validates rows without saving.</span>
                        <div class="ac-form-actions__group">
                            <button type="submit" name="dryRun" value="true" class="app-button app-button--standard">@template.layout.icon(name = "fact_check")Preview CSV (Dry Run)</button>
                            <button type="submit" name="dryRun" value="false" class="app-button app-button--main">@template.layout.icon(name = "upload_file")Import &amp; Save Scores</button>
                        </div>
                    </div>
                </form>

                @if (lastImportResult != null)
                    <div class="b3c-box">
                        <div class="b3c-box__head">
                            <h3 class="b3c-box__title">${lastImportResult.dryRun() ? "CSV Dry-Run Preview" : "CSV Import Summary"} · ${lastImportResult.fileName()}</h3>
                            <span class="b3c-chip ${lastImportResult.dryRun() ? "b3c-chip--warn" : "b3c-chip--ok"}">${lastImportResult.familyLabel()}</span>
                        </div>
                        <div class="ac-tier-strip">
                            <span class="ac-tier-pill">Total Rows <strong class="ac-tier-pill__count b3c-num">${lastImportResult.totalRows()}</strong></span>
                            <span class="ac-tier-pill">Matched <strong class="ac-tier-pill__count b3c-num">${lastImportResult.matchedRows()}</strong></span>
                            <span class="ac-tier-pill">Imported <strong class="ac-tier-pill__count b3c-num">${lastImportResult.importedRows()}</strong></span>
                            <span class="ac-tier-pill">Skipped <strong class="ac-tier-pill__count b3c-num">${lastImportResult.skippedRows()}</strong></span>
                            <span class="ac-tier-pill">RBG3 Alerts <strong class="ac-tier-pill__count b3c-num">${lastImportResult.rbg3AlertsTriggered()}</strong></span>
                        </div>
                        @if (lastImportResult.previewErrors() != null && !lastImportResult.previewErrors().isEmpty())
                            <ul class="ac-mmc-list">
                                @for (String rowErr : lastImportResult.previewErrors())
                                    <li class="ac-mmc-item ac-mmc-item--missing">${rowErr}</li>
                                @endfor
                            </ul>
                        @endif
                    </div>
                @endif
            </section>

            <details class="ac-drawer">
                <summary class="ac-drawer__summary">
                    <span class="ac-drawer__title">@template.layout.icon(name = "add")Manual Score Entry</span>
                    <span class="ac-drawer__meta">Record an individual state or benchmark assessment score</span>
                </summary>
                <div class="ac-drawer__body">
                    <form method="post" action="/assessments/entry" class="ac-form-grid ac-form-grid--3">
                        @template.layout.csrf()
                        <div class="ac-field ac-form-grid__full" data-student-picker data-picker-placeholder="Type student name or Local ID">
                            <label class="ac-field__label" for="entry-student-id">Student</label>
                            <select id="entry-student-id" class="ac-select" name="studentId" required data-pii-blur>
                                <option value="">Choose a student</option>
                                @for (StudentPickerOption st : studentOptions)
                                    <option value="${st.studentId()}" data-school-id="${st.schoolId()}">${st.displayName()} · ${st.localId() != null ? st.localId() : "No ID"}@if (st.gradeLevel() != null && !st.gradeLevel().isBlank()) · Gr ${st.gradeLevel()}@endif</option>
                                @endfor
                            </select>
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="entry-family">Assessment Family</label>
                            <select id="entry-family" class="ac-select" name="assessmentFamily" required>
                                @for (AssessmentFamily fam : families)
                                    <option value="${fam.dbValue()}">${fam.displayLabel()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="entry-subject">Subject Area</label>
                            <input id="entry-subject" class="ac-input" type="text" name="subjectArea" maxlength="64" required placeholder="e.g., Reading, ELA, Mathematics">
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="entry-proficiency">Proficiency Level</label>
                            <select id="entry-proficiency" class="ac-select" name="proficiencyLevel" required>
                                @for (ProficiencyLevel level : proficiencyLevels)
                                    <option value="${level.dbValue()}">${level.displayLabel()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="entry-session">Testing Session</label>
                            <select id="entry-session" class="ac-select" name="administrationWindow" required>
                                <option value="fall">Fall</option>
                                <option value="winter">Winter</option>
                                <option value="spring">Spring</option>
                                <option value="summative">Summative</option>
                            </select>
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="entry-date">Administered On</label>
                            <input id="entry-date" class="ac-input b3c-num" type="date" name="administeredOn" value="${todayDate}" required>
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="entry-grade">Grade Tested (optional)</label>
                            <input id="entry-grade" class="ac-input b3c-num" type="text" name="gradeTested" maxlength="10" placeholder="Defaults to student grade">
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="entry-scale">Scale Score</label>
                            <input id="entry-scale" class="ac-input b3c-num" type="text" inputmode="decimal" name="scaleScore" placeholder="e.g., 1485">
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="entry-pct">Percentile (1–99)</label>
                            <input id="entry-pct" class="ac-input b3c-num" type="number" name="percentile" min="1" max="99" placeholder="e.g., 64">
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="entry-growth">Growth Percentile (1–99)</label>
                            <input id="entry-growth" class="ac-input b3c-num" type="number" name="growthPercentile" min="1" max="99" placeholder="e.g., 58">
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="entry-lexile">Lexile Score (optional)</label>
                            <input id="entry-lexile" class="ac-input b3c-num" type="number" name="lexileScore" placeholder="e.g., 890">
                        </div>
                        <div class="ac-field ac-form-grid__full">
                            <label class="ac-field__label" for="entry-notes">Notes (optional)</label>
                            <input id="entry-notes" class="ac-input" type="text" name="notes" maxlength="500" placeholder="Testing accommodations, benchmark context, or instructional notes">
                        </div>
                        <div class="ac-form-grid__full ac-form-actions">
                            <span class="ac-field__hint">K–3 reading/ELA scores marked Not Proficient or at/below the 25th percentile are automatically flagged for Read by Grade Three review.</span>
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save Assessment Score</button>
                        </div>
                    </form>
                </div>
            </details>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="scores-table-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="scores-table-title">@template.layout.icon(name = "insights")Longitudinal Assessment Scores</h2>
                <span class="b3c-box__meta b3c-num">${scoreCount} ${scoreCount == 1 ? "score" : "scores"} shown</span>
            </div>

            <form method="get" action="/assessments" class="b3c-filter ac-filter" aria-label="Filter longitudinal assessments">
                <div class="ac-field ac-field--compact">
                    <label class="ac-field__label" for="filter-school">School</label>
                    <select id="filter-school" class="ac-select" name="schoolId">
                        <option value="" selected="${filterSchoolId == null}">All schools</option>
                        @for (SchoolOption sc : dashboard.schools())
                            <option value="${sc.id()}" selected="${filterSchoolId != null && filterSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="ac-field ac-field--compact">
                    <label class="ac-field__label" for="filter-family">Assessment Family</label>
                    <select id="filter-family" class="ac-select" name="family">
                        <option value="" selected="${activeFamily.isEmpty()}">All families</option>
                        @for (AssessmentFamily fam : families)
                            <option value="${fam.dbValue()}" selected="${fam.dbValue().equalsIgnoreCase(activeFamily)}">${fam.displayLabel()}</option>
                        @endfor
                    </select>
                </div>
                <div class="ac-field ac-field--compact">
                    <label class="ac-field__label" for="filter-subject">Subject</label>
                    <input id="filter-subject" class="ac-input" type="text" name="subject" value="${activeSubject}" placeholder="e.g., Reading, Math">
                </div>
                <div class="ac-field ac-field--compact">
                    <label class="ac-field__label" for="filter-proficiency">Proficiency</label>
                    <select id="filter-proficiency" class="ac-select" name="proficiency">
                        <option value="" selected="${activeProficiency.isEmpty()}">All bands</option>
                        @for (ProficiencyLevel level : proficiencyLevels)
                            <option value="${level.dbValue()}" selected="${level.dbValue().equalsIgnoreCase(activeProficiency)}">${level.displayLabel()}</option>
                        @endfor
                    </select>
                </div>
                <div class="ac-filter__actions">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Filter</button>
                    @if (isFiltered)
                        <a class="app-button app-button--standard" href="/assessments">Clear</a>
                    @endif
                </div>
            </form>

            @if (dashboard.scores() == null || dashboard.scores().isEmpty())
                <p class="b3c-box__empty">No longitudinal assessment scores match the current filters.</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table-wide" data-no-row-select>
                        <caption class="b3c-sr-only">Longitudinal state and benchmark assessment scores</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">School</th>
                                <th scope="col">Assessment</th>
                                <th scope="col">Subject</th>
                                <th scope="col">Session / Date</th>
                                <th scope="col" class="b3c-table-wide__num">Gr</th>
                                <th scope="col" class="b3c-table-wide__num">Scale</th>
                                <th scope="col" class="b3c-table-wide__num">%ile</th>
                                <th scope="col" class="b3c-table-wide__num">Growth</th>
                                <th scope="col">Proficiency</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (AssessmentScoreRow row : dashboard.scores())
                                <tr>
                                    <th scope="row">
                                        <a class="ac-link" href="/students/${row.studentId()}/assessments" data-pii-blur>${row.studentName()}</a>
                                        <span class="b3c-quiet b3c-num" data-pii-blur> · ${row.localId() != null ? row.localId() : "#" + row.studentId()}</span>
                                    </th>
                                    <td>${row.schoolName()}</td>
                                    <td>${row.familyLabel()}</td>
                                    <td>${row.subjectArea()}</td>
                                    <td class="b3c-num">${AssessmentsController.windowLabel(row.administrationWindow())} · ${row.administeredOn() != null ? row.administeredOn().toString() : "—"}</td>
                                    <td class="b3c-table-wide__num b3c-num">${row.gradeTested()}</td>
                                    <td class="b3c-table-wide__num b3c-num">${AssessmentsController.formatScore(row.scaleScore())}</td>
                                    <td class="b3c-table-wide__num b3c-num">${row.percentile() != null ? row.percentile() + "%" : "—"}</td>
                                    <td class="b3c-table-wide__num b3c-num">${row.growthPercentile() != null ? row.growthPercentile() + "%" : "—"}</td>
                                    <td>
                                        <span class="b3c-chip ${AssessmentsController.proficiencyChipClass(row.proficiencyLevel())}">${row.proficiencyLabel()}</span>
                                        @if (row.rbg3Flagged())
                                            <span class="b3c-chip b3c-chip--alert">RBG3</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        @if (dashboard.recentBatches() != null && !dashboard.recentBatches().isEmpty())
            <section class="b3c-box b3c-box--flush" aria-labelledby="import-batches-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="import-batches-title">@template.layout.icon(name = "history")Recent CSV Import Batches</h2>
                    <span class="b3c-box__meta b3c-num">${recentBatchCount} ${recentBatchCount == 1 ? "batch" : "batches"}</span>
                </div>
                <div class="ac-table-scroll">
                    <table class="b3c-table-wide" data-no-row-select>
                        <caption class="b3c-sr-only">Recent assessment CSV import audit batches</caption>
                        <thead>
                            <tr>
                                <th scope="col">File Name</th>
                                <th scope="col">Family</th>
                                <th scope="col">Status</th>
                                <th scope="col" class="b3c-table-wide__num">Total</th>
                                <th scope="col" class="b3c-table-wide__num">Imported</th>
                                <th scope="col" class="b3c-table-wide__num">Skipped</th>
                                <th scope="col" class="b3c-table-wide__num">RBG3 Flagged</th>
                                <th scope="col">Uploaded By</th>
                                <th scope="col">Timestamp</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (AssessmentImportBatchRow batch : dashboard.recentBatches())
                                <tr>
                                    <th scope="row">${batch.fileName()}</th>
                                    <td>${batch.familyLabel()}</td>
                                    <td><span class="b3c-chip ${AssessmentsController.batchStatusChipClass(batch.status())}">${AssessmentsController.batchStatusLabel(batch.status())}</span></td>
                                    <td class="b3c-table-wide__num b3c-num">${batch.totalRows()}</td>
                                    <td class="b3c-table-wide__num b3c-num">${batch.importedRows()}</td>
                                    <td class="b3c-table-wide__num b3c-num">${batch.skippedRows()}</td>
                                    <td class="b3c-table-wide__num b3c-num">${batch.rbg3AlertsTriggered()}</td>
                                    <td>${batch.uploadedByName() != null ? batch.uploadedByName() : "Staff"}</td>
                                    <td class="b3c-num">${AssessmentsController.formatTimestamp(batch.createdAt())}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>
        @endif

        <script src="/js/student_picker.js" defer nonce="${cspNonce}"></script>
    </div>
    `
)
