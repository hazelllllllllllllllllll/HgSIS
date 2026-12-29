@import java.util.List
@import org.hydrogen.web.ui.shell.UiShellContext
@import org.hydrogen.web.ui.shell.UiShellContext.FlagSlot
@param org.hydrogen.web.account.UserSessionsController.UserSessionsPage page
!{String sessionWord = page.activeCount() == 1 ? "active session" : "active sessions";}
@template.layout.b3c_shell(
    pageTitle = "Active Sessions & Devices",
    districtName = page.districtName(),
    schoolName = "Account Security",
    privacyBlurred = page.privacyBlurred(),
    currentPath = "/account/sessions",
    activeModule = "Account Security",
    heading = "Active Sessions & Devices",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.activeCount()}</b> ${sessionWord}</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/account/security">@template.layout.icon(name = "admin_panel_settings")Passkeys &amp; 2FA</a>
        <a class="app-button app-button--standard" href="/security/step-up?next=%2Faccount%2Fsessions">@template.layout.icon(name = "verified")Confirm Identity</a>
    `,
    extraCss = "/css/zero_trust.css",
    main = @`
        <div class="zt-page">
            @if (page.noticeText() != null && !page.noticeText().isBlank())
                <div class="zt-banner zt-banner--${page.noticeTone()}" role="status">
                    @template.layout.icon(name = "ok".equals(page.noticeTone()) ? "check" : "info")
                    <span>${page.noticeText()}</span>
                </div>
            @endif

            <dl class="b3c-figures">
                <div>
                    <dt>Active sessions</dt>
                    <dd class="b3c-num">${page.activeCount()}</dd>
                </div>
                <div>
                    <dt>Other signed-in devices</dt>
                    <dd class="b3c-num">${page.otherActiveCount()}</dd>
                </div>
                <div>
                    <dt>Step-up window</dt>
                    <dd class="b3c-num">${page.stepUpEnabled() ? page.stepUpWindowMinutes() + " min" : "Disabled"}</dd>
                </div>
                <div>
                    <dt>Signed out (last 7 days)</dt>
                    <dd class="b3c-num">${page.revokedRecentCount()}</dd>
                </div>
            </dl>

            <section class="b3c-box zt-hero" aria-labelledby="zt-my-sessions-summary">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="zt-my-sessions-summary">Where you are signed in</h2>
                    @template.layout.status_icon(
                        kind = page.otherActiveCount() > 0 ? "active" : "ok",
                        label = page.otherActiveCount() > 0 ? "Signed in on multiple browser sessions" : "Only this device is currently signed in",
                        shortText = page.otherActiveCount() > 0 ? page.activeCount() + " active" : "This device only"
                    )
                </div>
                <p class="zt-lead">Review every browser session currently signed in as <strong data-pii-blur>${page.userDisplayName()}</strong>@if (!page.userEmail().isBlank()) (<span data-pii-blur>${page.userEmail()}</span>)@endif. If you recognize an unattended classroom workstation or unfamiliar network prefix, sign it out immediately.</p>
                <div class="zt-actions">
                    @if (page.otherActiveCount() > 0)
                        <form method="post" action="/account/sessions/revoke-others" class="zt-inline-form">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--danger">
                                @template.layout.icon(name = "logout")Sign out all other devices (${page.otherActiveCount()})
                            </button>
                        </form>
                    @else
                        <span class="zt-pill zt-pill--ok">No other active sessions found</span>
                    @endif
                </div>
            </section>

            <section class="b3c-box b3c-box--flush zt-card" aria-labelledby="zt-sessions-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="zt-sessions-table-title">Browser sessions &amp; devices</h2>
                    <span class="b3c-box__meta">Active &amp; last 7 days</span>
                </div>
                @if (page.sessions().isEmpty())
                    <p class="b3c-box__empty">No browser sessions are recorded for your account yet.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide zt-table">
                            <caption class="b3c-sr-only">Active and recently signed-out browser sessions for your account</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Device</th>
                                    <th scope="col">Network</th>
                                    <th scope="col">Sign-in &amp; signals</th>
                                    <th scope="col">Started</th>
                                    <th scope="col">Last active</th>
                                    <th scope="col">Status</th>
                                    <th scope="col"><span class="b3c-sr-only">Action</span></th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var s : page.sessions())
                                    !{String authLower = s.authMethodLabel() == null ? "" : s.authMethodLabel().toLowerCase(java.util.Locale.ROOT);
                                      boolean isPasskey = authLower.contains("passkey");
                                      boolean isMfa = s.stepUpVerified() || authLower.contains("2fa") || authLower.contains("otp") || authLower.contains("code") || isPasskey;}
                                    <tr class="${s.active() ? "" : "b3c-row--dim"}">
                                        <td data-label="Device">
                                            @template.layout.icon_badge(
                                                icon = UiShellContext.deviceTypeIconKey(s.deviceLabel()),
                                                label = s.deviceLabel(),
                                                tip = s.deviceLabel(),
                                                shortText = s.deviceLabel()
                                            )
                                            @if (s.currentSession())
                                                <span class="zt-pill zt-pill--current">This device</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num" data-label="Network" data-pii-blur>${s.ipPrefix()}</td>
                                        <td data-label="Sign-in &amp; signals">
                                            <div class="zt-cell-stack">
                                                <span>${s.authMethodLabel()}</span>
                                                @template.layout.flag_strip(slots = List.of(
                                                    FlagSlot.of("sec_hw_key", "Passkey", isPasskey ? "Signed in with Passkey (" + s.authMethodLabel() + ")" : "Signed in with " + s.authMethodLabel() + " (no Passkey)", isPasskey),
                                                    FlagSlot.of("sec_biometric", "MFA / 2FA", isMfa ? (s.stepUpVerified() ? "MFA / Step-up verified at " + s.stepUpVerifiedDisplay() : "MFA verified (" + s.authMethodLabel() + ")") : "MFA / Step-up not yet verified on this session", isMfa)
                                                ))
                                            </div>
                                        </td>
                                        <td class="b3c-num" data-label="Started">${s.createdAtDisplay()}</td>
                                        <td class="b3c-num" data-label="Last active">${s.lastSeenAtDisplay()}</td>
                                        <td data-label="Status">
                                            @if (s.active())
                                                @template.layout.status_icon(
                                                    kind = s.currentSession() ? "current" : "active",
                                                    label = s.currentSession() ? "Current active session" : "Active session on another device",
                                                    shortText = s.currentSession() ? "Current" : "Active"
                                                )
                                            @else
                                                @template.layout.status_icon(
                                                    kind = "revoked",
                                                    label = "Signed out: " + s.revokedReasonDisplay(),
                                                    shortText = "Signed out"
                                                )
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            @if (s.active() && !s.currentSession())
                                                <form method="post" action="/account/sessions/${s.id()}/revoke" class="zt-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--text app-button--danger">Sign out</button>
                                                </form>
                                            @elseif (s.currentSession())
                                                <span class="b3c-quiet">Active now</span>
                                            @else
                                                <span class="b3c-quiet">${s.revokedReasonDisplay()}</span>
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
