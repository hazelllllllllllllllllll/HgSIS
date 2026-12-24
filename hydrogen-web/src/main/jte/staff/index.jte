@import org.hydrogen.web.staff.StaffPageModels.StaffIndexPage
@import org.hydrogen.web.ui.shell.UiShellContext
@param StaffIndexPage page
!{boolean mtssOnly = UiShellContext.isMtssStandalone();}
@template.layout.district_admin_shell(
    pageTitle = "Staff Directory",
    districtName = page.districtName(),
    schoolName = "District administration",
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Staff",
    activeSection = "staff",
    heading = "Staff directory",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.activeStaffCount()}</b> active staff@if (!mtssOnly) · <b class="b3c-num">${page.validPicCount()}</b> valid 6-digit PICs@endif</span>`,
    headerActions = @`
        @if (page.canManageStaff())
            <a class="app-button app-button--main" href="#stf-new-staff">@template.layout.icon(name = "person_add")Add staff member</a>
        @endif
    `,
    pivots = @`
        @template.staff.pivots(
            current = page.activePivot(),
            canViewStaff = true,
            canManageInvitations = page.canManageInvitations()
        )
    `,
    extraCss = "/css/staff_admin.css",
    main = @`
        <div class="stf-page">
            @if (page.error() != null)
                <div class="stf-banner stf-banner--danger" role="alert">
                    <div>
                        <p class="stf-banner__title">We couldn't finish that action</p>
                        <p class="stf-banner__text">${page.error()}</p>
                    </div>
                </div>
            @elseif (page.notice() != null)
                <div class="stf-banner stf-banner--ok" role="status">
                    <div>
                        <p class="stf-banner__title">${page.notice()}</p>
                    </div>
                </div>
            @elseif (!mtssOnly && page.sectionsMissingPicOrEndorsement() > 0)
                <div class="stf-banner stf-banner--danger" role="status">
                    <div>
                        <p class="stf-banner__title">TSDL and REP readiness alert</p>
                        <p class="stf-banner__text"><span class="b3c-num">${page.sectionsMissingPicOrEndorsement()}</span> active section(s) are assigned to a teacher without a valid 6-digit Michigan PIC or active teaching credential.</p>
                    </div>
                    <a class="app-button app-button--standard" href="/district/staff?audit=endorsement_gaps">Filter affected staff</a>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="${mtssOnly ? "Staff summary" : "Staff and Michigan REP summary"}">
                <div>
                    <dt>Active staff</dt>
                    <dd class="b3c-num">${page.activeStaffCount()}</dd>
                </div>
                @if (!mtssOnly)
                    <div class="${page.activeStaffCount() > 0 && page.validPicCount() == page.activeStaffCount() ? "stf-fig--ok" : "stf-fig--warn"}">
                        <dt>Valid 6-digit PICs</dt>
                        <dd class="b3c-num">${page.validPicCount()} / ${page.activeStaffCount()}</dd>
                    </div>
                    <div class="${page.expiringCredCount() > 0 ? "stf-fig--warn" : "stf-fig--ok"}">
                        <dt>Expiring credentials (&le; 60d)</dt>
                        <dd class="b3c-num">${page.expiringCredCount()}</dd>
                    </div>
                    <div class="${page.sectionsMissingPicOrEndorsement() > 0 ? "stf-fig--danger" : "stf-fig--ok"}">
                        <dt>Sections missing endorsed teacher/PIC</dt>
                        <dd class="b3c-num">${page.sectionsMissingPicOrEndorsement()}</dd>
                    </div>
                @endif
            </dl>

            <form method="get" action="/district/staff" class="b3c-filter" role="search" aria-label="Filter staff directory">
                <div class="app-field">
                    <label class="app-field__label" for="stf-q">Search staff</label>
                    <input class="app-field__input" id="stf-q" name="q" type="search"
                           value="${page.query()}" placeholder="${mtssOnly ? "Name or email" : "Name, email, or 6-digit PIC"}" autocomplete="off">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="stf-school">School</label>
                    <select class="app-field__select" id="stf-school" name="schoolId">
                        <option value="" selected="${page.schoolIdFilter() == null}">All buildings</option>
                        @for (var s : page.schools())
                            <option value="${s.id()}" selected="${page.schoolIdFilter() != null && page.schoolIdFilter().longValue() == s.id()}">${s.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="stf-status">Status</label>
                    <select class="app-field__select" id="stf-status" name="status">
                        <option value="" selected="${page.statusFilter().isEmpty()}">All statuses</option>
                        <option value="active" selected="${"active".equalsIgnoreCase(page.statusFilter())}">Active</option>
                        <option value="on_leave" selected="${"on_leave".equalsIgnoreCase(page.statusFilter())}">On leave</option>
                        <option value="contracted" selected="${"contracted".equalsIgnoreCase(page.statusFilter())}">Contracted</option>
                        <option value="terminated" selected="${"terminated".equalsIgnoreCase(page.statusFilter())}">Terminated</option>
                        <option value="retired" selected="${"retired".equalsIgnoreCase(page.statusFilter())}">Retired</option>
                    </select>
                </div>
                @if (!mtssOnly)
                    <div class="app-field">
                        <label class="app-field__label" for="stf-audit">PIC &amp; credential audit</label>
                        <select class="app-field__select" id="stf-audit" name="audit">
                            <option value="" selected="${page.auditFilter().isEmpty()}">All staff</option>
                            <option value="missing_pic" selected="${"missing_pic".equalsIgnoreCase(page.auditFilter())}">Missing or invalid PIC</option>
                            <option value="expiring" selected="${"expiring".equalsIgnoreCase(page.auditFilter())}">Expiring within 60 days</option>
                            <option value="expired" selected="${"expired".equalsIgnoreCase(page.auditFilter())}">Expired credentials</option>
                            <option value="endorsement_gaps" selected="${"endorsement_gaps".equalsIgnoreCase(page.auditFilter()) || "unendorsed".equalsIgnoreCase(page.auditFilter())}">Unendorsed sections</option>
                        </select>
                    </div>
                @endif
                <button type="submit" class="app-button app-button--standard">Apply</button>
                @if (page.hasActiveFilters())
                    <a class="app-button app-button--text" href="/district/staff">Reset</a>
                @endif
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="stf-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stf-table-title">Staff roster</h2>
                    <span class="b3c-box__meta b3c-num">${page.staffRows().size()} shown</span>
                </div>
                @if (page.staffRows().isEmpty())
                    <p class="b3c-box__empty">No staff members match the current filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Staff directory table">
                        <table class="b3c-table-wide stf-stack">
                            <caption class="b3c-sr-only">District and building staff directory with Michigan PIC and credential status</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Staff member</th>
                                    <th scope="col">Email</th>
                                    <th scope="col">Michigan PIC</th>
                                    <th scope="col">Primary building</th>
                                    <th scope="col">Job title &amp; FTE</th>
                                    <th scope="col">Credential status</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var s : page.staffRows())
                                    <tr>
                                        <th scope="row" data-label="Staff member">
                                            <a class="admin-list__name" href="/district/staff/${s.userId()}"><span data-pii-blur>${s.displayName()}</span></a>
                                        </th>
                                        <td data-label="Email"><span data-pii-blur>${s.email()}</span></td>
                                        <td data-label="Michigan PIC">
                                            @if (s.validSixDigitPic())
                                                <code class="app-code b3c-num" data-pii-blur>${s.pic()}</code>
                                            @else
                                                <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "error")Missing PIC</span>
                                            @endif
                                        </td>
                                        <td data-label="Primary building">${s.primarySchoolName()}</td>
                                        <td data-label="Job title &amp; FTE">${s.jobTitleOrDash()} · <span class="b3c-num">${s.fteLabel()}</span></td>
                                        <td data-label="Credential status">
                                            @if (!s.credentialIcon().isEmpty())
                                                <span class="${s.credentialChipClass()}">@template.layout.icon(name = s.credentialIcon())${s.credentialLabel()}</span>
                                            @else
                                                <span class="${s.credentialChipClass()}">${s.credentialLabel()}</span>
                                            @endif
                                        </td>
                                        <td data-label="Status">
                                            <span class="${s.statusChipClass()}">${s.statusLabel()}</span>
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <a class="app-button app-button--text" href="/district/staff/${s.userId()}">Manage</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (page.canManageStaff())
                <section class="b3c-box" id="stf-new-staff" aria-labelledby="stf-new-staff-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="stf-new-staff-title">Add staff member</h2>
                        <span class="b3c-box__meta">Creates user account and staff profile atomically</span>
                    </div>
                    <form method="post" action="/district/staff" class="stf-form-grid">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="stf-first">First name</label>
                            <input class="app-field__input" id="stf-first" name="legalFirstName" type="text" required autocomplete="off">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-last">Last name</label>
                            <input class="app-field__input" id="stf-last" name="legalLastName" type="text" required autocomplete="off">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-email">Email address</label>
                            <input class="app-field__input" id="stf-email" name="email" type="email" required autocomplete="off">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-phone">Work phone</label>
                            <input class="app-field__input" id="stf-phone" name="phone" type="tel" autocomplete="off">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-pic">Michigan 6-digit PIC</label>
                            <input class="app-field__input app-code" id="stf-pic" name="pic" type="text"
                                   inputmode="numeric" pattern="[0-9]{6}" maxlength="6" placeholder="123456" autocomplete="off">
                            <p class="stf-field-hint">Optional for non-certified support staff; synced automatically to state staff ID.</p>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-empno">Employee number</label>
                            <input class="app-field__input app-code" id="stf-empno" name="employeeNumber" type="text" maxlength="40" autocomplete="off">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-primary-school">Primary building</label>
                            <select class="app-field__select" id="stf-primary-school" name="primarySchoolId">
                                <option value="">District-wide / unassigned</option>
                                @for (var s : page.schools())
                                    <option value="${s.id()}">${s.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-title">Job title</label>
                            <input class="app-field__input" id="stf-title" name="jobTitle" type="text" maxlength="120" autocomplete="off">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-fte">FTE</label>
                            <input class="app-field__input b3c-num" id="stf-fte" name="fte" type="text" value="1.00" autocomplete="off">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-hire">Hire date</label>
                            <input class="app-field__input" id="stf-hire" name="hireDate" type="date">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-emp-status">Employment status</label>
                            <select class="app-field__select" id="stf-emp-status" name="employmentStatus">
                                <option value="active" selected>Active</option>
                                <option value="contracted">Contracted</option>
                                <option value="on_leave">On leave</option>
                                <option value="terminated">Terminated</option>
                                <option value="retired">Retired</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-room">Room or desk</label>
                            <input class="app-field__input" id="stf-room" name="roomNumber" type="text" maxlength="40" autocomplete="off">
                        </div>
                        <div class="stf-form-actions">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "person_add")Create staff member</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
