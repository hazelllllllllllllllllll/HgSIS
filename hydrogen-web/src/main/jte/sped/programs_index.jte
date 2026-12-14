@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.ProgramEnrollmentDashboard
@import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StudentProgramEnrollment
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
            canViewStability = canViewStability
        )
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/sped.css">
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
                        <table class="b3c-table-wide sped-stack">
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
                                            : ("section_31a".equalsIgnoreCase(e.programCode()) ? "fact_check" : "groups"));}
                                    <tr>
                                        <td class="admin-list__name" data-label="Student">
                                            <span data-pii-blur>${e.studentDisplayName()}</span>
                                            <span class="sped-subline"><span class="b3c-num" data-pii-blur>${e.studentSisId()}</span> · Grade <span class="b3c-num">${e.gradeLevel() != null ? e.gradeLevel() : "—"}</span> · ${e.schoolName()}</span>
                                        </td>
                                        <td data-label="Program">
                                            <span class="b3c-chip ${progChip}">@template.layout.icon(name = progIcon)${e.programLabel()}</span>
                                            <span class="sped-subline">${e.schoolYearName()}</span>
                                        </td>
                                        <td data-label="Area / focus">
                                            <span data-pii-blur>${e.areaOrFocus() != null && !e.areaOrFocus().isBlank() ? e.areaOrFocus() : "—"}</span>
                                        </td>
                                        <td data-label="Status">
                                            @if ("active".equalsIgnoreCase(e.status()))
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                                            @elseif ("monitoring".equalsIgnoreCase(e.status()))
                                                <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "schedule")Monitoring</span>
                                            @else
                                                <span class="b3c-chip">Exited</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num" data-label="Identified / exited">
                                            ${e.identifiedOn() != null ? e.identifiedOn().toString() : "—"}
                                            @if (e.exitedOn() != null)
                                                <span class="sped-subline b3c-num">Exited ${e.exitedOn().toString()}</span>
                                            @endif
                                        </td>
                                        <td data-label="Coordinator">${e.coordinatorName() != null ? e.coordinatorName() : "Unassigned"}</td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <a class="app-button app-button--text" href="/special-programs/programs?editEnrollmentId=${e.id()}#program-edit-form">@template.layout.icon(name = "edit")Edit</a>
                                            @if (e.isActive())
                                                <form method="post" action="/students/${e.studentId()}/special-programs/enrollments/${e.id()}/exit" class="sped-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "close")Exit</button>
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

            @if (giftedTitleIEnabled)
                <div class="b3c-cols">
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

                    @if (editingEnrollment != null)
                        <section id="program-edit-form" class="b3c-box" aria-labelledby="prog-edit-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="prog-edit-title">Update or exit enrollment</h2>
                                <span class="b3c-box__meta">${editingEnrollment.programLabel()}</span>
                            </div>
                            <p class="b3c-note">
                                <strong data-pii-blur>${editingEnrollment.studentDisplayName()}</strong> · SIS <span class="b3c-num" data-pii-blur>${editingEnrollment.studentSisId()}</span> · ${editingEnrollment.schoolName()} · ${editingEnrollment.schoolYearName()}
                            </p>
                            <form method="post" action="/students/${editingEnrollment.studentId()}/special-programs/enrollments/${editingEnrollment.id()}">
                                @template.layout.csrf()
                                <div class="sped-form-grid">
                                    <div class="app-field">
                                        <label class="app-field__label" for="edit-status">Status</label>
                                        <select id="edit-status" class="app-field__select" name="status" required>
                                            <option value="active" selected="${"active".equalsIgnoreCase(editingEnrollment.status())}">Active</option>
                                            <option value="monitoring" selected="${"monitoring".equalsIgnoreCase(editingEnrollment.status())}">Monitoring</option>
                                            <option value="exited" selected="${"exited".equalsIgnoreCase(editingEnrollment.status())}">Exited</option>
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="edit-exited-on">Exited date</label>
                                        <input id="edit-exited-on" class="app-field__input b3c-num" type="date" name="exitedOn" value="${editingEnrollment.exitedOn() != null ? editingEnrollment.exitedOn().toString() : ""}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="edit-focus">Area or focus</label>
                                        <input id="edit-focus" class="app-field__input" type="text" name="areaOrFocus" maxlength="120" value="${editingEnrollment.areaOrFocus() != null ? editingEnrollment.areaOrFocus() : ""}" data-pii-blur>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="edit-coord">Coordinator</label>
                                        <select id="edit-coord" class="app-field__select" name="coordinatorUserId">
                                            <option value="">Keep current coordinator</option>
                                            @for (var staff : staffOptions)
                                                <option value="${staff.id()}" selected="${editingEnrollment.coordinatorUserId() != null && editingEnrollment.coordinatorUserId().longValue() == staff.id()}">${staff.displayName()}</option>
                                            @endfor
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="edit-plan-id">Linked support plan ID</label>
                                        <input id="edit-plan-id" class="app-field__input b3c-num" type="number" min="1" step="1" name="linkedSupportPlanId" value="${editingEnrollment.linkedSupportPlanId() != null ? editingEnrollment.linkedSupportPlanId().toString() : ""}">
                                    </div>
                                    <div class="app-field sped-form-grid__full">
                                        <label class="app-field__label" for="edit-summary-json">Summary JSON</label>
                                        <textarea id="edit-summary-json" class="app-field__input app-field__input--multiline" name="summaryJson" rows="3" data-pii-blur>@if (editingEnrollment.summaryJson() != null)${editingEnrollment.summaryJson()}@else{}@endif</textarea>
                                    </div>
                                </div>
                                <div class="sped-actions-row">
                                    <a class="app-button app-button--standard" href="/special-programs/programs">Cancel</a>
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save enrollment</button>
                                </div>
                            </form>
                        </section>
                    @endif
                </div>
            @endif
        </div>
    `
)
