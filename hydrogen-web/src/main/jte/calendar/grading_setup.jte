@import org.hydrogen.web.calendar.CalendarPageModels.GradingSetupPageModel
@param GradingSetupPageModel page
@template.layout.b3c_shell(
    pageTitle = "Grading Periods & Scales",
    districtName = page.districtName(),
    schoolName = "District administration",
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Calendar",
    heading = "Grading periods and scales",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.periods().size()}</b> periods · <b class="b3c-num">${page.scales().size()}</b> scales</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="#cal-band-editor">@template.layout.icon(name = "grading")New grading scale</a>
        <a class="app-button app-button--main" href="#cal-new-period">@template.layout.icon(name = "add")Add grading period</a>
    `,
    pivots = @`
        @template.calendar.pivots(
            current = "grading",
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

            <form method="get" action="/district/grading-setup" class="b3c-filter" aria-label="Filter grading periods by school year">
                <div class="app-field">
                    <label class="app-field__label" for="cal-gs-year">School year</label>
                    <select class="app-field__select" id="cal-gs-year" name="schoolYearId">
                        @for (var opt : page.schoolYearOptions())
                            <option value="${opt.value()}" selected="${opt.selected()}">${opt.label()}</option>
                        @endfor
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="cal-periods-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cal-periods-title">Grading periods</h2>
                    <span class="b3c-box__meta b3c-num">${page.periods().size()} periods</span>
                </div>
                @if (page.periods().isEmpty())
                    <p class="b3c-box__empty">No grading periods configured for this school year.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Grading periods list">
                        <table class="b3c-table-wide cal-stack b3c-table--paired">
                            <caption class="b3c-sr-only">Grading periods</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Grading period</th>
                                    <th scope="col">Term</th>
                                    <th scope="col">Opens</th>
                                    <th scope="col">Closes</th>
                                    <th scope="col">Grades due</th>
                                    <th scope="col">State</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var p : page.periods())
                                    !{boolean canReopen = p.canManage() && !"open".equals(p.status());
                                      boolean isUnlocking = page.unlockingPeriod() != null && page.unlockingPeriod().id() == p.id();
                                      String rowKey = "gp-unlock-" + p.id();}
                                    <tr id="gp-row-${p.id()}" class="b3c-inline-row${isUnlocking ? " is-inline-editing" : ""}" data-inline-row="${rowKey}">
                                        <th scope="row" data-label="Grading period" class="admin-list__name">${p.name()} <code class="app-code">${p.code()}</code></th>
                                        <td data-label="Term">${p.termOrDash()} · ${p.scopeLabel()}</td>
                                        <td data-label="Opens" class="b3c-num">${p.startsOnIso()}</td>
                                        <td data-label="Closes" class="b3c-num">${p.endsOnIso()}</td>
                                        <td data-label="Grades due" class="b3c-num">${p.gradesDueIso()}</td>
                                        <td data-label="State">
                                            @if ("locked".equals(p.status()))
                                                <span class="b3c-chip ${p.statusChipClass()}">@template.layout.icon(name = "lock")${p.statusLabel()}</span>
                                            @else
                                                <span class="b3c-chip ${p.statusChipClass()}">${p.statusLabel()}</span>
                                            @endif
                                        </td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            @if (p.canManage())
                                                <span class="b3c-inline-actions">
                                                    @if ("open".equals(p.status()))
                                                        <form method="post" action="/district/grading-setup/periods/${p.id()}/status" class="cal-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="action" value="post">
                                                            <input type="hidden" name="schoolYearId" value="${page.selectedSchoolYearId()}">
                                                            <button type="submit" class="app-button app-button--text">Post</button>
                                                        </form>
                                                        <form method="post" action="/district/grading-setup/periods/${p.id()}/status" class="cal-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="action" value="lock">
                                                            <input type="hidden" name="schoolYearId" value="${page.selectedSchoolYearId()}">
                                                            <button type="submit" class="app-button app-button--danger">Lock</button>
                                                        </form>
                                                    @elseif ("posted".equals(p.status()))
                                                        <form method="post" action="/district/grading-setup/periods/${p.id()}/status" class="cal-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="action" value="lock">
                                                            <input type="hidden" name="schoolYearId" value="${page.selectedSchoolYearId()}">
                                                            <button type="submit" class="app-button app-button--danger">Lock</button>
                                                        </form>
                                                        <a class="app-button app-button--text" href="/district/grading-setup?schoolYearId=${page.selectedSchoolYearId()}&amp;unlockPeriodId=${p.id()}#gp-row-${p.id()}" data-inline-edit-toggle="${rowKey}" aria-expanded="${isUnlocking ? "true" : "false"}" aria-controls="gp-unlock-panel-${p.id()}">@template.layout.icon(name = "restore")Reopen</a>
                                                    @else
                                                        <a class="app-button app-button--text" href="/district/grading-setup?schoolYearId=${page.selectedSchoolYearId()}&amp;unlockPeriodId=${p.id()}#gp-row-${p.id()}" data-inline-edit-toggle="${rowKey}" aria-expanded="${isUnlocking ? "true" : "false"}" aria-controls="gp-unlock-panel-${p.id()}">@template.layout.icon(name = "restore")Reopen</a>
                                                    @endif
                                                </span>
                                            @else
                                                <span class="b3c-quiet">View only</span>
                                            @endif
                                        </td>
                                    </tr>
                                    <tr id="gp-unlock-panel-${p.id()}" class="b3c-inline-panel" data-inline-panel="${rowKey}" data-inline-owner="${rowKey}" hidden="${!isUnlocking}">
                                        <td colspan="7">
                                            @if (canReopen)
                                                <div class="b3c-inline-panel__wrap">
                                                    <div class="b3c-inline-panel__head">
                                                        <span class="b3c-inline-panel__title">Reopen grading period · ${p.name()}</span>
                                                        <span class="b3c-inline-panel__meta">Recorded in audit history with actor and timestamp</span>
                                                    </div>
                                                    <form method="post" action="/district/grading-setup/periods/${p.id()}/status" data-inline-form="${rowKey}">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="action" value="unlock">
                                                        <input type="hidden" name="schoolYearId" value="${page.selectedSchoolYearId()}">
                                                        <div class="b3c-inline-subbar">
                                                            <div class="app-field b3c-inline-subbar__grow">
                                                                <label class="app-field__label" for="cal-unlock-reason-${p.id()}">Unlock reason</label>
                                                                <input class="app-field__input" id="cal-unlock-reason-${p.id()}" name="unlockReason" type="text" maxlength="500" placeholder="Principal-approved grade correction" required>
                                                            </div>
                                                            <div class="b3c-inline-actions">
                                                                <button type="submit" class="app-button app-button--main b3c-inline-btn">@template.layout.icon(name = "restore")Reopen</button>
                                                                <a class="app-button app-button--standard b3c-inline-btn" href="/district/grading-setup?schoolYearId=${page.selectedSchoolYearId()}" data-inline-edit-cancel="${rowKey}">Cancel</a>
                                                            </div>
                                                        </div>
                                                    </form>
                                                </div>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" id="cal-new-period" aria-labelledby="cal-new-period-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cal-new-period-title">Add grading period</h2>
                    <span class="b3c-box__meta">Opens in open state for teacher grade entry</span>
                </div>
                <form method="post" action="/district/grading-setup/periods" class="cal-form-grid">
                    @template.layout.csrf()
                    <input type="hidden" name="schoolYearId" value="${page.selectedSchoolYearId()}">
                    <div class="app-field">
                        <label class="app-field__label" for="cal-gp-scope">Building scope</label>
                        <select class="app-field__select" id="cal-gp-scope" name="schoolId">
                            @if (page.canManageDistrict())
                                <option value="">District-wide</option>
                            @endif
                            @for (var s : page.manageableSchools())
                                <option value="${s.id()}">${s.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cal-gp-term">Term</label>
                        <select class="app-field__select" id="cal-gp-term" name="termId">
                            <option value="">No specific term</option>
                            @for (var opt : page.termOptions())
                                <option value="${opt.value()}">${opt.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cal-gp-name">Period name</label>
                        <input class="app-field__input" id="cal-gp-name" name="name" type="text" maxlength="100" placeholder="Marking Period 1" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cal-gp-code">Short code</label>
                        <input class="app-field__input app-code" id="cal-gp-code" name="code" type="text" maxlength="20" placeholder="MP1" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cal-gp-start">Open date</label>
                        <input class="app-field__input" id="cal-gp-start" name="startsOn" type="date" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cal-gp-end">Close date</label>
                        <input class="app-field__input" id="cal-gp-end" name="endsOn" type="date" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cal-gp-due">Grades due date</label>
                        <input class="app-field__input" id="cal-gp-due" name="gradesDueDate" type="date">
                    </div>
                    <div class="cal-form-actions">
                        <button type="submit" class="app-button app-button--main">Add grading period</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="cal-scales-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cal-scales-title">Grading scales</h2>
                    <span class="b3c-box__meta b3c-num">${page.scales().size()} configured</span>
                </div>
                @if (page.scales().isEmpty())
                    <p class="b3c-box__empty">No custom grading scales saved yet. Districts fall back to the Michigan 12-band A-E scale until a default is created.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Grading scales directory">
                        <table class="b3c-table-wide cal-stack">
                            <caption class="b3c-sr-only">Grading scales</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Scale name</th>
                                    <th scope="col">Scope</th>
                                    <th scope="col">Scale type</th>
                                    <th scope="col" class="b3c-table-wide__num">Bands</th>
                                    <th scope="col">Default</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var s : page.scales())
                                    <tr>
                                        <th scope="row" data-label="Scale name" class="admin-list__name">${s.name()}</th>
                                        <td data-label="Scope">${s.scopeLabel()}</td>
                                        <td data-label="Scale type">${s.scaleTypeLabel()}</td>
                                        <td data-label="Bands" class="b3c-table-wide__num b3c-num">${s.bandCount()}</td>
                                        <td data-label="Default">
                                            @if (s.isDefault())
                                                <span class="b3c-chip b3c-chip--info">Default</span>
                                            @else
                                                <span class="b3c-quiet">—</span>
                                            @endif
                                        </td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            <a class="app-button app-button--text" href="/district/grading-setup?schoolYearId=${page.selectedSchoolYearId()}&amp;scaleId=${s.id()}#cal-band-editor">@template.layout.icon(name = "edit")Edit bands</a>
                                            @if (!s.isDefault() && s.canManage())
                                                <form method="post" action="/district/grading-setup/scales/${s.id()}/default" class="cal-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="schoolYearId" value="${page.selectedSchoolYearId()}">
                                                    <button type="submit" class="app-button app-button--text">Set default</button>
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

            <section class="b3c-box" id="cal-band-editor" aria-labelledby="cal-band-editor-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cal-band-editor-title">${page.editingScaleId() != null ? "Edit grading scale · " + page.editingScaleName() : "Grading scale band editor"}</h2>
                    <span class="b3c-box__meta">Bands must cover 0.00% to 100.00% contiguously with zero gaps or overlaps</span>
                </div>
                <form method="post" action="/district/grading-setup/scales">
                    @template.layout.csrf()
                    <input type="hidden" name="schoolYearId" value="${page.selectedSchoolYearId()}">
                    <input type="hidden" name="scaleId" value="${page.editingScaleIdText()}">

                    <div class="cal-form-grid">
                        <div class="app-field">
                            <label class="app-field__label" for="cal-sc-name">Scale name</label>
                            <input class="app-field__input" id="cal-sc-name" name="name" type="text" maxlength="100" value="${page.editingScaleName()}" placeholder="Standard Secondary A-E" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-sc-type">Scale type</label>
                            <select class="app-field__select" id="cal-sc-type" name="scaleType">
                                <option value="letter" selected="${"letter".equals(page.editingScaleType())}">Letter</option>
                                <option value="pass_fail" selected="${"pass_fail".equals(page.editingScaleType())}">Pass-Fail</option>
                                <option value="standards" selected="${"standards".equals(page.editingScaleType())}">Standards</option>
                                <option value="custom" selected="${"custom".equals(page.editingScaleType())}">Custom</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-sc-scope">Building scope</label>
                            <select class="app-field__select" id="cal-sc-scope" name="schoolId">
                                @if (page.canManageDistrict())
                                    <option value="" selected="${page.editingScaleSchoolIdText().isEmpty()}">District-wide</option>
                                @endif
                                @for (var s : page.manageableSchools())
                                    <option value="${s.id()}" selected="${String.valueOf(s.id()).equals(page.editingScaleSchoolIdText())}">${s.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="isDefault" value="true" checked="${page.editingScaleDefault()}">
                                Set as default scale for this scope
                            </label>
                        </div>
                    </div>

                    <div class="cal-band-list" role="group" aria-label="Grading scale percentage bands">
                        @for (var b : page.editingBands())
                            <div class="cal-band-row">
                                <div class="app-field">
                                    <label class="app-field__label" for="band-letter-${b.index()}">Letter</label>
                                    <input class="app-field__input app-code" id="band-letter-${b.index()}" name="bandLetter" type="text" maxlength="16" value="${b.letter()}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="band-min-${b.index()}">Min %</label>
                                    <input class="app-field__input b3c-num" id="band-min-${b.index()}" name="bandMin" type="text" inputmode="decimal" value="${b.minPercentText()}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="band-max-${b.index()}">Max %</label>
                                    <input class="app-field__input b3c-num" id="band-max-${b.index()}" name="bandMax" type="text" inputmode="decimal" value="${b.maxPercentText()}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="band-gpa-${b.index()}">GPA points</label>
                                    <input class="app-field__input b3c-num" id="band-gpa-${b.index()}" name="bandGpa" type="text" inputmode="decimal" value="${b.gpaPointsText()}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="band-hon-${b.index()}">Honors GPA</label>
                                    <input class="app-field__input b3c-num" id="band-hon-${b.index()}" name="bandHonorsGpa" type="text" inputmode="decimal" value="${b.honorsGpaPointsText()}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="band-ap-${b.index()}">AP GPA</label>
                                    <input class="app-field__input b3c-num" id="band-ap-${b.index()}" name="bandApGpa" type="text" inputmode="decimal" value="${b.apGpaPointsText()}">
                                </div>
                                <label class="app-check">
                                    <input class="app-check__input" type="checkbox" name="bandEarnsCreditIdx" value="${b.index()}" checked="${b.earnsCredit()}">
                                    Passing
                                </label>
                            </div>
                        @endfor
                    </div>

                    <div class="cal-form-actions">
                        @if (page.editingScaleId() != null)
                            <a class="app-button app-button--text" href="/district/grading-setup?schoolYearId=${page.selectedSchoolYearId()}#cal-band-editor">New scale</a>
                        @endif
                        <a class="app-button app-button--standard" href="${page.addBandRowHref()}">Add band row</a>
                        <button type="submit" class="app-button app-button--main">Save grading scale</button>
                    </div>
                </form>
            </section>
        </div>
    `
)
