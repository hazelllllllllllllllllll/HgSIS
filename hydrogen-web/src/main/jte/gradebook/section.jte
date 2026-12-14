@import java.math.BigDecimal
@import org.hydrogen.domain.grading.gradebook.GradebookCalculator
@import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionGradebookView
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SectionGradebookView view
@param String tab
@param String notice
@param String error
!{var sec = view.section();}
!{var period = view.selectedPeriod();}
!{var periodLocked = period != null && period.isLocked();}
!{var readOnly = !view.editable() || periodLocked;}
!{var periodIdParam = period != null ? Long.toString(period.id()) : "";}
!{var periodQueryPrefix = period != null ? "gradingPeriodId=" + period.id() + "&" : "";}
@template.layout.b3c_shell(
    pageTitle = "Gradebook · " + sec.courseCode() + " §" + sec.sectionNumber(),
    districtName = districtName,
    schoolName = sec.teachingBuildingName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Gradebook",
    stepper = @`
        <span class="b3c-list-meta">
            <b>${sec.courseCode()}</b> §${sec.sectionNumber()}
            @if (sec.periodCode() != null) · Period <b class="b3c-num">${sec.periodCode()}</b>@endif
            @if (period != null) · <span class="b3c-num">${period.code()}</span>@endif
        </span>
    `,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item${"scores".equals(tab) ? " is-active" : ""}" href="/gradebook/sections/${sec.sectionId()}@if(period != null)?gradingPeriodId=${period.id()}@endif" aria-current="${"scores".equals(tab) ? "page" : null}">@template.layout.icon(name = "grading")Scores Grid</a></li>
            <li><a class="b3c-tree-item${"categories".equals(tab) ? " is-active" : ""}" href="/gradebook/sections/${sec.sectionId()}?${periodQueryPrefix}tab=categories" aria-current="${"categories".equals(tab) ? "page" : null}">@template.layout.icon(name = "category")Categories (${view.categories().size()})</a></li>
            <li><a class="b3c-tree-item${"marks".equals(tab) ? " is-active" : ""}" href="/gradebook/sections/${sec.sectionId()}?${periodQueryPrefix}tab=marks" aria-current="${"marks".equals(tab) ? "page" : null}">@template.layout.icon(name = "sync")Term Marks</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/gradebook.css">
        <div class="gb-page" data-gradebook-page>
            <div class="b3c-sec-head">
                <h1>${sec.courseCode()} · ${sec.courseTitle()} (§${sec.sectionNumber()})</h1>
                <span class="b3c-sec-meta">
                    ${sec.teachingBuildingName()}
                    @if (sec.hostSchoolName() != null && !sec.hostSchoolName().equals(sec.schoolName())) · Offered by ${sec.schoolName()}@endif
                    @if (sec.room() != null) · Room ${sec.room()}@endif
                    · ${sec.schoolYearName()}
                </span>
            </div>

            <div class="gb-bar">
                <form method="get" action="/gradebook/sections/${sec.sectionId()}" class="gb-bar__group">
                    <input type="hidden" name="tab" value="${tab}">
                    <label for="gb-period-select">Grading Period</label>
                    <select id="gb-period-select" name="gradingPeriodId">
                        @for (var gp : view.gradingPeriods())
                            <option value="${gp.id()}" selected="${period != null && period.id() == gp.id()}">
                                ${gp.code()} · ${gp.name()}@if (gp.isLocked()) (Locked)@elseif (gp.isUnlocked()) (Unlocked)@endif
                            </option>
                        @endfor
                    </select>
                    <button type="submit" class="sx-button sx-button-quiet">Load</button>
                </form>

                <div class="gb-bar__group">
                    @if (view.weightedMode())
                        <span class="gb-chip gb-chip--accent">Weighted (${GradebookCalculator.formatCompact(view.totalWeight())}%)</span>
                    @else
                        <span class="gb-chip">Total Points</span>
                    @endif
                    <span class="gb-chip">Scale: ${view.scaleName()}</span>
                    @if (periodLocked)
                        <span class="gb-chip gb-chip--warn">@template.layout.icon(name = "lock")Period Locked</span>
                    @elseif (period != null && period.isUnlocked())
                        <span class="gb-chip gb-chip--accent">Unlocked for Revision</span>
                    @endif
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

            @if ("categories".equals(tab))
                <section class="gb-box" aria-label="Gradebook categories">
                    <h2 class="gb-box__title">@template.layout.icon(name = "category")Categories &amp; Weights</h2>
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
                            <button type="submit" class="sx-button">@template.layout.icon(name = "add")Add Category</button>
                        </form>
                    @endif

                    @if (view.categories().isEmpty())
                        <p class="b3c-note">No categories yet. Add weighted categories (for example, Assessments 60% and Practice 40%) or stay in total-points mode.</p>
                    @else
                        <div class="gb-grid-wrap">
                            <table class="gb-table">
                                <thead>
                                    <tr>
                                        <th scope="col">Category</th>
                                        <th scope="col">Weight %</th>
                                        <th scope="col">Drop lowest</th>
                                        @if (!readOnly)<th scope="col">Actions</th>@endif
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var cat : view.categories())
                                        <tr>
                                            <td>${cat.name()}</td>
                                            <td>${GradebookCalculator.formatCompact(cat.weightPercent())}%</td>
                                            <td>${cat.dropLowest()}</td>
                                            @if (!readOnly)
                                                <td>
                                                    <form method="post" action="/gradebook/sections/${sec.sectionId()}/categories" class="sx-inline">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="action" value="delete">
                                                        <input type="hidden" name="gradingPeriodId" value="${periodIdParam}">
                                                        <input type="hidden" name="categoryId" value="${cat.id()}">
                                                        <button type="submit" class="sx-button sx-button-quiet">@template.layout.icon(name = "delete")Remove</button>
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
            @elseif ("marks".equals(tab))
                <section class="gb-box" aria-label="Staged term marks">
                    <h2 class="gb-box__title">@template.layout.icon(name = "sync")Term Marks Sync</h2>
                    @if (period == null)
                        <p class="b3c-note">No grading period is configured for this section yet.</p>
                    @else
                        @if (!readOnly)
                            <div class="gb-toolbar">
                                <div class="gb-toolbar__actions">
                                    <form method="post" action="/gradebook/sections/${sec.sectionId()}/sync-term-marks" class="sx-inline">
                                        @template.layout.csrf()
                                        <input type="hidden" name="gradingPeriodId" value="${period.id()}">
                                        <input type="hidden" name="mode" value="draft">
                                        <button type="submit" class="sx-button sx-button-quiet">@template.layout.icon(name = "sync")Sync Draft Marks</button>
                                    </form>
                                    <form method="post" action="/gradebook/sections/${sec.sectionId()}/sync-term-marks" class="sx-inline">
                                        @template.layout.csrf()
                                        <input type="hidden" name="gradingPeriodId" value="${period.id()}">
                                        <input type="hidden" name="mode" value="submit">
                                        <button type="submit" class="sx-button">@template.layout.icon(name = "check")Submit &amp; Post Term Marks</button>
                                    </form>
                                </div>
                                <span class="b3c-note">Posted marks cannot be overwritten unless the grading period is unlocked.</span>
                            </div>
                        @endif

                        <div class="gb-grid-wrap">
                            <table class="gb-table">
                                <thead>
                                    <tr>
                                        <th scope="col">Student</th>
                                        <th scope="col">Calculated</th>
                                        <th scope="col">Synced %</th>
                                        <th scope="col">Letter</th>
                                        <th scope="col">GPA</th>
                                        <th scope="col">Credits</th>
                                        <th scope="col">Status</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var student : view.roster())
                                        !{var calc = view.gradeFor(student.studentId());}
                                        !{var tm = view.termMarkFor(student.studentId());}
                                        <tr>
                                            <td>
                                                @if (student.canViewProfile())
                                                    <a href="/students/${student.studentId()}" class="sx-link" data-pii-blur>${student.displayName()}</a>
                                                @else
                                                    <span class="gb-student-name" data-pii-blur>${student.displayName()}</span>
                                                @endif
                                                <span class="gb-student-meta">ID <span data-pii-blur>${student.sisId()}</span></span>
                                            </td>
                                            <td>
                                                @if (calc != null && (calc.percent() != null || calc.incomplete()))
                                                    @if (calc.percent() != null)${calc.percent().toPlainString()}% @endif<strong>${calc.letterGrade() != null ? calc.letterGrade() : ""}</strong>
                                                @else
                                                    —
                                                @endif
                                            </td>
                                            <td>${tm != null && tm.percentage() != null ? tm.percentage().toPlainString() + "%" : "—"}</td>
                                            <td><strong>${tm != null && tm.letterGrade() != null ? tm.letterGrade() : "—"}</strong></td>
                                            <td>${tm != null && tm.gpaPoints() != null ? tm.gpaPoints().toPlainString() : "—"}</td>
                                            <td>${tm != null ? tm.creditsEarned().toPlainString() + " / " + tm.creditsAttempted().toPlainString() : "—"}</td>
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
                    @if (!readOnly)
                        <details class="sx-details">
                            <summary>@template.layout.icon(name = "add")New Assignment</summary>
                            <div class="gb-box">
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
                                        <select id="asgn-cat" name="categoryId">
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
                                    <label class="gb-check">
                                        <input type="checkbox" name="extraCredit" value="true">
                                        Extra credit
                                    </label>
                                    <label class="gb-check">
                                        <input type="checkbox" name="publishedToPortal" value="true">
                                        Publish to portal
                                    </label>
                                    <button type="submit" class="sx-button">@template.layout.icon(name = "add")Add Assignment</button>
                                </form>
                            </div>
                        </details>
                    @endif

                    <form method="post" action="/gradebook/sections/${sec.sectionId()}/scores" data-gb-grid-form>
                        @template.layout.csrf()
                        <input type="hidden" name="gradingPeriodId" value="${period.id()}">

                        <div class="gb-toolbar">
                            <div class="gb-toolbar__actions">
                                <button type="submit" class="sx-button" disabled="${readOnly || view.assignments().isEmpty() || view.roster().isEmpty()}" data-gb-save-btn>
                                    @template.layout.icon(name = "save")Save Scores
                                </button>
                                <button type="button" class="sx-button sx-button-quiet" disabled data-gb-undo-btn title="Undo (Ctrl+Z)">
                                    @template.layout.icon(name = "undo")Undo
                                </button>
                                <button type="button" class="sx-button sx-button-quiet" disabled data-gb-redo-btn title="Redo (Ctrl+Y)">
                                    @template.layout.icon(name = "replay")Redo
                                </button>
                                <button type="button" class="sx-button sx-button-quiet" disabled="${readOnly || view.assignments().isEmpty()}" data-gb-fill-down-btn title="Fill down column (Ctrl+D)">
                                    @template.layout.icon(name = "arrow_downward")Fill Down
                                </button>
                                <span class="gb-chip gb-chip--warn" role="status" aria-live="polite" data-gb-dirty-badge hidden>Unsaved changes</span>
                            </div>
                            <span class="gb-status-live" role="status" aria-live="polite" data-gb-status-live></span>
                        </div>

                        <div class="sx-problems" role="alert" data-gb-ajax-error hidden></div>

                        <div class="gb-key" id="gb-shorthand-key">
                            <span>Shorthand:</span>
                            <span><kbd>85</kbd> points</span>
                            <span><kbd>85%</kbd> percent</span>
                            <span><kbd>M</kbd> missing (0)</span>
                            <span><kbd>L</kbd> / <kbd>L 85</kbd> late</span>
                            <span><kbd>X</kbd> / <kbd>E</kbd> exempt</span>
                            <span><kbd>I</kbd> incomplete</span>
                            <span>· <kbd>Ctrl+D</kbd> fill down · <kbd>Ctrl+Z</kbd>/<kbd>Y</kbd> undo/redo</span>
                        </div>

                        @if (view.roster().isEmpty())
                            <p class="b3c-note">No active students are scheduled in this section.</p>
                        @else
                            <div class="gb-grid-wrap">
                                <table class="gb-table" aria-describedby="gb-shorthand-key">
                                    <thead>
                                        <tr>
                                            <th scope="col" class="gb-col-student">Student</th>
                                            <th scope="col" class="gb-col-grade">Current Grade</th>
                                            @for (var asgn : view.assignments())
                                                !{var cat = view.categoryFor(asgn.categoryId());}
                                                <th scope="col" class="gb-col-item">
                                                    <div class="gb-item-head">
                                                        <span class="gb-item-head__title">${asgn.title()}</span>
                                                        <span class="gb-item-head__meta">
                                                            @if (cat != null)<span>${cat.name()}</span> · @endif
                                                            <span>${GradebookCalculator.formatCompact(asgn.pointsPossible())} pts</span>
                                                            @if (asgn.extraCredit())<span>· EC</span>@endif
                                                            @if (asgn.publishedToPortal())<span>· Portal</span>@endif
                                                            @if (asgn.dueDate() != null)<span>· ${asgn.dueDate().toString()}</span>@endif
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
                                                    @if (student.canViewProfile())
                                                        <a href="/students/${student.studentId()}" class="sx-link gb-student-name" data-pii-blur>${student.displayName()}</a>
                                                    @else
                                                        <span class="gb-student-name" data-pii-blur>${student.displayName()}</span>
                                                    @endif
                                                    <span class="gb-student-meta">
                                                        ID <span data-pii-blur>${student.sisId()}</span>
                                                        @if (student.gradeLevel() != null) · Grade ${student.gradeLevel()}@endif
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
                    </form>
                @endif
            @endif
        </div>
        <script src="/js/gradebook_grid.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `,
    rail = @`
        <h2 class="b3c-act-head">Gradebook</h2>
        <p class="b3c-note">Roster: ${view.roster().size()} · Assignments: ${view.assignments().size()}</p>
        <h2 class="b3c-act-head">Scale</h2>
        <p class="b3c-note">${view.scaleName()}</p>
    `
)
