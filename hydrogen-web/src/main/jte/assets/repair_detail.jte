@import java.util.List
@import org.hydrogen.domain.assets.AssetAccessService.DeskAccess
@import org.hydrogen.domain.assets.AssetModels
@import org.hydrogen.domain.assets.AssetPhase2Models
@import org.hydrogen.domain.assets.AssetPhase2Models.RepairTicketDetail
@import org.hydrogen.domain.assets.AssetRepairService.TechnicianOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess access
@param RepairTicketDetail ticket
@param List<TechnicianOption> technicians
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Repair ticket",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Assets",
    heading = ticket.ticketNumber(),
    focusMode = access.reachNoneOnly(),
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${ticket.assetTag()}</b> · ${ticket.modelDisplay()} · <b>${ticket.schoolName()}</b></span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/assets/repairs">Back to repairs</a>`,
    pivots = @`@template.assets.pivots(access = access, current = "repairs")`,
    extraCss = "/css/assets.css",
    main = @`
        <div class="ast-page">
            @if (notice != null && !notice.isBlank())
                <div class="ast-banner ast-banner--ok" role="status"><p class="ast-banner__title">${notice}</p></div>
            @elseif (error != null && !error.isBlank())
                <div class="ast-banner ast-banner--danger" role="alert"><p class="ast-banner__title">${error}</p></div>
            @elseif ("repaired_ready".equals(ticket.status()) && ticket.swapLoanerTag() != null)
                <div class="ast-banner ast-banner--warn" role="status">
                    <div>
                        <p class="ast-banner__title">Repaired device ready · loaner <span class="b3c-num">${ticket.swapLoanerTag()}</span> still out</p>
                        <p class="ast-banner__text">Return the temporary swap loaner and re-issue <span class="b3c-num">${ticket.assetTag()}</span> in one atomic commit.</p>
                    </div>
                    <div class="ast-banner__actions">
                        <form method="post" action="/assets/scan/swap-back" class="ast-inline-form">
                            @template.layout.csrf()
                            <input type="hidden" name="repairTicketId" value="${ticket.id()}">
                            <input type="hidden" name="primaryAssetBarcode" value="${ticket.assetTag()}">
                            <input type="hidden" name="loanerAssetBarcode" value="${ticket.swapLoanerTag()}">
                            <input type="hidden" name="returnTo" value="ticket">
                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "sync_alt")Complete swap-back</button>
                        </form>
                    </div>
                </div>
            @endif

            <div class="b3c-cols">
                <div class="ast-page">
                    <section class="b3c-box" aria-labelledby="ast-rep-summary-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ast-rep-summary-title">Device and custody summary</h2>
                            <span class="b3c-chip ${"closed".equals(ticket.status()) ? "b3c-chip--ok" : (("awaiting_parts".equals(ticket.status()) || "repaired_ready".equals(ticket.status())) ? "b3c-chip--warn" : "b3c-chip--info")}">${AssetPhase2Models.repairStatusLabel(ticket.status())}</span>
                        </div>
                        <dl class="ast-dl">
                            <div><dt>Asset tag</dt><dd class="b3c-num"><a href="/assets/items/${ticket.assetId()}">${ticket.assetTag()}</a></dd></div>
                            <div><dt>Serial number</dt><dd class="b3c-num">${ticket.serialNumber() != null ? ticket.serialNumber() : "-"}</dd></div>
                            <div><dt>Model</dt><dd>${ticket.modelDisplay()}</dd></div>
                            <div>
                                <dt>Student</dt>
                                <dd>
                                    @if (ticket.studentDisplayName() != null)
                                        <span data-pii-blur="true">${ticket.studentDisplayName()}</span>
                                        <span class="b3c-quiet b3c-num" data-pii-blur="true">${ticket.studentSisId()}</span>
                                    @else
                                        <span class="b3c-quiet">Unassigned</span>
                                    @endif
                                </dd>
                            </div>
                            <div>
                                <dt>Warranty</dt>
                                <dd>
                                    @if (ticket.inWarranty())
                                        <span class="b3c-chip b3c-chip--ok">In warranty</span>
                                        <span class="b3c-quiet b3c-num">ends ${ticket.warrantyExpiresOn().toString()}</span>
                                    @else
                                        <span class="b3c-chip">Expired or none</span>
                                    @endif
                                </dd>
                            </div>
                            <div>
                                <dt>Linked swap loaner</dt>
                                <dd>
                                    @if (ticket.swapLoanerTag() != null)
                                        <span class="b3c-chip b3c-chip--info b3c-num">${ticket.swapLoanerTag()}</span>
                                        @if (!"closed".equals(ticket.status()) && !"cancelled".equals(ticket.status()))
                                            <form method="post" action="/assets/scan/swap-back" class="ast-inline-form">
                                                @template.layout.csrf()
                                                <input type="hidden" name="repairTicketId" value="${ticket.id()}">
                                                <input type="hidden" name="primaryAssetBarcode" value="${ticket.assetTag()}">
                                                <input type="hidden" name="loanerAssetBarcode" value="${ticket.swapLoanerTag()}">
                                                <input type="hidden" name="returnTo" value="ticket">
                                                <button type="submit" class="app-button app-button--text">Swap back now</button>
                                            </form>
                                        @endif
                                    @else
                                        <span class="b3c-quiet">No swap loaner issued</span>
                                    @endif
                                </dd>
                            </div>
                        </dl>
                    </section>

                    <section class="b3c-box" aria-labelledby="ast-rma-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ast-rma-title">Diagnosis and vendor RMA</h2>
                            <span class="b3c-box__meta">Opened <span class="b3c-num">${ticket.reportedAt() != null ? ticket.reportedAt().toString().substring(0, 10) : "-"}</span> · age <span class="b3c-num">${ticket.ageDays()}</span>d</span>
                        </div>
                        <form method="post" action="/assets/repairs/${ticket.id()}/status" class="ast-form-grid">
                            @template.layout.csrf()
                            <div class="app-field">
                                <label class="app-field__label" for="rep-status">Status</label>
                                <select class="app-field__select" id="rep-status" name="status">
                                    <option value="open" selected="${"open".equals(ticket.status())}">Open</option>
                                    <option value="diagnosed" selected="${"diagnosed".equals(ticket.status())}">Diagnosed</option>
                                    <option value="awaiting_parts" selected="${"awaiting_parts".equals(ticket.status())}">Awaiting parts</option>
                                    <option value="sent_to_vendor" selected="${"sent_to_vendor".equals(ticket.status())}">Sent to vendor</option>
                                    <option value="repaired_ready" selected="${"repaired_ready".equals(ticket.status())}">Repaired — ready for swap-back</option>
                                    <option value="unrepairable_retired" selected="${"unrepairable_retired".equals(ticket.status())}">Unrepairable — retire</option>
                                    <option value="closed" selected="${"closed".equals(ticket.status())}">Closed</option>
                                    <option value="cancelled" selected="${"cancelled".equals(ticket.status())}">Cancelled</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="rep-damage-code">Damage code</label>
                                <select class="app-field__select" id="rep-damage-code" name="damageCode">
                                    <option value="cracked_screen" selected="${"cracked_screen".equals(ticket.damageCode())}">Cracked screen</option>
                                    <option value="missing_keys" selected="${"missing_keys".equals(ticket.damageCode())}">Missing keys</option>
                                    <option value="water_damage" selected="${"water_damage".equals(ticket.damageCode())}">Liquid damage</option>
                                    <option value="broken_hinge" selected="${"broken_hinge".equals(ticket.damageCode())}">Broken hinge</option>
                                    <option value="battery_charging" selected="${"battery_charging".equals(ticket.damageCode())}">Battery or charging</option>
                                    <option value="missing_charger" selected="${"missing_charger".equals(ticket.damageCode())}">Missing charger</option>
                                    <option value="missing_case" selected="${"missing_case".equals(ticket.damageCode())}">Missing case</option>
                                    <option value="cosmetic_wear" selected="${"cosmetic_wear".equals(ticket.damageCode())}">Cosmetic wear</option>
                                    <option value="hardware_failure" selected="${"hardware_failure".equals(ticket.damageCode())}">Hardware failure</option>
                                    <option value="textbook_damage" selected="${"textbook_damage".equals(ticket.damageCode())}">Textbook damage</option>
                                    <option value="other" selected="${"other".equals(ticket.damageCode())}">Other damage</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="rep-severity">Severity</label>
                                <select class="app-field__select" id="rep-severity" name="severity">
                                    <option value="minor" selected="${"minor".equals(ticket.severity())}">Minor</option>
                                    <option value="moderate" selected="${"moderate".equals(ticket.severity())}">Moderate</option>
                                    <option value="major" selected="${"major".equals(ticket.severity())}">Major</option>
                                    <option value="total_loss" selected="${"total_loss".equals(ticket.severity())}">Total loss</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="rep-tech">Assigned technician</label>
                                <select class="app-field__select" id="rep-tech" name="assignedTechUserId">
                                    <option value="">Unassigned</option>
                                    @for (var tech : technicians)
                                        <option value="${tech.userId()}" selected="${ticket.assignedTechUserId() != null && ticket.assignedTechUserId().equals(tech.userId())}">${tech.displayName()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="rep-vendor">Vendor name</label>
                                <input class="app-field__input" id="rep-vendor" name="vendorName" type="text"
                                       value="${ticket.vendorName() != null ? ticket.vendorName() : ""}" placeholder="Depot repair partner">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="rep-rma">RMA number</label>
                                <input class="app-field__input b3c-num" id="rep-rma" name="rmaNumber" type="text"
                                       value="${ticket.rmaNumber() != null ? ticket.rmaNumber() : ""}" placeholder="RMA-884120">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="rep-sent">Sent to vendor</label>
                                <input class="app-field__input b3c-num" id="rep-sent" name="sentToVendorOn" type="date"
                                       value="${ticket.sentToVendorAt() != null ? ticket.sentToVendorAt().toString().substring(0, 10) : ""}">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="rep-ret">Returned from vendor</label>
                                <input class="app-field__input b3c-num" id="rep-ret" name="returnedFromVendorOn" type="date"
                                       value="${ticket.returnedFromVendorAt() != null ? ticket.returnedFromVendorAt().toString().substring(0, 10) : ""}">
                            </div>
                            <div class="app-field ast-form-grid__full">
                                <label class="app-field__label" for="rep-diag-notes">Diagnosis notes</label>
                                <textarea class="app-field__input app-field__input--multiline" id="rep-diag-notes" name="diagnosisNotes" rows="3">${ticket.diagnosisNotes() != null ? ticket.diagnosisNotes() : ""}</textarea>
                            </div>
                            <div class="app-field ast-form-grid__full">
                                <label class="app-field__label" for="rep-res-notes">Resolution notes</label>
                                <textarea class="app-field__input app-field__input--multiline" id="rep-res-notes" name="resolutionNotes" rows="3">${ticket.resolutionNotes() != null ? ticket.resolutionNotes() : ""}</textarea>
                            </div>
                            <div class="ast-form-actions">
                                <button type="submit" class="app-button app-button--main">Save ticket</button>
                            </div>
                        </form>
                    </section>
                </div>

                <aside class="ast-page">
                    <section class="b3c-box" aria-labelledby="ast-damage-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ast-damage-title">Damage assessment and Fees bridge</h2>
                        </div>

                        <dl class="ast-cost-summary">
                            <div>
                                <dt>ADP coverage</dt>
                                <dd>
                                    @if (ticket.adpCoverage().studentEnrolled())
                                        <span class="b3c-chip b3c-chip--info">Enrolled · incident <span class="b3c-num">${ticket.adpCoverage().nextIncidentNumber()}</span></span>
                                    @else
                                        <span class="b3c-chip">Not enrolled</span>
                                    @endif
                                </dd>
                            </div>
                            <div>
                                <dt>Suggested charge</dt>
                                <dd class="b3c-num">${AssetModels.formatCents(ticket.adpCoverage().suggestedChargeCents())}</dd>
                            </div>
                        </dl>

                        !{var latest = ticket.latestAssessment();}
                        <div class="ast-bridge-state">
                            @if (ticket.feesBridgeLive())
                                @if (latest != null && "posted_to_fees".equals(latest.feeSyncStatus()))
                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Posted to student account</span>
                                    <p class="ast-bridge-state__meta b3c-num">Charge CHG-${latest.externalFeeChargeId()}${latest.feeSyncedAt() != null ? " · synced " + latest.feeSyncedAt().toString().substring(0, 10) + " UTC" : ""}</p>
                                @elseif (latest != null && "waived".equals(latest.feeSyncStatus()) && latest.externalFeeChargeId() != null)
                                    <span class="b3c-chip">Voided in student account</span>
                                    <p class="ast-bridge-state__meta b3c-num">Original charge CHG-${latest.externalFeeChargeId()} reversed.</p>
                                @else
                                    <span class="b3c-chip b3c-chip--info">Fees bridge live · posts on save</span>
                                    <p class="ast-bridge-state__meta">Billable charges post directly to student accounts in Fees.</p>
                                @endif
                            @else
                                @if (latest != null && "paid_offline".equals(latest.feeSyncStatus()))
                                    <span class="b3c-chip b3c-chip--ok">Paid offline</span>
                                @elseif (latest != null && "waived".equals(latest.feeSyncStatus()))
                                    <span class="b3c-chip">Waived</span>
                                @else
                                    <span class="b3c-chip">Tracked in Assets (Fees module not enabled)</span>
                                    <p class="ast-bridge-state__meta">Record offline settlement or waiver here; reconciles automatically if Fees is enabled later.</p>
                                @endif
                            @endif

                            @if (access.canAssessDamage() && latest != null && latest.billableAmountCents() > 0 && !"waived".equals(latest.feeSyncStatus()) && !"paid_offline".equals(latest.feeSyncStatus()))
                                <div class="ast-bridge-state__actions">
                                    @if (!"posted_to_fees".equals(latest.feeSyncStatus()))
                                        <form method="post" action="/assets/repairs/${ticket.id()}/damage/${latest.id()}/settle" class="ast-inline-form">
                                            @template.layout.csrf()
                                            <input type="hidden" name="action" value="paid_offline">
                                            <button type="submit" class="app-button app-button--standard">Mark paid offline</button>
                                        </form>
                                    @endif
                                    <form method="post" action="/assets/repairs/${ticket.id()}/damage/${latest.id()}/settle" class="ast-inline-form">
                                        @template.layout.csrf()
                                        <input type="hidden" name="action" value="waive">
                                        <button type="submit" class="app-button app-button--text">Waive charge</button>
                                    </form>
                                </div>
                            @endif
                        </div>

                        @if (access.canAssessDamage() && ticket.studentId() != null)
                            <form method="post" action="/assets/repairs/${ticket.id()}/damage" class="ast-page" data-ast-damage-form="true">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="dmg-reason">Assessment reason</label>
                                    <select class="app-field__select" id="dmg-reason" name="assessmentReason">
                                        <option value="cracked_screen" selected="${"cracked_screen".equals(ticket.damageCode())}">Cracked screen</option>
                                        <option value="missing_keys" selected="${"missing_keys".equals(ticket.damageCode())}">Missing keys</option>
                                        <option value="water_damage" selected="${"water_damage".equals(ticket.damageCode())}">Liquid damage</option>
                                        <option value="missing_charger" selected="${"missing_charger".equals(ticket.damageCode())}">Missing charger</option>
                                        <option value="missing_case" selected="${"missing_case".equals(ticket.damageCode())}">Missing case</option>
                                        <option value="lost_device">Lost device</option>
                                        <option value="stolen_no_police_report">Stolen without police report</option>
                                        <option value="textbook_damage" selected="${"textbook_damage".equals(ticket.damageCode())}">Textbook damage</option>
                                        <option value="other">Other damage</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="dmg-coverage">Coverage</label>
                                    <select class="app-field__select" id="dmg-coverage" name="coverageType" data-ast-coverage="true">
                                        <option value="billable_repair">Billable repair</option>
                                        <option value="billable_replacement">Billable replacement</option>
                                        <option value="accidental_damage_plan">Accidental Damage Plan</option>
                                        <option value="manufacturer_warranty">Manufacturer warranty ($0)</option>
                                        <option value="normal_wear_waived">Normal wear — waived ($0)</option>
                                        <option value="police_report_waived">Police report — waived ($0)</option>
                                    </select>
                                </div>
                                <div class="app-field ast-conditional" data-ast-police-wrap="true" hidden>
                                    <label class="app-field__label" for="dmg-police">Police report number</label>
                                    <input class="app-field__input b3c-num" id="dmg-police" name="policeReportNumber" type="text">
                                </div>
                                <div class="ast-form-grid">
                                    <div class="app-field">
                                        <label class="app-field__label" for="dmg-assessed">Assessed ($)</label>
                                        <input class="app-field__input b3c-num" id="dmg-assessed" name="assessedDollars" type="text"
                                               inputmode="decimal" data-ast-assessed="true"
                                               value="${AssetModels.formatCents(ticket.adpCoverage().suggestedChargeCents()).replace("$", "")}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="dmg-waived">Waived ($)</label>
                                        <input class="app-field__input b3c-num" id="dmg-waived" name="waivedDollars" type="text"
                                               inputmode="decimal" data-ast-waived="true" value="0.00">
                                    </div>
                                </div>
                                <div class="app-field">
                                    <span class="app-field__label">Billable ($)</span>
                                    <output class="ast-billable-out b3c-num" data-ast-billable="true">${AssetModels.formatCents(ticket.adpCoverage().suggestedChargeCents())}</output>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="dmg-notes">Notes</label>
                                    <textarea class="app-field__input app-field__input--multiline" id="dmg-notes" name="notes" rows="2"></textarea>
                                </div>
                                <div>
                                    <button type="submit" class="app-button app-button--main">Save assessment</button>
                                </div>
                            </form>
                        @elseif (ticket.studentId() == null)
                            <p class="b3c-box__empty">Unassigned device tickets cannot be billed to a student account.</p>
                        @else
                            <p class="b3c-box__empty">Damage assessment requires billing permission.</p>
                        @endif

                        @if (!ticket.assessments().isEmpty())
                            <div class="ast-box-foot">
                                <span class="b3c-quiet">Assessment history (<span class="b3c-num">${ticket.assessments().size()}</span>)</span>
                            </div>
                            <ol class="ast-timeline">
                                @for (var a : ticket.assessments())
                                    <li>
                                        <div class="ast-timeline__head">
                                            <strong>${AssetModels.coverageLabel(a.coverageType())}</strong>
                                            <span class="b3c-num">${AssetModels.formatCents(a.billableAmountCents())}</span>
                                        </div>
                                        <p class="ast-timeline__detail">
                                            ${AssetModels.feeSyncLabel(a.feeSyncStatus())}
                                            @if (a.externalFeeChargeId() != null)
                                                 · <span class="b3c-num">CHG-${a.externalFeeChargeId()}</span>
                                            @endif
                                            @if (a.adpIncidentNumber() != null)
                                                 · ADP incident <span class="b3c-num">#${a.adpIncidentNumber()}</span>
                                            @endif
                                        </p>
                                    </li>
                                @endfor
                            </ol>
                        @endif
                    </section>
                </aside>
            </div>
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/islands/assets_kiosk.js")}" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `
)
