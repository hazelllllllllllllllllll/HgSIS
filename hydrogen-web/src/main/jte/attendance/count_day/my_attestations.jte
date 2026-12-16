@import java.util.List
@import org.hydrogen.domain.attendance.CountDayAuditModels.FrozenSectionMark
@import org.hydrogen.domain.attendance.CountDayAuditModels.TeacherPendingAttestation
@import org.hydrogen.web.attendance.CountDayAuditController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param List<TeacherPendingAttestation> sections
@param boolean canViewAudit = false
@param boolean showMyAttestations = true
@param String notice = null
@param String error = null
!{
    int totalCount = sections == null ? 0 : sections.size();
    int certifiedCount = sections == null ? 0 : (int) sections.stream().filter(TeacherPendingAttestation::alreadyAttested).count();
    int awaitingCount = Math.max(0, totalCount - certifiedCount);
}
@template.layout.b3c_shell(
    pageTitle = "Certify My Count Day Classes",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Count Day Audit",
    heading = "Teacher Electronic Attestation Desk",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.attendance.count_day.pivots(activeTab = "my_attestations", canViewAudit = canViewAudit, showMyAttestations = showMyAttestations)`,
    main = @`
    <div class="cda-page">
        @if (notice != null && !notice.isBlank())
            <div class="cda-banner cda-banner--ok" role="status" data-toast>
                <div class="cda-banner__body">
                    @template.layout.icon(name = "check_circle")
                    <div>
                        <p class="cda-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="cda-banner cda-banner--danger" role="alert">
                <div class="cda-banner__body">
                    @template.layout.icon(name = "error")
                    <div>
                        <p class="cda-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <dl class="b3c-figures" aria-label="My Count Day attestation summary">
            <div class="cda-fig--accent">
                <dt>Assigned Sections</dt>
                <dd class="b3c-num">${totalCount} <small>active Count Day sections</small></dd>
            </div>
            <div class="cda-fig--ok">
                <dt>Certified</dt>
                <dd class="b3c-num">${certifiedCount} <small>electronically signed</small></dd>
            </div>
            <div class="${awaitingCount > 0 ? "cda-fig--warn" : "cda-fig--neutral"}">
                <dt>Awaiting Certification</dt>
                <dd class="b3c-num">${awaitingCount} <small>requires teacher sign-off</small></dd>
            </div>
        </dl>

        @if (sections == null || sections.isEmpty())
            <section class="b3c-box">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">@template.layout.icon(name = "school")No Sections Awaiting Count Day Certification</h2>
                </div>
                <p class="b3c-box__empty">You have no assigned attendance sections in an open Count Day audit cycle right now.</p>
            </section>
        @else
            <div class="cda-attest-grid">
                @for (TeacherPendingAttestation sec : sections)
                    <article class="cda-section-card ${sec.alreadyAttested() ? "cda-section-card--signed" : ""}">
                        <div class="cda-section-card__head">
                            <div>
                                <h2 class="cda-section-card__title">${sec.courseCode()}-${sec.sectionNumber()} · ${sec.courseTitle()}</h2>
                                <p class="cda-section-card__sub">${sec.schoolName()} · ${sec.periodLabel() != null && !sec.periodLabel().isBlank() ? sec.periodLabel() : "Daily"} · ${sec.cycleLabel()} (${sec.countDate().toString()})</p>
                            </div>
                            <div class="cda-counts">
                                <span class="cda-count-pill">Enrolled ${sec.enrolledCount()}</span>
                                <span class="cda-count-pill cda-count-pill--present">P ${sec.presentCount()}</span>
                                <span class="cda-count-pill cda-count-pill--absent">A ${sec.absentCount()}</span>
                                <span class="cda-count-pill cda-count-pill--tardy">T ${sec.tardyCount()}</span>
                                @if (sec.alreadyAttested())
                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "verified")Certified</span>
                                @else
                                    <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")Awaiting Certification</span>
                                @endif
                            </div>
                        </div>

                        <div class="cda-section-card__body">
                            @if (sec.frozenMarks() == null || sec.frozenMarks().isEmpty())
                                <p class="b3c-box__empty">No roster marks recorded for this section on Count Day.</p>
                            @else
                                <div class="cda-table-scroll">
                                    <table class="b3c-table-wide cda-table" data-no-row-select>
                                        <caption class="b3c-sr-only">Frozen Count Day attendance marks for ${sec.courseCode()}-${sec.sectionNumber()}</caption>
                                        <thead>
                                            <tr>
                                                <th scope="col">Student</th>
                                                <th scope="col">Local ID</th>
                                                <th scope="col">Count Day Mark</th>
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for (FrozenSectionMark mark : sec.frozenMarks())
                                                <tr>
                                                    <th scope="row" data-pii-blur>${mark.studentName()}</th>
                                                    <td class="b3c-num" data-pii-blur>${mark.localId() != null && !mark.localId().isBlank() ? mark.localId() : "—"}</td>
                                                    <td>
                                                        <code class="cda-code">${mark.markCode() != null && !mark.markCode().isBlank() ? mark.markCode() : "—"}</code>
                                                        <span class="cda-cell-meta">${mark.markLabel() != null ? mark.markLabel() : ""}</span>
                                                    </td>
                                                </tr>
                                            @endfor
                                        </tbody>
                                    </table>
                                </div>
                            @endif

                            <div class="cda-cert-statement">
                                <strong>Michigan Pupil Accounting Electronic Certification:</strong> By certifying below, I attest that the Count Day attendance marks shown above for ${sec.courseCode()}-${sec.sectionNumber()} on ${sec.countDate().toString()} are accurate and complete to the best of my knowledge for state pupil membership auditing.
                            </div>
                        </div>

                        <div class="cda-section-card__foot">
                            @if (sec.alreadyAttested())
                                <div class="cda-hash">
                                    @template.layout.icon(name = "verified")
                                    <span>Verified SHA-256 ${CountDayAuditController.shortHash(sec.snapshotSha256())}</span>
                                </div>
                                <span class="cda-cell-meta b3c-num">Signed ${CountDayAuditController.formatTimestamp(sec.attestedAt())}</span>
                            @else
                                <span class="cda-cell-meta">A cryptographic SHA-256 snapshot digest and timestamp will be stored upon certification.</span>
                                <form method="post" action="/attendance/count-day/audits/${sec.auditId()}/sections/${sec.sectionId()}/attest" class="cda-inline-form">
                                    @template.layout.csrf()
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "verified")Certify Count Day Attendance</button>
                                </form>
                            @endif
                        </div>
                    </article>
                @endfor
            </div>
        @endif
    </div>
    `
)
