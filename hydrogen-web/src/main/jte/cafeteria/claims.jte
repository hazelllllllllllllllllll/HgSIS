@import java.util.List
@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.MonthlyClaimReport
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param List<SchoolOption> visibleSchools
@param long activeSchoolId
@param int claimYear
@param int claimMonth
@param MonthlyClaimReport report
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Monthly USDA claims",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Monthly USDA claims",
    stepper = @`<span class="b3c-list-meta"><b>${report.schoolName()}</b> · <span class="b3c-num">${claimYear}-${claimMonth < 10 ? "0" : ""}${claimMonth}</span> · Retain until <span class="b3c-num">${report.retainUntilDate().toString()}</span></span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/cafeteria/claims.pdf?schoolId=${activeSchoolId}&amp;year=${claimYear}&amp;month=${claimMonth}">@template.layout.icon(name = "download")Download audit packet (PDF)</a>
    `,
    pivots = @`
        @template.cafeteria.subnav(
            current = "claims",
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
            @if (notice != null && !notice.isBlank())
                <div class="caf-banner caf-banner--ok" role="status"><p class="caf-banner__title">${notice}</p></div>
            @elseif (error != null && !error.isBlank())
                <div class="caf-banner caf-banner--danger" role="alert"><p class="caf-banner__title">${error}</p></div>
            @elseif (report.editCheckWarningCount() > 0)
                <div class="caf-banner caf-banner--warn" role="status" data-no-toast>
                    <div>
                        <p class="caf-banner__title"><span class="b3c-num">${report.editCheckWarningCount()}</span> serving day(s) require an edit-check explanation before certification</p>
                        <p class="caf-banner__text">Compare claimed meals against daily attendance below</p>
                    </div>
                    <a class="app-button app-button--standard" href="#edit-checks">Review edit checks</a>
                </div>
            @else
                <div class="caf-banner caf-banner--ok" role="status" data-no-toast>
                    <div>
                        <p class="caf-banner__title">All serving days passed attendance edit checks</p>
                        <p class="caf-banner__text">Building aggregates verified against daily attendance and attendance-factor cap</p>
                    </div>
                </div>
            @endif

            <form method="get" action="/cafeteria/claims" class="b3c-filter">
                <div class="app-field">
                    <label class="app-field__label" for="clm-school">School</label>
                    <select class="app-field__select" id="clm-school" name="schoolId">
                        @for (var sc : visibleSchools)
                            <option value="${sc.id()}" selected="${sc.id() == activeSchoolId}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="clm-year">Year</label>
                    <input class="app-field__input b3c-num" id="clm-year" name="year" type="number" min="2024" max="2035" value="${claimYear}">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="clm-month">Month</label>
                    <input class="app-field__input b3c-num" id="clm-month" name="month" type="number" min="1" max="12" value="${claimMonth}">
                </div>
                <div class="b3c-filter__actions">
                    <button type="submit" class="app-button app-button--standard">Apply</button>
                </div>
            </form>

            <dl class="b3c-figures" aria-label="Monthly claim summary">
                <div>
                    <dt>Operating days</dt>
                    <dd class="b3c-num">${report.operatingDays()}</dd>
                </div>
                <div>
                    <dt>Total breakfasts</dt>
                    <dd class="b3c-num">${report.totalReimbursableBreakfasts()}</dd>
                </div>
                <div>
                    <dt>Total lunches</dt>
                    <dd class="b3c-num">${report.totalReimbursableLunches()}</dd>
                </div>
                <div class="${report.editCheckWarningCount() > 0 ? "caf-fig--warn" : "caf-fig--ok"}">
                    <dt>Edit-check warnings</dt>
                    <dd class="b3c-num">${report.editCheckWarningCount()}</dd>
                </div>
                <div class="${"certified".equals(report.status()) ? "caf-fig--ok" : ""}">
                    <dt>Claim status</dt>
                    <dd>${"certified".equals(report.status()) ? "Certified" : "Draft"}</dd>
                </div>
            </dl>

            <section class="caf-claim-preview" aria-labelledby="claim-preview-title">
                <div class="caf-claim-preview__head">
                    <div>
                        <h2 class="b3c-box__title" id="claim-preview-title">Audit packet preview · ${report.schoolName()}</h2>
                        <p class="b3c-quiet">Building-level aggregates only · zero individual student records</p>
                    </div>
                    <div class="b3c-quiet">
                        <span>Retain until <b class="b3c-num">${report.retainUntilDate().toString()}</b> · 7 CFR 210.23(c)</span>
                    </div>
                </div>

                <dl class="caf-dl">
                    <dt>Program mode</dt>
                    <dd>${report.mealProgramMode()}</dd>
                    <dt>Breakfast (SBP)</dt>
                    <dd class="b3c-num">Free ${report.breakfastFree()} · Reduced ${report.breakfastReduced()} · Paid ${report.breakfastPaid()}@if (report.breakfastCepFree() > 0 || report.breakfastCepPaid() > 0) · CEP Free ${report.breakfastCepFree()} · CEP Paid ${report.breakfastCepPaid()}@endif</dd>
                    <dt>Lunch (NSLP)</dt>
                    <dd class="b3c-num">Free ${report.lunchFree()} · Reduced ${report.lunchReduced()} · Paid ${report.lunchPaid()}@if (report.lunchCepFree() > 0 || report.lunchCepPaid() > 0) · CEP Free ${report.lunchCepFree()} · CEP Paid ${report.lunchCepPaid()}@endif</dd>
                    <dt>Michigan School Meals</dt>
                    <dd class="b3c-num">Breakfasts ${report.breakfastStateUniversal()} · Lunches ${report.lunchStateUniversal()}</dd>
                    <dt>Estimated federal reimbursement</dt>
                    <dd class="b3c-num">$${report.estimatedFederalReimbDollars().toPlainString()}</dd>
                    <dt>Estimated state supplement</dt>
                    <dd class="b3c-num">$${report.estimatedStateReimbDollars().toPlainString()}</dd>
                    <dt>Non-reimbursable sales</dt>
                    <dd class="b3c-num">${report.nonReimbursableCount()}</dd>
                </dl>
            </section>

            <section class="b3c-box b3c-box--flush" id="edit-checks" aria-labelledby="edit-checks-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="edit-checks-title">Daily attendance edit checks</h2>
                    <span class="b3c-box__meta">Attendance factor <b class="b3c-num">${report.editCheck().attendanceFactorPct().toPlainString()}%</b> · Enrolled <b class="b3c-num">${report.editCheck().enrolledCount()}</b></span>
                </div>
                @if (report.editCheck().days().isEmpty())
                    <p class="b3c-box__empty">No reimbursable meals recorded for this month.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Daily edit checks">
                        <table class="b3c-table-wide caf-stack">
                            <caption class="b3c-sr-only">Daily meal claim edit checks</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Serving date</th>
                                    <th scope="col">Meal period</th>
                                    <th scope="col" class="b3c-table-wide__num">Meals claimed</th>
                                    <th scope="col" class="b3c-table-wide__num">Students present</th>
                                    <th scope="col" class="b3c-table-wide__num">Factor cap</th>
                                    <th scope="col">Status</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var day : report.editCheck().days())
                                    <tr>
                                        <td data-label="Serving date" class="b3c-num">${day.serviceDate().toString()}</td>
                                        <td data-label="Meal period">${day.mealPeriod()}</td>
                                        <td data-label="Meals claimed" class="b3c-table-wide__num b3c-num">${day.reimbursableClaimed()}</td>
                                        <td data-label="Students present" class="b3c-table-wide__num b3c-num">${day.studentsPresent()}</td>
                                        <td data-label="Factor cap" class="b3c-table-wide__num b3c-num">${day.attendanceFactorCap()}</td>
                                        <td data-label="Status">
                                            @if ("ok".equals(day.status()))
                                                <span class="b3c-chip b3c-chip--ok">Pass</span>
                                            @elseif ("attendance_unrecorded".equals(day.status()))
                                                <span class="b3c-chip b3c-chip--alert">Attendance unrecorded</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">${day.status()}</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (!"certified".equals(report.status()))
                <section class="b3c-box" aria-labelledby="certify-claim-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="certify-claim-title">Certify monthly claim</h2>
                    </div>
                    <form method="post" action="/cafeteria/claims/certify" class="caf-form-grid">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${activeSchoolId}">
                        <input type="hidden" name="year" value="${claimYear}">
                        <input type="hidden" name="month" value="${claimMonth}">
                        <div class="app-field caf-form-grid__full">
                            <label class="app-field__label" for="clm-expl">Edit-check explanation (required when warnings exist)</label>
                            <textarea class="app-field__input app-field__input--multiline" id="clm-expl" name="editCheckExplanation" rows="3">${report.editCheckExplanation() != null ? report.editCheckExplanation() : ""}</textarea>
                        </div>
                        <div class="caf-form-actions caf-form-grid__full">
                            <button type="submit" class="app-button app-button--main">Certify monthly claim</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
