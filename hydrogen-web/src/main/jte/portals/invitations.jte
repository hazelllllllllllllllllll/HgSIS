@import org.hydrogen.web.staff.StaffPageModels.PortalInvitationsPage
@param PortalInvitationsPage page
@template.layout.district_admin_shell(
    pageTitle = "Guardian Portal Invitations",
    districtName = page.districtName(),
    schoolName = "District administration",
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Staff",
    activeSection = "staff",
    heading = "Guardian portal invitations",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.pendingInvitations()}</b> pending · <b class="b3c-num">${page.redeemedAccounts()}</b> redeemed</span>`,
    headerActions = @`
        @if (page.hasPrintBatch())
            <a class="app-button app-button--standard" href="/portals/invitations/print">@template.layout.icon(name = "article")Print batch packet (${page.printBatchCount()})</a>
        @endif
        <a class="app-button app-button--main" href="#stf-bulk-invite">@template.layout.icon(name = "person_add")Generate invitations</a>
    `,
    pivots = @`
        @template.staff.pivots(
            current = "invitations",
            canViewStaff = page.canViewStaff(),
            canManageInvitations = page.canManageInvitations()
        )
    `,
    extraCss = "/css/staff_admin.css",
    main = @`
        <div class="stf-page">
            @if (page.error() != null)
                <div class="stf-banner stf-banner--danger" role="alert">
                    <div>
                        <p class="stf-banner__title">Invitation request could not be completed</p>
                        <p class="stf-banner__text">${page.error()}</p>
                    </div>
                </div>
            @elseif (page.notice() != null)
                <div class="stf-banner stf-banner--ok" role="status">
                    <div>
                        <p class="stf-banner__title">${page.notice()}</p>
                    </div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Guardian portal onboarding summary">
                <div class="${page.unlinkedActiveGuardians() > 0 ? "stf-fig--warn" : "stf-fig--ok"}">
                    <dt>Unlinked active guardians</dt>
                    <dd class="b3c-num">${page.unlinkedActiveGuardians()}</dd>
                </div>
                <div>
                    <dt>Pending invitations</dt>
                    <dd class="b3c-num">${page.pendingInvitations()}</dd>
                </div>
                <div class="stf-fig--ok">
                    <dt>Redeemed accounts</dt>
                    <dd class="b3c-num">${page.redeemedAccounts()}</dd>
                </div>
                <div>
                    <dt>Expired or revoked</dt>
                    <dd class="b3c-num">${page.expiredOrRevoked()}</dd>
                </div>
            </dl>

            <form method="get" action="/portals/invitations" class="b3c-filter" role="search" aria-label="Filter guardian invitations">
                <div class="app-field">
                    <label class="app-field__label" for="inv-q">Search guardian or student</label>
                    <input class="app-field__input" id="inv-q" name="q" type="search"
                           value="${page.query()}" placeholder="Name, email, or Student ID" autocomplete="off">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="inv-school">School</label>
                    <select class="app-field__select" id="inv-school" name="schoolId">
                        <option value="" selected="${page.schoolIdFilter() == null}">All buildings</option>
                        @for (var s : page.schools())
                            <option value="${s.id()}" selected="${page.schoolIdFilter() != null && page.schoolIdFilter().longValue() == s.id()}">${s.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="inv-grade">Grade level</label>
                    <input class="app-field__input" id="inv-grade" name="grade" type="text"
                           value="${page.gradeFilter()}" placeholder="e.g., 09" maxlength="10" autocomplete="off">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="inv-status">Status</label>
                    <select class="app-field__select" id="inv-status" name="status">
                        <option value="" selected="${page.statusFilter().isEmpty()}">All</option>
                        <option value="pending" selected="${"pending".equalsIgnoreCase(page.statusFilter())}">Pending</option>
                        <option value="claimed" selected="${"claimed".equalsIgnoreCase(page.statusFilter())}">Redeemed</option>
                        <option value="expired" selected="${"expired".equalsIgnoreCase(page.statusFilter())}">Expired</option>
                        <option value="revoked" selected="${"revoked".equalsIgnoreCase(page.statusFilter())}">Revoked</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="inv-delivery">Delivery</label>
                    <select class="app-field__select" id="inv-delivery" name="delivery">
                        <option value="" selected="${page.deliveryFilter().isEmpty()}">All</option>
                        <option value="email" selected="${"email".equalsIgnoreCase(page.deliveryFilter())}">Email</option>
                        <option value="print_letter" selected="${"print_letter".equalsIgnoreCase(page.deliveryFilter())}">Printable letter</option>
                        <option value="both" selected="${"both".equalsIgnoreCase(page.deliveryFilter())}">Email &amp; print letter</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                @if (page.hasActiveFilters())
                    <a class="app-button app-button--text" href="/portals/invitations">Reset</a>
                @endif
            </form>

            <section class="b3c-box" id="stf-bulk-invite" aria-labelledby="stf-bulk-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stf-bulk-title">@template.layout.icon(name = "family_restroom")Generate guardian portal invitations</h2>
                    <span class="b3c-box__meta">Creates single-use activation codes linked to verified, unlinked guardian records</span>
                </div>
                <form method="post" action="/portals/invitations/bulk" class="stf-form-grid">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="inv-b-school">School</label>
                        <select class="app-field__select" id="inv-b-school" name="schoolId">
                            <option value="">All accessible buildings</option>
                            @for (var s : page.schools())
                                <option value="${s.id()}">${s.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="inv-b-grade">Grade level (optional)</label>
                        <input class="app-field__input" id="inv-b-grade" name="gradeLevel" type="text"
                               placeholder="Leave blank for all grades" maxlength="10" autocomplete="off">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="inv-b-sis">Single Student ID (optional)</label>
                        <input class="app-field__input app-code" id="inv-b-sis" name="studentSisId" type="text"
                               placeholder="Optional single-student filter" maxlength="32" autocomplete="off">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="inv-b-channel">Delivery method</label>
                        <select class="app-field__select" id="inv-b-channel" name="deliveryChannel">
                            <option value="email">Send activation email</option>
                            <option value="print_letter">Printable family letter packet</option>
                            <option value="both">Both email and printable letter packet</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="inv-b-expiry">Code expiration</label>
                        <select class="app-field__select" id="inv-b-expiry" name="expiryDays">
                            <option value="7">7 days</option>
                            <option value="14" selected>14 days</option>
                            <option value="30">30 days</option>
                        </select>
                    </div>
                    <div class="stf-form-actions">
                        @if (page.hasPrintBatch())
                            <a class="app-button app-button--standard" href="/portals/invitations/print">@template.layout.icon(name = "article")Print latest batch</a>
                        @endif
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "person_add")Generate invitations</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="stf-inv-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stf-inv-table-title">Issued invitations</h2>
                    <span class="b3c-box__meta b3c-num">${page.invitations().size()} shown</span>
                </div>
                @if (page.invitations().isEmpty())
                    <p class="b3c-box__empty">No guardian portal invitations match the current filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Guardian invitations table">
                        <table class="b3c-table-wide stf-stack">
                            <caption class="b3c-sr-only">Issued guardian portal invitations and activation status</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Guardian</th>
                                    <th scope="col">Email</th>
                                    <th scope="col">Linked student</th>
                                    <th scope="col">Code preview</th>
                                    <th scope="col">Delivery &amp; status</th>
                                    <th scope="col">Expires</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var inv : page.invitations())
                                    <tr>
                                        <th scope="row" data-label="Guardian"><span data-pii-blur>${inv.guardianName()}</span></th>
                                        <td data-label="Email"><span data-pii-blur>${inv.guardianEmailOrNone()}</span></td>
                                        <td data-label="Linked student"><span data-pii-blur>${inv.studentSummary()}</span></td>
                                        <td data-label="Code preview"><code class="app-code b3c-num">${inv.maskedCode()}</code></td>
                                        <td data-label="Delivery &amp; status">
                                            <span class="${inv.deliveryStatusClass()}">@template.layout.icon(name = inv.deliveryStatusIcon())${inv.deliveryStatusLabel()}</span>
                                        </td>
                                        <td class="b3c-num" data-label="Expires">${inv.expiresOnText()}</td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            @if (inv.canResendOrRevoke())
                                                <form method="post" action="/portals/invitations/${inv.id()}/resend" class="stf-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "replay")Resend</button>
                                                </form>
                                                <form method="post" action="/portals/invitations/${inv.id()}/revoke" class="stf-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--danger">Revoke</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">—</span>
                                            @endif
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
