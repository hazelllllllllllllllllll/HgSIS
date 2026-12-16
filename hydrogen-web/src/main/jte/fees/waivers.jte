@import java.time.LocalDate
@import java.util.List
@import org.hydrogen.domain.fees.FeeAccessService.DeskAccess
@import org.hydrogen.domain.fees.FeeModels.*
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess desk
@param String activePivot
@param String notice
@param String error
@param String activeSection
@param String statusFilter
@param List<ConfidentialWaiverRequest> requests
@param List<ConfidentialWaiverEntitlement> entitlements
@param LocalDate today
@template.layout.b3c_shell(
    pageTitle = "Confidential fee waivers",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Confidential fee waivers",
    stepper = @`<span class="b3c-list-meta">Tier-3 confidential compartment · <b>${schoolName}</b></span>`,
    pivots = @`@template.fees.pivots(desk = desk, activePivot = activePivot)`,
    extraCss = "/css/fees.css",
    main = @`
        <div class="fee-page">
            <nav class="fee-subnav" aria-label="Waiver sections">
                @if (desk.canReviewWaivers())
                    <a class="app-button ${"requests".equals(activeSection) ? "app-button--main" : "app-button--standard"}"
                       href="/fees/waivers?section=requests"
                       aria-current="${"requests".equals(activeSection) ? "page" : null}">Waiver requests</a>
                @endif
                @if (desk.canManageConfidentialEntitlements())
                    <a class="app-button ${"entitlements".equals(activeSection) ? "app-button--main" : "app-button--standard"}"
                       href="/fees/waivers?section=entitlements"
                       aria-current="${"entitlements".equals(activeSection) ? "page" : null}">Automatic entitlements</a>
                @endif
            </nav>

            <div class="fee-banner fee-banner--teal">
                <div>
                    <p class="fee-banner__title">Confidential fee waivers</p>
                    <p class="fee-banner__text">Tier-3 encrypted records · every view is logged · operational ledger postings remain neutral.</p>
                </div>
            </div>

            @if (notice != null && !notice.isBlank())
                <div class="fee-banner fee-banner--ok" role="status"><p class="fee-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="fee-banner fee-banner--danger" role="alert"><p class="fee-banner__title">${error}</p></div>
            @endif

            @if ("requests".equals(activeSection))
                <div class="b3c-cols">
                    <section class="b3c-box">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title">Hardship and waiver requests</h2>
                            <span class="b3c-box__meta">Decrypted for this view · logged</span>
                        </div>
                        @if (requests.isEmpty())
                            <p class="b3c-box__empty">No waiver requests match the selected status.</p>
                        @else
                            @for (var r : requests)
                                <div class="fee-ob">
                                    <p>
                                        <b class="b3c-num">${r.requestNumber()}</b> ·
                                        <span data-pii-blur="true">${r.studentDisplayName()}</span>
                                        (<span class="b3c-num" data-pii-blur="true">${r.sisId()}</span>) ·
                                        <span class="b3c-chip">${r.status()}</span>
                                    </p>
                                    <p class="fee-note-box" data-pii-blur="true">${r.decryptedEvidence() != null ? r.decryptedEvidence() : "Encrypted"}</p>
                                    @if ("pending".equals(r.status()) && desk.canReviewWaivers())
                                        <form method="post" action="/fees/waivers/requests/${r.id()}/review" class="fee-form-grid">
                                            @template.layout.csrf()
                                            <div class="app-field">
                                                <label class="app-field__label" for="dec-${r.id()}">Decision</label>
                                                <select class="app-field__select" id="dec-${r.id()}" name="decision" required>
                                                    <option value="approved_full">Approve 100% full adjustment</option>
                                                    <option value="approved_partial">Approve partial percentage</option>
                                                    <option value="denied">Not approved</option>
                                                </select>
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="pct-${r.id()}">Partial percent (if partial)</label>
                                                <input class="app-field__input b3c-num" id="pct-${r.id()}" name="approvedPct" inputmode="decimal" placeholder="50.00">
                                            </div>
                                            <div class="app-field fee-form-grid__full">
                                                <label class="app-field__label" for="gnote-${r.id()}">Response note to family</label>
                                                <input class="app-field__input" id="gnote-${r.id()}" name="guardianResponseNote">
                                            </div>
                                            <div class="fee-form-actions">
                                                <button type="submit" class="app-button app-button--main">Save decision</button>
                                            </div>
                                        </form>
                                    @endif
                                </div>
                            @endfor
                        @endif
                    </section>

                    <section class="b3c-box">
                        <div class="b3c-box__head"><h2 class="b3c-box__title">Record desk waiver request</h2></div>
                        <form method="post" action="/fees/waivers/requests">
                            @template.layout.csrf()
                            <div class="app-field">
                                <label class="app-field__label" for="wr-stu">Student record ID</label>
                                <input class="app-field__input b3c-num" id="wr-stu" name="studentId" inputmode="numeric" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="wr-ev">Confidential hardship details (encrypted at rest)</label>
                                <textarea class="app-field__input app-field__input--multiline" id="wr-ev" name="evidencePlaintext" rows="4" required></textarea>
                            </div>
                            <div class="fee-form-actions">
                                <button type="submit" class="app-button app-button--main">Encrypt and save request</button>
                            </div>
                        </form>
                    </section>
                </div>
            @elseif ("entitlements".equals(activeSection) && desk.canManageConfidentialEntitlements())
                <div class="b3c-cols">
                    <section class="b3c-box b3c-box--flush">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title">Active confidential entitlements</h2>
                            <span class="b3c-box__meta">Decrypted for this view · logged</span>
                        </div>
                        @if (entitlements.isEmpty())
                            <p class="b3c-box__empty">No confidential waiver entitlements recorded for this school year.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Confidential waiver entitlements">
                                <table class="b3c-table-wide fee-stack">
                                    <caption class="b3c-sr-only">Confidential waiver entitlements</caption>
                                    <thead>
                                    <tr>
                                        <th scope="col">Student</th>
                                        <th scope="col">Tier</th>
                                        <th scope="col">Basis</th>
                                        <th scope="col">Effective</th>
                                        <th scope="col">Notes</th>
                                        <th scope="col">Actions</th>
                                    </tr>
                                    </thead>
                                    <tbody>
                                    @for (var e : entitlements)
                                        <tr>
                                            <td data-label="Student"><span data-pii-blur="true">${e.studentDisplayName()}</span></td>
                                            <td data-label="Tier"><span class="b3c-chip">${e.waiverTier()}</span></td>
                                            <td data-label="Basis"><span class="b3c-chip">${e.basisCategory()}</span></td>
                                            <td data-label="Effective" class="b3c-num">${e.effectiveFrom() != null ? e.effectiveFrom().toString() : "—"}</td>
                                            <td data-label="Notes"><span data-pii-blur="true">${e.decryptedNotes() != null ? e.decryptedNotes() : "—"}</span></td>
                                            <td data-label="Actions" class="b3c-table-wide__actions">
                                                @if (e.active())
                                                    <form class="fee-inline-form" method="post" action="/fees/waivers/entitlements/${e.id()}/deactivate">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--text">Deactivate</button>
                                                    </form>
                                                @else
                                                    <span class="b3c-quiet">Inactive</span>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>

                    <section class="b3c-box">
                        <div class="b3c-box__head"><h2 class="b3c-box__title">Grant automatic entitlement</h2></div>
                        <form method="post" action="/fees/waivers/entitlements">
                            @template.layout.csrf()
                            <div class="app-field">
                                <label class="app-field__label" for="ent-stu">Student record ID</label>
                                <input class="app-field__input b3c-num" id="ent-stu" name="studentId" inputmode="numeric" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="ent-tier">Entitlement tier</label>
                                <select class="app-field__select" id="ent-tier" name="waiverTier" required>
                                    <option value="tier_a_full">Tier A (full adjustment)</option>
                                    <option value="tier_b_partial">Tier B (partial adjustment)</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="ent-basis">Basis category</label>
                                <select class="app-field__select" id="ent-basis" name="basisCategory" required>
                                    <option value="district_waiver_program">District waiver program</option>
                                    <option value="hardship_approved">Hardship approved</option>
                                    <option value="mckinney_vento_foster">McKinney-Vento or foster care</option>
                                    <option value="nutrition_bridge">Nutrition eligibility bridge</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="ent-from">Effective from</label>
                                <input class="app-field__input b3c-num" id="ent-from" name="effectiveFrom" type="date" value="${today.toString()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="ent-notes">Confidential notes (encrypted at rest)</label>
                                <textarea class="app-field__input app-field__input--multiline" id="ent-notes" name="notesPlaintext" rows="3"></textarea>
                            </div>
                            <div class="fee-form-actions">
                                <button type="submit" class="app-button app-button--main">Encrypt and save entitlement</button>
                            </div>
                        </form>
                    </section>
                </div>
            @endif
        </div>
    `
)
