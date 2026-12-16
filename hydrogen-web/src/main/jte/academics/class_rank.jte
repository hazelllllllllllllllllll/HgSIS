@import java.util.List
@import org.hydrogen.domain.academics.AcademicsModels.ClassRankDashboard
@import org.hydrogen.domain.academics.AcademicsModels.ClassRankRow
@import org.hydrogen.domain.academics.AcademicsModels.SchoolOption
@import org.hydrogen.web.academics.AcademicsController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param ClassRankDashboard dashboard
@param Long filterSchoolId = null
@param String filterGradeLevel = ""
@param String filterGpaBasis = "weighted"
@param List<String> gradeOptions
@param String notice = null
@param String error = null
!{
    String cleanGrade = filterGradeLevel == null ? "" : filterGradeLevel.trim();
    String cleanBasis = filterGpaBasis == null || filterGpaBasis.isBlank() ? "weighted" : filterGpaBasis.trim().toLowerCase();
    boolean isFiltered = filterSchoolId != null || !cleanGrade.isEmpty() || !"weighted".equals(cleanBasis);
    String basisLabel = AcademicsController.gpaBasisLabel(cleanBasis);
    int rankedCount = dashboard.rankings() != null ? dashboard.rankings().size() : 0;
}
@template.layout.b3c_shell(
    pageTitle = "Class Rank",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Academics",
    heading = "Class Rank",
    extraCss = extraCss,
    stepper = @`<span class="b3c-list-meta">Competition Ranking · <b>${basisLabel}</b> GPA</span>`,
    pivots = @`@template.academics.pivots(activeTab = "class_rank")`,
    main = @`
    <div class="ac-page">
        @if (notice != null && !notice.isBlank())
            <div class="ac-banner ac-banner--ok" role="status" data-toast>
                <div class="ac-banner__body">
                    @template.layout.icon(name = "check_circle")
                    <div>
                        <p class="ac-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="ac-banner ac-banner--danger" role="alert">
                <div class="ac-banner__body">
                    @template.layout.icon(name = "error")
                    <div>
                        <p class="ac-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <dl class="b3c-figures" aria-label="Class rank cohort metrics">
            <div class="ac-fig--accent">
                <dt>Cohort Size</dt>
                <dd class="b3c-num">${dashboard.cohortSize()} <small>Ranked students in cohort</small></dd>
            </div>
            <div class="ac-fig--indigo">
                <dt>Median GPA</dt>
                <dd class="b3c-num">${AcademicsController.formatGpa(dashboard.medianGpa())} <small>Cohort midpoint (${basisLabel})</small></dd>
            </div>
            <div class="ac-fig--ok">
                <dt>GPA Basis</dt>
                <dd>${basisLabel} <small>Exact BigDecimal tie handling</small></dd>
            </div>
        </dl>

        <section class="b3c-box b3c-box--flush" aria-labelledby="ac-rank-table-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="ac-rank-table-title">@template.layout.icon(name = "format_list_numbered")Cohort Class Rankings</h2>
                <span class="b3c-box__meta b3c-num">${rankedCount} student(s)</span>
            </div>

            <form method="get" action="/academics/class-rank" class="b3c-filter ac-filter" aria-label="Filter class rank cohort">
                <label class="ac-field ac-field--compact">
                    <span class="ac-field__label">School</span>
                    <select class="ac-select" name="schoolId">
                        <option value="" selected="${filterSchoolId == null}">All schools</option>
                        @if (dashboard.schools() != null)
                            @for (SchoolOption sc : dashboard.schools())
                                <option value="${sc.id()}" selected="${filterSchoolId != null && filterSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        @endif
                    </select>
                </label>
                <label class="ac-field ac-field--compact">
                    <span class="ac-field__label">Grade Level</span>
                    <select class="ac-select" name="gradeLevel">
                        <option value="" selected="${cleanGrade.isEmpty()}">All high school grades</option>
                        @for (String gr : gradeOptions)
                            <option value="${gr}" selected="${gr.equalsIgnoreCase(cleanGrade)}">Grade ${gr}</option>
                        @endfor
                    </select>
                </label>
                <label class="ac-field ac-field--compact">
                    <span class="ac-field__label">GPA Basis</span>
                    <select class="ac-select" name="gpaBasis">
                        <option value="weighted" selected="${"weighted".equals(cleanBasis)}">Weighted GPA</option>
                        <option value="unweighted" selected="${"unweighted".equals(cleanBasis)}">Unweighted GPA</option>
                    </select>
                </label>
                <div class="ac-filter__actions">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Apply</button>
                    @if (isFiltered)
                        <a class="app-button app-button--standard" href="/academics/class-rank">Reset</a>
                    @endif
                </div>
            </form>

            @if (dashboard.rankings() == null || dashboard.rankings().isEmpty())
                <p class="b3c-box__empty">No transcript records found to compute class rank for the selected cohort.</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table ac-table" data-no-row-select>
                        <caption class="b3c-sr-only">Student class rank table sorted by selected GPA basis</caption>
                        <thead>
                            <tr>
                                <th scope="col">Rank</th>
                                <th scope="col">Percentile</th>
                                <th scope="col">Student</th>
                                <th scope="col">School</th>
                                <th scope="col">Grade</th>
                                <th scope="col">Weighted GPA</th>
                                <th scope="col">Unweighted GPA</th>
                                <th scope="col">Credits Earned</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (ClassRankRow row : dashboard.rankings())
                                <tr>
                                    <td class="b3c-num">
                                        <span class="ac-rank-cell">
                                            <span class="ac-rank-num">#${row.rank()}</span>
                                            @if (row.tiedCount() > 1)
                                                <span class="b3c-chip b3c-chip--info">Tie (${row.tiedCount()})</span>
                                            @endif
                                        </span>
                                    </td>
                                    <td class="b3c-num">${AcademicsController.formatPercentile(row.percentile())}</td>
                                    <th scope="row">
                                        <div class="ac-cell-stack">
                                            <a class="ac-link" href="/students/${row.studentId()}/record" data-pii-blur>${row.studentName()}</a>
                                            @if (row.localId() != null && !row.localId().isBlank())
                                                <span class="ac-cell-meta b3c-num" data-pii-blur>${row.localId()}</span>
                                            @endif
                                        </div>
                                    </th>
                                    <td>${row.schoolName()}</td>
                                    <td class="b3c-num">${row.gradeLevel() != null ? row.gradeLevel() : "—"}</td>
                                    <td class="b3c-num">${AcademicsController.formatGpa(row.weightedGpa())}</td>
                                    <td class="b3c-num">${AcademicsController.formatGpa(row.unweightedGpa())}</td>
                                    <td class="b3c-num">${AcademicsController.formatCredits(row.creditsEarned())}</td>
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
