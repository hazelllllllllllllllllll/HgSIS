@import java.util.List
@import org.hydrogen.domain.attendance.SeatingChartModels.SeatingChartView
@import org.hydrogen.domain.grading.gradebook.GradebookModels.AccessibleSection
@import org.hydrogen.web.attendance.TeacherAttendanceController.CodeOption
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SeatingChartView chart
@param List<CodeOption> codeOptions
@param List<AccessibleSection> accessibleSections = java.util.List.of()
@param org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext classHeader = null
@param String notice
@param String error
!{var dateStr = chart.attendanceDate().toString();}
!{var cleanSeatingUrl = "/attendance/sections/" + chart.sectionId() + "/seating?date=" + dateStr;}
!{var deskModeUrl = cleanSeatingUrl + "&deskMode=1";}
!{var deskModeToggleHref = chart.deskModeActive() ? cleanSeatingUrl : deskModeUrl;}
!{var defaultCode = codeOptions.stream().filter(CodeOption::defaultPresent).map(CodeOption::code).findFirst().orElse(codeOptions.isEmpty() ? "" : codeOptions.get(0).code());}
<%-- Visual Classroom Seating Chart & Roll Call:
     Projection-Safe Default mode renders ONLY seat coordinates, display names, and attendance controls.
     Opt-in Private Desk Mode (?deskMode=1) is server-side forced OFF when Privacy Blur is active and
     renders ONLY Tier-1 teacher-authorized indicators (zero Tier-3 clinical notes or custody details). --%>
