@import java.math.BigDecimal
@import java.util.List
@import org.hydrogen.domain.grading.gradebook.GradebookCalculator
@import org.hydrogen.domain.grading.gradebook.GradebookModels.AccessibleSection
@import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionGradebookView
@import org.hydrogen.web.security.TemplateSecurity
@import org.hydrogen.web.ui.shell.UiShellContext
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SectionGradebookView view
@param List<AccessibleSection> accessibleSections = java.util.List.of()
@param org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext classHeader = null
@param String tab
@param String notice
@param String error
!{var sec = view.section();}
!{var terms = UiShellContext.terminology();}
!{var period = view.selectedPeriod();}
!{var periodLocked = period != null && period.isLocked();}
!{var readOnly = !view.editable() || periodLocked;}
!{var periodIdParam = period != null ? Long.toString(period.id()) : "";}
!{var periodQueryPrefix = period != null ? "gradingPeriodId=" + period.id() + "&" : "";}
!{var onCategories = "categories".equals(tab);}
!{var onMarks = "marks".equals(tab);}
!{var onScores = !onCategories && !onMarks;}
!{var hasUncategorized = view.assignments().stream().anyMatch(a -> a.categoryId() == null);}
<%-- Redesigned Gradebook workspace: one clean control strip above a full-height spreadsheet grid with
     per-column quick actions, slide-over New Assignment drawer, side-anchored Quick-Mark popover, and
     dark Bottom App Bar on unsaved edits. Preserves every CSRF token, Privacy Blur hook, version stamp,
     no-JS fallback form, and data-gb-* hook for gradebook_grid.js. --%>
