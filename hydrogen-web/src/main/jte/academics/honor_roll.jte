@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.academics.AcademicsModels.HonorRollDashboard
@import org.hydrogen.domain.academics.AcademicsModels.HonorRollRuleView
@import org.hydrogen.domain.academics.AcademicsModels.HonorRollStudentRow
@import org.hydrogen.domain.academics.AcademicsModels.SchoolOption
@import org.hydrogen.web.academics.AcademicsController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param HonorRollDashboard dashboard
@param Long filterSchoolId = null
@param String filterGradeLevel = ""
@param List<String> gradeOptions
@param int activeRuleCount = 0
@param int populatedTierCount = 0
@param String notice = null
@param String error = null
!{
    String cleanGrade = filterGradeLevel == null ? "" : filterGradeLevel.trim();
    boolean isFiltered = filterSchoolId != null || !cleanGrade.isEmpty();
    int qualifyingCount = dashboard.qualifyingStudents() != null ? dashboard.qualifyingStudents().size() : 0;
    int ruleCount = dashboard.rules() != null ? dashboard.rules().size() : 0;
}
@template.layout.b3c_shell(
    pageTitle = "Honor Roll",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Academics",
    heading = "Honor Roll",
    extraCss = extraCss,
    stepper = @`<span class="b3c-list-meta">Live Transcript GPA · <b>${qualifyingCount}</b> Qualifying</span>`,
    pivots = @`@template.academics.pivots(activeTab = "honor_roll")`,
    headerActions = @`
        @if (dashboard.canManage())
            <a class="app-button app-button--main" href="#add-honor-roll-rule">@template.layout.icon(name = "add")Add Tier Rule</a>
        @endif
    `,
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

        <dl class="b3c-figures" aria-label="Honor roll summary metrics">
            <div class="ac-fig--accent">
                <dt>Qualifying Students</dt>
                <dd class="b3c-num">${qualifyingCount} <small>Matched to highest eligible tier</small></dd>
            </div>
            <div class="ac-fig--ok">
                <dt>Active Tier Rules</dt>
                <dd class="b3c-num">${activeRuleCount} <small>${ruleCount} configured rule(s)</small></dd>
            </div>
            <div class="ac-fig--indigo">
                <dt>Populated Tiers</dt>
                <dd class="b3c-num">${populatedTierCount} <small>Tiers with qualifying students</small></dd>
            </div>
        </dl>

        <section class="b3c-box b3c-box--flush" aria-labelledby="ac-hr-rules-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="ac-hr-rules-title">@template.layout.icon(name = "rule")Honor Roll Tiers</h2>
                <span class="b3c-box__meta b3c-num">${ruleCount} tier(s) evaluated in priority order</span>
            </div>

            @if (dashboard.rules() == null || dashboard.rules().isEmpty())
                <p class="b3c-box__empty">No honor roll tier rules are configured yet.</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table ac-table" data-no-row-select>
                        <caption class="b3c-sr-only">Configured honor roll tier rules</caption>
                        <thead>
                            <tr>
                                <th scope="col">Priority</th>
                                <th scope="col">Tier Name</th>
                                <th scope="col">Scope</th>
                                <th scope="col">GPA Basis</th>
                                <th scope="col">Min GPA</th>
                                <th scope="col">Min Credits</th>
                                <th scope="col">Disqualifying Grades</th>
                                <th scope="col">Status</th>
                                @if (dashboard.canManage())
                                    <th scope="col">Actions</th>
                                @endif
                            </tr>
                        </thead>
                        <tbody>
                            @for (HonorRollRuleView rule : dashboard.rules())
                                !{
                                    String scopeLabel = rule.schoolName() != null && !rule.schoolName().isBlank()
                                            ? rule.schoolName()
                                            : "District-Wide";
                                }
                                <tr>
                                    <td class="b3c-num">#${rule.rankPriority()}</td>
                                    <th scope="row">
                                        <span class="ac-cell-primary">${rule.tierName()}</span>
                                    </th>
                                    <td>${scopeLabel}</td>
                                    <td>${AcademicsController.gpaBasisLabel(rule.gpaBasis())}</td>
                                    <td class="b3c-num">${AcademicsController.formatGpa(rule.minGpa())}</td>
                                    <td class="b3c-num">${AcademicsController.formatCredits(rule.minCreditsAttempted())}</td>
                                    <td>
                                        <span class="ac-cell-meta">${AcademicsController.joinDisqualifyingGrades(rule.disqualifyingGrades())}</span>
                                    </td>
                                    <td>
                                        @if (rule.active())
                                            <span class="b3c-chip b3c-chip--ok">Active</span>
                                        @else
                                            <span class="b3c-chip">Inactive</span>
                                        @endif
                                    </td>
                                    @if (dashboard.canManage())
                                        <td>
                                            <div class="ac-row-actions">
                                                <details class="ac-actions">
                                                    <summary class="app-button app-button--standard ac-actions__trigger">Manage @template.layout.icon(name = "expand_more")</summary>
                                                    <div class="ac-actions__menu">
                                                        <form method="post" action="/academics/honor-roll/rules/${rule.id()}/delete" class="ac-actions__form">
                                                            @template.layout.csrf()
                                                            <p class="ac-field__hint">Remove the <b>${rule.tierName()}</b> tier rule from live honor roll evaluation.</p>
                                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "delete")Delete Tier Rule</button>
                                                        </form>
                                                    </div>
                                                </details>
                                            </div>
                                        </td>
                                    @endif
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        @if (dashboard.canManage())
            <details class="b3c-box" id="add-honor-roll-rule">
                <summary class="b3c-box__head">
                    <span class="b3c-box__title" id="ac-hr-add-title">@template.layout.icon(name = "add")Add Honor Roll Tier Rule</span>
                    <span class="b3c-box__meta">Lower priority numbers are evaluated first (e.g. Priority 1 = High Honors) @template.layout.icon(name = "expand_more")</span>
                </summary>
                <form method="post" action="/academics/honor-roll/rules" class="ac-stack">
                    @template.layout.csrf()
                    <input type="hidden" name="activeSubmitted" value="true">
                    <div class="ac-form-grid ac-form-grid--3">
                        <label class="ac-field">
                            <span class="ac-field__label">Tier Name</span>
                            <input class="ac-input" type="text" name="tierName" required maxlength="80" placeholder="e.g. Principal's Honor Roll">
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">School Scope (optional)</span>
                            <select class="ac-select" name="schoolId">
                                <option value="">District-Wide (All Schools)</option>
                                @if (dashboard.schools() != null)
                                    @for (SchoolOption sc : dashboard.schools())
                                        <option value="${sc.id()}">${sc.name()}</option>
                                    @endfor
                                @endif
                            </select>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Priority Order</span>
                            <input class="ac-input b3c-num" type="number" name="rankPriority" min="1" max="100" value="1" required>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">GPA Basis</span>
                            <select class="ac-select" name="gpaBasis" required>
                                <option value="unweighted">Unweighted GPA</option>
                                <option value="weighted">Weighted GPA</option>
                            </select>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Minimum GPA</span>
                            <input class="ac-input b3c-num" type="number" name="minGpa" min="0" max="10" step="0.001" value="3.500" required>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Minimum Credits Attempted</span>
                            <input class="ac-input b3c-num" type="number" name="minCreditsAttempted" min="0" max="100" step="0.25" value="0.00">
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Disqualifying Letter Grades (comma-separated)</span>
                            <input class="ac-input" type="text" name="disqualifyingGradesCsv" maxlength="120" placeholder="e.g. D, D-, F, NC">
                        </label>
                        <div class="ac-field">
                            <span class="ac-field__label">Rule Status</span>
                            <div class="ac-check-box">
                                <label class="ac-check-label">
                                    <input type="checkbox" name="active" value="true" checked>
                                    <span>Active in live evaluation</span>
                                </label>
                            </div>
                        </div>
                    </div>
                    <div class="ac-form-actions">
                        <span class="ac-field__hint">Students qualify for the highest-priority active rule whose GPA, credit, and grade requirements they satisfy.</span>
                        <div class="ac-form-actions__group">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save Tier Rule</button>
                        </div>
                    </div>
                </form>
            </details>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="ac-hr-students-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="ac-hr-students-title">@template.layout.icon(name = "emoji_events")Qualifying Honor Roll Students</h2>
                <span class="b3c-box__meta b3c-num">${qualifyingCount} student(s)</span>
            </div>

            <form method="get" action="/academics/honor-roll" class="b3c-filter ac-filter" aria-label="Filter qualifying honor roll students">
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
                        <option value="" selected="${cleanGrade.isEmpty()}">All grades</option>
                        @for (String gr : gradeOptions)
                            <option value="${gr}" selected="${gr.equalsIgnoreCase(cleanGrade)}">Grade ${gr}</option>
                        @endfor
                    </select>
                </label>
                <div class="ac-filter__actions">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Filter</button>
                    @if (isFiltered)
                        <a class="app-button app-button--standard" href="/academics/honor-roll">Clear</a>
                    @endif
                </div>
            </form>

            @if (dashboard.countsByTier() != null && !dashboard.countsByTier().isEmpty())
                <div class="ac-tier-strip" aria-label="Counts by honor roll tier">
                    @for (Map.Entry<String, Integer> entry : dashboard.countsByTier().entrySet())
                        <span class="ac-tier-pill">
                            <span>${entry.getKey()}</span>
                            <span class="ac-tier-pill__count b3c-num">${entry.getValue()}</span>
                        </span>
                    @endfor
                </div>
            @endif

            @if (dashboard.qualifyingStudents() == null || dashboard.qualifyingStudents().isEmpty())
                <p class="b3c-box__empty">No students currently qualify under the selected filters and active honor roll rules.</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table ac-table" data-no-row-select>
                        <caption class="b3c-sr-only">Students qualifying for honor roll tiers</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">School</th>
                                <th scope="col">Grade</th>
                                <th scope="col">Honor Roll Tier</th>
                                <th scope="col">Unweighted GPA</th>
                                <th scope="col">Weighted GPA</th>
                                <th scope="col">Credits Attempted</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (HonorRollStudentRow row : dashboard.qualifyingStudents())
                                <tr>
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
                                    <td>
                                        <span class="b3c-chip b3c-chip--ok">${row.qualifiedTierName()}</span>
                                    </td>
                                    <td class="b3c-num">${AcademicsController.formatGpa(row.unweightedGpa())}</td>
                                    <td class="b3c-num">${AcademicsController.formatGpa(row.weightedGpa())}</td>
                                    <td class="b3c-num">${AcademicsController.formatCredits(row.creditsAttempted())}</td>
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
