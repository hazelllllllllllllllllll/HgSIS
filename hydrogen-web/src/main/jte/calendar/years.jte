@import org.hydrogen.web.calendar.CalendarPageModels.SchoolYearsPageModel
@param SchoolYearsPageModel page
@template.layout.b3c_shell(
    pageTitle = "School Years & Terms",
    districtName = page.districtName(),
    schoolName = "District administration",
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Calendar",
    heading = "School years and terms",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.years().size()}</b> school years</span>`,
    headerActions = @`
        @if (page.canManageAnyCalendar())
            <a class="app-button app-button--standard" href="#cal-new-term">@template.layout.icon(name = "date_range")Add term</a>
        @endif
        @if (page.canManageDistrict())
            <a class="app-button app-button--main" href="#cal-new-year">@template.layout.icon(name = "add")New school year</a>
        @endif
    `,
    pivots = @`
        @template.calendar.pivots(
            current = "years",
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

            <section class="b3c-box b3c-box--flush" aria-labelledby="cal-years-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cal-years-title">School years</h2>
                    <span class="b3c-box__meta b3c-num">${page.years().size()} configured</span>
                </div>
                @if (page.years().isEmpty())
                    <p class="b3c-box__empty">No school years configured yet. Create the active school year below.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="School years list">
                        <table class="b3c-table-wide cal-stack">
                            <caption class="b3c-sr-only">School years</caption>
                            <thead>
                                <tr>
                                    <th scope="col">School year</th>
                                    <th scope="col">Start date</th>
                                    <th scope="col">End date</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var y : page.years())
                                    <tr>
                                        <th scope="row" data-label="School year" class="admin-list__name b3c-num">${y.name()}</th>
                                        <td data-label="Start date" class="b3c-num">${y.startsOnIso()}</td>
                                        <td data-label="End date" class="b3c-num">${y.endsOnIso()}</td>
                                        <td data-label="Status">
                                            @if (y.current())
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Current</span>
                                            @else
                                                <span class="b3c-chip">Inactive</span>
                                            @endif
                                        </td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            @if (y.current())
                                                <span class="b3c-quiet">Current year</span>
                                            @elseif (page.canManageDistrict())
                                                <form method="post" action="/district/calendar/years/${y.id()}/current" class="cal-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--standard">Set as current</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">View only</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (page.canManageDistrict())
                <section class="b3c-box" id="cal-new-year" aria-labelledby="cal-new-year-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cal-new-year-title">Create school year</h2>
                        <span class="b3c-box__meta">Only one school year is marked current at a time</span>
                    </div>
                    <form method="post" action="/district/calendar/years" class="cal-form-grid">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="cal-yr-name">Label</label>
                            <input class="app-field__input" id="cal-yr-name" name="name" type="text" maxlength="20" placeholder="2027-28" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-yr-start">Start date</label>
                            <input class="app-field__input" id="cal-yr-start" name="startsOn" type="date" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-yr-end">End date</label>
                            <input class="app-field__input" id="cal-yr-end" name="endsOn" type="date" required>
                        </div>
                        <div class="app-field">
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="setCurrent" value="true">
                                Set as current school year
                            </label>
                        </div>
                        <div class="cal-form-actions">
                            <button type="submit" class="app-button app-button--main">Create school year</button>
                        </div>
                    </form>
                </section>
            @endif

            <form method="get" action="/district/calendar/years" class="b3c-filter" aria-label="Filter terms by school year">
                <div class="app-field">
                    <label class="app-field__label" for="cal-term-filter-year">Filter terms by school year</label>
                    <select class="app-field__select" id="cal-term-filter-year" name="schoolYearId">
                        @for (var opt : page.schoolYearFilterOptions())
                            <option value="${opt.value()}" selected="${opt.selected()}">${opt.label()}</option>
                        @endfor
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="cal-terms-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cal-terms-title">Terms</h2>
                    <span class="b3c-box__meta b3c-num">${page.terms().size()} terms</span>
                </div>
                @if (page.terms().isEmpty())
                    <p class="b3c-box__empty">No terms configured for the selected school year.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Terms list">
                        <table class="b3c-table-wide cal-stack">
                            <caption class="b3c-sr-only">Academic terms</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Term</th>
                                    <th scope="col">Code</th>
                                    <th scope="col">School year</th>
                                    <th scope="col">Scope</th>
                                    <th scope="col">Start date</th>
                                    <th scope="col">End date</th>
                                    <th scope="col" class="b3c-table-wide__num">Sequence</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var t : page.terms())
                                    <tr>
                                        <th scope="row" data-label="Term" class="admin-list__name">${t.name()}</th>
                                        <td data-label="Code"><code class="app-code">${t.codeOrDash()}</code></td>
                                        <td data-label="School year" class="b3c-num">${t.schoolYearName()}</td>
                                        <td data-label="Scope">${t.scopeLabel()} · ${t.termKindLabel()}</td>
                                        <td data-label="Start date" class="b3c-num">${t.startsOnIso()}</td>
                                        <td data-label="End date" class="b3c-num">${t.endsOnIso()}</td>
                                        <td data-label="Sequence" class="b3c-table-wide__num b3c-num">${t.sequenceNumber()}</td>
                                        <td data-label="Status">
                                            @if (t.current())
                                                <span class="b3c-chip b3c-chip--ok">Active</span>
                                            @else
                                                <span class="b3c-chip">Scheduled</span>
                                            @endif
                                        </td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            @if (t.canDelete())
                                                <form method="post" action="/district/calendar/terms/${t.id()}/delete" class="cal-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="schoolYearId" value="${page.filterSchoolYearIdText()}">
                                                    <button type="submit" class="app-button app-button--danger">Delete</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">View only</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (page.canManageAnyCalendar())
                <section class="b3c-box" id="cal-new-term" aria-labelledby="cal-new-term-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cal-new-term-title">Create term</h2>
                        <span class="b3c-box__meta">Dates must fall within the chosen school year</span>
                    </div>
                    <form method="post" action="/district/calendar/terms" class="cal-form-grid">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="cal-tm-year">School year</label>
                            <select class="app-field__select" id="cal-tm-year" name="schoolYearId" required>
                                @for (var y : page.years())
                                    <option value="${y.id()}" selected="${page.filterSchoolYearId() != null ? page.filterSchoolYearId().longValue() == y.id() : y.current()}">${y.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-tm-scope">Building scope</label>
                            <select class="app-field__select" id="cal-tm-scope" name="schoolId">
                                @if (page.canManageDistrict())
                                    <option value="">District-wide</option>
                                @endif
                                @for (var s : page.manageableSchools())
                                    <option value="${s.id()}">${s.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-tm-name">Term name</label>
                            <input class="app-field__input" id="cal-tm-name" name="name" type="text" maxlength="100" placeholder="Semester 1" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-tm-code">Short code</label>
                            <input class="app-field__input app-code" id="cal-tm-code" name="code" type="text" maxlength="20" placeholder="S1">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-tm-kind">Term kind</label>
                            <select class="app-field__select" id="cal-tm-kind" name="termKind">
                                <option value="semester">Semester</option>
                                <option value="trimester">Trimester</option>
                                <option value="quarter">Quarter</option>
                                <option value="year">Full year</option>
                                <option value="other">Other</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="current" value="true">
                                Active current term
                            </label>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-tm-start">Start date</label>
                            <input class="app-field__input" id="cal-tm-start" name="startsOn" type="date" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cal-tm-end">End date</label>
                            <input class="app-field__input" id="cal-tm-end" name="endsOn" type="date" required>
                        </div>
                        <div class="cal-form-actions">
                            <button type="submit" class="app-button app-button--main">Add term</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