@template.layout.b3c_shell(
    pageTitle = "Gradebook · " + sec.courseCode() + " §" + sec.sectionNumber(),
    districtName = districtName,
    schoolName = sec.teachingBuildingName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Gradebook",
    heading = classHeader != null ? null : sec.courseTitle(),
    recordHeader = @`
        @if (classHeader != null)
            @template.classes.class_header(header = classHeader, activeTab = "gradebook")
        @endif
    `,
    headerActions = @`
        @if (classHeader == null)
            <a class="app-button app-button--standard" href="/attendance/sections/${sec.sectionId()}">@template.layout.icon(name = "fact_check")Class attendance</a>
            <a class="app-button app-button--standard" href="/attendance/sections/${sec.sectionId()}/seating">@template.layout.icon(name = "grid_view")Seating chart</a>
        @endif
    `,
    stepper = @`
        @if (classHeader == null)
            <span class="b3c-list-meta">
                <b>${sec.courseCode()}</b> §${sec.sectionNumber()}
                @if (sec.periodCode() != null) · Period <b class="b3c-num">${sec.periodCode()}</b>@endif
                @if (sec.room() != null) · Room ${sec.room()}@endif
                · <b class="b3c-num">${view.roster().size()}</b> ${view.roster().size() == 1 ? "student" : "students"}
            </span>
        @endif
    `,
    pivots = @`
        @if (classHeader != null)
            @template.classes.class_pivots(header = classHeader, activeTab = "gradebook")
        @else
            @template.layout.pivot(label = "Scores", href = "/gradebook/sections/" + sec.sectionId() + (period != null ? "?gradingPeriodId=" + period.id() : ""), current = onScores)
            @template.layout.pivot(label = "Posted grades", href = "/gradebook/sections/" + sec.sectionId() + "?" + periodQueryPrefix + "tab=marks", current = onMarks)
            @template.layout.pivot(label = "Categories (" + view.categories().size() + ")", href = "/gradebook/sections/" + sec.sectionId() + "?" + periodQueryPrefix + "tab=categories", current = onCategories)
        @endif
    `,
    extraCss = "/css/students.css,/css/gradebook.css,/css/gradebook_seating.css,/css/class_workspace.css",
    main = @`
        <div class="gb-page" data-gradebook-page>
            @if (classHeader == null)
                <p class="b3c-note gb-facts">
                    ${sec.teachingBuildingName()}
                    @if (sec.hostSchoolName() != null && !sec.hostSchoolName().equals(sec.schoolName())) · Offered by ${sec.schoolName()}@endif
                    · ${sec.schoolYearName()}
                </p>
            @endif

            <div class="gb-strip" role="toolbar" aria-label="Gradebook controls">
                <div class="gb-strip__group">
                    <nav class="gb-seg" aria-label="Gradebook views">
                        <a class="gb-seg__btn${onScores ? " is-active" : ""}"
                           href="/gradebook/sections/${sec.sectionId()}${period != null ? "?gradingPeriodId=" + period.id() : ""}"
                           aria-current="${onScores ? "page" : null}">Scores</a>
                        <a class="gb-seg__btn${onMarks ? " is-active" : ""}"
                           href="/gradebook/sections/${sec.sectionId()}?${periodQueryPrefix}tab=marks"
                           aria-current="${onMarks ? "page" : null}">Posted grades</a>
                        <a class="gb-seg__btn${onCategories ? " is-active" : ""}"
                           href="/gradebook/sections/${sec.sectionId()}?${periodQueryPrefix}tab=categories"
                           aria-current="${onCategories ? "page" : null}">Categories (${view.categories().size()})</a>
                    </nav>

                    <form method="get" action="/gradebook/sections/${sec.sectionId()}" class="gb-strip__form" data-gb-period-form>
                        <input type="hidden" name="tab" value="${tab}">
                        <label class="b3c-sr-only" for="gb-period-select">${terms.markingPeriodSingular()}</label>
                        <select id="gb-period-select" name="gradingPeriodId" class="app-field__select gb-strip__select" aria-label="${terms.markingPeriodSingular()}" data-gb-period-select>
                            @for (var gp : view.gradingPeriods())
                                <option value="${gp.id()}" selected="${period != null && period.id() == gp.id()}">
                                    ${gp.code()} · ${gp.name()}@if (gp.isLocked()) (Locked)@elseif (gp.isUnlocked()) (Unlocked)@endif
                                </option>
                            @endfor
                        </select>
                        <button type="submit" class="app-button app-button--standard gb-strip__load" data-gb-period-submit>Load</button>
                    </form>

                    @if (classHeader == null && accessibleSections != null && accessibleSections.size() > 1)
                        <form method="get" action="/gradebook/sections/switch" class="gb-strip__form" data-section-switcher>
                            <input type="hidden" name="tab" value="${tab}">
                            <label class="b3c-sr-only" for="gb-section-switch">Class</label>
                            <select id="gb-section-switch" name="sectionId" class="app-field__select gb-strip__select" aria-label="Switch class" data-gb-section-select>
                                @for (var entry : accessibleSections)
                                    !{var opt = entry.section();}
                                    <option value="${opt.sectionId()}" selected="${opt.sectionId() == sec.sectionId()}">@if (opt.periodCode() != null)${opt.periodCode()} · @endif${opt.courseCode()} §${opt.sectionNumber()} · ${opt.courseTitle()}</option>
                                @endfor
                            </select>
                            <button type="submit" class="app-button app-button--standard gb-strip__load" data-gb-section-submit>Switch</button>
                        </form>
                    @endif

                    @if (onScores && period != null)
                        @if (!view.categories().isEmpty())
                            <label class="b3c-sr-only" for="gb-cat-filter">Category filter</label>
                            <select id="gb-cat-filter" class="app-field__select gb-strip__select" aria-label="Filter by category" data-gb-cat-filter>
                                <option value="all">All Categories</option>
                                @for (var cat : view.categories())
                                    <option value="${cat.id()}">${cat.name()}@if (view.weightedMode()) (${GradebookCalculator.formatCompact(cat.weightPercent())}%)@endif</option>
                                @endfor
                                @if (hasUncategorized)
                                    <option value="uncategorized">Uncategorized</option>
                                @endif
                            </select>
                        @endif

                        <label class="b3c-sr-only" for="gb-stu-filter">Filter students</label>
                        <input id="gb-stu-filter"
                               type="search"
                               class="app-field__input gb-strip__search"
                               placeholder="Filter students..."
                               aria-label="Filter students"
                               autocomplete="off"
                               data-gb-stu-filter>
                    @endif
                </div>

                <div class="gb-strip__group gb-strip__group--right">
                    @if (periodLocked)
                        <span class="gb-chip gb-chip--warn">@template.layout.icon(name = "lock")Period Locked</span>
                    @elseif (period != null && period.isUnlocked())
                        <span class="gb-chip gb-chip--accent">Unlocked for Revision</span>
                    @endif
                    @if (!view.editable())
                        <span class="gb-chip">Read-only</span>
                    @endif

                    @template.gradebook.power_tools_panel(
                        section = sec,
                        period = period,
                        assignments = view.assignments(),
                        readOnly = readOnly
                    )

                    @if (!readOnly && onScores && period != null)
                        <button type="button" class="app-button app-button--main gb-strip__new-btn" data-gb-open-drawer>
                            @template.layout.icon(name = "add")New Assignment
                        </button>
                    @endif
                </div>
            </div>

            @if (notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @if (error != null)
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            @if (onCategories)
                <section class="gb-box gb-box--flush" aria-labelledby="gb-categories-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="gb-categories-title">Categories &amp; weights</h2></div>
                    @if (!readOnly)
                        <form method="post" action="/gradebook/sections/${sec.sectionId()}/categories" class="gb-inline-form">
                            @template.layout.csrf()
                            <input type="hidden" name="action" value="create">
                            <input type="hidden" name="gradingPeriodId" value="${periodIdParam}">
                            <div class="sx-field">
                                <label for="cat-new-name">Category name</label>
                                <input id="cat-new-name" type="text" name="name" required maxlength="100" placeholder="Assessments">
                            </div>
                            <div class="sx-field">
                                <label for="cat-new-weight">Weight % (0–100)</label>
                                <input id="cat-new-weight" type="number" name="weightPercent" min="0" max="100" step="0.01" value="0">
                            </div>
                            <div class="sx-field">
                                <label for="cat-new-drop">Drop lowest</label>
                                <input id="cat-new-drop" type="number" name="dropLowest" min="0" step="1" value="0">
                            </div>
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add Category</button>
                        </form>
                    @endif

                    @if (view.categories().isEmpty())
                        <p class="b3c-box__empty">No categories yet. Add weighted categories (for example, Assessments 60% and Practice 40%) or stay in total-points mode.</p>
                    @else
                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide">
                                <caption class="b3c-sr-only">Categories and weights</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Category</th>
                                        <th scope="col" class="b3c-table-wide__num">Weight %</th>
                                        <th scope="col" class="b3c-table-wide__num">Drop lowest</th>
                                        @if (!readOnly)<th scope="col"><span class="b3c-sr-only">Actions</span></th>@endif
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var cat : view.categories())
                                        <tr>
                                            <td class="admin-list__name">${cat.name()}</td>
                                            <td class="b3c-table-wide__num b3c-num">${GradebookCalculator.formatCompact(cat.weightPercent())}%</td>
                                            <td class="b3c-table-wide__num b3c-num">${cat.dropLowest()}</td>
                                            @if (!readOnly)
                                                <td class="b3c-table-wide__actions">
                                                    <form method="post" action="/gradebook/sections/${sec.sectionId()}/categories" class="sx-inline">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="action" value="delete">
                                                        <input type="hidden" name="gradingPeriodId" value="${periodIdParam}">
                                                        <input type="hidden" name="categoryId" value="${cat.id()}">
                                                        <button type="submit" class="app-button app-button--quiet">Remove</button>
                                                    </form>
                                                </td>
                                            @endif
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            @elseif (onMarks)
                <section class="gb-box gb-box--flush" aria-labelledby="gb-marks-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="gb-marks-title">Term marks</h2><span class="b3c-box__meta">Posted marks stay locked until an admin reopens the grading period.</span></div>
                    @if (period == null)
                        <p class="b3c-box__empty">No grading period is configured for this section yet.</p>
                    @else
                        @if (!readOnly)
                            <div class="gb-toolbar gb-toolbar--box">
                                <div class="gb-toolbar__actions">
                                    <form method="post" action="/gradebook/sections/${sec.sectionId()}/sync-term-marks" class="sx-inline">
                                        @template.layout.csrf()
                                        <input type="hidden" name="gradingPeriodId" value="${period.id()}">
                                        <input type="hidden" name="mode" value="draft">
                                        <button type="submit" class="app-button app-button--standard">Sync Draft Marks</button>
                                    </form>
                                    <form method="post" action="/gradebook/sections/${sec.sectionId()}/sync-term-marks" class="sx-inline">
                                        @template.layout.csrf()
                                        <input type="hidden" name="gradingPeriodId" value="${period.id()}">
                                        <input type="hidden" name="mode" value="submit">
                                        <button type="submit" class="app-button app-button--main">Submit &amp; Post Term Marks</button>
                                    </form>
                                </div>
                            </div>
                        @endif

                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide">
                                <caption class="b3c-sr-only">Calculated and synced term marks</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Student</th>
                                        <th scope="col" class="b3c-table-wide__num">Calculated</th>
                                        <th scope="col" class="b3c-table-wide__num">Synced %</th>
                                        <th scope="col">Letter</th>
                                        <th scope="col" class="b3c-table-wide__num">GPA</th>
                                        <th scope="col" class="b3c-table-wide__num">Credits</th>
                                        <th scope="col">Status</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var student : view.roster())
                                        !{var calc = view.gradeFor(student.studentId());}
                                        !{var tm = view.termMarkFor(student.studentId());}
                                        <tr>
                                            <td class="admin-list__name">
                                                @if (student.canViewProfile())
                                                    <a href="/students/${student.studentId()}/record" class="sx-link" data-pii-blur>${student.displayName()}</a>
                                                @else
                                                    <span class="gb-student-name" data-pii-blur>${student.displayName()}</span>
                                                @endif
                                                <span class="gb-student-meta">Student ID <span class="b3c-num" data-pii-blur>${student.sisId()}</span></span>
                                            </td>
                                            <td class="b3c-table-wide__num b3c-num">
                                                @if (calc != null && (calc.percent() != null || calc.incomplete()))
                                                    @if (calc.percent() != null)${calc.percent().toPlainString()}% @endif<strong>${calc.letterGrade() != null ? calc.letterGrade() : ""}</strong>
                                                @else
                                                    —
                                                @endif
                                            </td>
                                            <td class="b3c-table-wide__num b3c-num">${tm != null && tm.percentage() != null ? tm.percentage().toPlainString() + "%" : "—"}</td>
                                            <td><strong>${tm != null && tm.letterGrade() != null ? tm.letterGrade() : "—"}</strong></td>
                                            <td class="b3c-table-wide__num b3c-num">${tm != null && tm.gpaPoints() != null ? tm.gpaPoints().toPlainString() : "—"}</td>
                                            <td class="b3c-table-wide__num b3c-num">${tm != null ? tm.creditsEarned().toPlainString() + " / " + tm.creditsAttempted().toPlainString() : "—"}</td>
                                            <td>
                                                @if (tm == null)
                                                    <span class="gb-chip">Not synced</span>
                                                @elseif ("approved".equalsIgnoreCase(tm.status()))
                                                    <span class="gb-chip gb-chip--ok">@template.layout.icon(name = "lock")Approved</span>
                                                @elseif ("posted".equalsIgnoreCase(tm.status()))
                                                    <span class="gb-chip gb-chip--accent">@template.layout.icon(name = "lock")Posted</span>
                                                @else
                                                    <span class="gb-chip gb-chip--warn">Draft</span>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            @else
                @if (period == null)
                    <p class="b3c-note">No grading period is configured for this section yet.</p>
                @else
                    <form method="post" action="/gradebook/sections/${sec.sectionId()}/scores" data-gb-grid-form>
                        @template.layout.csrf()
                        <input type="hidden" name="gradingPeriodId" value="${period.id()}">

                        <div class="gb-toolbar">
                            <div class="gb-toolbar__actions">
                                <button type="button" class="app-button app-button--quiet" disabled data-gb-undo-btn title="Undo (Ctrl+Z)">
                                    @template.layout.icon(name = "undo")Undo
                                </button>
                                <button type="button" class="app-button app-button--quiet" disabled data-gb-redo-btn title="Redo (Ctrl+Y)">
                                    Redo
                                </button>
                                <button type="button" class="app-button app-button--quiet" disabled="${readOnly || view.assignments().isEmpty()}" data-gb-fill-down-btn title="Fill down column (Ctrl+D)">
                                    Fill Down
                                </button>
                            </div>
                            <div class="gb-toolbar__actions">
                                <span class="gb-status-live" role="status" aria-live="polite" data-gb-status-live></span>
                                <span class="gb-chip gb-chip--warn" role="status" aria-live="polite" data-gb-dirty-badge hidden>Unsaved changes</span>
                                <button type="submit" class="app-button app-button--main gb-save" disabled="${readOnly || view.assignments().isEmpty() || view.roster().isEmpty()}" data-gb-save-btn>
                                    Save Scores
                                </button>
                            </div>
                        </div>

                        <div class="sx-problems" role="alert" data-gb-ajax-error hidden></div>

                        @if (view.roster().isEmpty())
                            <div class="gb-box"><p class="b3c-note">No active students are scheduled in this section.</p></div>
                        @else
                            <section class="gb-sheet" aria-label="Gradebook score sheet">
                                <div class="gb-grid-wrap" data-gb-grid-wrap>
                                    <table class="gb-table" aria-describedby="gb-shorthand-key">
                                        <caption class="b3c-sr-only">Section score grid</caption>
                                        <thead>
                                            <tr>
                                                <th scope="col" class="gb-col-student">Student</th>
                                                <th scope="col" class="gb-col-grade">@if (period != null)${period.code()} grade@else Current grade@endif</th>
                                                @for (var asgn : view.assignments())
                                                    !{var cat = view.categoryFor(asgn.categoryId());}
                                                    !{var catKey = cat != null ? Long.toString(cat.id()) : "uncategorized";}
                                                    !{var compactPts = GradebookCalculator.formatCompact(asgn.pointsPossible());}
                                                    <th scope="col" class="gb-col-item" data-category-id="${catKey}" data-assignment-col="${asgn.id()}">
                                                        <div class="gb-item-head">
                                                            <div class="gb-item-head__top">
                                                                <span class="gb-item-head__cat">@if (cat != null)${cat.name()}@else Uncategorized@endif</span>
                                                                @if (!readOnly)
                                                                    <details class="gb-col-menu" data-gb-col-menu>
                                                                        <summary class="gb-col-menu__trigger" title="Column actions" aria-label="Column actions for ${asgn.title()}">
                                                                            @template.layout.icon(name = "expand_more")
                                                                        </summary>
                                                                        <div class="gb-menu-panel gb-col-menu__panel" role="menu" aria-label="${asgn.title()} actions">
                                                                            <div class="gb-menu-head">${asgn.title()}</div>
                                                                            <button type="button" class="gb-menu-item" role="menuitem" data-gb-col-fill="${compactPts}" data-gb-col-target="${asgn.id()}">
                                                                                @template.layout.icon(name = "check")
                                                                                <span>Fill Empty → Full Credit (${compactPts})</span>
                                                                            </button>
                                                                            <button type="button" class="gb-menu-item" role="menuitem" data-gb-col-fill="M" data-gb-col-target="${asgn.id()}">
                                                                                @template.layout.icon(name = "report")
                                                                                <span>Fill Empty → Missing (M)</span>
                                                                            </button>
                                                                            <button type="button" class="gb-menu-item" role="menuitem" data-gb-col-fill="X" data-gb-col-target="${asgn.id()}">
                                                                                @template.layout.icon(name = "block")
                                                                                <span>Excuse Empty (X)</span>
                                                                            </button>
                                                                            <div class="gb-menu-sep" role="separator"></div>
                                                                            <button type="button" class="gb-menu-item gb-menu-item--danger" role="menuitem" data-gb-col-fill="" data-gb-col-clear="all" data-gb-col-target="${asgn.id()}">
                                                                                @template.layout.icon(name = "backspace")
                                                                                <span>Clear Column</span>
                                                                            </button>
                                                                            <div class="gb-menu-sep" role="separator"></div>
                                                                            <a class="gb-menu-item" role="menuitem" href="/gradebook/sections/${sec.sectionId()}/attachments?gradingPeriodId=${period.id()}">
                                                                                @template.layout.icon(name = "folder")
                                                                                <span>Attachments</span>
                                                                            </a>
                                                                            <a class="gb-menu-item" role="menuitem" href="/gradebook/sections/${sec.sectionId()}/copy-assignments?gradingPeriodId=${period.id()}">
                                                                                @template.layout.icon(name = "content_copy")
                                                                                <span>Copy Assignment</span>
                                                                            </a>
                                                                        </div>
                                                                    </details>
                                                                @endif
                                                            </div>
                                                            <span class="gb-item-head__title" title="${asgn.title()}">${asgn.title()}</span>
                                                            <span class="gb-item-head__meta">
                                                                <span class="b3c-num">${compactPts} pts</span>
                                                                @if (asgn.extraCredit())<span>· EC</span>@endif
                                                                @if (asgn.publishedToPortal())<span>· Portal</span>@endif
                                                                @if (asgn.dueDate() != null)<span class="b3c-num">· ${asgn.dueDate().toString()}</span>@endif
                                                            </span>
                                                        </div>
                                                    </th>
                                                @endfor
                                                @if (view.assignments().isEmpty())
                                                    <th scope="col" class="gb-col-empty">Assignments</th>
                                                @endif
                                            </tr>
                                        </thead>
                                        <tbody>
                                            !{int rowIdx = 0;}
                                            @for (var student : view.roster())
                                                !{var calc = view.gradeFor(student.studentId());}
                                                !{var pillClass = calc == null ? "" : (calc.incomplete() ? " gb-grade-pill--inc" : (calc.percent() == null ? "" : (calc.percent().compareTo(new BigDecimal("80")) >= 0 ? " gb-grade-pill--high" : (calc.percent().compareTo(new BigDecimal("60")) >= 0 ? " gb-grade-pill--mid" : " gb-grade-pill--low"))));}
                                                <tr data-gb-student-row>
                                                    <th scope="row" class="gb-col-student">
                                                        <div class="gb-student-cell">
                                                            <span class="gb-row-n b3c-num" aria-hidden="true">${rowIdx + 1}</span>
                                                            <div class="gb-student-cell__text">
                                                                @if (student.canViewProfile())
                                                                    <a href="/students/${student.studentId()}/record" class="sx-link gb-student-name" data-pii-blur>${student.displayName()}</a>
                                                                @else
                                                                    <span class="gb-student-name" data-pii-blur>${student.displayName()}</span>
                                                                @endif
                                                                <span class="gb-student-meta">
                                                                    <span class="b3c-num" data-pii-blur>${student.sisId()}</span>
                                                                    @if (student.gradeLevel() != null) · Gr <span class="b3c-num">${student.gradeLevel()}</span>@endif
                                                                </span>
                                                            </div>
                                                        </div>
                                                    </th>
                                                    <td class="gb-col-grade">
                                                        <span class="gb-grade-pill${pillClass}" data-gb-grade-pill="${student.studentId()}">
                                                            @if (calc != null && (calc.percent() != null || calc.letterGrade() != null))
                                                                @if (calc.percent() != null)${calc.percent().toPlainString()}% @endif
                                                                @if (calc.letterGrade() != null)${calc.letterGrade()}@endif
                                                            @else
                                                                —
                                                            @endif
                                                        </span>
                                                    </td>
                                                    !{int colIdx = 0;}
                                                    @for (var asgn : view.assignments())
                                                        !{var cat = view.categoryFor(asgn.categoryId());}
                                                        !{var catKey = cat != null ? Long.toString(cat.id()) : "uncategorized";}
                                                        !{var compactPts = GradebookCalculator.formatCompact(asgn.pointsPossible());}
                                                        !{var score = view.scoreFor(student.studentId(), asgn.id());}
                                                        !{var cellVal = score != null ? score.displayValue() : "";}
                                                        !{var updatedIso = score != null && score.updatedAt() != null ? score.updatedAt().toString() : "";}
                                                        <td class="gb-cell" data-gb-cell data-category-id="${catKey}" data-points-possible="${compactPts}">
                                                            <input type="text"
                                                                   class="gb-score-input"
                                                                   name="scores[${student.studentId()}][${asgn.id()}][value]"
                                                                   value="${cellVal}"
                                                                   placeholder="—"
                                                                   autocomplete="off"
                                                                   disabled="${readOnly}"
                                                                   aria-label="${student.displayName()} — ${asgn.title()} score"
                                                                   data-gb-cell-input
                                                                   data-row="${rowIdx}"
                                                                   data-col="${colIdx}"
                                                                   data-student-id="${student.studentId()}"
                                                                   data-assignment-id="${asgn.id()}"
                                                                   data-points-possible="${compactPts}"
                                                                   data-updated-at="${updatedIso}">
                                                            @if (!readOnly)
                                                                <input type="hidden"
                                                                       name="scores[${student.studentId()}][${asgn.id()}][updatedAt]"
                                                                       value="${updatedIso}">
                                                            @endif
                                                        </td>
                                                        !{colIdx++;}
                                                    @endfor
                                                    @if (view.assignments().isEmpty())
                                                        <td class="gb-col-empty">@if (rowIdx == 0)No assignments in this grading period yet.@endif</td>
                                                    @endif
                                                </tr>
                                                !{rowIdx++;}
                                            @endfor
                                        </tbody>
                                    </table>
                                    <p class="gb-filter-empty" role="status" data-gb-filter-empty hidden>We couldn't find any students matching that filter. Try clearing it.</p>
                                </div>

                                <div class="gb-sheet-foot" id="gb-shorthand-key">
                                    <div class="gb-sheet-foot__legend">
                                        <span><span class="gb-key-chip gb-key-chip--m">M</span> Missing</span>
                                        <span><span class="gb-key-chip gb-key-chip--l">L</span> / <span class="gb-key-chip gb-key-chip--l">18L</span> Late</span>
                                        <span><span class="gb-key-chip gb-key-chip--x">X</span> Excused</span>
                                        <span><span class="gb-key-chip gb-key-chip--i">I</span> Incomplete</span>
                                        <span><span class="gb-key-chip">↑↓←→</span> Move</span>
                                        <span><span class="gb-key-chip">Ctrl+S</span> Save</span>
                                    </div>
                                    <div class="gb-sheet-foot__meta">
                                        @if (view.weightedMode())
                                            <span>Weighted (${GradebookCalculator.formatCompact(view.totalWeight())}%)</span>
                                        @else
                                            <span>Total Points</span>
                                        @endif
                                        <span>· Scale: ${view.scaleName()}</span>
                                    </div>
                                </div>
                            </section>
                        @endif
                    </form>

                    @if (!readOnly)
                        <div class="gb-drawer-backdrop" aria-hidden="true" data-gb-drawer-backdrop hidden></div>
                        <aside class="gb-drawer" role="dialog" aria-modal="true" aria-labelledby="gb-drawer-title" tabindex="-1" data-gb-new-drawer hidden>
                            <div class="gb-drawer__head">
                                <h2 id="gb-drawer-title" class="gb-drawer__title">New Assignment</h2>
                                <button type="button" class="app-button app-button--quiet gb-drawer__close" aria-label="Close drawer" data-gb-close-drawer>
                                    @template.layout.icon(name = "close")
                                </button>
                            </div>
                            <form method="post" action="/gradebook/sections/${sec.sectionId()}/assignments" class="gb-drawer__form">
                                @template.layout.csrf()
                                <input type="hidden" name="action" value="create">
                                <input type="hidden" name="gradingPeriodId" value="${period.id()}">
                                <div class="gb-drawer__body">
                                    <div class="gb-drawer__field">
                                        <label for="asgn-title">Title</label>
                                        <input id="asgn-title" type="text" name="title" class="app-field__input" required maxlength="200" placeholder="e.g., Unit 4 Exit Ticket">
                                    </div>
                                    <div class="gb-drawer__field">
                                        <label for="asgn-cat">Category</label>
                                        <select id="asgn-cat" name="categoryId" class="app-field__select">
                                            <option value="">Uncategorized</option>
                                            @for (var cat : view.categories())
                                                <option value="${cat.id()}">${cat.name()}@if (view.weightedMode()) (${GradebookCalculator.formatCompact(cat.weightPercent())}%)@endif</option>
                                            @endfor
                                        </select>
                                    </div>
                                    <div class="gb-drawer__field">
                                        <label for="asgn-pts">Points possible</label>
                                        <input id="asgn-pts" type="number" name="pointsPossible" class="app-field__input" min="0.01" step="0.01" value="10" required>
                                    </div>
                                    <div class="gb-drawer__field">
                                        <label for="asgn-due">Due date</label>
                                        <input id="asgn-due" type="date" name="dueDate" class="app-field__input">
                                    </div>
                                    <label class="app-check gb-check">
                                        <input class="app-check__input" type="checkbox" name="extraCredit" value="true">
                                        <span>Extra credit</span>
                                    </label>
                                    <label class="app-check gb-check">
                                        <input class="app-check__input" type="checkbox" name="publishedToPortal" value="true">
                                        <span>Publish to Student &amp; Parent Portal</span>
                                    </label>
                                </div>
                                <div class="gb-drawer__foot">
                                    <button type="button" class="app-button app-button--standard" data-gb-close-drawer>Cancel</button>
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add Assignment</button>
                                </div>
                            </form>
                        </aside>
                    @endif
                @endif
            @endif
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/islands/gradebook_grid.js")}" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
