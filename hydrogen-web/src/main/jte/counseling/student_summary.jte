@import org.hydrogen.domain.counseling.CounselingAccessService.StudentCounselingAccess
@import org.hydrogen.domain.counseling.CounselingModels.ResolvedCounselor
@import org.hydrogen.domain.counseling.CounselingModels.StudentCounselingSummaryView
@import org.hydrogen.domain.enrollment.Student
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentCounselingAccess access
@param ResolvedCounselor assignedCounselor = null
@param String edpHeaderStatus = "not_started"
@param boolean edpHeaderRequired = false
@param StudentCounselingSummaryView summary
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Counseling · Student",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/students.css,/css/counseling.css",
    stepper = @`<a class="b3c-step" href="/students/${student.id()}/record">‹ Student record</a>`,
    recordHeader = @`
        @template.layout.student_header(
            displayName = student.displayName(),
            generationCode = student.generationCode(),
            sisId = student.sisId(),
            stateId = student.stateStudentId(),
            gradeLevel = student.gradeLevel(),
            schoolName = student.schoolName(),
            status = student.status(),
            statusLabel = student.statusLabel(),
            preferredName = student.preferredFirstName(),
            compact = true,
            extraMeta = @`
                @if (assignedCounselor != null)
                    Counselor <b data-pii-blur="true">${assignedCounselor.counselorName()}</b>
                @else
                    Counselor <b>Unassigned</b>
                @endif
            `,
            extraFlags = @`
                @if (edpHeaderRequired)
                    @if ("reviewed_current_year".equals(edpHeaderStatus))
                        <span class="b3c-chip">EDP current</span>
                    @else
                        <span class="b3c-chip b3c-chip--warn">EDP needed</span>
                    @endif
                @endif
            `
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), current = "counseling")`,
    main = @`
        <div class="cns-page cns-touch">
            @template.counseling.student_subnav(
                studentId = student.id(),
                current = "summary",
                canViewTier2 = access.canViewTier2(),
                canAccessTier3 = access.canAccessTier3()
            )
            @if (notice != null && !notice.isBlank())
                <div class="cns-banner cns-banner--ok" role="status"><p class="cns-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="cns-banner cns-banner--danger" role="alert"><p class="cns-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Student counseling overview">
                <div>
                    <dt>Earned credits</dt>
                    <dd class="b3c-num">${summary.earnedCredits()}</dd>
                </div>
                <div>
                    <dt>Projected credits</dt>
                    <dd class="b3c-num">${summary.projectedCredits()}</dd>
                </div>
                <div class="${"reviewed_current_year".equals(summary.edp().status()) ? "cns-fig--ok" : (summary.edpRequired() ? "cns-fig--warn" : "")}">
                    <dt>7–12 EDP status</dt>
                    <dd>${"reviewed_current_year".equals(summary.edp().status()) ? "Reviewed" : ("in_progress".equals(summary.edp().status()) ? "In progress" : "Not started")}</dd>
                </div>
            </dl>

            <section class="b3c-box" aria-labelledby="cns-summary-edp-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cns-summary-edp-title">Counselor and EDP summary</h2>
                    <a class="app-button app-button--standard" href="/students/${student.id()}/counseling/edp">Open EDP</a>
                </div>
                <dl class="cns-dl">
                    <div>
                        <dt>Assigned counselor</dt>
                        <dd data-pii-blur="true">${summary.assignedCounselor() != null ? summary.assignedCounselor().counselorName() : "Unassigned"}</dd>
                    </div>
                    <div>
                        <dt>Assignment source</dt>
                        !{String assignSrc = summary.assignedCounselor() != null && summary.assignedCounselor().assignmentSource() != null && !summary.assignedCounselor().assignmentSource().isBlank() ? Character.toUpperCase(summary.assignedCounselor().assignmentSource().charAt(0)) + summary.assignedCounselor().assignmentSource().substring(1).replace('_', ' ') : "";}
                        <dd>${summary.assignedCounselor() != null ? assignSrc + " · " + summary.assignedCounselor().ruleOrReason() : "None"}</dd>
                    </div>
                    <div>
                        <dt>Primary career pathway</dt>
                        <dd>${summary.edp().primaryPathwayLabel() != null ? summary.edp().primaryPathwayLabel() : "Not selected"}</dd>
                    </div>
                    <div>
                        <dt>Postsecondary goal</dt>
                        <dd>${summary.edp().postsecondaryGoalLabel() != null ? summary.edp().postsecondaryGoalLabel() : "Not selected"}</dd>
                    </div>
                </dl>
            </section>

            @if (access.canViewTier2())
                <div class="b3c-cols">
                    <section class="b3c-box b3c-box--flush" aria-labelledby="cns-sum-conf-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="cns-sum-conf-title">Recent conferences</h2>
                            <a class="app-button app-button--text" href="/students/${student.id()}/counseling/conferences">View all</a>
                        </div>
                        @if (summary.recentConferences().isEmpty())
                            <p class="b3c-box__empty">No counseling conferences recorded yet.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Recent conferences">
                                <table class="b3c-table-wide cns-stack">
                                    <caption class="b3c-sr-only">Recent counseling conferences</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Date</th>
                                            <th scope="col">Method</th>
                                            <th scope="col">Topic</th>
                                            <th scope="col">Summary</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var c : summary.recentConferences())
                                            !{String methodLabel = c.contactMethod() == null || c.contactMethod().isBlank() ? "" : Character.toUpperCase(c.contactMethod().charAt(0)) + c.contactMethod().substring(1).replace('_', ' ');
                                              String topicLabel = c.topicCategory() == null || c.topicCategory().isBlank() ? "" : Character.toUpperCase(c.topicCategory().charAt(0)) + c.topicCategory().substring(1).replace('_', ' ');}
                                            <tr>
                                                <td class="b3c-num" data-label="Date">${c.occurredOn() != null ? c.occurredOn().toString() : "—"}</td>
                                                <td data-label="Method">${methodLabel}</td>
                                                <td data-label="Topic">${topicLabel}</td>
                                                <td data-label="Summary" data-pii-blur="true">${c.summary()}</td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>

                    <section class="b3c-box" aria-labelledby="cns-sum-side-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="cns-sum-side-title">Postsecondary and referrals</h2>
                        </div>
                        <dl class="cns-dl">
                            <div>
                                <dt>Postsecondary milestones</dt>
                                <dd class="b3c-num">${summary.milestones().size()}</dd>
                            </div>
                            <div>
                                <dt>504 / IEP referrals</dt>
                                <dd class="b3c-num">${summary.referrals().size()}</dd>
                            </div>
                        </dl>
                        <div class="cns-actions-row">
                            <a class="app-button app-button--standard" href="/students/${student.id()}/counseling/postsecondary">Postsecondary</a>
                            <a class="app-button app-button--standard" href="/students/${student.id()}/counseling/referrals">Referrals</a>
                        </div>
                    </section>
                </div>
            @endif
        </div>
    `
)
