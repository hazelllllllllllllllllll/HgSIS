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
        @if (canViewClinicOps)
            <a class="app-button app-button--outlined" href="/health/clinic">Daily Clinic Log</a>
            <a class="app-button app-button--outlined" href="/health/medications">Medications &amp; MAR</a>
        @endif
        <a class="app-button app-button--outlined" href="/health/mcir/export?format=mi_mcir_csv${schoolParam}">Export MCIR CSV</a>
        <a class="app-button app-button--outlined" href="/health/mcir/export?format=mi_mcir_srxf${schoolParam}">Export SRXF</a>
        @if (canManageScreenings)
            <a class="app-button app-button--main" href="/health/screenings">Kindergarten Screenings</a>
        @endif
    `,
    stepper = @`<span class="b3c-list-meta">${dashboard.schoolYearName()} · Michigan MCIR Nov 1 (90%) &amp; Feb 1 (95%) readiness</span>`,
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

            <dl class="hlth-kpi-grid" aria-label="MCIR compliance metrics">
                <div class="hlth-kpi ${meetsFeb1 ? "hlth-kpi--ok" : (meetsNov1 ? "hlth-kpi--warn" : "hlth-kpi--danger")}">
                    <dt>Compliance rate</dt>
                    <dd class="b3c-num">${pctText}</dd>
                    <p class="hlth-kpi__sub">${sum.compliantCount()} / ${sum.reportableCount()} reportable</p>
                </div>
                <div class="hlth-kpi hlth-kpi--ok">
                    <dt>Complete / LHD Waiver</dt>
                    <dd class="b3c-num">${sum.completeCount()} / ${sum.waiverCount()}</dd>
                    <p class="hlth-kpi__sub">${sum.dedupedDkY5Count()} prior DK/Y5 de-duped</p>
                </div>
                <div class="hlth-kpi hlth-kpi--warn">
                    <dt>Provisional</dt>
                    <dd class="b3c-num">${sum.provisionalCount()}</dd>
                    <p class="hlth-kpi__sub">Track next dose due dates</p>
                </div>
                <div class="hlth-kpi hlth-kpi--danger">
                    <dt>Incomplete / No Record</dt>
                    <dd class="b3c-num">${sum.incompleteCount()}</dd>
                    <p class="hlth-kpi__sub">Needs follow-up before deadline</p>
                </div>
            </dl>

            <div class="hlth-bar">
                <form class="hlth-filters" method="get" action="/health/mcir">
                    <label for="mcir-school">Building</label>
                    <select id="mcir-school" name="schoolId">
                        <option value="">All assigned buildings</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                    <label for="mcir-cohort">Cohort</label>
                    <select id="mcir-cohort" name="cohort">
                        <option value="reportable" selected="${"reportable".equals(selectedCohort)}">Reportable cohorts (K, 7th, New)</option>
                        <option value="non_compliant" selected="${"non_compliant".equals(selectedCohort)}">Non-compliant &amp; Provisional only</option>
                        <option value="all" selected="${"all".equals(selectedCohort)}">All active students</option>
                    </select>
                    <button type="submit" class="app-button app-button--raised">Apply</button>
                </form>

                <form class="hlth-inline-form" method="post" action="/health/mcir/import" enctype="multipart/form-data">
                    @template.layout.csrf()
                    @if (selectedSchoolId != null && selectedSchoolId > 0)
                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                    @endif
                    <label for="mcir-import-file" class="b3c-sr-only">Upload MCIR status CSV</label>
                    <input id="mcir-import-file" type="file" name="file" accept=".csv,text/csv" required>
                    <button type="submit" class="app-button app-button--outlined">Import MCIR CSV</button>
                </form>
            </div>

            @if (!dashboard.reconciliationExceptions().isEmpty())
                <section class="b3c-box b3c-box--flush" aria-labelledby="mcir-reconcile-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="mcir-reconcile-title">MCIR reconciliation exceptions</h2>
                        <span class="b3c-box__meta">${dashboard.reconciliationExceptions().size()} row(s) awaiting manual match</span>
                    </div>
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="MCIR reconciliation queue">
                        <table class="b3c-table-wide">
                            <thead>
                                <tr>
                                    <th scope="col">Batch / Line</th>
                                    <th scope="col">Imported Student</th>
                                    <th scope="col">DOB</th>
                                    <th scope="col">Reported Status</th>
                                    <th scope="col">Match Issue</th>
                                    <th scope="col">Resolve</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var ex : dashboard.reconciliationExceptions())
                                    <tr>
                                        <td class="b3c-num">#${ex.batchId()} · L${ex.lineNumber()}</td>
                                        <td>
                                            <span data-pii-blur="true">${ex.rawLastName()}, ${ex.rawFirstName()}</span>
                                            @if (ex.rawStudentIdentifier() != null)
                                                <span class="b3c-quiet"> (${ex.rawStudentIdentifier()})</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num" data-pii-blur="true">${ex.rawBirthDate() != null ? ex.rawBirthDate().toString() : "—"}</td>
                                        <td><span class="b3c-chip">${ex.reportedStatus()}</span></td>
                                        <td><span class="b3c-chip b3c-chip--warn">${ex.matchStatus()}</span></td>
                                        <td>
                                            <form class="hlth-inline-form" method="post" action="/health/mcir/reconcile/${ex.batchRowId()}">
                                                @template.layout.csrf()
                                                @if (selectedSchoolId != null && selectedSchoolId > 0)
                                                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                @endif
                                                <input type="number" name="studentId" min="1" placeholder="Student ID" aria-label="Student ID to link" style="width: 105px;">
                                                <button type="submit" name="action" value="link" class="app-button app-button--raised">Link</button>
                                                <button type="submit" name="action" value="ignore" class="app-button app-button--outlined">Ignore</button>
                                            </form>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="mcir-roster-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="mcir-roster-title">MCIR compliance roster</h2>
                    <span class="b3c-box__meta">${dashboard.rows().size()} student(s) shown</span>
                </div>
                @if (dashboard.rows().isEmpty())
                    <p class="b3c-box__empty">No students match this building and cohort filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="MCIR student compliance table">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Student immunization compliance status</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">SIS ID</th>
                                    <th scope="col">Grade / Building</th>
                                    <th scope="col">Cohort</th>
                                    <th scope="col">MCIR Status</th>
                                    <th scope="col">Gaps &amp; Flags</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : dashboard.rows())
                                    <tr>
                                        <td class="admin-list__name">
                                            <a href="/students/${row.studentId()}/health" data-pii-blur="true">${row.studentDisplayName()}</a>
                                        </td>
                                        <td class="b3c-num" data-pii-blur="true">${row.sisId()}</td>
                                        <td>${row.gradeLevel()} · <span class="b3c-quiet">${row.schoolName()}</span></td>
                                        <td><span class="b3c-chip">${row.reportableCohort()}</span></td>
                                        <td>
                                            <span class="b3c-chip ${"complete".equals(row.effectiveStatus()) ? "hlth-chip--complete" : ("waiver".equals(row.effectiveStatus()) ? "hlth-chip--waiver" : ("provisional".equals(row.effectiveStatus()) ? "hlth-chip--provisional" : "hlth-chip--incomplete"))}">${row.effectiveStatus()}</span>
                                            <span class="b3c-quiet">(${"mcir_import".equals(row.statusSource()) ? "MCIR" : "Local"})</span>
                                            @if (row.localChangesSinceSync())
                                                <span class="b3c-chip b3c-chip--warn">Re-sync</span>
                                            @endif
                                        </td>
                                        <td>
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
