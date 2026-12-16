@import org.hydrogen.web.calendar.CalendarPageModels.CalendarIndexModel
@param CalendarIndexModel page
@template.layout.b3c_shell(
    pageTitle = "District Calendar",
    districtName = page.districtName(),
    schoolName = "District administration",
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Calendar",
    heading = "District calendar",
    stepper = @`<span class="b3c-list-meta">${page.selectedSchoolYearName()} · <b class="b3c-num">${page.kpiProjectedDays()}</b> / ${page.kpiRequiredDays()} days</span>`,
    headerActions = @`
        @if (page.canManageSelectedScope())
            <a class="app-button app-button--standard" href="#cal-generate">@template.layout.icon(name = "edit_calendar")Generate calendar</a>
            <a class="app-button app-button--main" href="#cal-snow-day">@template.layout.icon(name = "cloud")Mark snow day</a>
        @endif
    `,
    pivots = @`
        @template.calendar.pivots(
            current = "calendar",
            canViewCalendar = page.pivots().canViewCalendar(),
            canManageCalendar = page.pivots().canManageCalendar(),
            canManageGrading = page.pivots().canManageGrading(),
            canManageAttendanceCodes = page.pivots().canManageAttendanceCodes()
        )
    `,
    extraCss = "/css/calendar_admin.css",
    main = @`
        <div class="cal-page">
            @if (page.banner() != null)
                <div class="cal-banner ${page.banner().modifier()}" role="${page.banner().role()}">
                    <div>
                        <p class="cal-banner__title">${page.banner().title()}</p>
                        @if (page.banner().detail() != null)
                            <p class="cal-banner__text">${page.banner().detail()}</p>
                        @endif
                    </div>
                    @if (page.banner().actionLabel() != null && page.banner().actionHref() != null)
                        <a class="app-button app-button--standard" href="${page.banner().actionHref()}">${page.banner().actionLabel()}</a>
                    @endif
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Michigan instructional time summary">
                <div class="${page.kpiDaysTileClass()}">
                    <dt>Scheduled instructional days</dt>
                    <dd class="b3c-num">${page.kpiProjectedDays()} / ${page.kpiRequiredDays()}</dd>
                </div>
                <div class="${page.kpiHoursTileClass()}">
                    <dt>Scheduled hours</dt>
                    <dd class="b3c-num">${page.kpiProjectedHoursLabel()} / ${page.kpiRequiredHoursLabel()}</dd>
                </div>
                <div class="${page.kpiWeatherTileClass()}">
                    <dt>Forgiven weather days</dt>
                    <dd class="b3c-num">${page.kpiForgivenWeatherUsed()} / ${page.kpiForgivenWeatherCap()}</dd>
                </div>
                <div class="${page.kpiWaiverTileClass()}">
                    <dt>MDE waiver days</dt>
                    <dd class="b3c-num">${page.kpiForgivenWaiverUsed()} / ${page.kpiForgivenWaiverCap()}</dd>
                </div>
            </dl>

            <form method="get" action="/district/calendar" class="b3c-filter" aria-label="Select school and month">
                <div class="app-field">
                    <label class="app-field__label" for="cal-filter-year">School year</label>
                    <select class="app-field__select" id="cal-filter-year" name="schoolYearId">
                        @for (var opt : page.schoolYearOptions())
                            <option value="${opt.value()}" selected="${opt.selected()}">${opt.label()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="cal-filter-school">Building</label>
                    <select class="app-field__select" id="cal-filter-school" name="schoolId">
                        @for (var opt : page.schoolOptions())
                            <option value="${opt.value()}" selected="${opt.selected()}">${opt.label()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="cal-filter-month">Month</label>
                    <select class="app-field__select" id="cal-filter-month" name="month">
                        @for (var opt : page.monthOptions())
                            <option value="${opt.value()}" selected="${opt.selected()}">${opt.label()}</option>
                        @endfor
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <div class="cal-filter-pager">
                    <a class="app-button app-button--standard" href="${page.prevMonthHref()}">@template.layout.icon(name = "arrow_back")Previous</a>
                    <a class="app-button app-button--standard" href="${page.nextMonthHref()}">Next@template.layout.icon(name = "arrow_forward")</a>
                </div>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="cal-month-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cal-month-title">@template.layout.icon(name = "calendar_month")${page.monthHeading()} · ${page.selectedScopeLabel()}</h2>
                    <span class="b3c-box__meta b3c-num">${page.monthInstructionalCount()} instructional · ${page.monthSnowCount()} snow days · ${page.monthHoursLabel()} hrs</span>
                </div>
                <div class="cal-legend" aria-label="Calendar day type legend">
                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "event_available")Instructional</span>
                    <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "cloud")Snow day</span>
                    <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "verified")MDE waiver</span>
                    <span class="b3c-chip">@template.layout.icon(name = "event_busy")Holiday</span>
                    <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "schedule")Half day</span>
                    <span class="b3c-chip">@template.layout.icon(name = "school")PD day</span>
                    <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "timer")Delayed start</span>
                    <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")Early release</span>
                    @if (page.canManageSelectedScope())
                        <span class="cal-legend__hint">Check any day(s) to edit or add holidays from the bottom bar</span>
                    @endif
                </div>
                <div class="cal-weekdays" aria-hidden="true">
                    <div>Mon</div>
                    <div>Tue</div>
                    <div>Wed</div>
                    <div>Thu</div>
                    <div>Fri</div>
                    <div>Sat</div>
                    <div>Sun</div>
                </div>
                <div class="cal-grid" data-cal-grid data-cal-manageable="${page.canManageSelectedScope()}">
                    @for (var cell : page.cells())
                        <div class="cal-cell ${cell.cellModifierClass()}${cell.canToggleSnow() ? " cal-cell--selectable" : ""}"
                             aria-current="${cell.today() ? "date" : null}"
                             data-cal-cell
                             data-cal-date="${cell.isoDate()}"
                             data-cal-day-type="${cell.dayType() != null ? cell.dayType() : "instructional"}"
                             data-cal-mins="${cell.minutesLabel() != null ? cell.minutesLabel().replace(" min", "") : ""}"
                             data-cal-note="${cell.note() != null ? cell.note() : ""}"
                             data-cal-selectable="${cell.canToggleSnow()}">
                            <div class="cal-cell__head">
                                <span class="cal-cell__day-wrap">
                                    @if (cell.canToggleSnow())
                                        <input type="checkbox"
                                               class="orbit-tick__input cal-cell__tick"
                                               value="${cell.isoDate()}"
                                               aria-label="Select ${cell.isoDate()}"
                                               data-cal-day-tick>
                                    @endif
                                    <span class="cal-cell__day b3c-num"><span class="cal-cell__dow">${cell.shortDowLabel()}</span>${cell.dayNumber()}</span>
                                </span>
                                @if (cell.minutesLabel() != null)
                                    <span class="cal-cell__mins b3c-num">${cell.minutesLabel()}</span>
                                @endif
                            </div>
                            <div class="cal-cell__chips">
                                @if (cell.today())
                                    <span class="b3c-chip b3c-chip--info">Today</span>
                                @endif
                                @if (cell.chipLabel() != null)
                                    <span class="b3c-chip ${cell.chipClass()}">@template.layout.icon(name = cell.chipIcon())${cell.chipLabel()}</span>
                                @endif
                                @if (cell.attendanceAlertLabel() != null)
                                    <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "warning")${cell.attendanceAlertLabel()}</span>
                                @endif
                            </div>
                            @if (cell.note() != null)
                                <p class="cal-cell__note">${cell.note()}</p>
                            @endif
                        </div>
                    @endfor
                </div>
                @if (page.canManageSelectedScope())
                    <form method="post" action="/district/calendar/days/bulk" id="cal-bulk-form" hidden>
                        @template.layout.csrf()
                        <input type="hidden" name="schoolYearId" value="${page.selectedSchoolYearId()}">
                        <input type="hidden" name="schoolId" value="${page.selectedSchoolIdText()}">
                        <input type="hidden" name="month" value="${page.selectedMonthIso()}">
                        <input type="hidden" name="dates" value="" data-cal-bulk-dates>
                        <input type="hidden" name="dayType" value="" data-cal-bulk-type>
                        <input type="hidden" name="forgivenReason" value="" data-cal-bulk-reason>
                    </form>
                @endif
            </section>

            @if (page.canManageSelectedScope())
                <section class="b3c-box" id="cal-snow-day" aria-labelledby="cal-snow-day-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cal-snow-day-title">Edit day, add holiday, or mark closure</h2>
                        <span class="b3c-box__meta" data-cal-edit-summary>Updates attendance summary and 180-day tracker immediately</span>
                    </div>
                    <form method="post" action="/district/calendar/days/snow-day" class="cal-form-grid" id="cal-edit-form">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolYearId" value="${page.selectedSchoolYearId()}">
                        <input type="hidden" name="month" value="${page.selectedMonthIso()}">
                        <input type="hidden" name="selectedDates" value="" id="cal-sd-selected-dates">

                        <div class="app-field">
                            <label class="app-field__label" for="cal-sd-scope">Scope</label>
                            <select class="app-field__select" id="cal-sd-scope" name="schoolId">
                                @if (page.canManageDistrictPolicy())
                                    <option value="" selected="${page.selectedSchoolId() == null}">All district buildings</option>
                                @endif
                                @for (var s : page.manageableSchools())
                                    <option value="${s.id()}" selected="${page.selectedSchoolId() != null && page.selectedSchoolId().longValue() == s.id()}">${s.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-sd-type">Day type</label>
                            <select class="app-field__select" id="cal-sd-type" name="dayType">
                                <option value="forgiven_weather" selected="${"forgiven_weather".equals(page.editDayType())}">Forgiven weather day</option>
                                <option value="forgiven_waiver" selected="${"forgiven_waiver".equals(page.editDayType())}">MDE superintendent waiver day</option>
                                <option value="delayed_start" selected="${"delayed_start".equals(page.editDayType())}">Delayed start (weather)</option>
                                <option value="early_release_weather" selected="${"early_release_weather".equals(page.editDayType())}">Early release (weather)</option>
                                <option value="instructional" selected="${"instructional".equals(page.editDayType())}">Instructional day</option>
                                <option value="half_day" selected="${"half_day".equals(page.editDayType())}">Half day</option>
                                <option value="count_day" selected="${"count_day".equals(page.editDayType())}">Michigan Count Day</option>
                                <option value="no_school" selected="${"no_school".equals(page.editDayType())}">Holiday or no school</option>
                                <option value="staff_only" selected="${"staff_only".equals(page.editDayType())}">Staff only (non-instructional)</option>
                                <option value="pd_counted" selected="${"pd_counted".equals(page.editDayType())}">PD day (counted toward hours)</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-sd-start">Start date</label>
                            <input class="app-field__input" id="cal-sd-start" name="startDate" type="date" value="${page.editDateIso()}" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-sd-end">End date (optional for multi-day closure)</label>
                            <input class="app-field__input" id="cal-sd-end" name="endDate" type="date" value="">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-sd-mins">Instructional minutes</label>
                            <input class="app-field__input b3c-num" id="cal-sd-mins" name="instructionalMinutes" type="number" min="0" max="1440" value="${page.editMinutesText()}">
                            <p class="cal-field-hint">Leave default (${page.policyDefaultFullMinutes()} min) for forgiven closures so scheduled hours count toward 1,098.0 hours.</p>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-sd-waiver">MDE waiver approval date</label>
                            <input class="app-field__input" id="cal-sd-waiver" name="waiverApprovedOn" type="date" value="${page.editWaiverDateIso()}">
                            <p class="cal-field-hint">Required only when day type is MDE superintendent waiver day.</p>
                        </div>
                        <div class="app-field cal-form-grid__full">
                            <label class="app-field__label" for="cal-sd-reason">Reason or board/MDE note</label>
                            <input class="app-field__input" id="cal-sd-reason" name="forgivenReason" type="text" maxlength="200" value="${page.editReason()}" placeholder="Lake-effect snowstorm closure">
                        </div>
                        <div class="cal-form-actions">
                            <button type="submit" class="app-button app-button--main">Apply day change</button>
                        </div>
                    </form>
                </section>

                <section class="b3c-box" id="cal-generate" aria-labelledby="cal-generate-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cal-generate-title">Generate school year calendar</h2>
                        <span class="b3c-box__meta">Creates weekday instructional days and skips weekends</span>
                    </div>
                    <form method="post" action="/district/calendar/days/generate" class="cal-form-grid">
                        @template.layout.csrf()
                        <input type="hidden" name="month" value="${page.selectedMonthIso()}">
                        <div class="app-field">
                            <label class="app-field__label" for="cal-gen-year">School year</label>
                            <select class="app-field__select" id="cal-gen-year" name="schoolYearId">
                                @for (var opt : page.schoolYearOptions())
                                    <option value="${opt.value()}" selected="${opt.selected()}">${opt.label()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-gen-scope">Building scope</label>
                            <select class="app-field__select" id="cal-gen-scope" name="schoolId">
                                @if (page.canManageDistrictPolicy())
                                    <option value="" selected="${page.selectedSchoolId() == null}">All buildings (district-wide)</option>
                                @endif
                                @for (var s : page.manageableSchools())
                                    <option value="${s.id()}" selected="${page.selectedSchoolId() != null && page.selectedSchoolId().longValue() == s.id()}">${s.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-gen-start">First instructional day</label>
                            <input class="app-field__input" id="cal-gen-start" name="startsOn" type="date" value="${page.selectedSchoolYearStartIso()}" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-gen-end">Last instructional day</label>
                            <input class="app-field__input" id="cal-gen-end" name="endsOn" type="date" value="${page.selectedSchoolYearEndIso()}" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-gen-mins">Default daily minutes</label>
                            <input class="app-field__input b3c-num" id="cal-gen-mins" name="defaultFullDayMinutes" type="number" min="60" max="1440" value="${page.policyDefaultFullMinutes()}" required>
                        </div>
                        <div class="app-field">
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="overwriteExisting" value="true">
                                Overwrite existing non-forgiven days
                            </label>
                        </div>
                        <div class="cal-form-actions">
                            <button type="submit" class="app-button app-button--main">Generate calendar days</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" id="cal-policy" aria-labelledby="cal-policy-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cal-policy-title">Michigan instructional time policy</h2>
                    <span class="b3c-box__meta">MCL 380.1284 &amp; MCL 388.1701 · ${page.policyRequiredDays()} days · ${page.policyRequiredHoursText()} hours · ${page.policyMaxForgivenDays()} + ${page.policyMaxWaiverDays()} forgiven · ${page.policyMinAttendancePctText()}% attendance rule</span>
                </div>
                @if (page.buildingRows().isEmpty())
                    <p class="b3c-box__empty">No active buildings found for this district.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Per-building instructional time compliance">
                        <table class="b3c-table-wide cal-stack">
                            <caption class="b3c-sr-only">Per-building instructional time compliance</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Building</th>
                                    <th scope="col">Days (target ${page.policyRequiredDays()})</th>
                                    <th scope="col">Hours (target ${page.policyRequiredHoursText()})</th>
                                    <th scope="col">Forgiven (${page.policyMaxForgivenDays()} + ${page.policyMaxWaiverDays()})</th>
                                    <th scope="col">Days &lt; ${page.policyMinAttendancePctText()}% att.</th>
                                    <th scope="col">Compliance</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : page.buildingRows())
                                    <tr>
                                        <th scope="row" data-label="Building" class="admin-list__name">${row.schoolName()}</th>
                                        <td data-label="Days (target ${page.policyRequiredDays()})">
                                            <div class="cal-gauge">
                                                <span class="b3c-num">${row.projectedDays()} / ${row.requiredDays()}</span>
                                                <progress class="cal-progress ${row.daysProgressClass()}" value="${row.projectedDays()}" max="${row.requiredDays()}" aria-label="${row.daysAriaLabel()}"></progress>
                                            </div>
                                        </td>
                                        <td data-label="Hours (target ${page.policyRequiredHoursText()})">
                                            <div class="cal-gauge">
                                                <span class="b3c-num">${row.projectedHoursLabel()} / ${row.requiredHoursLabel()}</span>
                                                <progress class="cal-progress ${row.hoursProgressClass()}" value="${row.projectedHoursValue()}" max="${row.requiredHoursValue()}" aria-label="${row.hoursAriaLabel()}"></progress>
                                            </div>
                                        </td>
                                        <td data-label="Forgiven (${page.policyMaxForgivenDays()} + ${page.policyMaxWaiverDays()})" class="b3c-num">${row.forgivenSummaryLabel()}</td>
                                        <td data-label="Days below attendance threshold">
                                            @if (row.daysBelowAttendanceThreshold() > 0)
                                                <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "warning")${row.daysBelowAttendanceThreshold()}</span>
                                            @else
                                                <span class="b3c-num">0</span>
                                            @endif
                                        </td>
                                        <td data-label="Compliance">
                                            <span class="b3c-chip ${row.statusChipClass()}">@template.layout.icon(name = row.statusIcon())${row.statusLabel()}</span>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif

                @if (page.canManageDistrictPolicy())
                    <div class="cal-policy-form-wrap">
                        <h3 class="cal-section-subhead">District statutory thresholds</h3>
                        <form method="post" action="/district/calendar/policy" class="cal-form-grid">
                            @template.layout.csrf()
                            <input type="hidden" name="schoolYearId" value="${page.selectedSchoolYearId()}">
                            <input type="hidden" name="schoolId" value="${page.selectedSchoolIdText()}">
                            <input type="hidden" name="month" value="${page.selectedMonthIso()}">
                            <input type="hidden" name="rowVersion" value="${page.policyRowVersionHex()}">

                            <div class="app-field">
                                <label class="app-field__label" for="cal-pol-days">Required instructional days</label>
                                <input class="app-field__input b3c-num" id="cal-pol-days" name="requiredInstructionalDays" type="number" min="1" max="365" value="${page.policyRequiredDays()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="cal-pol-hours">Required instructional hours</label>
                                <input class="app-field__input b3c-num" id="cal-pol-hours" name="requiredInstructionalHours" type="text" inputmode="decimal" value="${page.policyRequiredHoursText()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="cal-pol-forgiven">Max forgiven weather days</label>
                                <input class="app-field__input b3c-num" id="cal-pol-forgiven" name="maxForgivenDays" type="number" min="0" max="30" value="${page.policyMaxForgivenDays()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="cal-pol-waiver">Max MDE waiver days</label>
                                <input class="app-field__input b3c-num" id="cal-pol-waiver" name="maxWaiverDays" type="number" min="0" max="30" value="${page.policyMaxWaiverDays()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="cal-pol-att">Minimum daily attendance (%)</label>
                                <input class="app-field__input b3c-num" id="cal-pol-att" name="minDailyAttendancePct" type="text" inputmode="decimal" value="${page.policyMinAttendancePctText()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="cal-pol-full">Default full-day minutes</label>
                                <input class="app-field__input b3c-num" id="cal-pol-full" name="defaultFullDayMinutes" type="number" min="60" max="1440" value="${page.policyDefaultFullMinutes()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="cal-pol-half">Default half-day minutes</label>
                                <input class="app-field__input b3c-num" id="cal-pol-half" name="defaultHalfDayMinutes" type="number" min="30" max="720" value="${page.policyDefaultHalfMinutes()}" required>
                            </div>
                            <div class="cal-form-actions">
                                <button type="submit" class="app-button app-button--main">Save policy thresholds</button>
                            </div>
                        </form>
                    </div>
                @endif
            </section>
            @if (page.canManageSelectedScope())
                <script src="/js/calendar_appbar.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
            @endif
        </div>
    `
)
