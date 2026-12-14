@import org.hydrogen.web.calendar.CalendarPageModels.AttendanceCodesPageModel
@param AttendanceCodesPageModel page
@template.layout.b3c_shell(
    pageTitle = "Attendance Codes",
    districtName = page.districtName(),
    schoolName = "District administration",
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Calendar",
    heading = "Attendance codes",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.activeCount()}</b> active codes</span>`,
    headerActions = @`
        <a class="app-button app-button--main" href="#cal-code-form">@template.layout.icon(name = "add")New attendance code</a>
    `,
    pivots = @`
        @template.calendar.pivots(
            current = "attendance-codes",
            canViewCalendar = page.pivots().canViewCalendar(),
            canManageCalendar = page.pivots().canManageCalendar(),
            canManageGrading = page.pivots().canManageGrading(),
            canManageAttendanceCodes = page.pivots().canManageAttendanceCodes()
        )
    `,
    main = @`
        <link rel="stylesheet" href="/css/calendar_admin.css">
        <div class="cal-page">
            @if (page.banner() != null)
                <div class="cal-banner ${page.banner().modifier()}" role="${page.banner().role()}">
                    <div>
                        <p class="cal-banner__title">${page.banner().title()}</p>
                        @if (page.banner().detail() != null)
                            <p class="cal-banner__text">${page.banner().detail()}</p>
                        @endif
                    </div>
                </div>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="cal-codes-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cal-codes-title">Attendance codes matrix</h2>
                    <span class="b3c-box__meta b3c-num">${page.activeCount()} active · ${page.totalCount()} total</span>
                </div>
                @if (page.codes().isEmpty())
                    <p class="b3c-box__empty">No attendance codes configured.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Attendance codes matrix">
                        <table class="b3c-table-wide cal-stack">
                            <thead>
                                <tr>
                                    <th scope="col">Code</th>
                                    <th scope="col">Label</th>
                                    <th scope="col">Category</th>
                                    <th scope="col">Count Day</th>
                                    <th scope="col">Excused</th>
                                    <th scope="col">Truancy</th>
                                    <th scope="col">Teacher visible</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var c : page.codes())
                                    <tr>
                                        <th scope="row" data-label="Code"><code class="app-code">${c.code()}</code></th>
                                        <td data-label="Label" class="admin-list__name">${c.label()}</td>
                                        <td data-label="Category">${c.categoryLabel()}</td>
                                        <td data-label="Count Day">
                                            @if (c.countsForCountDay())
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "fact_check")Counts</span>
                                            @else
                                                <span class="b3c-quiet">No</span>
                                            @endif
                                        </td>
                                        <td data-label="Excused">
                                            @if (c.excused())
                                                <span class="b3c-chip b3c-chip--info">Excused</span>
                                            @else
                                                <span class="b3c-quiet">Unexcused</span>
                                            @endif
                                        </td>
                                        <td data-label="Truancy">
                                            @if (c.countsTowardTruancy())
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "rule")Counts</span>
                                            @else
                                                <span class="b3c-quiet">Excluded</span>
                                            @endif
                                        </td>
                                        <td data-label="Teacher visible">
                                            @if (c.teacherSelectable())
                                                <span class="b3c-chip b3c-chip--ok">Teachers</span>
                                            @else
                                                <span class="b3c-chip">Desk only</span>
                                            @endif
                                        </td>
                                        <td data-label="Status">
                                            @if (c.active())
                                                <span class="b3c-chip b3c-chip--ok">Active</span>
                                            @else
                                                <span class="b3c-chip">Inactive</span>
                                            @endif
                                        </td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            <a class="app-button app-button--text" href="/district/attendance-codes?editId=${c.id()}#cal-code-form">@template.layout.icon(name = "edit")Edit</a>
                                            <form method="post" action="/district/attendance-codes/${c.id()}/toggle" class="cal-inline-form">
                                                @template.layout.csrf()
                                                <input type="hidden" name="active" value="${c.active() ? "false" : "true"}">
                                                <button type="submit" class="app-button app-button--text">${c.active() ? "Deactivate" : "Activate"}</button>
                                            </form>
                                            @if (!c.defaultPresent())
                                                <form method="post" action="/district/attendance-codes/${c.id()}/delete" class="cal-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--danger">Delete</button>
                                                </form>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" id="cal-code-form" aria-labelledby="cal-code-form-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cal-code-form-title">${page.editing() ? "Edit attendance code · " + page.formCode() : "Add attendance code"}</h2>
                    <span class="b3c-box__meta">Codes referenced by attendance history must be deactivated rather than deleted</span>
                </div>
                <form method="post" action="/district/attendance-codes" class="cal-form-grid">
                    @template.layout.csrf()
                    <input type="hidden" name="id" value="${page.formIdText()}">

                    <div class="app-field">
                        <label class="app-field__label" for="cal-ac-code">Code</label>
                        <input class="app-field__input app-code" id="cal-ac-code" name="code" type="text" maxlength="16" value="${page.formCode()}" placeholder="FT" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cal-ac-label">Label</label>
                        <input class="app-field__input" id="cal-ac-label" name="label" type="text" maxlength="64" value="${page.formLabel()}" placeholder="School business / field trip" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cal-ac-cat">Category</label>
                        <select class="app-field__select" id="cal-ac-cat" name="category">
                            <option value="present" selected="${"present".equals(page.formCategory())}">Present</option>
                            <option value="absent_unexcused" selected="${"absent_unexcused".equals(page.formCategory())}">Absent (unexcused)</option>
                            <option value="absent_excused" selected="${"absent_excused".equals(page.formCategory())}">Absent (excused)</option>
                            <option value="tardy" selected="${"tardy".equals(page.formCategory())}">Tardy</option>
                            <option value="tardy_excused" selected="${"tardy_excused".equals(page.formCategory())}">Tardy (excused)</option>
                            <option value="school_related" selected="${"school_related".equals(page.formCategory())}">School related / exempt</option>
                            <option value="suspended" selected="${"suspended".equals(page.formCategory())}">Suspended</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cal-ac-sort">Sort order</label>
                        <input class="app-field__input b3c-num" id="cal-ac-sort" name="sortOrder" type="number" min="0" max="9999" value="${page.formSortOrder()}" required>
                    </div>

                    <fieldset class="cal-form-grid__full cal-fieldset">
                        <legend>Policy flags</legend>
                        <div class="cal-check-group">
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="countsAsPresent" value="true" checked="${page.formCountsAsPresent()}">
                                Counts as present for instructional minutes
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="countsForCountDay" value="true" checked="${page.formCountsForCountDay()}">
                                Counts toward Michigan Count Day eligibility
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="countsTowardTruancy" value="true" checked="${page.formCountsTowardTruancy()}">
                                Counts toward compulsory attendance truancy thresholds
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="teacherSelectable" value="true" checked="${page.formTeacherSelectable()}">
                                Visible to classroom teachers on roll-call sheets (uncheck for clerk desk only)
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="requiresNote" value="true" checked="${page.formRequiresNote()}">
                                Requires explanatory note when applied
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="defaultPresent" value="true" checked="${page.formDefaultPresent()}">
                                Default present mark (present category only)
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="active" value="true" checked="${page.formActive()}">
                                Active
                            </label>
                        </div>
                    </fieldset>

                    <div class="cal-form-actions">
                        @if (page.editing())
                            <a class="app-button app-button--standard" href="/district/attendance-codes">Cancel edit</a>
                        @endif
                        <button type="submit" class="app-button app-button--main">Save attendance code</button>
                    </div>
                </form>
            </section>
        </div>
    `
)
