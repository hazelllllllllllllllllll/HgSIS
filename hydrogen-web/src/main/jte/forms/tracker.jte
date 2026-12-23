@import java.util.List
@import org.hydrogen.domain.forms.DigitalFormModels
@import org.hydrogen.domain.forms.DigitalFormModels.AssignmentTrackerView
@import org.hydrogen.domain.forms.DigitalFormModels.FormAssignment
@import org.hydrogen.domain.forms.DigitalFormModels.FormsWorkspaceAccess
@import org.hydrogen.domain.forms.DigitalFormModels.SchoolOption
@import org.hydrogen.web.forms.StaffFormsController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param Long selectedSchoolId
@param FormsWorkspaceAccess workspace
@param AssignmentTrackerView tracker
@param String selectedStatus
@param String query
@param boolean canManageAssignment
@param boolean canRemindAssignment
@param int unsignedCount
@param int completionPct
@param String notice = null
@param String error = null
!{FormAssignment assignment = tracker.assignment();}
@template.layout.b3c_shell(
    pageTitle = "Form Completion Tracker",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Digital Forms",
    heading = assignment.title(),
    stepper = @`<span class="b3c-list-meta">${StaffFormsController.scopeSummary(assignment)} · <b class="b3c-num">${tracker.signedCount()}</b>/<b class="b3c-num">${tracker.totalTargeted()}</b> signed (<b class="b3c-num">${completionPct}%</b>)</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/forms/assignments/${assignment.id()}/archive.pdf">Batch PDF archive</a>
        <a class="app-button app-button--standard" href="/forms">All forms</a>
    `,
    pivots = @`
        @template.layout.pivot(label = "Overview", href = "/forms", current = false)
        @template.layout.pivot(label = "Completion Tracker", href = "/forms/assignments/" + assignment.id() + "/tracker", current = true)
        @if (workspace.canManage())
            @template.layout.pivot(label = "New Assignment", href = "/forms/assignments/new", current = false)
        @endif
    `,
    extraCss = "/css/students.css,/css/forms.css",
    main = @`
        <div class="df-page">
            @if (notice != null && !notice.isBlank())
                <div class="df-banner df-banner--ok" role="status">
                    <div class="df-banner__body"><p class="df-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="df-banner df-banner--danger" role="alert">
                    <div class="df-banner__body"><p class="df-banner__title">${error}</p></div>
                </div>
            @endif

            <div class="df-tracker-meta">
                <div class="df-tracker-meta__facts">
                    @if ("published".equalsIgnoreCase(assignment.status()))
                        <span class="df-pill df-pill--ok">Published</span>
                    @elseif ("draft".equalsIgnoreCase(assignment.status()))
                        <span class="df-pill df-pill--warn">Draft</span>
                    @else
                        <span class="df-pill df-pill--neutral">Closed</span>
                    @endif
                    <span>${StaffFormsController.categoryLabel(assignment.category())}</span>
                    <span>·</span>
                    <span>${StaffFormsController.portalTargetsLabel(assignment.portalTargets())}</span>
                    <span>·</span>
                    <span>Signer: ${StaffFormsController.audienceLabel(assignment.signerAudience())}</span>
                    <span>·</span>
                    <span class="b3c-num">Due: ${StaffFormsController.formatDate(assignment.dueOn())}</span>
                    @if (assignment.feeCatalogId() != null)
                        <span>·</span>
                        <span class="df-pill df-pill--neutral">${assignment.feeTitle() != null ? assignment.feeTitle() : "Linked fee"} (${StaffFormsController.formatMoney(assignment.feeAmount())})</span>
                    @endif
                </div>
                <div class="df-tracker-meta__actions">
                    @if (canRemindAssignment && unsignedCount > 0)
                        <form method="post" action="/forms/assignments/${assignment.id()}/remind-unsigned" class="df-inline-form">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--main">Remind unsigned (<span class="b3c-num">${unsignedCount}</span>)</button>
                        </form>
                    @endif
                    @if (canManageAssignment && "draft".equalsIgnoreCase(assignment.status()))
                        <form method="post" action="/forms/assignments/${assignment.id()}/publish" class="df-inline-form">
                            @template.layout.csrf()
                            <input type="hidden" name="returnTo" value="tracker">
                            <button type="submit" class="app-button app-button--main">Publish to portals</button>
                        </form>
                    @elseif (canManageAssignment && "published".equalsIgnoreCase(assignment.status()))
                        <form method="post" action="/forms/assignments/${assignment.id()}/close" class="df-inline-form">
                            @template.layout.csrf()
                            <input type="hidden" name="returnTo" value="tracker">
                            <button type="submit" class="app-button app-button--standard">Close assignment</button>
                        </form>
                    @endif
                    <a class="app-button app-button--standard" href="/forms/assignments/${assignment.id()}/archive.pdf">Export signed packet PDF</a>
                </div>
            </div>

            <dl class="b3c-figures" aria-label="Form completion metrics">
                <div class="df-fig--accent">
                    <dt>Targeted students</dt>
                    <dd class="b3c-num">${tracker.totalTargeted()}</dd>
                    <dd class="df-fig__sub">${completionPct}% complete</dd>
                </div>
                <div class="df-fig--ok">
                    <dt>Signed</dt>
                    <dd class="b3c-num">${tracker.signedCount()}</dd>
                    <dd class="df-fig__sub">Immutable e-signature recorded</dd>
                </div>
                <div class="df-fig--warn">
                    <dt>Pending</dt>
                    <dd class="b3c-num">${tracker.pendingCount()}</dd>
                    <dd class="df-fig__sub">Awaiting required signature</dd>
                </div>
                <div class="${tracker.overdueCount() > 0 ? "df-fig--danger" : "df-fig--ok"}">
                    <dt>Overdue</dt>
                    <dd class="b3c-num">${tracker.overdueCount()}</dd>
                    <dd class="df-fig__sub">${assignment.dueOn() != null ? "Past " + StaffFormsController.formatDate(assignment.dueOn()) : "No due date set"}</dd>
                </div>
            </dl>

            @if (canRemindAssignment && unsignedCount > 0)
                <section class="b3c-box" aria-labelledby="df-remind-heading">
                    <details class="df-disclosure">
                        <summary id="df-remind-heading">Customize unsigned-family reminder options (Email / SMS + optional note)</summary>
                        <div class="df-disclosure__body">
                            <form method="post" action="/forms/assignments/${assignment.id()}/remind-unsigned" class="df-form-grid">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <span class="app-field__label">Delivery channels</span>
                                    <div class="df-action-stack">
                                        <label class="app-check">
                                            <input type="checkbox" name="channels" value="email" checked>
                                            <span>Email</span>
                                        </label>
                                        <label class="app-check">
                                            <input type="checkbox" name="channels" value="sms" checked>
                                            <span>SMS</span>
                                        </label>
                                    </div>
                                    <p class="df-hint">Multilingual (en/es/ar/bn), opt-out, quiet-hours, custody, and Age-18 rules are enforced automatically.</p>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="df-remind-note">Optional note for families</label>
                                    <input class="app-field__input" id="df-remind-note" type="text"
                                           name="customMessage" maxlength="240"
                                           placeholder="e.g. Please complete before Friday's bus departure.">
                                </div>
                                <div class="df-form-actions">
                                    <button type="submit" class="app-button app-button--main">Queue reminders for ${unsignedCount} unsigned student(s)</button>
                                </div>
                            </form>
                        </div>
                    </details>
                </section>
            @endif

            <form class="b3c-filter" method="get" action="/forms/assignments/${assignment.id()}/tracker">
                <div class="app-field df-filter-field">
                    <label class="app-field__label" for="df-tracker-status">Completion status</label>
                    <select class="app-field__select" id="df-tracker-status" name="status">
                        <option value="all" selected="${"all".equals(selectedStatus)}">All students</option>
                        <option value="signed" selected="${"signed".equals(selectedStatus)}">Signed</option>
                        <option value="pending" selected="${"pending".equals(selectedStatus)}">Pending</option>
                        <option value="overdue" selected="${"overdue".equals(selectedStatus)}">Overdue</option>
                    </select>
                </div>
                <div class="app-field df-filter-field--wide">
                    <label class="app-field__label" for="df-tracker-search">Find student by name or SIS ID</label>
                    <input class="app-field__input" id="df-tracker-search" type="search"
                           name="q" value="${query}" placeholder="Student name or ID">
                </div>
                <div class="df-filter-actions">
                    <button type="submit" class="app-button app-button--main">Filter roster</button>
                    <a class="app-button app-button--standard" href="/forms/assignments/${assignment.id()}/tracker">Reset</a>
                </div>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="df-roster-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="df-roster-heading">Completion roster</h2>
                    <div class="df-progress-wrap">
                        <progress class="df-progress" max="100" value="${completionPct}"></progress>
                        <span class="b3c-box__meta"><span class="b3c-num">${tracker.rows().size()}</span> shown</span>
                    </div>
                </div>
                @if (tracker.rows().isEmpty())
                    <p class="b3c-box__empty">No targeted students match this status or search filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Form completion roster">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Student signature completion and neutral fee status</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">School &amp; grade</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Signatures recorded</th>
                                    @if (assignment.feeCatalogId() != null)
                                        <th scope="col">Fee status</th>
                                    @endif
                                    <th scope="col" class="b3c-table-wide__actions">Signed PDF</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : tracker.rows())
                                    <tr class="${DigitalFormModels.COMPLETION_OVERDUE.equals(row.completionStatus()) ? "df-row--overdue" : (row.isSigned() ? "df-row--signed" : "")}">
                                        <td>
                                            <a href="/students/${row.studentId()}/record" data-pii-blur="true"><strong>${row.studentDisplayName()}</strong></a>
                                            <div class="b3c-quiet">
                                                @if (row.sisId() != null && !row.sisId().isBlank())
                                                    <span class="b3c-num" data-pii-blur="true">${row.sisId()}</span>
                                                @endif
                                                @if (row.adultStudent())
                                                    · Adult student (18+)
                                                @endif
                                            </div>
                                        </td>
                                        <td>
                                            <div>${row.schoolName()}</div>
                                            <div class="b3c-quiet">${row.gradeLevel() != null && !row.gradeLevel().isBlank() ? "Grade " + row.gradeLevel() : "Grade not on file"}</div>
                                        </td>
                                        <td>
                                            @if (DigitalFormModels.COMPLETION_SIGNED.equals(row.completionStatus()))
                                                <span class="df-pill df-pill--ok">Signed</span>
                                            @elseif (DigitalFormModels.COMPLETION_OVERDUE.equals(row.completionStatus()))
                                                <span class="df-pill df-pill--danger">Overdue</span>
                                            @else
                                                <span class="df-pill df-pill--warn">Pending</span>
                                            @endif
                                        </td>
                                        <td>
                                            @if (row.guardianSigned())
                                                <div>
                                                    Guardian: <strong data-pii-blur="true">${row.guardianSignedName()}</strong>
                                                    <span class="b3c-quiet b3c-num"> · ${StaffFormsController.formatTimestamp(row.guardianSignedAt())}</span>
                                                </div>
                                            @elseif (row.guardianRequired())
                                                <div class="b3c-quiet">Guardian signature pending</div>
                                            @endif
                                            @if (row.studentSigned())
                                                <div>
                                                    Student: <strong data-pii-blur="true">${row.studentSignedName()}</strong>
                                                    <span class="b3c-quiet b3c-num"> · ${StaffFormsController.formatTimestamp(row.studentSignedAt())}</span>
                                                </div>
                                            @elseif (row.studentRequired())
                                                <div class="b3c-quiet">Student signature pending</div>
                                            @endif
                                        </td>
                                        @if (assignment.feeCatalogId() != null)
                                            <td>
                                                @if (DigitalFormModels.FEE_STATUS_PAID.equals(row.feeStatus()))
                                                    <span class="df-pill df-pill--ok">Fee Paid</span>
                                                @elseif (DigitalFormModels.FEE_STATUS_OPEN.equals(row.feeStatus()))
                                                    <span class="df-pill df-pill--neutral">Fee Open</span>
                                                @else
                                                    <span class="b3c-quiet">—</span>
                                                @endif
                                            </td>
                                        @endif
                                        <td class="b3c-table-wide__actions">
                                            <div class="df-action-stack">
                                                @if (row.guardianSubmissionId() != null)
                                                    <a class="app-button app-button--standard" href="/forms/submissions/${row.guardianSubmissionId()}/signed.pdf">Guardian PDF</a>
                                                @endif
                                                @if (row.studentSubmissionId() != null)
                                                    <a class="app-button app-button--standard" href="/forms/submissions/${row.studentSubmissionId()}/signed.pdf">Student PDF</a>
                                                @endif
                                                @if (row.guardianSubmissionId() == null && row.studentSubmissionId() == null)
                                                    <span class="b3c-quiet">Not signed yet</span>
                                                @endif
                                            </div>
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
