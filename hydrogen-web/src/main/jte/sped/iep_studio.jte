@import java.math.BigDecimal
@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.sped.PlanServiceLog
@import org.hydrogen.domain.sped.SpecialProgramsModels.ConsentSignature
@import org.hydrogen.domain.sped.SpecialProgramsModels.PlanGoalBenchmark
@import org.hydrogen.domain.sped.SpecialProgramsModels.PlanTransitionPlan
@import org.hydrogen.domain.sped.SpecialProgramsModels.PriorWrittenNotice
@import org.hydrogen.domain.sped.SpecialProgramsModels.ProceduralSafeguardsLog
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedBehaviorPlan
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedMeeting
@import org.hydrogen.domain.sped.SpecialProgramsModels.SupportPlanSections
@import org.hydrogen.domain.sped.StudentSpedWorkspace
@import org.hydrogen.domain.sped.SupportPlan
@import org.hydrogen.domain.sped.SupportPlanService.DetailedPlanAccommodation
@import org.hydrogen.domain.sped.SupportPlanService.DetailedPlanGoal
@import org.hydrogen.domain.sped.SupportPlanService.SpecialFactorsPayload
@import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.DisabilityCategorySpec
@import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.LreSettingSpec
@import org.hydrogen.web.security.TemplateSecurity
@import org.hydrogen.web.sped.SpedLabels
@import org.hydrogen.web.sped.SpedStudioController.AgendaSection
@import org.hydrogen.web.sped.SpedStudioController.ReadinessItem
@import org.hydrogen.web.sped.SpedStudioController.StudentSpedContext
@import org.hydrogen.web.sped.SpedWeb
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentSpedWorkspace workspace
@param SupportPlan plan
@param SupportPlanSections planSections
@param SpecialFactorsPayload specialFactors
@param List<String> supplementaryAids = List.of()
@param List<String> majorLifeActivities = List.of()
@param List<DetailedPlanGoal> detailedGoals = List.of()
@param Map<Long, List<PlanGoalBenchmark>> goalBenchmarks = Map.of()
@param List<DetailedPlanAccommodation> detailedAccommodations = List.of()
@param List<PlanServiceLog> activeServices = List.of()
@param BigDecimal totalWeeklyMinutes = BigDecimal.ZERO
@param BigDecimal totalMonthlyMinutes = BigDecimal.ZERO
@param PlanTransitionPlan transitionPlan = null
@param List<String> transitionAssessments = List.of()
@param List<String> agencyLinkages = List.of()
@param int transitionMinAge = 16
@param Integer studentAge = null
@param boolean transitionRecommended = false
@param List<SpedBehaviorPlan> behaviorPlans = List.of()
@param List<SpedMeeting> meetings = List.of()
@param List<PriorWrittenNotice> pwns = List.of()
@param List<ProceduralSafeguardsLog> safeguards = List.of()
@param List<ConsentSignature> consents = List.of()
@param List<DisabilityCategorySpec> disabilityCategories = List.of()
@param List<LreSettingSpec> lreSettings = List.of()
@param Map<String, String> disabilityMap = Map.of()
@param Map<String, String> lreMap = Map.of()
@param List<AgendaSection> agenda = List.of()
@param String activeSection = "eligibility"
@param String prevSection = null
@param String nextSection = null
@param boolean meetingMode = false
@param List<ReadinessItem> readiness = List.of()
@param StudentSpedContext studentContext
@param boolean canManageNotices = false
@param boolean canManageMdr = false
@param String notice = null
@param String error = null
!{
    final String studioBase = "/students/" + student.id() + "/sped/plans/" + plan.id() + "/write";
    final String modeSuffix = meetingMode ? "&mode=meeting" : "";
    final String modeValue = meetingMode ? "meeting" : "";
    final String planBadge = SpedLabels.planType(plan.planType());
    final String studioPageTitle = plan.isIep() ? "IEP Writing Studio" : "Section 504 Writing Studio";
    final String primaryDisDisplay = SpedLabels.disabilityLabel(planSections.primaryDisabilityCode(), disabilityMap);
    final String secondaryDisDisplay = planSections.secondaryDisabilityCodes().isEmpty()
            ? "None"
            : String.join(", ", planSections.secondaryDisabilityCodes().stream()
                    .map(c -> SpedLabels.disabilityLabel(c, disabilityMap))
                    .toList());
    final String lreDisplay = SpedLabels.lreLabel(planSections.lreCode(), lreMap);
    final String suppAidsJoined = String.join("\n", supplementaryAids);
    final String transitionAssessJoined = String.join("\n", transitionAssessments);
    final String agencyLinkagesJoined = String.join("\n", agencyLinkages);
    final String specialFactorsSummaryText = SpedWeb.formatSpecialFactorsSummary(planSections.specialFactorsJson());
    final int contextCount = studentContext.totalBadgeCount(meetingMode);
    final String pwnAutoSummary = (plan.isIep()
            ? "Proposed IEP revision with " + detailedGoals.size() + " annual goal(s), "
                    + detailedAccommodations.size() + " accommodation(s), and "
                    + activeServices.size() + " related service(s)."
            : "Proposed Section 504 plan with " + detailedAccommodations.size() + " accommodation(s).");
}
<%-- Split-Screen IEP / Section 504 Writing Studio (T2-10).
     Strictly Tier 2+ plan managers only; zero Tier 3 clinical notes or sealed psych content are ever loaded.
     In ?mode=meeting, Staff-Only Compliance Context cards are omitted server-side from the HTML DOM. --%>
