@import java.math.BigDecimal
@import org.hydrogen.domain.grading.gradebook.GradebookCalculator
@import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionGradebookView
@import org.hydrogen.web.security.TemplateSecurity
@import org.hydrogen.web.ui.shell.UiShellContext
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SectionGradebookView view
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
<%-- A class's gradebook on the grammar of the design pass: one column, the class as the page's title, the pages of the
     gradebook as lower-case pivots (scores, term marks, categories), a toolbar (grading period, state chips, the
     actions with Save scores as the one main button) and the grid as a spreadsheet. The grid keeps every input, hidden
     field and data-gb-* hook that gradebook_grid.js reads; the look comes from gradebook.css. --%>
@template.layout.b3c_shell(
    pageTitle = "Gradebook · " + sec.courseCode() + " §" + sec.sectionNumber(),
    districtName = districtName,
    schoolName = sec.teachingBuildingName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Gradebook",
    heading = sec.courseTitle(),
    stepper = @`
        <span class="b3c-list-meta">
            <b>${sec.courseCode()}</b> §${sec.sectionNumber()}
            @if (sec.periodCode() != null) · Period <b class="b3c-num">${sec.periodCode()}</b>@endif
            @if (sec.room() != null) · Room ${sec.room()}@endif
            · <b class="b3c-num">${view.roster().size()}</b> ${view.roster().size() == 1 ? "student" : "students"}
        </span>
    `,
    pivots = @`
        @template.layout.pivot(label = "Scores", href = "/gradebook/sections/" + sec.sectionId() + (period != null ? "?gradingPeriodId=" + period.id() : ""), current = !onCategories && !onMarks)
        @template.layout.pivot(label = "Posted grades", href = "/gradebook/sections/" + sec.sectionId() + "?" + periodQueryPrefix + "tab=marks", current = onMarks)
        @template.layout.pivot(label = "Categories (" + view.categories().size() + ")", href = "/gradebook/sections/" + sec.sectionId() + "?" + periodQueryPrefix + "tab=categories", current = onCategories)
    `,
    extraCss = "/css/students.css,/css/gradebook.css,/css/gradebook_seating.css",
    main = @`
        <div class="gb-page" data-gradebook-page>
            <p class="b3c-note gb-facts">
                ${sec.teachingBuildingName()}
                @if (sec.hostSchoolName() != null && !sec.hostSchoolName().equals(sec.schoolName())) · Offered by ${sec.schoolName()}@endif
                · ${sec.schoolYearName()}
            </p>

            <div class="gb-bar">
                <form method="get" action="/gradebook/sections/${sec.sectionId()}" class="gb-bar__group">
                    <input type="hidden" name="tab" value="${tab}">
                    <label for="gb-period-select">${terms.markingPeriodSingular()}</label>
                    <select id="gb-period-select" name="gradingPeriodId" class="app-field__select">
                        @for (var gp : view.gradingPeriods())
                            <option value="${gp.id()}" selected="${period != null && period.id() == gp.id()}">
                                ${gp.code()} · ${gp.name()}@if (gp.isLocked()) (Locked)@elseif (gp.isUnlocked()) (Unlocked)@endif
                            </option>
                        @endfor
                    </select>
                    <button type="submit" class="app-button app-button--standard">Load</button>
                </form>

                <div class="gb-bar__group">
                    @if (periodLocked)
                        <span class="gb-chip gb-chip--warn">@template.layout.icon(name = "lock")Period Locked</span>
                    @elseif (period != null && period.isUnlocked())
                        <span class="gb-chip gb-chip--accent">Unlocked for Revision</span>
                    @elseif (period != null)
                        <span class="gb-chip gb-chip--ok">@template.layout.icon(name = "check")Open</span>
                    @endif
                    @if (view.weightedMode())
                        <span class="gb-chip">Weighted (${GradebookCalculator.formatCompact(view.totalWeight())}%)</span>
                    @else
                        <span class="gb-chip">Total Points</span>
                    @endif
                    <span class="gb-chip">Scale: ${view.scaleName()}</span>
                    @if (!view.editable())
                        <span class="gb-chip">Read-only</span>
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
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="gb-marks-title">Term marks</h2><span class="b3c-box__meta">Posted marks cannot be overwritten unless the grading period is unlocked.</span></div>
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
                                                    <a href="/students/${student.studentId()}" class="sx-link" data-pii-blur>${student.displayName()}</a>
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
                    @template.gradebook.power_tools_panel(
                        section = sec,
                        period = period,
                        assignments = view.assignments(),
                        readOnly = readOnly
                    )
                    @if (!readOnly)
                        <details class="b3c-details gb-new">
                            <summary class="gb-new__summary">@template.layout.icon(name = "add")New assignment</summary>
                            <div class="b3c-details__body">
                                <form method="post" action="/gradebook/sections/${sec.sectionId()}/assignments" class="gb-inline-form">
                                    @template.layout.csrf()
                                    <input type="hidden" name="action" value="create">
                                    <input type="hidden" name="gradingPeriodId" value="${period.id()}">
                                    <div class="sx-field">
                                        <label for="asgn-title">Title</label>
                                        <input id="asgn-title" type="text" name="title" required maxlength="200" placeholder="Unit 1 Quiz">
                                    </div>
                                    <div class="sx-field">
                                        <label for="asgn-cat">Category</label>
                                        <select id="asgn-cat" name="categoryId" class="app-field__select">
                                            <option value="">Uncategorized</option>
                                            @for (var cat : view.categories())
                                                <option value="${cat.id()}">${cat.name()}</option>
                                            @endfor
                                        </select>
                                    </div>
                                    <div class="sx-field">
                                        <label for="asgn-pts">Points possible</label>
                                        <input id="asgn-pts" type="number" name="pointsPossible" min="0.01" step="0.01" value="10" required>
                                    </div>
                                    <div class="sx-field">
                                        <label for="asgn-due">Due date</label>
                                        <input id="asgn-due" type="date" name="dueDate">
                                    </div>
                                    <label class="app-check gb-check">
                                        <input class="app-check__input" type="checkbox" name="extraCredit" value="true">
                                        <span>Extra credit</span>
                                    </label>
                                    <label class="app-check gb-check">
                                        <input class="app-check__input" type="checkbox" name="publishedToPortal" value="true">
                                        <span>Publish to portal</span>
                                    </label>
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add Assignment</button>
                                </form>
                            </div>
                        </details>
                    @endif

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
                            <div class="gb-grid-wrap">
                                <table class="gb-table" aria-describedby="gb-shorthand-key">
                                    <caption class="b3c-sr-only">Section score grid</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col" class="gb-col-student">Student</th>
                                            <th scope="col" class="gb-col-grade">@if (period != null)${period.code()} grade@else Current grade@endif</th>
                                            @for (var asgn : view.assignments())
                                                !{var cat = view.categoryFor(asgn.categoryId());}
                                                <th scope="col" class="gb-col-item">
                                                    <div class="gb-item-head">
                                                        @if (cat != null)<span class="gb-item-head__cat">${cat.name()}</span>@endif
                                                        <span class="gb-item-head__title">${asgn.title()}</span>
                                                        <span class="gb-item-head__meta">
                                                            <span class="b3c-num">${GradebookCalculator.formatCompact(asgn.pointsPossible())} pts</span>
                                                            @if (asgn.extraCredit())<span>· EC</span>@endif
                                                            @if (asgn.publishedToPortal())<span>· Portal</span>@endif
                                                            @if (asgn.dueDate() != null)<span class="b3c-num">· ${asgn.dueDate().toString()}</span>@endif
                                                        </span>
                                                    </div>
                                                </th>
                                            @endfor
                                            @if (view.assignments().isEmpty())
                                                <th scope="col">Assignments</th>
                                            @endif
                                        </tr>
                                    </thead>
                                    <tbody>
                                        !{int rowIdx = 0;}
                                        @for (var student : view.roster())
                                            !{var calc = view.gradeFor(student.studentId());}
                                            !{var pillClass = calc == null ? "" : (calc.incomplete() ? " gb-grade-pill--inc" : (calc.percent() == null ? "" : (calc.percent().compareTo(new BigDecimal("80")) >= 0 ? " gb-grade-pill--high" : (calc.percent().compareTo(new BigDecimal("60")) >= 0 ? " gb-grade-pill--mid" : " gb-grade-pill--low"))));}
                                            <tr>
                                                <th scope="row" class="gb-col-student">
                                                    <span class="gb-row-n b3c-num" aria-hidden="true">${rowIdx + 1}</span>
                                                    @if (student.canViewProfile())
                                                        <a href="/students/${student.studentId()}" class="sx-link gb-student-name" data-pii-blur>${student.displayName()}</a>
                                                    @else
                                                        <span class="gb-student-name" data-pii-blur>${student.displayName()}</span>
                                                    @endif
                                                    <span class="gb-student-meta">
                                                        Student ID <span class="b3c-num" data-pii-blur>${student.sisId()}</span>
                                                        @if (student.gradeLevel() != null) · Grade <span class="b3c-num">${student.gradeLevel()}</span>@endif
                                                    </span>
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
                                                    !{var score = view.scoreFor(student.studentId(), asgn.id());}
                                                    !{var cellVal = score != null ? score.displayValue() : "";}
                                                    !{var updatedIso = score != null && score.updatedAt() != null ? score.updatedAt().toString() : "";}
                                                    <td class="gb-cell" data-gb-cell>
                                                        <input type="text"
                                                               class="gb-score-input"
                                                               name="scores[${student.studentId()}][${asgn.id()}][value]"
                                                               value="${cellVal}"
                                                               autocomplete="off"
                                                               disabled="${readOnly}"
                                                               aria-label="${student.displayName()} — ${asgn.title()} score"
                                                               data-gb-cell-input
                                                               data-row="${rowIdx}"
                                                               data-col="${colIdx}"
                                                               data-student-id="${student.studentId()}"
                                                               data-assignment-id="${asgn.id()}"
                                                               data-points-possible="${asgn.pointsPossible().toPlainString()}"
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
                                                    <td>@if (rowIdx == 0)No assignments in this grading period yet.@endif</td>
                                                @endif
                                            </tr>
                                            !{rowIdx++;}
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif

                        <div class="gb-key" id="gb-shorthand-key">
                            <span class="gb-key__item gb-key__item--m"><i>M</i>Missing, counts as 0</span>
                            <span class="gb-key__item gb-key__item--ex"><i>EX</i>Excused, not counted</span>
                            <span class="gb-key__item gb-key__item--l"><i>L</i>Late</span>
                            <span class="gb-key__item gb-key__item--i"><i>I</i>Incomplete</span>
                            <span class="gb-key__item gb-key__item--d"><i></i>Changed, not saved</span>
                            <span class="gb-key__help">Type a score, <kbd>85%</kbd> or <kbd>M</kbd> <kbd>EX</kbd> <kbd>L</kbd> <kbd>I</kbd> · <kbd>Ctrl+D</kbd> fills down · <kbd>Ctrl+Z</kbd>/<kbd>Y</kbd> undo/redo</span>
                        </div>
                    </form>
                @endif
            @endif
        </div>
        <script src="/js/gradebook_grid.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
