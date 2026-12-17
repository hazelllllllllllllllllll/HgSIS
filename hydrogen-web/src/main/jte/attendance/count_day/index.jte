@import java.util.List
@import org.hydrogen.domain.attendance.CountDayAuditModels.CountDayAuditSummary
@import org.hydrogen.domain.attendance.CountDayAuditModels.CountDayWorkbenchSnapshot
@import org.hydrogen.domain.attendance.CountDayAuditModels.StudentDeterminationView
@import org.hydrogen.web.attendance.CountDayAuditController
@import org.hydrogen.web.attendance.CountDayAuditController.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param CountDayWorkbenchSnapshot snapshot
@param List<SchoolOption> schools
@param String statusFilter = ""
@param Long schoolIdFilter = null
@param Long reviewId = null
@param String defaultCountDate = ""
@param boolean canViewAudit = true
@param boolean showMyAttestations = true
@param String notice = null
@param String error = null
!{
    CountDayAuditSummary selected = snapshot.selectedAudit();
    boolean isLocked = selected != null && "locked".equalsIgnoreCase(selected.status());
    String activeStatus = statusFilter == null ? "" : statusFilter.trim();
    boolean isFiltered = !activeStatus.isEmpty() || schoolIdFilter != null;
    String pendingTileClass = selected != null && selected.pendingReturnCount() > 0 ? "cda-fig--warn" : "cda-fig--neutral";
    String attestTileClass = selected != null && selected.totalSections() > 0 && selected.attestedSections() >= selected.totalSections()
            ? "cda-fig--ok"
            : "cda-fig--indigo";
    String filterQueryPrefix = selected != null
            ? "/attendance/count-day?auditId=" + selected.id()
                + (!activeStatus.isEmpty() ? "&status=" + activeStatus : "")
                + (schoolIdFilter != null ? "&schoolId=" + schoolIdFilter : "")
            : "/attendance/count-day";
    var dayFmt = java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy", java.util.Locale.US);
}
@template.layout.b3c_shell(
    pageTitle = "Count Day Audit Workbench",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Count Day Audit",
    heading = "Count Day Audit Workbench",
    extraCss = extraCss,
    stepper = @`<span class="b3c-list-meta">Year <b class="b3c-num">${snapshot.currentSchoolYearName()}</b></span>`,
    pivots = @`@template.attendance.count_day.pivots(activeTab = "workbench", canViewAudit = canViewAudit, showMyAttestations = showMyAttestations)`,
    headerActions = @`
        @if (selected != null)
            <a class="app-button app-button--standard" href="/attendance/count-day/audits/${selected.id()}/binder.pdf" data-no-boost>@template.layout.icon(name = "picture_as_pdf")Download ISD Audit Binder PDF</a>
            @if (isLocked)
                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "lock")Audit Cycle Locked</span>
            @elseif (snapshot.canCertify())
                <form method="post" action="/attendance/count-day/audits/${selected.id()}/lock" class="cda-inline-form">
                    @template.layout.csrf()
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "lock")Lock Audit Cycle</button>
                </form>
            @endif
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
            <dl class="b3c-figures" aria-label="Count Day audit metrics">
                <div class="cda-fig--accent">
                    <dt>Claimed FTE</dt>
                    <dd class="b3c-num">${CountDayAuditController.formatFte(selected.totalClaimedFte())} <small>${selected.totalStudents()} students audited</small></dd>
                </div>
                <div class="cda-fig--ok">
                    <dt>Present on Count Day</dt>
                    <dd class="b3c-num">${selected.presentCount()} <small>${selected.returnedCount()} returned within 10/30-day period</small></dd>
                </div>
                <div class="${pendingTileClass}">
                    <dt>Pending 10/30-Day Return</dt>
                    <dd class="b3c-num">${selected.pendingReturnCount()} <small>${selected.ineligibleCount()} ineligible</small></dd>
                </div>
                <div class="${attestTileClass}">
                    <dt>Teacher Attestations Signed</dt>
                    <dd class="b3c-num">${selected.attestedSections()} / ${selected.totalSections()} <small>${selected.cosignedSections()} principal co-signed</small></dd>
                </div>
            </dl>
        @endif

        <section class="cda-toolbar" aria-label="Audit cycle selection and snapshot refresh">
            @if (!snapshot.audits().isEmpty())
                <form method="get" action="/attendance/count-day" class="cda-inline-form">
                    <label class="cda-field cda-field--compact">
                        <span class="cda-field__label">Audit Cycle</span>
                        <select class="cda-select" name="auditId">
                            @for (CountDayAuditSummary audit : snapshot.audits())
                                !{String shortCycle = "spring_february".equalsIgnoreCase(audit.cycleKind()) ? "Spring" : ("fall_october".equalsIgnoreCase(audit.cycleKind()) ? "Fall" : audit.cycleLabel());}
                                <option value="${audit.id()}" selected="${selected != null && selected.id() == audit.id()}">${shortCycle} · ${dayFmt.format(audit.countDate())}</option>
                            @endfor
                        </select>
                    </label>
                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "sync")Load Cycle</button>
                </form>
            @endif

            <form method="post" action="/attendance/count-day/audits" class="cda-inline-form">
                @template.layout.csrf()
                <label class="cda-field cda-field--compact">
                    <span class="cda-field__label">Cycle Kind</span>
                    <select class="cda-select" name="cycleKind">
                        <option value="fall_october" selected="${selected == null || "fall_october".equalsIgnoreCase(selected.cycleKind())}">Fall Count (Oct)</option>
                        <option value="spring_february" selected="${selected != null && "spring_february".equalsIgnoreCase(selected.cycleKind())}">Spring Count (Feb)</option>
                    </select>
                </label>
                <label class="cda-field cda-field--compact">
                    <span class="cda-field__label">Count Date</span>
                    <input class="cda-input b3c-num" type="date" name="countDate" value="${selected != null && selected.countDate() != null ? selected.countDate().toString() : defaultCountDate}">
                </label>
                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "fact_check")Create / Refresh Audit</button>
            </form>
        </section>

        @if (selected == null)
            <section class="b3c-box">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">@template.layout.icon(name = "event_available")No Count Day Audit Snapshot Yet</h2>
                </div>
                <p class="b3c-box__empty">Choose Fall General Count or Spring Supplemental Count above to generate a Michigan Count Day FTE determination snapshot and teacher attestation roster.</p>
            </section>
        @else
            <section class="b3c-box b3c-box--flush" aria-labelledby="cda-det-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cda-det-title">@template.layout.icon(name = "groups")Student FTE Determinations · ${selected.cycleLabel()}</h2>
                    <span class="b3c-box__meta b3c-num">
                        ${snapshot.determinations().size()} shown · Count Date ${dayFmt.format(selected.countDate())}
                        @if (isLocked && selected.lockedByName() != null)
                            · Locked by ${selected.lockedByName()} (${CountDayAuditController.formatTimestamp(selected.lockedAt())})
                        @elseif (selected.refreshedAt() != null)
                            · Refreshed ${CountDayAuditController.formatTimestamp(selected.refreshedAt())}
                        @endif
                    </span>
                </div>

                <form method="get" action="/attendance/count-day" class="b3c-filter cda-filter" aria-label="Filter student determinations">
                    <input type="hidden" name="auditId" value="${selected.id()}">
                    <label class="cda-field cda-field--compact">
                        <span class="cda-field__label">Audit Status</span>
                        <select class="cda-select" name="status">
                            <option value="" selected="${activeStatus.isEmpty()}">All statuses</option>
                            <option value="present_on_count_day" selected="${"present_on_count_day".equalsIgnoreCase(activeStatus)}">Present on Count Day</option>
                            <option value="excused_30_day_returned" selected="${"excused_30_day_returned".equalsIgnoreCase(activeStatus)}">Returned (30-Day Excused)</option>
                            <option value="unexcused_10_day_returned" selected="${"unexcused_10_day_returned".equalsIgnoreCase(activeStatus)}">Returned (10-Day Unexcused)</option>
                            <option value="pending_10_day_return" selected="${"pending_10_day_return".equalsIgnoreCase(activeStatus)}">Pending 10-Day Return</option>
                            <option value="pending_30_day_return" selected="${"pending_30_day_return".equalsIgnoreCase(activeStatus)}">Pending 30-Day Return</option>
                            <option value="fte_split_review" selected="${"fte_split_review".equalsIgnoreCase(activeStatus)}">FTE Split Review</option>
                            <option value="ineligible" selected="${"ineligible".equalsIgnoreCase(activeStatus)}">Ineligible</option>
                        </select>
                    </label>
                    <label class="cda-field cda-field--compact">
                        <span class="cda-field__label">School</span>
                        <select class="cda-select" name="schoolId">
                            <option value="" selected="${schoolIdFilter == null}">All schools</option>
                            @for (SchoolOption sc : schools)
                                <option value="${sc.id()}" selected="${schoolIdFilter != null && schoolIdFilter.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </label>
                    <div class="cda-filter__actions">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Filter</button>
                        @if (isFiltered)
                            <a class="app-button app-button--standard" href="/attendance/count-day?auditId=${selected.id()}">Clear</a>
                        @endif
                    </div>
                </form>

                @if (snapshot.determinations().isEmpty())
                    <p class="b3c-box__empty">No student determinations match the selected filters.</p>
                @else
                    <div class="cda-table-scroll">
                        <table class="b3c-table-wide cda-table" data-no-row-select>
                            <caption class="b3c-sr-only">Student Count Day FTE determinations</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">School &amp; Grade</th>
                                    <th scope="col" class="b3c-table-wide__num">Claimed FTE</th>
                                    <th scope="col">Audit Status</th>
                                    <th scope="col">Count Day Code</th>
                                    <th scope="col">Return Deadline</th>
                                    <th scope="col" class="b3c-table-wide__actions">Review</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (StudentDeterminationView det : snapshot.determinations())
                                    <tr>
                                        <th scope="row">
                                            <div class="cda-cell-stack">
                                                <a class="cda-cell-primary" href="/students/${det.studentId()}/attendance" data-pii-blur>${det.studentName()}</a>
                                                <div class="cda-cell-meta b3c-num">
                                                    <span data-pii-blur>${det.localId() != null && !det.localId().isBlank() ? det.localId() : "No local ID"}</span>
                                                    <span>·</span>
                                                    <span data-pii-blur>UIC ${det.uic() != null && !det.uic().isBlank() ? det.uic() : "Not on file"}</span>
                                                </div>
                                            </div>
                                        </th>
                                        <td>
                                            <div class="cda-cell-stack">
                                                <span class="cda-cell-primary">${det.schoolName()}</span>
                                                <span class="cda-cell-meta">Grade ${det.gradeLevel() != null && !det.gradeLevel().isBlank() ? det.gradeLevel() : "—"}</span>
                                            </div>
                                        </td>
                                        <td class="b3c-table-wide__num b3c-num">${CountDayAuditController.formatFte(det.claimedFte())}</td>
                                        <td>
                                            <span class="b3c-chip ${CountDayAuditController.auditStatusChipClass(det.auditStatus())}">@template.layout.icon(name = CountDayAuditController.auditStatusIcon(det.auditStatus()))${CountDayAuditController.auditStatusLabel(det.auditStatus())}</span>
                                        </td>
                                        <td>
                                            <div class="cda-cell-stack">
                                                <span class="cda-cell-meta"><code class="cda-code">${det.countDayCode() != null && !det.countDayCode().isBlank() ? det.countDayCode() : "—"}</code></span>
                                                @if (det.returnDate() != null)
                                                    <span class="cda-cell-meta b3c-num">Returned ${dayFmt.format(det.returnDate())}</span>
                                                @endif
                                            </div>
                                        </td>
                                        <td class="b3c-num">
                                            @if (det.deadlineDate() != null)
                                                <div class="cda-cell-stack">
                                                    <span>${dayFmt.format(det.deadlineDate())}</span>
                                                    @if (det.daysRemaining() != null)
                                                        <span class="cda-cell-meta">@if (det.daysRemaining() < 0)${-det.daysRemaining()} ${det.daysRemaining() == -1 ? "day" : "days"} overdue@elseif (det.daysRemaining() == 0)Due today@else${det.daysRemaining()} ${det.daysRemaining() == 1 ? "day" : "days"} left@endif</span>
                                                    @endif
                                                </div>
                                            @else
                                                <span class="cda-cell-meta">—</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <a class="app-button app-button--standard" href="${filterQueryPrefix}&reviewId=${det.id()}#cda-review-${det.id()}">@template.layout.icon(name = "edit")Review</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (!snapshot.determinations().isEmpty())
                <section class="b3c-box b3c-box--flush" aria-labelledby="cda-review-drawers-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cda-review-drawers-title">@template.layout.icon(name = "assignment_turned_in")Auditor Determination Review Drawers</h2>
                        <span class="b3c-box__meta">Expand any student record to adjust FTE, 10/30-day return status, or evidence reference</span>
                    </div>
                    <div class="cda-drawer-list">
                        @for (StudentDeterminationView det : snapshot.determinations())
                            !{
                                String detStatus = det.auditStatus() == null ? "" : det.auditStatus().trim();
                                boolean standardStatus = "present_on_count_day".equalsIgnoreCase(detStatus)
                                        || "excused_30_day_returned".equalsIgnoreCase(detStatus)
                                        || "unexcused_10_day_returned".equalsIgnoreCase(detStatus)
                                        || "pending_10_day_return".equalsIgnoreCase(detStatus)
                                        || "pending_30_day_return".equalsIgnoreCase(detStatus)
                                        || "fte_split_review".equalsIgnoreCase(detStatus)
                                        || "ineligible".equalsIgnoreCase(detStatus);
                            }
                            <details id="cda-review-${det.id()}" class="cda-drawer" open="${reviewId != null && reviewId.longValue() == det.id()}">
                                <summary class="cda-drawer__summary">
                                    <div class="cda-drawer__who">
                                        <span class="cda-cell-primary" data-pii-blur>${det.studentName()}</span>
                                        <code class="cda-code b3c-num" data-pii-blur>${det.localId() != null ? det.localId() : "—"}</code>
                                        <span class="b3c-chip ${CountDayAuditController.auditStatusChipClass(det.auditStatus())}">${CountDayAuditController.auditStatusLabel(det.auditStatus())}</span>
                                    </div>
                                    <div class="cda-drawer__meta b3c-num">
                                        <span>FTE ${CountDayAuditController.formatFte(det.claimedFte())}</span>
                                        <span>·</span>
                                        <span>${det.schoolName()}</span>
                                        @template.layout.icon(name = "expand_more")
                                    </div>
                                </summary>
                                <div class="cda-drawer__body">
                                    @if (isLocked)
                                        <p class="cda-cell-meta">This audit cycle is locked. Notes: ${det.auditorNotes() != null && !det.auditorNotes().isBlank() ? det.auditorNotes() : "None"} · Evidence: ${det.evidenceRef() != null && !det.evidenceRef().isBlank() ? det.evidenceRef() : "None"}</p>
                                    @else
                                        <form method="post" action="/attendance/count-day/audits/${selected.id()}/determinations/${det.id()}" class="cda-form-grid">
                                            @template.layout.csrf()
                                            <label class="cda-field">
                                                <span class="cda-field__label">Claimed FTE (0.00 – 1.00)</span>
                                                <input class="cda-input b3c-num" type="number" name="claimedFte" step="0.01" min="0" max="1" value="${CountDayAuditController.formatFte(det.claimedFte())}" required>
                                            </label>
                                            <label class="cda-field">
                                                <span class="cda-field__label">Audit Status</span>
                                                <select class="cda-select" name="auditStatus">
                                                    @if (!standardStatus && !detStatus.isEmpty())
                                                        <option value="${detStatus}" selected="true">${CountDayAuditController.auditStatusLabel(detStatus)}</option>
                                                    @endif
                                                    <option value="present_on_count_day" selected="${"present_on_count_day".equalsIgnoreCase(detStatus)}">Present on Count Day</option>
                                                    <option value="excused_30_day_returned" selected="${"excused_30_day_returned".equalsIgnoreCase(detStatus)}">Returned (30-Day Excused)</option>
                                                    <option value="unexcused_10_day_returned" selected="${"unexcused_10_day_returned".equalsIgnoreCase(detStatus)}">Returned (10-Day Unexcused)</option>
                                                    <option value="pending_10_day_return" selected="${"pending_10_day_return".equalsIgnoreCase(detStatus)}">Pending 10-Day Return</option>
                                                    <option value="pending_30_day_return" selected="${"pending_30_day_return".equalsIgnoreCase(detStatus)}">Pending 30-Day Return</option>
                                                    <option value="fte_split_review" selected="${"fte_split_review".equalsIgnoreCase(detStatus)}">FTE Split Review</option>
                                                    <option value="ineligible" selected="${"ineligible".equalsIgnoreCase(detStatus)}">Ineligible</option>
                                                </select>
                                            </label>
                                            <label class="cda-field">
                                                <span class="cda-field__label">Verified Return Date</span>
                                                <input class="cda-input b3c-num" type="date" name="returnDate" value="${det.returnDate() != null ? det.returnDate().toString() : ""}">
                                            </label>
                                            <label class="cda-field cda-form-grid__full">
                                                <span class="cda-field__label">Evidence Reference</span>
                                                <input class="cda-input" type="text" name="evidenceRef" maxlength="255" value="${det.evidenceRef() != null ? det.evidenceRef() : ""}" placeholder="e.g., Medical excuse packet #2026-104 or signed attendance sheet">
                                            </label>
                                            <label class="cda-field cda-form-grid__full">
                                                <span class="cda-field__label">Auditor Notes</span>
                                                <textarea class="cda-textarea" name="auditorNotes" maxlength="1000" placeholder="Record ISD pupil accounting rationale or 10/30-day return verification details">${det.auditorNotes() != null ? det.auditorNotes() : ""}</textarea>
                                            </label>
                                            <div class="cda-form-actions">
                                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save Determination</button>
                                            </div>
                                        </form>
                                    @endif
                                </div>
                            </details>
                        @endfor
                    </div>
                </section>
            @endif
        @endif
    </div>
    `
)
