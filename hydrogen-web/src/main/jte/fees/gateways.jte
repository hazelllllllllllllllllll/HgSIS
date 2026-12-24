@import java.util.List
@import org.hydrogen.domain.fees.FeeAccessService.DeskAccess
@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeePhase2Models.GatewayDashboardMetrics
@import org.hydrogen.domain.fees.FeePhase2Models.GatewayProfileView
@import org.hydrogen.domain.fees.FeePhase2Models.SettlementImportPreview
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess desk
@param String activePivot
@param String notice
@param String error
@param List<GatewayProfileView> gateways
@param GatewayDashboardMetrics metrics
@param GatewayProfileView editingGateway
@param SettlementImportPreview settlementPreview
@param String settlementCsv
@param Long selectedSettlementGatewayId
@param String webhookBaseUrl
@template.layout.b3c_shell(
    pageTitle = "Payment gateways",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Payment gateways",
    stepper = @`<span class="b3c-list-meta">Hosted online checkout gateways, Fund 11 and Fund 29 routing, and settlement reconciliation</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="#settlement-import">Import settlement CSV</a>
        <a class="app-button app-button--main" href="#gateway-editor">Add payment gateway</a>
    `,
    pivots = @`@template.fees.pivots(desk = desk, activePivot = activePivot)`,
    extraCss = "/css/fees.css",
    main = @`
        <div class="fee-page">
            <nav class="fee-subnav" aria-label="Settings sections">
                @if (desk.canManageCatalog())
                    <a class="app-button app-button--standard" href="/fees/settings">District defaults</a>
                @endif
                <a class="app-button app-button--main" href="/fees/settings/gateways" aria-current="page">Payment gateways</a>
                <a class="app-button app-button--standard" href="#settlement-import">Settlement import</a>
            </nav>

            @if (error != null && !error.isBlank())
                <div class="fee-banner fee-banner--danger" role="alert"><p class="fee-banner__title">${error}</p></div>
            @elseif (notice != null && !notice.isBlank())
                <div class="fee-banner fee-banner--ok" role="status"><p class="fee-banner__title">${notice}</p></div>
            @elseif (metrics.openDisputeCount() > 0)
                <div class="fee-banner fee-banner--danger" role="alert">
                    <div>
                        <p class="fee-banner__title"><span class="b3c-num">${metrics.openDisputeCount()}</span> payment dispute(s) recorded</p>
                        <p class="fee-banner__text">Offsetting reversals have posted to the affected accounts.</p>
                    </div>
                    <a class="app-button app-button--standard" href="/fees/accounts">Review accounts</a>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Payment gateway overview">
                <div>
                    <dt>Active gateways</dt>
                    <dd class="b3c-num">${metrics.activeGatewayCount()}</dd>
                </div>
                <div class="${metrics.anyLiveGateway() ? "fee-fig--ok" : "fee-fig--warn"}">
                    <dt>Gateway mode</dt>
                    <dd>${metrics.anyLiveGateway() ? "Live" : "Sandbox"}</dd>
                </div>
                <div>
                    <dt>Online settled (30d)</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(metrics.onlineSettled30d())}</dd>
                </div>
                <div class="${metrics.openDisputeCount() > 0 ? "fee-fig--danger" : "fee-fig--ok"}">
                    <dt>Open disputes</dt>
                    <dd class="b3c-num">${metrics.openDisputeCount()}</dd>
                </div>
            </dl>

            <section class="b3c-box b3c-box--flush">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">Configured payment gateways</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${gateways.size()}</span> profile(s)</span>
                </div>
                <p class="b3c-quiet b3c-box__empty">Fund 25 food-service accounts are configured separately in Cafeteria settings and are never commingled with Fund 11 or Fund 29.</p>
                @if (gateways.isEmpty())
                    <p class="b3c-box__empty">No online payment gateways configured yet. Add one below to enable online portal checkout.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Configured gateways table">
                        <table class="b3c-table-wide fee-stack b3c-table--paired">
                            <caption class="b3c-sr-only">Configured payment gateways</caption>
                            <thead>
                            <tr>
                                <th scope="col">Provider</th>
                                <th scope="col">Display name</th>
                                <th scope="col">Fund scope</th>
                                <th scope="col">Mode</th>
                                <th scope="col">Convenience fee</th>
                                <th scope="col">Status</th>
                                <th scope="col">Actions</th>
                            </tr>
                            </thead>
                            <tbody>
                            @for (var gw : gateways)
                                !{boolean isEditing = editingGateway != null && editingGateway.id() == gw.id();
                                  String rowKey = "gw-" + gw.id();}
                                <tr id="gw-row-${gw.id()}" class="b3c-inline-row${isEditing ? " is-inline-editing" : ""}" data-inline-row="${rowKey}">
                                    <td data-label="Provider">${gw.providerLabel()}</td>
                                    <td data-label="Display name">
                                        <b>${gw.displayName()}</b>
                                        <span class="b3c-quiet"> · ${gw.spiAdapterAvailable() ? "Adapter" : "Simulator"}</span>
                                    </td>
                                    <td data-label="Fund scope"><span class="b3c-chip">${gw.fundScopeLabel()}</span></td>
                                    <td data-label="Mode">
                                        <span class="b3c-chip ${"live".equals(gw.mode()) ? "b3c-chip--ok" : "b3c-chip--warn"}">
                                            ${"live".equals(gw.mode()) ? "Live" : "Sandbox"}
                                        </span>
                                    </td>
                                    <td data-label="Convenience fee" class="b3c-num">${gw.convenienceFeeSummary()}</td>
                                    <td data-label="Status">
                                        <span class="b3c-chip ${gw.active() ? "b3c-chip--ok" : ""}">
                                            ${gw.active() ? "Active" : "Inactive"}
                                        </span>
                                    </td>
                                    <td data-label="Actions" class="b3c-table-wide__actions">
                                        <span class="b3c-inline-actions">
                                            <a class="app-button app-button--text" href="/fees/settings/gateways?edit=${gw.id()}#gw-row-${gw.id()}" data-inline-edit-toggle="${rowKey}" aria-expanded="${isEditing ? "true" : "false"}" aria-controls="gw-panel-${gw.id()}">@template.layout.icon(name = "edit")Configure</a>
                                            <form class="fee-inline-form" method="post" action="/fees/settings/gateways/${gw.id()}/test">
                                                @template.layout.csrf()
                                                <button type="submit" class="app-button app-button--text">Test</button>
                                            </form>
                                        </span>
                                    </td>
                                </tr>
                                <tr id="gw-panel-${gw.id()}" class="b3c-inline-panel" data-inline-panel="${rowKey}" data-inline-owner="${rowKey}" hidden="${!isEditing}">
                                    <td colspan="7">
                                        <div class="b3c-inline-panel__wrap">
                                            <div class="b3c-inline-panel__head">
                                                <span class="b3c-inline-panel__title">Configure gateway · ${gw.displayName()}</span>
                                                <span class="b3c-inline-panel__meta">${gw.hasCredentials() ? "Credentials stored encrypted (AES-256-GCM) · leave blank to keep current values" : "Merchant keys are encrypted write-only and never displayed after saving"}</span>
                                            </div>
                                            <form method="post" action="/fees/settings/gateways" class="fee-form-grid" data-inline-form="${rowKey}">
                                                @template.layout.csrf()
                                                <input type="hidden" name="id" value="${gw.id()}">
                                                <div class="app-field">
                                                    <label class="app-field__label" for="gw-${gw.id()}-provider">Provider</label>
                                                    <select class="app-field__select" id="gw-${gw.id()}-provider" name="providerKey" required>
                                                        <option value="revtrak-hosted" selected="${"revtrak-hosted".equals(gw.providerKey())}">RevTrak hosted</option>
                                                        <option value="stripe-checkout" selected="${"stripe-checkout".equals(gw.providerKey())}">Stripe Checkout</option>
                                                        <option value="efunds-hosted" selected="${"efunds-hosted".equals(gw.providerKey())}">eFunds for Schools</option>
                                                        <option value="payschools-hosted" selected="${"payschools-hosted".equals(gw.providerKey())}">PaySchools</option>
                                                    </select>
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="gw-${gw.id()}-name">Display name</label>
                                                    <input class="app-field__input" id="gw-${gw.id()}-name" name="displayName" required maxlength="100" value="${gw.displayName()}">
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="gw-${gw.id()}-scope">Fund scope</label>
                                                    <select class="app-field__select" id="gw-${gw.id()}-scope" name="fundScope" required>
                                                        <option value="all" selected="${"all".equals(gw.fundScope())}">All student fee funds (Fund 11 and Fund 29)</option>
                                                        <option value="fund_11" selected="${"fund_11".equals(gw.fundScope())}">Fund 11 General fund only</option>
                                                        <option value="fund_29" selected="${"fund_29".equals(gw.fundScope())}">Fund 29 Student activity only</option>
                                                    </select>
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="gw-${gw.id()}-mode">Gateway mode</label>
                                                    <select class="app-field__select" id="gw-${gw.id()}-mode" name="mode" required>
                                                        <option value="sandbox" selected="${"sandbox".equals(gw.mode())}">Sandbox</option>
                                                        <option value="live" selected="${"live".equals(gw.mode())}">Live</option>
                                                    </select>
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="gw-${gw.id()}-mid">Merchant or account ID</label>
                                                    <input class="app-field__input" id="gw-${gw.id()}-mid" name="merchantId" autocomplete="off" placeholder="Leave blank to keep">
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="gw-${gw.id()}-apikey">API or secret key</label>
                                                    <input class="app-field__input" id="gw-${gw.id()}-apikey" name="apiKey" type="password" autocomplete="new-password" placeholder="Leave blank to keep">
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="gw-${gw.id()}-whsec">Webhook signing secret</label>
                                                    <input class="app-field__input" id="gw-${gw.id()}-whsec" name="webhookSecret" type="password" autocomplete="new-password" placeholder="Leave blank to keep">
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="gw-${gw.id()}-url">Hosted checkout endpoint URL</label>
                                                    <input class="app-field__input" id="gw-${gw.id()}-url" name="checkoutBaseUrl" type="url" placeholder="https://checkout.provider.example">
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="gw-${gw.id()}-paidby">Fee paid by</label>
                                                    <select class="app-field__select" id="gw-${gw.id()}-paidby" name="feePaidBy">
                                                        <option value="district" selected="${"district".equals(gw.feePaidBy())}">District absorbs processing fee</option>
                                                        <option value="guardian" selected="${"guardian".equals(gw.feePaidBy())}">Guardian pays itemized convenience fee</option>
                                                    </select>
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="gw-${gw.id()}-min">Minimum payment ($)</label>
                                                    <input class="app-field__input b3c-num" id="gw-${gw.id()}-min" name="minPaymentAmount" inputmode="decimal" value="${gw.minPaymentAmount().toPlainString()}">
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="gw-${gw.id()}-flat">Flat convenience fee ($)</label>
                                                    <input class="app-field__input b3c-num" id="gw-${gw.id()}-flat" name="convenienceFeeFlat" inputmode="decimal" value="${gw.convenienceFeeFlat().toPlainString()}">
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="gw-${gw.id()}-bps">Percentage (basis points · 295 = 2.95%)</label>
                                                    <input class="app-field__input b3c-num" id="gw-${gw.id()}-bps" name="convenienceFeeBps" inputmode="numeric" value="${gw.convenienceFeeBps()}">
                                                </div>
                                                <label class="app-check fee-form-grid__full">
                                                    <input class="app-check__input" type="checkbox" name="active" value="true" checked="${gw.active()}">
                                                    <span>Active for online portal checkout</span>
                                                </label>
                                                <div class="b3c-inline-panel__foot fee-form-grid__full">
                                                    <span class="b3c-inline-hint">Esc to cancel</span>
                                                    <a class="app-button app-button--standard b3c-inline-btn" href="/fees/settings/gateways" data-inline-edit-cancel="${rowKey}">Cancel</a>
                                                    <button type="submit" class="app-button app-button--main b3c-inline-btn">@template.layout.icon(name = "save")Save gateway</button>
                                                </div>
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

            <div class="b3c-cols" id="gateway-editor">
                <section class="b3c-box">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Add payment gateway</h2>
                    </div>
                    <form method="post" action="/fees/settings/gateways" class="fee-form-grid">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="gw-provider">Provider</label>
                            <select class="app-field__select" id="gw-provider" name="providerKey" required>
                                <option value="revtrak-hosted">RevTrak hosted</option>
                                <option value="stripe-checkout">Stripe Checkout</option>
                                <option value="efunds-hosted">eFunds for Schools</option>
                                <option value="payschools-hosted">PaySchools</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="gw-name">Display name</label>
                            <input class="app-field__input" id="gw-name" name="displayName" required maxlength="100"
                                   value=""
                                   placeholder="RevTrak District Web Store">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="gw-scope">Fund scope</label>
                            <select class="app-field__select" id="gw-scope" name="fundScope" required>
                                <option value="all" selected>All student fee funds (Fund 11 and Fund 29)</option>
                                <option value="fund_11">Fund 11 General fund only</option>
                                <option value="fund_29">Fund 29 Student activity only</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="gw-mode">Gateway mode</label>
                            <select class="app-field__select" id="gw-mode" name="mode" required>
                                <option value="sandbox" selected>Sandbox</option>
                                <option value="live">Live</option>
                            </select>
                        </div>

                        <fieldset class="fee-fieldset fee-form-grid__full">
                            <legend>Encrypted merchant credentials</legend>
                            <p class="b3c-quiet">Merchant keys are encrypted write-only and never displayed after saving.</p>
                            <div class="fee-form-grid">
                                <div class="app-field">
                                    <label class="app-field__label" for="gw-mid">Merchant or account ID</label>
                                    <input class="app-field__input" id="gw-mid" name="merchantId" autocomplete="off">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="gw-apikey">API or secret key</label>
                                    <input class="app-field__input" id="gw-apikey" name="apiKey" type="password" autocomplete="new-password">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="gw-whsec">Webhook signing secret</label>
                                    <input class="app-field__input" id="gw-whsec" name="webhookSecret" type="password" autocomplete="new-password">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="gw-url">Hosted checkout endpoint URL</label>
                                    <input class="app-field__input" id="gw-url" name="checkoutBaseUrl" type="url" placeholder="https://checkout.provider.example">
                                </div>
                            </div>
                        </fieldset>

                        <fieldset class="fee-fieldset fee-form-grid__full">
                            <legend>Convenience fee policy</legend>
                            <div class="fee-form-grid">
                                <div class="app-field">
                                    <label class="app-field__label" for="gw-paidby">Fee paid by</label>
                                    <select class="app-field__select" id="gw-paidby" name="feePaidBy">
                                        <option value="district" selected>District absorbs processing fee</option>
                                        <option value="guardian">Guardian pays itemized convenience fee</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="gw-min">Minimum payment ($)</label>
                                    <input class="app-field__input b3c-num" id="gw-min" name="minPaymentAmount" inputmode="decimal" value="1.00">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="gw-flat">Flat convenience fee ($)</label>
                                    <input class="app-field__input b3c-num" id="gw-flat" name="convenienceFeeFlat" inputmode="decimal" value="0.00">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="gw-bps">Percentage (basis points · 295 = 2.95%)</label>
                                    <input class="app-field__input b3c-num" id="gw-bps" name="convenienceFeeBps" inputmode="numeric" value="0">
                                </div>
                            </div>
                        </fieldset>

                        <label class="app-check fee-form-grid__full">
                            <input class="app-check__input" type="checkbox" name="active" value="true" checked>
                            <span>Active for online portal checkout</span>
                        </label>

                        <div class="fee-form-actions">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add gateway</button>
                        </div>
                    </form>
                </section>

                <section class="b3c-box">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Webhook and security summary</h2>
                    </div>
                    <p class="b3c-quiet">Configure your hosted payment provider to post signed settlement webhooks to:</p>
                    <p class="fee-webhook-url">${webhookBaseUrl}{providerKey}</p>
                    <ul class="fee-list">
                        <li><span>Transport security</span><span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "lock")HTTPS TLS required</span></li>
                        <li><span>Signature verification</span><span class="b3c-chip b3c-chip--ok">HMAC-SHA256 · 300s replay limit</span></li>
                        <li><span>Cardholder scope</span><span class="b3c-chip b3c-chip--ok">Zero card data enters our servers</span></li>
                        <li><span>Settlement posting</span><span class="b3c-chip b3c-chip--ok">Idempotent provider event ledger</span></li>
                    </ul>
                </section>
            </div>

            <section class="b3c-box" id="settlement-import">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">Settlement reconciliation CSV import</h2>
                    <span class="b3c-box__meta">Dry-run preview before idempotent ledger commit</span>
                </div>
                @if (gateways.isEmpty())
                    <p class="b3c-box__empty">Save at least one payment gateway profile above before importing a settlement CSV.</p>
                @else
                    <form method="post" action="/fees/settings/gateways/settlement-preview" enctype="multipart/form-data" class="fee-form-grid">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="stl-gw">Gateway</label>
                            <select class="app-field__select" id="stl-gw" name="gatewayId" required>
                                @for (var gw : gateways)
                                    <option value="${gw.id()}" selected="${selectedSettlementGatewayId != null && selectedSettlementGatewayId == gw.id()}">
                                        ${gw.displayName()} (${gw.fundScopeLabel()})
                                    </option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="stl-file">Settlement CSV file</label>
                            <input class="app-field__input" id="stl-file" name="csvFile" type="file" accept=".csv,text/csv">
                        </div>
                        <div class="app-field fee-form-grid__full">
                            <label class="app-field__label" for="stl-csv">Or paste settlement CSV rows</label>
                            <textarea class="app-field__input app-field__input--multiline" id="stl-csv" name="csvContent" rows="4"
                                      placeholder="external_payment_ref,intent_uuid,sis_id,obligation_id,gross_amount,gateway_fee,settled_date">${settlementCsv}</textarea>
                        </div>
                        <div class="fee-form-actions">
                            <button type="submit" class="app-button app-button--main">Preview settlement</button>
                        </div>
                    </form>
                @endif

                @if (settlementPreview != null)
                    <dl class="b3c-figures" aria-label="Settlement preview summary">
                        <div class="fee-fig--ok">
                            <dt>Matched</dt>
                            <dd class="b3c-num">${settlementPreview.matchedCount()}</dd>
                        </div>
                        <div>
                            <dt>Already settled · skipped</dt>
                            <dd class="b3c-num">${settlementPreview.alreadySettledCount()}</dd>
                        </div>
                        <div class="${settlementPreview.unmatchedCount() > 0 ? "fee-fig--warn" : "fee-fig--ok"}">
                            <dt>Unmatched</dt>
                            <dd class="b3c-num">${settlementPreview.unmatchedCount()}</dd>
                        </div>
                        <div>
                            <dt>Net deposit total</dt>
                            <dd class="b3c-num">${FeeModels.formatUsd(settlementPreview.totalNetDepositAmount())}</dd>
                        </div>
                    </dl>

                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Settlement preview rows">
                        <table class="b3c-table-wide fee-stack">
                            <caption class="b3c-sr-only">Settlement preview rows</caption>
                            <thead>
                            <tr>
                                <th scope="col">Line</th>
                                <th scope="col">Reference</th>
                                <th scope="col">Student</th>
                                <th scope="col">Gross</th>
                                <th scope="col">Gateway fee</th>
                                <th scope="col">Net</th>
                                <th scope="col">Status</th>
                            </tr>
                            </thead>
                            <tbody>
                            @for (var row : settlementPreview.rows())
                                <tr>
                                    <td data-label="Line" class="b3c-num">${row.lineNumber()}</td>
                                    <td data-label="Reference" class="b3c-num">${row.externalPaymentRef()}</td>
                                    <td data-label="Student"><span data-pii-blur="true">${row.studentDisplayName() != null ? row.studentDisplayName() : "—"}</span></td>
                                    <td data-label="Gross" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(row.grossAmount())}</td>
                                    <td data-label="Gateway fee" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(row.gatewayFeeAmount())}</td>
                                    <td data-label="Net" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(row.netAmount())}</td>
                                    <td data-label="Status">
                                        <span class="b3c-chip ${"matched".equals(row.status()) ? "b3c-chip--ok" : ("already_settled".equals(row.status()) ? "b3c-chip--info" : "b3c-chip--warn")}">
                                            ${row.status()}
                                        </span>
                                        <span class="b3c-quiet"> · ${row.message()}</span>
                                    </td>
                                </tr>
                            @endfor
                            </tbody>
                        </table>
                    </div>

                    @if (settlementPreview.matchedCount() > 0)
                        <form method="post" action="/fees/settings/gateways/settlement-commit" class="fee-form-actions">
                            @template.layout.csrf()
                            <input type="hidden" name="gatewayId" value="${settlementPreview.gatewayId()}">
                            <input type="hidden" name="csvContent" value="${settlementCsv}">
                            <button type="submit" class="app-button app-button--main">Commit settlement batch</button>
                        </form>
                    @endif
                @endif
            </section>
        </div>
    `
)
