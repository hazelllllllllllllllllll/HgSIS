@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.reportcards.ReportCardModels.PeriodOption
@import org.hydrogen.domain.reportcards.ReportCardModels.Readiness
@import org.hydrogen.domain.reportcards.ReportCardModels.RunRow
@import org.hydrogen.domain.reportcards.ReportCardModels.SnapshotRow
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param List<PeriodOption> periods
@param long selectedPeriodId
@param Readiness readiness
@param List<RunRow> runs
@param RunRow selectedRun
@param List<SnapshotRow> snapshots
@param boolean canPublish
@param boolean canBulkPrint = false
@param boolean canConfigure = false
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Report cards",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Report Cards",
    heading = "Report cards",
    stepper = @`<span class="b3c-list-meta">Publish and snapshot K-12 report cards, release them to the family portal, and re-issue amended versions</span>`,
    pivots = @`@template.reportcards.pivots(current = "publish", schoolId = selectedSchoolId, canBulkPrint = canBulkPrint, canConfigure = canConfigure)`,
    extraCss = "/css/students.css,/css/standards.css",
    main = @`
        <div class="std-page">
            @if (error != null && !error.isBlank())
                <div class="sbg-banner sbg-banner--danger" role="alert"><p class="sbg-banner__title">${error}</p></div>
            @elseif (notice != null && !notice.isBlank())
                <div class="sbg-banner sbg-banner--ok" role="status"><p class="sbg-banner__title">${notice}</p></div>
            @endif

            <form class="b3c-filter" method="get" action="/report-cards">
                <div class="app-field std-filter-field">
                    <label class="app-field__label" for="rc-school">School</label>
                    <select class="app-field__select" id="rc-school" name="schoolId">
                        @for (SchoolOption sc : schools)
                            <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field std-filter-field">
                    <label class="app-field__label" for="rc-period">Grading period</label>
                    <select class="app-field__select" id="rc-period" name="periodId">
                        @for (PeriodOption p : periods)
                            <option value="${p.id()}" selected="${p.id() == selectedPeriodId}">${p.code()} - ${p.name()} (${p.status()})</option>
                        @endfor
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Open</button>
            </form>

            @if (readiness != null)
                <dl class="b3c-figures" aria-label="Report card readiness">
                    <div class="${readiness.sectionsPosted() == readiness.sectionsTotal() ? "sbg-fig--ok" : "sbg-fig--warn"}">
                        <dt>Standards sections posted</dt>
                        <dd class="b3c-num">${readiness.sectionsPosted()} / ${readiness.sectionsTotal()}</dd>
                    </div>
                    <div>
                        <dt>K-5 students</dt>
                        <dd class="b3c-num">${readiness.k5Students()}</dd>
                    </div>
                    <div>
                        <dt>6-12 students</dt>
                        <dd class="b3c-num">${readiness.secondaryStudents()}</dd>
                    </div>
                    <div>
                        <dt>Home languages</dt>
                        <dd class="b3c-num std-fig__compact">en ${readiness.languages().get("en")} · es ${readiness.languages().get("es")} · ar ${readiness.languages().get("ar")} · bn ${readiness.languages().get("bn")}</dd>
                    </div>
                </dl>
                <p class="std-note-box">Arabic and Bengali cards print through the browser print view so complex scripts shape correctly; English and Spanish cards are native PDFs.</p>
            @endif

            @if (canPublish && selectedPeriodId > 0)
                <section class="b3c-box" aria-labelledby="rc-publish-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="rc-publish-title">Publish and snapshot</h2></div>
                    <form class="sbg-form-grid" method="post" action="/report-cards/publish">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                        <input type="hidden" name="periodId" value="${selectedPeriodId}">
                        <div class="app-field">
                            <label class="app-field__label" for="rc-label">Run label</label>
                            <input class="app-field__input" id="rc-label" type="text" name="runLabel" maxlength="120" placeholder="Trimester report card">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="rc-release">Portal release</label>
                            <select class="app-field__select" id="rc-release" name="release">
                                <option value="hold">Hold (internal review and paper print first)</option>
                                <option value="now">Release to the portal now</option>
                                <option value="scheduled">Schedule release (UTC)</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="rc-release-at">Release at (UTC, when scheduled)</label>
                            <input class="app-field__input b3c-num" id="rc-release-at" type="datetime-local" name="releaseAt">
                        </div>
                        <div class="std-form-actions">
                            <button type="submit" class="app-button app-button--main">Publish and snapshot</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="rc-runs-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="rc-runs-title">Runs</h2></div>
                @if (runs.isEmpty())
                    <p class="b3c-box__empty">No report card runs have been published for this school yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Report card runs table">
                        <table class="b3c-table-wide sbg-stack">
                            <caption class="b3c-sr-only">Report card runs</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Run</th>
                                    <th scope="col">Period</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__num">Students</th>
                                    <th scope="col" class="b3c-table-wide__num">Viewed by family</th>
                                    <th scope="col">Portal release (UTC)</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (RunRow r : runs)
                                    <tr>
                                        <td data-label="Run" class="admin-list__name"><a href="/report-cards?schoolId=${selectedSchoolId}&amp;periodId=${r.gradingPeriodId()}&amp;runId=${r.id()}"><span class="b3c-num">#${r.id()}</span> ${r.runLabel() == null ? "" : r.runLabel()}</a></td>
                                        <td data-label="Period">${r.periodCode()}</td>
                                        <td data-label="Status"><span class="b3c-chip">${r.status()}</span></td>
                                        <td data-label="Students" class="b3c-table-wide__num b3c-num">${r.studentCount()}</td>
                                        <td data-label="Viewed by family" class="b3c-table-wide__num b3c-num">${r.familiesViewed()} / ${r.studentCount()}</td>
                                        <td data-label="Portal release" class="b3c-num">${r.portalReleaseAt() == null ? "Held" : r.portalReleaseAt().toString()}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (selectedRun != null)
                <section class="b3c-box b3c-box--flush" aria-labelledby="rc-run-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="rc-run-title">Run #${selectedRun.id()} snapshots</h2>
                        @if (canBulkPrint)
                            <a class="app-button app-button--standard" href="/report-cards/bulk-print?schoolId=${selectedSchoolId}&amp;runId=${selectedRun.id()}">@template.layout.icon(name = "description")Bulk print queue</a>
                        @endif
                    </div>
                    @if (canPublish)
                        <div class="std-release-bar">
                            <form class="std-inline-form" method="post" action="/report-cards/runs/${selectedRun.id()}/release">
                                @template.layout.csrf()
                                <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                <input type="hidden" name="periodId" value="${selectedRun.gradingPeriodId()}">
                                <input type="hidden" name="mode" value="now">
                                <button type="submit" class="app-button app-button--main">Release to portal now</button>
                            </form>
                            <form class="std-inline-form" method="post" action="/report-cards/runs/${selectedRun.id()}/release">
                                @template.layout.csrf()
                                <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                <input type="hidden" name="periodId" value="${selectedRun.gradingPeriodId()}">
                                <input type="hidden" name="mode" value="scheduled">
                                <div class="app-field">
                                    <label class="app-field__label" for="rc-sched">Schedule (UTC)</label>
                                    <input class="app-field__input b3c-num" id="rc-sched" type="datetime-local" name="releaseAt" required>
                                </div>
                                <button type="submit" class="app-button app-button--standard">Schedule</button>
                            </form>
                        </div>
                    @endif
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Run snapshots table">
                        <table class="b3c-table-wide sbg-stack">
                            <caption class="b3c-sr-only">Report card run snapshots</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">Card</th>
                                    <th scope="col">Version</th>
                                    <th scope="col">Language</th>
                                    <th scope="col">Viewed</th>
                                    <th scope="col" class="b3c-table-wide__actions">Open</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (SnapshotRow s : snapshots)
                                    <tr>
                                        <td data-label="Student">
                                            <span data-pii-blur="true">${s.lastName()}, ${s.firstName()}</span>
                                            <span class="std-grid__hint b3c-num" data-pii-blur="true">${s.sisId()}</span>
                                        </td>
                                        <td data-label="Grade" class="b3c-num">${s.gradeLevel() == null ? "—" : s.gradeLevel()}</td>
                                        <td data-label="Card">${s.cardKind()}</td>
                                        <td data-label="Version" class="b3c-num">v${s.versionNumber()} ${s.current() ? "" : "(superseded)"}</td>
                                        <td data-label="Language">${s.languageCode()} / ${s.renderFormat()}</td>
                                        <td data-label="Viewed">${s.familyViewed() ? "Yes" : "No"}</td>
                                        <td data-label="Open" class="b3c-table-wide__actions">
                                            <div class="std-inline-actions">
                                                @if ("pdf".equals(s.renderFormat()))
                                                    <a class="app-button app-button--text" href="/report-cards/snapshots/${s.id()}/pdf?lang=${s.languageCode()}">PDF</a>
                                                @endif
                                                <a class="app-button app-button--text" href="/report-cards/snapshots/${s.id()}/print?lang=${s.languageCode()}">Print view</a>
                                                @if (canPublish && s.current())
                                                    <a class="app-button app-button--text" href="#rc-reissue-${s.id()}">Re-issue</a>
                                                @endif
                                            </div>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                    @if (canPublish && !snapshots.isEmpty())
                        <div class="sbg-reissue-list" aria-label="Snapshot amendments">
                            @for (SnapshotRow s : snapshots)
                                @if (s.current())
                                    <details class="sbg-row-disclosure" id="rc-reissue-${s.id()}">
                                        <summary class="sbg-row-disclosure__summary">
                                            Re-issue snapshot for <span data-pii-blur="true">${s.lastName()}, ${s.firstName()}</span> (<span class="b3c-num" data-pii-blur="true">${s.sisId()}</span> · v${s.versionNumber()})
                                        </summary>
                                        <form class="sbg-row-disclosure__form" method="post" action="/report-cards/snapshots/${s.id()}/reissue">
                                            @template.layout.csrf()
                                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                            <input type="hidden" name="periodId" value="${selectedRun.gradingPeriodId()}">
                                            <input type="hidden" name="runId" value="${selectedRun.id()}">
                                            <div class="app-field">
                                                <label class="app-field__label" for="rc-reason-${s.id()}">Amendment reason</label>
                                                <input class="app-field__input" id="rc-reason-${s.id()}" type="text" name="amendmentReason" maxlength="500" required>
                                            </div>
                                            <div class="std-form-actions">
                                                <button type="submit" class="app-button app-button--main">Issue amended version</button>
                                            </div>
                                        </form>
                                    </details>
                                @endif
                            @endfor
                        </div>
                    @endif
                </section>
            @endif
        </div>
    `
)
