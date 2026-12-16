@import org.hydrogen.domain.attendance.CountDayAuditModels.CountDayAuditSummary
@import org.hydrogen.domain.attendance.CountDayAuditModels.CountDayWorkbenchSnapshot
@import org.hydrogen.domain.attendance.CountDayAuditModels.TeacherAttestationView
@import org.hydrogen.web.attendance.CountDayAuditController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param CountDayWorkbenchSnapshot snapshot
@param boolean canViewAudit = true
@param boolean showMyAttestations = true
@param String notice = null
@param String error = null
!{
    CountDayAuditSummary selected = snapshot.selectedAudit();
    boolean isLocked = selected != null && "locked".equalsIgnoreCase(selected.status());
    int totalSections = snapshot.attestations().size();
    int signedSections = (int) snapshot.attestations().stream().filter(TeacherAttestationView::attested).count();
    int cosignedSections = (int) snapshot.attestations().stream().filter(TeacherAttestationView::principalCosigned).count();
    int pendingSections = Math.max(0, totalSections - signedSections);
}
@template.layout.b3c_shell(
    pageTitle = "Teacher Count Day Attestations",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Count Day Audit",
    heading = "Teacher Attestations & Principal Co-Sign",
    extraCss = extraCss,
    stepper = @`<span class="b3c-list-meta">Year <b class="b3c-num">${snapshot.currentSchoolYearName()}</b></span>`,
    pivots = @`@template.attendance.count_day.pivots(activeTab = "attestations", canViewAudit = canViewAudit, showMyAttestations = showMyAttestations)`,
    headerActions = @`
        @if (selected != null)
            <a class="app-button app-button--standard" href="/attendance/count-day/audits/${selected.id()}/binder.pdf" data-no-boost>@template.layout.icon(name = "picture_as_pdf")Download ISD Audit Binder PDF</a>
        @endif
    `,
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

        @if (selected != null)
            <dl class="b3c-figures" aria-label="Teacher attestation progress">
                <div class="cda-fig--accent">
                    <dt>Audited Sections</dt>
                    <dd class="b3c-num">${totalSections} <small>${selected.cycleLabel()}</small></dd>
                </div>
                <div class="cda-fig--ok">
                    <dt>Teacher Signed</dt>
                    <dd class="b3c-num">${signedSections} <small>of ${totalSections} sections</small></dd>
                </div>
                <div class="${pendingSections > 0 ? "cda-fig--warn" : "cda-fig--neutral"}">
                    <dt>Pending Teacher Signature</dt>
                    <dd class="b3c-num">${pendingSections} <small>chase list remaining</small></dd>
                </div>
                <div class="cda-fig--indigo">
                    <dt>Principal Co-Signed</dt>
                    <dd class="b3c-num">${cosignedSections} <small>of ${signedSections} signed sections</small></dd>
                </div>
            </dl>
        @endif

        @if (snapshot.audits().size() > 1)
            <section class="cda-toolbar" aria-label="Select audit cycle">
                <form method="get" action="/attendance/count-day/attestations" class="cda-inline-form">
                    <label class="cda-field cda-field--compact">
                        <span class="cda-field__label">Audit Cycle</span>
                        <select class="cda-select" name="auditId">
                            @for (CountDayAuditSummary audit : snapshot.audits())
                                <option value="${audit.id()}" selected="${selected != null && selected.id() == audit.id()}">${audit.cycleLabel()} (${audit.countDate().toString()}) · ${audit.status()}</option>
                            @endfor
                        </select>
                    </label>
                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "sync")Load Cycle</button>
                </form>
            </section>
        @endif

        @if (selected == null)
            <section class="b3c-box">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">@template.layout.icon(name = "fact_check")No Audit Cycle Active</h2>
                </div>
                <p class="b3c-box__empty">Create a Fall or Spring Count Day audit snapshot on the Audit Workbench first to track teacher attestations.</p>
            </section>
        @else
            <section class="b3c-box b3c-box--flush" aria-labelledby="cda-chase-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cda-chase-title">@template.layout.icon(name = "verified")Section Attestation Chase List · ${selected.cycleLabel()}</h2>
                    <span class="b3c-box__meta b3c-num">Count Date ${selected.countDate().toString()} · ${signedSections} signed / ${pendingSections} pending</span>
                </div>

                @if (snapshot.attestations().isEmpty())
                    <p class="b3c-box__empty">No active attendance-taking sections are registered for this Count Day audit cycle.</p>
                @else
                    <div class="cda-table-scroll">
                        <table class="b3c-table-wide cda-table" data-no-row-select>
                            <caption class="b3c-sr-only">Teacher Count Day attestation chase list</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Course &amp; Section</th>
                                    <th scope="col">School &amp; Period</th>
                                    <th scope="col">Teacher</th>
                                    <th scope="col">Count Day Marks</th>
                                    <th scope="col">Teacher Attestation</th>
                                    <th scope="col" class="b3c-table-wide__actions">Principal Co-Sign</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (TeacherAttestationView att : snapshot.attestations())
                                    <tr>
                                        <th scope="row">
                                            <div class="cda-cell-stack">
                                                <span class="cda-cell-primary">${att.courseCode()}-${att.sectionNumber()} · ${att.courseTitle()}</span>
                                                @if (att.snapshotSha256() != null && !att.snapshotSha256().isBlank())
                                                    <span class="cda-cell-meta">SHA-256 <code class="cda-code b3c-num">${CountDayAuditController.shortHash(att.snapshotSha256())}</code></span>
                                                @endif
                                            </div>
                                        </th>
                                        <td>
                                            <div class="cda-cell-stack">
                                                <span class="cda-cell-primary">${att.schoolName()}</span>
                                                <span class="cda-cell-meta">${att.periodLabel() != null && !att.periodLabel().isBlank() ? att.periodLabel() : "Daily"}</span>
                                            </div>
                                        </td>
                                        <td>
                                            <span class="cda-cell-primary">${att.teacherName() != null && !att.teacherName().isBlank() ? att.teacherName() : "Unassigned"}</span>
                                        </td>
                                        <td>
                                            <div class="cda-counts">
                                                <span class="cda-count-pill cda-count-pill--present">P ${att.presentCount()}</span>
                                                <span class="cda-count-pill cda-count-pill--absent">A ${att.absentCount()}</span>
                                                <span class="cda-count-pill cda-count-pill--tardy">T ${att.tardyCount()}</span>
                                            </div>
                                        </td>
                                        <td>
                                            @if (att.attested())
                                                <div class="cda-cell-stack">
                                                    <div>
                                                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "verified")Signed</span>
                                                    </div>
                                                    <span class="cda-cell-meta b3c-num">${CountDayAuditController.formatTimestamp(att.attestedAt())}</span>
                                                </div>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")Pending</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            @if (att.principalCosigned())
                                                <div class="cda-cell-stack">
                                                    <div>
                                                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check_circle")Co-Signed</span>
                                                    </div>
                                                    <span class="cda-cell-meta">${att.cosignedByName() != null ? att.cosignedByName() : "Principal"} · ${CountDayAuditController.formatTimestamp(att.cosignedAt())}</span>
                                                </div>
                                            @elseif (att.attested() && att.attestationId() != null && snapshot.canCertify() && !isLocked)
                                                <form method="post" action="/attendance/count-day/audits/${att.auditId()}/attestations/${att.attestationId()}/cosign" class="cda-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "how_to_reg")Principal Co-Sign</button>
                                                </form>
                                            @elseif (att.attested())
                                                <span class="cda-cell-meta">Awaiting principal co-sign</span>
                                            @else
                                                <span class="cda-cell-meta">Awaiting teacher signature</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        @endif
    </div>
    `
)
