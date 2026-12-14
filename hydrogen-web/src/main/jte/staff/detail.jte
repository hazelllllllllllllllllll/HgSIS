@import org.hydrogen.web.staff.StaffPageModels.StaffDetailPage
@param StaffDetailPage page
@template.layout.b3c_shell(
    pageTitle = "Staff Profile",
    districtName = page.districtName(),
    schoolName = page.primarySchoolName(),
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Staff",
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
                @if (page.validSixDigitPic())
                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "badge")6-digit PIC verified</span>
                @else
                    <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "error")Missing 6-digit PIC</span>
                @endif
                @if (page.hasExpiringCredential())
                    <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")Credential renewal attention</span>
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
    main = @`
        <link rel="stylesheet" href="/css/staff_admin.css">
        <div class="stf-page">
            @if (page.error() != null)
                <div class="stf-banner stf-banner--danger" role="alert">
                    <div>
                        <p class="stf-banner__title">Changes could not be saved</p>
                        <p class="stf-banner__text">${page.error()}</p>
                    </div>
                </div>
            @elseif (page.notice() != null)
                <div class="stf-banner stf-banner--ok" role="status">
                    <div>
                        <p class="stf-banner__title">${page.notice()}</p>
                    </div>
                </div>
            @elseif (!page.endorsementGaps().isEmpty())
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
                        <table class="b3c-table-wide stf-stack">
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
                                    <tr>
                                        <th scope="row" data-label="Certificate number"><code class="app-code b3c-num">${c.credentialNumber()}</code></th>
                                        <td data-label="Certificate type">${c.credentialTypeLabel()}</td>
                                        <td data-label="Endorsements"><code class="app-code">${c.endorsementsLabel()}</code></td>
                                        <td class="b3c-num" data-label="Issued">${c.issuedOnText()}</td>
                                        <td class="b3c-num" data-label="Expires">
                                            ${c.expiresOnText()}
                                            @if (!c.expiryChipText().isEmpty())
                                                <span class="${c.expiryChipClass()}">@template.layout.icon(name = c.expiryChipIcon())${c.expiryChipText()}</span>
                                            @endif
                                        </td>
                                        <td data-label="Status">${c.statusLabel()}</td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            @if (page.canManageStaff())
                                                <a class="app-button app-button--text" href="/district/staff/${page.userId()}?editCredentialId=${c.id()}#stf-cred-form">Edit</a>
                                                @if ("active".equals(c.status()))
                                                    <form method="post" action="/district/staff/${page.userId()}/credentials/${c.id()}/deactivate" class="stf-inline-form">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--danger">Deactivate</button>
                                                    </form>
                                                @endif
                                            @else
                                                <span class="b3c-quiet">Read only</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (page.canManageStaff())
                <section class="b3c-box" id="stf-cred-form" aria-labelledby="stf-cred-form-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="stf-cred-form-title">${page.editingCredential() != null ? "Update credential" : "Add MDE credential or permit"}</h2>
                        <span class="b3c-box__meta">Comma-separated MDE endorsement codes (e.g., BX, EX, ZG)</span>
                    </div>
                    <form method="post" action="/district/staff/${page.userId()}/credentials" class="stf-form-grid">
                        @template.layout.csrf()
                        @if (page.editingCredential() != null)
                            <input type="hidden" name="credentialId" value="${page.editingCredential().id()}">
                        @endif
                        <div class="app-field">
                            <label class="app-field__label" for="stf-c-num">Certificate number</label>
                            <input class="app-field__input app-code" id="stf-c-num" name="credentialNumber" type="text" required
                                   maxlength="64" value="${page.editingCredential() != null ? page.editingCredential().credentialNumber() : ""}">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-c-type">Certificate or permit type</label>
                            <select class="app-field__select" id="stf-c-type" name="credentialType" required>
                                <option value="standard_teaching" selected="${page.editingCredential() != null && "standard_teaching".equals(page.editingCredential().credentialType())}">Standard Teaching</option>
                                <option value="professional_teaching" selected="${page.editingCredential() != null && "professional_teaching".equals(page.editingCredential().credentialType())}">Professional Teaching</option>
                                <option value="advanced_professional" selected="${page.editingCredential() != null && "advanced_professional".equals(page.editingCredential().credentialType())}">Advanced Professional</option>
                                <option value="interim" selected="${page.editingCredential() != null && "interim".equals(page.editingCredential().credentialType())}">Interim Teaching</option>
                                <option value="daily_permit" selected="${page.editingCredential() != null && "daily_permit".equals(page.editingCredential().credentialType())}">Daily Substitute Permit</option>
                                <option value="full_year_permit" selected="${page.editingCredential() != null && "full_year_permit".equals(page.editingCredential().credentialType())}">Full-Year Permit</option>
                                <option value="expert_in_residence" selected="${page.editingCredential() != null && "expert_in_residence".equals(page.editingCredential().credentialType())}">Expert in Residence</option>
                                <option value="school_counselor" selected="${page.editingCredential() != null && "school_counselor".equals(page.editingCredential().credentialType())}">School Counselor</option>
                                <option value="administrator" selected="${page.editingCredential() != null && "administrator".equals(page.editingCredential().credentialType())}">Administrator</option>
                                <option value="related_service" selected="${page.editingCredential() != null && "related_service".equals(page.editingCredential().credentialType())}">Related Service</option>
                                <option value="other" selected="${page.editingCredential() != null && "other".equals(page.editingCredential().credentialType())}">Other</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-c-end">Endorsement codes</label>
                            <input class="app-field__input app-code" id="stf-c-end" name="endorsements" type="text"
                                   placeholder="EX, DX, ZG" value="${page.editingCredential() != null ? page.editingCredential().endorsementsCsv() : ""}">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-c-status">Status</label>
                            <select class="app-field__select" id="stf-c-status" name="status">
                                <option value="active" selected="${page.editingCredential() == null || "active".equals(page.editingCredential().status())}">Active</option>
                                <option value="pending_renewal" selected="${page.editingCredential() != null && "pending_renewal".equals(page.editingCredential().status())}">Pending renewal</option>
                                <option value="expired" selected="${page.editingCredential() != null && "expired".equals(page.editingCredential().status())}">Expired</option>
                                <option value="revoked" selected="${page.editingCredential() != null && "revoked".equals(page.editingCredential().status())}">Revoked</option>
                                <option value="inactive" selected="${page.editingCredential() != null && "inactive".equals(page.editingCredential().status())}">Inactive</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-c-issued">Issue date</label>
                            <input class="app-field__input" id="stf-c-issued" name="issuedOn" type="date"
                                   value="${page.editingCredential() != null && !"—".equals(page.editingCredential().issuedOnText()) ? page.editingCredential().issuedOnText() : ""}">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stf-c-expires">Expiration date</label>
                            <input class="app-field__input" id="stf-c-expires" name="expiresOn" type="date"
                                   value="${page.editingCredential() != null && !"No expiry".equals(page.editingCredential().expiresOnText()) ? page.editingCredential().expiresOnText() : ""}">
                        </div>
                        <div class="app-field stf-form-grid__full">
                            <label class="app-field__label" for="stf-c-notes">Notes</label>
                            <input class="app-field__input" id="stf-c-notes" name="notes" type="text" maxlength="500"
                                   value="${page.editingCredential() != null ? page.editingCredential().notes() : ""}">
                        </div>
                        <div class="stf-form-actions">
                            @if (page.editingCredential() != null)
                                <a class="app-button app-button--standard" href="/district/staff/${page.userId()}#stf-credentials">Cancel edit</a>
                            @endif
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Save credential</button>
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
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Active teaching sections">
                        <table class="b3c-table-wide stf-stack">
                            <caption class="b3c-sr-only">Active classroom sections taught by this staff member</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Course</th>
                                    <th scope="col">Section</th>
                                    <th scope="col">Building</th>
                                    <th scope="col">Role</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var sec : page.activeSections())
                                    <tr>
                                        <th scope="row" data-label="Course"><code class="app-code">${sec.courseCode()}</code> · ${sec.courseTitle()}</th>
                                        <td class="b3c-num" data-label="Section">${sec.sectionNumber()}</td>
                                        <td data-label="Building">${sec.schoolName()}</td>
                                        <td data-label="Role">${sec.teacherRole()}</td>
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
