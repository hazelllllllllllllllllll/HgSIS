@import java.util.List
@import org.hydrogen.domain.attendance.AttendanceCode
@import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkBatchHistoryRow
@import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkEntryPreview
@import org.hydrogen.domain.attendance.AttendanceProductivityModels.BulkEntryRequest
@import org.hydrogen.domain.attendance.AttendanceProductivityModels.BusRouteOption
@import org.hydrogen.domain.attendance.AttendanceProductivityModels.PeriodCodeOption
@import org.hydrogen.domain.attendance.AttendanceProductivityModels.SectionOption
@import org.hydrogen.domain.attendance.AttendanceQueryService.SchoolSummary
@import org.hydrogen.web.ui.shell.UiShellContext
@param String districtName
@param String schoolScopeName
@param boolean privacyBlurred
@param String currentPath
@param String pivotDate
@param List<SchoolSummary> schools
@param long activeSchoolId
@param BulkEntryRequest form
@param String rawManualSisIds
@param List<AttendanceCode> allCodes
@param List<BusRouteOption> busRoutes
@param List<SectionOption> sections
@param List<String> gradeLevels
@param List<PeriodCodeOption> periodOptions
@param BulkEntryPreview preview
@param List<BulkBatchHistoryRow> recentBatches
@param boolean canManageTruancy
@param String notice
@param String error
!{String targetKind = form.targetKind() != null ? form.targetKind() : "bus_route";
  String periodScope = form.periodScope() != null ? form.periodScope() : "full_day";
  boolean hasPreview = preview != null && preview.ok();
  String startDateVal = form.startDate() != null ? form.startDate().toString() : pivotDate;
  String endDateVal = form.endDate() != null ? form.endDate().toString() : pivotDate;
  String schoolAmp = activeSchoolId > 0 ? "&schoolId=" + activeSchoolId : "";
  String schoolOnly = activeSchoolId > 0 ? "?schoolId=" + activeSchoolId : "";
  var terms = UiShellContext.terminology();}
