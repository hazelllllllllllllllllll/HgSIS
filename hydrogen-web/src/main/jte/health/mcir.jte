@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.health.HealthModels.McirDashboardView
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param McirDashboardView dashboard
@param List<SchoolOption> schools
@param Long selectedSchoolId
@param String selectedCohort
@param boolean canManageScreenings
@param boolean canViewClinicOps = false
@param String notice = null
@param String error = null
!{var sum = dashboard.summary();}
!{boolean meetsNov1 = sum.complianceBps() >= dashboard.nov1TargetBps();}
!{boolean meetsFeb1 = sum.complianceBps() >= dashboard.feb1TargetBps();}
!{String pctText = sum.compliancePercent().toPlainString() + "%";}
!{String schoolParam = selectedSchoolId != null && selectedSchoolId > 0 ? "&schoolId=" + selectedSchoolId : "";}
@template.layout.b3c_shell(
    pageTitle = "School Health · MCIR Compliance",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Health",
    heading = "School Health & Clinic",
    headerActions = @`
        <a class="app-button app-button--standard" href="/health/mcir/export?format=mi_mcir_csv${schoolParam}">Export MCIR CSV</a>
        <a class="app-button app-button--standard" href="/health/mcir/export?format=mi_mcir_srxf${schoolParam}">Export SRXF</a>
    `,
    stepper = @`<span class="b3c-list-meta">${dashboard.schoolYearName()} · Michigan MCIR Nov 1 (90%) &amp; Feb 1 (95%) readiness</span>`,
    pivots = @`@template.health.pivots(current = "mcir", canViewClinicOps = canViewClinicOps, canManageScreenings = canManageScreenings)`,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/health.css">
        <div class="hlth-page">
            @if (notice != null && !notice.isBlank())
                <div class="hlth-banner hlth-banner--ok" role="status">
                    <div><p class="hlth-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="hlth-banner hlth-banner--danger" role="alert">
                    <div><p class="hlth-banner__title">${error}</p></div>
                </div>
            @endif

            @if (sum.reportableCount() > 0 && !meetsFeb1)
                <div class="hlth-banner ${meetsNov1 ? "hlth-banner--warn" : "hlth-banner--danger"}" role="status">
                    <div>
                        <p class="hlth-banner__title">
                            @if (!meetsNov1)
                                Below Nov 1 90% MCIR threshold (${pctText}) — ${sum.neededForNov1()} more student(s) needed for 90% (${sum.neededForFeb1()} for Feb 1 95%)
                            @else
                                Nov 1 90% target met (${pctText}) — ${sum.neededForFeb1()} more student(s) needed for Feb 1 95% threshold
                            @endif
                        </p>
                        <p class="hlth-banner__text">Prior-year DK/Y5 students already reported (${sum.dedupedDkY5Count()}) are automatically excluded to prevent double-counting.</p>
                    </div>
                </div>
            @elseif (sum.reportableCount() > 0)
                <div class="hlth-banner hlth-banner--ok" role="status">
                    <div>
                        <p class="hlth-banner__title">Building meets both Nov 1 (90%) and Feb 1 (95%) MCIR thresholds (${pctText})</p>
                        <p class="hlth-banner__text">${sum.compliantCount()} of ${sum.reportableCount()} reportable students are Complete or hold LHD-certified waivers.</p>
                    </div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="MCIR compliance metrics">
                <div class="${meetsFeb1 ? "hlth-fig--ok" : (meetsNov1 ? "hlth-fig--warn" : "hlth-fig--danger")}">
                    <dt>Compliance rate</dt>
                    <dd class="b3c-num">${pctText}</dd>
                    <dd class="hlth-fig__sub b3c-num">${sum.compliantCount()} / ${sum.reportableCount()} reportable</dd>
                </div>
                <div class="hlth-fig--ok">
                    <dt>Complete or LHD waiver</dt>
                    <dd class="b3c-num">${sum.completeCount()} / ${sum.waiverCount()}</dd>
                    <dd class="hlth-fig__sub"><span class="b3c-num">${sum.dedupedDkY5Count()}</span> prior DK/Y5 de-duped</dd>
                </div>
                <div class="${sum.provisionalCount() > 0 ? "hlth-fig--warn" : "hlth-fig--ok"}">
                    <dt>Provisional</dt>
                    <dd class="b3c-num">${sum.provisionalCount()}</dd>
                    <dd class="hlth-fig__sub">Track next dose due dates</dd>
                </div>
                <div class="${sum.incompleteCount() > 0 ? "hlth-fig--danger" : "hlth-fig--ok"}">
                    <dt>Incomplete or no record</dt>
                    <dd class="b3c-num">${sum.incompleteCount()}</dd>
                    <dd class="hlth-fig__sub">Needs follow-up before deadline</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/health/mcir">
                <div class="app-field hlth-filter-field">
                    <label class="app-field__label" for="mcir-school">Building</label>
                    <select class="app-field__select" id="mcir-school" name="schoolId">
                        <option value="">All assigned buildings</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field hlth-filter-field">
                    <label class="app-field__label" for="mcir-cohort">Cohort</label>
                    <select class="app-field__select" id="mcir-cohort" name="cohort">
                        <option value="reportable" selected="${"reportable".equals(selectedCohort)}">Reportable cohorts (K, 7th, New)</option>
                        <option value="non_compliant" selected="${"non_compliant".equals(selectedCohort)}">Non-compliant &amp; Provisional only</option>
                        <option value="all" selected="${"all".equals(selectedCohort)}">All active students</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <section class="b3c-box" aria-labelledby="mcir-import-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="mcir-import-title">Import MCIR status CSV</h2>
                    <span class="b3c-box__meta">Auto-matches students and queues exceptions below</span>
                </div>
                <form class="hlth-form-grid" method="post" action="/health/mcir/import" enctype="multipart/form-data">
                    @template.layout.csrf()
                    @if (selectedSchoolId != null && selectedSchoolId > 0)
                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                    @endif
                    <div class="app-field">
                        <label class="app-field__label" for="mcir-import-file">MCIR status CSV file</label>
                        <input class="app-field__input" id="mcir-import-file" type="file" name="file" accept=".csv,text/csv" required>
                    </div>
                    <div class="hlth-form-actions">
                        <button type="submit" class="app-button app-button--main">Import MCIR CSV</button>
                    </div>
                </form>
            </section>

            @if (!dashboard.reconciliationExceptions().isEmpty())
                <section class="b3c-box b3c-box--flush" aria-labelledby="mcir-reconcile-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="mcir-reconcile-title">MCIR reconciliation exceptions</h2>
                        <span class="b3c-box__meta b3c-num">${dashboard.reconciliationExceptions().size()} row(s) awaiting manual match</span>
                    </div>
                    <div class="hlth-card-list" role="region" aria-label="MCIR reconciliation queue">
                        @for (var ex : dashboard.reconciliationExceptions())
                            <article class="hlth-card">
                                <div class="hlth-card__head">
                                    <div class="hlth-card__identity">
                                        <span class="hlth-card__name" data-pii-blur="true">${ex.rawLastName()}, ${ex.rawFirstName()}</span>
                                        <div class="hlth-card__meta">
                                            <span class="b3c-num">#${ex.batchId()} · L${ex.lineNumber()}</span>
                                            @if (ex.rawStudentIdentifier() != null)
                                                <span>· ID <span class="b3c-num" data-pii-blur="true">${ex.rawStudentIdentifier()}</span></span>
                                            @endif
                                            <span>· DOB <span class="b3c-num" data-pii-blur="true">${ex.rawBirthDate() != null ? ex.rawBirthDate().toString() : "—"}</span></span>
                                        </div>
                                    </div>
                                    <div class="hlth-card__facts">
                                        <span class="b3c-chip">${ex.reportedStatus()}</span>
                                        <span class="b3c-chip b3c-chip--warn">${ex.matchStatus()}</span>
                                    </div>
                                </div>
                                <form class="hlth-form-grid" method="post" action="/health/mcir/reconcile/${ex.batchRowId()}">
                                    @template.layout.csrf()
                                    @if (selectedSchoolId != null && selectedSchoolId > 0)
                                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                    @endif
                                    <div class="app-field">
                                        <label class="app-field__label" for="rec-stu-${ex.batchRowId()}">Link to student ID</label>
                                        <input class="app-field__input b3c-num" id="rec-stu-${ex.batchRowId()}" type="number" name="studentId" min="1">
                                    </div>
                                    <div class="hlth-form-actions">
                                        <button type="submit" name="action" value="link" class="app-button app-button--main">Link</button>
                                        <button type="submit" name="action" value="ignore" class="app-button app-button--standard">Ignore</button>
                                    </div>
                                </form>
                            </article>
                        @endfor
                    </div>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="mcir-roster-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="mcir-roster-title">MCIR compliance roster</h2>
                    <span class="b3c-box__meta b3c-num">${dashboard.rows().size()} student(s) shown</span>
                </div>
                @if (dashboard.rows().isEmpty())
                    <p class="b3c-box__empty">No students match this building and cohort filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="MCIR student compliance table">
                        <table class="b3c-table-wide hlth-stack">
                            <caption class="b3c-sr-only">Student immunization compliance status</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">SIS ID</th>
                                    <th scope="col">Grade and building</th>
                                    <th scope="col">Cohort</th>
                                    <th scope="col">MCIR status</th>
                                    <th scope="col">Gaps and flags</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : dashboard.rows())
                                    <tr>
                                        <td class="admin-list__name" data-label="Student">
                                            <a href="/students/${row.studentId()}/health" data-pii-blur="true">${row.studentDisplayName()}</a>
                                        </td>
                                        <td class="b3c-num" data-label="SIS ID" data-pii-blur="true">${row.sisId()}</td>
                                        <td data-label="Grade and building">${row.gradeLevel()} · <span class="b3c-quiet">${row.schoolName()}</span></td>
                                        <td data-label="Cohort"><span class="b3c-chip">${row.reportableCohort()}</span></td>
                                        <td data-label="MCIR status">
                                            <span class="b3c-chip ${"complete".equals(row.effectiveStatus()) ? "b3c-chip--ok" : ("waiver".equals(row.effectiveStatus()) ? "b3c-chip--info" : ("provisional".equals(row.effectiveStatus()) ? "b3c-chip--warn" : "b3c-chip--alert"))}">${row.effectiveStatus()}</span>
                                            <span class="b3c-quiet">(${"mcir_import".equals(row.statusSource()) ? "MCIR" : "Local"})</span>
                                            @if (row.localChangesSinceSync())
                                                <span class="b3c-chip b3c-chip--warn">Re-sync</span>
                                            @endif
                                        </td>
                                        <td data-label="Gaps and flags">
                                            @if (!row.missingVaccines().isEmpty())
                                                <span>Missing: ${String.join(", ", row.missingVaccines())}</span>
                                            @endif
                                            @if (!row.missingScreenings().isEmpty())
                                                <span class="b3c-quiet"> · Screenings: ${String.join(", ", row.missingScreenings())}</span>
                                            @endif
                                            @if (row.missingVaccines().isEmpty() && row.missingScreenings().isEmpty())
                                                <span class="b3c-quiet">None</span>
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
