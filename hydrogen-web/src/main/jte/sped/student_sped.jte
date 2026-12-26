@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.documents.StudentDocumentModels.DocumentSummary
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.sped.SpecialProgramsModels.ConsentSignature
@import org.hydrogen.domain.sped.SpecialProgramsModels.PlanGoalBenchmark
@import org.hydrogen.domain.sped.SpecialProgramsModels.PlanTransitionPlan
@import org.hydrogen.domain.sped.SpecialProgramsModels.PriorWrittenNotice
@import org.hydrogen.domain.sped.SpecialProgramsModels.ProceduralSafeguardsLog
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedBehaviorPlan
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedEvaluation
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedMeeting
@import org.hydrogen.domain.sped.SpecialProgramsModels.SupportPlanSections
@import org.hydrogen.domain.sped.SpedAccessTier
@import org.hydrogen.domain.sped.SpedCustomFormService.SpedAttachableFormOption
@import org.hydrogen.domain.sped.SpedCustomFormService.SpedPlanFormView
@import org.hydrogen.domain.sped.StudentSpedWorkspace
@import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.DisabilityCategorySpec
@import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.LreSettingSpec
@import org.hydrogen.web.sped.SpedLabels
@import org.hydrogen.web.sped.SpedWeb
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentSpedWorkspace workspace
@param String notice
@param SupportPlanSections planSections = null
@param Map<Long, List<PlanGoalBenchmark>> goalBenchmarks = Map.of()
@param PlanTransitionPlan transitionPlan = null
@param List<SpedMeeting> meetings = List.of()
@param List<PriorWrittenNotice> pwns = List.of()
@param List<ProceduralSafeguardsLog> safeguards = List.of()
@param List<ConsentSignature> consents = List.of()
@param List<SpedBehaviorPlan> behaviorPlans = List.of()
@param List<SpedEvaluation> evaluations = List.of()
@param boolean canManageNotices = false
@param boolean canManageMdr = false
@param boolean canManageEvaluations = false
@param List<DisabilityCategorySpec> disabilityCategories = List.of()
@param List<LreSettingSpec> lreSettings = List.of()
@param boolean canViewStudentRecord = false
@param String qSuffix = ""
@param List<DocumentSummary> linkedDocuments = List.of()
@param List<SpedPlanFormView> customForms = List.of()
@param List<SpedAttachableFormOption> attachableFormTemplates = List.of()
!{var access = workspace.access();}
!{var tier = access.tier();}
!{var selectedPlan = workspace.selectedPlan();}
!{final boolean canManageSelectedPlan = selectedPlan != null && access.canManagePlanType(selectedPlan.planType());}
!{final Map<String, String> disabilityMap = SpedLabels.disabilityLabelMap(disabilityCategories);}
!{final Map<String, String> lreMap = SpedLabels.lreLabelMap(lreSettings);}
!{var sharedByCategory = new java.util.LinkedHashMap<String, java.util.List<org.hydrogen.domain.sped.PlanAccommodation>>();}
!{var homeOnly = new java.util.ArrayList<org.hydrogen.domain.sped.PlanAccommodation>();}
!{for (var a : workspace.accommodations()) {
    if (!tier.canViewFullPlan() || a.appliesToHostSchools()) {
        sharedByCategory.computeIfAbsent(SpedLabels.accommodationCategory(a.category()), k -> new java.util.ArrayList<>()).add(a);
    } else {
        homeOnly.add(a);
    }
}}
!{final int sharedCount = sharedByCategory.values().stream().mapToInt(java.util.List::size).sum();}
<%-- Strict 3-tier student Special Education plan overview. Tier 1 teachers see ONLY the Accommodations card and
     zero Tier 2/3 DOM elements. Tier 2+ sees a balanced 3-tier summary, full-width Goals/Services/PLAAFP panels,
     scannable Meetings/Safeguards/Consents ledgers, and primary Open IEP/504 Writer Studio launch. Tier 3A sees
     the locked teal clinical notes card. --%>
