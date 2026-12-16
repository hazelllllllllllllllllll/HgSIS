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
                        <table class="b3c-table-wide cal-stack b3c-table--paired">
                            <caption class="b3c-sr-only">Attendance codes</caption>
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
                                    !{boolean isEditing = page.editing() && String.valueOf(c.id()).equals(page.formIdText());
                                      String rowKey = "ac-" + c.id();
                                      String formId = "ac-edit-form-" + c.id();}
                                    <tr id="ac-row-${c.id()}" class="b3c-inline-row${isEditing ? " is-inline-editing" : ""}" data-inline-row="${rowKey}">
                                        <th scope="row" data-label="Code">
                                            <code class="app-code" data-inline-view>${c.code()}</code>
                                            <label class="b3c-sr-only" for="ac-code-${c.id()}">Code</label>
                                            <input id="ac-code-${c.id()}" class="b3c-inline-input b3c-inline-input--narrow app-code" type="text" name="code" maxlength="16" value="${c.code()}" form="${formId}" data-inline-field required>
                                        </th>
                                        <td data-label="Label" class="admin-list__name">
                                            <span data-inline-view>${c.label()}</span>
                                            <label class="b3c-sr-only" for="ac-label-${c.id()}">Label</label>
                                            <input id="ac-label-${c.id()}" class="b3c-inline-input b3c-inline-input--wide" type="text" name="label" maxlength="64" value="${c.label()}" form="${formId}" data-inline-field required>
                                        </td>
                                        <td data-label="Category">
                                            <span data-inline-view>${c.categoryLabel()}</span>
                                            <label class="b3c-sr-only" for="ac-cat-${c.id()}">Category</label>
                                            <select id="ac-cat-${c.id()}" class="b3c-inline-select" name="category" form="${formId}" data-inline-field>
                                                <option value="present" selected="${"present".equals(c.category())}">Present</option>
                                                <option value="absent_unexcused" selected="${"absent_unexcused".equals(c.category())}">Absent (unexcused)</option>
                                                <option value="absent_excused" selected="${"absent_excused".equals(c.category())}">Absent (excused)</option>
                                                <option value="tardy" selected="${"tardy".equals(c.category())}">Tardy</option>
                                                <option value="tardy_excused" selected="${"tardy_excused".equals(c.category())}">Tardy (excused)</option>
                                                <option value="school_related" selected="${"school_related".equals(c.category())}">School related / exempt</option>
                                                <option value="suspended" selected="${"suspended".equals(c.category())}">Suspended</option>
                                            </select>
                                        </td>
                                        <td data-label="Count Day">
                                            <span data-inline-view>
                                                @if (c.countsForCountDay())
                                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "fact_check")Counts</span>
                                                @else
                                                    <span class="b3c-quiet">No</span>
                                                @endif
                                            </span>
                                            <label class="b3c-inline-check" data-inline-field>
                                                <input type="checkbox" name="countsForCountDay" value="true" checked="${c.countsForCountDay()}" form="${formId}">
                                                Counts
                                            </label>
                                        </td>
                                        <td data-label="Excused">
                                            <span data-inline-view>
                                                @if (c.excused())
                                                    <span class="b3c-chip b3c-chip--info">Excused</span>
                                                @else
                                                    <span class="b3c-quiet">Unexcused</span>
                                                @endif
                                            </span>
                                            <span class="b3c-quiet" data-inline-field>From category</span>
                                        </td>
                                        <td data-label="Truancy">
                                            <span data-inline-view>
                                                @if (c.countsTowardTruancy())
                                                    <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "rule")Counts</span>
                                                @else
                                                    <span class="b3c-quiet">Excluded</span>
                                                @endif
                                            </span>
                                            <label class="b3c-inline-check" data-inline-field>
                                                <input type="checkbox" name="countsTowardTruancy" value="true" checked="${c.countsTowardTruancy()}" form="${formId}">
                                                Counts
                                            </label>
                                        </td>
                                        <td data-label="Teacher visible">
                                            <span data-inline-view>
                                                @if (c.teacherSelectable())
                                                    <span class="b3c-chip b3c-chip--ok">Teachers</span>
                                                @else
                                                    <span class="b3c-chip">Desk only</span>
                                                @endif
                                            </span>
                                            <label class="b3c-inline-check" data-inline-field>
                                                <input type="checkbox" name="teacherSelectable" value="true" checked="${c.teacherSelectable()}" form="${formId}">
                                                Teachers
                                            </label>
                                        </td>
                                        <td data-label="Status">
                                            <span data-inline-view>
                                                @if (c.active())
                                                    <span class="b3c-chip b3c-chip--ok">Active</span>
                                                @else
                                                    <span class="b3c-chip">Inactive</span>
                                                @endif
                                            </span>
                                            <label class="b3c-inline-check" data-inline-field>
                                                <input type="checkbox" name="active" value="true" checked="${c.active()}" form="${formId}">
                                                Active
                                            </label>
                                        </td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            <form id="${formId}" method="post" action="/district/attendance-codes" class="b3c-inline-form-anchor" data-inline-form="${rowKey}">
                                                @template.layout.csrf()
                                                <input type="hidden" name="id" value="${c.id()}">
                                            </form>
                                            <span class="b3c-inline-actions" data-inline-view>
                                                <a class="app-button app-button--text" href="/district/attendance-codes?editId=${c.id()}#ac-row-${c.id()}" data-inline-edit-toggle="${rowKey}" aria-expanded="${isEditing ? "true" : "false"}" aria-controls="ac-sub-${c.id()}">@template.layout.icon(name = "edit")Edit</a>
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
                                            </span>
                                            <span class="b3c-inline-actions" data-inline-field>
                                                <button type="submit" form="${formId}" class="app-button app-button--main b3c-inline-btn">@template.layout.icon(name = "save")Save</button>
                                                <a class="app-button app-button--standard b3c-inline-btn" href="/district/attendance-codes" data-inline-edit-cancel="${rowKey}">Cancel</a>
                                            </span>
                                        </td>
                                    </tr>
                                    <tr id="ac-sub-${c.id()}" class="b3c-inline-subrow" data-inline-subrow="${rowKey}" hidden="${!isEditing}">
                                        <td colspan="9">
                                            <div class="b3c-inline-subbar">
                                                <div class="app-field b3c-inline-subbar__narrow">
                                                    <label class="app-field__label" for="ac-sort-${c.id()}">Sort order</label>
                                                    <input id="ac-sort-${c.id()}" class="app-field__input b3c-num" name="sortOrder" type="number" min="0" max="9999" value="${c.sortOrder()}" form="${formId}" required>
                                                </div>
                                                <div class="b3c-inline-subbar__checks">
                                                    <label class="b3c-inline-check">
                                                        <input type="checkbox" name="countsAsPresent" value="true" checked="${c.countsAsPresent()}" form="${formId}">
                                                        Counts as present
                                                    </label>
                                                    <label class="b3c-inline-check">
                                                        <input type="checkbox" name="requiresNote" value="true" checked="${c.requiresNote()}" form="${formId}">
                                                        Requires note
                                                    </label>
                                                    <label class="b3c-inline-check">
                                                        <input type="checkbox" name="defaultPresent" value="true" checked="${c.defaultPresent()}" form="${formId}">
                                                        Default present mark
                                                    </label>
                                                </div>
                                                <span class="b3c-inline-hint">Enter to save · Esc to cancel</span>
                                            </div>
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
                    <h2 class="b3c-box__title" id="cal-code-form-title">Add attendance code</h2>
                    <span class="b3c-box__meta">Codes referenced by attendance history must be deactivated rather than deleted</span>
                </div>
                <form method="post" action="/district/attendance-codes" class="cal-form-grid">
                    @template.layout.csrf()
                    <input type="hidden" name="id" value="">

                    <div class="app-field">
                        <label class="app-field__label" for="cal-ac-code">Code</label>
                        <input class="app-field__input app-code" id="cal-ac-code" name="code" type="text" maxlength="16" value="" placeholder="FT" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cal-ac-label">Label</label>
                        <input class="app-field__input" id="cal-ac-label" name="label" type="text" maxlength="64" value="" placeholder="School business / field trip" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cal-ac-cat">Category</label>
                        <select class="app-field__select" id="cal-ac-cat" name="category">
                            <option value="present">Present</option>
                            <option value="absent_unexcused" selected>Absent (unexcused)</option>
                            <option value="absent_excused">Absent (excused)</option>
                            <option value="tardy">Tardy</option>
                            <option value="tardy_excused">Tardy (excused)</option>
                            <option value="school_related">School related / exempt</option>
                            <option value="suspended">Suspended</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cal-ac-sort">Sort order</label>
                        <input class="app-field__input b3c-num" id="cal-ac-sort" name="sortOrder" type="number" min="0" max="9999" value="100" required>
                    </div>

                    <fieldset class="cal-form-grid__full cal-fieldset">
                        <legend>Policy flags</legend>
                        <div class="cal-check-group">
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="countsAsPresent" value="true">
                                Counts as present for instructional minutes
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="countsForCountDay" value="true">
                                Counts toward Michigan Count Day eligibility
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="countsTowardTruancy" value="true">
                                Counts toward compulsory attendance truancy thresholds
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="teacherSelectable" value="true" checked>
                                Visible to classroom teachers on roll-call sheets (uncheck for clerk desk only)
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="requiresNote" value="true">
                                Requires explanatory note when applied
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="defaultPresent" value="true">
                                Default present mark (present category only)
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="active" value="true" checked>
                                Active
                            </label>
                        </div>
                    </fieldset>

                    <div class="cal-form-actions">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add attendance code</button>
                    </div>
                </form>
            </section>
        </div>
    `
)