@template.layout.b3c_shell(
    pageTitle = studioPageTitle,
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    focusMode = true,
    extraCss = "/css/sped.css,/css/sped_studio.css",
    stepper = @``,
    main = @`
        <div class="sped-studio${meetingMode ? " sped-studio--meeting" : ""}"
             data-sped-studio
             data-active-section="${activeSection}"
             data-mobile-pane="edit">

            <header class="sped-studio-bar">
                <div class="sped-studio-bar__left">
                    <a class="sped-studio-back" href="/students/${student.id()}/sped?planId=${plan.id()}" data-studio-nav-link>
                        @template.layout.icon(name = "arrow_back")<span>Plan Overview</span>
                    </a>
                    <div class="sped-studio-identity">
                        <h1 class="sped-studio-title">
                            <span data-pii-blur>${student.displayName()}</span>
                        </h1>
                        <span class="b3c-chip b3c-chip--plan">${planBadge}</span>
                        <span class="sped-studio-meta">
                            Grade <span class="b3c-num">${student.gradeLevel() != null ? student.gradeLevel() : "—"}</span>
                            · SIS <span class="b3c-num" data-pii-blur>${student.sisId()}</span>
                            · ${student.schoolName()}
                        </span>
                    </div>
                </div>

                <div class="sped-studio-bar__right">
                    <form method="post" action="/students/${student.id()}/sped/plans/${plan.id()}/status" class="sped-studio-status-form">
                        @template.layout.csrf()
                        <input type="hidden" name="returnTo" value="studio">
                        <input type="hidden" name="section" value="${activeSection}">
                        @if (meetingMode)
                            <input type="hidden" name="mode" value="meeting">
                        @endif
                        <label class="b3c-sr-only" for="studio-plan-status">Plan status</label>
                        <select id="studio-plan-status" name="status" class="sped-studio-status-select" aria-label="Plan status">
                            <option value="draft" selected="${"draft".equalsIgnoreCase(plan.status())}">Draft</option>
                            <option value="active" selected="${"active".equalsIgnoreCase(plan.status())}">Active</option>
                            <option value="exited" selected="${"exited".equalsIgnoreCase(plan.status())}">Exited</option>
                        </select>
                        <button type="submit" class="app-button app-button--standard">Update status</button>
                    </form>

                    <span class="sped-studio-save sped-studio-save--saved" role="status" aria-live="polite" data-studio-save-state>
                        @template.layout.icon(name = "check")
                        <span data-studio-save-text>All changes saved</span>
                    </span>

                    @if (meetingMode)
                        <a class="app-button sped-studio-mode-btn--active"
                           href="${studioBase}?section=${activeSection}"
                           data-studio-nav-link
                           aria-pressed="true">
                            @template.layout.icon(name = "fullscreen_exit")Exit Meeting Mode
                        </a>
                    @else
                        <a class="app-button app-button--standard"
                           href="${studioBase}?section=${activeSection}&amp;mode=meeting"
                           data-studio-nav-link
                           aria-pressed="false">
                            @template.layout.icon(name = "fullscreen")Meeting Mode
                        </a>
                    @endif

                    <a class="app-button app-button--standard" href="/students/${student.id()}/sped/plans/${plan.id()}/pdf">
                        @template.layout.icon(name = "download")Download PDF Packet
                    </a>
                </div>
            </header>

            @if (meetingMode)
                <div class="sped-meeting-nav" role="region" aria-label="Meeting mode section navigation">
                    <span class="sped-meeting-nav__badge">
                        @template.layout.icon(name = "groups")
                        <span>Meeting / Screen-Share Mode · Staff compliance notes hidden</span>
                    </span>
                    <div class="sped-meeting-nav__controls">
                        @if (prevSection != null)
                            <a class="app-button app-button--standard" href="${studioBase}?section=${prevSection}&amp;mode=meeting" data-studio-nav-link>‹ Prev</a>
                        @endif
                        <form method="get" action="${studioBase}" class="sped-meeting-nav__form">
                            <input type="hidden" name="mode" value="meeting">
                            <label class="b3c-sr-only" for="meeting-section-picker">Jump to section</label>
                            <select id="meeting-section-picker" name="section" class="sped-meeting-nav__select" data-meeting-section-select>
                                @for (var item : agenda)
                                    <option value="${item.key()}" selected="${item.key().equals(activeSection)}">${item.number()}. ${item.label()}</option>
                                @endfor
                            </select>
                            <button type="submit" class="app-button app-button--standard">Go</button>
                        </form>
                        @if (nextSection != null)
                            <a class="app-button app-button--standard" href="${studioBase}?section=${nextSection}&amp;mode=meeting" data-studio-nav-link>Next ›</a>
                        @endif
                    </div>
                </div>
            @endif

            @if (notice != null && !notice.isBlank())
                <p class="sped-studio-alert sped-studio-alert--ok" role="status">${notice}</p>
            @endif
            @if (error != null && !error.isBlank())
                <p class="sped-studio-alert sped-studio-alert--error" role="alert">${error}</p>
            @endif
            <p class="sped-studio-alert" role="status" aria-live="polite" data-studio-live-banner hidden></p>

            <div class="sped-studio-mobile-tabs" role="tablist" aria-label="Studio workspace views">
                <button type="button" class="sped-studio-mobile-tab" role="tab" aria-selected="true" data-studio-mobile-tab="edit">Edit</button>
                <button type="button" class="sped-studio-mobile-tab" role="tab" aria-selected="false" data-studio-mobile-tab="doc">Live ${planBadge} Doc</button>
                <button type="button" class="sped-studio-mobile-tab" role="tab" aria-selected="false" data-studio-mobile-tab="context">Student Context (${contextCount})</button>
            </div>

            <div class="sped-studio-grid">
                @if (!meetingMode)
                    <aside class="sped-studio-agenda" aria-label="Plan sections">
                        <p class="sped-studio-agenda__head">${planBadge} Agenda</p>
                        <ol class="sped-studio-agenda__list">
                            @for (var item : agenda)
                                !{final boolean isCurrent = item.key().equals(activeSection);}
                                <li>
                                    <a class="sped-studio-agenda__link"
                                       href="${studioBase}?section=${item.key()}"
                                       aria-current="${isCurrent ? "step" : null}"
                                       data-studio-nav-link>
                                        <span class="sped-studio-agenda__label">
                                            <span class="sped-studio-agenda__state${isCurrent ? " sped-studio-agenda__state--active" : (item.complete() ? " sped-studio-agenda__state--done" : "")}" aria-hidden="true">
                                                @if (item.complete())✓@elseif (isCurrent)›@else${item.number()}@endif
                                            </span>
                                            <span>${item.number()}. ${item.label()}</span>
                                        </span>
                                        @if (item.itemCount() != null)
                                            <span class="sped-studio-agenda__count">${item.itemCount()}</span>
                                        @endif
                                    </a>
                                </li>
                            @endfor
                        </ol>
                    </aside>
                @endif

                <div class="sped-studio-editor">
                    @if ("eligibility".equals(activeSection))
                        @template.sped.studio.sec_eligibility(
                            workspace = workspace,
                            plan = plan,
                            planSections = planSections,
                            majorLifeActivities = majorLifeActivities,
                            disabilityCategories = disabilityCategories,
                            lreSettings = lreSettings,
                            nextSection = nextSection,
                            studioBase = studioBase,
                            modeSuffix = modeSuffix,
                            modeValue = modeValue
                        )
                    @endif

                    @if ("plaafp".equals(activeSection))
                        @template.sped.studio.sec_plaafp(
                            student = student,
                            planSections = planSections,
                            prevSection = prevSection,
                            nextSection = nextSection,
                            studioBase = studioBase,
                            modeSuffix = modeSuffix,
                            modeValue = modeValue
                        )
                    @endif

                    @if ("factors".equals(activeSection) && plan.isIep())
                        @template.sped.studio.sec_factors(
                            student = student,
                            plan = plan,
                            planSections = planSections,
                            specialFactors = specialFactors,
                            supplementaryAids = supplementaryAids,
                            behaviorPlans = behaviorPlans,
                            prevSection = prevSection,
                            nextSection = nextSection,
                            studioBase = studioBase,
                            modeSuffix = modeSuffix,
                            modeValue = modeValue,
                            suppAidsJoined = suppAidsJoined
                        )
                    @endif

                    @if ("goals".equals(activeSection) && plan.isIep())
                        @template.sped.studio.sec_goals(
                            detailedGoals = detailedGoals,
                            goalBenchmarks = goalBenchmarks,
                            prevSection = prevSection,
                            nextSection = nextSection,
                            studioBase = studioBase,
                            modeSuffix = modeSuffix,
                            modeValue = modeValue
                        )
                    @endif

                    @if ("accommodations".equals(activeSection))
                        @template.sped.studio.sec_accommodations(
                            detailedAccommodations = detailedAccommodations,
                            prevSection = prevSection,
                            nextSection = nextSection,
                            studioBase = studioBase,
                            modeSuffix = modeSuffix,
                            modeValue = modeValue
                        )
                    @endif

                    @if ("services".equals(activeSection) && plan.isIep())
                        @template.sped.studio.sec_services(
                            activeServices = activeServices,
                            totalWeeklyMinutes = totalWeeklyMinutes,
                            totalMonthlyMinutes = totalMonthlyMinutes,
                            prevSection = prevSection,
                            nextSection = nextSection,
                            studioBase = studioBase,
                            modeSuffix = modeSuffix,
                            modeValue = modeValue
                        )
                    @endif

                    @if ("transition".equals(activeSection) && plan.isIep())
                        @template.sped.studio.sec_transition(
                            student = student,
                            planSections = planSections,
                            transitionPlan = transitionPlan,
                            transitionMinAge = transitionMinAge,
                            studentAge = studentAge,
                            transitionRecommended = transitionRecommended,
                            prevSection = prevSection,
                            nextSection = nextSection,
                            studioBase = studioBase,
                            modeSuffix = modeSuffix,
                            modeValue = modeValue,
                            transitionAssessJoined = transitionAssessJoined,
                            agencyLinkagesJoined = agencyLinkagesJoined
                        )
                    @endif

                    @if ("wrapup".equals(activeSection))
                        @template.sped.studio.sec_wrapup(
                            student = student,
                            workspace = workspace,
                            plan = plan,
                            meetings = meetings,
                            pwns = pwns,
                            safeguards = safeguards,
                            consents = consents,
                            prevSection = prevSection,
                            readiness = readiness,
                            canManageNotices = canManageNotices,
                            studioBase = studioBase,
                            modeSuffix = modeSuffix,
                            modeValue = modeValue,
                            planBadge = planBadge,
                            pwnAutoSummary = pwnAutoSummary
                        )
                    @endif
                </div>

                @template.sped.studio.right_pane(
                    districtName = districtName,
                    student = student,
                    workspace = workspace,
                    plan = plan,
                    planSections = planSections,
                    supplementaryAids = supplementaryAids,
                    majorLifeActivities = majorLifeActivities,
                    detailedGoals = detailedGoals,
                    goalBenchmarks = goalBenchmarks,
                    detailedAccommodations = detailedAccommodations,
                    activeServices = activeServices,
                    transitionPlan = transitionPlan,
                    transitionRecommended = transitionRecommended,
                    behaviorPlans = behaviorPlans,
                    activeSection = activeSection,
                    meetingMode = meetingMode,
                    studentContext = studentContext,
                    studioBase = studioBase,
                    modeSuffix = modeSuffix,
                    planBadge = planBadge,
                    primaryDisDisplay = primaryDisDisplay,
                    secondaryDisDisplay = secondaryDisDisplay,
                    lreDisplay = lreDisplay,
                    specialFactorsSummaryText = specialFactorsSummaryText,
                    contextCount = contextCount
                )
            </div>
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/islands/sped_iep_studio.js")}" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
