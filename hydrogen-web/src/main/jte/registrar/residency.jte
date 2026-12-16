@import java.util.List
@import org.hydrogen.domain.registrar.RegistrarDataOpsModels.ResidencyChangeRequestRow
@import org.hydrogen.domain.registrar.RegistrarDataOpsModels.ResidencyQueueDashboard
@import org.hydrogen.web.registrar.RegistrarDataOpsController
@import org.hydrogen.web.registrar.RegistrarDataOpsController.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param ResidencyQueueDashboard dashboard
@param List<SchoolOption> schools
@param String statusFilter = ""
@param Long schoolIdFilter = null
@param Long reviewId = null
@param String notice = null
@param String error = null
!{
    String activeStatus = statusFilter == null ? "" : statusFilter.trim();
    boolean isFiltered = !activeStatus.isEmpty() || schoolIdFilter != null;
    int requestCount = dashboard.requests() != null ? dashboard.requests().size() : 0;
}
@template.layout.b3c_shell(
    pageTitle = "Residency & Address Change Queue",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Registrar",
    heading = "Residency & Address Change Queue",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.registrar.pivots(activeTab = "residency")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/students">@template.layout.icon(name = "groups")Student Directory</a>
    `,
    main = @`
    <div class="rg-page">
        @if (notice != null && !notice.isBlank())
            <div class="b3c-banner b3c-banner--ok" role="status" data-toast>
                @template.layout.icon(name = "check_circle")
                <span>${notice}</span>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="b3c-banner b3c-banner--danger" role="alert">
                @template.layout.icon(name = "error")
                <span>${error}</span>
            </div>
        @endif

        <dl class="b3c-figures" aria-label="Residency request queue counts">
            <div class="${dashboard.pendingCount() > 0 ? "rg-fig--warn" : "rg-fig--neutral"}">
                <dt>Pending Review</dt>
                <dd class="b3c-num">${dashboard.pendingCount()} <small>awaiting verification</small></dd>
            </div>
            <div class="rg-fig--ok">
                <dt>Approved</dt>
                <dd class="b3c-num">${dashboard.approvedCount()} <small>household records updated</small></dd>
            </div>
            <div class="rg-fig--danger">
                <dt>Denied</dt>
                <dd class="b3c-num">${dashboard.deniedCount()} <small>returned to family</small></dd>
            </div>
        </dl>

        <section class="b3c-box b3c-box--flush" aria-labelledby="residency-queue-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="residency-queue-title">@template.layout.icon(name = "route")Family Address &amp; Residency Requests</h2>
                <span class="b3c-box__meta b3c-num">${requestCount} ${requestCount == 1 ? "request" : "requests"} shown</span>
            </div>

            <form method="get" action="/registrar/residency-requests" class="b3c-filter rg-filter" aria-label="Filter residency change requests">
                <div class="app-field">
                    <label class="app-field__label" for="res-filter-status">Status</label>
                    <select id="res-filter-status" class="app-field__select" name="status">
                        <option value="" selected="${activeStatus.isEmpty()}">All statuses</option>
                        <option value="pending" selected="${"pending".equalsIgnoreCase(activeStatus)}">Pending Review</option>
                        <option value="approved" selected="${"approved".equalsIgnoreCase(activeStatus)}">Approved</option>
                        <option value="denied" selected="${"denied".equalsIgnoreCase(activeStatus)}">Denied</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="res-filter-school">School</label>
                    <select id="res-filter-school" class="app-field__select" name="schoolId">
                        <option value="" selected="${schoolIdFilter == null}">All schools</option>
                        @for (SchoolOption sc : schools)
                            <option value="${sc.id()}" selected="${schoolIdFilter != null && schoolIdFilter.longValue() == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="b3c-actions-row">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Filter</button>
                    @if (isFiltered)
                        <a class="app-button app-button--standard" href="/registrar/residency-requests">Clear</a>
                    @endif
                </div>
            </form>

            @if (dashboard.requests() == null || dashboard.requests().isEmpty())
                <p class="b3c-box__empty">No family address change requests match the current filter.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide" data-no-row-select>
                        <caption class="b3c-sr-only">Family home address and residency change requests</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">School</th>
                                <th scope="col">Current Address</th>
                                <th scope="col">Proposed Address</th>
                                <th scope="col">Effective Date</th>
                                <th scope="col" class="b3c-table-wide__num">Siblings</th>
                                <th scope="col">Status</th>
                                <th scope="col" class="b3c-table-wide__actions">Review</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (ResidencyChangeRequestRow req : dashboard.requests())
                                <tr>
                                    <th scope="row">
                                        <a href="/students/${req.studentId()}/record" data-pii-blur>${req.studentName()}</a>
                                        <span class="b3c-quiet b3c-num" data-pii-blur> · ${req.localId() != null ? req.localId() : "#" + req.studentId()}</span>
                                    </th>
                                    <td>${req.schoolName()}</td>
                                    <td data-pii-blur>${RegistrarDataOpsController.formatAddress(req.currentAddress())}</td>
                                    <td data-pii-blur>${RegistrarDataOpsController.formatAddress(req.proposedAddress())}</td>
                                    <td class="b3c-num">${req.effectiveDate() != null ? req.effectiveDate().toString() : "Immediate"}</td>
                                    <td class="b3c-table-wide__num b3c-num">${req.householdSiblingCount()}</td>
                                    <td><span class="b3c-chip ${RegistrarDataOpsController.statusChipClass(req.status())}">${RegistrarDataOpsController.statusLabel(req.status())}</span></td>
                                    <td class="b3c-table-wide__actions">
                                        <a class="app-button app-button--standard" href="#residency-review-${req.id()}">@template.layout.icon(name = "edit")Review</a>
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>

                <div class="b3c-details__body">
                    @for (ResidencyChangeRequestRow req : dashboard.requests())
                        !{boolean isPending = "pending".equalsIgnoreCase(req.status());
                          boolean openDrawer = (reviewId != null && reviewId.longValue() == req.id()) || isPending;}
                        <details id="residency-review-${req.id()}" class="b3c-details" open="${openDrawer}">
                            <summary>
                                <span>
                                    <strong data-pii-blur>${req.studentName()}</strong>
                                    <span class="b3c-quiet b3c-num" data-pii-blur> (${req.localId() != null ? req.localId() : "#" + req.studentId()})</span>
                                    · ${req.schoolName()}
                                    · <span class="b3c-chip ${RegistrarDataOpsController.statusChipClass(req.status())}">${RegistrarDataOpsController.statusLabel(req.status())}</span>
                                </span>
                                <span class="b3c-quiet b3c-num">Submitted ${RegistrarDataOpsController.formatTimestamp(req.createdAt())}</span>
                            </summary>
                            <div class="b3c-details__body">
                                <table class="b3c-table">
                                    <caption class="b3c-sr-only">Residency change request details</caption>
                                    <tbody>
                                        <tr><th scope="row">Submitted By</th><td data-pii-blur>${req.submittedByName() != null ? req.submittedByName() : "Parent / Guardian"}</td></tr>
                                        <tr><th scope="row">Current Household Address</th><td data-pii-blur>${RegistrarDataOpsController.formatAddress(req.currentAddress())}</td></tr>
                                        <tr><th scope="row">Proposed New Address</th><td data-pii-blur><strong>${RegistrarDataOpsController.formatAddress(req.proposedAddress())}</strong></td></tr>
                                        <tr><th scope="row">Effective Date</th><td class="b3c-num">${req.effectiveDate() != null ? req.effectiveDate().toString() : "Immediate upon approval"}</td></tr>
                                        <tr><th scope="row">Household Siblings</th><td class="b3c-num">${req.householdSiblingCount()} ${req.householdSiblingCount() == 1 ? "linked sibling" : "linked siblings"} in household</td></tr>
                                    </tbody>
                                </table>

                                @if (isPending && dashboard.canReview())
                                    <div class="b3c-forms">
                                        <form method="post" action="/registrar/residency-requests/${req.id()}/approve" class="b3c-box">
                                            @template.layout.csrf()
                                            <div class="b3c-box__head b3c-box__head--ok">
                                                <h3 class="b3c-box__title">Approve &amp; Update Household</h3>
                                            </div>
                                            <div class="b3c-inline-grid">
                                                <label class="b3c-inline-check b3c-inline-grid__full">
                                                    <input type="checkbox" name="applyToSiblings" value="true" checked="true">
                                                    <span>Apply to all household siblings (<span class="b3c-num">${req.householdSiblingCount()}</span> linked)</span>
                                                </label>
                                                <label class="b3c-inline-check b3c-inline-grid__full">
                                                    <input type="checkbox" name="notifyTransportation" value="true" checked="true">
                                                    <span>Flag Transportation for routing review</span>
                                                </label>
                                                <div class="app-field b3c-inline-grid__full">
                                                    <label class="app-field__label" for="res-approve-note-${req.id()}">Registrar verification note</label>
                                                    <input id="res-approve-note-${req.id()}" class="app-field__input" type="text" name="reviewNote" maxlength="500" placeholder="e.g., Proof of residency utility bill verified">
                                                </div>
                                                <div class="b3c-inline-grid__full b3c-actions-row">
                                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "check")Approve &amp; Update Household</button>
                                                </div>
                                            </div>
                                        </form>

                                        <form method="post" action="/registrar/residency-requests/${req.id()}/deny" class="b3c-box">
                                            @template.layout.csrf()
                                            <div class="b3c-box__head b3c-box__head--action">
                                                <h3 class="b3c-box__title">Deny Request</h3>
                                            </div>
                                            <div class="b3c-inline-grid">
                                                <div class="app-field b3c-inline-grid__full">
                                                    <label class="app-field__label" for="res-deny-note-${req.id()}">Reason for denial</label>
                                                    <input id="res-deny-note-${req.id()}" class="app-field__input" type="text" name="reviewNote" maxlength="500" placeholder="e.g., Address outside district boundary or proof of residency needed" required>
                                                </div>
                                                <div class="b3c-inline-grid__full b3c-actions-row">
                                                    <button type="submit" class="app-button app-button--standard app-button--danger">@template.layout.icon(name = "block")Deny Request</button>
                                                </div>
                                            </div>
                                        </form>
                                    </div>
                                @else
                                    <p class="b3c-note">
                                        Reviewed by <strong>${req.reviewedByName() != null ? req.reviewedByName() : "Registrar"}</strong>
                                        @if (req.reviewedAt() != null)
                                            on <span class="b3c-num">${RegistrarDataOpsController.formatTimestamp(req.reviewedAt())}</span>
                                        @endif
                                        @if (req.reviewNote() != null && !req.reviewNote().isBlank())
                                            · Note: ${req.reviewNote()}
                                        @endif
                                    </p>
                                @endif
                            </div>
                        </details>
                    @endfor
                </div>
            @endif
        </section>
    </div>
    `
)
