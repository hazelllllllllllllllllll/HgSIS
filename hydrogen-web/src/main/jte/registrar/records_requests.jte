@import java.util.List
@import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsDirection
@import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsRequestStatus
@import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsTransferDashboard
@import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsTransferRow
@import org.hydrogen.domain.registrar.RegistrarLifecycleModels.SchoolOption
@import org.hydrogen.web.registrar.RegistrarLifecycleController
@import org.hydrogen.web.registrar.RegistrarLifecycleController.StudentPickerOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param RecordsTransferDashboard dashboard
@param List<StudentPickerOption> studentOptions
@param String directionFilter = ""
@param String statusFilter = ""
@param Long schoolIdFilter = null
@param RecordsDirection[] directions
@param RecordsRequestStatus[] statuses
@param String todayIso = ""
@param String notice = null
@param String error = null
!{
    String cleanDirection = directionFilter == null ? "" : directionFilter.trim();
    String cleanStatus = statusFilter == null ? "" : statusFilter.trim();
    boolean isFiltered = !cleanDirection.isEmpty() || !cleanStatus.isEmpty() || schoolIdFilter != null;
    String overdueTileClass = dashboard.overdueCount() > 0 ? "rg-fig--danger" : "rg-fig--neutral";
}
@template.layout.b3c_shell(
    pageTitle = "Records Transfers (MCL 380.1135)",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Registrar Operations",
    heading = "Records Transfers",
    extraCss = extraCss,
    stepper = @`<span class="b3c-list-meta">MCL 380.1135 · <b>14-Day</b> Statutory Tracker</span>`,
    pivots = @`@template.registrar.pivots(activeTab = "records")`,
    headerActions = @`
        @if (dashboard.canManage())
            <a class="app-button app-button--main" href="#new-records-request">@template.layout.icon(name = "add")New Records Request</a>
        @endif
    `,
    main = @`
    <div class="rg-page">
        @if (notice != null && !notice.isBlank())
            <div class="rg-banner rg-banner--ok" role="status" data-toast>
                <div class="rg-banner__body">
                    @template.layout.icon(name = "check_circle")
                    <div>
                        <p class="rg-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="rg-banner rg-banner--danger" role="alert">
                <div class="rg-banner__body">
                    @template.layout.icon(name = "error")
                    <div>
                        <p class="rg-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <dl class="b3c-figures" aria-label="Records transfer compliance metrics">
            <div class="rg-fig--accent">
                <dt>Open Inbound</dt>
                <dd class="b3c-num">${dashboard.openInboundCount()} <small>Awaiting records from prior district</small></dd>
            </div>
            <div class="rg-fig--indigo">
                <dt>Open Outbound</dt>
                <dd class="b3c-num">${dashboard.openOutboundCount()} <small>CA-60 transfers requested from us</small></dd>
            </div>
            <div class="${overdueTileClass}">
                <dt>Overdue (&gt;14 Days)</dt>
                <dd class="b3c-num">${dashboard.overdueCount()} <small>Past MCL 380.1135 14-day deadline</small></dd>
            </div>
            <div class="rg-fig--ok">
                <dt>Completed</dt>
                <dd class="b3c-num">${dashboard.completedCount()} <small>Verified &amp; closed requests</small></dd>
            </div>
        </dl>

        @if (dashboard.canManage())
            <section class="b3c-box" id="new-records-request" aria-labelledby="rg-new-rec-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="rg-new-rec-title">@template.layout.icon(name = "sync_alt")Log MCL 380.1135 Records Transfer Request</h2>
                    <span class="b3c-box__meta">Statutory 14-calendar-day transfer deadline calculated automatically</span>
                </div>
                <form method="post" action="/registrar/records-requests" class="rg-stack">
                    @template.layout.csrf()
                    <div class="rg-form-grid rg-form-grid--3">
                        <label class="rg-field">
                            <span class="rg-field__label">Transfer Direction</span>
                            <select class="rg-select" name="direction" required>
                                @for (RecordsDirection dir : directions)
                                    <option value="${dir.dbValue()}">${dir.displayLabel()}</option>
                                @endfor
                            </select>
                        </label>
                        <label class="rg-field">
                            <span class="rg-field__label">School</span>
                            <select class="rg-select" name="schoolId" required>
                                <option value="">Choose school</option>
                                @for (SchoolOption sc : dashboard.schools())
                                    <option value="${sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </label>
                        <div class="rg-field" data-student-picker data-picker-placeholder="Search by student name or Local ID">
                            <label class="rg-field__label" for="rg-records-student">Student (optional for pending inbound)</label>
                            <select class="rg-select" id="rg-records-student" name="studentId" data-pii-blur>
                                <option value="">Choose a student</option>
                                @for (StudentPickerOption st : studentOptions)
                                    <option value="${st.studentId()}" data-school-id="${st.schoolId()}">${st.displayName()} · ${st.localId() != null ? st.localId() : "No ID"}@if (st.gradeLevel() != null && !st.gradeLevel().isBlank()) · Gr ${st.gradeLevel()}@endif</option>
                                @endfor
                            </select>
                        </div>
                        <label class="rg-field">
                            <span class="rg-field__label">Partner District Name</span>
                            <input class="rg-input" type="text" name="partnerDistrictName" required maxlength="180" placeholder="e.g. Lakeshore Public Schools">
                        </label>
                        <label class="rg-field">
                            <span class="rg-field__label">Partner EEM District Code (optional)</span>
                            <input class="rg-input b3c-num" type="text" name="partnerDistrictCode" maxlength="16" placeholder="e.g. 82010">
                        </label>
                        <label class="rg-field">
                            <span class="rg-field__label">Partner Registrar Email (optional)</span>
                            <input class="rg-input" type="email" name="partnerContactEmail" maxlength="180" placeholder="registrar@district.edu">
                        </label>
                        <label class="rg-field">
                            <span class="rg-field__label">Request Date</span>
                            <input class="rg-input b3c-num" type="date" name="requestedDate" value="${todayIso}" required>
                        </label>
                        <label class="rg-field rg-form-grid__full">
                            <span class="rg-field__label">Tracking Note (optional)</span>
                            <input class="rg-input" type="text" name="trackingNote" maxlength="300" placeholder="e.g. Requested CA-60 cumulative folder, immunization record, and IEP via secure transfer">
                        </label>
                    </div>
                    <div class="rg-form-actions">
                        <span class="rg-field__hint">Under MCL 380.1135, sending schools must transmit requested student records within 14 calendar days.</span>
                        <div class="rg-form-actions__group">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Create Records Request</button>
                        </div>
                    </div>
                </form>
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="rg-records-table-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="rg-records-table-title">@template.layout.icon(name = "assignment_turned_in")Statutory 14-Day Records Transfer Log</h2>
                <span class="b3c-box__meta b3c-num">${dashboard.requests() != null ? dashboard.requests().size() : 0} request(s)</span>
            </div>

            <form method="get" action="/registrar/records-requests" class="b3c-filter rg-filter" aria-label="Filter records transfer requests">
                <label class="rg-field rg-field--compact">
                    <span class="rg-field__label">Direction</span>
                    <select class="rg-select" name="direction">
                        <option value="" selected="${cleanDirection.isEmpty()}">All directions</option>
                        @for (RecordsDirection dir : directions)
                            <option value="${dir.dbValue()}" selected="${dir.dbValue().equalsIgnoreCase(cleanDirection)}">${dir.displayLabel()}</option>
                        @endfor
                    </select>
                </label>
                <label class="rg-field rg-field--compact">
                    <span class="rg-field__label">Status</span>
                    <select class="rg-select" name="status">
                        <option value="" selected="${cleanStatus.isEmpty()}">All statuses</option>
                        @for (RecordsRequestStatus st : statuses)
                            <option value="${st.dbValue()}" selected="${st.dbValue().equalsIgnoreCase(cleanStatus)}">${st.displayLabel()}</option>
                        @endfor
                    </select>
                </label>
                <label class="rg-field rg-field--compact">
                    <span class="rg-field__label">School</span>
                    <select class="rg-select" name="schoolId">
                        <option value="" selected="${schoolIdFilter == null}">All schools</option>
                        @for (SchoolOption sc : dashboard.schools())
                            <option value="${sc.id()}" selected="${schoolIdFilter != null && schoolIdFilter.longValue() == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                </label>
                <div class="rg-filter__actions">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Filter</button>
                    @if (isFiltered)
                        <a class="app-button app-button--standard" href="/registrar/records-requests">Clear</a>
                    @endif
                </div>
            </form>

            @if (dashboard.requests() == null || dashboard.requests().isEmpty())
                <p class="b3c-box__empty">No records transfer requests match the selected filters.</p>
            @else
                <div class="rg-table-scroll">
                    <table class="b3c-table rg-table" data-no-row-select>
                        <caption class="b3c-sr-only">MCL 380.1135 inbound and outbound student records transfer requests</caption>
                        <thead>
                            <tr>
                                <th scope="col">Direction</th>
                                <th scope="col">Student</th>
                                <th scope="col">School</th>
                                <th scope="col">Partner District</th>
                                <th scope="col">Requested / 14-Day Due</th>
                                <th scope="col">Status</th>
                                <th scope="col">Actions</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (RecordsTransferRow row : dashboard.requests())
                                !{
                                    boolean isOutbound = "outbound".equalsIgnoreCase(row.direction());
                                    String reqDateText = row.requestedDate() != null ? row.requestedDate().toString() : "—";
                                    String dueDateText = row.dueDate() != null ? row.dueDate().toString() : "—";
                                    String compDateVal = row.completedDate() != null ? row.completedDate().toString() : "";
                                }
                                <tr>
                                    <td>
                                        <span class="b3c-chip ${RegistrarLifecycleController.directionChipClass(row.direction())}">${RegistrarLifecycleController.directionLabel(row.direction())}</span>
                                    </td>
                                    <th scope="row">
                                        <div class="rg-cell-stack">
                                            @if (row.studentId() != null)
                                                <a class="rg-link" href="/students/${row.studentId()}/withdraw-wizard" data-pii-blur>${row.studentName() != null ? row.studentName() : "Student #" + row.studentId()}</a>
                                            @else
                                                <span class="rg-cell-primary" data-pii-blur>${row.studentName() != null && !row.studentName().isBlank() ? row.studentName() : "Pending student link"}</span>
                                            @endif
                                            @if (row.localId() != null && !row.localId().isBlank())
                                                <span class="rg-cell-meta b3c-num" data-pii-blur>${row.localId()}</span>
                                            @endif
                                        </div>
                                    </th>
                                    <td>${row.schoolName()}</td>
                                    <td>
                                        <div class="rg-cell-stack">
                                            <span class="rg-cell-primary">${row.partnerDistrictName()}</span>
                                            <div class="rg-cell-meta">
                                                @if (row.partnerDistrictCode() != null && !row.partnerDistrictCode().isBlank())
                                                    <code class="rg-code b3c-num">${row.partnerDistrictCode()}</code>
                                                @endif
                                                @if (row.partnerContactEmail() != null && !row.partnerContactEmail().isBlank())
                                                    <span>${row.partnerContactEmail()}</span>
                                                @endif
                                            </div>
                                            @if (row.trackingNote() != null && !row.trackingNote().isBlank())
                                                <span class="rg-cell-meta">${row.trackingNote()}</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td class="b3c-num">
                                        <div class="rg-cell-stack">
                                            <span>Req ${reqDateText} · Due ${dueDateText}</span>
                                            <span class="rg-cell-meta">${RegistrarLifecycleController.daysRemainingLabel(row)}</span>
                                        </div>
                                    </td>
                                    <td>
                                        <span class="b3c-chip ${RegistrarLifecycleController.recordsStatusChipClass(row.status(), row.overdue())}">${RegistrarLifecycleController.recordsStatusLabel(row.status())}</span>
                                    </td>
                                    <td>
                                        <div class="rg-row-actions">
                                            @if (isOutbound && row.studentId() != null)
                                                <a class="app-button app-button--standard" href="/students/${row.studentId()}/ca60.pdf" data-no-boost>@template.layout.icon(name = "picture_as_pdf")CA-60 PDF</a>
                                            @endif
                                            @if (dashboard.canManage())
                                                <details class="rg-actions">
                                                    <summary class="app-button app-button--standard rg-actions__trigger">Update @template.layout.icon(name = "expand_more")</summary>
                                                    <div class="rg-actions__menu">
                                                        <form method="post" action="/registrar/records-requests/${row.id()}/status" class="rg-actions__form">
                                                            @template.layout.csrf()
                                                            <label class="rg-field">
                                                                <span class="rg-field__label">Status</span>
                                                                <select class="rg-select rg-select--cell" name="status" required>
                                                                    @for (RecordsRequestStatus st : statuses)
                                                                        <option value="${st.dbValue()}" selected="${st.dbValue().equalsIgnoreCase(row.status())}">${st.displayLabel()}</option>
                                                                    @endfor
                                                                </select>
                                                            </label>
                                                            <label class="rg-field">
                                                                <span class="rg-field__label">Completed Date (optional)</span>
                                                                <input class="rg-input rg-input--cell b3c-num" type="date" name="completedDate" value="${compDateVal}">
                                                            </label>
                                                            <label class="rg-field">
                                                                <span class="rg-field__label">Tracking Note</span>
                                                                <input class="rg-input rg-input--cell" type="text" name="trackingNote" maxlength="300" value="${row.trackingNote() != null ? row.trackingNote() : ""}" placeholder="Update transfer tracking note">
                                                            </label>
                                                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save Status</button>
                                                        </form>
                                                    </div>
                                                </details>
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