@template.layout.b3c_shell(
    pageTitle = tier == SpedAccessTier.ACCOMMODATIONS_ONLY ? "Accommodations" : "IEP & 504 Plan",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/students.css,/css/sped.css",
    stepper = @`
        @if (tier.canViewFullPlan())
            <a class="b3c-step" href="/sped">‹ SpEd Caseload</a>
        @endif
        @if (canViewStudentRecord || tier.canViewFullPlan())
            <a class="b3c-step" href="/students/${student.id()}/record${qSuffix}">‹ Student Record</a>
        @endif
    `,
    recordHeader = @`
        @template.layout.student_header(
            displayName = student.displayName(),
            generationCode = student.generationCode(),
            sisId = student.sisId(),
            stateId = student.stateStudentId(),
            gradeLevel = student.gradeLevel(),
            schoolName = student.schoolName(),
            status = student.status(),
            statusLabel = student.statusLabel(),
            preferredName = student.preferredFirstName(),
            compact = true,
            extraFlags = @`
                @if (tier == SpedAccessTier.ACCOMMODATIONS_ONLY)
                    <span class="b3c-chip b3c-chip--plan">Accommodations</span>
                @elseif (selectedPlan != null)
                    <span class="b3c-chip b3c-chip--plan">${SpedLabels.planType(selectedPlan.planType())}</span>
                @endif
            `,
            actions = @`
                @if (selectedPlan != null && tier.canViewFullPlan())
                    @if (canManageSelectedPlan)
                        <a class="app-button app-button--main" href="/students/${student.id()}/sped/plans/${selectedPlan.id()}/write">@template.layout.icon(name = "edit_note")Open ${selectedPlan.isIep() ? "IEP" : "504"} Writer</a>
                    @endif
                    <a class="app-button app-button--standard" href="/students/${student.id()}/sped/plans/${selectedPlan.id()}/pdf">@template.layout.icon(name = "download")Download ${SpedLabels.planType(selectedPlan.planType())} PDF Packet</a>
                @endif
            `
        )
    `,
    pivots = @`
        @if (canViewStudentRecord || tier.canViewFullPlan())
            @template.layout.student_pivots(studentId = student.id(), qSuffix = qSuffix, current = "plans")
        @else
            @template.layout.pivot(label = "Plans", href = "/students/" + student.id() + "/sped" + (selectedPlan != null ? "?planId=" + selectedPlan.id() : ""), current = true)
        @endif
    `,
    main = @`
        <div class="tier-page">
            @if (notice != null && !notice.isBlank())
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            @if (tier == SpedAccessTier.ACCOMMODATIONS_ONLY)
                <div class="tier-grid tier-grid--solo">
                    <section class="tier tier--1" aria-labelledby="tier-1-title">
                        <div class="tier__head">
                            <p class="tier__kicker">@template.layout.icon(name = "groups")Accommodations · Shared</p>
                            <h2 class="tier__title" id="tier-1-title">Accommodations</h2>
                            <p class="tier__who"><b>Seen by:</b>
                                @if (access.hostOnlyAccommodations())
                                    host staff who teach this student.
                                @else
                                    the teachers of this student's sections, and substitutes for the day.
                                @endif
                            </p>
                        </div>
                        <div class="tier__body">
                            @if (sharedByCategory.isEmpty())
                                <p class="tier-empty">No active accommodations are shared for this student.</p>
                            @else
                                @for (var entry : sharedByCategory.entrySet())
                                    <p class="tier-label">${entry.getKey()}</p>
                                    <ul class="tier-acc">
                                        @for (var acc : entry.getValue())
                                            <li>@template.layout.icon(name = "check")<span>${acc.description()}</span></li>
                                        @endfor
                                    </ul>
                                @endfor
                            @endif
                        </div>
                        <div class="tier__foot">
                            <span>${sharedCount} accommodation@if (sharedCount != 1)s@endif · no diagnosis shown</span>
                            @if (access.hostOnlyAccommodations())
                                <span>This is everything shared with host schools.</span>
                            @endif
                        </div>
                    </section>
                </div>
            @else
                @if (!workspace.plans().isEmpty())
                    <nav class="tier-plans" aria-label="Student support plans">
                        @for (var p : workspace.plans())
                            <a href="/students/${student.id()}/sped?planId=${p.id()}" aria-current="${selectedPlan != null && p.id() == selectedPlan.id() ? "page" : null}">${SpedLabels.planType(p.planType())} · ${SpedLabels.planStatus(p.status())} (#${p.id()})</a>
                        @endfor
                    </nav>
                @endif

                @if (selectedPlan == null)
                    <p class="b3c-note">No support plans are currently on file for this student.</p>
                @else
                    <p class="tier-planbar">
                        <span><strong>${SpedLabels.planType(selectedPlan.planType())}</strong> · Plan <span class="b3c-num">#${selectedPlan.id()}</span></span>
                        <span class="b3c-chip${selectedPlan.isActive() ? " b3c-chip--ok" : " b3c-chip--warn"}">@template.layout.icon(name = selectedPlan.isActive() ? "check" : "schedule")${SpedLabels.planStatus(selectedPlan.status())}</span>
                        @if (planSections != null)
                            <span class="b3c-chip">Consent: ${SpedLabels.consentDecision(planSections.parentConsentStatus())}</span>
                        @endif
                        <span class="tier-planbar__spacer"></span>
                        <span class="b3c-quiet">You see @if (tier.canViewClinicalNotes())all three tiers@else Tiers 1 and 2@endif of this plan.</span>
                    </p>

                    <div class="tier-reach">
                        <div class="tier-reach__out">@template.layout.icon(name = "groups")Shared with every teacher and host school</div>
                        <div class="tier-reach__in">@template.layout.icon(name = "lock")Stays with the home school's special education team</div>
                    </div>

                    <div class="tier-grid${tier.canViewClinicalNotes() ? "" : " tier-grid--two"}">
                        <section class="tier tier--1" aria-labelledby="tier-1-title">
                            <div class="tier__head">
                                <p class="tier__kicker">@template.layout.icon(name = "groups")Tier 1 of 3 · Shared</p>
                                <h2 class="tier__title" id="tier-1-title">Accommodations</h2>
                                <p class="tier__who"><b>Seen by:</b> every teacher of this student, substitutes for the day, and host staff. This is all a host school sees.</p>
                            </div>
                            <div class="tier__body">
                                @if (sharedByCategory.isEmpty())
                                    <p class="tier-empty">No accommodations are shared with teachers and host schools yet.</p>
                                @else
                                    @for (var entry : sharedByCategory.entrySet())
                                        <p class="tier-label">${entry.getKey()}</p>
                                        <ul class="tier-acc">
                                            @for (var acc : entry.getValue())
                                                <li>
                                                    @template.layout.icon(name = "check")<span>${acc.description()}</span>
                                                    @if (canManageSelectedPlan)
                                                        <form method="post" action="/students/${student.id()}/sped/accommodations/${acc.id()}/host-visibility">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                                            <input type="hidden" name="appliesToHostSchools" value="false">
                                                            <button type="submit" class="tier-open">Restrict to Home</button>
                                                        </form>
                                                    @endif
                                                </li>
                                            @endfor
                                        </ul>
                                    @endfor
                                @endif
                            </div>
                            <div class="tier__foot"><span>${sharedCount} accommodation@if (sharedCount != 1)s@endif · no diagnosis shown</span></div>
                        </section>

                        <section class="tier tier--2" aria-labelledby="tier-2-title">
                            <div class="tier__head">
                                <p class="tier__kicker">@template.layout.icon(name = "assignment_ind")Tier 2 of 3 · Special ed team</p>
                                <h2 class="tier__title" id="tier-2-title">Plan snapshot</h2>
                                <p class="tier__who"><b>Seen by:</b> the case manager, special education staff and administrators at ${selectedPlan.schoolName()}. Never sent to a host school.</p>
                            </div>
                            <div class="tier__body">
                                <dl class="tier-kv">
                                    <dt>Case manager</dt><dd>${selectedPlan.caseManagerName() != null ? selectedPlan.caseManagerName() : "Unassigned"}</dd>
                                    <dt>Effective</dt><dd class="b3c-num">${selectedPlan.effectiveOn() != null ? selectedPlan.effectiveOn().toString() : "Not on file"}</dd>
                                    <dt>Annual review</dt><dd class="b3c-num">${selectedPlan.annualReviewDueOn() != null ? selectedPlan.annualReviewDueOn().toString() : "Not on file"}</dd>
                                    <dt>Re-evaluation</dt><dd class="b3c-num">${selectedPlan.reevalDueOn() != null ? selectedPlan.reevalDueOn().toString() : "Not on file"}</dd>
                                    <dt>Eligibility</dt>
                                    <dd>
                                        <span data-pii-blur>${selectedPlan.primaryDisabilityCode() != null ? SpedLabels.disabilityLabel(selectedPlan.primaryDisabilityCode(), disabilityMap) : "Not on file"}</span>
                                        <span class="b3c-quiet"> · LRE <span data-pii-blur>${selectedPlan.lreCode() != null ? SpedLabels.lreLabel(selectedPlan.lreCode(), lreMap) : "Not on file"}</span></span>
                                    </dd>
                                    @if (planSections != null)
                                        <dt>Gen ed %</dt>
                                        <dd class="b3c-num">${planSections.lreGenEdPct() != null ? planSections.lreGenEdPct().toPlainString() + "%" : "Not on file"}</dd>
                                        <dt>ESY / Transport</dt>
                                        <dd>${planSections.esyRequired() ? "ESY required" : "ESY not required"} · ${planSections.specializedTransportationRequired() ? "Specialized transport" : "Standard transport"}</dd>
                                    @endif
                                </dl>

                                @if (!homeOnly.isEmpty())
                                    <p class="tier-label">Home-school-only accommodations · ${homeOnly.size()}</p>
                                    <ul class="tier-acc">
                                        @for (var acc : homeOnly)
                                            <li>
                                                @template.layout.icon(name = "lock")<span>${acc.description()}<small class="b3c-quiet"> · ${SpedLabels.accommodationCategory(acc.category())}</small></span>
                                                @if (canManageSelectedPlan)
                                                    <form method="post" action="/students/${student.id()}/sped/accommodations/${acc.id()}/host-visibility">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                                        <input type="hidden" name="appliesToHostSchools" value="true">
                                                        <button type="submit" class="tier-open">Share with Host</button>
                                                    </form>
                                                @endif
                                            </li>
                                        @endfor
                                    </ul>
                                @endif
                            </div>
                            <div class="tier__foot">
                                <span>${workspace.goals().size()} goal@if (workspace.goals().size() != 1)s@endif · ${workspace.serviceLogs().size()} service@if (workspace.serviceLogs().size() != 1)s@endif</span>
                                @if (canManageSelectedPlan)
                                    <a href="/students/${student.id()}/sped/plans/${selectedPlan.id()}/write">Open ${selectedPlan.isIep() ? "IEP" : "504"} Writer →</a>
                                @endif
                            </div>
                        </section>

                        @if (tier.canViewClinicalNotes())
                            <section class="tier tier--3" aria-labelledby="tier-3-title">
                                <div class="tier__head">
                                    <p class="tier__kicker">@template.layout.icon(name = "lock")Tier 3 of 3 · Restricted</p>
                                    <h2 class="tier__title" id="tier-3-title">Clinical notes</h2>
                                    <p class="tier__who"><b>Seen by:</b> the named clinician and the SpEd director only. Nothing here loads until you open it.</p>
                                </div>
                                <div class="tier__body">
                                    <div class="tier-sealed">
                                        <div class="tier-sealed__top">
                                            <span><strong>Sealed notes</strong><small><span class="b3c-num">${workspace.clinicalNoteCount()}</span> on this plan · encrypted at rest</small></span>
                                            <a class="tier-open" href="/students/${student.id()}/sped/plans/${selectedPlan.id()}/clinical-notes">@template.layout.icon(name = "lock")Open Clinical Notes (<span class="b3c-num">${workspace.clinicalNoteCount()}</span>)</a>
                                        </div>
                                        <div class="tier-sealed__lines" aria-hidden="true"><i></i><i></i><i></i></div>
                                    </div>
                                </div>
                                <div class="tier__foot"><span>Opens on its own page</span></div>
                            </section>
                        @endif
                    </div>

                    <section class="b3c-box" aria-labelledby="goals-overview-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="goals-overview-title">Annual goals &amp; short-term benchmarks</h2>
                            <span class="b3c-box__meta">
                                <span class="b3c-num">${workspace.goals().size()}</span> ${workspace.goals().size() == 1 ? "goal" : "goals"}
                                @if (canManageSelectedPlan && selectedPlan.isIep())
                                    · <a href="/students/${student.id()}/sped/plans/${selectedPlan.id()}/write?section=goals">Edit goals in Writer</a>
                                @endif
                            </span>
                        </div>
                        @if (workspace.goals().isEmpty())
                            <p class="tier-empty">No measurable annual goals recorded on this plan yet.</p>
                        @else
                            <div class="sped-goal-list">
                                @for (var g : workspace.goals())
                                    !{var benches = goalBenchmarks.getOrDefault(g.id(), List.of());}
                                    <article class="sped-goal-card">
                                        <div class="tier-goal__top">
                                            <span><strong>${g.domain()}</strong> · <span data-pii-blur>${g.goalText()}</span></span>
                                            <span class="b3c-chip">${SpedLabels.goalProgressStatus(g.progressStatus())}</span>
                                        </div>
                                        <p class="tier-goal__meta">Baseline: <span data-pii-blur>${g.baseline() != null ? g.baseline() : "—"}</span> · Target: <span data-pii-blur>${g.targetCriteria() != null ? g.targetCriteria() : "—"}</span>@if (g.targetDate() != null) · Due <span class="b3c-num">${g.targetDate().toString()}</span>@endif</p>
                                        @if (!benches.isEmpty())
                                            <ul class="sped-checklist">
                                                @for (var b : benches)
                                                    <li>
                                                        <span><b class="b3c-num">#${b.sequenceNumber()}</b> <span data-pii-blur>${b.benchmarkText()}</span>@if (b.targetCriteria() != null && !b.targetCriteria().isBlank()) <span class="b3c-quiet">· <span data-pii-blur>${b.targetCriteria()}</span></span>@endif</span>
                                                        <span class="b3c-chip">${SpedLabels.benchmarkStatus(b.status())}@if (b.targetDate() != null) · <span class="b3c-num">${b.targetDate().toString()}</span>@endif</span>
                                                    </li>
                                                @endfor
                                            </ul>
                                        @endif
                                    </article>
                                @endfor
                            </div>
                        @endif
                    </section>

                    <section class="b3c-box b3c-box--flush" aria-labelledby="services-overview-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="services-overview-title">Related services</h2>
                            <span class="b3c-box__meta">
                                <span class="b3c-num">${workspace.serviceLogs().size()}</span> ${workspace.serviceLogs().size() == 1 ? "service" : "services"}
                                @if (canManageSelectedPlan && selectedPlan.isIep())
                                    · <a href="/students/${student.id()}/sped/plans/${selectedPlan.id()}/write?section=services">Edit services in Writer</a>
                                @endif
                            </span>
                        </div>
                        @if (workspace.serviceLogs().isEmpty())
                            <p class="b3c-box__empty">No related services or service minutes recorded on this plan yet.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="services-overview-title">
                                <table class="b3c-table-wide sped-stack" data-no-row-select>
                                    <caption class="b3c-sr-only">Prescribed related services</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Service type</th>
                                            <th scope="col">Prescribed minutes</th>
                                            <th scope="col">Provider role</th>
                                            <th scope="col">Setting</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var svc : workspace.serviceLogs())
                                            <tr>
                                                <td class="admin-list__name" data-label="Service type">${svc.serviceType()}</td>
                                                <td class="b3c-num" data-label="Prescribed minutes">${svc.minutesPerPeriod().toPlainString()} min ${SpedLabels.serviceFrequency(svc.frequencyUnit())}</td>
                                                <td data-label="Provider role">${svc.providerRole() != null && !svc.providerRole().isBlank() ? svc.providerRole() : "—"}</td>
                                                <td data-label="Setting">${svc.setting() != null && !svc.setting().isBlank() ? SpedLabels.serviceSetting(svc.setting()) : "—"}</td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>

                    @if (planSections != null)
                        <section class="b3c-box" aria-labelledby="plaafp-sections-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="plaafp-sections-title">Structured IEP / 504 sections, PLAAFP, LRE, ESY &amp; transition</h2>
                                <span class="b3c-box__meta">
                                    Tier 2 structured document
                                    @if (canManageSelectedPlan)
                                        · <a href="/students/${student.id()}/sped/plans/${selectedPlan.id()}/write?section=plaafp">Edit in Writer</a>
                                    @endif
                                </span>
                            </div>
                            <dl class="sped-dl">
                                <div>
                                    <dt>Academic PLAAFP</dt>
                                    <dd data-pii-blur>${planSections.plaafpAcademic() != null ? planSections.plaafpAcademic() : "Not on file"}</dd>
                                </div>
                                <div>
                                    <dt>Functional PLAAFP</dt>
                                    <dd data-pii-blur>${planSections.plaafpFunctional() != null ? planSections.plaafpFunctional() : "Not on file"}</dd>
                                </div>
                                <div>
                                    <dt>Student strengths</dt>
                                    <dd data-pii-blur>${planSections.plaafpStudentStrengths() != null ? planSections.plaafpStudentStrengths() : "Not on file"}</dd>
                                </div>
                                <div>
                                    <dt>Parent input</dt>
                                    <dd data-pii-blur>${planSections.plaafpParentInput() != null ? planSections.plaafpParentInput() : "Not on file"}</dd>
                                </div>
                                <div>
                                    <dt>Special factors</dt>
                                    <dd>${SpedWeb.formatSpecialFactorsSummary(planSections.specialFactorsJson())}</dd>
                                </div>
                                <div>
                                    <dt>State assessment pathway</dt>
                                    <dd>${SpedLabels.stateAssessmentPathway(planSections.stateAssessmentPathway())}</dd>
                                </div>
                                <div>
                                    <dt>ESY rationale</dt>
                                    <dd data-pii-blur>${planSections.esyRationale() != null ? planSections.esyRationale() : "Not on file"}</dd>
                                </div>
                                @if (transitionPlan != null)
                                    <div>
                                        <dt>Postsecondary education goal</dt>
                                        <dd data-pii-blur>${transitionPlan.postsecondaryEducationGoal() != null ? transitionPlan.postsecondaryEducationGoal() : "Not on file"}</dd>
                                    </div>
                                    <div>
                                        <dt>Postsecondary employment goal</dt>
                                        <dd data-pii-blur>${transitionPlan.postsecondaryEmploymentGoal() != null ? transitionPlan.postsecondaryEmploymentGoal() : "Not on file"}</dd>
                                    </div>
                                    <div>
                                        <dt>Transfer of rights notified</dt>
                                        <dd class="b3c-num">${transitionPlan.transferOfRightsNotifiedOn() != null ? transitionPlan.transferOfRightsNotifiedOn().toString() : "Not on file"}</dd>
                                    </div>
                                @endif
                            </dl>
                        </section>
                    @endif

                    <section class="b3c-box b3c-box--flush" aria-labelledby="pwn-list-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="pwn-list-title">Prior Written Notices (7-element IDEA 34 CFR 300.503)</h2>
                            <span class="b3c-box__meta b3c-num">${pwns.size()} ${pwns.size() == 1 ? "notice" : "notices"}</span>
                        </div>
                        @if (pwns.isEmpty())
                            <p class="b3c-box__empty">No Prior Written Notices drafted for this student yet.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="pwn-list-title">
                                <table class="b3c-table-wide sped-stack" data-no-row-select>
                                    <caption class="b3c-sr-only">Prior Written Notices</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Notice</th>
                                            <th scope="col">Category</th>
                                            <th scope="col">Language</th>
                                            <th scope="col">Status</th>
                                            <th scope="col">Action proposed or refused</th>
                                            <th scope="col">Actions</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var pwn : pwns)
                                            <tr>
                                                <td class="b3c-num" data-label="Notice">PWN-${pwn.id()}</td>
                                                <td data-label="Category">${SpedLabels.pwnCategory(pwn.noticeActionCategory())}</td>
                                                <td data-label="Language"><span class="b3c-chip">${SpedLabels.languageLabel(pwn.languageCode())}</span></td>
                                                <td data-label="Status">
                                                    @if (pwn.isFinalized())
                                                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "lock")Finalized</span>
                                                    @else
                                                        <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "edit_note")Draft</span>
                                                    @endif
                                                </td>
                                                <td data-label="Summary"><span data-pii-blur>${pwn.actionProposedOrRefused()}</span></td>
                                                <td class="b3c-table-wide__actions" data-label="Actions">
                                                    @if (!pwn.isFinalized() && canManageNotices)
                                                        <form method="post" action="/students/${student.id()}/sped/pwn/${pwn.id()}/finalize" class="sped-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                                            <input type="hidden" name="deliveryMethod" value="portal">
                                                            <input type="hidden" name="deliverToPortal" value="true">
                                                            <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "lock")Finalize</button>
                                                        </form>
                                                    @endif
                                                    @if ("en".equalsIgnoreCase(pwn.languageCode()) || "es".equalsIgnoreCase(pwn.languageCode()))
                                                        <a class="app-button app-button--text" href="/students/${student.id()}/sped/pwn/${pwn.id()}/pdf">@template.layout.icon(name = "picture_as_pdf")PDF</a>
                                                    @else
                                                        <a class="app-button app-button--text" href="/students/${student.id()}/sped/pwn/${pwn.id()}/print">@template.layout.icon(name = "article")Print (${SpedLabels.languageLabel(pwn.languageCode())})</a>
                                                    @endif
                                                </td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>

                    <section class="b3c-box b3c-box--flush" aria-labelledby="compliance-ledger-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="compliance-ledger-title">Meetings, safeguards &amp; consent signatures</h2>
                            <span class="b3c-box__meta b3c-num">${meetings.size()} ${meetings.size() == 1 ? "meeting" : "meetings"} · ${safeguards.size()} safeguards · ${consents.size()} ${consents.size() == 1 ? "consent" : "consents"}</span>
                        </div>
                        @if (meetings.isEmpty() && safeguards.isEmpty() && consents.isEmpty())
                            <p class="b3c-box__empty">No compliance meetings, procedural safeguards, or consent signatures logged yet.</p>
                        @else
                            @if (!meetings.isEmpty())
                                <div class="sped-ledger-group">
                                    <h3 class="sped-ledger-group__title">Scheduled meetings (<span class="b3c-num">${meetings.size()}</span>)</h3>
                                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Scheduled compliance meetings">
                                        <table class="b3c-table-wide sped-stack" data-no-row-select>
                                            <caption class="b3c-sr-only">Scheduled compliance meetings</caption>
                                            <thead>
                                                <tr>
                                                    <th scope="col">Date &amp; time</th>
                                                    <th scope="col">Meeting type</th>
                                                    <th scope="col">Location or mode</th>
                                                    <th scope="col">Interpreter</th>
                                                    <th scope="col">Status</th>
                                                </tr>
                                            </thead>
                                            <tbody>
                                                @for (var mtg : meetings)
                                                    <tr>
                                                        <td class="b3c-num" data-label="Date &amp; time">${SpedWeb.formatUtcTimestamp(mtg.scheduledStartUtc())}</td>
                                                        <td class="admin-list__name" data-label="Meeting type">${SpedLabels.meetingType(mtg.meetingType())}</td>
                                                        <td data-label="Location or mode">${mtg.locationOrMode() != null && !mtg.locationOrMode().isBlank() ? mtg.locationOrMode() : "—"}</td>
                                                        <td data-label="Interpreter">${mtg.interpreterLanguageCode() != null && !mtg.interpreterLanguageCode().isBlank() ? SpedLabels.languageLabel(mtg.interpreterLanguageCode()) : "None"}</td>
                                                        <td data-label="Status"><span class="b3c-chip">${SpedLabels.deadlineStatus(mtg.status())}</span></td>
                                                    </tr>
                                                @endfor
                                            </tbody>
                                        </table>
                                    </div>
                                </div>
                            @endif

                            @if (!safeguards.isEmpty())
                                <div class="sped-ledger-group">
                                    <h3 class="sped-ledger-group__title">Procedural safeguards delivered (<span class="b3c-num">${safeguards.size()}</span>)</h3>
                                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Procedural safeguards log">
                                        <table class="b3c-table-wide sped-stack" data-no-row-select>
                                            <caption class="b3c-sr-only">Procedural safeguards delivery records</caption>
                                            <thead>
                                                <tr>
                                                    <th scope="col">Delivered</th>
                                                    <th scope="col">Trigger event</th>
                                                    <th scope="col">Delivery method</th>
                                                    <th scope="col">Language</th>
                                                    <th scope="col">Recorded by</th>
                                                </tr>
                                            </thead>
                                            <tbody>
                                                @for (var sg : safeguards)
                                                    <tr>
                                                        <td class="b3c-num" data-label="Delivered">${sg.deliveredOn() != null ? sg.deliveredOn().toString() : "—"}</td>
                                                        <td class="admin-list__name" data-label="Trigger event">${SpedLabels.safeguardTrigger(sg.triggerEvent())}</td>
                                                        <td data-label="Delivery method">${SpedLabels.deliveryMethod(sg.deliveryMethod())}</td>
                                                        <td data-label="Language"><span class="b3c-chip">${SpedLabels.languageLabel(sg.languageCode())}</span></td>
                                                        <td data-label="Recorded by">${sg.recordedByName() != null ? sg.recordedByName() : "—"}</td>
                                                    </tr>
                                                @endfor
                                            </tbody>
                                        </table>
                                    </div>
                                </div>
                            @endif

                            @if (!consents.isEmpty())
                                <div class="sped-ledger-group">
                                    <h3 class="sped-ledger-group__title">Consent signatures (<span class="b3c-num">${consents.size()}</span>)</h3>
                                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Consent signatures log">
                                        <table class="b3c-table-wide sped-stack" data-no-row-select>
                                            <caption class="b3c-sr-only">Recorded consent signatures</caption>
                                            <thead>
                                                <tr>
                                                    <th scope="col">Purpose</th>
                                                    <th scope="col">Decision</th>
                                                    <th scope="col">Signer</th>
                                                    <th scope="col">Channel</th>
                                                    <th scope="col">Signed</th>
                                                </tr>
                                            </thead>
                                            <tbody>
                                                @for (var cs : consents)
                                                    <tr>
                                                        <td class="admin-list__name" data-label="Purpose">${SpedLabels.consentPurpose(cs.consentPurpose())}</td>
                                                        <td data-label="Decision">
                                                            <span class="b3c-chip ${"consented".equalsIgnoreCase(cs.decision()) || "acknowledged".equalsIgnoreCase(cs.decision()) ? "b3c-chip--ok" : "b3c-chip--warn"}">${SpedLabels.consentDecision(cs.decision())}</span>
                                                        </td>
                                                        <td data-label="Signer">
                                                            <span data-pii-blur>${cs.typedSignatureName()}</span>
                                                            <span class="sped-subline">${SpedLabels.humanizeFallback(cs.signerRole())}</span>
                                                        </td>
                                                        <td data-label="Channel">${SpedLabels.deliveryMethod(cs.captureChannel())}</td>
                                                        <td class="b3c-num" data-label="Signed">${SpedWeb.formatUtcTimestamp(cs.signedAt())}</td>
                                                    </tr>
                                                @endfor
                                            </tbody>
                                        </table>
                                    </div>
                                </div>
                            @endif
                        @endif
                    </section>

                    @if (canManageNotices && !canManageSelectedPlan)
                        <div class="tier-manage">
                            <details class="b3c-details">
                                <summary>Draft 7-element Prior Written Notice</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="/students/${student.id()}/sped/pwn" class="sped-form-grid">
                                        @template.layout.csrf()
                                        <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                        <div class="app-field">
                                            <label class="app-field__label" for="pwn-cat">Notice action category</label>
                                            <select id="pwn-cat" class="app-field__select" name="noticeActionCategory" required>
                                                <option value="initial_iep_offer">Initial IEP offer</option>
                                                <option value="annual_iep_revision">Annual IEP revision</option>
                                                <option value="initial_evaluation">Initial evaluation</option>
                                                <option value="reevaluation">Re-evaluation</option>
                                                <option value="placement_change">Placement change</option>
                                                <option value="mdr_discipline">MDR discipline</option>
                                                <option value="section_504_notice">Section 504 notice</option>
                                                <option value="referral_refusal">Referral refusal</option>
                                                <option value="exit_graduation">Exit / graduation</option>
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="pwn-lang">Language</label>
                                            <select id="pwn-lang" class="app-field__select" name="languageCode">
                                                <option value="en">English (PDF + Print)</option>
                                                <option value="es">Español (PDF + Print)</option>
                                                <option value="ar">العربية (RTL Print)</option>
                                                <option value="bn">বাংলা (UTF-8 Print)</option>
                                            </select>
                                        </div>
                                        <div class="app-field sped-form-grid__full">
                                            <label class="app-field__label" for="pwn-1">1. Action proposed or refused</label>
                                            <textarea id="pwn-1" class="app-field__input app-field__input--multiline" name="actionProposedOrRefused" rows="2" required></textarea>
                                        </div>
                                        <div class="app-field sped-form-grid__full">
                                            <label class="app-field__label" for="pwn-2">2. Explanation why</label>
                                            <textarea id="pwn-2" class="app-field__input app-field__input--multiline" name="explanationWhy" rows="2" required></textarea>
                                        </div>
                                        <div class="app-field sped-form-grid__full">
                                            <label class="app-field__label" for="pwn-3">3. Evaluation procedures, tests, or records used as basis</label>
                                            <textarea id="pwn-3" class="app-field__input app-field__input--multiline" name="evaluationBasis" rows="2" required></textarea>
                                        </div>
                                        <div class="app-field sped-form-grid__full">
                                            <label class="app-field__label" for="pwn-4">4. Other options considered and rejected</label>
                                            <textarea id="pwn-4" class="app-field__input app-field__input--multiline" name="otherOptionsConsidered" rows="2" required></textarea>
                                        </div>
                                        <div class="app-field sped-form-grid__full">
                                            <label class="app-field__label" for="pwn-5">5. Other relevant factors</label>
                                            <textarea id="pwn-5" class="app-field__input app-field__input--multiline" name="otherRelevantFactors" rows="2"></textarea>
                                        </div>
                                        <div class="app-field sped-form-grid__full">
                                            <label class="app-field__label" for="pwn-6">6. Procedural safeguards statement</label>
                                            <textarea id="pwn-6" class="app-field__input app-field__input--multiline" name="safeguardsStatement" rows="2" required>Parents of a child with a disability have protection under IDEA procedural safeguards.</textarea>
                                        </div>
                                        <div class="app-field sped-form-grid__full">
                                            <label class="app-field__label" for="pwn-7">7. Sources for parents to contact for assistance</label>
                                            <textarea id="pwn-7" class="app-field__input app-field__input--multiline" name="parentAssistanceContacts" rows="2" required>District Special Education Desk and Michigan Alliance for Families.</textarea>
                                        </div>
                                        <div class="sped-actions-row sped-form-grid__full">
                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "edit_note")Save PWN draft</button>
                                        </div>
                                    </form>
                                </div>
                            </details>

                            <details class="b3c-details">
                                <summary>Schedule compliance meeting</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="/students/${student.id()}/sped/meetings" class="sped-form-grid">
                                        @template.layout.csrf()
                                        <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                        <div class="app-field">
                                            <label class="app-field__label" for="mtg-type">Meeting type</label>
                                            <select id="mtg-type" class="app-field__select" name="meetingType" required>
                                                <option value="annual_iep">Annual IEP</option>
                                                <option value="initial_iep">Initial IEP</option>
                                                <option value="iep_amendment">IEP amendment</option>
                                                <option value="reeval_reed">REED review</option>
                                                <option value="met_eligibility">MET eligibility</option>
                                                <option value="mdr">MDR</option>
                                                <option value="section_504_initial">Section 504 initial</option>
                                                <option value="section_504_review">Section 504 review</option>
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="mtg-start">Scheduled start (UTC)</label>
                                            <input id="mtg-start" class="app-field__input b3c-num" type="datetime-local" name="scheduledStartUtc" required>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="mtg-loc">Location or mode</label>
                                            <input id="mtg-loc" class="app-field__input" type="text" name="locationOrMode" maxlength="200" required>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="mtg-interp">Interpreter language (optional)</label>
                                            <input id="mtg-interp" class="app-field__input" type="text" name="interpreterLanguageCode" maxlength="16" placeholder="es, ar, bn">
                                        </div>
                                        <div class="sped-actions-row sped-form-grid__full">
                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "calendar_month")Schedule meeting</button>
                                        </div>
                                    </form>
                                </div>
                            </details>

                            <details class="b3c-details">
                                <summary>Log Procedural Safeguards delivery</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="/students/${student.id()}/sped/safeguards" class="sped-form-grid">
                                        @template.layout.csrf()
                                        <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                        <div class="app-field">
                                            <label class="app-field__label" for="sg-trigger">Trigger event</label>
                                            <select id="sg-trigger" class="app-field__select" name="triggerEvent" required>
                                                <option value="annual_notice">Annual notice</option>
                                                <option value="initial_referral">Initial referral</option>
                                                <option value="discipline_removal">Discipline removal</option>
                                                <option value="parent_request">Parent request</option>
                                                <option value="transfer_of_rights">Transfer of rights</option>
                                                <option value="due_process_complaint">Due process complaint</option>
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="sg-method">Delivery method</label>
                                            <select id="sg-method" class="app-field__select" name="deliveryMethod" required>
                                                <option value="portal">Portal</option>
                                                <option value="in_person_meeting">In-person meeting</option>
                                                <option value="postal_mail">Postal mail</option>
                                                <option value="email">Email</option>
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="sg-lang">Language</label>
                                            <select id="sg-lang" class="app-field__select" name="languageCode">
                                                <option value="en">English</option>
                                                <option value="es">Español</option>
                                                <option value="ar">العربية</option>
                                                <option value="bn">বাংলা</option>
                                            </select>
                                        </div>
                                        <div class="sped-actions-row sped-form-grid__full">
                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "assignment_turned_in")Log safeguards</button>
                                        </div>
                                    </form>
                                </div>
                            </details>

                            <details class="b3c-details">
                                <summary>Record wet-ink consent signature</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="/students/${student.id()}/sped/consents/wet-ink" class="sped-form-grid">
                                        @template.layout.csrf()
                                        <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                        <div class="app-field">
                                            <label class="app-field__label" for="wi-purpose">Consent purpose</label>
                                            <select id="wi-purpose" class="app-field__select" name="consentPurpose" required>
                                                <option value="initial_iep_services">Initial IEP services</option>
                                                <option value="annual_iep_ack">Annual IEP acknowledgment</option>
                                                <option value="section_504_plan">Section 504 plan</option>
                                                <option value="initial_evaluation">Initial evaluation</option>
                                                <option value="reevaluation">Re-evaluation</option>
                                                <option value="team_member_excusal">Team member excusal</option>
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="wi-decision">Decision</label>
                                            <select id="wi-decision" class="app-field__select" name="decision" required>
                                                <option value="consented">Consented</option>
                                                <option value="partial_consent">Partial consent</option>
                                                <option value="declined">Declined</option>
                                                <option value="acknowledged">Acknowledged</option>
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="wi-role">Signer role</label>
                                            <select id="wi-role" class="app-field__select" name="signerRole" required>
                                                <option value="guardian">Guardian</option>
                                                <option value="adult_student">Adult student (18+)</option>
                                                <option value="surrogate_parent">Surrogate parent</option>
                                                <option value="court_guardian">Court guardian</option>
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="wi-name">Signer full legal name</label>
                                            <input id="wi-name" class="app-field__input" type="text" name="typedSignatureName" maxlength="200" required>
                                        </div>
                                        <div class="app-field sped-form-grid__full">
                                            <label class="app-field__label" for="wi-doc">Document attestation text</label>
                                            <textarea id="wi-doc" class="app-field__input app-field__input--multiline" name="documentText" rows="2" required>Signed written consent received on paper form.</textarea>
                                        </div>
                                        <div class="sped-actions-row sped-form-grid__full">
                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "verified")Record wet-ink consent</button>
                                        </div>
                                    </form>
                                </div>
                            </details>
                        </div>
                    @endif

                    <section class="b3c-box b3c-box--flush" aria-labelledby="fba-bip-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="fba-bip-title">Behavior plans (FBA / BIP) &amp; linked evaluations</h2>
                            <span class="b3c-box__meta b3c-num">${behaviorPlans.size()} ${behaviorPlans.size() == 1 ? "behavior plan" : "behavior plans"} · ${evaluations.size()} ${evaluations.size() == 1 ? "evaluation" : "evaluations"}</span>
                        </div>
                        @if (behaviorPlans.isEmpty() && evaluations.isEmpty())
                            <p class="b3c-box__empty">No FBA/BIP behavior plans or evaluations linked yet.</p>
                        @else
                            <ul class="sped-checklist">
                                @for (var bp : behaviorPlans)
                                    <li>
                                        <span><strong>${SpedLabels.behaviorPlanKind(bp.planKind())}</strong> · <span data-pii-blur>${bp.hypothesizedFunction() != null ? bp.hypothesizedFunction() : "Behavior support plan"}</span></span>
                                        <span class="b3c-chip">${SpedLabels.planStatus(bp.status())}</span>
                                    </li>
                                @endfor
                                @for (var ev : evaluations)
                                    <li>
                                        <span><strong>${SpedLabels.evaluationType(ev.evaluationType())}</strong> · <span class="b3c-chip">${SpedLabels.evaluationStatus(ev.status())}</span> · Due <span class="b3c-num">${ev.effectiveDueOn() != null ? ev.effectiveDueOn().toString() : "Pending consent"}</span></span>
                                        <a class="app-button app-button--text" href="/students/${student.id()}/sped/evaluations/${ev.id()}">Open evaluation</a>
                                    </li>
                                @endfor
                            </ul>
                        @endif
                    </section>

                    @if (canManageMdr && !canManageSelectedPlan)
                        <div class="tier-manage">
                            <details class="b3c-details">
                                <summary>Save FBA / BIP behavior plan</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="/students/${student.id()}/sped/plans/${selectedPlan.id()}/behavior-plans" class="sped-form-grid">
                                        @template.layout.csrf()
                                        <div class="app-field">
                                            <label class="app-field__label" for="bp-kind">Plan kind</label>
                                            <select id="bp-kind" class="app-field__select" name="planKind" required>
                                                <option value="fba_bip">FBA &amp; BIP</option>
                                                <option value="fba">FBA only</option>
                                                <option value="bip">BIP only</option>
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="bp-status">Status</label>
                                            <select id="bp-status" class="app-field__select" name="status">
                                                <option value="active">Active</option>
                                                <option value="draft">Draft</option>
                                            </select>
                                        </div>
                                        <div class="app-field sped-form-grid__full">
                                            <label class="app-field__label" for="bp-func">Hypothesized function</label>
                                            <input id="bp-func" class="app-field__input" type="text" name="hypothesizedFunction" maxlength="1000">
                                        </div>
                                        <div class="app-field sped-form-grid__full">
                                            <label class="app-field__label" for="bp-prev">Prevention strategies</label>
                                            <textarea id="bp-prev" class="app-field__input app-field__input--multiline" name="preventionStrategies" rows="2"></textarea>
                                        </div>
                                        <div class="app-field sped-form-grid__full">
                                            <label class="app-field__label" for="bp-repl">Replacement behaviors</label>
                                            <textarea id="bp-repl" class="app-field__input app-field__input--multiline" name="replacementBehaviors" rows="2"></textarea>
                                        </div>
                                        <div class="sped-actions-row sped-form-grid__full">
                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "save")Save behavior plan</button>
                                        </div>
                                    </form>
                                </div>
                            </details>
                        </div>
                    @endif

                    <section class="b3c-box b3c-box--flush" aria-labelledby="grants-title">
                        <div class="b3c-box__head"><h2 class="b3c-box__title" id="grants-title">Explicit plan access grants</h2><span class="b3c-box__meta b3c-num">${workspace.accessGrants().size()} ${workspace.accessGrants().size() == 1 ? "grant record" : "grant records"}</span></div>
                        @if (workspace.accessGrants().isEmpty())
                            <p class="b3c-box__empty">No explicit per-plan access grants recorded.</p>
                        @else
                            <div class="b3c-box__scroll">
                                <table class="b3c-table-wide sped-stack" data-no-row-select>
                                    <caption class="b3c-sr-only">Explicit plan access grants</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Staff member</th>
                                            <th scope="col">Grant level</th>
                                            <th scope="col">Status</th>
                                            <th scope="col">Granted by</th>
                                            @if (access.canManageGrants())
                                                <th scope="col"><span class="b3c-sr-only">Action</span></th>
                                            @endif
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var grant : workspace.accessGrants())
                                            <tr>
                                                <td class="admin-list__name" data-label="Staff member"><span data-pii-blur>${grant.userDisplayName()}</span></td>
                                                <td data-label="Grant level">${grant.grantLevelLabel()}</td>
                                                <td data-label="Status">
                                                    @if (grant.isActive())
                                                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                                                    @else
                                                        <span class="b3c-chip b3c-chip--warn">Revoked</span>
                                                    @endif
                                                </td>
                                                <td data-label="Granted by"><span data-pii-blur>${grant.grantedByName() != null ? grant.grantedByName() : "—"}</span></td>
                                                @if (access.canManageGrants())
                                                    <td class="b3c-table-wide__actions" data-label="Action">
                                                        @if (grant.isActive())
                                                            <form method="post" action="/students/${student.id()}/sped/grants/${grant.id()}/revoke" class="sped-inline-form">
                                                                @template.layout.csrf()
                                                                <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                                                <button type="submit" class="tier-open">Revoke</button>
                                                            </form>
                                                        @else
                                                            —
                                                        @endif
                                                    </td>
                                                @endif
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>

                    @if (access.canManageGrants() && !workspace.staffOptions().isEmpty())
                        <div class="tier-manage">
                            <details class="b3c-details">
                                <summary>Grant explicit plan access</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="/students/${student.id()}/sped/grants" class="sped-form-grid">
                                        @template.layout.csrf()
                                        <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                        <div class="app-field">
                                            <label class="app-field__label" for="grant-user">Staff member</label>
                                            <select id="grant-user" class="app-field__select" name="userId" required>
                                                @for (var staff : workspace.staffOptions())
                                                    <option value="${staff.userId()}">${staff.displayName()} (${staff.email()})</option>
                                                @endfor
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="grant-level">Access level</label>
                                            <select id="grant-level" class="app-field__select" name="grantLevel" required>
                                                <option value="accommodations_only">Accommodations Only (Tier 1)</option>
                                                <option value="full_plan">Full Plan (Tier 2)</option>
                                                @if (tier.canViewClinicalNotes())
                                                    <option value="clinical_notes">Clinical Notes (Tier 3)</option>
                                                @endif
                                            </select>
                                        </div>
                                        <div class="sped-actions-row sped-form-grid__full">
                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add")Grant Access</button>
                                        </div>
                                    </form>
                                </div>
                            </details>
                        </div>
                    @endif
                @endif

                <section class="b3c-box" aria-labelledby="sped-custom-forms-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="sped-custom-forms-title">Custom IEP + 504 forms</h2>
                        <span class="b3c-box__meta">
                            <span class="b3c-num">${customForms.size()}</span> ${customForms.size() == 1 ? "form" : "forms"} · <a href="/forms/templates/new?preset=iep_parent_input">Open Visual Form Designer</a>
                        </span>
                    </div>
                    @if (customForms.isEmpty())
                        <p class="tier-empty">No custom forms are attached for this student yet. Start from a ready-made preset in the Visual Form Designer or attach an active template below.</p>
                        <div class="sped-preset-row">
                            <a class="app-button app-button--standard" href="/forms/templates/new?preset=iep_parent_input">IEP Parent Input &amp; Priorities</a>
                            <a class="app-button app-button--standard" href="/forms/templates/new?preset=eval_consent_packet">Special Ed Evaluation Consent</a>
                            <a class="app-button app-button--standard" href="/forms/templates/new?preset=section_504_accommodations">Section 504 Plan Agreement</a>
                            <a class="app-button app-button--standard" href="/forms/templates/new?preset=iep_meeting_excusal">IEP Team Member Excusal</a>
                        </div>
                    @else
                        <div class="sped-goal-list">
                            @for (var f : customForms)
                                <article class="sped-goal-card">
                                    <div class="tier-goal__top">
                                        <span>
                                            <strong>${f.title()}</strong>
                                            <span class="b3c-quiet"> · v<span class="b3c-num">${f.templateVersion()}</span></span>
                                        </span>
                                        <span class="b3c-chip${f.isSigned() ? " b3c-chip--ok" : ("awaiting_family".equals(f.status()) ? " b3c-chip--warn" : "")}">${f.statusLabel()}</span>
                                    </div>
                                    @if (f.staffNotes() != null && !f.staffNotes().isBlank())
                                        <p class="tier-goal__meta"><span data-pii-blur>${f.staffNotes()}</span></p>
                                    @endif
                                    @if (!f.answers().isEmpty())
                                        <ul class="sped-checklist">
                                            @for (var ans : f.answers())
                                                <li>
                                                    <span>${ans.label()}</span>
                                                    <span data-pii-blur><strong>${ans.value()}</strong></span>
                                                </li>
                                            @endfor
                                        </ul>
                                    @endif
                                    <div class="sped-actions-row">
                                        @if (f.isSigned())
                                            <span class="tier-note">
                                                Signed by <strong data-pii-blur>${f.signedByName() != null ? f.signedByName() : "Family"}</strong>@if (f.signerRole() != null && !f.signerRole().isBlank()) (${SpedLabels.humanizeFallback(f.signerRole())})@endif@if (f.signedAt() != null) · <span class="b3c-num">${SpedWeb.formatUtcTimestamp(f.signedAt())}</span>@endif
                                            </span>
                                        @elseif (f.shareWithFamily())
                                            <span class="tier-note">Shared with Family Portal for review and signature.</span>
                                        @else
                                            <span class="tier-note">Staff record only · not yet shared with Family Portal.</span>
                                        @endif
                                        @if (!f.shareWithFamily() && (access.canManageIep() || access.canManage504()))
                                            <form method="post" action="/students/${student.id()}/sped/forms/${f.id()}/share" class="sped-inline-form">
                                                @template.layout.csrf()
                                                @if (selectedPlan != null)
                                                    <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                                @endif
                                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "send")Send to Family Portal</button>
                                            </form>
                                        @endif
                                    </div>
                                </article>
                            @endfor
                        </div>
                    @endif

                    @if (access.canManageIep() || access.canManage504())
                        <div class="tier-manage">
                            <details class="b3c-details">
                                <summary>Attach a Visual Form Designer template</summary>
                                <div class="b3c-details__body">
                                    @if (attachableFormTemplates.isEmpty())
                                        <p class="tier-empty">No active form templates available yet. <a href="/forms/templates/new?preset=iep_parent_input">Create a template in the Visual Form Designer</a>.</p>
                                    @else
                                        <form method="post" action="/students/${student.id()}/sped/forms" class="sped-form-grid">
                                            @template.layout.csrf()
                                            @if (selectedPlan != null)
                                                <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                            @endif
                                            <div class="app-field sped-form-grid__full">
                                                <label class="app-field__label" for="sped-custom-form-template">Form template</label>
                                                <select id="sped-custom-form-template" class="app-field__select" name="templateId" required>
                                                    @for (var t : attachableFormTemplates)
                                                        <option value="${t.templateId()}">${t.title()}@if (t.spedRecommended()) (SpEd preset)@endif</option>
                                                    @endfor
                                                </select>
                                            </div>
                                            <div class="app-field sped-form-grid__full">
                                                <label class="app-field__label" for="sped-custom-form-notes">Staff notes (optional)</label>
                                                <textarea id="sped-custom-form-notes" class="app-field__input app-field__input--multiline" name="staffNotes" rows="2" maxlength="1000"></textarea>
                                            </div>
                                            <label class="app-check sped-form-grid__full">
                                                <input class="app-check__input" type="checkbox" name="shareWithFamily" value="true">
                                                <span>Send directly to Family / Student Portal for signature</span>
                                            </label>
                                            <div class="sped-actions-row sped-form-grid__full">
                                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Attach Form</button>
                                            </div>
                                        </form>
                                    @endif
                                </div>
                            </details>
                        </div>
                    @endif
                </section>

                <section class="b3c-box b3c-box--flush" aria-labelledby="sped-linked-docs-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="sped-linked-docs-title">Signed IEP &amp; 504 consent documents</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${linkedDocuments.size()}</span> ${linkedDocuments.size() == 1 ? "document" : "documents"} · <a href="/students/${student.id()}/documents?category=iep_consent">Manage in cumulative folder</a></span>
                    </div>
                    @if (linkedDocuments.isEmpty())
                        <p class="b3c-box__empty">No signed IEP consent or Section 504 documents linked yet.</p>
                    @else
                        <ul class="sped-checklist">
                            @for (var doc : linkedDocuments)
                                <li>
                                    <span>
                                        <strong data-pii-blur>${doc.title()}</strong>
                                        · <span class="b3c-chip b3c-chip--plan">${doc.categoryLabel()}</span>
                                        @if (doc.documentDate() != null) · <span class="b3c-num">${doc.documentDate().toString()}</span>@endif
                                    </span>
                                    <a class="app-button app-button--text" href="/students/${student.id()}/documents?category=${doc.categoryKey()}">View in folder</a>
                                </li>
                            @endfor
                        </ul>
                    @endif
                </section>

                @if (access.canManageIep() || access.canManage504())
                    <div class="b3c-sec-head">
                        <span>Start a new support plan</span>
                        <span class="b3c-sec-meta">Audited write</span>
                    </div>
                    <div class="tier-manage">
                        <details class="b3c-details" open="${selectedPlan == null}">
                            <summary>Create new IEP or Section 504 plan</summary>
                            <div class="b3c-details__body">
                                <form method="post" action="/students/${student.id()}/sped/plans" class="sped-form-grid">
                                    @template.layout.csrf()
                                    <div class="app-field">
                                        <label class="app-field__label" for="new-plan-type">Plan type</label>
                                        <select id="new-plan-type" class="app-field__select" name="planType" required>
                                            @if (access.canManageIep())
                                                <option value="iep">IEP</option>
                                            @endif
                                            @if (access.canManage504() || access.canManageIep())
                                                <option value="plan_504">Section 504</option>
                                            @endif
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="new-plan-status">Initial status</label>
                                        <select id="new-plan-status" class="app-field__select" name="status">
                                            <option value="draft">Draft</option>
                                            <option value="active">Active</option>
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="new-plan-effective">Effective date</label>
                                        <input id="new-plan-effective" class="app-field__input b3c-num" type="date" name="effectiveOn">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="new-plan-review">Annual review due</label>
                                        <input id="new-plan-review" class="app-field__input b3c-num" type="date" name="annualReviewDueOn">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="new-plan-reeval">Re-evaluation due</label>
                                        <input id="new-plan-reeval" class="app-field__input b3c-num" type="date" name="reevalDueOn">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="new-plan-disability">Primary disability</label>
                                        @if (!disabilityCategories.isEmpty())
                                            <select id="new-plan-disability" class="app-field__select" name="primaryDisabilityCode">
                                                <option value="">Not specified / Section 504</option>
                                                @for (var cat : disabilityCategories)
                                                    <option value="${cat.code()}">${cat.code()} — ${cat.label()}</option>
                                                @endfor
                                            </select>
                                        @else
                                            <input id="new-plan-disability" class="app-field__input" type="text" name="primaryDisabilityCode" maxlength="20">
                                        @endif
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="new-plan-lre">LRE setting</label>
                                        @if (!lreSettings.isEmpty())
                                            <select id="new-plan-lre" class="app-field__select" name="lreCode">
                                                <option value="">Not specified</option>
                                                @for (var lre : lreSettings)
                                                    <option value="${lre.code()}">${lre.label()}</option>
                                                @endfor
                                            </select>
                                        @else
                                            <input id="new-plan-lre" class="app-field__input" type="text" name="lreCode" maxlength="20">
                                        @endif
                                    </div>
                                    <div class="sped-actions-row sped-form-grid__full">
                                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Create Plan</button>
                                    </div>
                                </form>
                            </div>
                        </details>
                    </div>
                @endif
            @endif
        </div>
    `
)
