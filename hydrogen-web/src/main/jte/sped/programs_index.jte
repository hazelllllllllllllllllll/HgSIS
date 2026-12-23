@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.ProgramEnrollmentDashboard
@import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StudentProgramEnrollment
@import org.hydrogen.web.sped.SpedLabels
@import org.hydrogen.web.sped.SpedWeb.SchoolOption
@import org.hydrogen.web.sped.SpedWeb.SchoolYearOption
@import org.hydrogen.web.sped.SpedWeb.StaffOption
@import org.hydrogen.web.sped.SpedWeb.StudentOption
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param boolean giftedTitleIEnabled = true
@param ProgramEnrollmentDashboard dashboard
@param StudentProgramEnrollment editingEnrollment = null
@param List<SchoolYearOption> schoolYears = List.of()
@param long currentSchoolYearId = 0L
@param List<SchoolOption> schools = List.of()
@param boolean showSchoolFilter = false
@param Long schoolYearIdFilter = null
@param Long schoolIdFilter = null
@param String programCodeFilter = "all"
@param String statusFilter = "all"
@param List<StudentOption> students = List.of()
@param List<StaffOption> staffOptions = List.of()
@param long actorUserId = 0L
@param String today = ""
@param String notice = null
@param boolean canViewCaseload = false
@param boolean canViewCompliance = false
@param boolean canViewReferrals = false
@param boolean canViewMdr = false
@param boolean canViewServices = false
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
@param boolean canViewEl = false
@param boolean canViewPrograms = true
@param boolean canViewStability = false
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = false
@param boolean canManageSettings = false
<%-- Gifted & Talented ALP, Title I Targeted/Schoolwide, Section 31a At-Risk, and Migrant Education enrollments. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Programs · Gifted, Title I & Supplemental Programs",
    districtName = districtName,
    schoolName = "Special Programs",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    heading = "Gifted, Title I, and supplemental programs",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${dashboard.totalEnrollments()}</b> enrollment(s) · <b class="b3c-num">${dashboard.activeCount()}</b> active</span>`,
    headerActions = @`
        <a class="app-button app-button--main" href="#program-enroll-form">@template.layout.icon(name = "add")Enroll student</a>
    `,
    pivots = @`
        @template.sped.pivots(
            current = "programs",
            canViewCaseload = canViewCaseload,
            canViewCompliance = canViewCompliance,
            canViewReferrals = canViewReferrals,
            canViewMdr = canViewMdr,
            canViewServices = canViewServices,
            canViewProgress = canViewProgress,
            canViewMedicaid = canViewMedicaid,
            canViewEl = canViewEl,
            canViewPrograms = canViewPrograms,
            canViewStability = canViewStability,
            canViewMyReceipts = canViewMyReceipts,
            canViewReceiptAudit = canViewReceiptAudit,
            canManageSettings = canManageSettings
        )
    `,
    extraCss = "/css/students.css,/css/sped.css",
    main = @`
        <div class="tier-page">
            @if (notice != null && !notice.isBlank())
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            @if (!giftedTitleIEnabled)
                <div class="sped-banner sped-banner--warn" role="status">
                    <div>
                        <p class="sped-banner__title">Gifted and Title I tracking is disabled</p>
                        <p class="sped-banner__text">Gifted and Title I program tracking is disabled in Special Programs settings.</p>
                    </div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Special program enrollments summary">
                <div>
                    <dt>Active enrollments</dt>
                    <dd class="b3c-num">${dashboard.activeCount()} <small class="b3c-num">${dashboard.monitoringCount()} monitoring · ${dashboard.exitedCount()} exited</small></dd>
                </div>
                <div class="sped-fig--ok">
                    <dt>Gifted &amp; Talented (ALP)</dt>
                    <dd class="b3c-num">${dashboard.giftedAlpCount()}</dd>
                </div>
                <div>
                    <dt>Title I (Targeted &amp; Schoolwide)</dt>
                    <dd class="b3c-num">${dashboard.titleICount()}</dd>
                </div>
                <div class="${dashboard.section31aCount() + dashboard.migrantEdCount() > 0 ? "sped-fig--warn" : ""}">
                    <dt>Section 31a &amp; Migrant Ed</dt>
                    <dd class="b3c-num">${dashboard.section31aCount() + dashboard.migrantEdCount()} <small class="b3c-num">${dashboard.section31aCount()} Sec 31a · ${dashboard.migrantEdCount()} Migrant</small></dd>
                </div>
            </dl>

            <form method="get" action="/special-programs/programs" class="b3c-filter" role="search" aria-label="Filter special program enrollments">
                <div class="app-field">
                    <label class="app-field__label" for="prog-year-filter">School year</label>
                    <select id="prog-year-filter" class="app-field__select" name="schoolYearId">
                        <option value="">All school years</option>
                        @for (var sy : schoolYears)
                            <option value="${sy.id()}" selected="${schoolYearIdFilter != null && schoolYearIdFilter.longValue() == sy.id()}">${sy.name()}</option>
                        @endfor
                    </select>
                </div>
                @if (showSchoolFilter)
                    <div class="app-field">
                        <label class="app-field__label" for="prog-school-filter">School</label>
                        <select id="prog-school-filter" class="app-field__select" name="schoolId">
                            <option value="">All schools</option>
                            @for (var sch : schools)
                                <option value="${sch.id()}" selected="${schoolIdFilter != null && schoolIdFilter.longValue() == sch.id()}">${sch.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <div class="app-field">
                    <label class="app-field__label" for="prog-code-filter">Program</label>
                    <select id="prog-code-filter" class="app-field__select" name="programCode">
                        <option value="all" selected="${"all".equalsIgnoreCase(programCodeFilter)}">All programs</option>
                        <option value="gifted_alp" selected="${"gifted_alp".equalsIgnoreCase(programCodeFilter)}">Gifted &amp; Talented (ALP)</option>
                        <option value="title_i_targeted" selected="${"title_i_targeted".equalsIgnoreCase(programCodeFilter)}">Title I Targeted Assistance</option>
                        <option value="title_i_schoolwide" selected="${"title_i_schoolwide".equalsIgnoreCase(programCodeFilter)}">Title I Schoolwide</option>
                        <option value="section_31a" selected="${"section_31a".equalsIgnoreCase(programCodeFilter)}">Section 31a At-Risk</option>
                        <option value="migrant_ed" selected="${"migrant_ed".equalsIgnoreCase(programCodeFilter)}">Migrant Education</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="prog-status-filter">Status</label>
                    <select id="prog-status-filter" class="app-field__select" name="status">
                        <option value="all" selected="${"all".equalsIgnoreCase(statusFilter)}">All statuses</option>
                        <option value="active" selected="${"active".equalsIgnoreCase(statusFilter)}">Active</option>
                        <option value="monitoring" selected="${"monitoring".equalsIgnoreCase(statusFilter)}">Monitoring</option>
                        <option value="exited" selected="${"exited".equalsIgnoreCase(statusFilter)}">Exited</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--text" href="/special-programs/programs">Reset</a>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="prog-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="prog-table-title">Special program enrollments</h2>
                    <span class="b3c-box__meta b3c-num">${dashboard.enrollments().size()} enrollment(s)</span>
                </div>
                @if (dashboard.enrollments().isEmpty())
                    <p class="b3c-box__empty">No special program enrollments match the current filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="prog-table-title">
                        <table class="b3c-table-wide sped-stack b3c-table--paired" data-no-row-select>
                            <caption class="b3c-sr-only">Gifted ALP, Title I, Section 31a, and Migrant Education enrollments</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Program</th>
                                    <th scope="col">Area / focus</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Identified / exited</th>
                                    <th scope="col">Coordinator</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var e : dashboard.enrollments())
                                    !{String progChip = "gifted_alp".equalsIgnoreCase(e.programCode()) ? "b3c-chip--plan"
                                            : ("title_i_targeted".equalsIgnoreCase(e.programCode()) || "title_i_schoolwide".equalsIgnoreCase(e.programCode()) ? "b3c-chip--info"
                                            : ("section_31a".equalsIgnoreCase(e.programCode()) ? "b3c-chip--warn" : ""));
                                      String progIcon = "gifted_alp".equalsIgnoreCase(e.programCode()) ? "auto_awesome"
                                            : ("title_i_targeted".equalsIgnoreCase(e.programCode()) || "title_i_schoolwide".equalsIgnoreCase(e.programCode()) ? "school"
                                            : ("section_31a".equalsIgnoreCase(e.programCode()) ? "fact_check" : "groups"));
                                      boolean isEditing = editingEnrollment != null && editingEnrollment.id() == e.id();
                                      String rowKey = "prog-" + e.id();
                                      String formId = "prog-edit-form-" + e.id();}
                                    <tr id="prog-row-${e.id()}" class="b3c-inline-row${isEditing ? " is-inline-editing" : ""}" data-inline-row="${rowKey}">
                                        <td class="admin-list__name" data-label="Student">
                                            <span data-pii-blur>${e.studentDisplayName()}</span>
                                            <span class="sped-subline"><span class="b3c-num" data-pii-blur>${e.studentSisId()}</span> · Grade <span class="b3c-num">${e.gradeLevel() != null ? e.gradeLevel() : "—"}</span> · ${e.schoolName()}</span>
                                        </td>
                                        <td data-label="Program">
                                            <span class="b3c-chip ${progChip}">@template.layout.icon(name = progIcon)${SpedLabels.programType(e.programCode())}</span>
                                            <span class="sped-subline">${e.schoolYearName()}</span>
                                        </td>
                                        <td data-label="Area / focus">
                                            <span data-inline-view data-pii-blur>${e.areaOrFocus() != null && !e.areaOrFocus().isBlank() ? e.areaOrFocus() : "—"}</span>
                                            <label class="b3c-sr-only" for="pe-focus-${e.id()}">Area or focus</label>
                                            <input id="pe-focus-${e.id()}" class="b3c-inline-input b3c-inline-input--wide" type="text" name="areaOrFocus" maxlength="120" value="${e.areaOrFocus() != null ? e.areaOrFocus() : ""}" placeholder="Area or instructional focus" form="${formId}" data-inline-field data-pii-blur>
                                        </td>
                                        <td data-label="Status">
                                            <span data-inline-view>
                                                @if ("active".equalsIgnoreCase(e.status()))
                                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")${SpedLabels.planStatus(e.status())}</span>
                                                @elseif ("monitoring".equalsIgnoreCase(e.status()))
                                                    <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "schedule")${SpedLabels.planStatus(e.status())}</span>
                                                @else
                                                    <span class="b3c-chip">${SpedLabels.planStatus(e.status())}</span>
                                                @endif
                                            </span>
                                            <label class="b3c-sr-only" for="pe-status-${e.id()}">Status</label>
                                            <select id="pe-status-${e.id()}" class="b3c-inline-select" name="status" form="${formId}" data-inline-field required>
                                                <option value="active" selected="${"active".equalsIgnoreCase(e.status())}">Active</option>
                                                <option value="monitoring" selected="${"monitoring".equalsIgnoreCase(e.status())}">Monitoring</option>
                                                <option value="exited" selected="${"exited".equalsIgnoreCase(e.status())}">Exited</option>
                                            </select>
                                        </td>
                                        <td class="b3c-num" data-label="Identified / exited">
                                            <span data-inline-view>
                                                ${e.identifiedOn() != null ? e.identifiedOn().toString() : "—"}
                                                @if (e.exitedOn() != null)
                                                    <span class="sped-subline b3c-num">Exited ${e.exitedOn().toString()}</span>
                                                @endif
                                            </span>
                                            <div class="b3c-inline-cell-stack" data-inline-field>
                                                <span class="sped-subline b3c-num">ID: ${e.identifiedOn() != null ? e.identifiedOn().toString() : "—"}</span>
                                                <label class="b3c-sr-only" for="pe-exited-${e.id()}">Exited date</label>
                                                <input id="pe-exited-${e.id()}" class="b3c-inline-input b3c-inline-input--date b3c-num" type="date" name="exitedOn" value="${e.exitedOn() != null ? e.exitedOn().toString() : ""}" form="${formId}" title="Exited date">
                                            </div>
                                        </td>
                                        <td data-label="Coordinator">
                                            <span data-inline-view>${e.coordinatorName() != null ? e.coordinatorName() : "Unassigned"}</span>
                                            <label class="b3c-sr-only" for="pe-coord-${e.id()}">Coordinator</label>
                                            <select id="pe-coord-${e.id()}" class="b3c-inline-select" name="coordinatorUserId" form="${formId}" data-inline-field>
                                                <option value="">Keep current coordinator</option>
                                                @for (var staff : staffOptions)
                                                    <option value="${staff.id()}" selected="${e.coordinatorUserId() != null && e.coordinatorUserId().longValue() == staff.id()}">${staff.displayName()}</option>
                                                @endfor
                                            </select>
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <form id="${formId}" method="post" action="/students/${e.studentId()}/special-programs/enrollments/${e.id()}" class="b3c-inline-form-anchor" data-inline-form="${rowKey}">
                                                @template.layout.csrf()
                                            </form>
                                            <span class="b3c-inline-actions" data-inline-view>
                                                <a class="app-button app-button--text" href="/special-programs/programs?editEnrollmentId=${e.id()}#prog-row-${e.id()}" data-inline-edit-toggle="${rowKey}" aria-expanded="${isEditing ? "true" : "false"}" aria-controls="prog-sub-${e.id()}">@template.layout.icon(name = "edit")Edit</a>
                                                @if (e.isActive())
                                                    <form method="post" action="/students/${e.studentId()}/special-programs/enrollments/${e.id()}/exit" class="sped-inline-form">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "close")Exit</button>
                                                    </form>
                                                @endif
                                            </span>
                                            <span class="b3c-inline-actions" data-inline-field>
                                                <button type="submit" form="${formId}" class="app-button app-button--main b3c-inline-btn">@template.layout.icon(name = "save")Save</button>
                                                <a class="app-button app-button--standard b3c-inline-btn" href="/special-programs/programs" data-inline-edit-cancel="${rowKey}">Cancel</a>
                                            </span>
                                        </td>
                                    </tr>
                                    <tr id="prog-sub-${e.id()}" class="b3c-inline-subrow" data-inline-subrow="${rowKey}" hidden="${!isEditing}">
                                        <td colspan="7">
                                            <div class="b3c-inline-subbar">
                                                <div class="app-field b3c-inline-subbar__narrow">
                                                    <label class="app-field__label" for="pe-plan-${e.id()}">Linked support plan ID</label>
                                                    <input id="pe-plan-${e.id()}" class="app-field__input b3c-num" type="number" min="1" step="1" name="linkedSupportPlanId" value="${e.linkedSupportPlanId() != null ? e.linkedSupportPlanId().toString() : ""}" form="${formId}" placeholder="Optional">
                                                </div>
                                                <div class="app-field b3c-inline-subbar__grow">
                                                    <label class="app-field__label" for="pe-summary-${e.id()}">Summary JSON</label>
                                                    <input id="pe-summary-${e.id()}" class="app-field__input" type="text" name="summaryJson" value="${e.summaryJson() != null ? e.summaryJson() : "{}"}" form="${formId}" data-pii-blur>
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

            @if (giftedTitleIEnabled)
                <section id="program-enroll-form" class="b3c-box" aria-labelledby="prog-enroll-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="prog-enroll-title">Enroll student in special program</h2>
                        <span class="b3c-box__meta">Gifted ALP, Title I, Section 31a, or Migrant Ed</span>
                    </div>
                    <form method="post" action="/special-programs/programs/intake">
                        @template.layout.csrf()
                        <div class="sped-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="enr-student">Student</label>
                                <select id="enr-student" class="app-field__select" name="studentId" required>
                                    <option value="">Select student</option>
                                    @for (var st : students)
                                        <option value="${st.id()}">${st.displayName()} (${st.sisId()}) · ${st.schoolName()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="enr-year">School year</label>
                                <select id="enr-year" class="app-field__select" name="schoolYearId">
                                    @for (var sy : schoolYears)
                                        <option value="${sy.id()}" selected="${sy.id() == currentSchoolYearId}">${sy.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="enr-program">Program</label>
                                <select id="enr-program" class="app-field__select" name="programCode" required>
                                    <option value="gifted_alp">Gifted &amp; Talented (ALP)</option>
                                    <option value="title_i_targeted">Title I Targeted Assistance</option>
                                    <option value="title_i_schoolwide">Title I Schoolwide</option>
                                    <option value="section_31a">Section 31a At-Risk</option>
                                    <option value="migrant_ed">Migrant Education</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="enr-status">Initial status</label>
                                <select id="enr-status" class="app-field__select" name="status" required>
                                    <option value="active">Active</option>
                                    <option value="monitoring">Monitoring</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="enr-identified">Identified date</label>
                                <input id="enr-identified" class="app-field__input b3c-num" type="date" name="identifiedOn" value="${today}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="enr-focus">Area or instructional focus</label>
                                <input id="enr-focus" class="app-field__input" type="text" name="areaOrFocus" maxlength="120" placeholder="e.g. Accelerated Mathematics, Reading Tier 2" data-pii-blur>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="enr-coord">Coordinator</label>
                                <select id="enr-coord" class="app-field__select" name="coordinatorUserId">
                                    <option value="">Default to current user</option>
                                    @for (var staff : staffOptions)
                                        <option value="${staff.id()}" selected="${staff.id() == actorUserId}">${staff.displayName()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="enr-plan-id">Linked support plan ID (optional)</label>
                                <input id="enr-plan-id" class="app-field__input b3c-num" type="number" min="1" step="1" name="linkedSupportPlanId">
                            </div>
                            <div class="app-field sped-form-grid__full">
                                <label class="app-field__label" for="enr-summary-json">Program summary JSON</label>
                                <textarea id="enr-summary-json" class="app-field__input app-field__input--multiline" name="summaryJson" rows="3" data-pii-blur>{}</textarea>
                            </div>
                        </div>
                        <div class="sped-actions-row">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Enroll in program</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
