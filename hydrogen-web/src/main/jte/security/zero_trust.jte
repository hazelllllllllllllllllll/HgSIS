@import java.util.List
@import org.hydrogen.domain.security.ZeroTrustModels.FrozenAccountView
@import org.hydrogen.domain.security.ZeroTrustModels.SecurityAnomalyView
@import org.hydrogen.domain.security.ZeroTrustModels.UserSessionView
@import org.hydrogen.domain.security.ZeroTrustModels.ZeroTrustPolicy
@import org.hydrogen.web.security.ZeroTrustAdminController
@import org.hydrogen.web.security.ZeroTrustAdminController.InfrastructurePosture
@import org.hydrogen.web.ui.shell.UiShellContext
@import org.hydrogen.web.ui.shell.UiShellContext.FlagSlot
@param String districtName
@param boolean privacyBlurred
@param ZeroTrustPolicy policy
@param String egressAllowlistText
@param List<SecurityAnomalyView> alerts
@param int openAlertCount
@param List<UserSessionView> activeSessions
@param List<FrozenAccountView> frozenAccounts
@param boolean showResolved
@param boolean canManage
@param InfrastructurePosture posture
@param String notice = null
@param String error = null

@template.layout.district_admin_shell(
    pageTitle = "Zero-Trust Security",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = "/district/security/zero-trust",
    activeModule = "District Settings",
    activeSection = "zero-trust",
    heading = "Zero-Trust security",
    extraCss = "/css/zero_trust.css",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${openAlertCount}</b> open alert${openAlertCount == 1 ? "" : "s"} · <b class="b3c-num">${activeSessions.size()}</b> active session${activeSessions.size() == 1 ? "" : "s"}</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/account/sessions">@template.layout.icon(name = "devices")My sessions</a>
        @if (canManage)
            <form method="post" action="/district/security/zero-trust/scan" class="zt-inline-form">
                @template.layout.csrf()
                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Run anomaly scan</button>
            </form>
        @endif
    `,
    main = @`
    <div class="zt-page">
        @if (notice != null && !notice.isBlank())
            <div class="zt-banner zt-banner--ok" role="status">
                @template.layout.icon(name = "check")
                <span>${notice}</span>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="zt-banner zt-banner--danger" role="alert">
                @template.layout.icon(name = "error")
                <span>${error}</span>
            </div>
        @endif

        <dl class="b3c-figures">
            <div class="${openAlertCount > 0 ? "zt-fig--danger" : "zt-fig--ok"}">
                <dt>Open anomaly alerts</dt>
                <dd class="b3c-num">${openAlertCount}</dd>
            </div>
            <div>
                <dt>Active staff sessions</dt>
                <dd class="b3c-num">${activeSessions.size()}</dd>
            </div>
            <div class="${frozenAccounts.isEmpty() ? "" : "zt-fig--warn"}">
                <dt>Frozen accounts</dt>
                <dd class="b3c-num">${frozenAccounts.size()}</dd>
            </div>
            <div class="${policy.stepUpEnabled() ? "zt-fig--ok" : "zt-fig--warn"}">
                <dt>Step-up window</dt>
                <dd class="b3c-num">${policy.stepUpEnabled() ? policy.stepUpWindowMinutes() + " min" : "Off"}</dd>
            </div>
        </dl>

        <%-- 1. Real-Time FERPA Anomaly & Exfiltration Alerts --%>
        <section class="b3c-box b3c-box--flush zt-card" aria-labelledby="zt-alerts-heading">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="zt-alerts-heading">FERPA anomaly &amp; exfiltration alerts</h2>
                <div class="zt-head-tools">
                    @if (showResolved)
                        <a class="app-button app-button--text" href="/district/security/zero-trust">Open alerts only</a>
                    @else
                        <a class="app-button app-button--text" href="/district/security/zero-trust?showResolved=true">Show resolved history</a>
                    @endif
                </div>
            </div>
            @if (alerts.isEmpty())
                <p class="b3c-box__empty">No open security anomalies. Rapid student sweeps, off-hours exports, access probing, and mid-session drift appear here automatically.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide zt-table">
                        <caption class="b3c-sr-only">Real-time FERPA security anomaly alerts</caption>
                        <thead>
                            <tr>
                                <th scope="col">Severity</th>
                                <th scope="col">Alert &amp; summary</th>
                                <th scope="col">Account</th>
                                <th scope="col">Detected</th>
                                <th scope="col">Status</th>
                                <th scope="col"><span class="b3c-sr-only">Actions</span></th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var alert : alerts)
                                !{String sevKind = "critical".equalsIgnoreCase(alert.severity()) ? "error"
                                        : "high".equalsIgnoreCase(alert.severity()) ? "warn" : "info";}
                                <tr class="${alert.isOpen() ? "" : "b3c-row--dim"}">
                                    <td data-label="Severity">
                                        @template.layout.status_icon(
                                            kind = sevKind,
                                            label = alert.severity() + " severity anomaly",
                                            shortText = alert.severity()
                                        )
                                    </td>
                                    <td data-label="Alert">
                                        <strong>${alert.alertTypeLabel()}</strong>
                                        <p class="zt-cell-sub">${alert.summary()}</p>
                                    </td>
                                    <td data-label="Account">
                                        <span data-pii-blur>${alert.userDisplayName()}</span>
                                        @if (alert.userEmail() != null && !alert.userEmail().isBlank())
                                            <p class="zt-cell-sub" data-pii-blur>${alert.userEmail()}</p>
                                        @endif
                                    </td>
                                    <td class="b3c-num" data-label="Detected">${ZeroTrustAdminController.formatTimestamp(alert.detectedAt())}</td>
                                    <td data-label="Status">
                                        @template.layout.status_icon(
                                            kind = alert.isOpen() ? "pending" : ("auto_frozen".equals(alert.status()) ? "error" : "ok"),
                                            label = "Alert status: " + alert.status(),
                                            shortText = alert.status()
                                        )
                                    </td>
                                    <td class="b3c-table-wide__actions" data-label="Actions">
                                        @if (canManage && alert.isOpen())
                                            <div class="zt-row-actions">
                                                @if (alert.userId() != null)
                                                    <form method="post" action="/district/security/zero-trust/alerts/${alert.id()}/freeze" class="zt-inline-form">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--danger">@template.layout.icon(name = "lock")Freeze &amp; revoke</button>
                                                    </form>
                                                @endif
                                                <form method="post" action="/district/security/zero-trust/alerts/${alert.id()}/resolve" class="zt-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="status" value="dismissed">
                                                    <button type="submit" class="app-button app-button--standard">Dismiss</button>
                                                </form>
                                            </div>
                                        @elseif (alert.resolvedByName() != null)
                                            <span class="b3c-quiet">By ${alert.resolvedByName()}</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <%-- 2. Active Staff Sessions & 1-Click Compromise Kill-Switch --%>
        <section class="b3c-box b3c-box--flush zt-card" aria-labelledby="zt-sessions-heading">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="zt-sessions-heading">Active sessions &amp; compromise kill-switch</h2>
                <span class="b3c-box__meta">Revoking ends web sessions and mobile OAuth tokens immediately</span>
            </div>
            @if (activeSessions.isEmpty())
                <p class="b3c-box__empty">No active staff sessions recorded yet.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide zt-table">
                        <caption class="b3c-sr-only">Active district staff sessions</caption>
                        <thead>
                            <tr>
                                <th scope="col">Staff member</th>
                                <th scope="col">Device &amp; network</th>
                                <th scope="col">Verification signals</th>
                                <th scope="col">Last seen</th>
                                <th scope="col"><span class="b3c-sr-only">Actions</span></th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var s : activeSessions)
                                !{boolean hasStepUp = s.stepUpVerifiedAt() != null;
                                  boolean isPasskey = "passkey".equalsIgnoreCase(s.authMethod());}
                                <tr>
                                    <td data-label="Staff member">
                                        <strong data-pii-blur>${s.userDisplayName()}</strong>
                                        @if (s.currentSession())
                                            <span class="zt-pill zt-pill--current">This session</span>
                                        @endif
                                        @if (s.userEmail() != null)
                                            <p class="zt-cell-sub" data-pii-blur>${s.userEmail()}</p>
                                        @endif
                                    </td>
                                    <td data-label="Device &amp; network">
                                        @template.layout.icon_badge(
                                            icon = UiShellContext.deviceTypeIconKey(s.deviceLabel()),
                                            label = s.deviceLabel(),
                                            tip = s.deviceLabel(),
                                            shortText = s.deviceLabel()
                                        )
                                        <p class="zt-cell-sub b3c-num" data-pii-blur>${s.ipPrefix()}</p>
                                    </td>
                                    <td data-label="Verification signals">
                                        <div class="zt-cell-stack">
                                            <span>${s.authMethodLabel()}</span>
                                            @template.layout.flag_strip(slots = List.of(
                                                FlagSlot.of("sec_hw_key", "Passkey", isPasskey ? "Signed in with Passkey" : "Not a passkey sign-in", isPasskey),
                                                FlagSlot.of("sec_biometric", "Step-Up", hasStepUp ? "Step-up verified " + ZeroTrustAdminController.formatTimestamp(s.stepUpVerifiedAt()) : "No recent step-up check", hasStepUp)
                                            ))
                                        </div>
                                    </td>
                                    <td class="b3c-num" data-label="Last seen">${ZeroTrustAdminController.formatTimestamp(s.lastSeenAt())}</td>
                                    <td class="b3c-table-wide__actions" data-label="Actions">
                                        @if (canManage && !s.currentSession())
                                            <div class="zt-row-actions">
                                                <form method="post" action="/district/security/zero-trust/sessions/${s.id()}/revoke" class="zt-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--standard">Revoke</button>
                                                </form>
                                                <form method="post" action="/district/security/zero-trust/users/${s.userId()}/kill-switch" class="zt-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="freezeAccount" value="true">
                                                    <button type="submit" class="app-button app-button--danger">@template.layout.icon(name = "lock")Kill &amp; freeze</button>
                                                </form>
                                            </div>
                                        @elseif (s.currentSession())
                                            <span class="b3c-quiet">Active now</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <%-- 3. Frozen Accounts --%>
        @if (!frozenAccounts.isEmpty())
            <section class="b3c-box b3c-box--flush zt-card" aria-labelledby="zt-frozen-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="zt-frozen-heading">Frozen accounts</h2>
                    @template.layout.status_icon(kind = "error", label = "Accounts blocked from signing in", shortText = frozenAccounts.size() + " frozen")
                </div>
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide zt-table">
                        <caption class="b3c-sr-only">Frozen user accounts</caption>
                        <thead>
                            <tr>
                                <th scope="col">Account</th>
                                <th scope="col">Reason</th>
                                <th scope="col">Frozen by</th>
                                <th scope="col">Frozen at</th>
                                <th scope="col"><span class="b3c-sr-only">Action</span></th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var f : frozenAccounts)
                                <tr>
                                    <td data-label="Account">
                                        <strong data-pii-blur>${f.userDisplayName()}</strong>
                                        <p class="zt-cell-sub" data-pii-blur>${f.userEmail()}</p>
                                    </td>
                                    <td data-label="Reason">${f.reason() != null ? f.reason() : "Security freeze"}</td>
                                    <td data-label="Frozen by">${f.frozenByName()}</td>
                                    <td class="b3c-num" data-label="Frozen at">${ZeroTrustAdminController.formatTimestamp(f.frozenAt())}</td>
                                    <td class="b3c-table-wide__actions" data-label="Action">
                                        @if (canManage)
                                            <form method="post" action="/district/security/zero-trust/users/${f.userId()}/unfreeze" class="zt-inline-form">
                                                @template.layout.csrf()
                                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "check")Unfreeze</button>
                                            </form>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>
        @endif

        <div class="b3c-forms zt-grid">
            <%-- 4. Step-Up Re-Auth & Anomaly Detection Policy --%>
            <section class="b3c-box zt-card" aria-labelledby="zt-policy-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="zt-policy-heading">Step-up &amp; anomaly policy</h2>
                    @template.layout.status_icon(
                        kind = policy.stepUpEnabled() ? "verified" : "warn",
                        label = policy.stepUpEnabled() ? "Step-up re-authentication enforced" : "Step-up re-authentication paused",
                        shortText = policy.stepUpEnabled() ? "Enforced" : "Paused"
                    )
                </div>
                <form method="post" action="/district/security/zero-trust/policy" class="zt-form">
                    @template.layout.csrf()
                    <fieldset class="zt-fieldset">
                        <legend class="zt-legend">Require fresh re-authentication</legend>
                        <label class="zt-check"><input type="checkbox" name="stepUpEnabled" value="true" checked="${policy.stepUpEnabled()}"> Enable Zero-Trust step-up enforcement</label>
                        <label class="zt-check"><input type="checkbox" name="requireStepUpExports" value="true" checked="${policy.requireStepUpExports()}"> Bulk rostering &amp; CSV exports</label>
                        <label class="zt-check"><input type="checkbox" name="requireStepUpRoles" value="true" checked="${policy.requireStepUpRoles()}"> Role, permission &amp; SSO provider edits</label>
                        <label class="zt-check"><input type="checkbox" name="requireStepUpImpersonation" value="true" checked="${policy.requireStepUpImpersonation()}"> View-as-user impersonation</label>
                        <label class="zt-check"><input type="checkbox" name="requireStepUpSealed" value="true" checked="${policy.requireStepUpSealed()}"> Sealed student stability records</label>
                        <label class="zt-check"><input type="checkbox" name="autoFreezeCriticalAnomaly" value="true" checked="${policy.autoFreezeCriticalAnomaly()}"> Auto-freeze accounts on critical sweep anomaly</label>
                    </fieldset>

                    <div class="zt-num-grid">
                        <div class="app-field">
                            <label class="app-field__label" for="zt-window">Step-up window (minutes)</label>
                            <input id="zt-window" class="app-field__input b3c-num" type="number" name="stepUpWindowMinutes" min="2" max="60" value="${policy.stepUpWindowMinutes()}">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="zt-sweep">5-min student sweep threshold</label>
                            <input id="zt-sweep" class="app-field__input b3c-num" type="number" name="studentSweepThreshold" min="10" max="500" value="${policy.studentSweepThreshold()}">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="zt-start">Operating start hour (0–23)</label>
                            <input id="zt-start" class="app-field__input b3c-num" type="number" name="operatingStartHour" min="0" max="23" value="${policy.operatingStartHour()}">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="zt-end">Operating end hour (0–23)</label>
                            <input id="zt-end" class="app-field__input b3c-num" type="number" name="operatingEndHour" min="0" max="23" value="${policy.operatingEndHour()}">
                        </div>
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="zt-egress">Outbound egress allowlist (one hostname per line)</label>
                        <textarea id="zt-egress" class="app-field__input zt-textarea" name="egressAllowlistText" rows="4" placeholder="api.twilio.com&#10;api.stripe.com&#10;api.midatahub.org">${egressAllowlistText}</textarea>
                        <span class="app-field__hint">Documents and validates approved outbound domains for cloud firewall rules.</span>
                    </div>

                    @if (canManage)
                        <div class="zt-actions">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "check")Save Zero-Trust policy</button>
                        </div>
                    @endif
                </form>
            </section>

            <%-- 5. Cloud & Infrastructure Zero-Trust Posture --%>
            <section class="b3c-box zt-card" aria-labelledby="zt-posture-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="zt-posture-heading">Infrastructure &amp; cloud posture</h2>
                    <span class="b3c-box__meta">Live runtime checks</span>
                </div>
                <div class="zt-posture-grid">
                    <div class="zt-posture-item">
                        <div class="zt-posture-item__head">
                            <strong>Secure session cookies</strong>
                            @template.layout.status_icon(kind = posture.sessionCookieSecure() ? "ok" : "warn", label = posture.sessionCookieSecure() ? "HTTPS Secure flag enforced" : "Dev HTTP cookie mode", shortText = posture.sessionCookieSecure() ? "HTTPS only" : "Dev mode")
                        </div>
                        <p class="zt-cell-sub">HttpOnly, SameSite=Lax, host-only cookies backed by SQL Server JSON sessions.</p>
                    </div>
                    <div class="zt-posture-item">
                        <div class="zt-posture-item__head">
                            <strong>Envelope encryption KEKs</strong>
                            @template.layout.status_icon(kind = posture.commsKekConfigured() ? "ok" : "pending", label = posture.commsKekConfigured() ? "External Key Vault KEK configured" : "Local profile KEK active", shortText = posture.commsKekConfigured() ? "Vault KEK" : "Local key")
                        </div>
                        <p class="zt-cell-sub">Separate AES-256-GCM key rings isolate clinical notes, stability records, and comms secrets.</p>
                    </div>
                    <div class="zt-posture-item">
                        <div class="zt-posture-item__head">
                            <strong>Operator Zero-Trust IdP proxy</strong>
                            @template.layout.status_icon(kind = posture.operatorIdpProxyConfigured() ? "verified" : "neutral", label = posture.operatorIdpProxyConfigured() ? "Trusted Zero-Trust identity proxy enabled" : "Operator key sign-in mode", shortText = posture.operatorIdpProxyConfigured() ? "IdP proxy" : "Key auth")
                        </div>
                        <p class="zt-cell-sub">Supports Cloudflare Access or Entra ID identity headers in front of /operator/licenses.</p>
                    </div>
                    <div class="zt-posture-item">
                        <div class="zt-posture-item__head">
                            <strong>CSP nonces &amp; egress allowlist</strong>
                            @template.layout.status_icon(kind = "verified", label = "Per-request CSP nonces active", shortText = posture.egressDomainCount() + " domains")
                        </div>
                        <p class="zt-cell-sub">Strict nonce-based Content-Security-Policy with zero inline scripts and documented egress hosts.</p>
                    </div>
                </div>
            </section>
        </div>
    </div>
    `
)