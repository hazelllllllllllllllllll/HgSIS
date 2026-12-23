@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StabilityCaseSummary
@import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StabilityLiaisonDashboard
@import org.hydrogen.web.sped.SpedLabels
@import org.hydrogen.web.sped.SpedWeb.SchoolOption
@import org.hydrogen.web.sped.SpedWeb.SchoolYearOption
@import org.hydrogen.web.sped.SpedWeb.StaffOption
@import org.hydrogen.web.sped.SpedWeb.StudentOption
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param StabilityLiaisonDashboard dashboard
@param List<StabilityCaseSummary> cases
@param boolean canCreateCases = false
@param boolean showMcKinneyVentoFilter = false
@param boolean showFosterCareFilter = false
@param List<SchoolYearOption> schoolYears = List.of()
@param long currentSchoolYearId = 0L
@param Long schoolYearIdFilter = null
@param String programTypeFilter = "all"
@param String statusFilter = "all"
@param List<StudentOption> students = List.of()
@param List<SchoolOption> schools = List.of()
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
@param boolean canViewPrograms = false
@param boolean canViewStability = true
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = false
@param boolean canManageSettings = false
<%-- Tier-3B Sealed McKinney-Vento & Foster Care Liaison Console (metadata-only index; zero decrypted narratives). --%>
@template.layout.b3c_shell(
    pageTitle = "Stability Liaison · Sealed Compartment",
    districtName = districtName,
    schoolName = "Tier-3B Liaison Compartment",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Stability Liaison",
    heading = "McKinney-Vento and Foster Care liaison console",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${dashboard.activeCases()}</b> active sealed case(s)</span>`,
    headerActions = @`
        @if (canCreateCases)
            <a class="app-button app-button--main" href="#stability-create-form">@template.layout.icon(name = "lock")Open sealed case</a>
        @endif
    `,
    pivots = @`
        @template.sped.pivots(
            current = "stability",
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
            <div class="sped-banner sped-banner--teal" role="region" aria-label="Tier-3B confidentiality boundary">
                <div>
                    <p class="sped-banner__title">@template.layout.icon(name = "lock")Tier-3B Sealed Liaison Compartment · Logged Access · AES-256-GCM Encrypted</p>
                    <p class="sped-banner__text">Seen by: designated McKinney-Vento or Foster Care liaisons and explicit time-limited case grantees only. Isolated from Tier-3A clinical notes, general Special Education, grades, and Ask AI. This list shows metadata only; opening a case decrypts its narrative and writes a FERPA access log entry.</p>
                </div>
            </div>

            @if (notice != null && !notice.isBlank())
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <dl class="b3c-figures" aria-label="Sealed stability caseload summary">
                <div>
                    <dt>Active sealed cases</dt>
                    <dd class="b3c-num">${dashboard.activeCases()} <small class="b3c-num">${dashboard.endedCases()} ended</small></dd>
                </div>
                <div>
                    <dt>McKinney-Vento Homeless</dt>
                    <dd class="b3c-num">${dashboard.mckinneyVentoActiveCount()}</dd>
                </div>
                <div class="sped-fig--ok">
                    <dt>Foster Care</dt>
                    <dd class="b3c-num">${dashboard.fosterCareActiveCount()}</dd>
                </div>
                <div class="${dashboard.unaccompaniedYouthCount() > 0 ? "sped-fig--warn" : ""}">
                    <dt>Unaccompanied / transport</dt>
                    <dd class="b3c-num">${dashboard.unaccompaniedYouthCount()} / ${dashboard.transportLinkedCount()} <small class="b3c-num">unaccompanied · transport</small></dd>
                </div>
            </dl>

            <form method="get" action="/special-programs/stability" class="b3c-filter" role="search" aria-label="Filter sealed stability cases">
                <div class="app-field">
                    <label class="app-field__label" for="stab-year-filter">School year</label>
                    <select id="stab-year-filter" class="app-field__select" name="schoolYearId">
                        <option value="">All school years</option>
                        @for (var sy : schoolYears)
                            <option value="${sy.id()}" selected="${schoolYearIdFilter != null && schoolYearIdFilter.longValue() == sy.id()}">${sy.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="stab-prog-filter">Program</label>
                    <select id="stab-prog-filter" class="app-field__select" name="programType">
                        <option value="all" selected="${"all".equalsIgnoreCase(programTypeFilter)}">All visible programs</option>
                        @if (showMcKinneyVentoFilter)
                            <option value="mckinney_vento" selected="${"mckinney_vento".equalsIgnoreCase(programTypeFilter)}">McKinney-Vento Homeless</option>
                        @endif
                        @if (showFosterCareFilter)
                            <option value="foster_care" selected="${"foster_care".equalsIgnoreCase(programTypeFilter)}">Foster Care</option>
                        @endif
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="stab-status-filter">Status</label>
                    <select id="stab-status-filter" class="app-field__select" name="status">
                        <option value="all" selected="${"all".equalsIgnoreCase(statusFilter)}">All statuses</option>
                        <option value="active" selected="${"active".equalsIgnoreCase(statusFilter)}">Active</option>
                        <option value="ended" selected="${"ended".equalsIgnoreCase(statusFilter)}">Ended</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--text" href="/special-programs/stability">Reset</a>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="stab-cases-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stab-cases-title">Sealed stability cases (metadata only)</h2>
                    <span class="b3c-box__meta b3c-num">${cases.size()} case(s)</span>
                </div>
                @if (cases.isEmpty())
                    <p class="b3c-box__empty">No sealed stability cases match the current filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="stab-cases-title">
                        <table class="b3c-table-wide sped-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Metadata-only Tier-3B sealed stability cases</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Program &amp; residence</th>
                                    <th scope="col">School of origin</th>
                                    <th scope="col">Coordination flags</th>
                                    <th scope="col">Status &amp; vault</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var c : cases)
                                    <tr>
                                        <td class="admin-list__name" data-label="Student">
                                            <a href="/students/${c.studentId()}/special-programs/stability/${c.id()}"><span data-pii-blur>${c.studentDisplayName()}</span></a>
                                            <span class="sped-subline"><span class="b3c-num" data-pii-blur>${c.studentSisId()}</span> · Grade <span class="b3c-num">${c.gradeLevel() != null ? c.gradeLevel() : "—"}</span></span>
                                        </td>
                                        <td data-label="Program &amp; residence">
                                            <span class="b3c-chip b3c-chip--plan">${SpedLabels.programType(c.programType())}</span>
                                            @if (c.unaccompaniedYouth())
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "flag")Unaccompanied</span>
                                            @endif
                                            <span class="sped-subline"><span data-pii-blur>${c.nighttimeResidenceLabel() != null && !c.nighttimeResidenceLabel().isBlank() ? c.nighttimeResidenceLabel() : "Residence not set"}</span></span>
                                        </td>
                                        <td data-label="School of origin">
                                            ${c.schoolOfOriginName()}
                                            <span class="sped-subline b3c-num">Best-interest: ${c.bestInterestDeterminedOn() != null ? c.bestInterestDeterminedOn().toString() : "Pending"}</span>
                                        </td>
                                        <td data-label="Coordination flags">
                                            @if (c.linkedTransportArrangementId() != null)
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "route")Transport linked</span>
                                            @else
                                                <span class="b3c-chip">No transport link</span>
                                            @endif
                                            @if (c.isActive())
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "shopping_bag")Direct meal eligible</span>
                                            @endif
                                        </td>
                                        <td data-label="Status &amp; vault">
                                            @if (c.isActive())
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                                            @else
                                                <span class="b3c-chip">Ended</span>
                                            @endif
                                            <span class="sped-subline">${c.hasEncryptedNotes() ? "Encrypted narrative sealed (" + (c.kekVersion() != null ? c.kekVersion() : "v1") + ")" : "Metadata only"}</span>
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <a class="tier-open" href="/students/${c.studentId()}/special-programs/stability/${c.id()}">@template.layout.icon(name = "lock")Open &amp; decrypt</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (canCreateCases)
                <section id="stability-create-form" class="b3c-box" aria-labelledby="stab-create-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="stab-create-title">Open sealed stability case</h2>
                        <span class="b3c-box__meta">Tier-3B AES-256-GCM encrypted at rest</span>
                    </div>
                    <p class="b3c-note">Liaison narratives are encrypted in JVM memory with AES-256-GCM before storage; SQL Server audit triggers record SHA-256 hashes only.</p>
                    <form method="post" action="/special-programs/stability/intake">
                        @template.layout.csrf()
                        <div class="sped-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="stab-student">Student</label>
                                <select id="stab-student" class="app-field__select" name="studentId" required>
                                    <option value="">Select student</option>
                                    @for (var st : students)
                                        <option value="${st.id()}">${st.displayName()} (${st.sisId()}) · ${st.schoolName()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="stab-program-type">Program type</label>
                                <select id="stab-program-type" class="app-field__select" name="programType" required>
                                    @if (dashboard.canManageMcKinneyVento())
                                        <option value="mckinney_vento">McKinney-Vento Homeless</option>
                                    @endif
                                    @if (dashboard.canManageFosterCare())
                                        <option value="foster_care">Foster Care</option>
                                    @endif
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="stab-school-year">School year</label>
                                <select id="stab-school-year" class="app-field__select" name="schoolYearId">
                                    @for (var sy : schoolYears)
                                        <option value="${sy.id()}" selected="${sy.id() == currentSchoolYearId}">${sy.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="stab-identified-on">Identified date</label>
                                <input id="stab-identified-on" class="app-field__input b3c-num" type="date" name="identifiedOn" value="${today}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="stab-residence">Nighttime residence</label>
                                <select id="stab-residence" class="app-field__select" name="nighttimeResidenceCode">
                                    <option value="">Not recorded</option>
                                    <option value="doubled_up">Doubled-Up Housing</option>
                                    <option value="shelter_transitional">Shelter / Transitional Housing</option>
                                    <option value="hotel_motel">Hotel / Motel</option>
                                    <option value="unsheltered">Unsheltered</option>
                                    <option value="foster_home">Foster Home</option>
                                    <option value="group_home">Group Home</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="stab-origin-school">School of origin</label>
                                <select id="stab-origin-school" class="app-field__select" name="schoolOfOriginId">
                                    <option value="">Default to student home school</option>
                                    @for (var sch : schools)
                                        <option value="${sch.id()}">${sch.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="stab-best-interest">Best-interest determination date</label>
                                <input id="stab-best-interest" class="app-field__input b3c-num" type="date" name="bestInterestDeterminedOn">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="stab-transport-id">Linked confidential transport arrangement ID</label>
                                <input id="stab-transport-id" class="app-field__input b3c-num" type="number" min="1" step="1" name="linkedTransportArrangementId">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="stab-liaison-user">Assigned liaison</label>
                                <select id="stab-liaison-user" class="app-field__select" name="liaisonUserId">
                                    @for (var staff : staffOptions)
                                        <option value="${staff.id()}" selected="${staff.id() == actorUserId}">${staff.displayName()}</option>
                                    @endfor
                                </select>
                            </div>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="unaccompaniedYouth" value="true">
                                <span>Unaccompanied youth</span>
                            </label>
                            <div class="app-field sped-form-grid__full">
                                <label class="app-field__label" for="stab-notes">Confidential liaison narrative (encrypted at rest)</label>
                                <textarea id="stab-notes" class="app-field__input app-field__input--multiline" name="notesPlaintext" rows="4" data-pii-blur></textarea>
                            </div>
                        </div>
                        <div class="sped-actions-row">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "lock")Encrypt &amp; save case</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
