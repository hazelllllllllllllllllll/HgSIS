@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedEvaluation
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedReferral
@import org.hydrogen.web.sped.SpedLabels
@import org.hydrogen.web.sped.SpedWeb.StudentOption
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<SpedReferral> referrals
@param List<SpedEvaluation> evaluations
@param List<StudentOption> studentOptions = List.of()
@param String statusFilter
@param boolean canManageEvaluations
@param int awaitingConsentCount
@param int activeMetCount
@param int overdueEvalCount
@param String notice
@param boolean canViewCaseload = true
@param boolean canViewCompliance = true
@param boolean canViewReferrals = true
@param boolean canViewMdr = false
@param boolean canViewServices = false
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
@param boolean canViewEl = false
@param boolean canViewPrograms = false
@param boolean canViewStability = false
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = false
@param boolean canManageSettings = false
<%-- Child Find referral queue, Counseling MTSS / IRIP handoff, and active REED / MET evaluations. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Ed · Referrals & Evaluations",
    districtName = districtName,
    schoolName = "Special Education",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    heading = "Referrals and evaluations",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${referrals.size()}</b> referral(s) · <b class="b3c-num">${evaluations.size()}</b> evaluation(s)</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/sped/deadlines">@template.layout.icon(name = "timer")Compliance deadlines</a>`,
    pivots = @`
        @template.sped.pivots(
            current = "referrals",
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

            <dl class="b3c-figures" aria-label="Referrals and evaluations summary">
                <div>
                    <dt>Referrals in view</dt>
                    <dd class="b3c-num">${referrals.size()}</dd>
                </div>
                <div class="${awaitingConsentCount > 0 ? "sped-fig--warn" : "sped-fig--ok"}">
                    <dt>Awaiting REED or consent</dt>
                    <dd class="b3c-num">${awaitingConsentCount}</dd>
                </div>
                <div>
                    <dt>Active 30-day MET clocks</dt>
                    <dd class="b3c-num">${activeMetCount}</dd>
                </div>
                <div class="${overdueEvalCount > 0 ? "sped-fig--danger" : "sped-fig--ok"}">
                    <dt>Past evaluation deadline</dt>
                    <dd class="b3c-num">${overdueEvalCount}</dd>
                </div>
            </dl>

            <form method="get" action="/sped/referrals" class="b3c-filter" role="search" aria-label="Filter referrals">
                <div class="app-field">
                    <label class="app-field__label" for="ref-status">Referral status</label>
                    <select id="ref-status" class="app-field__select" name="status">
                        <option value="all" selected="${"all".equalsIgnoreCase(statusFilter)}">All statuses</option>
                        <option value="received" selected="${"received".equalsIgnoreCase(statusFilter)}">Received</option>
                        <option value="reed_in_progress" selected="${"reed_in_progress".equalsIgnoreCase(statusFilter)}">REED in progress</option>
                        <option value="consent_requested" selected="${"consent_requested".equalsIgnoreCase(statusFilter)}">Consent requested</option>
                        <option value="evaluating" selected="${"evaluating".equalsIgnoreCase(statusFilter)}">Evaluating</option>
                        <option value="completed" selected="${"completed".equalsIgnoreCase(statusFilter)}">Completed</option>
                        <option value="declined_pwn_issued" selected="${"declined_pwn_issued".equalsIgnoreCase(statusFilter)}">Declined (PWN issued)</option>
                        <option value="withdrawn" selected="${"withdrawn".equalsIgnoreCase(statusFilter)}">Withdrawn</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--text" href="/sped/referrals">Reset</a>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="referrals-queue-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="referrals-queue-title">Child Find referral queue</h2>
                    <span class="b3c-box__meta b3c-num">${referrals.size()} referral(s)</span>
                </div>
                @if (referrals.isEmpty())
                    <p class="b3c-box__empty">No Child Find referrals match the current filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="referrals-queue-title">
                        <table class="b3c-table-wide sped-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Child Find referrals</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Track</th>
                                    <th scope="col">Source</th>
                                    <th scope="col">Received</th>
                                    <th scope="col">10-day response due</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var ref : referrals)
                                    <tr>
                                        <td class="admin-list__name" data-label="Student">
                                            <span data-pii-blur>${ref.studentDisplayName()}</span>
                                            <span class="sped-subline"><span class="b3c-num" data-pii-blur>${ref.studentSisId()}</span> · ${ref.schoolName()}</span>
                                        </td>
                                        <td data-label="Track">${SpedLabels.referralTrack(ref.referralTrack())}</td>
                                        <td data-label="Source">
                                            @if (ref.counselingReferralId() != null)
                                                <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "route")From MTSS / IRIP</span>
                                            @else
                                                ${SpedLabels.referralSource(ref.referralSource())}
                                            @endif
                                        </td>
                                        <td class="b3c-num" data-label="Received">${ref.receivedOn() != null ? ref.receivedOn().toString() : "—"}</td>
                                        <td class="b3c-num" data-label="Response due">${ref.responseDueOn() != null ? ref.responseDueOn().toString() : "—"}</td>
                                        <td data-label="Status"><span class="b3c-chip">${SpedLabels.referralStatus(ref.status())}</span></td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            @if (canManageEvaluations)
                                                <form method="post" action="/students/${ref.studentId()}/sped/evaluations" class="sped-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="referralId" value="${ref.id()}">
                                                    <input type="hidden" name="evaluationType" value="${"section_504".equalsIgnoreCase(ref.referralTrack()) ? "initial_504" : "initial_iep"}">
                                                    <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "assignment")Start REED / Eval</button>
                                                </form>
                                            @else
                                                <a class="app-button app-button--text" href="/students/${ref.studentId()}/sped">Student plans</a>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (!evaluations.isEmpty())
                <section class="b3c-box b3c-box--flush" aria-labelledby="evals-queue-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="evals-queue-title">Active and recent evaluations</h2>
                        <span class="b3c-box__meta b3c-num">${evaluations.size()} evaluation(s)</span>
                    </div>
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="evals-queue-title">
                        <table class="b3c-table-wide sped-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Active and recent evaluations</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Type</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Consent received</th>
                                    <th scope="col">Statutory due date</th>
                                    <th scope="col">Eligibility</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var ev : evaluations)
                                    <tr>
                                        <td class="admin-list__name" data-label="Student">
                                            <span data-pii-blur>${ev.studentLastName()}, ${ev.studentFirstName()}</span>
                                            <span class="sped-subline"><span class="b3c-num" data-pii-blur>${ev.studentSisId()}</span> · ${ev.schoolName()}</span>
                                        </td>
                                        <td data-label="Type">${SpedLabels.evaluationType(ev.evaluationType())}</td>
                                        <td data-label="Status"><span class="b3c-chip">${SpedLabels.evaluationStatus(ev.status())}</span></td>
                                        <td class="b3c-num" data-label="Consent received">${ev.parentConsentReceivedOn() != null ? ev.parentConsentReceivedOn().toString() : "Pending"}</td>
                                        <td class="b3c-num" data-label="Statutory due">${ev.effectiveDueOn() != null ? ev.effectiveDueOn().toString() : "—"}</td>
                                        <td data-label="Eligibility">${SpedLabels.evaluationOutcome(ev.eligibilityOutcome())}</td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <a class="app-button app-button--text" href="/students/${ev.studentId()}/sped/evaluations/${ev.id()}">Open evaluation</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                </section>
            @endif

            <section class="b3c-box" aria-labelledby="new-referral-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="new-referral-title">Record new Child Find referral</h2>
                    <span class="b3c-box__meta">Starts the MARSE 10-school-day written notice clock</span>
                </div>
                <form method="post" action="/sped/referrals" class="sped-form-grid">
                    @template.layout.csrf()
                    <div class="app-field" data-student-picker data-picker-placeholder="Type student name or Local ID">
                        <label class="app-field__label" for="nr-student-id">Student</label>
                        <select id="nr-student-id" class="app-field__select" name="studentId" required data-pii-blur>
                            <option value="">Choose a student</option>
                            @for (var st : studentOptions)
                                <option value="${st.id()}" data-school-id="${st.schoolId()}">${st.displayName()} · ${st.sisId()}@if (st.gradeLevel() != null && !st.gradeLevel().isBlank()) · Gr ${st.gradeLevel()}@endif · ${st.schoolName()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="nr-received">Referral received date</label>
                        <input id="nr-received" class="app-field__input b3c-num" type="date" name="receivedOn">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="nr-track">Referral track</label>
                        <select id="nr-track" class="app-field__select" name="referralTrack" required>
                            <option value="idea_initial">Initial IDEA IEP evaluation</option>
                            <option value="idea_reeval">IDEA re-evaluation</option>
                            <option value="section_504">Initial Section 504 evaluation</option>
                            <option value="early_on_part_c">Early On / Part C transition</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="nr-source">Referral source</label>
                        <select id="nr-source" class="app-field__select" name="referralSource" required>
                            <option value="parent_request">Parent / guardian written request</option>
                            <option value="teacher_staff">Classroom teacher / staff</option>
                            <option value="counseling_mtss">Counseling MTSS / IRIP handoff</option>
                            <option value="transfer_in">Transfer-in student</option>
                            <option value="outside_agency">Outside agency</option>
                            <option value="early_on">Early On</option>
                        </select>
                    </div>
                    <div class="app-field sped-form-grid__full">
                        <label class="app-field__label" for="nr-reason">Referral reason and pre-referral summary</label>
                        <textarea id="nr-reason" class="app-field__input app-field__input--multiline" name="reasonSummary" rows="3" maxlength="2000" required></textarea>
                    </div>
                    <div class="sped-actions-row sped-form-grid__full">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Create Child Find referral</button>
                    </div>
                </form>
            </section>
            <script src="/js/student_picker.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
        </div>
    `
)
