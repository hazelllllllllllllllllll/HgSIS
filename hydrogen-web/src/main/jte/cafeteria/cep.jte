@import java.util.Set
@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.cafeteria.CafeteriaModels.CepDashboard
@import org.hydrogen.domain.cafeteria.CafeteriaModels.CepSimulationView
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param CepDashboard dashboard
@param CepSimulationView simulation = null
@param Set<Long> selectedSchoolIds = Set.of()
@template.layout.b3c_shell(
    pageTitle = "CEP ISP calculator",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Meal eligibility",
    stepper = @`<span class="b3c-list-meta">School year <b class="b3c-num">${dashboard.schoolYearName()}</b> · Community Eligibility Provision</span>`,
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
            @template.cafeteria.subnav(current = "cep", canViewTier3 = deskAccess.canViewEligibilityConfidential(), canManageTier3 = deskAccess.canManageEligibility(), canCep = deskAccess.canCepAudit())

            <dl class="b3c-figures" aria-label="District CEP summary">
                <div>
                    <dt>District ISP</dt>
                    <dd class="b3c-num">${dashboard.districtIspPct() != null ? dashboard.districtIspPct().toPlainString() + "%" : "Suppressed"}</dd>
                </div>
                <div>
                    <dt>Claiming rate (ISP × 1.6)</dt>
                    <dd class="b3c-num">${dashboard.districtClaimingPct() != null ? dashboard.districtClaimingPct().toPlainString() + "%" : "Suppressed"}</dd>
                </div>
                <div class="caf-fig--ok">
                    <dt>Schools at or above 25%</dt>
                    <dd class="b3c-num">${dashboard.schoolsAtOrAbove25Count()}</dd>
                </div>
                <div class="${dashboard.schoolsBelow25Count() > 0 ? "caf-fig--warn" : ""}">
                    <dt>Schools below 25%</dt>
                    <dd class="b3c-num">${dashboard.schoolsBelow25Count()}</dd>
                </div>
            </dl>

            <section class="b3c-box b3c-box--flush" aria-labelledby="cep-schools-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cep-schools-title">School ISP breakdown</h2>
                    <span class="b3c-box__meta">${dashboard.tier3Viewer() ? "Exact Tier-3 counts" : "Counts under 10 suppressed"}</span>
                </div>
                @if (dashboard.schools().isEmpty())
                    <p class="b3c-box__empty">No active schools found for this school year.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="CEP school table">
                        <table class="b3c-table-wide caf-stack">
                            <caption class="b3c-sr-only">CEP school eligibility summary</caption>
                            <thead>
                                <tr>
                                    <th scope="col">School</th>
                                    <th scope="col" class="b3c-table-wide__num">Identified students</th>
                                    <th scope="col" class="b3c-table-wide__num">Enrollment</th>
                                    <th scope="col" class="b3c-table-wide__num">ISP %</th>
                                    <th scope="col" class="b3c-table-wide__num">Claiming %</th>
                                    <th scope="col" class="b3c-table-wide__num">Paid %</th>
                                    <th scope="col">Threshold</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var s : dashboard.schools())
                                    <tr>
                                        <td data-label="School">${s.schoolName()}</td>
                                        <td data-label="Identified students" class="b3c-table-wide__num b3c-num">
                                            @if (s.suppressedSmallN())
                                                <span class="b3c-quiet">Suppressed</span>
                                            @else
                                                ${s.identifiedStudents()}
                                            @endif
                                        </td>
                                        <td data-label="Enrollment" class="b3c-table-wide__num b3c-num">${s.enrolledStudents()}</td>
                                        <td data-label="ISP %" class="b3c-table-wide__num b3c-num">
                                            @if (s.suppressedSmallN())
                                                <span class="b3c-quiet">Suppressed</span>
                                            @else
                                                ${s.ispPct().toPlainString()}%
                                            @endif
                                        </td>
                                        <td data-label="Claiming %" class="b3c-table-wide__num b3c-num">
                                            @if (s.suppressedSmallN())
                                                <span class="b3c-quiet">Suppressed</span>
                                            @else
                                                ${s.freeClaimingPct().toPlainString()}%
                                            @endif
                                        </td>
                                        <td data-label="Paid %" class="b3c-table-wide__num b3c-num">
                                            @if (s.suppressedSmallN())
                                                <span class="b3c-quiet">Suppressed</span>
                                            @else
                                                ${s.paidClaimingPct().toPlainString()}%
                                            @endif
                                        </td>
                                        <td data-label="Threshold">
                                            @if (s.eligibleForCep())
                                                <span class="b3c-chip b3c-chip--ok">Eligible</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">Below 25%</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" aria-labelledby="cep-sim-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cep-sim-title">Grouping simulator</h2>
                </div>
                <form method="get" action="/cafeteria/eligibility/cep">
                    <fieldset class="app-check-boxes">
                        <legend class="app-field__label">Select schools to group</legend>
                        @for (var s : dashboard.schools())
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="groupSchoolId" value="${s.schoolId()}" checked="${selectedSchoolIds.contains(s.schoolId())}">
                                <span>${s.schoolName()}</span>
                            </label>
                        @endfor
                    </fieldset>
                    <div class="caf-form-actions">
                        <button type="submit" class="app-button app-button--main">Simulate group</button>
                    </div>
                </form>

                @if (simulation != null)
                    !{var combined = simulation.simulation().combinedGroup();}
                    <dl class="b3c-figures" aria-label="Simulated group result">
                        <div>
                            <dt>Group ISP</dt>
                            <dd class="b3c-num">${combined.ispPct().toPlainString()}%</dd>
                        </div>
                        <div class="${combined.eligibleForCep() ? "caf-fig--ok" : "caf-fig--warn"}">
                            <dt>Group claiming % (ISP × 1.6)</dt>
                            <dd class="b3c-num">${combined.freeClaimingPct().toPlainString()}%</dd>
                        </div>
                        <div>
                            <dt>Group paid %</dt>
                            <dd class="b3c-num">${combined.paidClaimingPct().toPlainString()}%</dd>
                        </div>
                    </dl>
                @endif
            </section>
        </div>
    `
)
