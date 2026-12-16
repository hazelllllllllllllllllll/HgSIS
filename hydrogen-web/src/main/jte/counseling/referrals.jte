@import java.util.List
@import org.hydrogen.domain.counseling.CounselingModels.ReferralsQueueView
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param ReferralsQueueView queue
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param String selectedStatus = "all"
@param boolean canOpenCaseload = false
@param boolean canOpenEws = false
@param boolean canOpenMtss = false
@param boolean canOpenEdp = false
@param boolean canOpenReferrals = true
@param boolean canOpenRules = false
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Counseling · Referrals",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Counseling",
    heading = "Counseling",
    stepper = @`<span class="b3c-list-meta">${schoolName} · Section 504 and IEP evaluation referral handoffs</span>`,
    pivots = @`
        @template.counseling.pivots(
            current = "referrals",
            canOpenCaseload = canOpenCaseload,
            canOpenEws = canOpenEws,
            canOpenMtss = canOpenMtss,
            canOpenEdp = canOpenEdp,
            canOpenReferrals = canOpenReferrals,
            canOpenRules = canOpenRules
        )
    `,
    extraCss = "/css/counseling.css",
    main = @`
        <div class="cns-page cns-touch">
            @if (notice != null && !notice.isBlank())
                <div class="cns-banner cns-banner--ok" role="status"><p class="cns-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="cns-banner cns-banner--danger" role="alert"><p class="cns-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Referrals summary">
                <div class="${queue.awaitingReviewCount() > 0 ? "cns-fig--warn" : "cns-fig--ok"}">
                    <dt>Awaiting review</dt>
                    <dd class="b3c-num">${queue.awaitingReviewCount()}</dd>
                </div>
                <div>
                    <dt>Sent to special education</dt>
                    <dd class="b3c-num">${queue.sentToSpecialEdCount()}</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/counseling/referrals">
                @if (schools.size() > 1)
                    <div class="app-field">
                        <label class="app-field__label" for="ref-school">School</label>
                        <select class="app-field__select" id="ref-school" name="schoolId">
                            <option value="">All schools</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <div class="app-field">
                    <label class="app-field__label" for="ref-status">Status</label>
                    <select class="app-field__select" id="ref-status" name="status">
                        <option value="all" selected="${"all".equals(selectedStatus)}">All</option>
                        <option value="submitted" selected="${"submitted".equals(selectedStatus)}">Submitted</option>
                        <option value="under_review" selected="${"under_review".equals(selectedStatus)}">Under review</option>
                        <option value="accepted_plan_started" selected="${"accepted_plan_started".equals(selectedStatus)}">Accepted · plan started</option>
                        <option value="declined_continue_mtss" selected="${"declined_continue_mtss".equals(selectedStatus)}">Continue MTSS</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="ref-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ref-table-title">504 and IEP referral handoffs</h2>
                    <span class="b3c-box__meta b3c-num">${queue.referrals().size()} shown</span>
                </div>
                @if (queue.referrals().isEmpty())
                    <p class="b3c-box__empty">No support referrals match the selected filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Referrals table">
                        <table class="b3c-table-wide cns-stack">
                            <caption class="b3c-sr-only">Student support referrals</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Type</th>
                                    <th scope="col">Submitted</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var ref : queue.referrals())
                                    <tr>
                                        <td data-label="Student">
                                            <a href="/students/${ref.studentId()}/counseling/referrals" data-pii-blur="true">${ref.studentDisplayName()}</a>
                                            <span class="cns-subline">ID <span class="b3c-num" data-pii-blur="true">${ref.sisId()}</span> · ${ref.schoolName()}</span>
                                        </td>
                                        <td data-label="Type">${"plan_504".equals(ref.referralType()) ? "Section 504" : "IEP evaluation"}</td>
                                        <td class="b3c-num" data-label="Submitted">${ref.submittedAt().toString().substring(0, 10)}</td>
                                        <td data-label="Status">
                                            @if ("submitted".equals(ref.status()))
                                                <span class="b3c-chip b3c-chip--warn">Submitted</span>
                                            @elseif ("under_review".equals(ref.status()))
                                                <span class="b3c-chip b3c-chip--info">Under review</span>
                                            @elseif ("accepted_plan_started".equals(ref.status()))
                                                <span class="b3c-chip b3c-chip--ok">Accepted</span>
                                            @else
                                                <span class="b3c-chip">${ref.status()}</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Actions">
                                            <a href="/students/${ref.studentId()}/counseling/referrals">Open</a>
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
