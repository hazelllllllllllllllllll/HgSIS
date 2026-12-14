@import java.util.Map
@import org.hydrogen.domain.assets.AssetModels.ParentPortalDevicesSummary
@import org.hydrogen.domain.cafeteria.CafeteriaModels.PortalMealBenefitsCard
@import org.hydrogen.domain.counseling.CounselingModels.PortalEdpSummary
@import org.hydrogen.domain.counseling.CounselingPhase2Models.PortalIripCardView
@import org.hydrogen.domain.fees.FeeModels.PortalStudentFeeSummary
@import org.hydrogen.domain.health.HealthNoticeService.PortalHealthComplianceSummary
@import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView
@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@import org.hydrogen.domain.sped.SpecialProgramsModels.PortalSpecialProgramsSummary
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalReportCardsWorkspace
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalStandardsProgressView
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param StudentPortalView view
@param Map<String, String> hypotheticalInputs
@param String errorMessage = null
@param PortalHealthComplianceSummary healthCompliance = null
@param PortalMealBenefitsCard mealBenefitsCard = null
@param PortalStudentFeeSummary feeStudentSummary = null
@param PortalEdpSummary edpSummary = null
@param ParentPortalDevicesSummary portalAssetsSummary = null
@param PortalReportCardsWorkspace portalReportCards = null
@param PortalStandardsProgressView portalStandardsProgress = null
@param PortalIripCardView iripCard = null
@param PortalSpecialProgramsSummary specialProgramsSummary = null
!{var portalLabel = view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal";}
!{var selectedCourseOpt = view.selectedCourse();}
<%-- One student's portal page: the student's name as the page's one title, a tile for each class, the what-if sandbox for
     the selected class (a band that says nothing is saved or sent, the now and what-if figures side by side, and inputs
     with a dashed orange border), attendance, and the adult student's guardian consents. Names, numbers, addresses and
     contacts keep data-pii-blur; every form, field name and data-what-if hook is unchanged. --%>
@template.layout.b3c_shell(
    pageTitle = portalLabel,
    districtName = districtName,
    schoolName = view.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Home",
    stepper = @`<a class="b3c-step" href="/portal">‹ ${portalLabel}</a>`,
    pivots = @`
        @template.layout.pivot(label = "Overview", href = "/portal/students/" + view.studentId(), current = !selectedCourseOpt.isPresent())
        @if (view.access().canViewGrades())
            @for (var c : view.courses())
                @template.layout.pivot(label = c.courseCode(), href = "/portal/students/" + view.studentId() + "?sectionId=" + c.sectionId(), current = selectedCourseOpt.isPresent() && selectedCourseOpt.get().sectionId() == c.sectionId())
            @endfor
            @if (portalReportCards != null)
                @template.layout.pivot(label = "Report cards", href = "/portal/students/" + view.studentId() + "/report-cards", current = false)
            @endif
            @if (portalStandardsProgress != null && portalStandardsProgress.moduleEnabled() && portalStandardsProgress.k5Student())
                @template.layout.pivot(label = "Standards", href = "/portal/students/" + view.studentId() + "/standards", current = false)
            @endif
        @endif
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/portals.css">
        @if (iripCard != null && iripCard.moduleEnabled() && !iripCard.items().isEmpty())
            <link rel="stylesheet" href="/css/counseling.css">
        @endif
        <div class="pt-page">
            <h1 class="pt-title" data-pii-blur>${view.studentDisplayName()}</h1>
            <p class="pt-ids">
                ID <b class="b3c-num" data-pii-blur>${view.sisId()}</b> · Grade <b class="b3c-num">${view.gradeLevel() != null ? view.gradeLevel() : "Not on file"}</b> · ${view.schoolName()}
                @if (view.safeHouseholdAddress() != null)
                    · Address on file: <span data-pii-blur>${view.safeHouseholdAddress()}</span>
                @endif
            </p>

            @if (errorMessage != null && !errorMessage.isBlank())
                <div class="sx-problems" role="alert">${errorMessage}</div>
            @endif

            @if (view.access().canViewGrades())
                <section aria-labelledby="standing-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="standing-title">Current course standing</h2><span class="b3c-box__meta">Computed strictly from published assignments</span></div>
                    @if (view.courses().isEmpty())
                        <p class="b3c-note">No active course sections scheduled.</p>
                    @else
                        <ul class="pt-tiles">
                            @for (var course : view.courses())
                                <li>
                                    <a class="pt-tile" id="course-section-${course.sectionId()}" href="/portal/students/${view.studentId()}?sectionId=${course.sectionId()}" aria-current="${selectedCourseOpt.isPresent() && selectedCourseOpt.get().sectionId() == course.sectionId() ? "true" : null}">
                                        <span class="pt-tile__course">${course.courseCode()} · ${course.courseTitle()} (§${course.sectionNumber()})</span>
                                        <span class="pt-tile__meta">${course.teacherNames()} · ${course.gradingPeriodName() != null ? course.gradingPeriodName() : "Current"}</span>
                                        <span class="pt-tile__grade">
                                            @if (course.displayCurrentPercentage() != null)
                                                <span class="pt-tile__letter">${course.displayCurrentLetter() != null ? course.displayCurrentLetter() : ""}</span>
                                                <span class="pt-tile__pct b3c-num">${course.displayCurrentPercentage().toPlainString()}%</span>
                                            @else
                                                <span class="pt-tile__none">No grades yet</span>
                                            @endif
                                        </span>
                                        <span class="pt-tile__meta pt-tile__foot">
                                            @if (course.projection().current().missingCount() > 0)
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "warning")<span class="b3c-num">${course.projection().current().missingCount()}</span> missing</span>
                                            @else
                                                <span class="b3c-chip">0 missing</span>
                                            @endif
                                            <span>Try what-if scores</span>
                                        </span>
                                    </a>
                                </li>
                            @endfor
                        </ul>

                        @if (selectedCourseOpt.isPresent())
                            !{var selected = selectedCourseOpt.get();}
                            !{var proj = selected.projection();}
                            <p class="pt-band" role="note"><strong>What-if is on.</strong> Nothing here is saved or sent to your teacher; it never changes official gradebook scores.</p>

                            <section class="b3c-box" aria-labelledby="whatif-title">
                                <div class="b3c-box__head"><h2 class="b3c-box__title" id="whatif-title">What-if grade calculator · ${selected.courseCode()} ${selected.courseTitle()}</h2></div>
                                <dl class="pt-compare">
                                    <div>
                                        <dt>Now (current published standing)</dt>
                                        <dd class="b3c-num">${proj.current().letterGrade() != null ? proj.current().letterGrade() : "—"} <small class="b3c-num">${proj.current().percentage() != null ? proj.current().percentage().toPlainString() + "%" : "—"} · ${proj.current().pointsEarned().toPlainString()} / ${proj.current().pointsPossible().toPlainString()} pts</small></dd>
                                    </div>
                                    <div class="is-whatif" data-what-if-projected>
                                        <dt>What if (projected what-if standing)</dt>
                                        <dd class="b3c-num">${proj.projected().letterGrade() != null ? proj.projected().letterGrade() : "—"} <small class="b3c-num">${proj.projected().percentage() != null ? proj.projected().percentage().toPlainString() + "%" : "—"} · ${proj.projected().pointsEarned().toPlainString()} / ${proj.projected().pointsPossible().toPlainString()} pts</small></dd>
                                    </div>
                                    <div>
                                        <dt>Difference</dt>
                                        <dd class="b3c-num">
                                            @if (proj.deltaPercentage() != null)
                                                ${proj.deltaPercentage().signum() >= 0 ? "+" : ""}${proj.deltaPercentage().toPlainString()}%
                                            @else
                                                —
                                            @endif
                                        </dd>
                                    </div>
                                </dl>

                                @if (!proj.projected().categories().isEmpty())
                                    <div class="b3c-box__scroll">
                                        <table class="b3c-table-wide">
                                            <caption class="b3c-sr-only">Projected category standing</caption>
                                            <thead>
                                                <tr>
                                                    <th scope="col">Category</th>
                                                    <th scope="col" class="b3c-table-wide__num">Weight</th>
                                                    <th scope="col" class="b3c-table-wide__num">Projected points</th>
                                                    <th scope="col" class="b3c-table-wide__num">Projected category %</th>
                                                </tr>
                                            </thead>
                                            <tbody>
                                                @for (var cat : proj.projected().categories())
                                                    <tr>
                                                        <td class="admin-list__name">${cat.name()}</td>
                                                        <td class="b3c-table-wide__num b3c-num">${cat.weightPercent().toPlainString()}%</td>
                                                        <td class="b3c-table-wide__num b3c-num">${cat.pointsEarned().toPlainString()} / ${cat.pointsPossible().toPlainString()}</td>
                                                        <td class="b3c-table-wide__num b3c-num">${cat.percentage() != null ? cat.percentage().toPlainString() + "%" : "—"}</td>
                                                    </tr>
                                                @endfor
                                            </tbody>
                                        </table>
                                    </div>
                                @endif
                            </section>

                            <form method="post" action="/portal/students/${view.studentId()}/what-if" data-what-if-form>
                                @template.layout.csrf()
                                <input type="hidden" name="sectionId" value="${selected.sectionId()}">
                                <section class="b3c-box b3c-box--flush" aria-labelledby="assignments-title">
                                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="assignments-title">Published assignments</h2><span class="b3c-box__meta">Type a score to see what it would do</span></div>
                                    @if (proj.assignments().isEmpty())
                                        <p class="b3c-box__empty">No published assignments in this section yet.</p>
                                    @else
                                        <div class="b3c-box__scroll">
                                            <table class="b3c-table-wide">
                                                <caption class="b3c-sr-only">Published assignments and hypothetical scores</caption>
                                                <thead>
                                                    <tr>
                                                        <th scope="col">Published Assignment</th>
                                                        <th scope="col">Category</th>
                                                        <th scope="col">Due</th>
                                                        <th scope="col" class="b3c-table-wide__num">Score</th>
                                                        <th scope="col">Status</th>
                                                        <th scope="col" class="b3c-table-wide__num">Hypothetical Score</th>
                                                    </tr>
                                                </thead>
                                                <tbody>
                                                    @for (var item : proj.assignments())
                                                        !{var a = item.assignment();}
                                                        !{var inputKey = Long.toString(a.assignmentId());}
                                                        !{var inputVal = hypotheticalInputs != null && hypotheticalInputs.containsKey(inputKey) ? hypotheticalInputs.get(inputKey) : "";}
                                                        <tr>
                                                            <td class="admin-list__name">
                                                                ${a.title()}
                                                                @if (a.extraCredit()) <span class="b3c-chip">Extra Credit</span>@endif
                                                                @if (item.dropped()) <span class="b3c-chip">Dropped Lowest</span>@endif
                                                            </td>
                                                            <td>${a.categoryName() != null ? a.categoryName() : "Uncategorized"}</td>
                                                            <td class="b3c-num">${a.dueDate() != null ? a.dueDate().toString() : "—"}</td>
                                                            <td class="b3c-table-wide__num b3c-num">
                                                                ${a.actualScore() != null ? a.actualScore().toPlainString() : "—"} / ${a.pointsPossible().toPlainString()}
                                                            </td>
                                                            <td>
                                                                <span class="b3c-chip${"missing".equals(a.statusCode()) ? " b3c-chip--warn" : ""}">${a.statusCode()}</span>
                                                                @if (item.hypothetical()) <span class="b3c-chip b3c-chip--warn">What-If: ${item.effectiveScore().toPlainString()}</span>@endif
                                                            </td>
                                                            <td class="b3c-table-wide__num">
                                                                <label class="visually-hidden" for="hypothetical_${a.assignmentId()}">Hypothetical points for ${a.title()}</label>
                                                                <input id="hypothetical_${a.assignmentId()}"
                                                                       class="pt-whatif-input"
                                                                       name="hypothetical_${a.assignmentId()}"
                                                                       type="text"
                                                                       inputmode="decimal"
                                                                       value="${inputVal}"
                                                                       placeholder="${a.actualScore() != null ? a.actualScore().toPlainString() : "0.00"}">
                                                            </td>
                                                        </tr>
                                                    @endfor
                                                </tbody>
                                            </table>
                                        </div>
                                        <p class="pt-actions">
                                            <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}?sectionId=${selected.sectionId()}">Reset Sandbox</a>
                                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "play_arrow")Calculate What-If Projection</button>
                                        </p>
                                    @endif
                                </section>
                            </form>
                        @endif
                    @endif
                </section>
            @else
                <p class="b3c-note">Gradebook visibility is not enabled on this guardian portal link.</p>
            @endif

            @if (view.access().canViewAttendance() && view.attendance() != null)
                !{var att = view.attendance();}
                <section aria-labelledby="attendance-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="attendance-title">Attendance summary</h2><span class="b3c-box__meta b3c-num">Rate ${att.attendanceRatePercent().toPlainString()}% across ${att.daysRecorded()} instructional day(s)</span></div>
                    <dl class="b3c-figures">
                        <div class="pt-fig--ok"><dt>Present</dt><dd class="b3c-num">${att.daysPresent()}</dd></div>
                        <div><dt>Tardy</dt><dd class="b3c-num">${att.daysTardy()}</dd></div>
                        <div><dt>Half-day</dt><dd class="b3c-num">${att.daysHalfDay()}</dd></div>
                        <div class="pt-fig--warn"><dt>Absent (Excused)</dt><dd class="b3c-num">${att.daysAbsentExcused()}</dd></div>
                        <div class="${att.daysAbsentUnexcused() > 0 ? "pt-fig--danger" : "pt-fig--ok"}"><dt>Absent (Unexcused)</dt><dd class="b3c-num">${att.daysAbsentUnexcused()}</dd></div>
                    </dl>
                </section>
                @if (!att.recentDays().isEmpty())
                    <section class="b3c-box b3c-box--flush" aria-labelledby="recent-title">
                        <div class="b3c-box__head"><h2 class="b3c-box__title" id="recent-title">Recent days</h2></div>
                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide">
                                <caption class="b3c-sr-only">Recent attendance days</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Date</th>
                                        <th scope="col">Daily Status</th>
                                        <th scope="col" class="b3c-table-wide__num">Instructional Minutes</th>
                                        <th scope="col" class="b3c-table-wide__num">Ratio</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var day : att.recentDays())
                                        <tr>
                                            <td class="b3c-num">${day.date().toString()}</td>
                                            <td><span class="b3c-chip${day.dailyStatus().startsWith("absent") ? " b3c-chip--warn" : ""}">${day.dailyStatus()}</span></td>
                                            <td class="b3c-table-wide__num b3c-num">${day.minutesPresent()} / ${day.minutesScheduled()}</td>
                                            <td class="b3c-table-wide__num b3c-num">${day.attendanceRatio().toPlainString()}</td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    </section>
                @endif
            @elseif (!view.access().canViewAttendance())
                <p class="b3c-note">Attendance visibility is not enabled on this guardian portal link.</p>
            @endif

            @if (healthCompliance != null && healthCompliance.moduleEnabled())
                <section class="b3c-box" aria-labelledby="health-compliance-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="health-compliance-title">Immunization &amp; screening compliance</h2>
                        <span class="b3c-box__meta">${healthCompliance.schoolYearName()} · Read-only compliance status</span>
                    </div>
                    <dl class="b3c-figures">
                        <div>
                            <dt>MCIR status</dt>
                            <dd>${healthCompliance.mcirStatus()}</dd>
                        </div>
                        <div class="${healthCompliance.missingVaccineGroups().isEmpty() ? "pt-fig--ok" : "pt-fig--warn"}">
                            <dt>Missing vaccines</dt>
                            <dd class="b3c-num">${healthCompliance.missingVaccineGroups().isEmpty() ? "None" : String.join(", ", healthCompliance.missingVaccineGroups())}</dd>
                        </div>
                        @if (healthCompliance.kindergartenScreeningRequired())
                            <div class="${healthCompliance.missingScreenings().isEmpty() ? "pt-fig--ok" : "pt-fig--warn"}">
                                <dt>Kindergarten screenings</dt>
                                <dd>${healthCompliance.missingScreenings().isEmpty() ? "Complete" : "Missing: " + String.join(", ", healthCompliance.missingScreenings())}</dd>
                            </div>
                        @endif
                        @if (healthCompliance.hasActiveWaiver())
                            <div class="pt-fig--ok">
                                <dt>Waiver on file</dt>
                                <dd>Active certified waiver</dd>
                            </div>
                        @endif
                    </dl>
                </section>
            @endif

            @if (mealBenefitsCard != null && mealBenefitsCard.moduleEnabled())
                <section class="b3c-box" aria-labelledby="meal-benefits-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="meal-benefits-title">Meal benefits</h2>
                        <span class="b3c-box__meta">${mealBenefitsCard.schoolYearName()} · ${mealBenefitsCard.statusLabel()}</span>
                    </div>
                    <div class="pt-card-actions">
                        <a class="app-button app-button--standard" href="/portal/cafeteria/students/${view.studentId()}">Open meal benefits &amp; notices</a>
                    </div>
                </section>
            @endif

            @if (feeStudentSummary != null && feeStudentSummary.moduleEnabled() && feeStudentSummary.allowed())
                <section class="b3c-box" aria-labelledby="fees-summary-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="fees-summary-title">Student fees &amp; account balance</h2>
                        <span class="b3c-box__meta b3c-num">Current balance: $${feeStudentSummary.currentBalance().toPlainString()}</span>
                    </div>
                    @if (feeStudentSummary.openObligations().isEmpty())
                        <p class="b3c-note">No open fee obligations on file.</p>
                    @else
                        <p class="b3c-note"><span class="b3c-num">${feeStudentSummary.openObligations().size()}</span> open item(s) totaling <span class="b3c-num">$${feeStudentSummary.currentBalance().toPlainString()}</span>.</p>
                    @endif
                    <div class="pt-card-actions">
                        <a class="app-button app-button--standard" href="/portal/fees/waiver-request?studentId=${view.studentId()}">Request fee adjustment</a>
                        <a class="app-button app-button--main" href="/portal/fees">Pay online</a>
                    </div>
                </section>
            @endif

            @if (edpSummary != null && edpSummary.moduleEnabled() && edpSummary.edpRequiredForGrade())
                <section class="b3c-box" aria-labelledby="edp-summary-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="edp-summary-title">Educational Development Plan (EDP)</h2>
                        <span class="b3c-box__meta">${edpSummary.schoolYearName()} · ${edpSummary.status()}</span>
                    </div>
                    <dl class="b3c-figures">
                        <div>
                            <dt>Primary pathway</dt>
                            <dd>${edpSummary.primaryPathwayLabel() != null && !edpSummary.primaryPathwayLabel().isBlank() ? edpSummary.primaryPathwayLabel() : "Not selected"}</dd>
                        </div>
                        <div>
                            <dt>Postsecondary goal</dt>
                            <dd>${edpSummary.postsecondaryGoalLabel() != null && !edpSummary.postsecondaryGoalLabel().isBlank() ? edpSummary.postsecondaryGoalLabel() : "Not selected"}</dd>
                        </div>
                        <div class="${edpSummary.reviewedOn() != null ? "pt-fig--ok" : "pt-fig--warn"}">
                            <dt>Annual review</dt>
                            <dd class="b3c-num">${edpSummary.reviewedOn() != null ? edpSummary.reviewedOn().toString() : "Pending"}</dd>
                        </div>
                    </dl>
                    @if (edpSummary.allowPortalAck())
                        <form method="post" action="/portal/students/${view.studentId()}/edp/acknowledge" class="pt-card-actions">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--main">Acknowledge annual EDP review</button>
                        </form>
                    @endif
                </section>
            @endif

            @if (iripCard != null)
                @template.counseling.portal_irip_card(iripCard = iripCard)
            @endif

            @if (specialProgramsSummary != null && (!specialProgramsSummary.activePlans().isEmpty() || !specialProgramsSummary.finalizedPwns().isEmpty() || !specialProgramsSummary.upcomingMeetings().isEmpty() || !specialProgramsSummary.consentSignatures().isEmpty()))
                <section class="b3c-box" aria-labelledby="portal-sped-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="portal-sped-title">Special programs and support plan</h2>
                        <span class="b3c-box__meta b3c-num">${specialProgramsSummary.activePlans().size()} active plan(s) · ${specialProgramsSummary.finalizedPwns().size()} notice(s)</span>
                    </div>
                    @if (!specialProgramsSummary.activePlans().isEmpty())
                        !{var primaryPlan = specialProgramsSummary.activePlans().getFirst();}
                        <p class="b3c-note">
                            Active <strong>${primaryPlan.planTypeLabel()}</strong>
                            @if (primaryPlan.annualReviewDueOn() != null)
                                · Next annual review <span class="b3c-num">${primaryPlan.annualReviewDueOn().toString()}</span>
                            @endif
                            @if (primaryPlan.caseManagerName() != null)
                                · Case manager ${primaryPlan.caseManagerName()}
                            @endif
                        </p>
                    @else
                        <p class="b3c-note">View notices, meeting invitations, procedural safeguards, and consent records.</p>
                    @endif
                    <div class="pt-card-actions">
                        <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}/special-programs">@template.layout.icon(name = "family_restroom")Open special programs</a>
                    </div>
                </section>
            @endif

            @if (portalReportCards != null)
                <section class="b3c-box" aria-labelledby="portal-report-cards-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="portal-report-cards-title">Report cards and progress reports</h2>
                        <span class="b3c-box__meta b3c-num">${portalReportCards.releasedCards().size()} released</span>
                    </div>
                    @if (portalReportCards.releasedCards().isEmpty())
                        <p class="b3c-note">No report cards have been released to the portal yet.</p>
                    @else
                        <p class="b3c-note">
                            Latest released: <strong>${portalReportCards.releasedCards().getFirst().periodName()}</strong>
                            (<span class="b3c-num">${portalReportCards.releasedCards().getFirst().issuedDate() != null ? portalReportCards.releasedCards().getFirst().issuedDate().toString() : "Released"}</span>).
                        </p>
                    @endif
                    <div class="pt-card-actions">
                        <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}/report-cards">View report cards</a>
                        @if (portalStandardsProgress != null && portalStandardsProgress.moduleEnabled() && portalStandardsProgress.k5Student())
                            <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}/standards">Standards progress summary</a>
                        @endif
                    </div>
                </section>
            @endif

            @if (portalAssetsSummary != null)
                @template.assets.portal_devices_card(summary = portalAssetsSummary)
            @endif

            @if (view.access().viewerRole() == ViewerRole.STUDENT && !view.guardianConsents().isEmpty())
                <section class="b3c-box b3c-box--flush" aria-labelledby="consent-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="consent-title">FERPA age-18 guardian sharing</h2><span class="b3c-box__meta">${view.access().adultStudent() ? "Adult student rights active — manage guardian portal consent" : "Automatic guardian access until age 18"}</span></div>
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Guardian consent for this adult student</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Guardian</th>
                                    <th scope="col">Relationship</th>
                                    <th scope="col">Contact</th>
                                    <th scope="col">Adult Consent</th>
                                    <th scope="col"><span class="b3c-sr-only">Action</span></th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var gc : view.guardianConsents())
                                    <tr>
                                        <td class="admin-list__name"><span data-pii-blur>${gc.displayName()}</span></td>
                                        <td>${gc.relationship() != null ? gc.relationship() : "Guardian"}</td>
                                        <td>
                                            @if (gc.custodyRestricted())
                                                <span class="b3c-quiet">Restricted</span>
                                            @elseif (gc.safeEmail() != null)
                                                <span data-pii-blur>${gc.safeEmail()}</span>
                                            @else
                                                Not on file
                                            @endif
                                        </td>
                                        <td>
                                            @if (gc.adultConsentGranted())
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Consent Granted</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">No Adult Waiver</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            @if (view.access().adultStudent())
                                                <form method="post" action="/portal/students/${view.studentId()}/ferpa-consent" class="pt-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="guardianId" value="${gc.guardianId()}">
                                                    <input type="hidden" name="decision" value="${gc.adultConsentGranted() ? "revoke" : "grant"}">
                                                    <button type="submit" class="${gc.adultConsentGranted() ? "app-button app-button--standard app-button--danger" : "app-button app-button--main"}">
                                                        ${gc.adultConsentGranted() ? "Revoke Consent" : "Grant Adult Consent"}
                                                    </button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">Available at age 18</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                </section>
            @endif
        </div>
    `
)
