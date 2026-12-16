@import java.math.BigDecimal
@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.cafeteria.CafeteriaModels.ApplicationDetail
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param String schoolYearName
@param ApplicationDetail detail
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Application review",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Meal eligibility",
    stepper = @`<span class="b3c-list-meta">School year <b class="b3c-num">${schoolYearName}</b> · <span class="b3c-num">${detail.summary().applicationNumber()}</span></span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/cafeteria/eligibility/applications/${detail.summary().id()}/notice.pdf">Download determination notice (PDF)</a>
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
            @template.cafeteria.subnav(current = "applications", canViewTier3 = deskAccess.canViewEligibilityConfidential(), canManageTier3 = deskAccess.canManageEligibility(), canCep = deskAccess.canCepAudit())

            <div class="caf-banner caf-banner--teal" role="note">
                <div>
                    <p class="caf-banner__title">Confidential meal eligibility</p>
                    <p class="caf-banner__text">USDA 7 CFR 245.6 · every record you open is logged</p>
                </div>
            </div>

            @if (notice != null && !notice.isBlank())
                <div class="caf-banner caf-banner--ok" role="status"><p class="caf-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="caf-banner caf-banner--danger" role="alert"><p class="caf-banner__title">${error}</p></div>
            @endif

            <div class="b3c-cols">
                <div class="caf-page">
                    <section class="b3c-box b3c-box--flush" aria-labelledby="app-hh-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="app-hh-title">Household</h2>
                            <span class="b3c-box__meta">Household size <b class="b3c-num">${detail.summary().householdSize()}</b></span>
                        </div>
                        @if (detail.matchedStudents().isEmpty())
                            <p class="b3c-box__empty">No enrolled students linked to this application.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Matched students">
                                <table class="b3c-table-wide caf-stack">
                                    <caption class="b3c-sr-only">Matched students</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Student</th>
                                            <th scope="col">Student ID</th>
                                            <th scope="col">Grade</th>
                                            <th scope="col">School</th>
                                            <th scope="col" class="b3c-table-wide__actions">Record</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var stu : detail.matchedStudents())
                                            <tr>
                                                <td data-label="Student" data-pii-blur="true">${stu.displayName()}</td>
                                                <td data-label="Student ID" class="b3c-num" data-pii-blur="true">${stu.sisId()}</td>
                                                <td data-label="Grade" class="b3c-num">${stu.gradeLevel() != null ? stu.gradeLevel() : "—"}</td>
                                                <td data-label="School">${stu.schoolName()}</td>
                                                <td data-label="Record" class="b3c-table-wide__actions">
                                                    <a class="app-button app-button--text" href="/students/${stu.studentId()}/cafeteria">Open</a>
                                                </td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>

                    <section class="b3c-box" aria-labelledby="app-inc-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="app-inc-title">Income and case details</h2>
                            <span class="b3c-box__meta">Decrypted for this view · logged</span>
                        </div>
                        <dl class="caf-dl">
                            <dt>Household</dt>
                            <dd data-pii-blur="true">${detail.summary().householdDisplayLabel()}</dd>
                            <dt>Form</dt>
                            <dd>${"michigan_ebf".equals(detail.summary().formType()) ? "Education Benefits Form" : "Meal Benefits Application"}</dd>
                            @if (!detail.decryptedPayload().categoricalProgram().isEmpty())
                                <dt>Categorical program</dt>
                                <dd data-pii-blur="true">${detail.decryptedPayload().categoricalProgram()}</dd>
                                <dt>Case number</dt>
                                <dd class="b3c-num" data-pii-blur="true">${detail.decryptedPayload().categoricalCaseNumber()}</dd>
                            @endif
                            @if (!detail.decryptedPayload().incomes().isEmpty())
                                <dt>Reported income</dt>
                                <dd>
                                    @for (var inc : detail.decryptedPayload().incomes())
                                        <div data-pii-blur="true">${inc.memberName()} · <span class="b3c-num">$${BigDecimal.valueOf(inc.amountCents(), 2).toPlainString()}</span> (${inc.frequency()})</div>
                                    @endfor
                                </dd>
                            @endif
                            @if (!detail.decryptedPayload().householdNotes().isEmpty())
                                <dt>Household notes</dt>
                                <dd data-pii-blur="true">${detail.decryptedPayload().householdNotes()}</dd>
                            @endif
                        </dl>
                    </section>

                    <section class="b3c-box" aria-labelledby="app-sig-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="app-sig-title">Signature</h2>
                        </div>
                        <dl class="caf-dl">
                            <dt>Signed by</dt>
                            <dd data-pii-blur="true">${detail.decryptedPayload().signerName().isEmpty() ? "Missing signature" : detail.decryptedPayload().signerName()}</dd>
                            <dt>Last 4 of SSN</dt>
                            <dd class="b3c-num" data-pii-blur="true">${detail.decryptedPayload().lastFourSsn().isEmpty() ? "Not provided" : detail.decryptedPayload().lastFourSsn()}</dd>
                            <dt>Submitted</dt>
                            <dd class="b3c-num">${detail.summary().submittedAt().toString()}</dd>
                        </dl>
                    </section>
                </div>

                <aside class="b3c-box" aria-labelledby="app-decision-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="app-decision-title">Decision</h2>
                    </div>
                    <dl class="caf-dl">
                        <dt>Recommended</dt>
                        <dd><span class="b3c-chip">${detail.summary().computedRecommendation()}</span></dd>
                        <dt>Current status</dt>
                        <dd><span class="b3c-chip">${detail.summary().finalStatus()}</span></dd>
                        <dt>Effective from</dt>
                        <dd class="b3c-num">${detail.prospectiveEffectiveDate().toString()} (prospective)</dd>
                    </dl>

                    @if (deskAccess.canManageEligibility())
                        <form method="post" action="/cafeteria/eligibility/applications/${detail.summary().id()}/decision">
                            @template.layout.csrf()
                            <div class="app-field">
                                <label class="app-field__label" for="dec-status">Decision</label>
                                <select class="app-field__select" id="dec-status" name="decisionStatus">
                                    <option value="approved_free" selected="${"free".equals(detail.summary().computedRecommendation())}">Approved · Free</option>
                                    <option value="approved_reduced" selected="${"reduced".equals(detail.summary().computedRecommendation())}">Approved · Reduced</option>
                                    <option value="denied_paid" selected="${"paid".equals(detail.summary().computedRecommendation())}">Denied · Paid</option>
                                    <option value="incomplete" selected="${"incomplete".equals(detail.summary().computedRecommendation())}">Incomplete</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="dec-note">Note to household</label>
                                <textarea class="app-field__input app-field__input--multiline" id="dec-note" name="reviewerNote" rows="3">${detail.reviewerNote() != null ? detail.reviewerNote() : ""}</textarea>
                            </div>
                            <div class="caf-form-actions">
                                <button type="submit" name="saveIncomplete" value="true" class="app-button app-button--standard">Save as incomplete</button>
                                <button type="submit" class="app-button app-button--main">Approve and notify</button>
                            </div>
                        </form>
                    @endif
                </aside>
            </div>
        </div>
    `
)
