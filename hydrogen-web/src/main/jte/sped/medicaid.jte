@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings
@import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidClaimBatch
@import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidConsentRecord
@import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidEligibleSession
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SpedDistrictSettings settings
@param boolean medicaidEnabled
@param String fromDate
@param String toDate
@param boolean billableOnly
@param List<MedicaidEligibleSession> eligibleSessions
@param List<MedicaidClaimBatch> batches
@param List<MedicaidConsentRecord> consents
@param int billableCount
@param int blockedCount
@param int activeConsentCount
@param int finalizedBatchCount
@param boolean canCosign = false
@param boolean canManageSettings = false
@param String notice = null
@param boolean canViewCaseload = true
@param boolean canViewCompliance = true
@param boolean canViewReferrals = false
@param boolean canViewMdr = false
@param boolean canViewServices = false
@param boolean canViewProgress = false
@param boolean canViewMedicaid = true
@param boolean canViewEl = false
@param boolean canViewPrograms = false
@param boolean canViewStability = false
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = false
<%-- Michigan SBS / Medicaid parent consent ledger, eligible session batch staging, immutable finalize, and local 837P export. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Ed · Medicaid / SBS",
    districtName = districtName,
    schoolName = "Medicaid Desk",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    heading = "Medicaid and school-based services",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${billableCount}</b> claim-ready session(s) · <b class="b3c-num">${batches.size()}</b> batch(es)</span>`,
    headerActions = @`
        @if (canCosign)
            <a class="app-button app-button--standard" href="/sped/services/cosign">@template.layout.icon(name = "supervisor_account")Co-sign queue</a>
        @endif
        @if (canManageSettings)
            <a class="app-button app-button--standard" href="/sped/settings">@template.layout.icon(name = "settings")Billing NPI settings</a>
        @endif
    `,
    pivots = @`
        @template.sped.pivots(
            current = "medicaid",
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

            @if (!medicaidEnabled)
                <div class="sped-banner sped-banner--warn" role="status">
                    <div>
                        <p class="sped-banner__title">Michigan SBS / Medicaid staging is currently disabled</p>
                        <p class="sped-banner__text">Enable Medicaid SBS claiming and configure the district billing NPI in Special Programs settings to manage consents and export local 837P batches.</p>
                    </div>
                    @if (canManageSettings)
                        <a class="app-button app-button--standard" href="/sped/settings">@template.layout.icon(name = "settings")Open settings</a>
                    @endif
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Medicaid SBS summary">
                <div class="${billableCount > 0 ? "sped-fig--ok" : ""}">
                    <dt>Claim-ready sessions</dt>
                    <dd class="b3c-num">${billableCount}</dd>
                </div>
                <div class="${blockedCount > 0 ? "sped-fig--danger" : "sped-fig--ok"}">
                    <dt>Blocked by validation</dt>
                    <dd class="b3c-num">${blockedCount}</dd>
                </div>
                <div class="sped-fig--ok">
                    <dt>Active parent consents</dt>
                    <dd class="b3c-num">${activeConsentCount}</dd>
                </div>
                <div>
                    <dt>Finalized 837P batches</dt>
                    <dd class="b3c-num">${finalizedBatchCount}</dd>
                </div>
            </dl>

            @if (medicaidEnabled)
                <form method="get" action="/sped/medicaid" class="b3c-filter" role="search" aria-label="Filter Medicaid SBS sessions">
                    <div class="app-field">
                        <label class="app-field__label" for="med-from">Service from</label>
                        <input id="med-from" class="app-field__input b3c-num" type="date" name="fromDate" value="${fromDate}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="med-to">Service to</label>
                        <input id="med-to" class="app-field__input b3c-num" type="date" name="toDate" value="${toDate}">
                    </div>
                    <label class="app-check">
                        <input class="app-check__input" type="checkbox" name="billableOnly" value="true" checked="${billableOnly}">
                        <span>Billable sessions only</span>
                    </label>
                    <button type="submit" class="app-button app-button--standard">Apply</button>
                    <a class="app-button app-button--text" href="/sped/medicaid">Reset</a>
                </form>

                <section class="b3c-box sped-touch" aria-labelledby="med-sessions-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="med-sessions-title">Eligible sessions and draft batch creation</h2>
                        <span class="b3c-box__meta">Local zero-egress 837P staging · District NPI <span class="b3c-num">${settings.districtMedicaidNpi() != null ? settings.districtMedicaidNpi() : "Not set"}</span></span>
                    </div>
                    @if (eligibleSessions.isEmpty())
                        <p class="b3c-note">No unclaimed delivered sessions with active parent Medicaid consent found in this date range.</p>
                    @else
                        <form method="post" action="/sped/medicaid/batches">
                            @template.layout.csrf()
                            <div class="sped-form-grid">
                                <div class="app-field">
                                    <label class="app-field__label" for="mb-code">Batch code (optional)</label>
                                    <input id="mb-code" class="app-field__input b3c-num" type="text" name="batchCode" maxlength="40" placeholder="Auto-generated if blank">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="mb-format">Export format</label>
                                    <select id="mb-format" class="app-field__select" name="exportFormat" required>
                                        <option value="csv_837p">837P CSV staging file</option>
                                        <option value="json_837p">837P JSON staging file</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="mb-from">Batch start date</label>
                                    <input id="mb-from" class="app-field__input b3c-num" type="date" name="serviceFromDate" value="${fromDate}" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="mb-to">Batch end date</label>
                                    <input id="mb-to" class="app-field__input b3c-num" type="date" name="serviceToDate" value="${toDate}" required>
                                </div>
                            </div>

                            <fieldset>
                                <legend>Unclaimed sessions with active Medicaid consent</legend>
                                <ul class="sped-session-list">
                                    @for (var s : eligibleSessions)
                                        <li class="sped-session-card">
                                            <div class="sped-session-card__head">
                                                @if (s.billable())
                                                    <label class="app-check">
                                                        <input class="app-check__input" type="checkbox" name="sessionIds" value="${s.sessionId()}" checked>
                                                        <strong data-pii-blur>${s.studentDisplayName()}</strong>
                                                    </label>
                                                @else
                                                    <strong data-pii-blur>${s.studentDisplayName()}</strong>
                                                @endif
                                                @if (s.billable())
                                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "verified")Billable · <span class="b3c-num">${s.computedUnits().toPlainString()}</span> unit(s)</span>
                                                @else
                                                    <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "flag")Blocked</span>
                                                @endif
                                            </div>
                                            <dl class="sped-dl">
                                                <div>
                                                    <dt>Service date</dt>
                                                    <dd class="b3c-num">${s.sessionDate() != null ? s.sessionDate().toString() : "—"}</dd>
                                                </div>
                                                <div>
                                                    <dt>Discipline &amp; CPT / ICD-10</dt>
                                                    <dd class="b3c-num">${s.providerDiscipline()} · ${s.cptHcpcsCode() != null ? s.cptHcpcsCode() : "—"} / ${s.icd10Code() != null ? s.icd10Code() : "—"}</dd>
                                                </div>
                                                <div>
                                                    <dt>Minutes &amp; provider</dt>
                                                    <dd><span class="b3c-num">${s.deliveredMinutes().toPlainString()} min</span> · ${s.renderingProviderName()}</dd>
                                                </div>
                                                <div>
                                                    <dt>Beneficiary ID</dt>
                                                    <dd class="b3c-num" data-pii-blur>${s.medicaidBeneficiaryId() != null ? s.medicaidBeneficiaryId() : "—"}</dd>
                                                </div>
                                            </dl>
                                            @if (!s.blockingErrors().isEmpty())
                                                <p class="b3c-note">Blocking errors: ${String.join("; ", s.blockingErrors())}</p>
                                            @endif
                                        </li>
                                    @endfor
                                </ul>
                            </fieldset>

                            <div class="sped-actions-row">
                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "paid")Create draft claim batch</button>
                            </div>
                        </form>
                    @endif
                </section>

                <section class="b3c-box b3c-box--flush" aria-labelledby="med-batches-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="med-batches-title">Claim batches and local 837P downloads</h2>
                        <span class="b3c-box__meta b3c-num">${batches.size()} batch(es) · zero external transmission</span>
                    </div>
                    @if (batches.isEmpty())
                        <p class="b3c-box__empty">No Medicaid SBS claim batches have been staged yet.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="med-batches-title">
                            <table class="b3c-table-wide sped-stack">
                                <caption class="b3c-sr-only">Staged and finalized Medicaid SBS claim batches</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Batch code</th>
                                        <th scope="col">Service range</th>
                                        <th scope="col">Lines &amp; units</th>
                                        <th scope="col">Status</th>
                                        <th scope="col">Action</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var b : batches)
                                        <tr>
                                            <td class="b3c-num" data-label="Batch code">
                                                <strong>${b.batchCode()}</strong>
                                                @if (b.payloadSha256Hex() != null && b.payloadSha256Hex().length() >= 12)
                                                    <span class="sped-subline b3c-num">SHA-256 ${b.payloadSha256Hex().substring(0, 12)}</span>
                                                @endif
                                            </td>
                                            <td class="b3c-num" data-label="Service range">${b.serviceFromDate() != null ? b.serviceFromDate().toString() : "—"} to ${b.serviceToDate() != null ? b.serviceToDate().toString() : "—"}</td>
                                            <td class="b3c-num" data-label="Lines &amp; units">${b.lineCount()} line(s) · ${b.totalUnits().toPlainString()} units</td>
                                            <td data-label="Status">
                                                @if (b.isFinalized())
                                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "lock")Finalized</span>
                                                @else
                                                    <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")Draft</span>
                                                @endif
                                            </td>
                                            <td class="b3c-table-wide__actions" data-label="Action">
                                                @if (!b.isFinalized())
                                                    <form method="post" action="/sped/medicaid/batches/${b.id()}/finalize" class="sped-inline-form">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "lock")Finalize</button>
                                                    </form>
                                                @endif
                                                <a class="app-button app-button--text" href="/sped/medicaid/batches/${b.id()}/export?format=csv_837p">@template.layout.icon(name = "file_download")CSV</a>
                                                <a class="app-button app-button--text" href="/sped/medicaid/batches/${b.id()}/export?format=json_837p">@template.layout.icon(name = "download")JSON</a>
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

                <section class="b3c-box b3c-box--flush" aria-labelledby="med-consents-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="med-consents-title">Parent Medicaid billing consent ledger</h2>
                        <span class="b3c-box__meta b3c-num">${consents.size()} record(s)</span>
                    </div>
                    @if (consents.isEmpty())
                        <p class="b3c-box__empty">No parent Medicaid billing consents have been recorded yet.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="med-consents-title">
                            <table class="b3c-table-wide sped-stack">
                                <caption class="b3c-sr-only">Student parent Medicaid billing consents</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Student</th>
                                        <th scope="col">Beneficiary ID</th>
                                        <th scope="col">Consent status</th>
                                        <th scope="col">Consented / annual notice</th>
                                        <th scope="col">Physician referral</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var c : consents)
                                        <tr>
                                            <td class="admin-list__name" data-label="Student">
                                                <a href="/students/${c.studentId()}/sped"><span data-pii-blur>${c.studentLastName()}, ${c.studentFirstName()}</span></a>
                                                <span class="sped-subline b3c-num" data-pii-blur>${c.studentSisId()}</span>
                                            </td>
                                            <td class="b3c-num" data-label="Beneficiary ID"><span data-pii-blur>${c.medicaidBeneficiaryId() != null ? c.medicaidBeneficiaryId() : "—"}</span></td>
                                            <td data-label="Consent status">
                                                @if (c.isActiveConsent())
                                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Consented</span>
                                                @elseif ("revoked".equalsIgnoreCase(c.consentStatus()) || "declined".equalsIgnoreCase(c.consentStatus()))
                                                    <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "block")${c.consentStatus()}</span>
                                                @else
                                                    <span class="b3c-chip">${c.consentStatus()}</span>
                                                @endif
                                            </td>
                                            <td class="b3c-num" data-label="Consented / annual notice">
                                                ${c.consentedOn() != null ? c.consentedOn().toString() : "—"}
                                                @if (c.lastAnnualNoticeOn() != null)
                                                    <span class="sped-subline b3c-num">Annual notice: ${c.lastAnnualNoticeOn().toString()}</span>
                                                @endif
                                            </td>
                                            <td class="b3c-num" data-label="Physician referral">
                                                ${c.physicianReferralOn() != null ? c.physicianReferralOn().toString() : "Not on file"}
                                                @if (c.physicianNpi() != null && !c.physicianNpi().isBlank())
                                                    <span class="sped-subline b3c-num">NPI ${c.physicianNpi()}</span>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            @endif
        </div>
    `
)
