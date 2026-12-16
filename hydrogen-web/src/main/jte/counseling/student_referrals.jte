@import java.util.List
@import org.hydrogen.domain.counseling.CounselingAccessService.StudentCounselingAccess
@import org.hydrogen.domain.counseling.CounselingModels.ResolvedCounselor
@import org.hydrogen.domain.counseling.CounselingModels.SupportReferralRecord
@import org.hydrogen.domain.enrollment.Student
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentCounselingAccess access
@param ResolvedCounselor assignedCounselor = null
@param String edpHeaderStatus = "not_started"
@param boolean edpHeaderRequired = false
@param List<SupportReferralRecord> referrals
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Counseling · Referrals",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/students.css,/css/counseling.css",
    stepper = @`<a class="b3c-step" href="/students/${student.id()}/counseling">‹ Student counseling</a>`,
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
                @endif
            `
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), current = "counseling")`,
    main = @`
        <div class="cns-page cns-touch">
            @template.counseling.student_subnav(
                studentId = student.id(),
                current = "referrals",
                canViewTier2 = access.canViewTier2(),
                canAccessTier3 = access.canAccessTier3()
            )
            @if (notice != null && !notice.isBlank())
                <div class="cns-banner cns-banner--ok" role="status"><p class="cns-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="cns-banner cns-banner--danger" role="alert"><p class="cns-banner__title">${error}</p></div>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="sref-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="sref-list-title">504 and IEP evaluation referrals</h2>
                    <span class="b3c-box__meta b3c-num">${referrals.size()} referrals</span>
                </div>
                @if (referrals.isEmpty())
                    <p class="b3c-box__empty">No 504 or IEP referrals have been submitted for this student.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Student support referrals">
                        <table class="b3c-table-wide cns-stack">
                            <caption class="b3c-sr-only">504 and IEP evaluation referrals</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Submitted</th>
                                    <th scope="col">Type</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Concern summary</th>
                                    <th scope="col">Decision note</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var ref : referrals)
                                    !{String refStatus = ref.status() == null || ref.status().isBlank() ? "" : Character.toUpperCase(ref.status().charAt(0)) + ref.status().substring(1).replace('_', ' ');}
                                    <tr>
                                        <td class="b3c-num" data-label="Submitted">${ref.submittedAt().toString().substring(0, 10)}</td>
                                        <td data-label="Type">${"plan_504".equals(ref.referralType()) ? "Section 504" : "IEP evaluation"}</td>
                                        <td data-label="Status"><span class="b3c-chip">${refStatus}</span></td>
                                        <td data-label="Concern summary" data-pii-blur="true">${ref.concernSummary()}</td>
                                        <td data-label="Decision note" data-pii-blur="true">${ref.decisionNote() != null ? ref.decisionNote() : "—"}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (access.canManageConferencesPostsecondary())
                <section class="b3c-box" aria-labelledby="sref-add-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="sref-add-title">Submit 504 or IEP referral</h2>
                        <span class="b3c-box__meta">Snapshots active MTSS data automatically</span>
                    </div>
                    <form class="cns-form-grid" method="post" action="/students/${student.id()}/counseling/referrals">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="sr-type">Referral type</label>
                            <select class="app-field__select" id="sr-type" name="referralType" required>
                                <option value="plan_504">Section 504 evaluation</option>
                                <option value="iep_evaluation">IDEA / IEP evaluation</option>
                            </select>
                        </div>
                        <div class="app-field cns-form-grid__full">
                            <label class="app-field__label" for="sr-sum">Concern summary</label>
                            <textarea class="app-field__input app-field__input--multiline" id="sr-sum" name="concernSummary" rows="4" required></textarea>
                        </div>
                        <div class="cns-form-grid__full">
                            <button type="submit" class="app-button app-button--main">Submit referral</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
