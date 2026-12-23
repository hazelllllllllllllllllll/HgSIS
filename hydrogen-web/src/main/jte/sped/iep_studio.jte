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
                        @if (plan.isIep())
                            <section class="sped-editor-panel" aria-labelledby="ed-elig-title">
                                <div class="sped-editor-panel__head">
                                    <div>
                                        <h2 class="sped-editor-panel__title" id="ed-elig-title">1. Profile, Dates &amp; Eligibility</h2>
                                        <p class="sped-editor-panel__sub">Statutory review dates, case manager, disability category, and LRE placement.</p>
                                    </div>
                                </div>
                                <form method="post" action="${studioBase}/sections" data-studio-form data-studio-ajax="true">
                                    @template.layout.csrf()
                                    <input type="hidden" name="section" value="eligibility">
                                    <input type="hidden" name="mode" value="${modeValue}">
                                    <input type="hidden" name="metadataFormPresent" value="1">
                                    <input type="hidden" name="eligibilityFormPresent" value="1">

                                    <div class="sped-studio-fields">
                                        <div class="app-field">
                                            <label class="app-field__label" for="ed-effective-on">Effective date</label>
                                            <input id="ed-effective-on" class="app-field__input b3c-num" type="date" name="effectiveOn"
                                                   value="${plan.effectiveOn() != null ? plan.effectiveOn().toString() : ""}"
                                                   data-iep-source="effectiveOn">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ed-annual-due">Annual review due</label>
                                            <input id="ed-annual-due" class="app-field__input b3c-num" type="date" name="annualReviewDueOn"
                                                   value="${plan.annualReviewDueOn() != null ? plan.annualReviewDueOn().toString() : ""}"
                                                   data-iep-source="annualReviewDueOn">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ed-reeval-due">3-year re-evaluation due</label>
                                            <input id="ed-reeval-due" class="app-field__input b3c-num" type="date" name="reevalDueOn"
                                                   value="${plan.reevalDueOn() != null ? plan.reevalDueOn().toString() : ""}"
                                                   data-iep-source="reevalDueOn">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ed-meeting-held">IEP meeting date</label>
                                            <input id="ed-meeting-held" class="app-field__input b3c-num" type="date" name="meetingHeldOn"
                                                   value="${planSections.meetingHeldOn() != null ? planSections.meetingHeldOn().toString() : ""}"
                                                   data-iep-source="meetingHeldOn">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ed-initial-iep">Initial IEP date</label>
                                            <input id="ed-initial-iep" class="app-field__input b3c-num" type="date" name="initialIepDate"
                                                   value="${planSections.initialIepDate() != null ? planSections.initialIepDate().toString() : ""}">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ed-case-mgr">Case manager</label>
                                            <select id="ed-case-mgr" class="app-field__select" name="caseManagerUserId" data-iep-source="caseManagerName" data-iep-empty="Unassigned">
                                                <option value="">Unassigned</option>
                                                @for (var staff : workspace.staffOptions())
                                                    <option value="${staff.userId()}" selected="${plan.caseManagerUserId() != null && plan.caseManagerUserId().longValue() == staff.userId()}">${staff.displayName()}</option>
                                                @endfor
                                            </select>
                                        </div>
                                        <div class="app-field sped-studio-fields__full">
                                            <label class="app-field__label" for="ed-primary-dis">Primary disability category</label>
                                            <select id="ed-primary-dis" class="app-field__select" name="primaryDisabilityCode" data-iep-source="primaryDisability" data-iep-empty="Not specified">
                                                <option value="">Select primary disability…</option>
                                                @for (var cat : disabilityCategories)
                                                    <option value="${cat.code()}" selected="${cat.code().equalsIgnoreCase(planSections.primaryDisabilityCode())}">${cat.code()} — ${cat.label()}</option>
                                                @endfor
                                            </select>
                                        </div>
                                        <div class="app-field sped-studio-fields__full">
                                            <span class="app-field__label">Secondary disabilities</span>
                                            <div class="sped-studio-checkgrid">
                                                @for (var cat : disabilityCategories)
                                                    !{final boolean secChecked = planSections.secondaryDisabilityCodes().stream().anyMatch(c -> c.equalsIgnoreCase(cat.code()));}
                                                    <label class="sped-studio-checkcard">
                                                        <input type="checkbox" name="secondaryDisabilityCodes" value="${cat.code()}"
                                                               checked="${secChecked}"
                                                               data-iep-group="secondaryDisabilities"
                                                               data-iep-label="${cat.code()} — ${cat.label()}">
                                                        <span>${cat.code()} · ${cat.label()}</span>
                                                    </label>
                                                @endfor
                                            </div>
                                        </div>
                                        <div class="app-field sped-studio-fields__full">
                                            <label class="app-field__label" for="ed-lre-code">Least Restrictive Environment (LRE)</label>
                                            <select id="ed-lre-code" class="app-field__select" name="lreCode" data-iep-source="lreSetting" data-iep-empty="Not specified">
                                                <option value="">Select LRE setting…</option>
                                                @for (var lre : lreSettings)
                                                    <option value="${lre.code()}" selected="${lre.code().equalsIgnoreCase(planSections.lreCode())}">${lre.label()} (${lre.code()})</option>
                                                @endfor
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ed-lre-pct">Time in general education (%)</label>
                                            <input id="ed-lre-pct" class="app-field__input b3c-num" type="number" step="0.01" min="0" max="100"
                                                   name="lreGenEdPct"
                                                   value="${planSections.lreGenEdPct() != null ? planSections.lreGenEdPct().toPlainString() : ""}"
                                                   data-iep-source="lreGenEdPct" data-iep-suffix="%" data-iep-empty="—">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ed-prog-code">Primary program / service code</label>
                                            <input id="ed-prog-code" class="app-field__input" type="text" maxlength="20"
                                                   name="primaryProgramServiceCode"
                                                   value="${planSections.primaryProgramServiceCode() != null ? planSections.primaryProgramServiceCode() : ""}">
                                        </div>
                                    </div>

                                    <div class="sped-editor-footer">
                                        <span class="sped-studio-meta">Changes sync to the live IEP sheet on the right.</span>
                                        <div class="sped-editor-footer__group">
                                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save section</button>
                                            @if (nextSection != null)
                                                <a class="app-button app-button--standard" href="${studioBase}?section=${nextSection}${modeSuffix}" data-studio-nav-link>Next ›</a>
                                            @endif
                                        </div>
                                    </div>
                                </form>
                            </section>
                        @else
                            <section class="sped-editor-panel" aria-labelledby="ed-504-dates-title">
                                <div class="sped-editor-panel__head">
                                    <div>
                                        <h2 class="sped-editor-panel__title" id="ed-504-dates-title">1. Plan Dates &amp; Case Manager</h2>
                                        <p class="sped-editor-panel__sub">Effective dates, review cycle, and Section 504 coordinator.</p>
                                    </div>
                                </div>
                                <form method="post" action="${studioBase}/metadata" data-studio-form data-studio-ajax="true">
                                    @template.layout.csrf()
                                    <input type="hidden" name="section" value="eligibility">
                                    <input type="hidden" name="mode" value="${modeValue}">
                                    <div class="sped-studio-fields">
                                        <div class="app-field">
                                            <label class="app-field__label" for="ed-504-eff">Effective date</label>
                                            <input id="ed-504-eff" class="app-field__input b3c-num" type="date" name="effectiveOn"
                                                   value="${plan.effectiveOn() != null ? plan.effectiveOn().toString() : ""}"
                                                   data-iep-source="effectiveOn">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ed-504-ann">Annual review due</label>
                                            <input id="ed-504-ann" class="app-field__input b3c-num" type="date" name="annualReviewDueOn"
                                                   value="${plan.annualReviewDueOn() != null ? plan.annualReviewDueOn().toString() : ""}"
                                                   data-iep-source="annualReviewDueOn">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ed-504-reeval">Re-evaluation due</label>
                                            <input id="ed-504-reeval" class="app-field__input b3c-num" type="date" name="reevalDueOn"
                                                   value="${plan.reevalDueOn() != null ? plan.reevalDueOn().toString() : ""}"
                                                   data-iep-source="reevalDueOn">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ed-504-cm">Section 504 coordinator</label>
                                            <select id="ed-504-cm" class="app-field__select" name="caseManagerUserId" data-iep-source="caseManagerName" data-iep-empty="Unassigned">
                                                <option value="">Unassigned</option>
                                                @for (var staff : workspace.staffOptions())
                                                    <option value="${staff.userId()}" selected="${plan.caseManagerUserId() != null && plan.caseManagerUserId().longValue() == staff.userId()}">${staff.displayName()}</option>
                                                @endfor
                                            </select>
                                        </div>
                                    </div>
                                    <div class="sped-editor-footer">
                                        <span></span>
                                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save dates</button>
                                    </div>
                                </form>
                            </section>

                            <section class="sped-editor-panel" aria-labelledby="ed-504-mla-title">
                                <div class="sped-editor-panel__head">
                                    <div>
                                        <h2 class="sped-editor-panel__title" id="ed-504-mla-title">Substantially Limited Major Life Activities (34 CFR 104.3(j))</h2>
                                        <p class="sped-editor-panel__sub">Select all major life activities substantially limited by the qualifying impairment.</p>
                                    </div>
                                </div>
                                <form method="post" action="${studioBase}/major-life-activities" data-studio-form data-studio-ajax="true">
                                    @template.layout.csrf()
                                    <input type="hidden" name="section" value="eligibility">
                                    <input type="hidden" name="mode" value="${modeValue}">
                                    <div class="sped-studio-checkgrid">
                                        @for (var mla : SpedLabels.majorLifeActivityOptions())
                                            !{final boolean mlaChecked = majorLifeActivities.stream().anyMatch(x -> x.equalsIgnoreCase(mla));}
                                            <label class="sped-studio-checkcard">
                                                <input type="checkbox" name="majorLifeActivities" value="${mla}"
                                                       checked="${mlaChecked}"
                                                       data-iep-group="majorLifeActivities"
                                                       data-iep-label="${mla}">
                                                <span>${mla}</span>
                                            </label>
                                        @endfor
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="ed-504-custom-mla">Additional major life activity (optional, comma-separated)</label>
                                        <input id="ed-504-custom-mla" class="app-field__input" type="text" name="customMajorLifeActivity" maxlength="200" placeholder="Example: Sleeping, Endocrine function">
                                    </div>
                                    <div class="sped-editor-footer">
                                        <span></span>
                                        <div class="sped-editor-footer__group">
                                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save activities</button>
                                            @if (nextSection != null)
                                                <a class="app-button app-button--standard" href="${studioBase}?section=${nextSection}${modeSuffix}" data-studio-nav-link>Next ›</a>
                                            @endif
                                        </div>
                                    </div>
                                </form>
                            </section>
                        @endif
                    @endif

                    @if ("plaafp".equals(activeSection))
                        <section class="sped-editor-panel" aria-labelledby="ed-plaafp-title">
                            <div class="sped-editor-panel__head">
                                <div>
                                    <h2 class="sped-editor-panel__title" id="ed-plaafp-title">2. Present Levels (PLAAFP) &amp; Parent Input</h2>
                                    <p class="sped-editor-panel__sub">Document academic achievement, functional performance, strengths, and family input live during the meeting.</p>
                                </div>
                            </div>
                            <form method="post" action="${studioBase}/sections" data-studio-form data-studio-ajax="true">
                                @template.layout.csrf()
                                <input type="hidden" name="section" value="plaafp">
                                <input type="hidden" name="mode" value="${modeValue}">
                                <input type="hidden" name="plaafpFormPresent" value="1">
                                <div class="sped-studio-fields">
                                    <div class="app-field sped-studio-fields__full">
                                        <label class="app-field__label" for="ed-plaafp-acad">Academic Present Levels</label>
                                        <textarea id="ed-plaafp-acad" class="app-field__input app-field__input--multiline sped-studio-textarea sped-studio-textarea--tall"
                                                  name="plaafpAcademic" rows="5"
                                                  data-iep-source="plaafpAcademic" data-iep-empty="Not on file">${planSections.plaafpAcademic() != null ? planSections.plaafpAcademic() : ""}</textarea>
                                    </div>
                                    <div class="app-field sped-studio-fields__full">
                                        <label class="app-field__label" for="ed-plaafp-func">Functional Performance &amp; Classroom Impact</label>
                                        <textarea id="ed-plaafp-func" class="app-field__input app-field__input--multiline sped-studio-textarea"
                                                  name="plaafpFunctional" rows="4"
                                                  data-iep-source="plaafpFunctional" data-iep-empty="Not on file">${planSections.plaafpFunctional() != null ? planSections.plaafpFunctional() : ""}</textarea>
                                    </div>
                                    <div class="app-field sped-studio-fields__full">
                                        <label class="app-field__label" for="ed-plaafp-strengths">Student Strengths &amp; Interests</label>
                                        <textarea id="ed-plaafp-strengths" class="app-field__input app-field__input--multiline sped-studio-textarea"
                                                  name="plaafpStudentStrengths" rows="3" maxlength="2000"
                                                  data-iep-source="plaafpStudentStrengths" data-iep-empty="Not on file">${planSections.plaafpStudentStrengths() != null ? planSections.plaafpStudentStrengths() : ""}</textarea>
                                    </div>
                                    <div class="app-field sped-studio-fields__full">
                                        <label class="app-field__label" for="ed-plaafp-parent">Parent / Guardian Concerns &amp; Input</label>
                                        <textarea id="ed-plaafp-parent" class="app-field__input app-field__input--multiline sped-studio-textarea"
                                                  name="plaafpParentInput" rows="3" maxlength="2000"
                                                  data-iep-source="plaafpParentInput" data-iep-empty="Not on file">${planSections.plaafpParentInput() != null ? planSections.plaafpParentInput() : ""}</textarea>
                                    </div>
                                </div>
                                <div class="sped-editor-footer">
                                    <div class="sped-editor-footer__group">
                                        @if (prevSection != null)
                                            <a class="app-button app-button--standard" href="${studioBase}?section=${prevSection}${modeSuffix}" data-studio-nav-link>‹ Prev</a>
                                        @endif
                                    </div>
                                    <div class="sped-editor-footer__group">
                                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save section</button>
                                        @if (nextSection != null)
                                            <a class="app-button app-button--standard" href="${studioBase}?section=${nextSection}${modeSuffix}" data-studio-nav-link>Next ›</a>
                                        @endif
                                    </div>
                                </div>
                            </form>
                        </section>
                    @endif

                    @if ("factors".equals(activeSection) && plan.isIep())
                        <section class="sped-editor-panel" aria-labelledby="ed-factors-title">
                            <div class="sped-editor-panel__head">
                                <div>
                                    <h2 class="sped-editor-panel__title" id="ed-factors-title">3. IDEA Special Factors, Assessment &amp; Supplementary Aids</h2>
                                    <p class="sped-editor-panel__sub">34 CFR 300.324(a)(2) considerations, state assessment pathway, and supplementary aids.</p>
                                </div>
                            </div>
                            <form method="post" action="${studioBase}/sections" data-studio-form data-studio-ajax="true">
                                @template.layout.csrf()
                                <input type="hidden" name="section" value="factors">
                                <input type="hidden" name="mode" value="${modeValue}">
                                <input type="hidden" name="factorsFormPresent" value="1">

                                <div class="sped-factors-list">
                                    <div class="sped-factor-row" data-special-factor-row data-special-factor-label="Behavior impedes learning">
                                        <label class="sped-factor-row__check">
                                            <input type="checkbox" name="sfBehavior" value="true" checked="${specialFactors.behavior()}">
                                            <span>Behavior impedes learning of self or others</span>
                                        </label>
                                        <input class="app-field__input" type="text" name="sfBehaviorNotes" maxlength="400"
                                               placeholder="Brief rationale or positive behavior supports considered…"
                                               value="${specialFactors.behaviorNotes()}">
                                    </div>
                                    <div class="sped-factor-row" data-special-factor-row data-special-factor-label="Limited English proficiency">
                                        <label class="sped-factor-row__check">
                                            <input type="checkbox" name="sfLimitedEnglish" value="true" checked="${specialFactors.limitedEnglish()}">
                                            <span>Limited English proficiency (English Learner language needs)</span>
                                        </label>
                                        <input class="app-field__input" type="text" name="sfLimitedEnglishNotes" maxlength="400"
                                               placeholder="Language needs as related to IEP goals (check Student Context for WIDA)…"
                                               value="${specialFactors.limitedEnglishNotes()}">
                                    </div>
                                    <div class="sped-factor-row" data-special-factor-row data-special-factor-label="Blind or visual impairment">
                                        <label class="sped-factor-row__check">
                                            <input type="checkbox" name="sfBlindVisual" value="true" checked="${specialFactors.blindVisual()}">
                                            <span>Blind or visual impairment (Braille / accessible media consideration)</span>
                                        </label>
                                        <input class="app-field__input" type="text" name="sfBlindVisualNotes" maxlength="400"
                                               placeholder="Braille instruction or visual media determination…"
                                               value="${specialFactors.blindVisualNotes()}">
                                    </div>
                                    <div class="sped-factor-row" data-special-factor-row data-special-factor-label="Communication needs">
                                        <label class="sped-factor-row__check">
                                            <input type="checkbox" name="sfCommunication" value="true" checked="${specialFactors.communication()}">
                                            <span>Communication needs</span>
                                        </label>
                                        <input class="app-field__input" type="text" name="sfCommunicationNotes" maxlength="400"
                                               placeholder="Expressive/receptive or AAC communication needs…"
                                               value="${specialFactors.communicationNotes()}">
                                    </div>
                                    <div class="sped-factor-row" data-special-factor-row data-special-factor-label="Deaf or hard of hearing">
                                        <label class="sped-factor-row__check">
                                            <input type="checkbox" name="sfDeafHardOfHearing" value="true" checked="${specialFactors.deafHardOfHearing()}">
                                            <span>Deaf or hard of hearing</span>
                                        </label>
                                        <input class="app-field__input" type="text" name="sfDeafHardOfHearingNotes" maxlength="400"
                                               placeholder="Direct communication and language access considerations…"
                                               value="${specialFactors.deafHardOfHearingNotes()}">
                                    </div>
                                    <div class="sped-factor-row" data-special-factor-row data-special-factor-label="Assistive technology">
                                        <label class="sped-factor-row__check">
                                            <input type="checkbox" name="sfAssistiveTech" value="true" checked="${specialFactors.assistiveTech()}">
                                            <span>Assistive technology devices and services</span>
                                        </label>
                                        <input class="app-field__input" type="text" name="sfAssistiveTechNotes" maxlength="400"
                                               placeholder="Devices, software, or AT evaluation required…"
                                               value="${specialFactors.assistiveTechNotes()}">
                                    </div>
                                </div>

                                <div class="sped-studio-fields">
                                    <div class="app-field sped-studio-fields__full">
                                        <label class="app-field__label" for="ed-assess-path">State assessment pathway</label>
                                        <select id="ed-assess-path" class="app-field__select" name="stateAssessmentPathway"
                                                data-iep-source="stateAssessmentPathway" data-iep-empty="Not specified">
                                            <option value="">Select assessment pathway…</option>
                                            <option value="standard_without_accomm" selected="${"standard_without_accomm".equals(planSections.stateAssessmentPathway())}">Standard without accommodations</option>
                                            <option value="standard_with_accomm" selected="${"standard_with_accomm".equals(planSections.stateAssessmentPathway())}">Standard with accommodations</option>
                                            <option value="mi_access_functional" selected="${"mi_access_functional".equals(planSections.stateAssessmentPathway())}">MI-Access Functional Independence</option>
                                            <option value="mi_access_supported" selected="${"mi_access_supported".equals(planSections.stateAssessmentPathway())}">MI-Access Supported Independence</option>
                                            <option value="mi_access_participation" selected="${"mi_access_participation".equals(planSections.stateAssessmentPathway())}">MI-Access Participation</option>
                                            <option value="exempt_not_tested_grade" selected="${"exempt_not_tested_grade".equals(planSections.stateAssessmentPathway())}">Exempt (non-tested grade)</option>
                                        </select>
                                    </div>
                                    <div class="app-field sped-studio-fields__full">
                                        <label class="app-field__label" for="ed-supp-aids">Supplementary aids &amp; services (one per line)</label>
                                        <textarea id="ed-supp-aids" class="app-field__input app-field__input--multiline sped-studio-textarea"
                                                  name="supplementaryAidsText" rows="3"
                                                  placeholder="Paraprofessional check-in during transitions&#10;Visual schedule and sensory supports"
                                                  data-iep-source="supplementaryAids" data-iep-empty="None specified">${suppAidsJoined}</textarea>
                                    </div>
                                </div>

                                <div class="sped-editor-footer">
                                    <div class="sped-editor-footer__group">
                                        @if (prevSection != null)
                                            <a class="app-button app-button--standard" href="${studioBase}?section=${prevSection}${modeSuffix}" data-studio-nav-link>‹ Prev</a>
                                        @endif
                                    </div>
                                    <div class="sped-editor-footer__group">
                                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save section</button>
                                        @if (nextSection != null)
                                            <a class="app-button app-button--standard" href="${studioBase}?section=${nextSection}${modeSuffix}" data-studio-nav-link>Next ›</a>
                                        @endif
                                    </div>
                                </div>
                            </form>
                        </section>

                        <section class="sped-editor-panel" aria-labelledby="ed-bip-title">
                            <div class="sped-editor-panel__head">
                                <div>
                                    <h2 class="sped-editor-panel__title" id="ed-bip-title">Behavior Support Plan (FBA / BIP)</h2>
                                    <p class="sped-editor-panel__sub">Author or revise positive behavior intervention plans directly during the IEP meeting.</p>
                                </div>
                            </div>
                            @if (!behaviorPlans.isEmpty())
                                <div class="sped-item-stack">
                                    @for (var bp : behaviorPlans)
                                        <article class="sped-item-card">
                                            <div class="sped-item-card__head">
                                                <div>
                                                    <h3 class="sped-item-card__title">${SpedLabels.behaviorPlanKind(bp.planKind())}</h3>
                                                    <p class="sped-item-card__meta" data-pii-blur>${bp.hypothesizedFunction() != null ? bp.hypothesizedFunction() : "Positive behavior intervention plan"}</p>
                                                </div>
                                                <span class="b3c-chip">${SpedLabels.humanizeFallback(bp.status())}</span>
                                            </div>
                                            <details class="b3c-details">
                                                <summary>Edit behavior plan</summary>
                                                <div class="b3c-details__body">
                                                    <form method="post" action="/students/${student.id()}/sped/plans/${plan.id()}/behavior-plans" class="sped-studio-fields">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="id" value="${bp.id()}">
                                                        <input type="hidden" name="returnTo" value="studio">
                                                        <input type="hidden" name="section" value="factors">
                                                        <input type="hidden" name="mode" value="${modeValue}">
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="bp-kind-${bp.id()}">Plan kind</label>
                                                            <select id="bp-kind-${bp.id()}" class="app-field__select" name="planKind">
                                                                <option value="fba_bip" selected="${"fba_bip".equalsIgnoreCase(bp.planKind())}">FBA &amp; BIP</option>
                                                                <option value="fba" selected="${"fba".equalsIgnoreCase(bp.planKind())}">FBA only</option>
                                                                <option value="bip" selected="${"bip".equalsIgnoreCase(bp.planKind())}">BIP only</option>
                                                            </select>
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="bp-status-${bp.id()}">Status</label>
                                                            <select id="bp-status-${bp.id()}" class="app-field__select" name="status">
                                                                <option value="active" selected="${"active".equalsIgnoreCase(bp.status())}">Active</option>
                                                                <option value="draft" selected="${"draft".equalsIgnoreCase(bp.status())}">Draft</option>
                                                                <option value="revised" selected="${"revised".equalsIgnoreCase(bp.status())}">Revised</option>
                                                            </select>
                                                        </div>
                                                        <div class="app-field sped-studio-fields__full">
                                                            <label class="app-field__label" for="bp-func-${bp.id()}">Hypothesized function</label>
                                                            <input id="bp-func-${bp.id()}" class="app-field__input" type="text" name="hypothesizedFunction" maxlength="1000" value="${bp.hypothesizedFunction() != null ? bp.hypothesizedFunction() : ""}">
                                                        </div>
                                                        <div class="app-field sped-studio-fields__full">
                                                            <label class="app-field__label" for="bp-prev-${bp.id()}">Prevention strategies</label>
                                                            <textarea id="bp-prev-${bp.id()}" class="app-field__input app-field__input--multiline" name="preventionStrategies" rows="2">${bp.preventionStrategies() != null ? bp.preventionStrategies() : ""}</textarea>
                                                        </div>
                                                        <div class="app-field sped-studio-fields__full">
                                                            <label class="app-field__label" for="bp-repl-${bp.id()}">Replacement behaviors</label>
                                                            <textarea id="bp-repl-${bp.id()}" class="app-field__input app-field__input--multiline" name="replacementBehaviors" rows="2">${bp.replacementBehaviors() != null ? bp.replacementBehaviors() : ""}</textarea>
                                                        </div>
                                                        <div class="sped-studio-fields__full">
                                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "save")Update behavior plan</button>
                                                        </div>
                                                    </form>
                                                </div>
                                            </details>
                                        </article>
                                    @endfor
                                </div>
                            @endif

                            <details class="b3c-details" open="${behaviorPlans.isEmpty() && specialFactors.behavior()}">
                                <summary>+ Add FBA / BIP behavior plan</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="/students/${student.id()}/sped/plans/${plan.id()}/behavior-plans" class="sped-studio-fields">
                                        @template.layout.csrf()
                                        <input type="hidden" name="returnTo" value="studio">
                                        <input type="hidden" name="section" value="factors">
                                        <input type="hidden" name="mode" value="${modeValue}">
                                        <div class="app-field">
                                            <label class="app-field__label" for="new-bp-kind">Plan kind</label>
                                            <select id="new-bp-kind" class="app-field__select" name="planKind" required>
                                                <option value="fba_bip">FBA &amp; BIP</option>
                                                <option value="fba">FBA only</option>
                                                <option value="bip">BIP only</option>
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="new-bp-status">Status</label>
                                            <select id="new-bp-status" class="app-field__select" name="status">
                                                <option value="active">Active</option>
                                                <option value="draft">Draft</option>
                                            </select>
                                        </div>
                                        <div class="app-field sped-studio-fields__full">
                                            <label class="app-field__label" for="new-bp-func">Hypothesized function</label>
                                            <input id="new-bp-func" class="app-field__input" type="text" name="hypothesizedFunction" maxlength="1000">
                                        </div>
                                        <div class="app-field sped-studio-fields__full">
                                            <label class="app-field__label" for="new-bp-prev">Prevention strategies</label>
                                            <textarea id="new-bp-prev" class="app-field__input app-field__input--multiline" name="preventionStrategies" rows="2"></textarea>
                                        </div>
                                        <div class="app-field sped-studio-fields__full">
                                            <label class="app-field__label" for="new-bp-repl">Replacement behaviors</label>
                                            <textarea id="new-bp-repl" class="app-field__input app-field__input--multiline" name="replacementBehaviors" rows="2"></textarea>
                                        </div>
                                        <div class="sped-studio-fields__full">
                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add")Save behavior plan</button>
                                        </div>
                                    </form>
                                </div>
                            </details>
                        </section>
                    @endif

                    @if ("goals".equals(activeSection) && plan.isIep())
                        <section class="sped-editor-panel" aria-labelledby="ed-goals-title">
                            <div class="sped-editor-panel__head">
                                <div>
                                    <h2 class="sped-editor-panel__title" id="ed-goals-title">4. Annual Goals &amp; Short-Term Benchmarks</h2>
                                    <p class="sped-editor-panel__sub">Edit, deactivate, or add measurable annual goals and nested benchmarks per goal.</p>
                                </div>
                                <span class="b3c-chip b3c-num">${detailedGoals.size()} active</span>
                            </div>

                            @if (detailedGoals.isEmpty())
                                <p class="tier-empty">No active annual goals on this IEP yet. Add the first goal below.</p>
                            @else
                                <div class="sped-item-stack">
                                    @for (var g : detailedGoals)
                                        !{final List<PlanGoalBenchmark> benches = goalBenchmarks.getOrDefault(g.id(), List.of());}
                                        <article class="sped-item-card">
                                            <div class="sped-item-card__head">
                                                <div>
                                                    <h3 class="sped-item-card__title">${g.domain()} · <span class="b3c-chip">${SpedLabels.goalProgressStatus(g.progressStatus())}</span></h3>
                                                    <p class="sped-item-card__meta" data-pii-blur>${g.goalText()}</p>
                                                    <p class="sped-item-card__meta">
                                                        Baseline: <span data-pii-blur>${g.baseline() != null ? g.baseline() : "—"}</span>
                                                        · Criteria: <span data-pii-blur>${g.targetCriteria() != null ? g.targetCriteria() : "—"}</span>
                                                        @if (g.targetDate() != null) · Target: <span class="b3c-num">${g.targetDate().toString()}</span>@endif
                                                    </p>
                                                </div>
                                                <div class="sped-item-card__actions">
                                                    <form method="post" action="${studioBase}/goals/${g.id()}/deactivate" class="sped-inline-form" data-studio-ajax="true">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="mode" value="${modeValue}">
                                                        <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "delete")Remove</button>
                                                    </form>
                                                </div>
                                            </div>

                                            <details class="b3c-details">
                                                <summary>Edit annual goal</summary>
                                                <div class="b3c-details__body">
                                                    <form method="post" action="${studioBase}/goals/${g.id()}/update" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="mode" value="${modeValue}">
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="g-dom-${g.id()}">Domain</label>
                                                            <input id="g-dom-${g.id()}" class="app-field__input" type="text" name="domain" maxlength="80" value="${g.domain()}" required>
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="g-status-${g.id()}">Progress status</label>
                                                            <select id="g-status-${g.id()}" class="app-field__select" name="progressStatus">
                                                                <option value="in_progress" selected="${"in_progress".equalsIgnoreCase(g.progressStatus())}">In progress</option>
                                                                <option value="on_track" selected="${"on_track".equalsIgnoreCase(g.progressStatus())}">On track</option>
                                                                <option value="emerging" selected="${"emerging".equalsIgnoreCase(g.progressStatus())}">Emerging</option>
                                                                <option value="mastered" selected="${"mastered".equalsIgnoreCase(g.progressStatus())}">Mastered</option>
                                                                <option value="regression" selected="${"regression".equalsIgnoreCase(g.progressStatus())}">Regression</option>
                                                                <option value="not_started" selected="${"not_started".equalsIgnoreCase(g.progressStatus())}">Not started</option>
                                                            </select>
                                                        </div>
                                                        <div class="app-field sped-studio-fields__full">
                                                            <label class="app-field__label" for="g-text-${g.id()}">Measurable annual goal statement</label>
                                                            <textarea id="g-text-${g.id()}" class="app-field__input app-field__input--multiline" name="goalText" rows="3" maxlength="2000" required>${g.goalText()}</textarea>
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="g-base-${g.id()}">Baseline</label>
                                                            <input id="g-base-${g.id()}" class="app-field__input" type="text" name="baseline" maxlength="1000" value="${g.baseline() != null ? g.baseline() : ""}">
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="g-crit-${g.id()}">Target criteria</label>
                                                            <input id="g-crit-${g.id()}" class="app-field__input" type="text" name="targetCriteria" maxlength="1000" value="${g.targetCriteria() != null ? g.targetCriteria() : ""}">
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="g-eval-${g.id()}">Evaluation method</label>
                                                            <input id="g-eval-${g.id()}" class="app-field__input" type="text" name="evaluationMethod" maxlength="300" value="${g.evaluationMethod() != null ? g.evaluationMethod() : ""}">
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="g-sched-${g.id()}">Progress schedule</label>
                                                            <select id="g-sched-${g.id()}" class="app-field__select" name="progressReportingSchedule">
                                                                <option value="each_grading_period" selected="${"each_grading_period".equalsIgnoreCase(g.progressReportingSchedule())}">Each grading period</option>
                                                                <option value="quarterly" selected="${"quarterly".equalsIgnoreCase(g.progressReportingSchedule())}">Quarterly</option>
                                                                <option value="trimester" selected="${"trimester".equalsIgnoreCase(g.progressReportingSchedule())}">Trimester</option>
                                                                <option value="semester" selected="${"semester".equalsIgnoreCase(g.progressReportingSchedule())}">Semester</option>
                                                                <option value="monthly" selected="${"monthly".equalsIgnoreCase(g.progressReportingSchedule())}">Monthly</option>
                                                            </select>
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="g-date-${g.id()}">Target date</label>
                                                            <input id="g-date-${g.id()}" class="app-field__input b3c-num" type="date" name="targetDate" value="${g.targetDate() != null ? g.targetDate().toString() : ""}">
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="g-role-${g.id()}">Responsible role</label>
                                                            <input id="g-role-${g.id()}" class="app-field__input" type="text" name="responsibleRole" maxlength="100" value="${g.responsibleRole() != null ? g.responsibleRole() : ""}">
                                                        </div>
                                                        <div class="sped-studio-fields__full">
                                                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save goal</button>
                                                        </div>
                                                    </form>
                                                </div>
                                            </details>

                                            <div class="sped-bench-list">
                                                <p class="tier-label">Short-term benchmarks (${benches.size()})</p>
                                                @for (var b : benches)
                                                    <div class="sped-bench-row">
                                                        <div class="sped-bench-row__head">
                                                            <span><strong class="b3c-num">#${b.sequenceNumber()}</strong> <span data-pii-blur>${b.benchmarkText()}</span></span>
                                                            <div class="sped-item-card__actions">
                                                                <span class="b3c-chip">${SpedLabels.benchmarkStatus(b.status())}</span>
                                                                <form method="post" action="${studioBase}/goals/${g.id()}/benchmarks/${b.id()}/delete" class="sped-inline-form" data-studio-ajax="true">
                                                                    @template.layout.csrf()
                                                                    <input type="hidden" name="mode" value="${modeValue}">
                                                                    <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "delete")Remove</button>
                                                                </form>
                                                            </div>
                                                        </div>
                                                        <details class="b3c-details">
                                                            <summary>Edit benchmark #${b.sequenceNumber()}</summary>
                                                            <div class="b3c-details__body">
                                                                <form method="post" action="${studioBase}/goals/${g.id()}/benchmarks/${b.id()}/update" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                                                    @template.layout.csrf()
                                                                    <input type="hidden" name="mode" value="${modeValue}">
                                                                    <div class="app-field">
                                                                        <label class="app-field__label" for="b-seq-${b.id()}">Sequence #</label>
                                                                        <input id="b-seq-${b.id()}" class="app-field__input b3c-num" type="number" min="1" name="sequenceNumber" value="${b.sequenceNumber()}" required>
                                                                    </div>
                                                                    <div class="app-field">
                                                                        <label class="app-field__label" for="b-st-${b.id()}">Status</label>
                                                                        <select id="b-st-${b.id()}" class="app-field__select" name="status">
                                                                            <option value="not_started" selected="${"not_started".equalsIgnoreCase(b.status())}">Not started</option>
                                                                            <option value="in_progress" selected="${"in_progress".equalsIgnoreCase(b.status())}">In progress</option>
                                                                            <option value="met" selected="${"met".equalsIgnoreCase(b.status())}">Met</option>
                                                                            <option value="discontinued" selected="${"discontinued".equalsIgnoreCase(b.status())}">Discontinued</option>
                                                                        </select>
                                                                    </div>
                                                                    <div class="app-field sped-studio-fields__full">
                                                                        <label class="app-field__label" for="b-txt-${b.id()}">Benchmark objective</label>
                                                                        <textarea id="b-txt-${b.id()}" class="app-field__input app-field__input--multiline" name="benchmarkText" rows="2" maxlength="1000" required>${b.benchmarkText()}</textarea>
                                                                    </div>
                                                                    <div class="app-field">
                                                                        <label class="app-field__label" for="b-crit-${b.id()}">Target criteria</label>
                                                                        <input id="b-crit-${b.id()}" class="app-field__input" type="text" name="targetCriteria" maxlength="500" value="${b.targetCriteria() != null ? b.targetCriteria() : ""}">
                                                                    </div>
                                                                    <div class="app-field">
                                                                        <label class="app-field__label" for="b-dt-${b.id()}">Target date</label>
                                                                        <input id="b-dt-${b.id()}" class="app-field__input b3c-num" type="date" name="targetDate" value="${b.targetDate() != null ? b.targetDate().toString() : ""}">
                                                                    </div>
                                                                    <div class="sped-studio-fields__full">
                                                                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "save")Save benchmark</button>
                                                                    </div>
                                                                </form>
                                                            </div>
                                                        </details>
                                                    </div>
                                                @endfor

                                                <details class="b3c-details">
                                                    <summary>+ Add benchmark to this goal</summary>
                                                    <div class="b3c-details__body">
                                                        <form method="post" action="${studioBase}/goals/${g.id()}/benchmarks/add" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="mode" value="${modeValue}">
                                                            <div class="app-field">
                                                                <label class="app-field__label" for="nb-seq-${g.id()}">Sequence #</label>
                                                                <input id="nb-seq-${g.id()}" class="app-field__input b3c-num" type="number" min="1" name="sequenceNumber" value="${benches.size() + 1}" required>
                                                            </div>
                                                            <div class="app-field">
                                                                <label class="app-field__label" for="nb-dt-${g.id()}">Target date</label>
                                                                <input id="nb-dt-${g.id()}" class="app-field__input b3c-num" type="date" name="targetDate">
                                                            </div>
                                                            <div class="app-field sped-studio-fields__full">
                                                                <label class="app-field__label" for="nb-txt-${g.id()}">Benchmark objective</label>
                                                                <textarea id="nb-txt-${g.id()}" class="app-field__input app-field__input--multiline" name="benchmarkText" rows="2" maxlength="1000" required></textarea>
                                                            </div>
                                                            <div class="app-field sped-studio-fields__full">
                                                                <label class="app-field__label" for="nb-crit-${g.id()}">Target criteria</label>
                                                                <input id="nb-crit-${g.id()}" class="app-field__input" type="text" name="targetCriteria" maxlength="500">
                                                            </div>
                                                            <div class="sped-studio-fields__full">
                                                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add")Add benchmark</button>
                                                            </div>
                                                        </form>
                                                    </div>
                                                </details>
                                            </div>
                                        </article>
                                    @endfor
                                </div>
                            @endif

                            <details class="b3c-details" open="${detailedGoals.isEmpty()}">
                                <summary>+ Add annual goal</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="${studioBase}/goals/add" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                        @template.layout.csrf()
                                        <input type="hidden" name="mode" value="${modeValue}">
                                        <div class="app-field">
                                            <label class="app-field__label" for="ng-dom">Domain</label>
                                            <input id="ng-dom" class="app-field__input" type="text" name="domain" maxlength="80" placeholder="Reading Comprehension, Math, Written Expression…" required>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ng-status">Initial status</label>
                                            <select id="ng-status" class="app-field__select" name="progressStatus">
                                                <option value="on_track">On track</option>
                                                <option value="in_progress">In progress</option>
                                                <option value="emerging">Emerging</option>
                                                <option value="not_started">Not started</option>
                                            </select>
                                        </div>
                                        <div class="app-field sped-studio-fields__full">
                                            <label class="app-field__label" for="ng-text">Measurable annual goal statement</label>
                                            <textarea id="ng-text" class="app-field__input app-field__input--multiline" name="goalText" rows="3" maxlength="2000" required></textarea>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ng-base">Baseline</label>
                                            <input id="ng-base" class="app-field__input" type="text" name="baseline" maxlength="1000">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ng-crit">Target criteria</label>
                                            <input id="ng-crit" class="app-field__input" type="text" name="targetCriteria" maxlength="1000">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ng-eval">Evaluation method</label>
                                            <input id="ng-eval" class="app-field__input" type="text" name="evaluationMethod" maxlength="300" placeholder="Curriculum-based probes, work samples…">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ng-sched">Progress reporting schedule</label>
                                            <select id="ng-sched" class="app-field__select" name="progressReportingSchedule">
                                                <option value="each_grading_period">Each grading period</option>
                                                <option value="quarterly">Quarterly</option>
                                                <option value="trimester">Trimester</option>
                                                <option value="semester">Semester</option>
                                                <option value="monthly">Monthly</option>
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ng-date">Target date</label>
                                            <input id="ng-date" class="app-field__input b3c-num" type="date" name="targetDate">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ng-role">Responsible role</label>
                                            <input id="ng-role" class="app-field__input" type="text" name="responsibleRole" maxlength="100" placeholder="Special Education Teacher">
                                        </div>
                                        <div class="sped-studio-fields__full">
                                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add annual goal</button>
                                        </div>
                                    </form>
                                </div>
                            </details>

                            <div class="sped-editor-footer">
                                <div class="sped-editor-footer__group">
                                    @if (prevSection != null)
                                        <a class="app-button app-button--standard" href="${studioBase}?section=${prevSection}${modeSuffix}" data-studio-nav-link>‹ Prev</a>
                                    @endif
                                </div>
                                <div class="sped-editor-footer__group">
                                    @if (nextSection != null)
                                        <a class="app-button app-button--standard" href="${studioBase}?section=${nextSection}${modeSuffix}" data-studio-nav-link>Next ›</a>
                                    @endif
                                </div>
                            </div>
                        </section>
                    @endif

                    @if ("accommodations".equals(activeSection))
                        <section class="sped-editor-panel" aria-labelledby="ed-accomm-title">
                            <div class="sped-editor-panel__head">
                                <div>
                                    <h2 class="sped-editor-panel__title" id="ed-accomm-title">Accommodations &amp; Testing</h2>
                                    <p class="sped-editor-panel__sub">Shared with classroom teachers (Tier 1) and optional host schools without disclosing diagnosis.</p>
                                </div>
                                <span class="b3c-chip b3c-num">${detailedAccommodations.size()} active</span>
                            </div>

                            <div class="sped-presets">
                                <p class="sped-presets__title">Quick-pick common accommodations</p>
                                <div class="sped-presets__list">
                                    @for (var preset : SpedLabels.accommodationPresets())
                                        <button type="button" class="sped-preset-btn"
                                                data-accomm-preset
                                                data-preset-category="${preset.category()}"
                                                data-preset-scope="${preset.scope()}"
                                                data-preset-description="${preset.description()}">
                                            + ${SpedLabels.accommodationCategory(preset.category())}: ${preset.description().length() > 46 ? preset.description().substring(0, 46) + "…" : preset.description()}
                                        </button>
                                    @endfor
                                </div>
                            </div>

                            <form method="post" action="${studioBase}/accommodations/add" class="sped-studio-fields" data-studio-form data-studio-ajax="true" data-accomm-add-form>
                                @template.layout.csrf()
                                <input type="hidden" name="mode" value="${modeValue}">
                                <div class="app-field">
                                    <label class="app-field__label" for="na-cat">Category</label>
                                    <select id="na-cat" class="app-field__select" name="category" required>
                                        <option value="instructional">Instructional</option>
                                        <option value="testing">Testing</option>
                                        <option value="behavioral">Behavioral</option>
                                        <option value="assistive_tech">Assistive Tech</option>
                                        <option value="environmental">Environmental</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="na-scope">Scope</label>
                                    <select id="na-scope" class="app-field__select" name="accommodationScope">
                                        <option value="classroom">Classroom</option>
                                        <option value="district_assessment">District assessment</option>
                                        <option value="state_assessment">State assessment</option>
                                        <option value="all">All settings</option>
                                    </select>
                                </div>
                                <div class="app-field sped-studio-fields__full">
                                    <label class="app-field__label" for="na-desc">Accommodation description</label>
                                    <input id="na-desc" class="app-field__input" type="text" name="description" maxlength="1000" required placeholder="Pick a preset above or type an accommodation…">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="na-freq">Frequency / condition (optional)</label>
                                    <input id="na-freq" class="app-field__input" type="text" name="frequencyOrCondition" maxlength="300" placeholder="All timed assessments, daily…">
                                </div>
                                <div class="app-field">
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" name="appliesToHostSchools" value="true" checked>
                                        <span>Share with host &amp; visiting schools</span>
                                    </label>
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" name="modification" value="true">
                                        <span>Curriculum modification</span>
                                    </label>
                                </div>
                                <div class="sped-studio-fields__full">
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add accommodation</button>
                                </div>
                            </form>

                            @if (!detailedAccommodations.isEmpty())
                                <div class="sped-item-stack">
                                    @for (var acc : detailedAccommodations)
                                        <article class="sped-item-card">
                                            <div class="sped-item-card__head">
                                                <div>
                                                    <h3 class="sped-item-card__title">${acc.description()}</h3>
                                                    <p class="sped-item-card__meta">
                                                        ${SpedLabels.accommodationCategory(acc.category())}
                                                        · ${SpedLabels.accommodationScope(acc.accommodationScope())}
                                                        · ${acc.appliesToHostSchools() ? "Shared with host schools" : "Home school only"}
                                                        @if (acc.modification()) · Modification@endif
                                                    </p>
                                                </div>
                                                <div class="sped-item-card__actions">
                                                    <form method="post" action="${studioBase}/accommodations/${acc.id()}/deactivate" class="sped-inline-form" data-studio-ajax="true">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="mode" value="${modeValue}">
                                                        <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "delete")Remove</button>
                                                    </form>
                                                </div>
                                            </div>
                                            <details class="b3c-details">
                                                <summary>Edit accommodation</summary>
                                                <div class="b3c-details__body">
                                                    <form method="post" action="${studioBase}/accommodations/${acc.id()}/update" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="mode" value="${modeValue}">
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="ac-cat-${acc.id()}">Category</label>
                                                            <select id="ac-cat-${acc.id()}" class="app-field__select" name="category">
                                                                <option value="instructional" selected="${"instructional".equalsIgnoreCase(acc.category())}">Instructional</option>
                                                                <option value="testing" selected="${"testing".equalsIgnoreCase(acc.category())}">Testing</option>
                                                                <option value="behavioral" selected="${"behavioral".equalsIgnoreCase(acc.category())}">Behavioral</option>
                                                                <option value="assistive_tech" selected="${"assistive_tech".equalsIgnoreCase(acc.category())}">Assistive Tech</option>
                                                                <option value="environmental" selected="${"environmental".equalsIgnoreCase(acc.category())}">Environmental</option>
                                                            </select>
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="ac-scope-${acc.id()}">Scope</label>
                                                            <select id="ac-scope-${acc.id()}" class="app-field__select" name="accommodationScope">
                                                                <option value="classroom" selected="${"classroom".equalsIgnoreCase(acc.accommodationScope())}">Classroom</option>
                                                                <option value="district_assessment" selected="${"district_assessment".equalsIgnoreCase(acc.accommodationScope())}">District assessment</option>
                                                                <option value="state_assessment" selected="${"state_assessment".equalsIgnoreCase(acc.accommodationScope())}">State assessment</option>
                                                                <option value="all" selected="${"all".equalsIgnoreCase(acc.accommodationScope())}">All settings</option>
                                                            </select>
                                                        </div>
                                                        <div class="app-field sped-studio-fields__full">
                                                            <label class="app-field__label" for="ac-desc-${acc.id()}">Description</label>
                                                            <input id="ac-desc-${acc.id()}" class="app-field__input" type="text" name="description" maxlength="1000" value="${acc.description()}" required>
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="ac-freq-${acc.id()}">Frequency / condition</label>
                                                            <input id="ac-freq-${acc.id()}" class="app-field__input" type="text" name="frequencyOrCondition" maxlength="300" value="${acc.frequencyOrCondition() != null ? acc.frequencyOrCondition() : ""}">
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-check">
                                                                <input class="app-check__input" type="checkbox" name="appliesToHostSchools" value="true" checked="${acc.appliesToHostSchools()}">
                                                                <span>Share with host schools</span>
                                                            </label>
                                                            <label class="app-check">
                                                                <input class="app-check__input" type="checkbox" name="modification" value="true" checked="${acc.modification()}">
                                                                <span>Curriculum modification</span>
                                                            </label>
                                                        </div>
                                                        <div class="sped-studio-fields__full">
                                                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save accommodation</button>
                                                        </div>
                                                    </form>
                                                </div>
                                            </details>
                                        </article>
                                    @endfor
                                </div>
                            @endif

                            <div class="sped-editor-footer">
                                <div class="sped-editor-footer__group">
                                    @if (prevSection != null)
                                        <a class="app-button app-button--standard" href="${studioBase}?section=${prevSection}${modeSuffix}" data-studio-nav-link>‹ Prev</a>
                                    @endif
                                </div>
                                <div class="sped-editor-footer__group">
                                    @if (nextSection != null)
                                        <a class="app-button app-button--standard" href="${studioBase}?section=${nextSection}${modeSuffix}" data-studio-nav-link>Next ›</a>
                                    @endif
                                </div>
                            </div>
                        </section>
                    @endif

                    @if ("services".equals(activeSection) && plan.isIep())
                        <section class="sped-editor-panel" aria-labelledby="ed-svc-title">
                            <div class="sped-editor-panel__head">
                                <div>
                                    <h2 class="sped-editor-panel__title" id="ed-svc-title">6. Related Services &amp; Service Minutes</h2>
                                    <p class="sped-editor-panel__sub">Prescribed special education programs and related service allocations.</p>
                                </div>
                            </div>

                            <div class="sped-services-summary">
                                <span>Total Prescribed Minutes</span>
                                <span class="b3c-num">${totalWeeklyMinutes.stripTrailingZeros().toPlainString()} min/week · ${totalMonthlyMinutes.stripTrailingZeros().toPlainString()} min/month (${activeServices.size()} active)</span>
                            </div>

                            @if (!activeServices.isEmpty())
                                <div class="sped-item-stack">
                                    @for (var svc : activeServices)
                                        <article class="sped-item-card">
                                            <div class="sped-item-card__head">
                                                <div>
                                                    <h3 class="sped-item-card__title">${svc.serviceType()} · <span class="b3c-num">${svc.minutesPerPeriod().stripTrailingZeros().toPlainString()}</span> min ${SpedLabels.serviceFrequency(svc.frequencyUnit())}</h3>
                                                    <p class="sped-item-card__meta">${svc.providerRole() != null ? svc.providerRole() : "Provider not specified"} · ${SpedLabels.serviceSetting(svc.setting())}</p>
                                                </div>
                                                <div class="sped-item-card__actions">
                                                    <form method="post" action="${studioBase}/services/${svc.id()}/deactivate" class="sped-inline-form" data-studio-ajax="true">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="mode" value="${modeValue}">
                                                        <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "delete")Remove</button>
                                                    </form>
                                                </div>
                                            </div>
                                            <details class="b3c-details">
                                                <summary>Edit service</summary>
                                                <div class="b3c-details__body">
                                                    <form method="post" action="${studioBase}/services/${svc.id()}/update" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="mode" value="${modeValue}">
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="sv-type-${svc.id()}">Service type</label>
                                                            <input id="sv-type-${svc.id()}" class="app-field__input" type="text" name="serviceType" maxlength="100" value="${svc.serviceType()}" required>
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="sv-role-${svc.id()}">Provider role</label>
                                                            <input id="sv-role-${svc.id()}" class="app-field__input" type="text" name="providerRole" maxlength="100" value="${svc.providerRole() != null ? svc.providerRole() : ""}">
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="sv-min-${svc.id()}">Minutes per period</label>
                                                            <input id="sv-min-${svc.id()}" class="app-field__input b3c-num" type="number" step="0.25" min="0" name="minutesPerPeriod" value="${svc.minutesPerPeriod().toPlainString()}" required>
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="sv-freq-${svc.id()}">Frequency</label>
                                                            <select id="sv-freq-${svc.id()}" class="app-field__select" name="frequencyUnit">
                                                                <option value="week" selected="${"week".equalsIgnoreCase(svc.frequencyUnit())}">Per week</option>
                                                                <option value="month" selected="${"month".equalsIgnoreCase(svc.frequencyUnit())}">Per month</option>
                                                                <option value="grading_period" selected="${"grading_period".equalsIgnoreCase(svc.frequencyUnit())}">Per grading period</option>
                                                            </select>
                                                        </div>
                                                        <div class="app-field sped-studio-fields__full">
                                                            <label class="app-field__label" for="sv-set-${svc.id()}">Setting</label>
                                                            <input id="sv-set-${svc.id()}" class="app-field__input" type="text" name="setting" maxlength="100" value="${svc.setting() != null ? svc.setting() : ""}">
                                                        </div>
                                                        <div class="sped-studio-fields__full">
                                                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save service</button>
                                                        </div>
                                                    </form>
                                                </div>
                                            </details>
                                        </article>
                                    @endfor
                                </div>
                            @endif

                            <details class="b3c-details" open="${activeServices.isEmpty()}">
                                <summary>+ Add related service</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="${studioBase}/services/add" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                        @template.layout.csrf()
                                        <input type="hidden" name="mode" value="${modeValue}">
                                        <div class="app-field">
                                            <label class="app-field__label" for="ns-type">Service type</label>
                                            <input id="ns-type" class="app-field__input" type="text" name="serviceType" maxlength="100" placeholder="Speech-Language Therapy, OT, Resource Room…" required>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ns-role">Provider role</label>
                                            <input id="ns-role" class="app-field__input" type="text" name="providerRole" maxlength="100" placeholder="SLP, OT, Special Ed Teacher">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ns-min">Minutes per period</label>
                                            <input id="ns-min" class="app-field__input b3c-num" type="number" step="0.25" min="0" name="minutesPerPeriod" required>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ns-freq">Frequency</label>
                                            <select id="ns-freq" class="app-field__select" name="frequencyUnit" required>
                                                <option value="week">Per week</option>
                                                <option value="month">Per month</option>
                                                <option value="grading_period">Per grading period</option>
                                            </select>
                                        </div>
                                        <div class="app-field sped-studio-fields__full">
                                            <label class="app-field__label" for="ns-set">Setting</label>
                                            <input id="ns-set" class="app-field__input" type="text" name="setting" maxlength="100" placeholder="Small group, Push-in, Resource room…">
                                        </div>
                                        <div class="sped-studio-fields__full">
                                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add service</button>
                                        </div>
                                    </form>
                                </div>
                            </details>

                            <div class="sped-editor-footer">
                                <div class="sped-editor-footer__group">
                                    @if (prevSection != null)
                                        <a class="app-button app-button--standard" href="${studioBase}?section=${prevSection}${modeSuffix}" data-studio-nav-link>‹ Prev</a>
                                    @endif
                                </div>
                                <div class="sped-editor-footer__group">
                                    @if (nextSection != null)
                                        <a class="app-button app-button--standard" href="${studioBase}?section=${nextSection}${modeSuffix}" data-studio-nav-link>Next ›</a>
                                    @endif
                                </div>
                            </div>
                        </section>
                    @endif

                    @if ("transition".equals(activeSection) && plan.isIep())
                        <section class="sped-editor-panel" aria-labelledby="ed-trans-title">
                            <div class="sped-editor-panel__head">
                                <div>
                                    <h2 class="sped-editor-panel__title" id="ed-trans-title">7. Transition &amp; Extended School Year (ESY)</h2>
                                    <p class="sped-editor-panel__sub">
                                        ESY determination, specialized transportation, and Secondary Transition
                                        @if (studentAge != null) (Student age ${studentAge}; statutory threshold ${transitionMinAge}+)@endif.
                                    </p>
                                </div>
                                @if (transitionRecommended)
                                    <span class="b3c-chip b3c-chip--warn">Transition active</span>
                                @endif
                            </div>
                            <form method="post" action="${studioBase}/sections" data-studio-form data-studio-ajax="true">
                                @template.layout.csrf()
                                <input type="hidden" name="section" value="transition">
                                <input type="hidden" name="mode" value="${modeValue}">
                                <input type="hidden" name="transitionFormPresent" value="1">
                                <input type="hidden" name="esyRequiredPresent" value="1">
                                <input type="hidden" name="specializedTransportationPresent" value="1">
                                <input type="hidden" name="transitionRequiredPresent" value="1">

                                <div class="sped-studio-fields">
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" name="esyRequired" value="true"
                                               checked="${planSections.esyRequired()}"
                                               data-iep-source="esyRequired" data-iep-true-text="Required" data-iep-false-text="Not required">
                                        <span>Extended School Year (ESY) required</span>
                                    </label>
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" name="specializedTransportationRequired" value="true"
                                               checked="${planSections.specializedTransportationRequired()}"
                                               data-iep-source="specializedTransport" data-iep-true-text="Required" data-iep-false-text="Standard transportation">
                                        <span>Specialized transportation required</span>
                                    </label>
                                    <div class="app-field sped-studio-fields__full">
                                        <label class="app-field__label" for="ed-esy-rat">ESY determination rationale</label>
                                        <textarea id="ed-esy-rat" class="app-field__input app-field__input--multiline" name="esyRationale" rows="2" maxlength="1000"
                                                  data-iep-source="esyRationale" data-iep-empty="Not specified">${planSections.esyRationale() != null ? planSections.esyRationale() : ""}</textarea>
                                    </div>
                                    <div class="sped-studio-fields__full">
                                        <label class="app-check">
                                            <input class="app-check__input" type="checkbox" name="transitionRequired" value="true"
                                                   checked="${planSections.transitionRequired() || transitionRecommended}">
                                            <span>Secondary Transition Plan active (Age ${transitionMinAge}+)</span>
                                        </label>
                                    </div>
                                    <div class="app-field sped-studio-fields__full">
                                        <label class="app-field__label" for="ed-tr-edu">Postsecondary education / training goal</label>
                                        <textarea id="ed-tr-edu" class="app-field__input app-field__input--multiline" name="postsecondaryEducationGoal" rows="2" maxlength="1000"
                                                  data-iep-source="postsecondaryEducationGoal" data-iep-empty="Not on file">${transitionPlan != null && transitionPlan.postsecondaryEducationGoal() != null ? transitionPlan.postsecondaryEducationGoal() : ""}</textarea>
                                    </div>
                                    <div class="app-field sped-studio-fields__full">
                                        <label class="app-field__label" for="ed-tr-emp">Postsecondary employment goal</label>
                                        <textarea id="ed-tr-emp" class="app-field__input app-field__input--multiline" name="postsecondaryEmploymentGoal" rows="2" maxlength="1000"
                                                  data-iep-source="postsecondaryEmploymentGoal" data-iep-empty="Not on file">${transitionPlan != null && transitionPlan.postsecondaryEmploymentGoal() != null ? transitionPlan.postsecondaryEmploymentGoal() : ""}</textarea>
                                    </div>
                                    <div class="app-field sped-studio-fields__full">
                                        <label class="app-field__label" for="ed-tr-liv">Independent living goal (as appropriate)</label>
                                        <textarea id="ed-tr-liv" class="app-field__input app-field__input--multiline" name="independentLivingGoal" rows="2" maxlength="1000"
                                                  data-iep-source="independentLivingGoal" data-iep-empty="Not on file">${transitionPlan != null && transitionPlan.independentLivingGoal() != null ? transitionPlan.independentLivingGoal() : ""}</textarea>
                                    </div>
                                    <div class="app-field sped-studio-fields__full">
                                        <label class="app-field__label" for="ed-tr-cos">Course of study summary</label>
                                        <textarea id="ed-tr-cos" class="app-field__input app-field__input--multiline" name="courseOfStudySummary" rows="2" maxlength="2000"
                                                  data-iep-source="courseOfStudySummary" data-iep-empty="Not on file">${transitionPlan != null && transitionPlan.courseOfStudySummary() != null ? transitionPlan.courseOfStudySummary() : ""}</textarea>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="ed-tr-assess">Transition assessments (one per line)</label>
                                        <textarea id="ed-tr-assess" class="app-field__input app-field__input--multiline" name="transitionAssessmentsText" rows="2">${transitionAssessJoined}</textarea>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="ed-tr-ag">Agency linkages (one per line)</label>
                                        <textarea id="ed-tr-ag" class="app-field__input app-field__input--multiline" name="agencyLinkagesText" rows="2">${agencyLinkagesJoined}</textarea>
                                    </div>
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" name="agencyInviteConsentObtained" value="true"
                                               checked="${transitionPlan != null && transitionPlan.agencyInviteConsentObtained()}">
                                        <span>Parent/student consent for agency invitation</span>
                                    </label>
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" name="transferOfRightsAge17Notified" value="true"
                                               checked="${transitionPlan != null && transitionPlan.transferOfRightsAge17Notified()}">
                                        <span>Age 17 Transfer of Rights notice provided</span>
                                    </label>
                                    <div class="app-field">
                                        <label class="app-field__label" for="ed-tor-17">Transfer of Rights notified date</label>
                                        <input id="ed-tor-17" class="app-field__input b3c-num" type="date" name="transferOfRightsNotifiedOn"
                                               value="${transitionPlan != null && transitionPlan.transferOfRightsNotifiedOn() != null ? transitionPlan.transferOfRightsNotifiedOn().toString() : (planSections.transferOfRightsNotifiedOn() != null ? planSections.transferOfRightsNotifiedOn().toString() : "")}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="ed-tor-18">Rights transferred at Age 18 date</label>
                                        <input id="ed-tor-18" class="app-field__input b3c-num" type="date" name="rightsTransferredAt18On"
                                               value="${transitionPlan != null && transitionPlan.rightsTransferredAt18On() != null ? transitionPlan.rightsTransferredAt18On().toString() : ""}">
                                    </div>
                                    <label class="app-check sped-studio-fields__full">
                                        <input class="app-check__input" type="checkbox" name="courtGuardianshipOnFile" value="true"
                                               checked="${transitionPlan != null && transitionPlan.courtGuardianshipOnFile()}">
                                        <span>Court guardianship documentation on file</span>
                                    </label>
                                </div>

                                <div class="sped-editor-footer">
                                    <div class="sped-editor-footer__group">
                                        @if (prevSection != null)
                                            <a class="app-button app-button--standard" href="${studioBase}?section=${prevSection}${modeSuffix}" data-studio-nav-link>‹ Prev</a>
                                        @endif
                                    </div>
                                    <div class="sped-editor-footer__group">
                                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save section</button>
                                        @if (nextSection != null)
                                            <a class="app-button app-button--standard" href="${studioBase}?section=${nextSection}${modeSuffix}" data-studio-nav-link>Next ›</a>
                                        @endif
                                    </div>
                                </div>
                            </form>
                        </section>
                    @endif

                    @if ("wrapup".equals(activeSection))
                        <section class="sped-editor-panel" aria-labelledby="ed-ready-title">
                            <div class="sped-editor-panel__head">
                                <div>
                                    <h2 class="sped-editor-panel__title" id="ed-ready-title">Compliance Readiness Checklist (Advisory)</h2>
                                    <p class="sped-editor-panel__sub">Review recommended items before activating the plan. Warnings are advisory and never lock your meeting draft.</p>
                                </div>
                            </div>
                            <ul class="sped-readiness-list">
                                @for (var item : readiness)
                                    <li class="sped-readiness-item ${item.complete() ? "sped-readiness-item--done" : "sped-readiness-item--missing"}">
                                        <span>
                                            <strong>${item.complete() ? "✓" : "!"} ${item.label()}</strong>
                                            <span class="sped-subline">${item.detail()}</span>
                                        </span>
                                        @if (!item.sectionKey().equals("wrapup"))
                                            <a class="sped-readiness-item__link" href="${studioBase}?section=${item.sectionKey()}${modeSuffix}" data-studio-nav-link>Jump to section ›</a>
                                        @endif
                                    </li>
                                @endfor
                            </ul>
                        </section>

                        <section class="sped-editor-panel" aria-labelledby="ed-team-title">
                            <div class="sped-editor-panel__head">
                                <div>
                                    <h2 class="sped-editor-panel__title" id="ed-team-title">${planBadge} Team Attendance</h2>
                                    <p class="sped-editor-panel__sub">Participants present at the meeting for the plan signature ledger.</p>
                                </div>
                                <span class="b3c-chip b3c-num">${workspace.teamMembers().size()}</span>
                            </div>

                            @if (!workspace.teamMembers().isEmpty())
                                <div class="sped-item-stack">
                                    @for (var member : workspace.teamMembers())
                                        <article class="sped-item-card">
                                            <div class="sped-item-card__head">
                                                <div>
                                                    <h3 class="sped-item-card__title">${member.memberName() != null ? member.memberName() : "Participant"}</h3>
                                                    <p class="sped-item-card__meta">${member.roleLabel()}@if (member.attendedOn() != null) · Attended <span class="b3c-num">${member.attendedOn().toString()}</span>@endif</p>
                                                </div>
                                                <form method="post" action="${studioBase}/team/${member.id()}/remove" class="sped-inline-form" data-studio-ajax="true">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="mode" value="${modeValue}">
                                                    <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "delete")Remove</button>
                                                </form>
                                            </div>
                                            <details class="b3c-details">
                                                <summary>Edit team member</summary>
                                                <div class="b3c-details__body">
                                                    <form method="post" action="${studioBase}/team/${member.id()}/update" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="mode" value="${modeValue}">
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="tm-user-${member.id()}">Staff member (optional)</label>
                                                            <select id="tm-user-${member.id()}" class="app-field__select" name="userId">
                                                                <option value="">External participant</option>
                                                                @for (var staff : workspace.staffOptions())
                                                                    <option value="${staff.userId()}" selected="${member.userId() != null && member.userId().longValue() == staff.userId()}">${staff.displayName()}</option>
                                                                @endfor
                                                            </select>
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="tm-ext-${member.id()}">External / parent name</label>
                                                            <input id="tm-ext-${member.id()}" class="app-field__input" type="text" name="externalName" maxlength="200" value="${member.userId() == null && member.memberName() != null ? member.memberName() : ""}">
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="tm-role-${member.id()}">Role</label>
                                                            <input id="tm-role-${member.id()}" class="app-field__input" type="text" name="roleLabel" maxlength="100" value="${member.roleLabel()}" required>
                                                        </div>
                                                        <div class="app-field">
                                                            <label class="app-field__label" for="tm-date-${member.id()}">Attended on</label>
                                                            <input id="tm-date-${member.id()}" class="app-field__input b3c-num" type="date" name="attendedOn" value="${member.attendedOn() != null ? member.attendedOn().toString() : ""}">
                                                        </div>
                                                        <div class="sped-studio-fields__full">
                                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "save")Update member</button>
                                                        </div>
                                                    </form>
                                                </div>
                                            </details>
                                        </article>
                                    @endfor
                                </div>
                            @endif

                            <details class="b3c-details" open="${workspace.teamMembers().isEmpty()}">
                                <summary>+ Add team member</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="${studioBase}/team/add" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                        @template.layout.csrf()
                                        <input type="hidden" name="mode" value="${modeValue}">
                                        <div class="app-field">
                                            <label class="app-field__label" for="ntm-user">Staff member (optional)</label>
                                            <select id="ntm-user" class="app-field__select" name="userId">
                                                <option value="">External participant (enter name)</option>
                                                @for (var staff : workspace.staffOptions())
                                                    <option value="${staff.userId()}">${staff.displayName()}</option>
                                                @endfor
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ntm-ext">External / parent name</label>
                                            <input id="ntm-ext" class="app-field__input" type="text" name="externalName" maxlength="200" placeholder="Parent / Guardian or Outside Specialist">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ntm-role">Role</label>
                                            <input id="ntm-role" class="app-field__input" type="text" name="roleLabel" maxlength="100" placeholder="Parent/Guardian, General Ed Teacher, LEA Rep…" required>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ntm-date">Attended on</label>
                                            <input id="ntm-date" class="app-field__input b3c-num" type="date" name="attendedOn">
                                        </div>
                                        <div class="sped-studio-fields__full">
                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add")Add team member</button>
                                        </div>
                                    </form>
                                </div>
                            </details>
                        </section>

                        <section class="sped-editor-panel" aria-labelledby="ed-pwn-title">
                            <div class="sped-editor-panel__head">
                                <div>
                                    <h2 class="sped-editor-panel__title" id="ed-pwn-title">Prior Written Notice (PWN), Meetings &amp; Consent</h2>
                                    <p class="sped-editor-panel__sub">7-element IDEA/504 notices, scheduled meetings, procedural safeguards, and consent signatures.</p>
                                </div>
                            </div>

                            @if (!pwns.isEmpty())
                                <div class="sped-item-stack">
                                    @for (var pwn : pwns)
                                        <article class="sped-item-card">
                                            <div class="sped-item-card__head">
                                                <div>
                                                    <h3 class="sped-item-card__title">PWN-${pwn.id()} · ${SpedLabels.pwnCategory(pwn.noticeActionCategory())} (${SpedLabels.languageLabel(pwn.languageCode())})</h3>
                                                    <p class="sped-item-card__meta" data-pii-blur>${pwn.actionProposedOrRefused()}</p>
                                                </div>
                                                <div class="sped-item-card__actions">
                                                    <span class="b3c-chip ${pwn.isFinalized() ? "b3c-chip--ok" : "b3c-chip--warn"}">${pwn.isFinalized() ? "Finalized" : "Draft"}</span>
                                                    @if (!pwn.isFinalized() && canManageNotices)
                                                        <form method="post" action="/students/${student.id()}/sped/pwn/${pwn.id()}/finalize" class="sped-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="supportPlanId" value="${plan.id()}">
                                                            <input type="hidden" name="returnTo" value="studio">
                                                            <input type="hidden" name="section" value="wrapup">
                                                            <input type="hidden" name="mode" value="${modeValue}">
                                                            <input type="hidden" name="deliveryMethod" value="portal">
                                                            <input type="hidden" name="deliverToPortal" value="true">
                                                            <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "lock")Finalize</button>
                                                        </form>
                                                    @endif
                                                    @if ("en".equalsIgnoreCase(pwn.languageCode()) || "es".equalsIgnoreCase(pwn.languageCode()))
                                                        <a class="app-button app-button--text" href="/students/${student.id()}/sped/pwn/${pwn.id()}/pdf">PDF</a>
                                                    @else
                                                        <a class="app-button app-button--text" href="/students/${student.id()}/sped/pwn/${pwn.id()}/print">Print</a>
                                                    @endif
                                                </div>
                                            </div>
                                        </article>
                                    @endfor
                                </div>
                            @endif

                            @if (canManageNotices)
                                <details class="b3c-details">
                                    <summary>+ Draft 7-element Prior Written Notice</summary>
                                    <div class="b3c-details__body">
                                        <form method="post" action="/students/${student.id()}/sped/pwn" class="sped-studio-fields">
                                            @template.layout.csrf()
                                            <input type="hidden" name="supportPlanId" value="${plan.id()}">
                                            <input type="hidden" name="returnTo" value="studio">
                                            <input type="hidden" name="section" value="wrapup">
                                            <input type="hidden" name="mode" value="${modeValue}">
                                            <div class="app-field">
                                                <label class="app-field__label" for="st-pwn-cat">Notice action category</label>
                                                <select id="st-pwn-cat" class="app-field__select" name="noticeActionCategory" required>
                                                    @if (plan.isIep())
                                                        <option value="annual_iep_revision">Annual IEP revision</option>
                                                        <option value="initial_iep_offer">Initial IEP offer (FAPE)</option>
                                                        <option value="placement_change">Placement / LRE change</option>
                                                        <option value="reevaluation">Re-evaluation</option>
                                                        <option value="exit_graduation">Exit / graduation</option>
                                                    @else
                                                        <option value="section_504_notice">Section 504 notice</option>
                                                    @endif
                                                </select>
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="st-pwn-lang">Language</label>
                                                <select id="st-pwn-lang" class="app-field__select" name="languageCode">
                                                    <option value="en">English (PDF + Print)</option>
                                                    <option value="es">Spanish (PDF + Print)</option>
                                                    <option value="ar">Arabic (RTL Print)</option>
                                                    <option value="bn">Bengali (UTF-8 Print)</option>
                                                </select>
                                            </div>
                                            <div class="app-field sped-studio-fields__full">
                                                <label class="app-field__label" for="st-pwn-1">1. Action proposed or refused</label>
                                                <textarea id="st-pwn-1" class="app-field__input app-field__input--multiline" name="actionProposedOrRefused" rows="2" required></textarea>
                                                <button type="button" class="app-button app-button--text"
                                                        data-pwn-prefill
                                                        data-pwn-prefill-target="st-pwn-1"
                                                        data-pwn-prefill-text="${pwnAutoSummary}">Prefill from current plan summary</button>
                                            </div>
                                            <div class="app-field sped-studio-fields__full">
                                                <label class="app-field__label" for="st-pwn-2">2. Explanation why</label>
                                                <textarea id="st-pwn-2" class="app-field__input app-field__input--multiline" name="explanationWhy" rows="2" required></textarea>
                                            </div>
                                            <div class="app-field sped-studio-fields__full">
                                                <label class="app-field__label" for="st-pwn-3">3. Evaluation procedures, tests, or records used</label>
                                                <textarea id="st-pwn-3" class="app-field__input app-field__input--multiline" name="evaluationBasis" rows="2" required></textarea>
                                            </div>
                                            <div class="app-field sped-studio-fields__full">
                                                <label class="app-field__label" for="st-pwn-4">4. Other options considered and rejected</label>
                                                <textarea id="st-pwn-4" class="app-field__input app-field__input--multiline" name="otherOptionsConsidered" rows="2" required></textarea>
                                            </div>
                                            <div class="app-field sped-studio-fields__full">
                                                <label class="app-field__label" for="st-pwn-5">5. Other relevant factors</label>
                                                <textarea id="st-pwn-5" class="app-field__input app-field__input--multiline" name="otherRelevantFactors" rows="2"></textarea>
                                            </div>
                                            <div class="app-field sped-studio-fields__full">
                                                <label class="app-field__label" for="st-pwn-6">6. Procedural safeguards statement</label>
                                                <textarea id="st-pwn-6" class="app-field__input app-field__input--multiline" name="safeguardsStatement" rows="2" required>Parents of a child with a disability have protection under IDEA procedural safeguards.</textarea>
                                            </div>
                                            <div class="app-field sped-studio-fields__full">
                                                <label class="app-field__label" for="st-pwn-7">7. Sources for parents to contact for assistance</label>
                                                <textarea id="st-pwn-7" class="app-field__input app-field__input--multiline" name="parentAssistanceContacts" rows="2" required>District Special Education Desk and Michigan Alliance for Families.</textarea>
                                            </div>
                                            <div class="sped-studio-fields__full">
                                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "edit_note")Save PWN draft</button>
                                            </div>
                                        </form>
                                    </div>
                                </details>

                                <details class="b3c-details">
                                    <summary>+ Schedule meeting · Log safeguards · Record wet-ink consent</summary>
                                    <div class="b3c-details__body">
                                        <div class="sped-item-stack">
                                            <form method="post" action="/students/${student.id()}/sped/meetings" class="sped-studio-fields">
                                                @template.layout.csrf()
                                                <input type="hidden" name="supportPlanId" value="${plan.id()}">
                                                <input type="hidden" name="returnTo" value="studio">
                                                <input type="hidden" name="section" value="wrapup">
                                                <input type="hidden" name="mode" value="${modeValue}">
                                                <div class="app-field">
                                                    <label class="app-field__label" for="st-mtg-type">Meeting type</label>
                                                    <select id="st-mtg-type" class="app-field__select" name="meetingType" required>
                                                        <option value="annual_iep">Annual IEP review</option>
                                                        <option value="initial_iep">Initial IEP meeting</option>
                                                        <option value="iep_amendment">IEP amendment</option>
                                                        <option value="section_504_initial">Initial Section 504 meeting</option>
                                                        <option value="section_504_review">Section 504 review</option>
                                                    </select>
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="st-mtg-start">Scheduled start (UTC)</label>
                                                    <input id="st-mtg-start" class="app-field__input" type="datetime-local" name="scheduledStartUtc" required>
                                                </div>
                                                <div class="app-field sped-studio-fields__full">
                                                    <label class="app-field__label" for="st-mtg-loc">Location or video link</label>
                                                    <input id="st-mtg-loc" class="app-field__input" type="text" name="locationOrMode" maxlength="200" required>
                                                </div>
                                                <div class="sped-studio-fields__full">
                                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "calendar_month")Schedule meeting</button>
                                                </div>
                                            </form>

                                            <form method="post" action="/students/${student.id()}/sped/safeguards" class="sped-studio-fields">
                                                @template.layout.csrf()
                                                <input type="hidden" name="supportPlanId" value="${plan.id()}">
                                                <input type="hidden" name="returnTo" value="studio">
                                                <input type="hidden" name="section" value="wrapup">
                                                <input type="hidden" name="mode" value="${modeValue}">
                                                <div class="app-field">
                                                    <label class="app-field__label" for="st-sg-trig">Safeguards trigger</label>
                                                    <select id="st-sg-trig" class="app-field__select" name="triggerEvent" required>
                                                        <option value="annual_notice">Annual notice</option>
                                                        <option value="initial_referral">Initial referral</option>
                                                        <option value="transfer_of_rights">Transfer of rights</option>
                                                        <option value="parent_request">Parent request</option>
                                                    </select>
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="st-sg-meth">Delivery method</label>
                                                    <select id="st-sg-meth" class="app-field__select" name="deliveryMethod" required>
                                                        <option value="in_person_meeting">In-person meeting</option>
                                                        <option value="portal">Family portal</option>
                                                        <option value="postal_mail">Postal mail</option>
                                                        <option value="email">Email</option>
                                                    </select>
                                                </div>
                                                <div class="sped-studio-fields__full">
                                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "assignment_turned_in")Log procedural safeguards</button>
                                                </div>
                                            </form>

                                            <form method="post" action="/students/${student.id()}/sped/consents/wet-ink" class="sped-studio-fields">
                                                @template.layout.csrf()
                                                <input type="hidden" name="supportPlanId" value="${plan.id()}">
                                                <input type="hidden" name="returnTo" value="studio">
                                                <input type="hidden" name="section" value="wrapup">
                                                <input type="hidden" name="mode" value="${modeValue}">
                                                <div class="app-field">
                                                    <label class="app-field__label" for="st-wi-purp">Consent purpose</label>
                                                    <select id="st-wi-purp" class="app-field__select" name="consentPurpose" required>
                                                        <option value="initial_iep_services">Initial IEP services</option>
                                                        <option value="annual_iep_ack">Annual IEP acknowledgment</option>
                                                        <option value="section_504_plan">Section 504 plan</option>
                                                    </select>
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="st-wi-dec">Decision</label>
                                                    <select id="st-wi-dec" class="app-field__select" name="decision" required>
                                                        <option value="consented">Consented</option>
                                                        <option value="partial_consent">Partial consent</option>
                                                        <option value="declined">Declined</option>
                                                        <option value="acknowledged">Acknowledged</option>
                                                    </select>
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="st-wi-role">Signer role</label>
                                                    <select id="st-wi-role" class="app-field__select" name="signerRole" required>
                                                        <option value="guardian">Guardian</option>
                                                        <option value="adult_student">Adult student (18+)</option>
                                                        <option value="surrogate_parent">Surrogate parent</option>
                                                        <option value="court_guardian">Court guardian</option>
                                                    </select>
                                                </div>
                                                <div class="app-field">
                                                    <label class="app-field__label" for="st-wi-name">Signer full legal name</label>
                                                    <input id="st-wi-name" class="app-field__input" type="text" name="typedSignatureName" maxlength="200" required>
                                                </div>
                                                <div class="app-field sped-studio-fields__full">
                                                    <label class="app-field__label" for="st-wi-doc">Attestation text</label>
                                                    <textarea id="st-wi-doc" class="app-field__input app-field__input--multiline" name="documentText" rows="2" required>Signed written consent received on paper form.</textarea>
                                                </div>
                                                <div class="sped-studio-fields__full">
                                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "verified")Record wet-ink consent</button>
                                                </div>
                                            </form>
                                        </div>
                                    </div>
                                </details>
                            @endif

                            @if (!meetings.isEmpty() || !safeguards.isEmpty() || !consents.isEmpty())
                                <div class="sped-item-stack">
                                    @if (!meetings.isEmpty())
                                        <p class="tier-label">Scheduled meetings (${meetings.size()})</p>
                                        <ul class="sped-ctx-list">
                                            @for (var mtg : meetings)
                                                <li><strong>${SpedLabels.meetingType(mtg.meetingType())}</strong> · <span class="b3c-num">${SpedWeb.formatUtcTimestamp(mtg.scheduledStartUtc())}</span> · ${mtg.locationOrMode()}</li>
                                            @endfor
                                        </ul>
                                    @endif
                                    @if (!safeguards.isEmpty())
                                        <p class="tier-label">Procedural safeguards delivered (${safeguards.size()})</p>
                                        <ul class="sped-ctx-list">
                                            @for (var sg : safeguards)
                                                <li><strong>${SpedLabels.safeguardTrigger(sg.triggerEvent())}</strong> · ${SpedLabels.deliveryMethod(sg.deliveryMethod())} (${SpedLabels.languageLabel(sg.languageCode())}) · <span class="b3c-num">${sg.deliveredOn() != null ? sg.deliveredOn().toString() : "—"}</span></li>
                                            @endfor
                                        </ul>
                                    @endif
                                    @if (!consents.isEmpty())
                                        <p class="tier-label">Consent signatures (${consents.size()})</p>
                                        <ul class="sped-ctx-list">
                                            @for (var c : consents)
                                                <li><strong>${SpedLabels.consentPurpose(c.consentPurpose())}</strong> — ${SpedLabels.consentDecision(c.decision())} · <span data-pii-blur>${c.typedSignatureName() != null ? c.typedSignatureName() : "Recorded"}</span> (${SpedLabels.deliveryMethod(c.captureChannel())})</li>
                                            @endfor
                                        </ul>
                                    @endif
                                </div>
                            @endif

                            <div class="sped-editor-footer">
                                <div class="sped-editor-footer__group">
                                    @if (prevSection != null)
                                        <a class="app-button app-button--standard" href="${studioBase}?section=${prevSection}${modeSuffix}" data-studio-nav-link>‹ Prev</a>
                                    @endif
                                </div>
                                <a class="app-button app-button--main" href="/students/${student.id()}/sped/plans/${plan.id()}/pdf">
                                    @template.layout.icon(name = "download")Download ${planBadge} PDF Packet
                                </a>
                            </div>
                        </section>
                    @endif
                </div>

                <aside class="sped-studio-right" aria-label="Live plan preview and student context">
                    <div class="sped-right-tabs" role="tablist" aria-label="Right pane view">
                        <button type="button" class="sped-right-tab" role="tab" aria-selected="true" data-studio-right-tab="doc">
                            @template.layout.icon(name = "description")<span>Live ${planBadge} Document</span>
                        </button>
                        <button type="button" class="sped-right-tab" role="tab" aria-selected="false" data-studio-right-tab="context">
                            @template.layout.icon(name = "fact_check")<span>Student Context (${contextCount})</span>
                        </button>
                    </div>

                    <div class="sped-right-body">
                        <div class="sped-doc" data-studio-right-panel="doc">
                            <div class="sped-doc__header">
                                <p class="sped-doc__district">${districtName} · ${student.schoolName()}</p>
                                <h2 class="sped-doc__title">${plan.isIep() ? "Individualized Education Program (IEP)" : "Section 504 Accommodation Plan"}</h2>
                                <dl class="sped-doc__grid">
                                    <div>
                                        <dt>Student</dt>
                                        <dd data-pii-blur>${student.displayName()}</dd>
                                    </div>
                                    <div>
                                        <dt>SIS ID / Grade</dt>
                                        <dd class="b3c-num"><span data-pii-blur>${student.sisId()}</span> · Gr ${student.gradeLevel() != null ? student.gradeLevel() : "—"}</dd>
                                    </div>
                                    <div>
                                        <dt>Plan status</dt>
                                        <dd>${SpedLabels.planStatus(plan.status())}</dd>
                                    </div>
                                    <div>
                                        <dt>Case manager</dt>
                                        <dd data-iep-bind="caseManagerName">${plan.caseManagerName() != null ? plan.caseManagerName() : "Unassigned"}</dd>
                                    </div>
                                    <div>
                                        <dt>Effective / Annual review</dt>
                                        <dd class="b3c-num">
                                            <span data-iep-bind="effectiveOn">${plan.effectiveOn() != null ? plan.effectiveOn().toString() : "Not on file"}</span>
                                            · Review <span data-iep-bind="annualReviewDueOn">${plan.annualReviewDueOn() != null ? plan.annualReviewDueOn().toString() : "Not on file"}</span>
                                        </dd>
                                    </div>
                                    <div>
                                        <dt>Re-evaluation due</dt>
                                        <dd class="b3c-num" data-iep-bind="reevalDueOn">${plan.reevalDueOn() != null ? plan.reevalDueOn().toString() : "Not on file"}</dd>
                                    </div>
                                </dl>
                            </div>

                            <section class="sped-doc-sec${"eligibility".equals(activeSection) ? " sped-doc-sec--active" : ""}" data-doc-section="eligibility">
                                <div class="sped-doc-sec__head">
                                    <a class="sped-doc-sec__jump" href="${studioBase}?section=eligibility${modeSuffix}" data-studio-nav-link>
                                        ${plan.isIep() ? "1. Eligibility & Placement (LRE)" : "1. Section 504 Major Life Activities"}
                                    </a>
                                </div>
                                @if (plan.isIep())
                                    <dl class="sped-doc__grid">
                                        <div>
                                            <dt>Primary disability</dt>
                                            <dd data-pii-blur data-iep-bind="primaryDisability">${primaryDisDisplay}</dd>
                                        </div>
                                        <div>
                                            <dt>Secondary disabilities</dt>
                                            <dd data-pii-blur data-iep-bind="secondaryDisabilities">${secondaryDisDisplay}</dd>
                                        </div>
                                        <div>
                                            <dt>LRE setting</dt>
                                            <dd data-pii-blur data-iep-bind="lreSetting">${lreDisplay}</dd>
                                        </div>
                                        <div>
                                            <dt>General education %</dt>
                                            <dd class="b3c-num" data-iep-bind="lreGenEdPct">${planSections.lreGenEdPct() != null ? planSections.lreGenEdPct().toPlainString() + "%" : "—"}</dd>
                                        </div>
                                    </dl>
                                @else
                                    <p class="sped-doc-sec__text" data-pii-blur data-iep-bind="majorLifeActivities">
                                        ${majorLifeActivities.isEmpty() ? "None specified" : String.join(", ", majorLifeActivities)}
                                    </p>
                                @endif
                            </section>

                            <section class="sped-doc-sec${"plaafp".equals(activeSection) ? " sped-doc-sec--active" : ""}" data-doc-section="plaafp">
                                <div class="sped-doc-sec__head">
                                    <a class="sped-doc-sec__jump" href="${studioBase}?section=plaafp${modeSuffix}" data-studio-nav-link>2. Present Levels (PLAAFP)</a>
                                </div>
                                <div class="sped-doc-sec__block">
                                    <span class="sped-doc-sec__label">Academic Achievement</span>
                                    <p class="sped-doc-sec__text" data-pii-blur data-iep-bind="plaafpAcademic">${planSections.plaafpAcademic() != null ? planSections.plaafpAcademic() : "Not on file"}</p>
                                </div>
                                <div class="sped-doc-sec__block">
                                    <span class="sped-doc-sec__label">Functional Performance</span>
                                    <p class="sped-doc-sec__text" data-pii-blur data-iep-bind="plaafpFunctional">${planSections.plaafpFunctional() != null ? planSections.plaafpFunctional() : "Not on file"}</p>
                                </div>
                                <div class="sped-doc-sec__block">
                                    <span class="sped-doc-sec__label">Student Strengths</span>
                                    <p class="sped-doc-sec__text" data-pii-blur data-iep-bind="plaafpStudentStrengths">${planSections.plaafpStudentStrengths() != null ? planSections.plaafpStudentStrengths() : "Not on file"}</p>
                                </div>
                                <div class="sped-doc-sec__block">
                                    <span class="sped-doc-sec__label">Parent / Guardian Input</span>
                                    <p class="sped-doc-sec__text" data-pii-blur data-iep-bind="plaafpParentInput">${planSections.plaafpParentInput() != null ? planSections.plaafpParentInput() : "Not on file"}</p>
                                </div>
                            </section>

                            @if (plan.isIep())
                                <section class="sped-doc-sec${"factors".equals(activeSection) ? " sped-doc-sec--active" : ""}" data-doc-section="factors">
                                    <div class="sped-doc-sec__head">
                                        <a class="sped-doc-sec__jump" href="${studioBase}?section=factors${modeSuffix}" data-studio-nav-link>3. Special Factors, Assessment &amp; Supplementary Aids</a>
                                    </div>
                                    <div class="sped-doc-sec__block">
                                        <span class="sped-doc-sec__label">IDEA Special Factors</span>
                                        <p class="sped-doc-sec__text" data-iep-bind="specialFactorsSummary">${specialFactorsSummaryText}</p>
                                    </div>
                                    <div class="sped-doc-sec__block">
                                        <span class="sped-doc-sec__label">State Assessment Pathway</span>
                                        <p class="sped-doc-sec__text" data-iep-bind="stateAssessmentPathway">${SpedLabels.stateAssessmentPathway(planSections.stateAssessmentPathway())}</p>
                                    </div>
                                    <div class="sped-doc-sec__block">
                                        <span class="sped-doc-sec__label">Supplementary Aids &amp; Services</span>
                                        <p class="sped-doc-sec__text" data-iep-bind="supplementaryAids">${supplementaryAids.isEmpty() ? "None specified" : String.join("\n", supplementaryAids)}</p>
                                    </div>
                                </section>

                                <section class="sped-doc-sec${"goals".equals(activeSection) ? " sped-doc-sec--active" : ""}" data-doc-section="goals">
                                    <div class="sped-doc-sec__head">
                                        <a class="sped-doc-sec__jump" href="${studioBase}?section=goals${modeSuffix}" data-studio-nav-link>4. Measurable Annual Goals (${detailedGoals.size()})</a>
                                    </div>
                                    @if (detailedGoals.isEmpty())
                                        <p class="sped-doc-sec__empty">No active annual goals recorded yet.</p>
                                    @else
                                        @for (var g : detailedGoals)
                                            !{final List<PlanGoalBenchmark> docBenches = goalBenchmarks.getOrDefault(g.id(), List.of());}
                                            <div class="sped-doc-sec__block">
                                                <span class="sped-doc-sec__label">${g.domain()} · ${SpedLabels.goalProgressStatus(g.progressStatus())}@if (g.targetDate() != null) · Target ${g.targetDate().toString()}@endif</span>
                                                <p class="sped-doc-sec__text" data-pii-blur>${g.goalText()}</p>
                                                @if (!docBenches.isEmpty())
                                                    <ul class="sped-doc-list">
                                                        @for (var b : docBenches)
                                                            <li data-pii-blur><strong>#${b.sequenceNumber()}</strong> ${b.benchmarkText()} (${SpedLabels.benchmarkStatus(b.status())})</li>
                                                        @endfor
                                                    </ul>
                                                @endif
                                            </div>
                                        @endfor
                                    @endif
                                </section>
                            @endif

                            <section class="sped-doc-sec${"accommodations".equals(activeSection) ? " sped-doc-sec--active" : ""}" data-doc-section="accommodations">
                                <div class="sped-doc-sec__head">
                                    <a class="sped-doc-sec__jump" href="${studioBase}?section=accommodations${modeSuffix}" data-studio-nav-link>Accommodations &amp; Testing (${detailedAccommodations.size()})</a>
                                </div>
                                @if (detailedAccommodations.isEmpty())
                                    <p class="sped-doc-sec__empty">No active accommodations recorded yet.</p>
                                @else
                                    <ul class="sped-doc-list">
                                        @for (var acc : detailedAccommodations)
                                            <li><strong>${SpedLabels.accommodationCategory(acc.category())}</strong> (${SpedLabels.accommodationScope(acc.accommodationScope())}): ${acc.description()}</li>
                                        @endfor
                                    </ul>
                                @endif
                            </section>

                            @if (plan.isIep())
                                <section class="sped-doc-sec${"services".equals(activeSection) ? " sped-doc-sec--active" : ""}" data-doc-section="services">
                                    <div class="sped-doc-sec__head">
                                        <a class="sped-doc-sec__jump" href="${studioBase}?section=services${modeSuffix}" data-studio-nav-link>6. Related Services (${activeServices.size()})</a>
                                    </div>
                                    @if (activeServices.isEmpty())
                                        <p class="sped-doc-sec__empty">No related services prescribed yet.</p>
                                    @else
                                        <table class="sped-doc-table">
                                            <caption class="b3c-sr-only">Prescribed related services</caption>
                                            <thead>
                                                <tr>
                                                    <th scope="col">Service</th>
                                                    <th scope="col">Minutes</th>
                                                    <th scope="col">Provider / Setting</th>
                                                </tr>
                                            </thead>
                                            <tbody>
                                                @for (var svc : activeServices)
                                                    <tr>
                                                        <td>${svc.serviceType()}</td>
                                                        <td class="b3c-num">${svc.minutesPerPeriod().stripTrailingZeros().toPlainString()} min ${SpedLabels.serviceFrequency(svc.frequencyUnit())}</td>
                                                        <td>${svc.providerRole() != null ? svc.providerRole() : "—"} · ${SpedLabels.serviceSetting(svc.setting())}</td>
                                                    </tr>
                                                @endfor
                                            </tbody>
                                        </table>
                                    @endif
                                </section>

                                <section class="sped-doc-sec${"transition".equals(activeSection) ? " sped-doc-sec--active" : ""}" data-doc-section="transition">
                                    <div class="sped-doc-sec__head">
                                        <a class="sped-doc-sec__jump" href="${studioBase}?section=transition${modeSuffix}" data-studio-nav-link>7. Transition &amp; ESY</a>
                                    </div>
                                    <dl class="sped-doc__grid">
                                        <div>
                                            <dt>Extended School Year</dt>
                                            <dd data-iep-bind="esyRequired">${planSections.esyRequired() ? "Required" : "Not required"}</dd>
                                        </div>
                                        <div>
                                            <dt>Transportation</dt>
                                            <dd data-iep-bind="specializedTransport">${planSections.specializedTransportationRequired() ? "Required" : "Standard transportation"}</dd>
                                        </div>
                                    </dl>
                                    <div class="sped-doc-sec__block">
                                        <span class="sped-doc-sec__label">ESY Rationale</span>
                                        <p class="sped-doc-sec__text" data-pii-blur data-iep-bind="esyRationale">${planSections.esyRationale() != null ? planSections.esyRationale() : "Not specified"}</p>
                                    </div>
                                    @if (transitionPlan != null || transitionRecommended)
                                        <div class="sped-doc-sec__block">
                                            <span class="sped-doc-sec__label">Postsecondary Education Goal</span>
                                            <p class="sped-doc-sec__text" data-pii-blur data-iep-bind="postsecondaryEducationGoal">${transitionPlan != null && transitionPlan.postsecondaryEducationGoal() != null ? transitionPlan.postsecondaryEducationGoal() : "Not on file"}</p>
                                        </div>
                                        <div class="sped-doc-sec__block">
                                            <span class="sped-doc-sec__label">Postsecondary Employment Goal</span>
                                            <p class="sped-doc-sec__text" data-pii-blur data-iep-bind="postsecondaryEmploymentGoal">${transitionPlan != null && transitionPlan.postsecondaryEmploymentGoal() != null ? transitionPlan.postsecondaryEmploymentGoal() : "Not on file"}</p>
                                        </div>
                                        <div class="sped-doc-sec__block">
                                            <span class="sped-doc-sec__label">Course of Study</span>
                                            <p class="sped-doc-sec__text" data-pii-blur data-iep-bind="courseOfStudySummary">${transitionPlan != null && transitionPlan.courseOfStudySummary() != null ? transitionPlan.courseOfStudySummary() : "Not on file"}</p>
                                        </div>
                                    @endif
                                </section>
                            @endif

                            <section class="sped-doc-sec${"wrapup".equals(activeSection) ? " sped-doc-sec--active" : ""}" data-doc-section="wrapup">
                                <div class="sped-doc-sec__head">
                                    <a class="sped-doc-sec__jump" href="${studioBase}?section=wrapup${modeSuffix}" data-studio-nav-link>Team Attendance &amp; Signatures (${workspace.teamMembers().size()})</a>
                                </div>
                                @if (workspace.teamMembers().isEmpty())
                                    <p class="sped-doc-sec__empty">No team participants recorded yet.</p>
                                @else
                                    <ul class="sped-doc-list">
                                        @for (var member : workspace.teamMembers())
                                            <li><strong>${member.memberName() != null ? member.memberName() : "Participant"}</strong> — ${member.roleLabel()}@if (member.attendedOn() != null) (<span class="b3c-num">${member.attendedOn().toString()}</span>)@endif</li>
                                        @endfor
                                    </ul>
                                @endif
                            </section>
                        </div>

                        <div class="sped-ctx" data-studio-right-panel="context" hidden>
                            <p class="sped-ctx-group-title">Parent-Safe Student Context</p>

                            <section class="sped-ctx-card" aria-labelledby="ctx-evals-title">
                                <div class="sped-ctx-card__head">
                                    <h3 class="sped-ctx-card__title" id="ctx-evals-title">Evaluations (REED / MET)</h3>
                                    <span class="b3c-chip b3c-num">${studentContext.evaluations().size()}</span>
                                </div>
                                @if (studentContext.evaluations().isEmpty())
                                    <p class="tier-empty">No recent evaluations on file.</p>
                                @else
                                    <ul class="sped-ctx-list">
                                        @for (var ev : studentContext.evaluations())
                                            <li>
                                                <strong>${SpedLabels.evaluationType(ev.evaluationType())}</strong> · ${SpedLabels.evaluationStatus(ev.status())}
                                                <span class="sped-subline">Outcome: ${SpedLabels.evaluationOutcome(ev.eligibilityOutcome())}@if (ev.effectiveDueOn() != null) · Due <span class="b3c-num">${ev.effectiveDueOn().toString()}</span>@endif</span>
                                            </li>
                                        @endfor
                                    </ul>
                                @endif
                            </section>

                            <section class="sped-ctx-card" aria-labelledby="ctx-acad-title">
                                <div class="sped-ctx-card__head">
                                    <h3 class="sped-ctx-card__title" id="ctx-acad-title">Academic Schedule &amp; Attendance</h3>
                                </div>
                                @if (studentContext.attendance() != null && studentContext.attendance().totalDays() > 0)
                                    <p class="sped-item-card__meta">
                                        Attendance: <strong class="b3c-num">${studentContext.attendance().presentDays()}</strong> present ·
                                        <strong class="b3c-num">${studentContext.attendance().absentDays()}</strong> absent ·
                                        <strong class="b3c-num">${studentContext.attendance().tardyDays()}</strong> tardy
                                        (of <span class="b3c-num">${studentContext.attendance().totalDays()}</span> days)
                                    </p>
                                @endif
                                @if (studentContext.courses().isEmpty())
                                    <p class="tier-empty">No active scheduled classes on file.</p>
                                @else
                                    <ul class="sped-ctx-list">
                                        @for (var c : studentContext.courses())
                                            <li><strong>${c.courseCode()}</strong> ${c.courseTitle()}@if (c.teacherNames() != null && !c.teacherNames().isBlank()) · <span class="sped-subline">${c.teacherNames()}</span>@endif</li>
                                        @endfor
                                    </ul>
                                @endif
                            </section>

                            <section class="sped-ctx-card" aria-labelledby="ctx-prog-title">
                                <div class="sped-ctx-card__head">
                                    <h3 class="sped-ctx-card__title" id="ctx-prog-title">Prior Goal Progress Reports</h3>
                                    <span class="b3c-chip b3c-num">${studentContext.goalProgressReports().size()}</span>
                                </div>
                                @if (studentContext.goalProgressReports().isEmpty())
                                    <p class="tier-empty">No prior periodic goal progress reports recorded for this plan.</p>
                                @else
                                    <ul class="sped-ctx-list">
                                        @for (var rep : studentContext.goalProgressReports())
                                            <li>
                                                <strong>${rep.gradingPeriodName()}</strong> · ${SpedLabels.humanizeFallback(rep.status())}
                                                @for (var entry : rep.entries())
                                                    <span class="sped-subline" data-pii-blur>${entry.domain()}: ${SpedLabels.goalProgressStatus(entry.progressCode())}@if (entry.probeScoreValue() != null) (${entry.probeScoreValue().stripTrailingZeros().toPlainString()}${entry.probeScoreUnit() != null ? " " + entry.probeScoreUnit() : ""})@endif</span>
                                                @endfor
                                            </li>
                                        @endfor
                                    </ul>
                                @endif
                            </section>

                            <section class="sped-ctx-card" aria-labelledby="ctx-el-title">
                                <div class="sped-ctx-card__head">
                                    <h3 class="sped-ctx-card__title" id="ctx-el-title">English Learner / WIDA &amp; Behavior Context</h3>
                                </div>
                                @if (studentContext.elSummary() != null)
                                    <p class="sped-item-card__meta">
                                        <strong>EL Status:</strong> ${SpedLabels.elStatus(studentContext.elSummary().elStatus())}
                                        @if (studentContext.elSummary().homeLanguage() != null && !studentContext.elSummary().homeLanguage().isBlank())
                                            · Home language: ${studentContext.elSummary().homeLanguage()}
                                        @endif
                                        @if (studentContext.elSummary().latestCompositeProficiency() != null && !studentContext.elSummary().latestCompositeProficiency().isBlank())
                                            · WIDA Composite: <strong class="b3c-num">${studentContext.elSummary().latestCompositeProficiency()}</strong>
                                        @endif
                                    </p>
                                @else
                                    <p class="tier-empty">No English Learner profile on file.</p>
                                @endif
                                @if (!studentContext.behaviorPlans().isEmpty())
                                    <ul class="sped-ctx-list">
                                        @for (var bp : studentContext.behaviorPlans())
                                            <li><strong>${SpedLabels.behaviorPlanKind(bp.planKind())}</strong> (${SpedLabels.humanizeFallback(bp.status())}) · <span data-pii-blur>${bp.hypothesizedFunction() != null ? bp.hypothesizedFunction() : "Active support"}</span></li>
                                        @endfor
                                    </ul>
                                @endif
                            </section>

                            @if (!meetingMode)
                                <p class="sped-ctx-group-title">Staff-Only Compliance Context</p>

                                <section class="sped-ctx-card${!studentContext.staffDeadlines().isEmpty() ? " sped-ctx-card--warn" : ""}"
                                         data-staff-compliance-card="deadlines"
                                         aria-labelledby="ctx-clocks-title">
                                    <div class="sped-ctx-card__head">
                                        <h3 class="sped-ctx-card__title" id="ctx-clocks-title">Statutory Clocks &amp; Overdue Alerts</h3>
                                        <span class="b3c-chip b3c-num">${studentContext.staffDeadlines().size()}</span>
                                    </div>
                                    @if (studentContext.staffDeadlines().isEmpty())
                                        <p class="tier-empty">No active statutory deadlines flagged.</p>
                                    @else
                                        <ul class="sped-ctx-list">
                                            @for (var dl : studentContext.staffDeadlines())
                                                <li>
                                                    <strong>${SpedLabels.deadlineType(dl.deadlineType())}</strong> · ${SpedLabels.deadlineStatus(dl.urgencyBand())}
                                                    <span class="sped-subline">Due <span class="b3c-num">${dl.dueOn() != null ? dl.dueOn().toString() : "—"}</span> (${dl.daysRemaining()} days)</span>
                                                </li>
                                            @endfor
                                        </ul>
                                    @endif
                                </section>

                                <section class="sped-ctx-card"
                                         data-staff-compliance-card="services"
                                         aria-labelledby="ctx-svc-comp-title">
                                    <div class="sped-ctx-card__head">
                                        <h3 class="sped-ctx-card__title" id="ctx-svc-comp-title">Service Delivery Shortfall &amp; Makeup Minutes</h3>
                                        <span class="b3c-chip b3c-num">${studentContext.staffServiceCompliance().size()}</span>
                                    </div>
                                    @if (studentContext.staffServiceCompliance().isEmpty())
                                        <p class="tier-empty">No service delivery compliance rows on file.</p>
                                    @else
                                        <ul class="sped-ctx-list">
                                            @for (var row : studentContext.staffServiceCompliance())
                                                <li>
                                                    <strong>${row.serviceType()}</strong> · <span class="b3c-num">${row.deliveredMinutes().stripTrailingZeros().toPlainString()} / ${row.prescribedMinutesPerPeriod().stripTrailingZeros().toPlainString()}</span> min (<span class="b3c-num">${row.compliancePct().toPlainString()}%</span>)
                                                    @if (row.makeupOwedMinutes().compareTo(BigDecimal.ZERO) > 0)
                                                        <span class="sped-subline">Makeup minutes owed: <strong class="b3c-num">${row.makeupOwedMinutes().stripTrailingZeros().toPlainString()}</strong></span>
                                                    @endif
                                                </li>
                                            @endfor
                                        </ul>
                                    @endif
                                </section>

                                <section class="sped-ctx-card"
                                         data-staff-compliance-card="receipts"
                                         aria-labelledby="ctx-receipts-title">
                                    <div class="sped-ctx-card__head">
                                        <h3 class="sped-ctx-card__title" id="ctx-receipts-title">Teacher Read Receipts</h3>
                                        @if (studentContext.staffReceiptAudit() != null)
                                            <span class="b3c-chip b3c-num">${studentContext.staffReceiptAudit().acknowledgedTeacherCount()} / ${studentContext.staffReceiptAudit().assignedTeacherCount()}</span>
                                        @endif
                                    </div>
                                    @if (studentContext.staffReceiptAudit() == null)
                                        <p class="tier-empty">No active classroom teacher read-receipt records for this plan.</p>
                                    @else
                                        <p class="sped-item-card__meta">
                                            Acknowledged: <strong class="b3c-num">${studentContext.staffReceiptAudit().acknowledgedTeacherCount()}</strong> of
                                            <strong class="b3c-num">${studentContext.staffReceiptAudit().assignedTeacherCount()}</strong> teachers
                                            (<span class="b3c-num">${studentContext.staffReceiptAudit().compliancePct().toPlainString()}%</span>)
                                        </p>
                                        @if (!studentContext.staffReceiptAudit().teachers().isEmpty())
                                            <ul class="sped-ctx-list">
                                                @for (var tr : studentContext.staffReceiptAudit().teachers())
                                                    <li>
                                                        <strong>${tr.teacherDisplayName()}</strong>@if (tr.courseTitle() != null && !tr.courseTitle().isBlank()) (${tr.courseTitle()})@endif
                                                        · ${tr.acknowledgedCurrentRevision() ? "Acknowledged" : "Pending acknowledgment"}
                                                    </li>
                                                @endfor
                                            </ul>
                                        @endif
                                    @endif
                                </section>
                            @endif
                        </div>
                    </div>
                </aside>
            </div>
        </div>
        <script src="/js/sped_iep_studio.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
