@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.cafeteria.CafeteriaModels.VerificationDashboard
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param VerificationDashboard dashboard
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Federal verification",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Meal eligibility",
    stepper = @`<span class="b3c-list-meta">School year <b class="b3c-num">${dashboard.schoolYearName()}</b> · Nutrition Desk</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/cafeteria/eligibility/verification/fns742.csv">FNS-742 summary</a>
    `,
    pivots = @`
        @template.cafeteria.subnav(
            current = "eligibility",
            section = "pivots",
            posEnabled = deskAccess.posEnabled(),
            canOperatePos = deskAccess.canOperatePos(),
            canAccounts = deskAccess.canViewAccounts(),
            canVoidAdjust = deskAccess.canVoidAdjust(),
            canMenus = deskAccess.canManageMenus(),
            canViewTier3 = deskAccess.canViewEligibilityConfidential(),
            canManageTier3 = deskAccess.canManageEligibility(),
            canCep = deskAccess.canCepAudit(),
            canClaims = deskAccess.canClaimsAndGl(),
            canSettings = deskAccess.canManageSettings())
    `,
    extraCss = "/css/cafeteria.css",
    main = @`
        <div class="caf-page">
            @template.cafeteria.subnav(current = "verification", canViewTier3 = deskAccess.canViewEligibilityConfidential(), canManageTier3 = deskAccess.canManageEligibility(), canCep = deskAccess.canCepAudit())

            <div class="caf-banner caf-banner--teal" role="note">
                <div>
                    <p class="caf-banner__title">Confidential meal eligibility</p>
                    <p class="caf-banner__text">USDA 7 CFR 245.6a · annual 3% Federal Verification workbench (Oct 1 – Nov 15)</p>
                </div>
            </div>

            <div class="caf-banner ${dashboard.urgentBanner() ? "caf-banner--warn" : ""}" role="note">
                <div>
                    <p class="caf-banner__title">Verification review period ends <span class="b3c-num">${dashboard.deadlineDate().toString()}</span> · <span class="b3c-num">${dashboard.cases().size()}</span> cases in pool</p>
                </div>
            </div>

            @if (notice != null && !notice.isBlank())
                <div class="caf-banner caf-banner--ok" role="status"><p class="caf-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="caf-banner caf-banner--danger" role="alert"><p class="caf-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Verification status">
                <div>
                    <dt>Sample size</dt>
                    <dd class="b3c-num">${dashboard.sampleSize()}</dd>
                </div>
                <div>
                    <dt>Responses in</dt>
                    <dd class="b3c-num">${dashboard.responsesInCount()}</dd>
                </div>
                <div class="${dashboard.noResponseCount() > 0 ? "caf-fig--warn" : ""}">
                    <dt>No response</dt>
                    <dd class="b3c-num">${dashboard.noResponseCount()}</dd>
                </div>
                <div class="${dashboard.adverseNoticesDueCount() > 0 ? "caf-fig--danger" : ""}">
                    <dt>Adverse notices due</dt>
                    <dd class="b3c-num">${dashboard.adverseNoticesDueCount()}</dd>
                </div>
            </dl>

            @if (deskAccess.canManageEligibility())
                <section class="b3c-box" aria-labelledby="ver-draw-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ver-draw-title">Draw 3% verification sample</h2>
                    </div>
                    <form method="post" action="/cafeteria/eligibility/verification/draw" class="caf-form-grid">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="ver-method">Sampling method</label>
                            <select class="app-field__select" id="ver-method" name="samplingMethod">
                                <option value="standard_3pct_error_prone">Standard 3% error-prone</option>
                                <option value="alternate_3pct_random">Alternate 3% random</option>
                                <option value="alternate_1pct_plus_half">Alternate 1% error-prone + 0.5% categorical</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ver-seed">Audit seed (integer)</label>
                            <input class="app-field__input b3c-num" id="ver-seed" name="seed" type="number" value="20261001" required>
                        </div>
                        <div class="caf-form-actions caf-form-grid__full">
                            <button type="submit" class="app-button app-button--main">Draw sample</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="ver-cases-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ver-cases-title">Verification cases</h2>
                </div>
                @if (dashboard.cases().isEmpty())
                    <p class="b3c-box__empty">No verification cases drawn for this school year.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Verification cases">
                        <table class="b3c-table-wide caf-stack">
                            <caption class="b3c-sr-only">Annual 3% Federal Verification cases</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Case</th>
                                    <th scope="col">Household</th>
                                    <th scope="col">Stage</th>
                                    <th scope="col">Follow-up</th>
                                    <th scope="col">Adverse notice</th>
                                    <th scope="col">Effective date</th>
                                    <th scope="col">Outcome</th>
                                    <th scope="col" class="b3c-table-wide__actions">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var vc : dashboard.cases())
                                    <tr>
                                        <td data-label="Case" class="b3c-num">${vc.caseCode()}</td>
                                        <td data-label="Household" data-pii-blur="true">${vc.householdDisplayLabel()}</td>
                                        <td data-label="Stage"><span class="b3c-chip">${vc.stage()}</span></td>
                                        <td data-label="Follow-up" class="b3c-num">${vc.followupSentOn() != null ? vc.followupSentOn().toString() : "Pending"}</td>
                                        <td data-label="Adverse notice" class="b3c-num">${vc.adverseNoticeSentOn() != null ? vc.adverseNoticeSentOn().toString() : "—"}</td>
                                        <td data-label="Effective date" class="b3c-num">${vc.adverseEffectiveOn() != null ? vc.adverseEffectiveOn().toString() : "—"}</td>
                                        <td data-label="Outcome">${vc.finalResult() != null ? vc.finalResult() : "Open"}</td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            @if (deskAccess.canManageEligibility() && !"completed".equals(vc.stage()))
                                                <a class="app-button app-button--text" href="#ver-case-${vc.id()}">Manage</a>
                                            @else
                                                <a class="app-button app-button--text" href="/cafeteria/eligibility/applications/${vc.applicationId()}">Application</a>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (deskAccess.canManageEligibility())
                @for (var vc : dashboard.cases())
                    @if (!"completed".equals(vc.stage()))
                        <section class="b3c-box" id="ver-case-${vc.id()}" aria-labelledby="ver-case-title-${vc.id()}">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="ver-case-title-${vc.id()}">
                                    Case <span class="b3c-num">${vc.caseCode()}</span> · <span data-pii-blur="true">${vc.householdDisplayLabel()}</span>
                                </h2>
                                <a class="app-button app-button--text" href="/cafeteria/eligibility/applications/${vc.applicationId()}">View application</a>
                            </div>

                            <form method="post" action="/cafeteria/verification/${vc.id()}/follow-up" class="caf-form-grid">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="ver-fu-note-${vc.id()}">Follow-up contact note (7 CFR 245.6a(f)(6))</label>
                                    <input class="app-field__input" id="ver-fu-note-${vc.id()}" name="notes" type="text" maxlength="500" placeholder="Phone call or written reminder date and outcome">
                                </div>
                                <div class="caf-form-actions caf-form-grid__full">
                                    <button type="submit" class="app-button app-button--standard">Record follow-up contact</button>
                                </div>
                            </form>

                            <form method="post" action="/cafeteria/verification/${vc.id()}/adverse-notice" class="caf-form-grid">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="ver-adv-sent-${vc.id()}">Adverse notice sent on</label>
                                    <input class="app-field__input b3c-num" id="ver-adv-sent-${vc.id()}" name="noticeSentOn" type="date" value="${vc.adverseNoticeSentOn() != null ? vc.adverseNoticeSentOn().toString() : ""}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="ver-adv-eff-${vc.id()}">Effective date (min. 10 calendar days)</label>
                                    <input class="app-field__input b3c-num" id="ver-adv-eff-${vc.id()}" name="effectiveOn" type="date" value="${vc.adverseEffectiveOn() != null ? vc.adverseEffectiveOn().toString() : ""}">
                                </div>
                                <div class="app-field caf-form-grid__full">
                                    <label class="app-field__label" for="ver-adv-note-${vc.id()}">Adverse notice note (7 CFR 245.6a(j))</label>
                                    <input class="app-field__input" id="ver-adv-note-${vc.id()}" name="notes" type="text" maxlength="500" placeholder="10-day written adverse notice delivery details">
                                </div>
                                <div class="caf-form-actions caf-form-grid__full">
                                    <button type="submit" class="app-button app-button--standard">Send 10-day adverse notice</button>
                                </div>
                            </form>

                            <form method="post" action="/cafeteria/verification/${vc.id()}/resolve" class="caf-form-grid">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="ver-res-outcome-${vc.id()}">Final verification outcome</label>
                                    <select class="app-field__select" id="ver-res-outcome-${vc.id()}" name="finalResult" required>
                                        <option value="no_change">Verified — no change</option>
                                        <option value="reduced_to_free">Changed — reduced to free</option>
                                        <option value="free_to_reduced">Changed — free to reduced (requires 10-day notice)</option>
                                        <option value="free_to_paid">Changed — free to paid (requires 10-day notice)</option>
                                        <option value="reduced_to_paid">Changed — reduced to paid (requires 10-day notice)</option>
                                        <option value="no_response_to_paid">Terminated — no response to paid (requires follow-up + 10-day notice)</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="ver-res-note-${vc.id()}">Resolution note</label>
                                    <input class="app-field__input" id="ver-res-note-${vc.id()}" name="notes" type="text" maxlength="500" placeholder="Verification documentation summary">
                                </div>
                                <div class="caf-form-actions caf-form-grid__full">
                                    <button type="submit" class="app-button app-button--main">Resolve verification case</button>
                                </div>
                            </form>
                        </section>
                    @endif
                @endfor
            @endif
        </div>
    `
)