@template.layout.b3c_shell(
    pageTitle = "Seating Chart · " + chart.courseCode() + " §" + chart.sectionNumber(),
    districtName = districtName,
    schoolName = chart.buildingName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Attendance",
    linkModuleCrumb = false,
    heading = classHeader != null ? null : chart.courseTitle(),
    recordHeader = @`
        @if (classHeader != null)
            @template.classes.class_header(
                header = classHeader,
                activeTab = "seating",
                dateParam = dateStr,
                showDeskModeToggle = true,
                deskMode = chart.deskModeActive(),
                privacyBlurred = privacyBlurred,
                deskModeHref = deskModeToggleHref
            )
        @endif
    `,
    headerActions = @`
        @if (classHeader == null)
            <a class="app-button app-button--standard" href="/gradebook/sections/${chart.sectionId()}">@template.layout.icon(name = "grading")Gradebook</a>
        @endif
    `,
    stepper = @`
        @if (classHeader == null)
            <span class="b3c-list-meta">
                <b>${chart.courseCode()}</b> §${chart.sectionNumber()}
                @if (chart.periodCode() != null) · Period <b class="b3c-num">${chart.periodCode()}</b>@endif
                @if (chart.room() != null) · Room ${chart.room()}@endif
                · <span class="b3c-num">${dateStr}</span>
            </span>
        @endif
    `,
    pivots = @`
        @if (classHeader != null)
            @template.classes.class_pivots(header = classHeader, activeTab = "seating", dateParam = dateStr)
        @else
            @template.layout.pivot(label = "Class attendance", href = "/attendance/sections/" + chart.sectionId() + "?date=" + dateStr, current = false)
            @template.layout.pivot(label = "Seating chart", href = cleanSeatingUrl, current = true)
        @endif
    `,
    extraCss = "/css/students.css,/css/gradebook_seating.css,/css/class_workspace.css",
    main = @`
        <div class="gbs-page"
             data-seating-chart
             data-default-code="${defaultCode}"
             data-desk-mode="${chart.deskModeActive() ? "true" : "false"}"
             data-clean-url="${cleanSeatingUrl}">

            <div class="b3c-filter">
                <form method="get" action="/attendance/sections/${chart.sectionId()}/seating" class="gbs-inline-form">
                    @if (chart.deskModeActive())
                        <input type="hidden" name="deskMode" value="1">
                    @endif
                    <div class="app-field">
                        <label for="gbs-seat-date">Date</label>
                        <input id="gbs-seat-date" type="date" name="date" class="app-field__input" value="${dateStr}">
                    </div>
                    <button type="submit" class="app-button app-button--standard">Load</button>
                </form>

                @if (classHeader == null && accessibleSections != null && accessibleSections.size() > 1)
                    <form method="get" action="/attendance/sections/${chart.sectionId()}/seating/switch" class="gbs-inline-form" data-section-switcher>
                        <input type="hidden" name="date" value="${dateStr}">
                        @if (chart.deskModeActive())
                            <input type="hidden" name="deskMode" value="1">
                        @endif
                        <div class="app-field">
                            <label for="gbs-section-switch">Class</label>
                            <select id="gbs-section-switch" name="targetSectionId" class="app-field__select">
                                @for (var entry : accessibleSections)
                                    !{var opt = entry.section();}
                                    <option value="${opt.sectionId()}" selected="${opt.sectionId() == chart.sectionId()}">@if (opt.periodCode() != null)${opt.periodCode()} · @endif${opt.courseCode()} §${opt.sectionNumber()} · ${opt.courseTitle()}</option>
                                @endfor
                            </select>
                        </div>
                        <button type="submit" class="app-button app-button--standard">Switch</button>
                    </form>
                @endif

                @if (chart.submitted())
                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Submitted@if (chart.submittedByName() != null) by ${chart.submittedByName()}@endif</span>
                @else
                    <span class="b3c-chip b3c-chip--warn">Not yet submitted</span>
                @endif

                @if (!chart.deskModeActive())
                    <span class="b3c-chip b3c-chip--ok" data-gbs-safe-mode-chip>
                        @template.layout.icon(name = "verified")Projection-safe · Confidential flags hidden
                    </span>
                @endif

                @if (!chart.deskModeAllowed())
                    <span class="app-button app-button--standard gbs-desk-disabled" aria-disabled="true" data-gbs-desk-disabled>
                        @template.layout.icon(name = "lock")Private Desk Mode off while Privacy Blur is On
                    </span>
                @elseif (chart.deskModeActive())
                    <a class="app-button app-button--danger" href="${cleanSeatingUrl}" aria-pressed="true" data-gbs-desk-toggle>
                        @template.layout.icon(name = "lock")Exit Private Desk Mode
                    </a>
                @else
                    <a class="app-button app-button--standard" href="${deskModeUrl}" data-gbs-desk-toggle>
                        @template.layout.icon(name = "visibility")Private Desk Mode — hide before projecting
                    </a>
                @endif
            </div>

            @if (chart.deskModeActive())
                <div class="gbs-banner gbs-banner--warn gbs-desk-banner" role="status">
                    <div class="gbs-banner__body">
                        @template.layout.icon(name = "warning")
                        <div>
                            <p class="gbs-banner__title">Private Desk Mode is active — hide before projecting or sharing your screen.</p>
                            <p class="gbs-banner__text">Showing authorized Tier-1 indicators only. Clinical notes and custody details are never shown here.</p>
                        </div>
                    </div>
                    <a class="app-button app-button--standard" href="${cleanSeatingUrl}">Exit Desk Mode</a>
                </div>
            @elseif (error != null)
                <div class="gbs-banner gbs-banner--danger" role="alert">
                    <div class="gbs-banner__body">
                        @template.layout.icon(name = "error")
                        <div>
                            <p class="gbs-banner__title">${error}</p>
                        </div>
                    </div>
                </div>
            @elseif (notice != null)
                <div class="gbs-banner gbs-banner--ok" role="status">
                    <div class="gbs-banner__body">
                        @template.layout.icon(name = "check_circle")
                        <div>
                            <p class="gbs-banner__title">${notice}</p>
                        </div>
                    </div>
                </div>
            @endif

            @if (chart.deskModeActive() && error != null)
                <div class="sx-problems" role="alert">${error}</div>
            @elseif (chart.deskModeActive() && notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <form method="post" action="/attendance/sections/${chart.sectionId()}/seating/mark" class="gbs-page">
                @template.layout.csrf()
                <input type="hidden" name="date" value="${dateStr}">
                @if (chart.deskModeActive())
                    <input type="hidden" name="deskMode" value="1">
                @endif

                <section class="b3c-box" aria-labelledby="gbs-chart-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="gbs-chart-title">
                            @template.layout.icon(name = "grid_view")Seating chart · <span class="b3c-num">${chart.rowsCount()}</span> rows x <span class="b3c-num">${chart.colsCount()}</span> columns@if (chart.layoutLabel() != null) · ${chart.layoutLabel()}@endif
                        </h2>
                        <span class="b3c-box__meta" data-seating-summary aria-live="polite">
                            Roster: <span class="b3c-num">${chart.totalRosterCount()}</span>
                        </span>
                    </div>

                    <div class="gbs-section-actions">
                        <p class="b3c-note">Marks: @for (var o : codeOptions)<b>${o.code()}</b> ${o.label()} · @endfor Unmarked students are saved as Present.</p>
                        <div class="gbs-section-actions__group">
                            <button type="button" class="app-button app-button--standard" data-mark-all-present>
                                Mark all unmarked present
                            </button>
                            <button type="submit" class="app-button app-button--main" data-seating-submit>
                                @template.layout.icon(name = "task_alt")Submit attendance
                            </button>
                        </div>
                    </div>

                    <div class="gbs-front-board">Front of classroom / board</div>

                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Classroom seating grid">
                        <div class="gbs-grid gbs-grid--cols-${chart.clampedColumns()}" role="grid" aria-label="Classroom seating chart">
                            @for (var cell : chart.cells())
                                @if (cell.occupied())
                                    <div class="gbs-seat${cell.clerkLocked() ? " gbs-seat--locked" : ""}"
                                         role="gridcell"
                                         data-seat-coord="${cell.coordinateLabel()}"
                                         data-attendance-row
                                         data-student-id="${cell.studentId()}"
                                         data-locked="${cell.clerkLocked() ? "true" : "false"}"
                                         data-desk-set="${cell.deskSet() ? "true" : "false"}">
                                        <div>
                                            <div class="gbs-seat__head">
                                                <span class="gbs-seat__coord b3c-num">${cell.coordinateLabel()}</span>
                                                @if (cell.deskSet() && !cell.clerkLocked())
                                                    <span class="b3c-chip">Desk set</span>
                                                @endif
                                            </div>
                                            <div class="cls-seat-identity">
                                                @if (cell.studentId() != null)
                                                    <img class="cls-seat-photo" src="/students/${cell.studentId()}/photo" alt="" data-pii-blur data-photo-fallback>
                                                @endif
                                                <span class="gbs-seat__name" data-pii-blur>${cell.displayName()}</span>
                                            </div>
                                        </div>

                                        @if (chart.deskModeActive() && cell.deskIndicators() != null && cell.deskIndicators().hasAny())
                                            <div class="gbs-desk-flags" data-gbs-desk-flags>
                                                @if (cell.deskIndicators().hasHealthAlert())
                                                    <span class="gbs-flag gbs-flag--health">
                                                        @template.layout.icon(name = "assignment_ind")${cell.deskIndicators().healthChipLabel() != null ? cell.deskIndicators().healthChipLabel() : "Health Alert"}
                                                    </span>
                                                @endif
                                                @if (cell.deskIndicators().hasSupportPlan())
                                                    @if (cell.deskIndicators().accommodationReceiptAcknowledged())
                                                        <span class="gbs-flag gbs-flag--plan">
                                                            @template.layout.icon(name = "accessibility_new")${cell.deskIndicators().planTypeLabel()} · Accommodations
                                                        </span>
                                                    @else
                                                        <a class="gbs-flag gbs-flag--plan" href="/sped/accommodations/my-receipts?status=pending">
                                                            @template.layout.icon(name = "accessibility_new")${cell.deskIndicators().planTypeLabel()} · Review needed
                                                        </a>
                                                    @endif
                                                @endif
                                                @if (cell.deskIndicators().hasElIndicator())
                                                    <span class="gbs-flag gbs-flag--el">
                                                        @template.layout.icon(name = "language")${cell.deskIndicators().elChipLabel()}
                                                    </span>
                                                @endif
                                            </div>
                                        @endif

                                        @if (cell.clerkLocked())
                                            <span class="b3c-chip b3c-chip--warn" data-locked-badge>
                                                @template.layout.icon(name = "lock")Locked by desk
                                            </span>
                                        @else
                                            <div class="gbs-seat__marks" role="radiogroup" aria-label="Attendance mark for seat ${cell.coordinateLabel()}">
                                                @for (var o : codeOptions)
                                                    !{var isChecked = !cell.deskSet() && o.code().equalsIgnoreCase(cell.attendanceCode());}
                                                    !{var codeLower = o.code().toLowerCase(java.util.Locale.ROOT);}
                                                    !{var toneClass = o.defaultPresent() || "p".equals(codeLower) ? " gbs-mark-btn--present" : ("t".equals(codeLower) || codeLower.startsWith("t") ? " gbs-mark-btn--tardy" : " gbs-mark-btn--absent");}
                                                    <label class="gbs-mark-btn${toneClass}">
                                                        <input type="radio"
                                                               data-attendance-radio
                                                               name="marks[${cell.studentId()}]"
                                                               value="${o.code()}"
                                                               checked="${isChecked}">
                                                        ${o.code()}<span class="b3c-sr-only"> ${o.label()}</span>
                                                    </label>
                                                @endfor
                                            </div>
                                        @endif
                                    </div>
                                @else
                                    <div class="gbs-seat gbs-seat--empty" role="gridcell" data-seat-coord="${cell.coordinateLabel()}">
                                        <span class="gbs-seat__coord b3c-num">${cell.coordinateLabel()}</span>
                                        <span class="gbs-seat__pref">Empty seat</span>
                                    </div>
                                @endif
                            @endfor
                        </div>
                    </div>
                </section>

                @if (!chart.unassigned().isEmpty())
                    <section class="b3c-box" aria-labelledby="gbs-unseated-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="gbs-unseated-title">
                                @template.layout.icon(name = "person")Unseated students
                            </h2>
                            <span class="b3c-box__meta"><span class="b3c-num">${chart.unassigned().size()}</span> not yet placed on the grid</span>
                        </div>
                        <div class="gbs-unseated-list">
                            @for (var stu : chart.unassigned())
                                <div class="gbs-seat${stu.clerkLocked() ? " gbs-seat--locked" : ""}"
                                     data-attendance-row
                                     data-student-id="${stu.studentId()}"
                                     data-locked="${stu.clerkLocked() ? "true" : "false"}"
                                     data-desk-set="${stu.deskSet() ? "true" : "false"}">
                                    <div>
                                        <span class="gbs-seat__coord">Unseated</span>
                                        <div class="cls-seat-identity">
                                            <img class="cls-seat-photo" src="/students/${stu.studentId()}/photo" alt="" data-pii-blur data-photo-fallback>
                                            <span class="gbs-seat__name" data-pii-blur>${stu.displayName()}</span>
                                        </div>
                                    </div>

                                    @if (chart.deskModeActive() && stu.deskIndicators() != null && stu.deskIndicators().hasAny())
                                        <div class="gbs-desk-flags" data-gbs-desk-flags>
                                            @if (stu.deskIndicators().hasHealthAlert())
                                                <span class="gbs-flag gbs-flag--health">
                                                    @template.layout.icon(name = "assignment_ind")${stu.deskIndicators().healthChipLabel() != null ? stu.deskIndicators().healthChipLabel() : "Health Alert"}
                                                </span>
                                            @endif
                                            @if (stu.deskIndicators().hasSupportPlan())
                                                @if (stu.deskIndicators().accommodationReceiptAcknowledged())
                                                    <span class="gbs-flag gbs-flag--plan">
                                                        @template.layout.icon(name = "accessibility_new")${stu.deskIndicators().planTypeLabel()} · Accommodations
                                                    </span>
                                                @else
                                                    <a class="gbs-flag gbs-flag--plan" href="/sped/accommodations/my-receipts?status=pending">
                                                        @template.layout.icon(name = "accessibility_new")${stu.deskIndicators().planTypeLabel()} · Review needed
                                                    </a>
                                                @endif
                                            @endif
                                            @if (stu.deskIndicators().hasElIndicator())
                                                <span class="gbs-flag gbs-flag--el">
                                                    @template.layout.icon(name = "language")${stu.deskIndicators().elChipLabel()}
                                                </span>
                                            @endif
                                        </div>
                                    @endif

                                    @if (stu.clerkLocked())
                                        <span class="b3c-chip b3c-chip--warn" data-locked-badge>
                                            @template.layout.icon(name = "lock")Locked by desk
                                        </span>
                                    @else
                                        <div class="gbs-seat__marks" role="radiogroup" aria-label="Attendance mark for unseated student">
                                            @for (var o : codeOptions)
                                                !{var isChecked = !stu.deskSet() && o.code().equalsIgnoreCase(stu.attendanceCode());}
                                                !{var codeLower = o.code().toLowerCase(java.util.Locale.ROOT);}
                                                !{var toneClass = o.defaultPresent() || "p".equals(codeLower) ? " gbs-mark-btn--present" : ("t".equals(codeLower) || codeLower.startsWith("t") ? " gbs-mark-btn--tardy" : " gbs-mark-btn--absent");}
                                                <label class="gbs-mark-btn${toneClass}">
                                                    <input type="radio"
                                                           data-attendance-radio
                                                           name="marks[${stu.studentId()}]"
                                                           value="${o.code()}"
                                                           checked="${isChecked}">
                                                    ${o.code()}<span class="b3c-sr-only"> ${o.label()}</span>
                                                </label>
                                            @endfor
                                        </div>
                                    @endif
                                </div>
                            @endfor
                        </div>
                    </section>
                @endif
            </form>

            @if (chart.canEditChart())
                <details class="b3c-details" data-gbs-layout-editor>
                    <summary>@template.layout.icon(name = "tune")Edit seating chart layout</summary>
                    <div class="b3c-details__body">
                        <div class="b3c-forms">
                            <section class="b3c-box" aria-labelledby="gbs-grid-dims-title">
                                <div class="b3c-box__head">
                                    <h2 class="b3c-box__title" id="gbs-grid-dims-title">Grid dimensions &amp; roster fill</h2>
                                </div>

                                <form method="post" action="/attendance/sections/${chart.sectionId()}/seating/grid" class="gbs-form-grid">
                                    @template.layout.csrf()
                                    <input type="hidden" name="date" value="${dateStr}">
                                    @if (chart.deskModeActive())<input type="hidden" name="deskMode" value="1">@endif

                                    <div class="app-field">
                                        <label for="gbs-rows-count">Rows (1–12)</label>
                                        <input id="gbs-rows-count" name="rowsCount" type="number" min="1" max="12"
                                               class="app-field__input b3c-num" value="${chart.rowsCount()}" required>
                                    </div>

                                    <div class="app-field">
                                        <label for="gbs-cols-count">Columns (1–12)</label>
                                        <input id="gbs-cols-count" name="colsCount" type="number" min="1" max="12"
                                               class="app-field__input b3c-num" value="${chart.colsCount()}" required>
                                    </div>

                                    <div class="app-field gbs-form-grid__full">
                                        <label for="gbs-layout-label">Layout label (optional)</label>
                                        <input id="gbs-layout-label" name="layoutLabel" type="text" maxlength="100"
                                               class="app-field__input"
                                               value="${chart.layoutLabel() != null ? chart.layoutLabel() : ""}"
                                               placeholder="Lab groups or rows">
                                    </div>

                                    <div class="gbs-form-actions">
                                        <button type="submit" class="app-button app-button--standard">
                                            @template.layout.icon(name = "save")Save dimensions
                                        </button>
                                    </div>
                                </form>

                                <div class="gbs-section-actions">
                                    <form method="post" action="/attendance/sections/${chart.sectionId()}/seating/auto-fill" class="gbs-inline-form">
                                        @template.layout.csrf()
                                        <input type="hidden" name="date" value="${dateStr}">
                                        @if (chart.deskModeActive())<input type="hidden" name="deskMode" value="1">@endif
                                        <button type="submit" class="app-button app-button--standard">
                                            @template.layout.icon(name = "format_list_numbered")Auto-fill alphabetically
                                        </button>
                                    </form>

                                    <form method="post" action="/attendance/sections/${chart.sectionId()}/seating/clear" class="gbs-inline-form">
                                        @template.layout.csrf()
                                        <input type="hidden" name="date" value="${dateStr}">
                                        @if (chart.deskModeActive())<input type="hidden" name="deskMode" value="1">@endif
                                        <button type="submit" class="app-button app-button--danger">
                                            @template.layout.icon(name = "delete")Clear all seats
                                        </button>
                                    </form>
                                </div>
                            </section>

                            <section class="b3c-box" aria-labelledby="gbs-seat-assign-title">
                                <div class="b3c-box__head">
                                    <h2 class="b3c-box__title" id="gbs-seat-assign-title">Assign, swap, or clear seats</h2>
                                </div>

                                <form method="post" action="/attendance/sections/${chart.sectionId()}/seating/assign" class="gbs-form-grid">
                                    @template.layout.csrf()
                                    <input type="hidden" name="date" value="${dateStr}">
                                    @if (chart.deskModeActive())<input type="hidden" name="deskMode" value="1">@endif

                                    <div class="app-field">
                                        <label for="gbs-assign-student">Student</label>
                                        <select id="gbs-assign-student" name="studentId" class="app-field__select" required>
                                            <option value="">Choose student</option>
                                            @for (var stu : chart.unassigned())
                                                <option value="${stu.studentId()}">${stu.displayName()} (Unseated)</option>
                                            @endfor
                                            @for (var cell : chart.cells())
                                                @if (cell.occupied())
                                                    <option value="${cell.studentId()}">${cell.displayName()} (${cell.coordinateLabel()})</option>
                                                @endif
                                            @endfor
                                        </select>
                                    </div>

                                    <div class="app-field">
                                        <label for="gbs-assign-coord">Target seat</label>
                                        <select id="gbs-assign-coord" name="coordinate" class="app-field__select" required>
                                            @for (var cell : chart.cells())
                                                <option value="${cell.coordinateLabel()}">
                                                    ${cell.coordinateLabel()}@if (cell.occupied()) (${cell.displayName()})@else (Empty)@endif
                                                </option>
                                            @endfor
                                        </select>
                                    </div>

                                    <div class="gbs-form-actions">
                                        <button type="submit" class="app-button app-button--standard">Assign seat</button>
                                    </div>
                                </form>

                                <form method="post" action="/attendance/sections/${chart.sectionId()}/seating/swap" class="gbs-form-grid">
                                    @template.layout.csrf()
                                    <input type="hidden" name="date" value="${dateStr}">
                                    @if (chart.deskModeActive())<input type="hidden" name="deskMode" value="1">@endif

                                    <div class="app-field">
                                        <label for="gbs-swap-a">Seat A</label>
                                        <select id="gbs-swap-a" name="seatA" class="app-field__select" data-gbs-swap-a required>
                                            @for (var cell : chart.cells())
                                                <option value="${cell.coordinateLabel()}">
                                                    ${cell.coordinateLabel()}@if (cell.occupied()) (${cell.displayName()})@else (Empty)@endif
                                                </option>
                                            @endfor
                                        </select>
                                    </div>

                                    <div class="app-field">
                                        <label for="gbs-swap-b">Seat B</label>
                                        <select id="gbs-swap-b" name="seatB" class="app-field__select" data-gbs-swap-b required>
                                            @for (var cell : chart.cells())
                                                <option value="${cell.coordinateLabel()}">
                                                    ${cell.coordinateLabel()}@if (cell.occupied()) (${cell.displayName()})@else (Empty)@endif
                                                </option>
                                            @endfor
                                        </select>
                                    </div>

                                    <div class="gbs-form-actions">
                                        <button type="submit" class="app-button app-button--standard">
                                            @template.layout.icon(name = "compare_arrows")Swap seats
                                        </button>
                                    </div>
                                </form>

                                <form method="post" action="/attendance/sections/${chart.sectionId()}/seating/unassign" class="gbs-form-grid">
                                    @template.layout.csrf()
                                    <input type="hidden" name="date" value="${dateStr}">
                                    @if (chart.deskModeActive())<input type="hidden" name="deskMode" value="1">@endif

                                    <div class="app-field gbs-form-grid__full">
                                        <label for="gbs-unassign-coord">Remove student from seat</label>
                                        <select id="gbs-unassign-coord" name="coordinate" class="app-field__select">
                                            @for (var cell : chart.cells())
                                                @if (cell.occupied())
                                                    <option value="${cell.coordinateLabel()}">${cell.coordinateLabel()} · ${cell.displayName()}</option>
                                                @endif
                                            @endfor
                                        </select>
                                    </div>

                                    <div class="gbs-form-actions">
                                        <button type="submit" class="app-button app-button--text">
                                            @template.layout.icon(name = "delete")Remove from seat
                                        </button>
                                    </div>
                                </form>
                            </section>
                        </div>
                    </div>
                </details>
            @endif
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/islands/seating_chart.js")}" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
