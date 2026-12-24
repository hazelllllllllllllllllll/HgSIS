@import org.hydrogen.web.staff.StaffPageModels.StaffDetailPage
@import org.hydrogen.web.ui.shell.UiShellContext
@param StaffDetailPage page
!{boolean mtssOnly = UiShellContext.isMtssStandalone();}
@template.layout.district_admin_shell(
    pageTitle = "Staff Profile",
    districtName = page.districtName(),
    schoolName = page.primarySchoolName(),
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Staff",
    activeSection = "staff",
    heading = null,
    stepper = @`<a class="app-button app-button--text" href="/district/staff">@template.layout.icon(name = "arrow_back")Staff directory</a>`,
    recordHeader = @`
        <div class="b3c-strip b3c-strip--compact">
            <div>
                <h1 class="b3c-name" data-pii-blur>${page.displayName()}</h1>
                <div class="b3c-ids">
                    <span>PIC <b class="app-code b3c-num" data-pii-blur>${page.picOrDash()}</b></span>
                    <span>Email <b data-pii-blur>${page.email()}</b></span>
                    <span>Phone <b class="b3c-num" data-pii-blur>${page.phoneOrDash()}</b></span>
                    <span>Building <b>${page.primarySchoolName()}</b></span>
                </div>
            </div>
            <div class="b3c-flags">
                <span class="b3c-chip ${"active".equals(page.employmentStatus()) || "contracted".equals(page.employmentStatus()) ? "b3c-chip--ok" : "b3c-chip--warn"}">${page.employmentStatusLabel()}</span>
                @if (!mtssOnly)
                    @if (page.validSixDigitPic())
                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "badge")6-digit PIC verified</span>
                    @else
                        <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "error")Missing 6-digit PIC</span>
                    @endif
                    @if (page.hasExpiringCredential())
                        <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")Credential renewal attention</span>
                    @endif
                @endif
            </div>
        </div>
    `,
    pivots = @`
        @template.staff.pivots(
            current = "directory",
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
                        <p class="stf-banner__title">We couldn't save your changes</p>
                        <p class="stf-banner__text">${page.error()}</p>
                    </div>
                </div>
            @elseif (page.notice() != null)
                <div class="stf-banner stf-banner--ok" role="status">
                    <div>
                        <p class="stf-banner__title">${page.notice()}</p>
                    </div>
                </div>
            @elseif (!mtssOnly && !page.endorsementGaps().isEmpty())
                <div class="stf-banner stf-banner--danger" role="status">
                    <div>
                        <p class="stf-banner__title">Active section PIC or credential gap detected</p>
                        <p class="stf-banner__text"><span class="b3c-num">${page.endorsementGaps().size()}</span> compliance issue(s) affect assigned teaching sections for this school year.</p>
                    </div>
                </div>
            @endif

            <section class="b3c-box" aria-labelledby="stf-profile-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stf-profile-title">Employment &amp; Michigan PIC profile</h2>
                    @if (!page.roleSummaries().isEmpty())
                        <span class="b3c-box__meta">${String.join(" · ", page.roleSummaries())}</span>
                    @endif
                </div>
                <form method="post" action="/district/staff/${page.userId()}/profile" class="stf-form-grid">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="stf-d-pic">Michigan 6-digit PIC</label>
                        <input class="app-field__input app-code" id="stf-d-pic" name="pic" type="text"
                               value="${page.pic()}" inputmode="numeric" pattern="[0-9]{6}" maxlength="6"
                               placeholder="123456" autocomplete="off" disabled="${!page.canManageStaff()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="stf-d-empno">Employee number</label>
                        <input class="app-field__input app-code" id="stf-d-empno" name="employeeNumber" type="text"
                               value="${page.employeeNumber()}" maxlength="40" autocomplete="off" disabled="${!page.canManageStaff()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="stf-d-first">Legal first name</label>
                        <input class="app-field__input" id="stf-d-first" name="legalFirstName" type="text"
                               value="${page.legalFirstName()}" autocomplete="off" disabled="${!page.canManageStaff()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="stf-d-last">Legal last name</label>
                        <input class="app-field__input" id="stf-d-last" name="legalLastName" type="text"
                               value="${page.legalLastName()}" autocomplete="off" disabled="${!page.canManageStaff()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="stf-d-middle">Legal middle name</label>
                        <input class="app-field__input" id="stf-d-middle" name="legalMiddleName" type="text"
                               value="${page.legalMiddleName()}" autocomplete="off" disabled="${!page.canManageStaff()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="stf-d-dob">Date of birth (for CEPI REP)</label>
                        <input class="app-field__input" id="stf-d-dob" name="birthDate" type="date"
                               value="${page.birthDateText()}" disabled="${!page.canManageStaff()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="stf-d-status">Employment status</label>
                        <select class="app-field__select" id="stf-d-status" name="employmentStatus" disabled="${!page.canManageStaff()}">
                            <option value="active" selected="${"active".equals(page.employmentStatus())}">Active</option>
                            <option value="contracted" selected="${"contracted".equals(page.employmentStatus())}">Contracted</option>
                            <option value="on_leave" selected="${"on_leave".equals(page.employmentStatus())}">On leave</option>
                            <option value="terminated" selected="${"terminated".equals(page.employmentStatus())}">Terminated</option>
                            <option value="retired" selected="${"retired".equals(page.employmentStatus())}">Retired</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="stf-d-school">Primary building</label>
                        <select class="app-field__select" id="stf-d-school" name="primarySchoolId" disabled="${!page.canManageStaff()}">
                            <option value="" selected="${page.primarySchoolId() == null}">District-wide / unassigned</option>
                            @for (var s : page.schools())
                                <option value="${s.id()}" selected="${page.primarySchoolId() != null && page.primarySchoolId().longValue() == s.id()}">${s.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="stf-d-title">Job title</label>
                        <input class="app-field__input" id="stf-d-title" name="jobTitle" type="text"
                               value="${page.jobTitle()}" maxlength="120" disabled="${!page.canManageStaff()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="stf-d-fte">Total FTE</label>
                        <input class="app-field__input b3c-num" id="stf-d-fte" name="fte" type="text"
                               value="${page.fteText()}" disabled="${!page.canManageStaff()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="stf-d-hire">Hire date</label>
                        <input class="app-field__input" id="stf-d-hire" name="hireDate" type="date"
                               value="${page.hireDateText()}" disabled="${!page.canManageStaff()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="stf-d-term">Termination date</label>
                        <input class="app-field__input" id="stf-d-term" name="terminationDate" type="date"
                               value="${page.terminationDateText()}" disabled="${!page.canManageStaff()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="stf-d-phone">Work phone</label>
                        <input class="app-field__input" id="stf-d-phone" name="phone" type="tel"
                               value="${page.phone()}" disabled="${!page.canManageStaff()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="stf-d-room">Room or desk</label>
                        <input class="app-field__input" id="stf-d-room" name="roomNumber" type="text"
                               value="${page.roomNumber()}" maxlength="40" disabled="${!page.canManageStaff()}">
                    </div>
                    @if (page.canManageStaff())
                        <div class="stf-form-actions">
                            <button type="submit" class="app-button app-button--main">Save staff profile</button>
                        </div>
                    @endif
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" id="stf-credentials" aria-labelledby="stf-creds-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stf-creds-title">MDE credentials &amp; endorsements</h2>
                    <span class="b3c-box__meta b3c-num">${page.credentials().size()} recorded</span>
                </div>
                @if (page.credentials().isEmpty())
                    <p class="b3c-box__empty">No MDE certificates or permits recorded for this staff member.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="MDE credentials table">
                        <table class="b3c-table-wide stf-stack${page.canManageStaff() ? " b3c-table--paired" : ""}">
                            <caption class="b3c-sr-only">Michigan educator credentials and permits</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Certificate number</th>
                                    <th scope="col">Certificate type</th>
                                    <th scope="col">Endorsements</th>
                                    <th scope="col">Issued</th>
                                    <th scope="col">Expires</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var c : page.credentials())
                                    !{boolean isEditing = page.canManageStaff() && page.editingCredential() != null && page.editingCredential().id() == c.id();
                                      String rowKey = "cred-" + c.id();
                                      String formId = "stf-cred-edit-" + c.id();
                                      String issuedVal = !"—".equals(c.issuedOnText()) ? c.issuedOnText() : "";
                                      String expiresVal = !"No expiry".equals(c.expiresOnText()) ? c.expiresOnText() : "";}
                                    <tr id="cred-row-${c.id()}" class="${page.canManageStaff() ? "b3c-inline-row" + (isEditing ? " is-inline-editing" : "") : ""}" data-inline-row="${page.canManageStaff() ? rowKey : null}">
                                        <th scope="row" data-label="Certificate number">
                                            <code class="app-code b3c-num" data-inline-view>${c.credentialNumber()}</code>
                                            @if (page.canManageStaff())
                                                <label class="b3c-sr-only" for="stf-ce-num-${c.id()}">Certificate number</label>
                                                <input id="stf-ce-num-${c.id()}" class="b3c-inline-input app-code" name="credentialNumber" type="text" maxlength="64" value="${c.credentialNumber()}" form="${formId}" data-inline-field required>
                                            @endif
                                        </th>
                                        <td data-label="Certificate type">
                                            <span data-inline-view>${c.credentialTypeLabel()}</span>
                                            @if (page.canManageStaff())
                                                <label class="b3c-sr-only" for="stf-ce-type-${c.id()}">Certificate type</label>
                                                <select id="stf-ce-type-${c.id()}" class="b3c-inline-select" name="credentialType" form="${formId}" data-inline-field required>
                                                    <option value="standard_teaching" selected="${"standard_teaching".equals(c.credentialType())}">Standard Teaching</option>
                                                    <option value="professional_teaching" selected="${"professional_teaching".equals(c.credentialType())}">Professional Teaching</option>
                                                    <option value="advanced_professional" selected="${"advanced_professional".equals(c.credentialType())}">Advanced Professional</option>
                                                    <option value="interim" selected="${"interim".equals(c.credentialType())}">Interim Teaching</option>
                                                    <option value="daily_permit" selected="${"daily_permit".equals(c.credentialType())}">Daily Substitute Permit</option>
                                                    <option value="full_year_permit" selected="${"full_year_permit".equals(c.credentialType())}">Full-Year Permit</option>
                                                    <option value="expert_in_residence" selected="${"expert_in_residence".equals(c.credentialType())}">Expert in Residence</option>
                                                    <option value="school_counselor" selected="${"school_counselor".equals(c.credentialType())}">School Counselor</option>
                                                    <option value="administrator" selected="${"administrator".equals(c.credentialType())}">Administrator</option>
                                                    <option value="related_service" selected="${"related_service".equals(c.credentialType())}">Related Service</option>
                                                    <option value="other" selected="${"other".equals(c.credentialType())}">Other</option>
                                                </select>
                                            @endif
                                        </td>
                                        <td data-label="Endorsements">
                                            <code class="app-code" data-inline-view>${c.endorsementsLabel()}</code>
                                            @if (page.canManageStaff())
                                                <label class="b3c-sr-only" for="stf-ce-end-${c.id()}">Endorsement codes</label>
                                                <input id="stf-ce-end-${c.id()}" class="b3c-inline-input app-code" name="endorsements" type="text" placeholder="EX, DX, ZG" value="${c.endorsementsCsv()}" form="${formId}" data-inline-field>
                                            @endif
                                        </td>
                                        <td class="b3c-num" data-label="Issued">
                                            <span data-inline-view>${c.issuedOnText()}</span>
                                            @if (page.canManageStaff())
                                                <label class="b3c-sr-only" for="stf-ce-iss-${c.id()}">Issue date</label>
                                                <input id="stf-ce-iss-${c.id()}" class="b3c-inline-input b3c-inline-input--date b3c-num" name="issuedOn" type="date" value="${issuedVal}" form="${formId}" data-inline-field>
                                            @endif
                                        </td>
                                        <td class="b3c-num" data-label="Expires">
                                            <span data-inline-view>
                                                ${c.expiresOnText()}
                                                @if (!c.expiryChipText().isEmpty())
                                                    <span class="${c.expiryChipClass()}">@template.layout.icon(name = c.expiryChipIcon())${c.expiryChipText()}</span>
                                                @endif
                                            </span>
                                            @if (page.canManageStaff())
                                                <label class="b3c-sr-only" for="stf-ce-exp-${c.id()}">Expiration date</label>
                                                <input id="stf-ce-exp-${c.id()}" class="b3c-inline-input b3c-inline-input--date b3c-num" name="expiresOn" type="date" value="${expiresVal}" form="${formId}" data-inline-field>
                                            @endif
                                        </td>
                                        <td data-label="Status">
                                            <span data-inline-view>${c.statusLabel()}</span>
                                            @if (page.canManageStaff())
                                                <label class="b3c-sr-only" for="stf-ce-stat-${c.id()}">Status</label>
                                                <select id="stf-ce-stat-${c.id()}" class="b3c-inline-select" name="status" form="${formId}" data-inline-field>
                                                    <option value="active" selected="${"active".equals(c.status())}">Active</option>
                                                    <option value="pending_renewal" selected="${"pending_renewal".equals(c.status())}">Pending renewal</option>
                                                    <option value="expired" selected="${"expired".equals(c.status())}">Expired</option>
                                                    <option value="revoked" selected="${"revoked".equals(c.status())}">Revoked</option>
                                                    <option value="inactive" selected="${"inactive".equals(c.status())}">Inactive</option>
                                                </select>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            @if (page.canManageStaff())
                                                <form id="${formId}" method="post" action="/district/staff/${page.userId()}/credentials" class="b3c-inline-form-anchor" data-inline-form="${rowKey}">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="credentialId" value="${c.id()}">
                                                </form>
                                                <span class="b3c-inline-actions" data-inline-view>
                                                    <a class="app-button app-button--text" href="/district/staff/${page.userId()}?editCredentialId=${c.id()}#cred-row-${c.id()}" data-inline-edit-toggle="${rowKey}" aria-expanded="${isEditing ? "true" : "false"}" aria-controls="cred-sub-${c.id()}">@template.layout.icon(name = "edit")Edit</a>
                                                    @if ("active".equals(c.status()))
                                                        <form method="post" action="/district/staff/${page.userId()}/credentials/${c.id()}/deactivate" class="stf-inline-form">
                                                            @template.layout.csrf()
                                                            <button type="submit" class="app-button app-button--danger">Deactivate</button>
                                                        </form>
                                                    @endif
                                                </span>
                                                <span class="b3c-inline-actions" data-inline-field>
                                                    <button type="submit" form="${formId}" class="app-button app-button--main b3c-inline-btn">@template.layout.icon(name = "save")Save</button>
                                                    <a class="app-button app-button--standard b3c-inline-btn" href="/district/staff/${page.userId()}#stf-credentials" data-inline-edit-cancel="${rowKey}">Cancel</a>
                                                </span>
                                            @else
                                                <span class="b3c-quiet">Read only</span>
                                            @endif
                                        </td>
                                    </tr>
                                    @if (page.canManageStaff())
                                        <tr id="cred-sub-${c.id()}" class="b3c-inline-subrow" data-inline-subrow="${rowKey}" hidden="${!isEditing}">
                                            <td colspan="7">
                                                <div class="b3c-inline-subbar">
                                                    <div class="app-field b3c-inline-subbar__grow">
                                                        <label class="app-field__label" for="stf-ce-notes-${c.id()}">Notes</label>
                                                        <input id="stf-ce-notes-${c.id()}" class="app-field__input" name="notes" type="text" maxlength="500" value="${c.notes() != null ? c.notes() : ""}" form="${formId}" placeholder="Optional credential notes">
                                                    </div>
                                                    <span class="b3c-inline-hint">Enter to save · Esc to cancel</span>
                                                </div>
                                            </td>
                                        </tr>
                                    @endif
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (page.canManageStaff())
                <section class="b3c-box" id="stf-cred-form" aria-labelledby="stf-cred-form-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="stf-cred-form-title">Add MDE credential or permit</h2>
                        <span class="b3c-box__meta">Comma-separated MDE endorsement codes (e.g., BX, EX, ZG)</span>
                    </div>
                    <form method="post" action="/district/staff/${page.userId()}/credentials" class="stf-form-grid">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="stf-c-num">Certificate number</label>
                            <input class="app-field__input app-code" id="stf-c-num" name="credentialNumber" type="text" required maxlength="64" value="">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-c-type">Certificate or permit type</label>
                            <select class="app-field__select" id="stf-c-type" name="credentialType" required>
                                <option value="standard_teaching">Standard Teaching</option>
                                <option value="professional_teaching">Professional Teaching</option>
                                <option value="advanced_professional">Advanced Professional</option>
                                <option value="interim">Interim Teaching</option>
                                <option value="daily_permit">Daily Substitute Permit</option>
                                <option value="full_year_permit">Full-Year Permit</option>
                                <option value="expert_in_residence">Expert in Residence</option>
                                <option value="school_counselor">School Counselor</option>
                                <option value="administrator">Administrator</option>
                                <option value="related_service">Related Service</option>
                                <option value="other">Other</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-c-end">Endorsement codes</label>
                            <input class="app-field__input app-code" id="stf-c-end" name="endorsements" type="text" placeholder="EX, DX, ZG" value="">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-c-status">Status</label>
                            <select class="app-field__select" id="stf-c-status" name="status">
                                <option value="active" selected>Active</option>
                                <option value="pending_renewal">Pending renewal</option>
                                <option value="expired">Expired</option>
                                <option value="revoked">Revoked</option>
                                <option value="inactive">Inactive</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-c-issued">Issue date</label>
                            <input class="app-field__input" id="stf-c-issued" name="issuedOn" type="date" value="">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-c-expires">Expiration date</label>
                            <input class="app-field__input" id="stf-c-expires" name="expiresOn" type="date" value="">
                        </div>
                        <div class="app-field stf-form-grid__full">
                            <label class="app-field__label" for="stf-c-notes">Notes</label>
                            <input class="app-field__input" id="stf-c-notes" name="notes" type="text" maxlength="500" value="">
                        </div>
                        <div class="stf-form-actions">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add credential</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" id="stf-rep" aria-labelledby="stf-rep-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stf-rep-title">@template.layout.icon(name = "assignment_ind")Michigan REP assignments</h2>
                    <span class="b3c-box__meta b3c-num">Active total: ${page.totalActiveRepFteText()} FTE${page.repFteExceedsOne() ? " (exceeds 1.00)" : ""}</span>
                </div>
                @if (page.repAssignments().isEmpty())
                    <p class="b3c-box__empty">No Michigan REP assignments recorded for the selected school year.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Michigan REP assignments table">
                        <table class="b3c-table-wide stf-stack">
                            <caption class="b3c-sr-only">Michigan Registry of Educational Personnel assignments</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Assignment code</th>
                                    <th scope="col">Field code</th>
                                    <th scope="col">Building (EEM code)</th>
                                    <th scope="col" class="b3c-table-wide__num">FTE</th>
                                    <th scope="col">Grade span</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var r : page.repAssignments())
                                    <tr>
                                        <th scope="row" data-label="Assignment code"><code class="app-code">${r.repAssignmentCode()}</code></th>
                                        <td data-label="Field code"><code class="app-code">${r.repFieldCode()}</code></td>
                                        <td data-label="Building (EEM code)">${r.schoolName()} (<code class="app-code b3c-num">${r.stateSchoolCode()}</code>)</td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="FTE">${r.fteText()}</td>
                                        <td data-label="Grade span">${r.gradeSpan()}</td>
                                        <td data-label="Status">
                                            <span class="b3c-chip ${r.active() ? "b3c-chip--ok" : ""}">${r.active() ? "Active" : "Inactive"}</span>
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            @if (page.canManageStaff() && r.active())
                                                <form method="post" action="/district/staff/${page.userId()}/rep-assignments/${r.id()}/deactivate" class="stf-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--danger">Deactivate</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">—</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (page.canManageStaff() && !page.schoolYears().isEmpty() && !page.schools().isEmpty())
                <section class="b3c-box" aria-labelledby="stf-rep-add-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="stf-rep-add-title">Add Michigan REP assignment</h2>
                        <span class="b3c-box__meta">5-digit CEPI assignment code, building EEM code, and FTE (0.01–1.00)</span>
                    </div>
                    <form method="post" action="/district/staff/${page.userId()}/rep-assignments" class="stf-form-grid">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="stf-r-code">REP assignment code</label>
                            <input class="app-field__input app-code" id="stf-r-code" name="repAssignmentCode" type="text"
                                   required maxlength="16" placeholder="00002">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-r-field">Field / endorsement code</label>
                            <input class="app-field__input app-code" id="stf-r-field" name="repFieldCode" type="text"
                                   maxlength="16" placeholder="EX">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-r-school">Building</label>
                            <select class="app-field__select" id="stf-r-school" name="schoolId" required>
                                @for (var s : page.schools())
                                    <option value="${s.id()}" selected="${page.primarySchoolId() != null && page.primarySchoolId().longValue() == s.id()}">${s.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-r-year">Effective school year</label>
                            <select class="app-field__select" id="stf-r-year" name="schoolYearId" required>
                                @for (var y : page.schoolYears())
                                    <option value="${y.id()}" selected="${y.id() == page.selectedSchoolYearId()}">${y.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-r-fte">FTE</label>
                            <input class="app-field__input b3c-num" id="stf-r-fte" name="fte" type="text" required value="1.00">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-r-grades">Grade span</label>
                            <input class="app-field__input" id="stf-r-grades" name="gradeSpan" type="text" maxlength="24" placeholder="9-12">
                        </div>
                        <div class="stf-form-actions">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add REP assignment</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="stf-sec-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stf-sec-title">Active teaching sections &amp; readiness</h2>
                    <span class="b3c-box__meta b3c-num">${page.activeSections().size()} section(s)</span>
                </div>
                @if (page.activeSections().isEmpty())
                    <p class="b3c-box__empty">No active teaching sections assigned for the selected school year.</p>
                @else
                    !{var nav = org.hydrogen.web.ui.shell.UiShellContext.navigation();
                      boolean canClassAttendance = nav.hasModule("Attendance") || nav.hasModule("Gradebook");
                      boolean canGradebook = nav.hasModule("Gradebook");}
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Active teaching sections">
                        <table class="b3c-table-wide stf-stack">
                            <caption class="b3c-sr-only">Active classroom sections taught by this staff member</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Course</th>
                                    <th scope="col">Section</th>
                                    <th scope="col">Building</th>
                                    <th scope="col">Role</th>
                                    <th scope="col" class="b3c-table-wide__actions">Quick links</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var sec : page.activeSections())
                                    <tr>
                                        <th scope="row" data-label="Course"><a href="/scheduling/sections/${sec.sectionId()}"><code class="app-code">${sec.courseCode()}</code> · ${sec.courseTitle()}</a></th>
                                        <td class="b3c-num" data-label="Section"><a href="/scheduling/sections/${sec.sectionId()}">${sec.sectionNumber()}</a></td>
                                        <td data-label="Building">${sec.schoolName()}</td>
                                        <td data-label="Role">${sec.teacherRole()}</td>
                                        <td class="b3c-table-wide__actions" data-label="Quick links">
                                            <a class="app-button app-button--text" href="/scheduling/sections/${sec.sectionId()}">Section</a>
                                            @if (canClassAttendance)
                                                <a class="app-button app-button--text" href="/attendance/sections/${sec.sectionId()}">Class attendance</a>
                                            @endif
                                            @if (canGradebook)
                                                <a class="app-button app-button--text" href="/gradebook/sections/${sec.sectionId()}">Gradebook</a>
                                            @endif
                                        </td>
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
