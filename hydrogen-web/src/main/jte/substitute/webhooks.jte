@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.substitute.SubstitutePhase2Models.CreatedWebhookEndpoint
@import org.hydrogen.domain.substitute.SubstitutePhase2Models.ImportRunSummary
@import org.hydrogen.domain.substitute.SubstitutePhase2Models.WebhookEndpointSummary
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param boolean districtWideImport
@param Map<String, String> vendors
@param List<WebhookEndpointSummary> endpoints
@param List<ImportRunSummary> recentRuns
@param CreatedWebhookEndpoint justCreated = null
@param boolean canDesk
@param boolean canImport
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Vendor webhook endpoints",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Substitutes",
    heading = "Vendor webhook endpoints",
    stepper = @`<span class="b3c-list-meta">Signed inbound absence feeds using HMAC-SHA256 and encrypted signing secrets</span>`,
    pivots = @`
        @if (canDesk)@template.layout.pivot(label = "today", href = "/substitutes")@endif
        @template.layout.pivot(label = "feedback", href = "/substitutes/feedback")
        @if (canDesk)@template.layout.pivot(label = "payroll", href = "/substitutes/payroll")@endif
        @if (canImport)@template.layout.pivot(label = "import", href = "/substitutes/import")@endif
        @if (canImport)@template.layout.pivot(label = "webhooks", href = "/substitutes/webhooks", current = true)@endif
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/substitute.css">
        <div class="sub-page sub-touch">
            <nav class="sub-subnav" aria-label="Import and sync views">
                <a class="app-button app-button--standard" href="/substitutes/import">CSV import</a>
                <a class="app-button app-button--main" href="/substitutes/webhooks" aria-current="page">Inbound webhooks</a>
                @if (canDesk)
                    <a class="app-button app-button--standard" href="/substitutes/payroll">Payroll export</a>
                @endif
            </nav>

            @if (notice != null && !notice.isBlank())
                <div class="sx-notice" role="status">${notice}</div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            @if (justCreated != null)
                <section class="sub-banner sub-banner--orange" role="status" aria-labelledby="sub-secret-title">
                    <p class="sub-banner__title" id="sub-secret-title">Copy this signing secret now · it will not be shown again</p>
                    <p>Endpoint path: <span class="b3c-num">${justCreated.endpointPath()}</span> (${justCreated.label()})</p>
                </section>
                <div class="sub-secret-box" data-pii-blur="true">
                    <span>${justCreated.plaintextSecret()}</span>
                </div>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="sub-wh-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="sub-wh-table-title">Configured webhook endpoints</h2>
                    <span class="b3c-box__meta b3c-num">${endpoints.size()} endpoint(s)</span>
                </div>
                @if (endpoints.isEmpty())
                    <p class="b3c-box__empty">No inbound webhook endpoints have been configured yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Webhook endpoints">
                        <table class="b3c-table-wide sub-stack">
                            <caption class="b3c-sr-only">Configured substitute inbound webhook endpoints</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Label</th>
                                    <th scope="col">Vendor</th>
                                    <th scope="col">School scope</th>
                                    <th scope="col">Endpoint path</th>
                                    <th scope="col">Last received</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var ep : endpoints)
                                    <tr>
                                        <td data-label="Label"><strong>${ep.label()}</strong></td>
                                        <td data-label="Vendor">${ep.vendorLabel()}</td>
                                        <td data-label="School scope">${ep.schoolName()}</td>
                                        <td data-label="Endpoint path" class="b3c-num">${ep.endpointPath()}</td>
                                        <td data-label="Last received" class="b3c-num">${ep.lastReceivedLabel()}</td>
                                        <td data-label="Status">
                                            @if (ep.active())
                                                <span class="b3c-chip b3c-chip--ok">Active</span>
                                            @else
                                                <span class="b3c-chip">Disabled</span>
                                            @endif
                                        </td>
                                        <td data-label="Actions" class="b3c-table-wide__actions">
                                            <div class="sub-row-actions">
                                                <form method="post" action="/substitutes/webhooks/settings" class="sub-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="action" value="rotate">
                                                    <input type="hidden" name="endpointId" value="${ep.id()}">
                                                    <button type="submit" class="app-button app-button--standard">Rotate secret</button>
                                                </form>
                                                <form method="post" action="/substitutes/webhooks/settings" class="sub-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="action" value="${ep.active() ? "disable" : "enable"}">
                                                    <input type="hidden" name="endpointId" value="${ep.id()}">
                                                    <button type="submit" class="app-button app-button--text">
                                                        ${ep.active() ? "Disable" : "Enable"}
                                                    </button>
                                                </form>
                                            </div>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <div class="b3c-cols">
                <section class="b3c-box" aria-labelledby="sub-wh-add-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="sub-wh-add-title">Add webhook endpoint</h2>
                    </div>
                    <form method="post" action="/substitutes/webhooks/settings" class="sub-assign-form">
                        @template.layout.csrf()
                        <input type="hidden" name="action" value="create">
                        <div class="sub-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="wh-label">Endpoint label</label>
                                <input class="app-field__input" id="wh-label" type="text" name="label" maxlength="120" required autocomplete="off">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="wh-vendor">Vendor</label>
                                <select class="app-field__select" id="wh-vendor" name="vendor">
                                    @for (var v : vendors.entrySet())
                                        <option value="${v.getKey()}">${v.getValue()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field sub-form-grid__full">
                                <label class="app-field__label" for="wh-school">School scope</label>
                                <select class="app-field__select" id="wh-school" name="schoolId">
                                    @if (districtWideImport)
                                        <option value="">All schools (district-wide)</option>
                                    @endif
                                    @for (var sc : schools)
                                        <option value="${sc.id()}" selected="${selectedSchoolId != null && sc.id() == selectedSchoolId}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                        </div>
                        <div class="sub-assign-actions">
                            <button type="submit" class="app-button app-button--main">Create webhook endpoint</button>
                        </div>
                    </form>
                </section>

                <aside class="b3c-box" aria-labelledby="sub-wh-spec-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="sub-wh-spec-title">Signing contract</h2>
                    </div>
                    <p class="b3c-quiet">Every inbound POST must include these headers over HTTPS:</p>
                    <dl class="sub-contract-list">
                        <dt>X-Hydrogen-Timestamp</dt>
                        <dd>UTC epoch seconds within 300 seconds of server time.</dd>
                        <dt>X-Hydrogen-Signature</dt>
                        <dd>sha256=&lt;hex&gt; HMAC-SHA256 over timestamp + "." + raw request body.</dd>
                        <dt>Idempotency key</dt>
                        <dd>Deduplicated on school, vendor, external job ID, and start date.</dd>
                    </dl>
                </aside>
            </div>
        </div>
    `
)
