@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.TeacherAccommodationQueueItem
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<TeacherAccommodationQueueItem> items
@param int totalCount
@param int acknowledgedCount
@param int pendingCount
@param String statusFilter
@param boolean canViewAudit = false
@param String notice = null
@param boolean canViewCaseload = false
@param boolean canViewCompliance = false
@param boolean canViewReferrals = false
@param boolean canViewMdr = false
@param boolean canViewServices = false
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
@param boolean canViewEl = false
@param boolean canViewPrograms = false
@param boolean canViewStability = false
@param boolean canViewMyReceipts = true
@param boolean canViewReceiptAudit = false
@param boolean canManageSettings = false
<%-- Teacher Tier-1 "My Students' Accommodations" read-receipt queue. Strictly Tier-1 accommodations only; zero Tier 2/3 data. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Ed · My Students' Accommodations",
    districtName = districtName,
    schoolName = "Classroom Supports",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    heading = "My students' accommodations",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${pendingCount}</b> awaiting review · <b class="b3c-num">${acknowledgedCount}</b> acknowledged</span>`,
    headerActions = @`
        @if (canViewAudit)
            <a class="app-button app-button--standard" href="/sped/accommodations/audit">@template.layout.icon(name = "receipt_long")Compliance audit</a>
        @endif
    `,
    pivots = @`
        @template.sped.pivots(
            current = "my-receipts",
            canViewCaseload = canViewCaseload,
            canViewCompliance = canViewCompliance,
            canViewReferrals = canViewReferrals,
            canViewMdr = canViewMdr,
            canViewServices = canViewServices,
            canViewProgress = canViewProgress,
            canViewMedicaid = canViewMedicaid,
            canViewEl = canViewEl,
            canViewPrograms = canViewPrograms,
            canViewStability = canViewStability,
            canViewMyReceipts = canViewMyReceipts,
            canViewReceiptAudit = canViewReceiptAudit,
            canManageSettings = canManageSettings
        )
    `,
    extraCss = "/css/students.css,/css/sped.css",
    main = @`
        <div class="tier-page">
            @if (notice != null && !notice.isBlank())
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            @if (pendingCount > 0)
                <div class="sped-banner sped-banner--warn" role="status">
                    <div>
                        <p class="sped-banner__title">Accommodations awaiting your review</p>
                        <p class="sped-banner__text">
                            <span class="b3c-num">${pendingCount}</span> student accommodation list(s) on your active roster need your 1-click confirmation.
                        </p>
                    </div>
                    <a class="app-button app-button--standard" href="/sped/accommodations/my-receipts?status=pending">@template.layout.icon(name = "how_to_reg")Show pending only</a>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Accommodation read-receipt summary">
                <div>
                    <dt>Students on your roster</dt>
                    <dd class="b3c-num">${totalCount}</dd>
                </div>
                <div class="${pendingCount > 0 ? "sped-fig--warn" : "sped-fig--ok"}">
                    <dt>Awaiting review</dt>
                    <dd class="b3c-num">${pendingCount}</dd>
                </div>
                <div class="sped-fig--ok">
                    <dt>Acknowledged</dt>
                    <dd class="b3c-num">${acknowledgedCount}</dd>
                </div>
            </dl>

            <nav class="sped-subnav" aria-label="Filter my students' accommodations">
                <a class="app-button ${"all".equalsIgnoreCase(statusFilter) ? "app-button--main" : "app-button--standard"}" href="/sped/accommodations/my-receipts?status=all" aria-current="${"all".equalsIgnoreCase(statusFilter) ? "page" : null}">All (<span class="b3c-num">${totalCount}</span>)</a>
                <a class="app-button ${"pending".equalsIgnoreCase(statusFilter) ? "app-button--main" : "app-button--standard"}" href="/sped/accommodations/my-receipts?status=pending" aria-current="${"pending".equalsIgnoreCase(statusFilter) ? "page" : null}">Pending (<span class="b3c-num">${pendingCount}</span>)</a>
                <a class="app-button ${"acknowledged".equalsIgnoreCase(statusFilter) ? "app-button--main" : "app-button--standard"}" href="/sped/accommodations/my-receipts?status=acknowledged" aria-current="${"acknowledged".equalsIgnoreCase(statusFilter) ? "page" : null}">Acknowledged (<span class="b3c-num">${acknowledgedCount}</span>)</a>
            </nav>

            <p class="b3c-note">Tier 1 classroom view: displays only active classroom and testing accommodations for students currently scheduled in your sections. No disability classifications, goals, or confidential notes appear here.</p>

            @if (items.isEmpty())
                <section class="b3c-box" aria-labelledby="my-receipts-empty-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="my-receipts-empty-title">Assigned student accommodations</h2>
                    </div>
                    <p class="b3c-note">No active student accommodations match the selected filter.</p>
                </section>
            @else
                <ul class="sped-session-list sped-touch">
                    @for (var item : items)
                        <li class="tier tier--1">
                            <div class="tier__head">
                                <p class="tier__kicker">@template.layout.icon(name = "groups")Tier 1 · Classroom &amp; testing accommodations</p>
                                <h2 class="tier__title" data-pii-blur>${item.studentDisplayName()}</h2>
                                <p class="tier__who">
                                    <span class="b3c-num" data-pii-blur>${item.studentSisId()}</span>
                                    @if (item.courseTitle() != null && !item.courseTitle().isBlank())
                                        · ${item.courseTitle()}
                                        @if (item.sectionNumber() != null && !item.sectionNumber().isBlank())
                                            (Sec <span class="b3c-num">${item.sectionNumber()}</span>)
                                        @endif
                                    @endif
                                    @if (item.hostOnly())
                                        · Host-school approved list
                                    @endif
                                </p>
                            </div>
                            <div class="tier__body">
                                <ul class="tier-acc">
                                    @for (var acc : item.accommodations())
                                        <li>
                                            @template.layout.icon(name = "check")
                                            <span><strong>${acc.categoryLabel()}:</strong> ${acc.description()}</span>
                                        </li>
                                    @endfor
                                </ul>
                            </div>
                            <div class="tier__foot">
                                <span class="b3c-num">${item.accommodations().size()} active accommodation(s)</span>
                                @if (item.acknowledged())
                                    <span class="b3c-chip b3c-chip--ok">
                                        @template.layout.icon(name = "check_circle")Reviewed
                                        @if (item.acknowledgedAt() != null)
                                            on <span class="b3c-num">${item.acknowledgedAt().toString().substring(0, 10)}</span>
                                        @endif
                                    </span>
                                @else
                                    <form method="post" action="/sped/accommodations/${item.supportPlanId()}/acknowledge" class="sped-inline-form">
                                        @template.layout.csrf()
                                        <input type="hidden" name="status" value="${statusFilter}">
                                        @if (item.sectionId() != null)
                                            <input type="hidden" name="sectionId" value="${item.sectionId()}">
                                        @endif
                                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "how_to_reg")Confirm I have reviewed these accommodations</button>
                                    </form>
                                @endif
                            </div>
                        </li>
                    @endfor
                </ul>
            @endif
        </div>
    `
)