@template.layout.b3c_shell(
    pageTitle = "Bulk Attendance Entry",
    districtName = districtName,
    schoolName = schoolScopeName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Attendance",
    heading = "Bulk attendance entry",
    stepper = @`<span class="b3c-list-meta">Scope <b class="b3c-num">${schoolScopeName}</b></span>`,
    pivots = @`
        @template.layout.pivot(label = "Today", href = "/attendance/clerk?date=" + pivotDate + schoolAmp, current = false)
        @template.layout.pivot(label = "Bulk entry", href = "/attendance/clerk/bulk?schoolId=" + activeSchoolId + "&date=" + pivotDate, current = true)
        @template.layout.pivot(label = "Excuses", href = "/attendance/excuses" + schoolOnly, current = false)
        @if (canManageTruancy)
            @template.layout.pivot(label = "Truancy", href = "/attendance/truancy" + schoolOnly, current = false)
        @endif
    `,
    extraCss = "/css/attendance_bulk_truancy.css",
    main = @`
        <div class="abt-page">
            @if (schools.size() > 1)
                <form method="get" action="/attendance/clerk/bulk" class="b3c-filter">
                    <div class="app-field">
                        <label class="app-field__label" for="abt-school-switch">Building</label>
                        <select id="abt-school-switch" name="schoolId" class="app-field__select">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == activeSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <input type="hidden" name="date" value="${pivotDate}">
                    <button type="submit" class="app-button app-button--standard">Switch building</button>
                </form>
            @endif

            @if (error != null)
                <div class="abt-banner abt-banner--danger" role="alert">
                    <div class="abt-banner__body">
                        @template.layout.icon(name = "error")
                        <div>
                            <p class="abt-banner__title">Unable to process bulk attendance</p>
                            <p class="abt-banner__text">${error}</p>
                        </div>
                    </div>
                </div>
            @elseif (notice != null)
                <div class="abt-banner abt-banner--ok" role="status">
                    <div class="abt-banner__body">
                        @template.layout.icon(name = "check_circle")
                        <div>
                            <p class="abt-banner__title">Bulk attendance applied</p>
                            <p class="abt-banner__text">${notice}</p>
                        </div>
                    </div>
                </div>
            @endif

            <ol class="abt-steps" aria-label="Bulk attendance steps">
                <li class="abt-step ${hasPreview ? "is-done" : "is-active"}">
                    <span class="abt-step__num">1</span>
                    <span>Select targets, dates and attendance code</span>
                </li>
                <li class="abt-step ${hasPreview ? "is-active" : ""}">
                    <span class="abt-step__num">2</span>
                    <span>Review conflicts and apply bulk marks</span>
                </li>
            </ol>

            <section class="b3c-box" id="abt-step-1" aria-labelledby="abt-step1-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="abt-step1-title">Step 1 · Select target group and attendance mark</h2>
                </div>
                <form method="post" action="/attendance/clerk/bulk/preview" class="abt-form-grid abt-bulk-form">
                    @template.layout.csrf()
                    <input type="hidden" name="schoolId" value="${activeSchoolId}">

                    <fieldset class="abt-mode-group abt-form-grid__full">
                        <legend class="app-field__label">Target group</legend>
                        <div class="abt-mode-grid">
                            <label class="abt-mode-card" for="abt-mode-bus">
                                <input id="abt-mode-bus" type="radio" name="targetKind" value="bus_route" checked="${"bus_route".equals(targetKind)}">
                                @template.layout.icon(name = "route")
                                <span>Bus route</span>
                            </label>
                            <label class="abt-mode-card" for="abt-mode-section">
                                <input id="abt-mode-section" type="radio" name="targetKind" value="section" checked="${"section".equals(targetKind)}">
                                @template.layout.icon(name = "school")
                                <span>Section</span>
                            </label>
                            <label class="abt-mode-card" for="abt-mode-grade">
                                <input id="abt-mode-grade" type="radio" name="targetKind" value="grade_level" checked="${"grade_level".equals(targetKind)}">
                                @template.layout.icon(name = "group")
                                <span>Grade level</span>
                            </label>
                            <label class="abt-mode-card" for="abt-mode-ids">
                                <input id="abt-mode-ids" type="radio" name="targetKind" value="manual_list" checked="${"manual_list".equals(targetKind)}">
                                @template.layout.icon(name = "table_rows")
                                <span>Pasted ${terms.localIdLabel()}s</span>
                            </label>
                        </div>
                    </fieldset>

                    <div class="abt-target-pane abt-target-pane--bus">
                        <div class="app-field">
                            <label class="app-field__label" for="abt-route-id">Bus route</label>
                            <select id="abt-route-id" name="routeId" class="app-field__select">
                                <option value="">Select a bus route</option>
                                @for (var route : busRoutes)
                                    <option value="${route.id()}" selected="${form.routeId() != null && form.routeId() == route.id()}">${route.displayLabel()}</option>
                                @endfor
                            </select>
                            <p class="abt-field-hint">Matches active riders whose weekday schedule and effective dates cover each target date.</p>
                        </div>
                    </div>

                    <div class="abt-target-pane abt-target-pane--section">
                        <div class="app-field">
                            <label class="app-field__label" for="abt-section-id">Section</label>
                            <select id="abt-section-id" name="sectionId" class="app-field__select">
                                <option value="">Select a section</option>
                                @for (var sec : sections)
                                    <option value="${sec.id()}" selected="${form.sectionId() != null && form.sectionId() == sec.id()}">${sec.displayLabel()}</option>
                                @endfor
                            </select>
                        </div>
                    </div>

                    <div class="abt-target-pane abt-target-pane--grade">
                        <div class="app-field">
                            <label class="app-field__label" for="abt-grade-level">Grade level</label>
                            <select id="abt-grade-level" name="gradeLevel" class="app-field__select">
                                <option value="">Select a grade level</option>
                                @for (var g : gradeLevels)
                                    <option value="${g}" selected="${g.equals(form.gradeLevel())}">Grade ${g}</option>
                                @endfor
                            </select>
                        </div>
                    </div>

                    <div class="abt-target-pane abt-target-pane--ids">
                        <div class="app-field">
                            <label class="app-field__label" for="abt-manual-ids">Pasted ${terms.localIdLabel()}s</label>
                            <textarea id="abt-manual-ids" name="manualSisIds" class="app-field__input app-field__input--multiline app-code" rows="4" placeholder="Paste ${terms.localIdLabel()}s separated by commas, spaces, or new lines" data-pii-blur>${rawManualSisIds}</textarea>
                            <p class="abt-field-hint">Up to 500 ${terms.localIdLabel()}s per batch. IDs outside this ${terms.buildingSingular().toLowerCase(java.util.Locale.ROOT)} appear as unmatched in preview.</p>
                        </div>
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="abt-start-date">Start date</label>
                        <input id="abt-start-date" name="startDate" type="date" class="app-field__input" value="${startDateVal}" required>
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="abt-end-date">End date</label>
                        <input id="abt-end-date" name="endDate" type="date" class="app-field__input" value="${endDateVal}" required>
                    </div>

                    <fieldset class="abt-mode-group abt-form-grid__full">
                        <legend class="app-field__label">Period scope</legend>
                        <div class="abt-mode-grid abt-mode-grid--two">
                            <label class="abt-mode-card" for="abt-period-full">
                                <input id="abt-period-full" type="radio" name="periodScope" value="full_day" checked="${!"specific_periods".equals(periodScope)}">
                                @template.layout.icon(name = "date_range")
                                <span>Full day (all scheduled periods)</span>
                            </label>
                            <label class="abt-mode-card" for="abt-period-specific">
                                <input id="abt-period-specific" type="radio" name="periodScope" value="specific_periods" checked="${"specific_periods".equals(periodScope)}">
                                @template.layout.icon(name = "schedule")
                                <span>Specific periods</span>
                            </label>
                        </div>
                    </fieldset>

                    <div class="abt-period-pane">
                        <span class="app-field__label">Choose periods to mark</span>
                        @if (periodOptions.isEmpty())
                            <p class="abt-field-hint">No bell periods are configured for this building.</p>
                        @else
                            <div class="abt-period-checks">
                                @for (var po : periodOptions)
                                    <div class="app-check">
                                        <input id="abt-per-${po.code()}" class="app-check__input" type="checkbox" name="periodCodes" value="${po.code()}" checked="${form.periodCodes().contains(po.code())}">
                                        <label for="abt-per-${po.code()}">${po.code()} · ${po.label()}</label>
                                    </div>
                                @endfor
                            </div>
                        @endif
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="abt-code">Attendance code</label>
                        <select id="abt-code" name="attendanceCode" class="app-field__select" required>
                            <option value="">Select an attendance code</option>
                            @for (var c : allCodes)
                                <option value="${c.code()}" selected="${c.code().equalsIgnoreCase(form.attendanceCode())}">${c.code()} · ${c.label()}${c.requiresNote() ? " (note required)" : ""}</option>
                            @endfor
                        </select>
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="abt-comment">Reason note</label>
                        <input id="abt-comment" name="comment" type="text" class="app-field__input" maxlength="400" value="${form.comment() != null ? form.comment() : ""}" placeholder="Example: Bus 14 snow delay or robotics field trip" autocomplete="off">
                    </div>

                    <div class="app-check">
                        <input type="hidden" name="lockMarks" value="false">
                        <input id="abt-lock-marks" class="app-check__input" type="checkbox" name="lockMarks" value="true" checked="${form.lockMarks()}">
                        <label for="abt-lock-marks">Lock marks against teacher overwrite</label>
                    </div>

                    <div class="app-check">
                        <input type="hidden" name="overwriteLocked" value="false">
                        <input id="abt-overwrite-locked" class="app-check__input" type="checkbox" name="overwriteLocked" value="true" checked="${form.overwriteLocked()}">
                        <label for="abt-overwrite-locked">Overwrite existing desk-locked marks</label>
                    </div>

                    <div class="abt-form-actions">
                        <a class="app-button app-button--standard" href="/attendance/clerk/bulk?schoolId=${activeSchoolId}&amp;date=${pivotDate}">Reset</a>
                        <button type="submit" class="app-button app-button--main">
                            @template.layout.icon(name = "fact_check")Preview affected rows
                        </button>
                    </div>
                </form>
            </section>

            @if (hasPreview)
                <section class="b3c-box b3c-box--flush" id="abt-step-2" aria-labelledby="abt-step2-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="abt-step2-title">Step 2 · Conflict preview · ${preview.targetLabel()}</h2>
                        <span class="b3c-box__meta">
                            Code <code class="app-code">${preview.attendanceCode()}</code> · <span class="b3c-num">${preview.startDate().toString()}</span> to <span class="b3c-num">${preview.endDate().toString()}</span>
                        </span>
                    </div>

                    @if (!preview.unmatchedSisIds().isEmpty())
                        <div class="abt-banner abt-banner--warn" role="status">
                            <div class="abt-banner__body">
                                @template.layout.icon(name = "warning")
                                <div>
                                    <p class="abt-banner__title">${preview.unmatchedSisIds().size()} Student ID(s) not matched at this building</p>
                                    <p class="abt-banner__text"><span class="app-code" data-pii-blur>${String.join(", ", preview.unmatchedSisIds())}</span></p>
                                </div>
                            </div>
                        </div>
                    @endif

                    <div class="abt-summary-bar">
                        <div class="abt-summary-bar__chips">
                            <span class="b3c-chip b3c-chip--info">
                                @template.layout.icon(name = "group")<span class="b3c-num">${preview.matchedStudentCount()}</span> students
                            </span>
                            <span class="b3c-chip b3c-chip--ok">
                                @template.layout.icon(name = "check")<span class="b3c-num">${preview.willApplyCount()}</span> will apply
                            </span>
                            @if (preview.lockedConflictCount() > 0)
                                <span class="b3c-chip ${preview.overwriteLocked() ? "b3c-chip--alert" : "b3c-chip--warn"}">
                                    @template.layout.icon(name = "lock")<span class="b3c-num">${preview.lockedConflictCount()}</span> ${preview.overwriteLocked() ? "locked — will overwrite" : "locked — skipped"}
                                </span>
                            @endif
                            @if (preview.unscheduledStudentDays() > 0)
                                <span class="b3c-chip">
                                    <span class="b3c-num">${preview.unscheduledStudentDays()}</span> unscheduled student-day(s)
                                </span>
                            @endif
                        </div>

                        <form method="post" action="/attendance/clerk/bulk/commit" class="abt-inline-form">
                            @template.layout.csrf()
                            <input type="hidden" name="schoolId" value="${activeSchoolId}">
                            <input type="hidden" name="targetKind" value="${targetKind}">
                            @if (form.routeId() != null)<input type="hidden" name="routeId" value="${form.routeId()}">@endif
                            @if (form.sectionId() != null)<input type="hidden" name="sectionId" value="${form.sectionId()}">@endif
                            @if (form.gradeLevel() != null)<input type="hidden" name="gradeLevel" value="${form.gradeLevel()}">@endif
                            <input type="hidden" name="manualSisIds" value="${rawManualSisIds}">
                            <input type="hidden" name="startDate" value="${startDateVal}">
                            <input type="hidden" name="endDate" value="${endDateVal}">
                            <input type="hidden" name="periodScope" value="${periodScope}">
                            @for (var pCode : form.periodCodes())
                                <input type="hidden" name="periodCodes" value="${pCode}">
                            @endfor
                            <input type="hidden" name="attendanceCode" value="${preview.attendanceCode()}">
                            <input type="hidden" name="lockMarks" value="${form.lockMarks() ? "true" : "false"}">
                            <input type="hidden" name="overwriteLocked" value="${form.overwriteLocked() ? "true" : "false"}">
                            @if (form.comment() != null)<input type="hidden" name="comment" value="${form.comment()}">@endif
                            <a class="app-button app-button--standard" href="#abt-step-1">@template.layout.icon(name = "arrow_back")Modify selection</a>
                            <button type="submit" class="app-button app-button--main" disabled="${preview.willApplyCount() == 0}">
                                @template.layout.icon(name = "task_alt")Apply bulk marks (${preview.willApplyCount()})
                            </button>
                        </form>
                    </div>

                    @if (preview.previewSlots().isEmpty())
                        <p class="b3c-box__empty">No in-session scheduled periods matched the selected target and dates.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Bulk attendance preview rows">
                            <table class="b3c-table-wide abt-stack">
                                <caption class="b3c-sr-only">Bulk attendance dry-run preview</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Student</th>
                                        <th scope="col">${terms.localIdLabel()}</th>
                                        <th scope="col">Date &amp; period</th>
                                        <th scope="col">Current mark</th>
                                        <th scope="col">Proposed</th>
                                        <th scope="col">Row status</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var slot : preview.previewSlots())
                                        <tr class="${"locked_skip".equals(slot.rowStatus()) ? "abt-row--locked" : ("locked_overwrite".equals(slot.rowStatus()) ? "abt-row--overwrite" : "")}">
                                            <th scope="row" data-label="Student">
                                                <a href="/students/${slot.studentId()}/attendance" data-pii-blur>${slot.displayName()}</a>
                                            </th>
                                            <td class="b3c-num" data-label="${terms.localIdLabel()}" data-pii-blur>${slot.sisId()}</td>
                                            <td class="b3c-num" data-label="Date &amp; period">${slot.attendanceDate().toString()} · ${slot.sectionLabel()}</td>
                                            <td data-label="Current mark">
                                                @if (slot.existingCode() == null)
                                                    <span class="b3c-quiet">Unmarked</span>
                                                @else
                                                    <code class="app-code">${slot.existingCode()}</code>
                                                    @if (slot.clerkLocked())
                                                        <span class="b3c-quiet">(Desk locked)</span>
                                                    @endif
                                                @endif
                                            </td>
                                            <td data-label="Proposed"><code class="app-code">${preview.attendanceCode()}</code></td>
                                            <td data-label="Row status">
                                                @if ("locked_skip".equals(slot.rowStatus()))
                                                    <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "lock")Locked — will skip</span>
                                                @elseif ("locked_overwrite".equals(slot.rowStatus()))
                                                    <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "warning")Locked — will overwrite</span>
                                                @else
                                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Ready</span>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" id="abt-batch-history" aria-labelledby="abt-history-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="abt-history-title">@template.layout.icon(name = "history")Recent bulk attendance batches</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${recentBatches.size()}</span> recorded</span>
                </div>
                @if (recentBatches.isEmpty())
                    <p class="b3c-box__empty">No bulk attendance batches have been committed yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Recent bulk attendance batches">
                        <table class="b3c-table-wide abt-stack">
                            <caption class="b3c-sr-only">Recent bulk attendance batches</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Target</th>
                                    <th scope="col">Dates</th>
                                    <th scope="col">Code</th>
                                    <th scope="col" class="b3c-table-wide__num">Students</th>
                                    <th scope="col" class="b3c-table-wide__num">Applied</th>
                                    <th scope="col" class="b3c-table-wide__num">Locked skipped</th>
                                    <th scope="col">Recorded by</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var b : recentBatches)
                                    <tr>
                                        <th scope="row" data-label="Target">
                                            <span>${b.targetLabel() != null ? b.targetLabel() : b.targetKind()}</span>
                                            @if (b.comment() != null)
                                                <span class="abt-cell-meta">${b.comment()}</span>
                                            @endif
                                        </th>
                                        <td class="b3c-num" data-label="Dates">${b.startDate().toString()}@if (!b.startDate().equals(b.endDate())) – ${b.endDate().toString()}@endif</td>
                                        <td data-label="Code"><code class="app-code">${b.attendanceCode()}</code></td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Students">${b.targetStudentCount()}</td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Applied">${b.appliedCount()}</td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Locked skipped">${b.skippedLockedCount()}</td>
                                        <td data-label="Recorded by">${b.actorName()}</td>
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
