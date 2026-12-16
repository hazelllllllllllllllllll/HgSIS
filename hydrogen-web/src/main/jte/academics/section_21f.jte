@import java.util.Map
@import org.hydrogen.domain.academics.Section21fModels.CertificatedMentorOption
@import org.hydrogen.domain.academics.Section21fModels.CountDayAuditOption
@import org.hydrogen.domain.academics.Section21fModels.CourseOption
@import org.hydrogen.domain.academics.Section21fModels.SchoolOption
@import org.hydrogen.domain.academics.Section21fModels.SchoolYearOption
@import org.hydrogen.domain.academics.Section21fModels.Section21fDashboard
@import org.hydrogen.domain.academics.Section21fModels.Section21fRequestView
@import org.hydrogen.domain.academics.Section21fModels.StudentOption
@import org.hydrogen.domain.academics.Section21fModels.TwiComplianceSummary
@import org.hydrogen.domain.academics.Section21fModels.TwiWeekStatus
@import org.hydrogen.domain.academics.Section21fModels.TwoWayInteractionView
@import org.hydrogen.web.academics.Section21fController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param Section21fDashboard dashboard
@param Long filterSchoolId = null
@param String filterCountDate = ""
@param Map<String, String> denialReasons
@param Map<String, String> twiChannels
@param String todayIso = ""
@param String notice = null
@param String error = null
!{
    int requestCount = dashboard.requests() != null ? dashboard.requests().size() : 0;
    int complianceCount = dashboard.twiComplianceSummaries() != null ? dashboard.twiComplianceSummaries().size() : 0;
    int twiLogCount = dashboard.recentInteractions() != null ? dashboard.recentInteractions().size() : 0;
    boolean isFiltered = filterSchoolId != null;
    String cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();
}
@template.layout.b3c_shell(
    pageTitle = "Section 21f Virtual & Two-Way Interactions",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Academics",
    heading = "Section 21f Virtual & Two-Way Interactions",
    extraCss = extraCss,
    stepper = @`<span class="b3c-list-meta">MCL 388.1621f · Certificated Mentors · <b>4-Week Count Day TWI</b></span>`,
    pivots = @`@template.academics.pivots(activeTab = "cte_virtual")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/academics/cte-virtual">@template.layout.icon(name = "arrow_back")CTE &amp; Virtual</a>
        @if (dashboard.canManageRequests())
            <a class="app-button app-button--main" href="#submit-section-21f-request">@template.layout.icon(name = "add")New 21f Request</a>
        @endif
        @if (dashboard.canLogTwi())
            <a class="app-button app-button--standard" href="#log-two-way-interaction">@template.layout.icon(name = "forum")Log TWI</a>
        @endif
    `,
    main = @`
    <div class="ac-page">
        @if (notice != null && !notice.isBlank())
            <div class="ac-banner ac-banner--ok" role="status" data-toast>
                <div class="ac-banner__body">
                    @template.layout.icon(name = "check_circle")
                    <div>
                        <p class="ac-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="ac-banner ac-banner--danger" role="alert">
                <div class="ac-banner__body">
                    @template.layout.icon(name = "error")
                    <div>
                        <p class="ac-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <dl class="b3c-figures" aria-label="Michigan Section 21f request and Count Day TWI metrics">
            <div class="ac-fig--accent">
                <dt>Pending Requests</dt>
                <dd class="b3c-num">${dashboard.pendingRequestCount()} <small>Awaiting mentor or ISD appeal</small></dd>
            </div>
            <div class="ac-fig--ok">
                <dt>Approved / Enrolled</dt>
                <dd class="b3c-num">${dashboard.approvedOrEnrolledCount()} <small>Certificated mentor verified</small></dd>
            </div>
            <div class="ac-fig--indigo">
                <dt>TWI Compliant (4/4)</dt>
                <dd class="b3c-num">${dashboard.twiCompliantStudentCount()} <small>Count Day ${Section21fController.formatDate(dashboard.activeCountDate())}</small></dd>
            </div>
            <div class="${dashboard.twiNonCompliantStudentCount() > 0 ? "ac-fig--danger" : "ac-fig--neutral"}">
                <dt>TWI Incomplete (&lt;4/4)</dt>
                <dd class="b3c-num">${dashboard.twiNonCompliantStudentCount()} <small>Action needed for FTE audit</small></dd>
            </div>
        </dl>

        <section class="b3c-box b3c-box--flush" aria-labelledby="s21f-twi-compliance-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="s21f-twi-compliance-title">@template.layout.icon(name = "fact_check")4-Week Count Day Two-Way Interaction Compliance (Wed–Tue)</h2>
                <span class="b3c-box__meta b3c-num">${complianceCount} student(s) · Count Day ${Section21fController.formatDate(dashboard.activeCountDate())}</span>
            </div>

            <form method="get" action="/academics/section-21f" class="b3c-filter ac-filter" aria-label="Filter Section 21f dashboard by school and Count Day date">
                <label class="ac-field ac-field--compact">
                    <span class="ac-field__label">School</span>
                    <select class="ac-select" name="schoolId">
                        <option value="" selected="${filterSchoolId == null}">All scoped schools</option>
                        @if (dashboard.schools() != null)
                            @for (SchoolOption sc : dashboard.schools())
                                <option value="${sc.id()}" selected="${filterSchoolId != null && filterSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        @endif
                    </select>
                </label>
                <label class="ac-field ac-field--compact">
                    <span class="ac-field__label">Count Day Date (Wed)</span>
                    <input class="ac-input b3c-num" type="date" name="countDate" value="${filterCountDate}">
                </label>
                <div class="ac-filter__actions">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Apply</button>
                    @if (isFiltered)
                        <a class="app-button app-button--standard" href="/academics/section-21f">Reset</a>
                    @endif
                </div>
            </form>

            @if (dashboard.twiComplianceSummaries() == null || dashboard.twiComplianceSummaries().isEmpty())
                <p class="b3c-box__empty">No active Section 21f students or two-way interaction logs match the current scope.</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table ac-table" data-no-row-select>
                        <caption class="b3c-sr-only">Per-student 4-week Count Day Wed-Tue two-way interaction compliance status</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">School</th>
                                <th scope="col">4-Week Wed–Tue Schedule</th>
                                <th scope="col">Audit Status</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (TwiComplianceSummary summary : dashboard.twiComplianceSummaries())
                                <tr>
                                    <th scope="row">
                                        <div class="ac-cell-stack">
                                            <a class="ac-link" href="/students/${summary.studentId()}/record" data-pii-blur>${summary.studentName()}</a>
                                            <span class="ac-cell-meta b3c-num">
                                                @if (summary.localId() != null && !summary.localId().isBlank())
                                                    <span data-pii-blur>${summary.localId()}</span>
                                                @endif
                                                @if (summary.gradeLevel() != null && !summary.gradeLevel().isBlank())
                                                    <span>Gr ${summary.gradeLevel()}</span>
                                                @endif
                                            </span>
                                        </div>
                                    </th>
                                    <td>${summary.schoolName()}</td>
                                    <td>
                                        <div class="ac-mmc-chips">
                                            @for (TwiWeekStatus wk : summary.weeks())
                                                <span class="ac-mmc-chip ${wk.satisfied() ? "ac-mmc-chip--met" : ""}">
                                                    W${wk.weekNumber()} (${Section21fController.formatShortRange(wk.weekStartsOn(), wk.weekEndsOn())}):
                                                    @if (wk.satisfied())
                                                        ${wk.breakWaiver() ? "Break Waiver" : Section21fController.channelLabel(wk.channel())}
                                                    @else
                                                        Missing
                                                    @endif
                                                </span>
                                            @endfor
                                        </div>
                                    </td>
                                    <td>
                                        <span class="b3c-chip b3c-num ${summary.compliant() ? "b3c-chip--ok" : "b3c-chip--alert"}">
                                            ${summary.completedWeeks()}/4 ${summary.compliant() ? "Compliant" : "Incomplete"}
                                        </span>
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        @if (dashboard.canManageRequests())
            <section class="b3c-box" id="submit-section-21f-request" aria-labelledby="s21f-submit-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="s21f-submit-title">@template.layout.icon(name = "add")Submit Section 21f Virtual Course Request</h2>
                    <span class="b3c-box__meta">Enforces minor parent consent (age &lt; 18) and 2-course/term EDP gate</span>
                </div>
                <form method="post" action="/academics/section-21f/requests" class="ac-stack">
                    @template.layout.csrf()
                    @if (filterSchoolId != null)
                        <input type="hidden" name="filterSchoolId" value="${filterSchoolId}">
                    @endif
                    @if (filterCountDate != null && !filterCountDate.isBlank())
                        <input type="hidden" name="filterCountDate" value="${filterCountDate}">
                    @endif
                    <div class="ac-form-grid ac-form-grid--3">
                        <div class="ac-field" data-student-picker data-picker-placeholder="Search by student name or Local ID">
                            <label class="ac-field__label" for="s21f-req-student">Student</label>
                            <select class="ac-select" id="s21f-req-student" name="studentId" required data-pii-blur>
                                <option value="">Choose a student</option>
                                @if (dashboard.studentOptions() != null)
                                    @for (StudentOption st : dashboard.studentOptions())
                                        <option value="${st.studentId()}" data-school-id="${st.schoolId()}">${st.displayName()} · ${st.localId() != null ? st.localId() : "No ID"}@if (st.gradeLevel() != null && !st.gradeLevel().isBlank()) · Gr ${st.gradeLevel()}@endif@if (st.adultStudent()) · Age 18+@endif</option>
                                    @endfor
                                @endif
                            </select>
                        </div>
                        <label class="ac-field">
                            <span class="ac-field__label">School Year</span>
                            <select class="ac-select" name="schoolYearId" required>
                                @if (dashboard.schoolYears() != null)
                                    @for (SchoolYearOption yr : dashboard.schoolYears())
                                        <option value="${yr.id()}" selected="${yr.active()}">${yr.name()}</option>
                                    @endfor
                                @endif
                            </select>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Term Code</span>
                            <input class="ac-input b3c-num" type="text" name="termCode" maxlength="32" required placeholder="e.g. S1, S2, T1">
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Catalog Course</span>
                            <select class="ac-select" name="courseId" required>
                                <option value="">Choose a course</option>
                                @if (dashboard.courseOptions() != null)
                                    @for (CourseOption course : dashboard.courseOptions())
                                        <option value="${course.id()}">${course.courseCode()} — ${course.title()}</option>
                                    @endfor
                                @endif
                            </select>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Virtual Provider (optional)</span>
                            <input class="ac-input" type="text" name="providerName" maxlength="200" placeholder="e.g. Michigan Virtual">
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Consenting Guardian ID (optional)</span>
                            <input class="ac-input b3c-num" type="number" name="parentConsentByGuardianId" min="1" placeholder="Guardian record ID">
                        </label>
                        <div class="ac-check-box">
                            <label class="ac-check-label">
                                <input type="checkbox" name="parentConsentGiven" value="true">
                                <span>Parent / guardian consent obtained</span>
                            </label>
                        </div>
                        <div class="ac-check-box">
                            <label class="ac-check-label">
                                <input type="checkbox" name="edpAligned" value="true">
                                <span>Aligned with student EDP (required &gt;2/term)</span>
                            </label>
                        </div>
                        <label class="ac-field">
                            <span class="ac-field__label">Notes (optional)</span>
                            <input class="ac-input" type="text" name="notes" maxlength="500" placeholder="Counselor or enrollment notes">
                        </label>
                    </div>
                    <div class="ac-form-actions">
                        <span class="ac-field__hint">Under MCL 388.1621f, students under 18 require parent consent and requests above two virtual courses per term require EDP alignment.</span>
                        <div class="ac-form-actions__group">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Submit Request</button>
                        </div>
                    </div>
                </form>
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="s21f-requests-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="s21f-requests-title">@template.layout.icon(name = "devices")Section 21f Virtual Course Requests</h2>
                <span class="b3c-box__meta b3c-num">${requestCount} request(s) · ${dashboard.deniedCount()} denied</span>
            </div>

            @if (dashboard.requests() == null || dashboard.requests().isEmpty())
                <p class="b3c-box__empty">No Section 21f virtual course requests have been recorded in this scope.</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table ac-table" data-no-row-select>
                        <caption class="b3c-sr-only">Michigan Section 21f virtual course requests with consent, mentor, and statutory denial tracking</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Year / Term</th>
                                <th scope="col">Course &amp; Provider</th>
                                <th scope="col">Consent &amp; Cap</th>
                                <th scope="col">Certificated Mentor</th>
                                <th scope="col">Status &amp; Decision</th>
                                @if (dashboard.canManageRequests())
                                    <th scope="col">Actions</th>
                                @endif
                            </tr>
                        </thead>
                        <tbody>
                            @for (Section21fRequestView req : dashboard.requests())
                                <tr>
                                    <th scope="row">
                                        <div class="ac-cell-stack">
                                            <a class="ac-link" href="/students/${req.studentId()}/record" data-pii-blur>${req.studentName()}</a>
                                            <span class="ac-cell-meta b3c-num">
                                                <span>${req.schoolName()}</span>
                                                @if (req.localId() != null && !req.localId().isBlank())
                                                    <span data-pii-blur>${req.localId()}</span>
                                                @endif
                                                @if (req.gradeLevel() != null && !req.gradeLevel().isBlank())
                                                    <span>Gr ${req.gradeLevel()}</span>
                                                @endif
                                            </span>
                                        </div>
                                    </th>
                                    <td class="b3c-num">
                                        <div class="ac-cell-stack">
                                            <span class="ac-cell-primary">${req.schoolYearName()}</span>
                                            <span class="ac-cell-meta">Term ${req.termCode()}</span>
                                        </div>
                                    </td>
                                    <td>
                                        <div class="ac-cell-stack">
                                            <span class="ac-cell-primary">${req.courseTitle()}</span>
                                            <span class="ac-cell-meta">
                                                <code class="ac-code b3c-num">${req.courseCode()}</code>
                                                @if (req.providerName() != null && !req.providerName().isBlank())
                                                    <span>${req.providerName()}</span>
                                                @endif
                                            </span>
                                        </div>
                                    </td>
                                    <td>
                                        <div class="ac-cell-stack">
                                            <span class="ac-cell-meta">
                                                @if (req.parentConsentGiven())
                                                    <span class="b3c-chip b3c-chip--ok">Parent Consent</span>
                                                @else
                                                    <span class="b3c-chip b3c-chip--info">Adult Self-Consent</span>
                                                @endif
                                                @if (req.exceedsTwoCourseCap())
                                                    <span class="b3c-chip b3c-chip--warn">&gt;2 Cap · EDP</span>
                                                @elseif (req.edpAligned())
                                                    <span class="b3c-chip b3c-chip--plan">EDP Aligned</span>
                                                @endif
                                            </span>
                                            @if (req.consentGuardianName() != null && !req.consentGuardianName().isBlank())
                                                <span class="ac-cell-meta">Guardian: ${req.consentGuardianName()}</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td>
                                        <div class="ac-cell-stack">
                                            @if (req.mentorName() != null && !req.mentorName().isBlank())
                                                <span class="ac-cell-primary">${req.mentorName()}</span>
                                                @if (req.mentorPic() != null && !req.mentorPic().isBlank())
                                                    <span class="ac-cell-meta b3c-num">PIC ${req.mentorPic()}</span>
                                                @else
                                                    <span class="ac-cell-meta">Active Teaching Credential</span>
                                                @endif
                                            @else
                                                <span class="ac-cell-meta">Unassigned</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td>
                                        <div class="ac-cell-stack">
                                            <span><span class="b3c-chip ${Section21fController.statusChipClass(req.status())}">${Section21fController.statusLabel(req.status())}</span></span>
                                            @if (req.denialReasonLabel() != null && !req.denialReasonLabel().isBlank())
                                                <span class="ac-cell-meta">${req.denialReasonLabel()}</span>
                                            @endif
                                            @if (req.denialWrittenNoticeSentOn() != null)
                                                <span class="ac-cell-meta b3c-num">Notice sent ${Section21fController.formatDate(req.denialWrittenNoticeSentOn())}@if (req.isdAppealRightsIncluded()) · ISD Appeal Rights Included@endif</span>
                                            @endif
                                        </div>
                                    </td>
                                    @if (dashboard.canManageRequests())
                                        <td>
                                            <div class="ac-row-actions">
                                                @if (!"denied".equalsIgnoreCase(req.status()) && !"withdrawn".equalsIgnoreCase(req.status()))
                                                    <details class="ac-actions">
                                                        <summary class="app-button app-button--standard ac-actions__trigger">Approve @template.layout.icon(name = "expand_more")</summary>
                                                        <div class="ac-actions__menu">
                                                            <form method="post" action="/academics/section-21f/requests/${req.id()}/approve" class="ac-actions__form">
                                                                @template.layout.csrf()
                                                                @if (filterSchoolId != null)
                                                                    <input type="hidden" name="filterSchoolId" value="${filterSchoolId}">
                                                                @endif
                                                                @if (filterCountDate != null && !filterCountDate.isBlank())
                                                                    <input type="hidden" name="filterCountDate" value="${filterCountDate}">
                                                                @endif
                                                                <label class="ac-field">
                                                                    <span class="ac-field__label">Assign Certificated Mentor</span>
                                                                    <select class="ac-select ac-select--cell" name="mentorUserId" required>
                                                                        <option value="">Choose certificated staff</option>
                                                                        @if (dashboard.mentorOptions() != null)
                                                                            @for (CertificatedMentorOption m : dashboard.mentorOptions())
                                                                                <option value="${m.userId()}" selected="${req.mentorUserId() != null && req.mentorUserId().longValue() == m.userId()}">${m.displayName()} (${m.credentialSummary()})</option>
                                                                            @endfor
                                                                        @endif
                                                                    </select>
                                                                </label>
                                                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "verified")Approve &amp; Assign Mentor</button>
                                                            </form>
                                                        </div>
                                                    </details>
                                                @endif

                                                @if (!"withdrawn".equalsIgnoreCase(req.status()))
                                                    <details class="ac-actions">
                                                        <summary class="app-button app-button--standard ac-actions__trigger">Deny @template.layout.icon(name = "expand_more")</summary>
                                                        <div class="ac-actions__menu">
                                                            <form method="post" action="/academics/section-21f/requests/${req.id()}/deny" class="ac-actions__form">
                                                                @template.layout.csrf()
                                                                @if (filterSchoolId != null)
                                                                    <input type="hidden" name="filterSchoolId" value="${filterSchoolId}">
                                                                @endif
                                                                @if (filterCountDate != null && !filterCountDate.isBlank())
                                                                    <input type="hidden" name="filterCountDate" value="${filterCountDate}">
                                                                @endif
                                                                <label class="ac-field">
                                                                    <span class="ac-field__label">Statutory Denial Ground (MCL 388.1621f(5))</span>
                                                                    <select class="ac-select ac-select--cell" name="denialReasonCode" required>
                                                                        <option value="">Select statutory ground</option>
                                                                        @if (denialReasons != null)
                                                                            @for (Map.Entry<String, String> entry : denialReasons.entrySet())
                                                                                <option value="${entry.getKey()}" selected="${entry.getKey().equals(req.denialReasonCode())}">${entry.getValue()}</option>
                                                                            @endfor
                                                                        @endif
                                                                    </select>
                                                                </label>
                                                                <label class="ac-field">
                                                                    <span class="ac-field__label">Written Notice Sent Date</span>
                                                                    <input class="ac-input ac-input--cell b3c-num" type="date" name="denialWrittenNoticeSentOn" value="${todayIso}" required>
                                                                </label>
                                                                <label class="ac-check-label">
                                                                    <input type="checkbox" name="isdAppealRightsIncluded" value="true" required>
                                                                    <span>Written ISD appeal rights notice included</span>
                                                                </label>
                                                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "block")Record Statutory Denial</button>
                                                            </form>
                                                        </div>
                                                    </details>
                                                @endif
                                            </div>
                                        </td>
                                    @endif
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        @if (dashboard.canLogTwi())
            <section class="b3c-box" id="log-two-way-interaction" aria-labelledby="s21f-log-twi-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="s21f-log-twi-title">@template.layout.icon(name = "forum")Log Count Day Two-Way Interaction (Weeks 1–4 Wed–Tue)</h2>
                    <span class="b3c-box__meta">Pupil Accounting Manual § 5-O-D · Certificated mentor &amp; course content required</span>
                </div>
                <form method="post" action="/academics/section-21f/twi" class="ac-stack">
                    @template.layout.csrf()
                    @if (filterSchoolId != null)
                        <input type="hidden" name="filterSchoolId" value="${filterSchoolId}">
                    @endif
                    @if (filterCountDate != null && !filterCountDate.isBlank())
                        <input type="hidden" name="filterCountDate" value="${filterCountDate}">
                    @endif
                    <div class="ac-form-grid ac-form-grid--3">
                        <div class="ac-field" data-student-picker data-picker-placeholder="Search by student name or Local ID">
                            <label class="ac-field__label" for="s21f-twi-student">Student</label>
                            <select class="ac-select" id="s21f-twi-student" name="studentId" required data-pii-blur>
                                <option value="">Choose a student</option>
                                @if (dashboard.studentOptions() != null)
                                    @for (StudentOption st : dashboard.studentOptions())
                                        <option value="${st.studentId()}" data-school-id="${st.schoolId()}">${st.displayName()} · ${st.localId() != null ? st.localId() : "No ID"}@if (st.gradeLevel() != null && !st.gradeLevel().isBlank()) · Gr ${st.gradeLevel()}@endif</option>
                                    @endfor
                                @endif
                            </select>
                        </div>
                        <label class="ac-field">
                            <span class="ac-field__label">Linked Section 21f Request (optional)</span>
                            <select class="ac-select" name="section21fRequestId">
                                <option value="">No specific request link</option>
                                @if (dashboard.requests() != null)
                                    @for (Section21fRequestView req : dashboard.requests())
                                        <option value="${req.id()}">#${req.id()} · ${req.studentName()} — ${req.courseCode()} (${req.termCode()})</option>
                                    @endfor
                                @endif
                            </select>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Count Day Audit Cycle (optional)</span>
                            <select class="ac-select" name="countDayAuditId">
                                <option value="">None linked</option>
                                @if (dashboard.countDayAudits() != null)
                                    @for (CountDayAuditOption audit : dashboard.countDayAudits())
                                        <option value="${audit.id()}">${Section21fController.cycleKindLabel(audit.cycleKind())} · ${Section21fController.formatDate(audit.countDate())}</option>
                                    @endfor
                                @endif
                            </select>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Count Week (Wed–Tue)</span>
                            <select class="ac-select" name="countWeekNumber" required>
                                <option value="1">Week 1 (Count Day to +6)</option>
                                <option value="2">Week 2 (+7 to +13)</option>
                                <option value="3">Week 3 (+14 to +20)</option>
                                <option value="4">Week 4 (+21 to +27)</option>
                            </select>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Week Start (Wed, optional override)</span>
                            <input class="ac-input b3c-num" type="date" name="weekStartsOn" value="">
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Week End (Tue, optional override)</span>
                            <input class="ac-input b3c-num" type="date" name="weekEndsOn" value="">
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Certificated Mentor</span>
                            <select class="ac-select" name="mentorUserId" required>
                                <option value="">Choose certificated mentor</option>
                                @if (dashboard.mentorOptions() != null)
                                    @for (CertificatedMentorOption m : dashboard.mentorOptions())
                                        <option value="${m.userId()}">${m.displayName()} (${m.credentialSummary()})</option>
                                    @endfor
                                @endif
                            </select>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Interaction Channel</span>
                            <select class="ac-select" name="channel" required>
                                @if (twiChannels != null)
                                    @for (Map.Entry<String, String> entry : twiChannels.entrySet())
                                        <option value="${entry.getKey()}">${entry.getValue()}</option>
                                    @endfor
                                @endif
                            </select>
                        </label>
                        <div class="ac-check-box">
                            <label class="ac-check-label">
                                <input type="checkbox" name="twoWayVerified" value="true" checked>
                                <span>Two-way student response verified</span>
                            </label>
                        </div>
                        <div class="ac-check-box">
                            <label class="ac-check-label">
                                <input type="checkbox" name="fourDayBreakWaiver" value="true">
                                <span>4+ consecutive scheduled break days waiver</span>
                            </label>
                        </div>
                        <label class="ac-field ac-form-grid__full">
                            <span class="ac-field__label">Course Content &amp; Progress Summary</span>
                            <textarea class="ac-textarea" name="courseContentSummary" maxlength="500" required placeholder="Document substantive course-content discussion, student response, or scheduled 4+ day break waiver details."></textarea>
                        </label>
                    </div>
                    <div class="ac-form-actions">
                        <span class="ac-field__hint">Leave Week Start/End blank to auto-calculate Wed–Tue dates from the active Count Day (${Section21fController.formatDate(dashboard.activeCountDate())}).</span>
                        <div class="ac-form-actions__group">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Record Interaction</button>
                        </div>
                    </div>
                </form>
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="s21f-twi-log-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="s21f-twi-log-title">@template.layout.icon(name = "history")Recent Two-Way Interaction Logs</h2>
                <span class="b3c-box__meta b3c-num">${twiLogCount} log(s)</span>
            </div>

            @if (dashboard.recentInteractions() == null || dashboard.recentInteractions().isEmpty())
                <p class="b3c-box__empty">No two-way interactions have been logged yet for students in this scope.</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table ac-table" data-no-row-select>
                        <caption class="b3c-sr-only">Recent Michigan Section 21f two-way interaction logs</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Count Week</th>
                                <th scope="col">Mentor</th>
                                <th scope="col">Channel &amp; Verification</th>
                                <th scope="col">Course Content Summary</th>
                                <th scope="col">Logged At</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (TwoWayInteractionView twi : dashboard.recentInteractions())
                                <tr>
                                    <th scope="row">
                                        <div class="ac-cell-stack">
                                            <a class="ac-link" href="/students/${twi.studentId()}/record" data-pii-blur>${twi.studentName()}</a>
                                            @if (twi.localId() != null && !twi.localId().isBlank())
                                                <span class="ac-cell-meta b3c-num" data-pii-blur>${twi.localId()}</span>
                                            @endif
                                        </div>
                                    </th>
                                    <td class="b3c-num">
                                        <div class="ac-cell-stack">
                                            <span class="ac-cell-primary">Week ${twi.countWeekNumber()}</span>
                                            <span class="ac-cell-meta">${Section21fController.formatShortRange(twi.weekStartsOn(), twi.weekEndsOn())}</span>
                                        </div>
                                    </td>
                                    <td>
                                        <div class="ac-cell-stack">
                                            <span class="ac-cell-primary">${twi.mentorName()}</span>
                                            @if (twi.mentorPic() != null && !twi.mentorPic().isBlank())
                                                <span class="ac-cell-meta b3c-num">PIC ${twi.mentorPic()}</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td>
                                        <div class="ac-cell-stack">
                                            <span class="ac-cell-meta">
                                                <span class="b3c-chip b3c-chip--info">${Section21fController.channelLabel(twi.channel())}</span>
                                                @if (twi.fourDayBreakWaiver())
                                                    <span class="b3c-chip b3c-chip--plan">4-Day Break Waiver</span>
                                                @elseif (twi.twoWayVerified())
                                                    <span class="b3c-chip b3c-chip--ok">2-Way Verified</span>
                                                @else
                                                    <span class="b3c-chip b3c-chip--warn">Unverified Attempt</span>
                                                @endif
                                            </span>
                                        </div>
                                    </td>
                                    <td>${twi.courseContentSummary()}</td>
                                    <td class="b3c-num">${Section21fController.formatTimestamp(twi.interactionAt())}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>
    </div>
    <script src="/js/student_picker.js" defer nonce="${cspNonce}"></script>
    `
)
