@import org.hydrogen.web.outreach.CommsAdminController.CommsPageModel
@param CommsPageModel page
!{var cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();}
@template.layout.b3c_shell(
    pageTitle = "Communications Delivery",
    districtName = page.districtName(),
    schoolName = "District administration",
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Outreach",
    heading = "Communications delivery",
    stepper = @`<span class="b3c-list-meta">SMTP: <b>${page.smtpStatusLabel()}</b> · Twilio: <b>${page.twilioStatusLabel()}</b></span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/outreach">@template.layout.icon(name = "open_in_new")Family outreach</a>`,
    pivots = @`
        @template.layout.pivot(label = "Family outreach", href = "/outreach", current = false)
        @template.layout.pivot(label = "Delivery providers & health", href = "/district/communications", current = true)
    `,
    main = @`
        <link rel="stylesheet" href="/css/comms_admin.css">
        <div class="cms-page">
            @if (page.errorBanner() != null)
                <div class="cms-banner cms-banner--danger" role="alert">
                    <div>
                        <p class="cms-banner__title">${page.errorBanner()}</p>
                        @if (!page.fieldProblems().isEmpty())
                            <p class="cms-banner__text">${String.join(" ", page.fieldProblems().values())}</p>
                        @endif
                    </div>
                </div>
            @elseif (page.successBanner() != null)
                <div class="cms-banner cms-banner--ok" role="status">
                    <div>
                        <p class="cms-banner__title">${page.successBanner()}</p>
                    </div>
                </div>
            @elseif (page.previewOnlyMode())
                <div class="cms-banner cms-banner--warn" role="status">
                    <div>
                        <p class="cms-banner__title">Live delivery is currently in preview and log-only mode</p>
                        <p class="cms-banner__text">Email sign-in codes, scheduled report emails, absence callouts, and emergency broadcasts will be logged only until SMTP or Twilio is configured and enabled below.</p>
                    </div>
                    <a class="app-button app-button--standard" href="#cms-smtp">Configure SMTP relay</a>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Last 7 days communications delivery summary">
                <div class="${page.emailsDeliveredPositive() ? "cms-fig--ok" : ""}">
                    <dt>Emails delivered (7d)</dt>
                    <dd class="b3c-num">${page.emailsDelivered7d()}</dd>
                </div>
                <div class="${page.smsVoiceDeliveredPositive() ? "cms-fig--ok" : ""}">
                    <dt>SMS and voice delivered (7d)</dt>
                    <dd class="b3c-num">${page.smsVoiceDelivered7d()}</dd>
                </div>
                <div class="${page.failedOrBouncedPositive() ? "cms-fig--danger" : "cms-fig--ok"}">
                    <dt>Failed or bounced (7d)</dt>
                    <dd class="b3c-num">${page.failedOrBounced7d()}</dd>
                </div>
                <div class="${page.suppressedPositive() ? "cms-fig--warn" : ""}">
                    <dt>Opt-outs and suppressed (7d)</dt>
                    <dd class="b3c-num">${page.suppressed7d()}</dd>
                </div>
            </dl>

            <div class="cms-providers">
                <section class="b3c-box" id="cms-smtp" aria-labelledby="cms-smtp-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cms-smtp-title">@template.layout.icon(name = "mail")SMTP email relay</h2>
                        @if (page.smtpLiveReady())
                            <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")${page.smtpStatusLabel()}</span>
                        @elseif ("failed".equals(page.smtpLastTestStatus()))
                            <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "error")Relay error</span>
                        @else
                            <span class="b3c-chip">Preview only</span>
                        @endif
                    </div>
                    <p class="cms-scope-note">Used for guardian and staff email sign-in codes, family outreach emails, and scheduled report delivery.</p>

                    <form method="post" action="/district/communications/smtp" class="cms-form-grid">
                        @template.layout.csrf()
                        <div class="app-toggle cms-form-grid__full">
                            <input class="app-toggle__input" type="checkbox" id="cms-smtp-enabled" name="enabled" value="true" checked="${page.smtpEnabled()}" disabled="${!page.canManage()}">
                            <span class="app-toggle__state" aria-hidden="true">
                                <span class="app-toggle__on">On</span>
                                <span class="app-toggle__off">Off</span>
                            </span>
                            <label for="cms-smtp-enabled">Enable live SMTP delivery</label>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cms-smtp-host">SMTP host</label>
                            <input class="app-field__input" id="cms-smtp-host" name="host" type="text" value="${page.smtpHost()}" placeholder="smtp.district.org" autocomplete="off" readonly="${!page.canManage()}">
                            @if (page.fieldProblems().containsKey("host"))
                                <p class="cms-field-error">${page.fieldProblems().get("host")}</p>
                            @endif
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cms-smtp-port">Port</label>
                            <input class="app-field__input b3c-num" id="cms-smtp-port" name="port" type="number" min="1" max="65535" value="${page.smtpPort()}" readonly="${!page.canManage()}">
                            @if (page.fieldProblems().containsKey("port"))
                                <p class="cms-field-error">${page.fieldProblems().get("port")}</p>
                            @endif
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cms-smtp-tls">TLS mode</label>
                            <select class="app-field__select" id="cms-smtp-tls" name="tlsMode" disabled="${!page.canManage()}">
                                <option value="starttls" selected="${"starttls".equals(page.smtpTlsMode())}">STARTTLS (recommended, port 587)</option>
                                <option value="smtps" selected="${"smtps".equals(page.smtpTlsMode())}">SMTPS implicit TLS (port 465)</option>
                            </select>
                            @if (page.fieldProblems().containsKey("tlsMode"))
                                <p class="cms-field-error">${page.fieldProblems().get("tlsMode")}</p>
                            @endif
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cms-smtp-username">SMTP username</label>
                            <input class="app-field__input" id="cms-smtp-username" name="username" type="text" value="${page.smtpUsername()}" autocomplete="off" readonly="${!page.canManage()}">
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cms-smtp-from">From address</label>
                            <input class="app-field__input" id="cms-smtp-from" name="fromAddress" type="email" value="${page.smtpFromAddress()}" placeholder="noreply@district.org" autocomplete="off" readonly="${!page.canManage()}">
                            @if (page.fieldProblems().containsKey("fromAddress"))
                                <p class="cms-field-error">${page.fieldProblems().get("fromAddress")}</p>
                            @endif
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cms-smtp-from-name">From display name</label>
                            <input class="app-field__input" id="cms-smtp-from-name" name="fromName" type="text" value="${page.smtpFromName()}" placeholder="Lincoln Public Schools" autocomplete="off" readonly="${!page.canManage()}">
                        </div>

                        <div class="cms-secret cms-form-grid__full">
                            <div class="cms-secret__head">
                                <label class="app-field__label" for="cms-smtp-password">SMTP password (write-only)</label>
                                @if (page.smtpHasPassword())
                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "lock")Configured (AES-256-GCM encrypted)</span>
                                @else
                                    <span class="b3c-chip">Not set</span>
                                @endif
                            </div>
                            <input class="app-field__input" id="cms-smtp-password" name="password" type="password" value="" autocomplete="new-password" spellcheck="false" placeholder="${page.smtpHasPassword() ? "Leave blank to keep stored password" : "Enter SMTP password"}" disabled="${!page.canManage()}">
                            <p class="cms-field-hint">Stored encrypted with AES-256-GCM and never echoed back to this page. Leave blank to keep the current password.</p>
                        </div>

                        @if (page.canManage())
                            <div class="cms-form-actions">
                                <button type="submit" class="app-button app-button--main">Save SMTP settings</button>
                            </div>
                        @endif
                    </form>

                    @if (page.canTestSend())
                        <div class="cms-test-card">
                            <form method="post" action="/district/communications/test-email" class="cms-test-card__form">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="cms-test-email-to">Send test email</label>
                                    <input class="app-field__input" id="cms-test-email-to" name="recipientEmail" type="email" required placeholder="admin@district.org" autocomplete="off">
                                </div>
                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "send")Send test email</button>
                            </form>
                            @if (!page.smtpLastTestedUtc().isEmpty())
                                <p class="cms-last-test">Last test (${page.smtpLastTestedUtc()}): ${page.smtpLastTestMessage() == null ? page.smtpLastTestStatus() : page.smtpLastTestMessage()}</p>
                            @endif
                        </div>
                    @endif
                </section>

                <section class="b3c-box" id="cms-twilio" aria-labelledby="cms-twilio-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cms-twilio-title">@template.layout.icon(name = "forum")Twilio SMS and voice</h2>
                        @if (page.twilioLiveReady())
                            <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")${page.twilioStatusLabel()}</span>
                        @elseif ("failed".equals(page.twilioLastTestStatus()))
                            <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "error")Provider error</span>
                        @else
                            <span class="b3c-chip">Preview only</span>
                        @endif
                    </div>
                    <p class="cms-scope-note">Used for attendance absence callouts, emergency broadcasts, and inbound STOP/HELP opt-out compliance.</p>

                    <form method="post" action="/district/communications/twilio" class="cms-form-grid">
                        @template.layout.csrf()
                        <div class="app-toggle cms-form-grid__full">
                            <input class="app-toggle__input" type="checkbox" id="cms-twilio-enabled" name="enabled" value="true" checked="${page.twilioEnabled()}" disabled="${!page.canManage()}">
                            <span class="app-toggle__state" aria-hidden="true">
                                <span class="app-toggle__on">On</span>
                                <span class="app-toggle__off">Off</span>
                            </span>
                            <label for="cms-twilio-enabled">Enable live Twilio SMS and voice delivery</label>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cms-twilio-sid">Account SID</label>
                            <input class="app-field__input app-code" id="cms-twilio-sid" name="accountSid" type="text" value="${page.twilioAccountSid()}" placeholder="ACxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx" autocomplete="off" readonly="${!page.canManage()}">
                            @if (page.fieldProblems().containsKey("accountSid"))
                                <p class="cms-field-error">${page.fieldProblems().get("accountSid")}</p>
                            @endif
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cms-twilio-from">From phone (E.164)</label>
                            <input class="app-field__input app-code" id="cms-twilio-from" name="fromPhoneE164" type="tel" value="${page.twilioFromPhoneE164()}" placeholder="+17345550100" autocomplete="off" readonly="${!page.canManage()}">
                            @if (page.fieldProblems().containsKey("fromPhoneE164"))
                                <p class="cms-field-error">${page.fieldProblems().get("fromPhoneE164")}</p>
                            @endif
                        </div>

                        <div class="app-field cms-form-grid__full">
                            <label class="app-field__label" for="cms-twilio-webhook-base">Public webhook base URL (optional override)</label>
                            <input class="app-field__input app-code" id="cms-twilio-webhook-base" name="webhookBaseUrl" type="url" value="${page.twilioWebhookBaseUrl()}" placeholder="https://${page.districtHost()}" autocomplete="off" readonly="${!page.canManage()}">
                            @if (page.fieldProblems().containsKey("webhookBaseUrl"))
                                <p class="cms-field-error">${page.fieldProblems().get("webhookBaseUrl")}</p>
                            @endif
                        </div>

                        <div class="cms-webhook-ref cms-form-grid__full">
                            <div class="cms-webhook-ref__head">
                                <label class="app-field__label" for="cms-twilio-webhook">Inbound SMS webhook URL (read-only)</label>
                                <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "verified")Signed X-Twilio-Signature</span>
                            </div>
                            <div class="cms-webhook-ref__row">
                                <input class="app-field__input app-code" id="cms-twilio-webhook" type="text" readonly value="${page.inboundWebhookUrl()}">
                                <button type="button" class="app-button app-button--standard" data-copy-target="cms-twilio-webhook">@template.layout.icon(name = "content_copy")Copy URL</button>
                            </div>
                            <span class="cms-field-hint" data-copy-status="cms-twilio-webhook" role="status" aria-live="polite">Configure this HTTPS endpoint in Twilio Messaging for automatic STOP and HELP handling. Status callback: ${page.statusWebhookUrl()}</span>
                        </div>

                        <div class="cms-secret cms-form-grid__full">
                            <div class="cms-secret__head">
                                <label class="app-field__label" for="cms-twilio-token">Auth token (write-only)</label>
                                @if (page.twilioHasAuthToken())
                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "lock")Configured (AES-256-GCM encrypted)</span>
                                @else
                                    <span class="b3c-chip">Not set</span>
                                @endif
                            </div>
                            <input class="app-field__input" id="cms-twilio-token" name="authToken" type="password" value="" autocomplete="new-password" spellcheck="false" placeholder="${page.twilioHasAuthToken() ? "Leave blank to keep stored auth token" : "Enter Twilio auth token"}" disabled="${!page.canManage()}">
                            @if (page.fieldProblems().containsKey("authToken"))
                                <p class="cms-field-error">${page.fieldProblems().get("authToken")}</p>
                            @endif
                            <p class="cms-field-hint">Stored encrypted with AES-256-GCM and never returned in responses. Leave blank to keep the current auth token.</p>
                        </div>

                        @if (page.canManage())
                            <div class="cms-form-actions">
                                <button type="submit" class="app-button app-button--main">Save Twilio settings</button>
                            </div>
                        @endif
                    </form>

                    @if (page.canTestSend())
                        <div class="cms-test-card">
                            <form method="post" action="/district/communications/test-sms" class="cms-test-card__form">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="cms-test-sms-to">Send test SMS</label>
                                    <input class="app-field__input app-code" id="cms-test-sms-to" name="recipientPhone" type="tel" required placeholder="+17345550199" autocomplete="off">
                                </div>
                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "send")Send test SMS</button>
                            </form>
                            @if (!page.twilioLastTestedUtc().isEmpty())
                                <p class="cms-last-test">Last test (${page.twilioLastTestedUtc()}): ${page.twilioLastTestMessage() == null ? page.twilioLastTestStatus() : page.twilioLastTestMessage()}</p>
                            @endif
                        </div>
                    @endif
                </section>
            </div>

            <form method="get" action="/district/communications#cms-events" class="b3c-filter" role="search" aria-label="Filter recent delivery events">
                <div class="app-field">
                    <label class="app-field__label" for="cms-filter-channel">Channel</label>
                    <select class="app-field__select" id="cms-filter-channel" name="channel">
                        <option value="" selected="${page.filterChannel().isEmpty()}">All channels</option>
                        <option value="email" selected="${"email".equals(page.filterChannel())}">Email</option>
                        <option value="sms" selected="${"sms".equals(page.filterChannel())}">SMS</option>
                        <option value="voice" selected="${"voice".equals(page.filterChannel())}">Voice</option>
                        <option value="test" selected="${"test".equals(page.filterChannel())}">Test</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="cms-filter-status">Status</label>
                    <select class="app-field__select" id="cms-filter-status" name="status">
                        <option value="" selected="${page.filterStatus().isEmpty()}">All statuses</option>
                        <option value="sent" selected="${"sent".equals(page.filterStatus())}">Sent</option>
                        <option value="delivered" selected="${"delivered".equals(page.filterStatus())}">Delivered</option>
                        <option value="failed" selected="${"failed".equals(page.filterStatus())}">Failed</option>
                        <option value="bounced" selected="${"bounced".equals(page.filterStatus())}">Bounced</option>
                        <option value="suppressed_opt_out" selected="${"suppressed_opt_out".equals(page.filterStatus())}">Opt-Out</option>
                        <option value="suppressed_quiet_hours" selected="${"suppressed_quiet_hours".equals(page.filterStatus())}">Quiet Hours</option>
                        <option value="inbound_stop" selected="${"inbound_stop".equals(page.filterStatus())}">Inbound STOP</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--text" href="/district/communications#cms-events">Reset</a>
            </form>

            <section class="b3c-box b3c-box--flush" id="cms-events" aria-labelledby="cms-events-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cms-events-title">Recent delivery events</h2>
                    <span class="b3c-box__meta">Zero plaintext PII · SHA-256 recipient hash prefixes only</span>
                </div>
                @if (page.events().isEmpty())
                    <p class="b3c-box__empty">No communications delivery events match the current filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="cms-events-title">
                        <table class="b3c-table-wide cms-stack">
                            <caption class="b3c-sr-only">Recent anonymized communications delivery events</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Channel</th>
                                    <th scope="col">Provider</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Recipient hash</th>
                                    <th scope="col">HTTP / error summary</th>
                                    <th scope="col">Timestamp (UTC)</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var ev : page.events())
                                    <tr>
                                        <th scope="row" data-label="Channel">
                                            <span class="b3c-chip">@template.layout.icon(name = ev.channelIcon())${ev.channelLabel()}</span>
                                        </th>
                                        <td data-label="Provider">${ev.providerLabel()}</td>
                                        <td data-label="Status">
                                            <span class="${ev.statusChipClass()}">@template.layout.icon(name = ev.statusIcon())${ev.statusLabel()}</span>
                                        </td>
                                        <td data-label="Recipient hash">
                                            <code class="app-code cms-hash b3c-num">${ev.recipientHashPrefix()}</code>
                                        </td>
                                        <td data-label="HTTP / error summary">
                                            <span class="b3c-num">${ev.httpStatusOrDash()}</span> · ${ev.errorSummaryOrAccepted()}
                                        </td>
                                        <td class="b3c-num" data-label="Timestamp (UTC)">${ev.occurredAtUtc()}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        </div>
        <script src="/js/comms_admin.js" defer nonce="${cspNonce}"></script>
    `
)
