@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.ElDashboardSummary
@import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StudentElProfile
@import org.hydrogen.web.sped.SpedLabels
@import org.hydrogen.web.sped.SpedWeb.SchoolOption
@import org.hydrogen.web.sped.SpedWeb.StudentOption
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param boolean elEnabled = true
@param ElDashboardSummary summary
@param int overdueAnnualReviewCount = 0
@param int currentWidaYear = 2026
@param StudentElProfile selectedProfile = null
@param StudentOption selectedStudent = null
@param boolean selectedFlepOverdue = false
@param List<SchoolOption> schools = List.of()
@param boolean showSchoolFilter = false
@param Long schoolIdFilter = null
@param String statusFilter = "all"
@param List<StudentOption> students = List.of()
@param String today = ""
@param String notice = null
@param boolean canViewCaseload = false
@param boolean canViewCompliance = false
@param boolean canViewReferrals = false
@param boolean canViewMdr = false
@param boolean canViewServices = false
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
@param boolean canViewEl = true
@param boolean canViewPrograms = false
@param boolean canViewStability = false
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = false
@param boolean canManageSettings = false
<%-- English Learners, WIDA ACCESS exact decimal scores, 4-year FLEP monitoring, and Title III parent notices. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Programs · English Learners & WIDA",
    districtName = districtName,
    schoolName = "English Learners",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    heading = "English learners and WIDA",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${summary.totalProfiles()}</b> profile(s) · <b class="b3c-num">${summary.parentWaivedCount()}</b> parent-waived</span>`,
    headerActions = @`
        <a class="app-button app-button--main" href="#el-profile-form">@template.layout.icon(name = "add")Record EL profile</a>
    `,
    pivots = @`
        @template.sped.pivots(
            current = "el",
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

            @if (!elEnabled)
                <div class="sped-banner sped-banner--warn" role="status">
                    <div>
                        <p class="sped-banner__title">English Learner tracking is disabled</p>
                        <p class="sped-banner__text">Enable EL program tracking in Special Programs settings to manage Home Language Surveys, WIDA ACCESS scores, and Title III notices.</p>
                    </div>
                </div>
            @elseif (summary.missingAnnualNoticeCount() > 0)
                <div class="sped-banner sped-banner--warn" role="status">
                    <div>
                        <p class="sped-banner__title">Annual Title III parent notices pending</p>
                        <p class="sped-banner__text"><span class="b3c-num">${summary.missingAnnualNoticeCount()}</span> active English Learner(s) require an annual Title III notice within the past 365 days.</p>
                    </div>
                    <a class="app-button app-button--standard" href="/special-programs/el?status=active_el">@template.layout.icon(name = "language")Filter active ELs</a>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="English learner caseload summary">
                <div>
                    <dt>Active EL</dt>
                    <dd class="b3c-num">${summary.activeElCount()} <small class="b3c-num">${summary.initialScreeningCount()} screening · ${summary.parentWaivedCount()} waived</small></dd>
                </div>
                <div class="sped-fig--ok">
                    <dt>FLEP Year 1–4 monitoring</dt>
                    <dd class="b3c-num">${summary.flepMonitoringCount()} <small class="b3c-num">${summary.exitedMonitoredCount()} completed</small></dd>
                </div>
                <div class="${overdueAnnualReviewCount > 0 ? "sped-fig--danger" : "sped-fig--ok"}">
                    <dt>Overdue annual review</dt>
                    <dd class="b3c-num">${overdueAnnualReviewCount}</dd>
                </div>
                <div class="${summary.missingAnnualNoticeCount() > 0 ? "sped-fig--warn" : "sped-fig--ok"}">
                    <dt>Pending Title III notice</dt>
                    <dd class="b3c-num">${summary.missingAnnualNoticeCount()}</dd>
                </div>
            </dl>

            <form method="get" action="/special-programs/el" class="b3c-filter" role="search" aria-label="Filter English learner profiles">
                @if (showSchoolFilter)
                    <div class="app-field">
                        <label class="app-field__label" for="el-school-filter">School</label>
                        <select id="el-school-filter" class="app-field__select" name="schoolId">
                            <option value="">All schools</option>
                            @for (var sch : schools)
                                <option value="${sch.id()}" selected="${schoolIdFilter != null && schoolIdFilter.longValue() == sch.id()}">${sch.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <div class="app-field">
                    <label class="app-field__label" for="el-status-filter">EL status</label>
                    <select id="el-status-filter" class="app-field__select" name="status">
                        <option value="all" selected="${"all".equalsIgnoreCase(statusFilter)}">All statuses</option>
                        <option value="initial_screening" selected="${"initial_screening".equalsIgnoreCase(statusFilter)}">Initial screening</option>
                        <option value="active_el" selected="${"active_el".equalsIgnoreCase(statusFilter)}">Active English Learner</option>
                        <option value="flep_monitoring" selected="${"flep_monitoring".equalsIgnoreCase(statusFilter)}">FLEP monitoring (Year 1–4)</option>
                        <option value="exited_monitored" selected="${"exited_monitored".equalsIgnoreCase(statusFilter)}">Reclassified / complete</option>
                        <option value="never_el" selected="${"never_el".equalsIgnoreCase(statusFilter)}">Never EL</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--text" href="/special-programs/el">Reset</a>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="el-caseload-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="el-caseload-title">English learner caseload</h2>
                    <span class="b3c-box__meta b3c-num">${summary.profiles().size()} profile(s)</span>
                </div>
                @if (summary.profiles().isEmpty())
                    <p class="b3c-box__empty">No English Learner profiles match the current filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="el-caseload-title">
                        <table class="b3c-table-wide sped-stack" data-no-row-select>
                            <caption class="b3c-sr-only">English learner, WIDA ACCESS, FLEP monitoring, and Title III notice status</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Languages &amp; HLS</th>
                                    <th scope="col">EL status &amp; FLEP</th>
                                    <th scope="col">WIDA ACCESS</th>
                                    <th scope="col">Title III notice</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var p : summary.profiles())
                                    !{String defaultNoticeLang = ("es".equalsIgnoreCase(p.homeLanguageCode())
                                            || "ar".equalsIgnoreCase(p.homeLanguageCode())
                                            || "bn".equalsIgnoreCase(p.homeLanguageCode()))
                                            ? p.homeLanguageCode().toLowerCase(java.util.Locale.ROOT)
                                            : "en";
                                      String statusChip = "initial_screening".equalsIgnoreCase(p.elStatus()) ? "b3c-chip--info"
                                            : ("active_el".equalsIgnoreCase(p.elStatus()) ? "b3c-chip--plan"
                                            : ("flep_monitoring".equalsIgnoreCase(p.elStatus()) || "exited_monitored".equalsIgnoreCase(p.elStatus()) ? "b3c-chip--ok" : ""));}
                                    <tr>
                                        <td class="admin-list__name" data-label="Student">
                                            <a href="/special-programs/el?studentId=${p.studentId()}#el-workspace"><span data-pii-blur>${p.studentDisplayName()}</span></a>
                                            <span class="sped-subline"><span class="b3c-num" data-pii-blur>${p.studentSisId()}</span> · Grade <span class="b3c-num">${p.gradeLevel() != null ? p.gradeLevel() : "—"}</span> · ${p.schoolName()}</span>
                                        </td>
                                        <td data-label="Languages &amp; HLS">
                                            <span data-pii-blur>Home: ${SpedLabels.languageLabel(p.homeLanguageCode())} · Primary: ${SpedLabels.languageLabel(p.primaryLanguageCode())}</span>
                                            <span class="sped-subline b3c-num">HLS ${p.hlsCompletedOn() != null ? p.hlsCompletedOn().toString() : "Pending"}</span>
                                        </td>
                                        <td data-label="EL status &amp; FLEP">
                                            <span class="b3c-chip ${statusChip}">${SpedLabels.elStatus(p.elStatus())}</span>
                                            @if (p.parentWaivedElServices())
                                                <span class="b3c-chip b3c-chip--warn">Waived</span>
                                            @endif
                                            @if (p.flepMonitoringEndsOn() != null)
                                                <span class="sped-subline b3c-num">Ends ${p.flepMonitoringEndsOn().toString()}</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num" data-label="WIDA ACCESS">
                                            ${p.widaCompositeScore() != null ? p.widaCompositeScore().toPlainString() + (p.latestWidaYear() != null ? " (" + p.latestWidaYear() + ")" : "") : "Not scored"}
                                            <span class="sped-subline b3c-num">L ${p.widaListeningScore() != null ? p.widaListeningScore().toPlainString() : "—"} · S ${p.widaSpeakingScore() != null ? p.widaSpeakingScore().toPlainString() : "—"} · R ${p.widaReadingScore() != null ? p.widaReadingScore().toPlainString() : "—"} · W ${p.widaWritingScore() != null ? p.widaWritingScore().toPlainString() : "—"}</span>
                                        </td>
                                        <td class="b3c-num" data-label="Title III notice">
                                            @if (p.lastTitleIiiNoticeOn() != null)
                                                ${p.lastTitleIiiNoticeOn().toString()}
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">Pending</span>
                                            @endif
                                            <span class="sped-subline">${p.titleIiiProgramCode() != null && !p.titleIiiProgramCode().isBlank() ? p.titleIiiProgramCode() : "Standard ELD"}</span>
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <a class="app-button app-button--text" href="/special-programs/el?studentId=${p.studentId()}#el-workspace">@template.layout.icon(name = "edit")Manage</a>
                                            <a class="app-button app-button--text" href="/students/${p.studentId()}/special-programs/el/title-iii-notice/print?lang=${defaultNoticeLang}">@template.layout.icon(name = "article")Title III</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (elEnabled)
                <div id="el-workspace">
                    @if (selectedProfile != null)
                        <section class="b3c-box" aria-labelledby="flep-progression-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="flep-progression-title">4-year FLEP monitoring &amp; Title III notice · <span data-pii-blur>${selectedProfile.studentDisplayName()}</span></h2>
                                <span class="b3c-box__meta">${SpedLabels.elStatus(selectedProfile.elStatus())}</span>
                            </div>

                            <ol class="sped-stepper" aria-label="4-year FLEP monitoring progression">
                                @for (int yr = 1; yr <= 4; yr++)
                                    !{boolean exitedComplete = "exited_monitored".equalsIgnoreCase(selectedProfile.elStatus());
                                      Integer curFlepYr = selectedProfile.flepMonitoringYear();
                                      boolean isDone = exitedComplete || (selectedProfile.isFlepMonitoring() && curFlepYr != null && yr < curFlepYr);
                                      boolean isCurrent = !exitedComplete && selectedProfile.isFlepMonitoring() && curFlepYr != null && yr == curFlepYr;
                                      String stepClass = isDone ? "sped-step sped-step--done"
                                            : (isCurrent ? (selectedFlepOverdue ? "sped-step sped-step--overdue" : "sped-step sped-step--current") : "sped-step");
                                      String stepIcon = isDone ? "check"
                                            : (isCurrent ? (selectedFlepOverdue ? "warning" : "trending_up") : "schedule");
                                      String stepMeta = isDone ? "Completed"
                                            : (isCurrent ? (selectedFlepOverdue ? "Past monitoring end date" : "Active monitoring year") : "Upcoming");}
                                    <li class="${stepClass}">
                                        <span class="sped-step__head">@template.layout.icon(name = stepIcon)Year ${yr}</span>
                                        <span class="sped-step__meta">${stepMeta}</span>
                                    </li>
                                @endfor
                            </ol>

                            <form method="post" action="/students/${selectedProfile.studentId()}/special-programs/el/flep/advance">
                                @template.layout.csrf()
                                <div class="sped-form-grid">
                                    <div class="app-field">
                                        <label class="app-field__label" for="flep-exit-date">Exit / reclassification date</label>
                                        <input id="flep-exit-date" class="app-field__input b3c-num" type="date" name="exitDate" value="${selectedProfile.exitDate() != null ? selectedProfile.exitDate().toString() : today}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="flep-target-year">Target FLEP year (optional)</label>
                                        <select id="flep-target-year" class="app-field__select" name="targetMonitoringYear">
                                            <option value="">Auto advance to next stage</option>
                                            <option value="1">Year 1</option>
                                            <option value="2">Year 2</option>
                                            <option value="3">Year 3</option>
                                            <option value="4">Year 4</option>
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="flep-ends-on">4-year monitoring ends on</label>
                                        <input id="flep-ends-on" class="app-field__input b3c-num" type="date" name="monitoringEndsOn" value="${selectedProfile.flepMonitoringEndsOn() != null ? selectedProfile.flepMonitoringEndsOn().toString() : ""}">
                                    </div>
                                </div>
                                <div class="sped-actions-row">
                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "trending_up")Advance FLEP progression</button>
                                </div>
                            </form>

                            <div class="sped-actions-row">
                                <a class="app-button app-button--standard" href="/students/${selectedProfile.studentId()}/special-programs/el/title-iii-notice/print?lang=en">@template.layout.icon(name = "article")Title III (English)</a>
                                <a class="app-button app-button--standard" href="/students/${selectedProfile.studentId()}/special-programs/el/title-iii-notice/print?lang=es">@template.layout.icon(name = "article")Title III (Español)</a>
                                <a class="app-button app-button--standard" href="/students/${selectedProfile.studentId()}/special-programs/el/title-iii-notice/print?lang=ar">@template.layout.icon(name = "article")Title III (العربية)</a>
                                <a class="app-button app-button--standard" href="/students/${selectedProfile.studentId()}/special-programs/el/title-iii-notice/print?lang=bn">@template.layout.icon(name = "article")Title III (বাংলা)</a>
                                <form method="post" action="/students/${selectedProfile.studentId()}/special-programs/el/title-iii-notice/delivered" class="sped-inline-form">
                                    @template.layout.csrf()
                                    <input type="hidden" name="noticeDate" value="${today}">
                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "check")Mark Title III notice delivered</button>
                                </form>
                            </div>
                        </section>
                    @endif

                    <div class="b3c-cols">
                        <section id="el-profile-form" class="b3c-box" aria-labelledby="el-profile-form-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="el-profile-form-title">${selectedProfile != null ? "Update Home Language Survey & EL profile" : "Record Home Language Survey & EL profile"}</h2>
                                @if (selectedProfile != null)
                                    <a class="app-button app-button--text" href="/special-programs/el">New student</a>
                                @endif
                            </div>

                            <form method="post" action="${selectedProfile != null ? "/students/" + selectedProfile.studentId() + "/special-programs/el" : "/special-programs/el/intake"}">
                                @template.layout.csrf()
                                <div class="sped-form-grid">
                                    @if (selectedProfile != null)
                                        <div class="app-field sped-form-grid__full">
                                            <span class="app-field__label">Selected student</span>
                                            <p class="b3c-note"><strong data-pii-blur>${selectedProfile.studentDisplayName()}</strong> · SIS <span class="b3c-num" data-pii-blur>${selectedProfile.studentSisId()}</span> · ${selectedProfile.schoolName()}</p>
                                        </div>
                                    @else
                                        <div class="app-field sped-form-grid__full">
                                            <label class="app-field__label" for="el-student-id">Student</label>
                                            <select id="el-student-id" class="app-field__select" name="studentId" required>
                                                <option value="">Select student</option>
                                                @for (var st : students)
                                                    <option value="${st.id()}" selected="${selectedStudent != null && selectedStudent.id() == st.id()}">${st.displayName()} (${st.sisId()}) · ${st.schoolName()}</option>
                                                @endfor
                                            </select>
                                        </div>
                                    @endif

                                    <div class="app-field">
                                        <label class="app-field__label" for="el-home-lang">Home language code</label>
                                        <input id="el-home-lang" class="app-field__input" type="text" name="homeLanguageCode" maxlength="16" value="${selectedProfile != null ? selectedProfile.homeLanguageCode() : ""}" placeholder="e.g. es, ar, bn, en" required>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="el-primary-lang">Primary language code</label>
                                        <input id="el-primary-lang" class="app-field__input" type="text" name="primaryLanguageCode" maxlength="16" value="${selectedProfile != null ? selectedProfile.primaryLanguageCode() : ""}" placeholder="e.g. es, ar, bn, en" required>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="el-hls-date">Home Language Survey date</label>
                                        <input id="el-hls-date" class="app-field__input b3c-num" type="date" name="hlsCompletedOn" value="${selectedProfile != null && selectedProfile.hlsCompletedOn() != null ? selectedProfile.hlsCompletedOn().toString() : today}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="el-status">EL status</label>
                                        !{String curElStatus = selectedProfile != null ? selectedProfile.elStatus() : "active_el";}
                                        <select id="el-status" class="app-field__select" name="elStatus" required>
                                            <option value="initial_screening" selected="${"initial_screening".equalsIgnoreCase(curElStatus)}">Initial screening</option>
                                            <option value="active_el" selected="${"active_el".equalsIgnoreCase(curElStatus)}">Active English Learner</option>
                                            <option value="flep_monitoring" selected="${"flep_monitoring".equalsIgnoreCase(curElStatus)}">FLEP monitoring</option>
                                            <option value="exited_monitored" selected="${"exited_monitored".equalsIgnoreCase(curElStatus)}">Reclassified / monitoring complete</option>
                                            <option value="never_el" selected="${"never_el".equalsIgnoreCase(curElStatus)}">Never EL</option>
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="el-entry-date">EL entry date</label>
                                        <input id="el-entry-date" class="app-field__input b3c-num" type="date" name="entryDate" value="${selectedProfile != null && selectedProfile.entryDate() != null ? selectedProfile.entryDate().toString() : ""}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="el-exit-date">Exit / reclassification date</label>
                                        <input id="el-exit-date" class="app-field__input b3c-num" type="date" name="exitDate" value="${selectedProfile != null && selectedProfile.exitDate() != null ? selectedProfile.exitDate().toString() : ""}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="el-flep-year">FLEP monitoring year</label>
                                        !{Integer curFlep = selectedProfile != null ? selectedProfile.flepMonitoringYear() : null;}
                                        <select id="el-flep-year" class="app-field__select" name="flepMonitoringYear">
                                            <option value="" selected="${curFlep == null}">Not in FLEP monitoring</option>
                                            <option value="1" selected="${curFlep != null && curFlep.intValue() == 1}">Year 1</option>
                                            <option value="2" selected="${curFlep != null && curFlep.intValue() == 2}">Year 2</option>
                                            <option value="3" selected="${curFlep != null && curFlep.intValue() == 3}">Year 3</option>
                                            <option value="4" selected="${curFlep != null && curFlep.intValue() == 4}">Year 4</option>
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="el-flep-ends">FLEP ends on</label>
                                        <input id="el-flep-ends" class="app-field__input b3c-num" type="date" name="flepMonitoringEndsOn" value="${selectedProfile != null && selectedProfile.flepMonitoringEndsOn() != null ? selectedProfile.flepMonitoringEndsOn().toString() : ""}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="el-title-iii-code">Title III program code</label>
                                        <input id="el-title-iii-code" class="app-field__input" type="text" name="titleIiiProgramCode" maxlength="32" value="${selectedProfile != null && selectedProfile.titleIiiProgramCode() != null ? selectedProfile.titleIiiProgramCode() : ""}" placeholder="e.g. ESL_PULLOUT, PUSH_IN_ELD">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="el-last-notice">Last Title III notice date</label>
                                        <input id="el-last-notice" class="app-field__input b3c-num" type="date" name="lastTitleIiiNoticeOn" value="${selectedProfile != null && selectedProfile.lastTitleIiiNoticeOn() != null ? selectedProfile.lastTitleIiiNoticeOn().toString() : ""}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="el-plan-id">Linked EL support plan ID (optional)</label>
                                        <input id="el-plan-id" class="app-field__input b3c-num" type="number" min="1" step="1" name="linkedElPlanId" value="${selectedProfile != null && selectedProfile.linkedElPlanId() != null ? selectedProfile.linkedElPlanId().toString() : ""}">
                                    </div>
                                    <label class="app-check sped-form-grid__full">
                                        <input class="app-check__input" type="checkbox" name="parentWaivedElServices" value="true" checked="${selectedProfile != null && selectedProfile.parentWaivedElServices()}">
                                        <span>Parent waived supplemental EL services (annual WIDA testing remains required under federal Title III)</span>
                                    </label>
                                </div>
                                <div class="sped-actions-row">
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save EL profile</button>
                                </div>
                            </form>
                        </section>

                        @if (selectedProfile != null)
                            <section class="b3c-box" aria-labelledby="wida-form-title">
                                <div class="b3c-box__head">
                                    <h2 class="b3c-box__title" id="wida-form-title">WIDA ACCESS score entry</h2>
                                    <span class="b3c-box__meta">Scale 1.00–6.00 (exact decimal)</span>
                                </div>
                                <form method="post" action="/students/${selectedProfile.studentId()}/special-programs/el/wida">
                                    @template.layout.csrf()
                                    <div class="sped-form-grid">
                                        <div class="app-field">
                                            <label class="app-field__label" for="wida-year">WIDA testing year</label>
                                            <input id="wida-year" class="app-field__input b3c-num" type="number" min="2000" max="2100" step="1" name="widaYear" value="${selectedProfile.latestWidaYear() != null ? selectedProfile.latestWidaYear().toString() : Integer.toString(currentWidaYear)}" required>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="wida-composite">Composite score (1.00–6.00)</label>
                                            <input id="wida-composite" class="app-field__input b3c-num" type="number" min="1.00" max="6.00" step="0.01" inputmode="decimal" name="compositeScore" value="${selectedProfile.widaCompositeScore() != null ? selectedProfile.widaCompositeScore().toPlainString() : ""}" required>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="wida-listening">Listening</label>
                                            <input id="wida-listening" class="app-field__input b3c-num" type="number" min="1.00" max="6.00" step="0.01" inputmode="decimal" name="listeningScore" value="${selectedProfile.widaListeningScore() != null ? selectedProfile.widaListeningScore().toPlainString() : ""}">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="wida-speaking">Speaking</label>
                                            <input id="wida-speaking" class="app-field__input b3c-num" type="number" min="1.00" max="6.00" step="0.01" inputmode="decimal" name="speakingScore" value="${selectedProfile.widaSpeakingScore() != null ? selectedProfile.widaSpeakingScore().toPlainString() : ""}">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="wida-reading">Reading</label>
                                            <input id="wida-reading" class="app-field__input b3c-num" type="number" min="1.00" max="6.00" step="0.01" inputmode="decimal" name="readingScore" value="${selectedProfile.widaReadingScore() != null ? selectedProfile.widaReadingScore().toPlainString() : ""}">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="wida-writing">Writing</label>
                                            <input id="wida-writing" class="app-field__input b3c-num" type="number" min="1.00" max="6.00" step="0.01" inputmode="decimal" name="writingScore" value="${selectedProfile.widaWritingScore() != null ? selectedProfile.widaWritingScore().toPlainString() : ""}">
                                        </div>
                                        <div class="app-field sped-form-grid__full">
                                            <label class="app-field__label" for="wida-notice-date">Title III notice sent date (optional)</label>
                                            <input id="wida-notice-date" class="app-field__input b3c-num" type="date" name="titleIiiNoticeDate" value="${selectedProfile.lastTitleIiiNoticeOn() != null ? selectedProfile.lastTitleIiiNoticeOn().toString() : ""}">
                                        </div>
                                    </div>
                                    <div class="sped-actions-row">
                                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "assignment_turned_in")Record WIDA scores</button>
                                    </div>
                                </form>
                            </section>
                        @endif
                    </div>
                </div>
            @endif
        </div>
    `
)
