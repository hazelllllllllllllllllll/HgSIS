@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.pbis.PbisModels
@import org.hydrogen.domain.pbis.PbisModels.ExpectationRow
@import org.hydrogen.domain.pbis.PbisModels.PointLedgerEntry
@import org.hydrogen.domain.pbis.PbisModels.SchoolAccess
@import org.hydrogen.domain.pbis.PbisModels.SchoolPbisSummary
@import org.hydrogen.web.pbis.PbisController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param String schoolYearName
@param SchoolPbisSummary summary
@param List<ExpectationRow> expectations
@param List<PointLedgerEntry> recentLedger
@param String notice = null
@param String error = null
!{final String q = "?schoolId=" + selectedSchoolId;}
@template.layout.b3c_shell(
    pageTitle = "PBIS Overview",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "PBIS",
    heading = "PBIS Positive Behavior",
    stepper = @`<span class="b3c-list-meta">${schoolYearName} · <b class="b3c-num">${summary.totalEarnEvents()}</b> awards · <b class="b3c-num">${summary.uniqueStudentsAwarded()}</b> students recognized</span>`,
    headerActions = @`
        <a class="app-button app-button--main" href="/pbis/tap${q}">1-Tap Award</a>
        <a class="app-button app-button--standard" href="/pbis/cico${q}">Daily CICO</a>
    `,
    pivots = @`
        @template.layout.pivot(label = "Overview", href = "/pbis" + q, current = true)
        @template.layout.pivot(label = "1-Tap Award", href = "/pbis/tap" + q, current = false)
        @template.layout.pivot(label = "School Store", href = "/pbis/store" + q, current = false)
        @template.layout.pivot(label = "Daily CICO", href = "/pbis/cico" + q, current = false)
        @if (access.canManage())
            @template.layout.pivot(label = "Equity Ratios", href = "/pbis/equity" + q, current = false)
            @template.layout.pivot(label = "Expectations", href = "/pbis/settings" + q, current = false)
        @endif
    `,
    extraCss = "/css/students.css,/css/pbis.css",
    main = @`
        <div class="pbis-page">
            @if (notice != null && !notice.isBlank())
                <div class="pbis-banner pbis-banner--ok" role="status">
                    <div class="pbis-banner__body"><p class="pbis-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="pbis-banner pbis-banner--danger" role="alert">
                    <div class="pbis-banner__body"><p class="pbis-banner__title">${error}</p></div>
                </div>
            @endif

            @if (schools.size() > 1)
                <form class="b3c-filter" method="get" action="/pbis">
                    <div class="app-field pbis-filter-field">
                        <label class="app-field__label" for="pbis-school-select">School</label>
                        <select class="app-field__select" id="pbis-school-select" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">Switch school</button>
                </form>
            @endif

            <dl class="b3c-figures" aria-label="PBIS school summary">
                <div class="pbis-fig--ok">
                    <dt>Points earned</dt>
                    <dd class="b3c-num">${summary.totalPointsEarned()}</dd>
                    <dd class="pbis-fig__sub"><span class="b3c-num">${summary.totalEarnEvents()}</span> positive awards in ${schoolYearName}</dd>
                </div>
                <div class="pbis-fig--accent">
                    <dt>Students recognized</dt>
                    <dd class="b3c-num">${summary.uniqueStudentsAwarded()}</dd>
                    <dd class="pbis-fig__sub">Unique students with PBIS awards</dd>
                </div>
                <div class="pbis-fig--indigo">
                    <dt>Points redeemed</dt>
                    <dd class="b3c-num">${summary.totalPointsSpent()}</dd>
                    <dd class="pbis-fig__sub"><span class="b3c-num">${summary.activeStoreItemsCount()}</span> active store rewards</dd>
                </div>
                <div class="pbis-fig--purple">
                    <dt>Active expectations</dt>
                    <dd class="b3c-num">${summary.activeExpectationsCount()}</dd>
                    <dd class="pbis-fig__sub">${schoolName}</dd>
                </div>
            </dl>

            <section class="b3c-box b3c-box--flush" aria-labelledby="pbis-workflows-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pbis-workflows-title">PBIS daily tools</h2>
                    <span class="b3c-box__meta">${schoolName}</span>
                </div>
                <div class="pbis-quick-links">
                    <a class="pbis-quick-card" href="/pbis/tap${q}">
                        <h3 class="pbis-quick-card__title">1-Tap Teacher Award</h3>
                        <p class="pbis-quick-card__desc">Award single students or batch class rosters in one tap.</p>
                    </a>
                    <a class="pbis-quick-card" href="/pbis/store${q}">
                        <h3 class="pbis-quick-card__title">School Store</h3>
                        <p class="pbis-quick-card__desc">Verify balances and redeem rewards with atomic stock updates.</p>
                    </a>
                    <a class="pbis-quick-card" href="/pbis/cico${q}">
                        <h3 class="pbis-quick-card__title">Daily CICO Point Sheets</h3>
                        <p class="pbis-quick-card__desc">Track AM check-in, period 0–2 scores, PM check-out, and 10-day trends.</p>
                    </a>
                    @if (access.canManage())
                        <a class="pbis-quick-card" href="/pbis/equity${q}">
                            <h3 class="pbis-quick-card__title">Subgroup Equity Ratios</h3>
                            <p class="pbis-quick-card__desc">Compare PBIS positive award rates against discipline referral risk ratios.</p>
                        </a>
                        <a class="pbis-quick-card" href="/pbis/settings${q}">
                            <h3 class="pbis-quick-card__title">School Expectations</h3>
                            <p class="pbis-quick-card__desc">Configure school-wide expectation codes, default points, and order.</p>
                        </a>
                    @endif
                </div>
            </section>

            <div class="pbis-columns">
                <section class="b3c-box b3c-box--flush" aria-labelledby="pbis-exp-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="pbis-exp-title">Active school expectations</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${expectations.size()}</span> active</span>
                    </div>
                    @if (expectations.isEmpty())
                        <p class="b3c-box__empty">No active PBIS expectations are configured for ${schoolName} yet.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Active school expectations">
                            <table class="b3c-table-wide">
                                <caption class="b3c-sr-only">Active school PBIS expectations</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Expectation</th>
                                        <th scope="col">Code</th>
                                        <th scope="col">Default pts</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var exp : expectations)
                                        !{final String mod = PbisController.badgeCssModifier(exp.badgeColor());}
                                        <tr>
                                            <td>
                                                <span class="pbis-badge pbis-badge--${mod}">${exp.label()}</span>
                                                @if (exp.description() != null && !exp.description().isBlank())
                                                    <div class="b3c-quiet">${exp.description()}</div>
                                                @endif
                                            </td>
                                            <td class="b3c-num">${exp.code()}</td>
                                            <td class="b3c-num"><strong>+${exp.defaultPoints()}</strong></td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

                <section class="b3c-box b3c-box--flush" aria-labelledby="pbis-ledger-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="pbis-ledger-title">Recent ledger activity</h2>
                        <span class="b3c-box__meta">Append-only audit trail</span>
                    </div>
                    @if (recentLedger.isEmpty())
                        <p class="b3c-box__empty">No PBIS awards or store redemptions have been recorded yet for ${schoolYearName}.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Recent PBIS ledger activity">
                            <table class="b3c-table-wide">
                                <caption class="b3c-sr-only">Recent PBIS point ledger entries</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Student</th>
                                        <th scope="col">Activity</th>
                                        <th scope="col">Points</th>
                                        <th scope="col">Recorded</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var row : recentLedger)
                                        !{final boolean isEarn = PbisModels.ENTRY_TYPE_EARN.equals(row.entryType());}
                                        !{final boolean isSpend = PbisModels.ENTRY_TYPE_SPEND.equals(row.entryType());}
                                        <tr>
                                            <td>
                                                <a href="/students/${row.studentId()}/record" data-pii-blur="true"><strong>${row.studentName()}</strong></a>
                                                @if (row.studentSisId() != null && !row.studentSisId().isBlank())
                                                    <div class="b3c-quiet b3c-num" data-pii-blur="true">${row.studentSisId()}</div>
                                                @endif
                                            </td>
                                            <td>
                                                @if (isEarn)
                                                    <strong>${row.expectationLabel() != null ? row.expectationLabel() : "Positive Recognition"}</strong>
                                                    @if (row.locationCode() != null)
                                                        <div class="b3c-quiet">${PbisController.locationLabel(row.locationCode())}</div>
                                                    @endif
                                                @elseif (isSpend)
                                                    <strong>${row.storeItemTitle() != null ? row.storeItemTitle() : "Store Redemption"}</strong>
                                                @else
                                                    <strong>Adjustment</strong>
                                                @endif
                                                @if (row.note() != null && !row.note().isBlank())
                                                    <div class="b3c-quiet">${row.note()}</div>
                                                @endif
                                            </td>
                                            <td class="b3c-num">
                                                <span class="b3c-chip ${row.pointsDelta() > 0 ? "b3c-chip--ok" : "b3c-chip--warn"}">
                                                    ${row.pointsDelta() > 0 ? "+" + row.pointsDelta() : String.valueOf(row.pointsDelta())}
                                                </span>
                                            </td>
                                            <td class="b3c-num">${PbisController.formatTimestamp(row.createdAt())}</td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            </div>
        </div>
    `
)
