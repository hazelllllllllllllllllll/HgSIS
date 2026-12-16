@import java.util.List
@import org.hydrogen.domain.counseling.CounselingAccessService.StudentCounselingAccess
@import org.hydrogen.domain.counseling.CounselingModels.PostsecondaryMilestoneRecord
@import org.hydrogen.domain.counseling.CounselingModels.ResolvedCounselor
@import org.hydrogen.domain.enrollment.Student
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentCounselingAccess access
@param ResolvedCounselor assignedCounselor = null
@param String edpHeaderStatus = "not_started"
@param boolean edpHeaderRequired = false
@param List<PostsecondaryMilestoneRecord> milestones
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Counseling · Postsecondary",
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
                current = "postsecondary",
                canViewTier2 = access.canViewTier2(),
                canAccessTier3 = access.canAccessTier3()
            )
            @if (notice != null && !notice.isBlank())
                <div class="cns-banner cns-banner--ok" role="status"><p class="cns-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="cns-banner cns-banner--danger" role="alert"><p class="cns-banner__title">${error}</p></div>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="ps-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ps-list-title">Postsecondary, FAFSA and scholarship milestones</h2>
                    <span class="b3c-box__meta b3c-num">${milestones.size()} milestones</span>
                </div>
                @if (milestones.isEmpty())
                    <p class="b3c-box__empty">No postsecondary milestones tracked yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Postsecondary milestones">
                        <table class="b3c-table-wide cns-stack">
                            <caption class="b3c-sr-only">Postsecondary, FAFSA and scholarship milestones</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Type</th>
                                    <th scope="col">Institution or program</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Target date</th>
                                    <th scope="col" class="b3c-table-wide__num">Award (USD)</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var m : milestones)
                                    !{String msType = "fafsa".equalsIgnoreCase(m.milestoneType()) ? "FAFSA" : (m.milestoneType() == null || m.milestoneType().isBlank() ? "" : Character.toUpperCase(m.milestoneType().charAt(0)) + m.milestoneType().substring(1).replace('_', ' '));
                                      String msStatus = m.status() == null || m.status().isBlank() ? "" : Character.toUpperCase(m.status().charAt(0)) + m.status().substring(1).replace('_', ' ');}
                                    <tr>
                                        <td data-label="Type">${msType}</td>
                                        <td data-label="Institution or program">${m.institutionOrProgram()}</td>
                                        <td data-label="Status"><span class="b3c-chip">${msStatus}</span></td>
                                        <td class="b3c-num" data-label="Target date">${m.targetDate() != null ? m.targetDate().toString() : "—"}</td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Award (USD)">${m.awardAmountUsd() != null ? "$" + m.awardAmountUsd() : "—"}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (access.canManageConferencesPostsecondary())
                <section class="b3c-box" aria-labelledby="ps-add-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ps-add-title">Add milestone</h2>
                    </div>
                    <form class="cns-form-grid" method="post" action="/students/${student.id()}/counseling/postsecondary">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="ps-type">Milestone type</label>
                            <select class="app-field__select" id="ps-type" name="milestoneType" required>
                                <option value="college_application">College application</option>
                                <option value="fafsa">FAFSA</option>
                                <option value="scholarship">Scholarship</option>
                                <option value="cte_credential">CTE credential</option>
                                <option value="dual_enrollment">Dual enrollment</option>
                                <option value="work_based_learning">Work-based learning</option>
                                <option value="military_enlistment">Military enlistment</option>
                                <option value="recommendation_letter">Recommendation letter</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ps-status">Status</label>
                            <select class="app-field__select" id="ps-status" name="status" required>
                                <option value="planned">Planned</option>
                                <option value="in_progress">In progress</option>
                                <option value="submitted">Submitted</option>
                                <option value="accepted">Accepted</option>
                                <option value="completed">Completed</option>
                                <option value="awarded">Awarded</option>
                                <option value="declined">Declined</option>
                            </select>
                        </div>
                        <div class="app-field cns-form-grid__full">
                            <label class="app-field__label" for="ps-inst">Institution or program</label>
                            <input class="app-field__input" id="ps-inst" name="institutionOrProgram" type="text" required maxlength="200">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ps-target">Target date</label>
                            <input class="app-field__input b3c-num" id="ps-target" name="targetDate" type="date">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ps-award">Award amount (USD, optional)</label>
                            <input class="app-field__input b3c-num" id="ps-award" name="awardAmountUsd" type="text" inputmode="decimal" placeholder="2500.00">
                        </div>
                        <div class="app-field cns-form-grid__full">
                            <label class="app-field__label" for="ps-notes">Notes (optional)</label>
                            <input class="app-field__input" id="ps-notes" name="notes" type="text" maxlength="500">
                        </div>
                        <div class="cns-form-grid__full">
                            <button type="submit" class="app-button app-button--main">Save milestone</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
