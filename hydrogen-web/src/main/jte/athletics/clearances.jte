@import java.time.LocalDate
@import java.util.List
@import org.hydrogen.domain.athletics.AthleticsModels.AthleticClearanceRow
@import org.hydrogen.domain.athletics.AthleticsModels.SchoolAccess
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.web.athletics.AthleticsEligibilityController
@import org.hydrogen.web.athletics.AthleticsEligibilityController.ClearanceSummary
@import org.hydrogen.web.athletics.AthleticsEligibilityController.SchoolYearChoice
@import org.hydrogen.web.athletics.AthleticsEligibilityController.StudentChoice
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param List<SchoolYearChoice> schoolYears
@param long selectedSchoolYearId
@param String schoolYearName
@param LocalDate april15Cutoff
@param String statusFilter
@param ClearanceSummary clearanceSummary
@param List<AthleticClearanceRow> clearances
@param List<StudentChoice> students
@param String todayIso
@param String notice = null
@param String error = null
!{final String q = "?schoolId=" + selectedSchoolId + "&schoolYearId=" + selectedSchoolYearId;}
!{final String schoolQ = "?schoolId=" + selectedSchoolId;}
@template.layout.b3c_shell(
    pageTitle = "Athletic Clearances",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Athletics",
    heading = "Athletic Clearances",
    stepper = @`<span class="b3c-list-meta">${schoolYearName} · MHSAA April-15 cutoff: <b class="b3c-num">${AthleticsEligibilityController.formatDate(april15Cutoff)}</b> · <b class="b3c-num">${clearanceSummary.cleared()}</b> cleared</span>`,
    headerActions = @`
        @if (access.canViewCoachSheet() || access.canManage())
            <a class="app-button app-button--main" href="/athletics/coach-sheet${schoolQ}">Coach Eligibility Sheet</a>
        @endif
    `,
    pivots = @`
        @template.layout.pivot(label = "Teams & Clubs", href = "/athletics" + q, current = false)
        @template.layout.pivot(label = "Clearances", href = "/athletics/clearances" + q, current = true)
        @template.layout.pivot(label = "MHSAA Audits", href = "/athletics/audit" + q, current = false)
        @if (access.canViewCoachSheet() || access.canManage())
            @template.layout.pivot(label = "Coach Sheet", href = "/athletics/coach-sheet" + schoolQ, current = false)
        @endif
    `,
    extraCss = "/css/students.css,/css/athletics.css",
    main = @`
        <div class="ath-page">
            @if (notice != null && !notice.isBlank())
                <div class="ath-banner ath-banner--ok" role="status">
                    <div class="ath-banner__body"><p class="ath-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="ath-banner ath-banner--danger" role="alert">
                    <div class="ath-banner__body"><p class="ath-banner__title">${error}</p></div>
                </div>
            @endif

            <div class="ath-notice-strip">
                <span><strong>MHSAA Clearance Verification:</strong> Tracks sports physical exam dates (valid on or after ${AthleticsEligibilityController.formatDate(april15Cutoff)}), concussion acknowledgments, and parent consent dates.</span>
            </div>

            <dl class="b3c-figures" aria-label="Athletic clearance status totals">
                <div class="ath-fig--ok">
                    <dt>Cleared</dt>
                    <dd class="b3c-num">${clearanceSummary.cleared()}</dd>
                    <dd class="ath-fig__sub">Physical, concussion &amp; consent verified</dd>
                </div>
                <div class="ath-fig--warn">
                    <dt>Expiring soon</dt>
                    <dd class="b3c-num">${clearanceSummary.expiringSoon()}</dd>
                    <dd class="ath-fig__sub">Expires within 30 days</dd>
                </div>
                <div class="ath-fig--danger">
                    <dt>Expired</dt>
                    <dd class="b3c-num">${clearanceSummary.expired()}</dd>
                    <dd class="ath-fig__sub">Exam before Apr 15 or past expiry</dd>
                </div>
                <div class="ath-fig--slate">
                    <dt>Missing</dt>
                    <dd class="b3c-num">${clearanceSummary.missing()}</dd>
                    <dd class="ath-fig__sub">Missing exam, concussion, or consent</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/athletics/clearances">
                @if (schools.size() > 1)
                    <div class="app-field ath-filter-field">
                        <label class="app-field__label" for="ath-clr-school">School</label>
                        <select class="app-field__select" id="ath-clr-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @else
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif
                <div class="app-field ath-filter-field">
                    <label class="app-field__label" for="ath-clr-year">School year</label>
                    <select class="app-field__select" id="ath-clr-year" name="schoolYearId">
                        @for (var sy : schoolYears)
                            <option value="${sy.id()}" selected="${sy.id() == selectedSchoolYearId}">${sy.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field ath-filter-field">
                    <label class="app-field__label" for="ath-clr-status">Clearance status</label>
                    <select class="app-field__select" id="ath-clr-status" name="status">
                        <option value="all" selected="${"all".equals(statusFilter)}">All statuses</option>
                        @for (var st : AthleticsEligibilityController.UI_CLEARANCE_STATUSES)
                            <option value="${st[0]}" selected="${st[0].equals(statusFilter)}">${st[1]}</option>
                        @endfor
                    </select>
                </div>
                <div class="ath-filter-actions">
                    <button type="submit" class="app-button app-button--standard">Filter clearances</button>
                </div>
            </form>

            @if (access.canVerifyClearances())
                <section class="b3c-box" aria-labelledby="ath-verify-clearance-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ath-verify-clearance-title">Record or verify MHSAA clearance</h2>
                        <span class="b3c-box__meta">Leave expiration blank to auto-calculate June 30 under the April-15 rule</span>
                    </div>
                    <form class="ath-form-grid ath-form-grid--three" method="post" action="/athletics/clearances">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                        <input type="hidden" name="schoolYearId" value="${selectedSchoolYearId}">
                        <div class="app-field ath-form-grid__full">
                            <label class="app-field__label" for="ath-clr-stu">Student</label>
                            <select class="app-field__select" id="ath-clr-stu" name="studentId" required>
                                <option value="">Select student</option>
                                @for (var s : students)
                                    <option value="${s.id()}">${s.displayName()} (${s.gradeLevel() != null ? "Gr " + s.gradeLevel() : "—"})</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-clr-exam">Physical exam date</label>
                            <input class="app-field__input b3c-num" id="ath-clr-exam" type="date" name="physicalExamDate">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-clr-exp">Physical expires on (optional)</label>
                            <input class="app-field__input b3c-num" id="ath-clr-exp" type="date" name="physicalExpiresOn">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-clr-conc">Concussion acknowledgment date</label>
                            <input class="app-field__input b3c-num" id="ath-clr-conc" type="date" name="concussionAckOn" value="${todayIso}">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-clr-consent">Parent consent date</label>
                            <input class="app-field__input b3c-num" id="ath-clr-consent" type="date" name="parentConsentOn" value="${todayIso}">
                        </div>
                        <div class="ath-form-actions">
                            <button type="submit" class="app-button app-button--main">Save &amp; verify clearance</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="ath-clr-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ath-clr-table-title">Student clearance register</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${clearances.size()}</span> student(s) shown</span>
                </div>
                @if (clearances.isEmpty())
                    <p class="b3c-box__empty">No students match the selected clearance status filter for ${schoolYearName}.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Athletic clearances table">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Student MHSAA athletic clearances for ${schoolYearName}</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">Clearance Status</th>
                                    <th scope="col">Physical Exam</th>
                                    <th scope="col">Expires On</th>
                                    <th scope="col">Concussion Ack</th>
                                    <th scope="col">Parent Consent</th>
                                    <th scope="col">Verified By</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : clearances)
                                    <tr>
                                        <td>
                                            <strong data-pii-blur="true">${row.studentName()}</strong>
                                            @if (row.studentSisId() != null && !row.studentSisId().isBlank())
                                                <div class="b3c-quiet b3c-num" data-pii-blur="true">${row.studentSisId()}</div>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${row.gradeLevel() != null ? row.gradeLevel() : "—"}</td>
                                        <td>
                                            <span class="ath-chip ${AthleticsEligibilityController.clearanceChipClass(row.clearanceStatus())}">
                                                ${AthleticsEligibilityController.clearanceLabel(row.clearanceStatus())}
                                            </span>
                                        </td>
                                        <td class="b3c-num">${AthleticsEligibilityController.formatDate(row.physicalExamDate())}</td>
                                        <td class="b3c-num">${AthleticsEligibilityController.formatDate(row.physicalExpiresOn())}</td>
                                        <td class="b3c-num">${AthleticsEligibilityController.formatDate(row.concussionAckOn())}</td>
                                        <td class="b3c-num">${AthleticsEligibilityController.formatDate(row.parentConsentOn())}</td>
                                        <td>
                                            @if (row.verifiedByName() != null)
                                                <span>${row.verifiedByName()}</span>
                                                <div class="b3c-quiet b3c-num">${AthleticsEligibilityController.formatTimestamp(row.verifiedAt())}</div>
                                            @else
                                                <span class="b3c-quiet">Not verified</span>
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
