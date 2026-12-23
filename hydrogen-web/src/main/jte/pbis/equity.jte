@import java.math.BigDecimal
@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.pbis.PbisModels.SchoolAccess
@import org.hydrogen.domain.pbis.PbisModels.SchoolEquityReport
@import org.hydrogen.domain.pbis.PbisModels.SubgroupEquityRow
@import org.hydrogen.web.pbis.PbisController
@import org.hydrogen.web.pbis.PbisController.SchoolYearChoice
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param SchoolEquityReport report
@param List<SchoolYearChoice> schoolYears
@param long selectedSchoolYearId
@param String notice = null
@param String error = null
!{final String q = "?schoolId=" + selectedSchoolId;}
!{final BigDecimal RISK_ALERT = new BigDecimal("1.5000");}
!{final BigDecimal PBIS_LOW = new BigDecimal("0.8000");}
@template.layout.b3c_shell(
    pageTitle = "PBIS Equity Ratios",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "PBIS",
    heading = "PBIS vs. Discipline Equity Ratios",
    stepper = @`<span class="b3c-list-meta">${report.schoolYearName()} · <b class="b3c-num">${report.totalEnrolledStudents()}</b> enrolled · exact DECIMAL(7,4) ratios</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/pbis${q}">PBIS Overview</a>`,
    pivots = @`
        @template.layout.pivot(label = "Overview", href = "/pbis" + q, current = false)
        @template.layout.pivot(label = "1-Tap Award", href = "/pbis/tap" + q, current = false)
        @template.layout.pivot(label = "School Store", href = "/pbis/store" + q, current = false)
        @template.layout.pivot(label = "Daily CICO", href = "/pbis/cico" + q, current = false)
        @template.layout.pivot(label = "Equity Ratios", href = "/pbis/equity" + q, current = true)
        @template.layout.pivot(label = "Expectations", href = "/pbis/settings" + q, current = false)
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

            <form class="b3c-filter" method="get" action="/pbis/equity">
                @if (schools.size() > 1)
                    <div class="app-field pbis-filter-field">
                        <label class="app-field__label" for="pbis-eq-school">School</label>
                        <select class="app-field__select" id="pbis-eq-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @else
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif

                <div class="app-field pbis-filter-field">
                    <label class="app-field__label" for="pbis-eq-year">School year</label>
                    <select class="app-field__select" id="pbis-eq-year" name="schoolYearId">
                        @for (var yr : schoolYears)
                            <option value="${yr.id()}" selected="${yr.id() == selectedSchoolYearId}">${yr.name()}${yr.current() ? " (Current)" : ""}</option>
                        @endfor
                    </select>
                </div>

                <div class="pbis-filter-actions">
                    <button type="submit" class="app-button app-button--main">Update report</button>
                </div>
            </form>

            <dl class="b3c-figures" aria-label="School equity baseline">
                <div class="pbis-fig--accent">
                    <dt>Enrolled cohort</dt>
                    <dd class="b3c-num">${report.totalEnrolledStudents()}</dd>
                    <dd class="pbis-fig__sub">${report.schoolName()} · ${report.schoolYearName()}</dd>
                </div>
                <div class="pbis-fig--ok">
                    <dt>PBIS award rate</dt>
                    <dd class="b3c-num">${PbisController.formatRatePct(report.schoolPbisAwardRate())}</dd>
                    <dd class="pbis-fig__sub"><span class="b3c-num">${report.totalPbisAwardedStudents()}</span> students · <span class="b3c-num">${report.totalPbisAwards()}</span> awards</dd>
                </div>
                <div class="pbis-fig--indigo">
                    <dt>Total PBIS points</dt>
                    <dd class="b3c-num">${report.totalPbisPointsEarned()}</dd>
                    <dd class="pbis-fig__sub">Unreversed positive earn entries</dd>
                </div>
                <div class="${report.totalDisciplineReferredStudents() > 0 ? "pbis-fig--warn" : "pbis-fig--ok"}">
                    <dt>Discipline referral rate</dt>
                    <dd class="b3c-num">${PbisController.formatRatePct(report.schoolDisciplineReferralRate())}</dd>
                    <dd class="pbis-fig__sub"><span class="b3c-num">${report.totalDisciplineReferredStudents()}</span> students · <span class="b3c-num">${report.totalDisciplineReferrals()}</span> incidents</dd>
                </div>
            </dl>

            <section class="b3c-box b3c-box--flush" aria-labelledby="pbis-eq-race-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pbis-eq-race-title">By Federal Race / Ethnicity</h2>
                    <span class="b3c-box__meta">Ratio 1.0000x = parity with all other students</span>
                </div>
                <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Equity ratios by race and ethnicity">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">PBIS positive award rates and discipline referral risk ratios by race and ethnicity</caption>
                        <thead>
                            <tr>
                                <th scope="col">Subgroup</th>
                                <th scope="col">Enrolled</th>
                                <th scope="col">PBIS Awarded</th>
                                <th scope="col">PBIS Rate</th>
                                <th scope="col">PBIS Ratio</th>
                                <th scope="col">Discipline Referred</th>
                                <th scope="col">Referral Rate</th>
                                <th scope="col">Risk Ratio</th>
                                <th scope="col">Signal</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var row : report.byRaceEthnicity())
                                !{final boolean highRisk = row.disciplineRiskRatio() != null && row.disciplineRiskRatio().compareTo(RISK_ALERT) >= 0;}
                                !{final boolean lowPbis = row.pbisRateRatio() != null && row.enrolledStudents() > 0 && row.pbisRateRatio().compareTo(PBIS_LOW) < 0;}
                                !{final int pbisBucket = PbisController.pctBucket(row.pbisAwardRate().multiply(BigDecimal.valueOf(100)));}
                                <tr class="${highRisk ? "pbis-row--alert" : (lowPbis ? "pbis-row--flag" : "")}">
                                    <td><strong>${row.subgroupLabel()}</strong></td>
                                    <td class="b3c-num">${row.enrolledStudents()}</td>
                                    <td class="b3c-num">${row.pbisAwardedStudents()} <span class="b3c-quiet">(${row.pbisTotalAwards()})</span></td>
                                    <td class="b3c-num">
                                        <div>${PbisController.formatRatePct(row.pbisAwardRate())}</div>
                                        <div class="pbis-meter pbis-meter--ok" aria-hidden="true">
                                            <div class="pbis-meter__fill pbis-pct--${pbisBucket}"></div>
                                        </div>
                                    </td>
                                    <td class="b3c-num"><strong>${PbisController.formatRatio(row.pbisRateRatio())}</strong></td>
                                    <td class="b3c-num">${row.disciplineReferredStudents()} <span class="b3c-quiet">(${row.disciplineReferralCount()})</span></td>
                                    <td class="b3c-num">${PbisController.formatRatePct(row.disciplineReferralRate())}</td>
                                    <td class="b3c-num"><strong>${PbisController.formatRatio(row.disciplineRiskRatio())}</strong></td>
                                    <td>
                                        @if (highRisk)
                                            <span class="b3c-chip b3c-chip--alert">Elevated risk</span>
                                        @elseif (lowPbis)
                                            <span class="b3c-chip b3c-chip--warn">Lower PBIS rate</span>
                                        @elseif (row.enrolledStudents() == 0)
                                            <span class="b3c-quiet">No cohort</span>
                                        @else
                                            <span class="b3c-chip b3c-chip--ok">Within range</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="pbis-eq-sex-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pbis-eq-sex-title">By Sex</h2>
                    <span class="b3c-box__meta">PBIS positive recognition vs. discipline referrals</span>
                </div>
                <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Equity ratios by sex">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">PBIS award and discipline risk ratios by sex</caption>
                        <thead>
                            <tr>
                                <th scope="col">Subgroup</th>
                                <th scope="col">Enrolled</th>
                                <th scope="col">PBIS Awarded</th>
                                <th scope="col">PBIS Rate</th>
                                <th scope="col">PBIS Ratio</th>
                                <th scope="col">Discipline Referred</th>
                                <th scope="col">Referral Rate</th>
                                <th scope="col">Risk Ratio</th>
                                <th scope="col">Signal</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var row : report.bySex())
                                !{final boolean highRisk = row.disciplineRiskRatio() != null && row.disciplineRiskRatio().compareTo(RISK_ALERT) >= 0;}
                                !{final boolean lowPbis = row.pbisRateRatio() != null && row.enrolledStudents() > 0 && row.pbisRateRatio().compareTo(PBIS_LOW) < 0;}
                                <tr class="${highRisk ? "pbis-row--alert" : (lowPbis ? "pbis-row--flag" : "")}">
                                    <td><strong>${row.subgroupLabel()}</strong></td>
                                    <td class="b3c-num">${row.enrolledStudents()}</td>
                                    <td class="b3c-num">${row.pbisAwardedStudents()} <span class="b3c-quiet">(${row.pbisTotalAwards()})</span></td>
                                    <td class="b3c-num">${PbisController.formatRatePct(row.pbisAwardRate())}</td>
                                    <td class="b3c-num"><strong>${PbisController.formatRatio(row.pbisRateRatio())}</strong></td>
                                    <td class="b3c-num">${row.disciplineReferredStudents()} <span class="b3c-quiet">(${row.disciplineReferralCount()})</span></td>
                                    <td class="b3c-num">${PbisController.formatRatePct(row.disciplineReferralRate())}</td>
                                    <td class="b3c-num"><strong>${PbisController.formatRatio(row.disciplineRiskRatio())}</strong></td>
                                    <td>
                                        @if (highRisk)
                                            <span class="b3c-chip b3c-chip--alert">Elevated risk</span>
                                        @elseif (lowPbis)
                                            <span class="b3c-chip b3c-chip--warn">Lower PBIS rate</span>
                                        @elseif (row.enrolledStudents() == 0)
                                            <span class="b3c-quiet">No cohort</span>
                                        @else
                                            <span class="b3c-chip b3c-chip--ok">Within range</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="pbis-eq-prog-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pbis-eq-prog-title">By Special Program (IDEA, EL, Section 504)</h2>
                    <span class="b3c-box__meta">Compared directly against non-program peers</span>
                </div>
                <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Equity ratios by special program">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">PBIS award and discipline risk ratios by IDEA, EL, and Section 504</caption>
                        <thead>
                            <tr>
                                <th scope="col">Subgroup</th>
                                <th scope="col">Enrolled</th>
                                <th scope="col">PBIS Awarded</th>
                                <th scope="col">PBIS Rate</th>
                                <th scope="col">PBIS Ratio</th>
                                <th scope="col">Discipline Referred</th>
                                <th scope="col">Referral Rate</th>
                                <th scope="col">Risk Ratio</th>
                                <th scope="col">Signal</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var row : report.byProgram())
                                !{final boolean highRisk = row.disciplineRiskRatio() != null && row.disciplineRiskRatio().compareTo(RISK_ALERT) >= 0;}
                                !{final boolean lowPbis = row.pbisRateRatio() != null && row.enrolledStudents() > 0 && row.pbisRateRatio().compareTo(PBIS_LOW) < 0;}
                                <tr class="${highRisk ? "pbis-row--alert" : (lowPbis ? "pbis-row--flag" : "")}">
                                    <td><strong>${row.subgroupLabel()}</strong></td>
                                    <td class="b3c-num">${row.enrolledStudents()}</td>
                                    <td class="b3c-num">${row.pbisAwardedStudents()} <span class="b3c-quiet">(${row.pbisTotalAwards()})</span></td>
                                    <td class="b3c-num">${PbisController.formatRatePct(row.pbisAwardRate())}</td>
                                    <td class="b3c-num"><strong>${PbisController.formatRatio(row.pbisRateRatio())}</strong></td>
                                    <td class="b3c-num">${row.disciplineReferredStudents()} <span class="b3c-quiet">(${row.disciplineReferralCount()})</span></td>
                                    <td class="b3c-num">${PbisController.formatRatePct(row.disciplineReferralRate())}</td>
                                    <td class="b3c-num"><strong>${PbisController.formatRatio(row.disciplineRiskRatio())}</strong></td>
                                    <td>
                                        @if (highRisk)
                                            <span class="b3c-chip b3c-chip--alert">Elevated risk</span>
                                        @elseif (lowPbis)
                                            <span class="b3c-chip b3c-chip--warn">Lower PBIS rate</span>
                                        @elseif (row.enrolledStudents() == 0)
                                            <span class="b3c-quiet">No cohort</span>
                                        @else
                                            <span class="b3c-chip b3c-chip--ok">Within range</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>
        </div>
    `
)
