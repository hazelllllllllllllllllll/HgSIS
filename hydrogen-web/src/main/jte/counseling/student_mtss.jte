@import java.util.List
@import org.hydrogen.domain.counseling.CounselingAccessService.StudentCounselingAccess
@import org.hydrogen.domain.counseling.CounselingModels.ResolvedCounselor
@import org.hydrogen.domain.counseling.CounselingPhase2Models.MtssPlanSummary
@import org.hydrogen.domain.enrollment.Student
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentCounselingAccess access
@param ResolvedCounselor assignedCounselor = null
@param List<MtssPlanSummary> plans
@param boolean canManageMtss = false
@param String todayIso = ""
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Counseling · MTSS",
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
            `
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), current = "counseling")`,
    main = @`
        <div class="cns-page cns-touch">
            @template.counseling.student_subnav(
                studentId = student.id(),
                current = "mtss",
                canViewTier2 = access.canViewTier2(),
                canAccessTier3 = access.canAccessTier3()
            )
            @if (error != null && !error.isBlank())
                <div class="cns-banner cns-banner--danger" role="alert"><p class="cns-banner__title">${error}</p></div>
            @elseif (notice != null && !notice.isBlank())
                <div class="cns-banner cns-banner--ok" role="status"><p class="cns-banner__title">${notice}</p></div>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="stu-mtss-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stu-mtss-title">Active and historical MTSS / IRIP plans</h2>
                    @if (canManageMtss)
                        <a class="app-button app-button--standard" href="/counseling/mtss?studentId=${student.id()}#new-plan-box">@template.layout.icon(name = "add")Start plan</a>
                    @endif
                </div>
                @if (plans.isEmpty())
                    <p class="b3c-box__empty">No MTSS or Read by Grade Three IRIP plans recorded for this student.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Student MTSS plans">
                        <table class="b3c-table-wide cns-stack">
                            <caption class="b3c-sr-only">Active and historical MTSS and IRIP plans</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Tier and domain</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Goal and classroom supports</th>
                                    <th scope="col">Latest probe</th>
                                    <th scope="col" class="b3c-table-wide__num">Fidelity</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var p : plans)
                                    <tr>
                                        <td data-label="Tier and domain">
                                            <span class="b3c-chip ${"tier_3".equals(p.tier()) ? "b3c-chip--warn" : "b3c-chip--info"}">${p.tierLabel()}</span>
                                            <span class="cns-subline">${p.domainLabel()}</span>
                                        </td>
                                        <td data-label="Status"><span class="b3c-chip">${p.statusLabel()}</span></td>
                                        <td data-label="Goal and classroom supports" data-pii-blur="true">
                                            ${p.goalStatement()}
                                            @if (p.classroomSupportsSummary() != null && !p.classroomSupportsSummary().isBlank())
                                                <span class="cns-subline">Classroom supports: ${p.classroomSupportsSummary()}</span>
                                            @endif
                                        </td>
                                        <td data-label="Latest probe">
                                            <span class="b3c-num">${p.latestProbeDate() != null ? p.latestProbeDate().toString() : "None"}</span>
                                            <span class="cns-subline">${p.latestTrendLabel()}</span>
                                        </td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Fidelity">${p.fidelityDeliveryPct() != null ? p.fidelityDeliveryPct().toPlainString() + "%" : "—"}</td>
                                        <td class="b3c-table-wide__actions" data-label="Actions">
                                            <a href="/counseling/mtss/${p.planId()}">Open</a>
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
