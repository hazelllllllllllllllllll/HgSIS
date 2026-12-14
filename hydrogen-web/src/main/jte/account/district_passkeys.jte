@param org.hydrogen.web.account.DistrictPasskeysPage page
@template.layout.b3c_shell(
    pageTitle = "District passkeys",
    districtName = page.districtName(),
    schoolName = "District administration",
    privacyBlurred = page.privacyBlurred(),
    currentPath = "/district/security/passkeys",
    activeModule = "Roles",
    heading = "District passkeys",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.activePasskeys()}</b> active passkey(s) across <b class="b3c-num">${page.usersProtected()}</b> user(s)</span>`,
    pivots = @`
        @template.layout.pivot(label = "my security", href = "/account/security", current = false)
        @template.layout.pivot(label = "district passkeys", href = "/district/security/passkeys", current = true)
    `,
    main = @`
        <link rel="stylesheet" href="/css/passkeys.css">
        <div class="pk-page">
            @if (page.notice() != null && !page.notice().isBlank())
                <div class="pk-banner pk-banner--${page.noticeTone()}" role="status">
                    @template.layout.icon(name = "ok".equals(page.noticeTone()) ? "check" : "danger".equals(page.noticeTone()) ? "error" : "info")
                    <span>${page.notice()}</span>
                </div>
            @endif

            <dl class="b3c-figures">
                <div>
                    <dt>Active passkeys</dt>
                    <dd class="b3c-num">${page.activePasskeys()}</dd>
                </div>
                <div class="pk-fig--ok">
                    <dt>Hardware-bound keys</dt>
                    <dd class="b3c-num">${page.hardwareBoundPasskeys()}</dd>
                </div>
                <div>
                    <dt>Users protected</dt>
                    <dd class="b3c-num">${page.usersProtected()}</dd>
                </div>
                <div class="${page.cloneAlertsLast30Days() > 0 ? "pk-fig--danger" : "pk-fig--ok"}">
                    <dt>Clone alerts (30 days)</dt>
                    <dd class="b3c-num">${page.cloneAlertsLast30Days()}</dd>
                </div>
            </dl>

            <section class="b3c-box" aria-labelledby="pk-policy-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pk-policy-title">District passkey policy</h2>
                    <span class="b3c-box__meta">Applies immediately to new ceremonies</span>
                </div>
                <form method="post" action="/district/security/passkeys/policy" class="pk-policy-form">
                    @template.layout.csrf()
                    <input type="hidden" name="rowVersion" value="${page.policyRowVersionBase64()}">

                    <label class="app-check">
                        <input class="app-check__input" type="checkbox" name="enabled" value="true" checked="${page.policyEnabled()}">
                        <span>Enable passkeys and hardware security keys for this district</span>
                    </label>
                    <label class="app-check">
                        <input class="app-check__input" type="checkbox" name="requireUvForPrivileged" value="true" checked="${page.requireUvForPrivileged()}">
                        <span>Require biometric or PIN verification (UV) for privileged roles (${page.privilegedRoleKeysDisplay()})</span>
                    </label>
                    <label class="app-check">
                        <input class="app-check__input" type="checkbox" name="requireUvForAllStaff" value="true" checked="${page.requireUvForAllStaff()}">
                        <span>Require biometric or PIN verification (UV) for all staff accounts</span>
                    </label>
                    <label class="app-check">
                        <input class="app-check__input" type="checkbox" name="hardwareOnlyForDistrictAdmin" value="true" checked="${page.hardwareOnlyForDistrictAdmin()}">
                        <span>Require non-synced hardware security keys for district_admin accounts</span>
                    </label>
                    <label class="app-check">
                        <input class="app-check__input" type="checkbox" name="allowPortalPasskeys" value="true" checked="${page.allowPortalPasskeys()}">
                        <span>Allow Parent Portal and Student Portal passkeys</span>
                    </label>

                    <div class="app-field pk-policy-max">
                        <label class="app-field__label" for="pkMaxPerUser">Maximum active passkeys per user</label>
                        <input class="app-field__input b3c-num" id="pkMaxPerUser" name="maxPasskeysPerUser"
                               type="number" min="1" max="25" value="${page.maxPasskeysPerUser()}" required>
                    </div>

                    <div class="pk-actions">
                        <button type="submit" class="app-button app-button--main">Save policy</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="pk-district-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pk-district-list-title">Enrolled district credentials</h2>
                    <span class="b3c-box__meta">Lost or stolen device revocation</span>
                </div>
                <div class="pk-filter-pad">
                    <form method="get" action="/district/security/passkeys" class="b3c-filter">
                        <div class="app-field">
                            <label class="app-field__label" for="pkSearchInput">Search user or key label</label>
                            <input class="app-field__input" id="pkSearchInput" name="q" type="search" value="${page.searchQuery()}" placeholder="Email, name, or key label">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pkStatusSelect">Status</label>
                            <select class="app-field__select" id="pkStatusSelect" name="status">
                                <option value="active" selected="${"active".equals(page.statusFilter())}">Active</option>
                                <option value="clone" selected="${"clone".equals(page.statusFilter())}">Clone alerts</option>
                                <option value="revoked" selected="${"revoked".equals(page.statusFilter())}">Revoked</option>
                                <option value="all" selected="${"all".equals(page.statusFilter())}">All credentials</option>
                            </select>
                        </div>
                        <div class="pk-actions">
                            <button type="submit" class="app-button app-button--standard">Apply</button>
                            <a class="app-button app-button--text" href="/district/security/passkeys">Reset</a>
                        </div>
                    </form>
                </div>

                @if (page.credentials().isEmpty())
                    <p class="b3c-box__empty">No passkeys match the selected filter.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide pk-table">
                            <caption class="b3c-sr-only">Enrolled passkeys and security keys in this district</caption>
                            <thead>
                                <tr>
                                    <th scope="col">User</th>
                                    <th scope="col">Key label</th>
                                    <th scope="col">Type</th>
                                    <th scope="col">Verification</th>
                                    <th scope="col">Last used</th>
                                    <th scope="col">Status</th>
                                    <th scope="col"><span class="b3c-sr-only">Action</span></th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : page.credentials())
                                    <tr>
                                        <td data-label="User">
                                            <div class="pk-user-cell">
                                                <strong data-pii-blur>${row.userDisplayName()}</strong>
                                                <span class="b3c-quiet" data-pii-blur>${row.userEmail()}</span>
                                            </div>
                                        </td>
                                        <td class="admin-list__name" data-label="Key label">${row.label()}</td>
                                        <td data-label="Type">${row.typeSummary()}</td>
                                        <td data-label="Verification">${row.uvCapable() ? "Biometric or PIN (UV)" : "Presence only (UP)"}</td>
                                        <td class="b3c-num" data-label="Last used">${row.lastUsedAtDisplay()}</td>
                                        <td data-label="Status">
                                            @if (row.cloneSuspected())
                                                <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "warning")Clone alert · Revoked</span>
                                            @elseif (row.revoked())
                                                <span class="b3c-chip">@template.layout.icon(name = "block")Revoked</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            @if (!row.revoked())
                                                <form method="post" action="/district/security/passkeys/${row.id()}/revoke" class="pk-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--text app-button--danger">Revoke</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet" data-pii-blur>${row.revokedByLabel()}</span>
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
