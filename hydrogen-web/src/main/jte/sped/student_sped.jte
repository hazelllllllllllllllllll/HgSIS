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
@import org.hydrogen.domain.sped.StudentSpedWorkspace
@import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.DisabilityCategorySpec
@import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.LreSettingSpec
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
!{var access = workspace.access();}
!{var tier = access.tier();}
!{var selectedPlan = workspace.selectedPlan();}
!{var sharedByCategory = new java.util.LinkedHashMap<String, java.util.List<org.hydrogen.domain.sped.PlanAccommodation>>();}
!{var homeOnly = new java.util.ArrayList<org.hydrogen.domain.sped.PlanAccommodation>();}
!{for (var a : workspace.accommodations()) {
    if (!tier.canViewFullPlan() || a.appliesToHostSchools()) {
        sharedByCategory.computeIfAbsent(a.categoryLabel(), k -> new java.util.ArrayList<>()).add(a);
    } else {
        homeOnly.add(a);
    }
}}
!{final int sharedCount = sharedByCategory.values().stream().mapToInt(java.util.List::size).sum();}
<%-- Strict 3-tier student Special Education workspace. Tier 1 teachers see ONLY the Accommodations card and zero
     Tier 2/3 DOM elements. Tier 2+ sees full structured IEP/504 sections, benchmarks, transition, meetings,
     7-element PWNs, safeguards, consents, FBA/BIP, and linked evaluations. Tier 3A sees the locked teal card. --%>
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
                    <span class="b3c-chip b3c-chip--plan">${selectedPlan.planTypeLabel()}</span>
                @endif
            `,
            actions = @`
                @if (selectedPlan != null && tier.canViewFullPlan())
                    <a class="app-button app-button--standard" href="/students/${student.id()}/sped/plans/${selectedPlan.id()}/pdf">@template.layout.icon(name = "download")Download ${selectedPlan.planTypeLabel()} PDF Packet</a>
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
                            <a href="/students/${student.id()}/sped?planId=${p.id()}" aria-current="${selectedPlan != null && p.id() == selectedPlan.id() ? "page" : null}">${p.planTypeLabel()} · ${p.statusLabel()} (#${p.id()})</a>
                        @endfor
                    </nav>
                @endif

                @if (selectedPlan == null)
                    <p class="b3c-note">No support plans are currently on file for this student.</p>
                @else
                    <p class="tier-planbar">
                        <span><strong>${selectedPlan.planTypeLabel()}</strong> · Plan <span class="b3c-num">#${selectedPlan.id()}</span></span>
                        <span class="b3c-chip${selectedPlan.isActive() ? " b3c-chip--ok" : " b3c-chip--warn"}">@template.layout.icon(name = selectedPlan.isActive() ? "check" : "schedule")${selectedPlan.statusLabel()}</span>
                        @if (planSections != null)
                            !{String consentLabel = planSections.parentConsentStatus() == null || planSections.parentConsentStatus().isBlank() ? "Pending" : Character.toUpperCase(planSections.parentConsentStatus().charAt(0)) + planSections.parentConsentStatus().substring(1).replace('_', ' ');}
                            <span class="b3c-chip">Consent: ${consentLabel}</span>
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
                                                    @if (access.canManagePlanType(selectedPlan.planType()))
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
                                <h2 class="tier__title" id="tier-2-title">Full plan</h2>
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
                                        <span data-pii-blur>${selectedPlan.primaryDisabilityCode() != null ? selectedPlan.primaryDisabilityCode() : "Not on file"}</span>
                                        <span class="b3c-quiet">· LRE <span data-pii-blur>${selectedPlan.lreCode() != null ? selectedPlan.lreCode() : "Not on file"}</span></span>
                                    </dd>
                                    @if (planSections != null)
                                        <dt>Gen ed %</dt>
                                        <dd class="b3c-num">${planSections.lreGenEdPct() != null ? planSections.lreGenEdPct().toPlainString() + "%" : "Not on file"}</dd>
                                        <dt>ESY / Transport</dt>
                                        <dd>${planSections.esyRequired() ? "ESY required" : "ESY not required"} · ${planSections.specializedTransportationRequired() ? "Specialized transport" : "Standard transport"}</dd>
                                    @endif
                                </dl>

                                @if (!homeOnly.isEmpty())
                                    <p class="tier-label">Accommodations kept at the home school · ${homeOnly.size()}</p>
                                    <ul class="tier-acc">
                                        @for (var acc : homeOnly)
                                            <li>
                                                @template.layout.icon(name = "lock")<span>${acc.description()}<small class="b3c-quiet"> · ${acc.categoryLabel()}</small></span>
                                                @if (access.canManagePlanType(selectedPlan.planType()))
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

                                <p class="tier-label">Goals · ${workspace.goals().size()}</p>
                                @if (workspace.goals().isEmpty())
                                    <p class="tier-empty">No measurable annual goals recorded on this plan yet.</p>
                                @else
                                    @for (var g : workspace.goals())
                                        !{var benches = goalBenchmarks.getOrDefault(g.id(), List.of());}
                                        <div class="tier-goal">
                                            <div class="tier-goal__top">
                                                <span><strong>${g.domain()}</strong> · <span data-pii-blur>${g.goalText()}</span></span>
                                                <span>${g.progressStatus() != null ? g.progressStatus() : "In progress"}</span>
                                            </div>
                                            <p class="tier-goal__meta">Baseline <span data-pii-blur>${g.baseline() != null ? g.baseline() : "—"}</span> · Target <span data-pii-blur>${g.targetCriteria() != null ? g.targetCriteria() : "—"}</span>@if (g.targetDate() != null) · by <span class="b3c-num">${g.targetDate().toString()}</span>@endif</p>
                                            @if (!benches.isEmpty())
                                                <ul class="sped-checklist">
                                                    @for (var b : benches)
                                                        !{String benchStatus = b.status() == null || b.status().isBlank() ? "" : Character.toUpperCase(b.status().charAt(0)) + b.status().substring(1).replace('_', ' ');}
                                                        <li>
                                                            <span><b class="b3c-num">#${b.sequenceNumber()}</b> <span data-pii-blur>${b.benchmarkText()}</span></span>
                                                            <span class="b3c-chip">${benchStatus}@if (b.targetDate() != null) · <span class="b3c-num">${b.targetDate().toString()}</span>@endif</span>
                                                        </li>
                                                    @endfor
                                                </ul>
                                            @endif
                                        </div>
                                    @endfor
                                @endif

                                <p class="tier-label tier-label--gap">Related services · ${workspace.serviceLogs().size()}</p>
                                @if (workspace.serviceLogs().isEmpty())
                                    <p class="tier-empty">No related services or service minutes recorded on this plan yet.</p>
                                @else
                                    <ul class="tier-svc">
                                        @for (var svc : workspace.serviceLogs())
                                            <li>
                                                <strong>${svc.serviceType()}</strong> <span class="b3c-quiet">· <span class="b3c-num">${svc.minutesPerPeriod().toPlainString()}</span> min ${svc.frequencyLabel()}</span>
                                                <small>${svc.providerRole() != null ? svc.providerRole() : "—"} · ${svc.setting() != null ? svc.setting() : "—"}</small>
                                            </li>
                                        @endfor
                                    </ul>
                                @endif
                            </div>
                            <div class="tier__foot"><span>${workspace.goals().size()} goal@if (workspace.goals().size() != 1)s@endif · ${workspace.serviceLogs().size()} service@if (workspace.serviceLogs().size() != 1)s@endif</span></div>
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

                    @if (planSections != null)
                        <section class="b3c-box" aria-labelledby="plaafp-sections-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="plaafp-sections-title">Structured IEP / 504 sections, PLAAFP, LRE, ESY &amp; transition</h2>
                                <span class="b3c-box__meta">Tier 2 structured document</span>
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
                                    <dt>State assessment pathway</dt>
                                    !{String assessLabel = switch (planSections.stateAssessmentPathway() != null ? planSections.stateAssessmentPathway() : "") {
                                        case "standard_without_accomm" -> "Standard without accommodations";
                                        case "standard_with_accomm" -> "Standard with accommodations";
                                        case "mi_access_functional" -> "MI-Access Functional";
                                        case "mi_access_supported" -> "MI-Access Supported";
                                        case "mi_access_participation" -> "MI-Access Participation";
                                        case "exempt_not_tested_grade" -> "Exempt (non-tested grade)";
                                        case "" -> "Not on file";
                                        default -> Character.toUpperCase(planSections.stateAssessmentPathway().charAt(0)) + planSections.stateAssessmentPathway().substring(1).replace('_', ' ');
                                    };}
                                    <dd>${assessLabel}</dd>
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

                            @if (access.canManagePlanType(selectedPlan.planType()))
                                <details class="b3c-details">
                                    <summary>Edit structured IEP / 504 sections, PLAAFP, LRE, ESY &amp; transition</summary>
                                    <div class="b3c-details__body">
                                <form method="post" action="/students/${student.id()}/sped/plans/${selectedPlan.id()}/sections" class="sped-form-grid">
                                    @template.layout.csrf()
                                    <input type="hidden" name="esyRequiredPresent" value="1">
                                    <input type="hidden" name="specializedTransportationPresent" value="1">
                                    <input type="hidden" name="transitionRequiredPresent" value="1">
                                    <div class="app-field">
                                        <label class="app-field__label" for="sec-primary-dis">Primary disability code</label>
                                        <input id="sec-primary-dis" class="app-field__input" type="text" name="primaryDisabilityCode" maxlength="20" value="${planSections.primaryDisabilityCode() != null ? planSections.primaryDisabilityCode() : ""}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="sec-lre-code">LRE code</label>
                                        <input id="sec-lre-code" class="app-field__input" type="text" name="lreCode" maxlength="20" value="${planSections.lreCode() != null ? planSections.lreCode() : ""}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="sec-lre-pct">General education %</label>
                                        <input id="sec-lre-pct" class="app-field__input b3c-num" type="number" step="0.01" min="0" max="100" name="lreGenEdPct" value="${planSections.lreGenEdPct() != null ? planSections.lreGenEdPct().toPlainString() : ""}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="sec-assess-path">State assessment pathway</label>
                                        <select id="sec-assess-path" class="app-field__select" name="stateAssessmentPathway">
                                            <option value="">Not specified</option>
                                            <option value="standard_without_accomm" selected="${"standard_without_accomm".equals(planSections.stateAssessmentPathway())}">Standard without accommodations</option>
                                            <option value="standard_with_accomm" selected="${"standard_with_accomm".equals(planSections.stateAssessmentPathway())}">Standard with accommodations</option>
                                            <option value="mi_access_functional" selected="${"mi_access_functional".equals(planSections.stateAssessmentPathway())}">MI-Access Functional</option>
                                            <option value="mi_access_supported" selected="${"mi_access_supported".equals(planSections.stateAssessmentPathway())}">MI-Access Supported</option>
                                            <option value="mi_access_participation" selected="${"mi_access_participation".equals(planSections.stateAssessmentPathway())}">MI-Access Participation</option>
                                            <option value="exempt_not_tested_grade" selected="${"exempt_not_tested_grade".equals(planSections.stateAssessmentPathway())}">Exempt (non-tested grade)</option>
                                        </select>
                                    </div>
                                    <div class="app-field sped-form-grid__full">
                                        <label class="app-field__label" for="sec-plaafp-acad">Academic PLAAFP</label>
                                        <textarea id="sec-plaafp-acad" class="app-field__input app-field__input--multiline" name="plaafpAcademic" rows="2">${planSections.plaafpAcademic() != null ? planSections.plaafpAcademic() : ""}</textarea>
                                    </div>
                                    <div class="app-field sped-form-grid__full">
                                        <label class="app-field__label" for="sec-plaafp-func">Functional PLAAFP</label>
                                        <textarea id="sec-plaafp-func" class="app-field__input app-field__input--multiline" name="plaafpFunctional" rows="2">${planSections.plaafpFunctional() != null ? planSections.plaafpFunctional() : ""}</textarea>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="sec-plaafp-strengths">Student strengths</label>
                                        <textarea id="sec-plaafp-strengths" class="app-field__input app-field__input--multiline" name="plaafpStudentStrengths" rows="2">${planSections.plaafpStudentStrengths() != null ? planSections.plaafpStudentStrengths() : ""}</textarea>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="sec-plaafp-parent">Parent input</label>
                                        <textarea id="sec-plaafp-parent" class="app-field__input app-field__input--multiline" name="plaafpParentInput" rows="2">${planSections.plaafpParentInput() != null ? planSections.plaafpParentInput() : ""}</textarea>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="sec-special-factors">Special factors</label>
                                        <input id="sec-special-factors" class="app-field__input" type="text" name="specialFactorsJson" value="${planSections.specialFactorsJson() != null ? planSections.specialFactorsJson() : "{}"}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="sec-esy-rationale">ESY rationale</label>
                                        <input id="sec-esy-rationale" class="app-field__input" type="text" name="esyRationale" maxlength="1000" value="${planSections.esyRationale() != null ? planSections.esyRationale() : ""}">
                                    </div>
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" name="esyRequired" value="true" checked="${planSections.esyRequired()}">
                                        <span>Extended School Year (ESY) required</span>
                                    </label>
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" name="specializedTransportationRequired" value="true" checked="${planSections.specializedTransportationRequired()}">
                                        <span>Specialized transportation required</span>
                                    </label>
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" name="transitionRequired" value="true" checked="${planSections.transitionRequired()}">
                                        <span>Secondary transition plan active (Age 14/16+)</span>
                                    </label>
                                    <div class="app-field">
                                        <label class="app-field__label" for="sec-trans-edu">Postsecondary education goal</label>
                                        <input id="sec-trans-edu" class="app-field__input" type="text" name="postsecondaryEducationGoal" maxlength="1000" value="${transitionPlan != null && transitionPlan.postsecondaryEducationGoal() != null ? transitionPlan.postsecondaryEducationGoal() : ""}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="sec-trans-emp">Postsecondary employment goal</label>
                                        <input id="sec-trans-emp" class="app-field__input" type="text" name="postsecondaryEmploymentGoal" maxlength="1000" value="${transitionPlan != null && transitionPlan.postsecondaryEmploymentGoal() != null ? transitionPlan.postsecondaryEmploymentGoal() : ""}">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="sec-rights-date">Transfer of rights notified date</label>
                                        <input id="sec-rights-date" class="app-field__input b3c-num" type="date" name="transferOfRightsNotifiedOn" value="${planSections.transferOfRightsNotifiedOn() != null ? planSections.transferOfRightsNotifiedOn().toString() : ""}">
                                    </div>
                                    <div class="sped-actions-row sped-form-grid__full">
                                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save structured sections</button>
                                    </div>
                                </form>
                                    </div>
                                </details>
                            @endif
                        </section>
                    @endif

                    @if (access.canManagePlanType(selectedPlan.planType()) || (access.canManageGrants() && !workspace.staffOptions().isEmpty()))
                        <div class="b3c-sec-head">
                            <span>Manage this plan</span>
                            <span class="b3c-sec-meta">Each change is audited</span>
                        </div>
                        <div class="tier-manage">
                            @if (access.canManagePlanType(selectedPlan.planType()))
                                <details class="b3c-details">
                                    <summary>Add accommodation</summary>
                                    <div class="b3c-details__body">
                                        <form method="post" action="/students/${student.id()}/sped/accommodations" class="sx-form-block">
                                            @template.layout.csrf()
                                            <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                            <label for="acc-category">Category</label>
                                            <select id="acc-category" name="category" required>
                                                <option value="instructional">Instructional</option>
                                                <option value="testing">Testing</option>
                                                <option value="behavioral">Behavioral</option>
                                                <option value="assistive_tech">Assistive Tech</option>
                                                <option value="environmental">Environmental</option>
                                            </select>
                                            <label for="acc-desc">Description</label>
                                            <input id="acc-desc" type="text" name="description" maxlength="1000" required>
                                            <label>
                                                <input type="checkbox" name="appliesToHostSchools" value="true" checked>
                                                Applies to host and visiting schools
                                            </label>
                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add") Add Accommodation</button>
                                        </form>
                                    </div>
                                </details>

                                <details class="b3c-details">
                                    <summary>Add annual goal</summary>
                                    <div class="b3c-details__body">
                                        <form method="post" action="/students/${student.id()}/sped/goals" class="sx-form-block">
                                            @template.layout.csrf()
                                            <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                            <label for="goal-domain">Domain</label>
                                            <input id="goal-domain" type="text" name="domain" maxlength="80" placeholder="Reading, Math, Behavior..." required>
                                            <label for="goal-text">Goal statement</label>
                                            <textarea id="goal-text" name="goalText" rows="2" maxlength="2000" required></textarea>
                                            <label for="goal-baseline">Baseline</label>
                                            <input id="goal-baseline" type="text" name="baseline" maxlength="1000">
                                            <label for="goal-target">Target criteria</label>
                                            <input id="goal-target" type="text" name="targetCriteria" maxlength="1000">
                                            <label for="goal-date">Target date</label>
                                            <input id="goal-date" type="date" name="targetDate">
                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add") Add Goal</button>
                                        </form>
                                    </div>
                                </details>

                                @if (!workspace.goals().isEmpty())
                                    <details class="b3c-details">
                                        <summary>Add short-term benchmark</summary>
                                        <div class="b3c-details__body">
                                            <form method="post" action="/students/${student.id()}/sped/goals/${workspace.goals().getFirst().id()}/benchmarks" class="sx-form-block">
                                                @template.layout.csrf()
                                                <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                                <label for="bench-goal">Annual goal</label>
                                                <select id="bench-goal" name="goalId" required>
                                                    @for (var g : workspace.goals())
                                                        <option value="${g.id()}">${g.domain()} · ${g.goalText().length() > 60 ? g.goalText().substring(0, 60) + "…" : g.goalText()}</option>
                                                    @endfor
                                                </select>
                                                <label for="bench-seq">Sequence</label>
                                                <input id="bench-seq" type="number" min="1" name="sequenceNumber" value="1" required>
                                                <label for="bench-text">Benchmark objective</label>
                                                <textarea id="bench-text" name="benchmarkText" rows="2" maxlength="1000" required></textarea>
                                                <label for="bench-criteria">Target criteria</label>
                                                <input id="bench-criteria" type="text" name="targetCriteria" maxlength="500">
                                                <label for="bench-date">Target date</label>
                                                <input id="bench-date" type="date" name="targetDate">
                                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add") Add Benchmark</button>
                                            </form>
                                        </div>
                                    </details>
                                @endif

                                <details class="b3c-details">
                                    <summary>Add related service</summary>
                                    <div class="b3c-details__body">
                                        <form method="post" action="/students/${student.id()}/sped/service-logs" class="sx-form-block">
                                            @template.layout.csrf()
                                            <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                            <label for="svc-type">Service type</label>
                                            <input id="svc-type" type="text" name="serviceType" maxlength="100" placeholder="Speech-Language Therapy" required>
                                            <label for="svc-role">Provider role</label>
                                            <input id="svc-role" type="text" name="providerRole" maxlength="100" placeholder="SLP">
                                            <label for="svc-minutes">Minutes per period</label>
                                            <input id="svc-minutes" type="number" step="0.25" min="0" name="minutesPerPeriod" required>
                                            <label for="svc-freq">Frequency</label>
                                            <select id="svc-freq" name="frequencyUnit" required>
                                                <option value="week">Per Week</option>
                                                <option value="month">Per Month</option>
                                                <option value="grading_period">Per Grading Period</option>
                                            </select>
                                            <label for="svc-setting">Setting</label>
                                            <input id="svc-setting" type="text" name="setting" maxlength="100" placeholder="Resource Room">
                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add") Add Service Minutes</button>
                                        </form>
                                    </div>
                                </details>
                            @endif

                            @if (access.canManageGrants() && !workspace.staffOptions().isEmpty())
                                <details class="b3c-details">
                                    <summary>Grant explicit plan access</summary>
                                    <div class="b3c-details__body">
                                        <form method="post" action="/students/${student.id()}/sped/grants" class="sx-form-block">
                                            @template.layout.csrf()
                                            <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                            <label for="grant-user">Staff member</label>
                                            <select id="grant-user" name="userId" required>
                                                @for (var staff : workspace.staffOptions())
                                                    <option value="${staff.userId()}">${staff.displayName()} (${staff.email()})</option>
                                                @endfor
                                            </select>
                                            <label for="grant-level">Access level</label>
                                            <select id="grant-level" name="grantLevel" required>
                                                <option value="accommodations_only">Accommodations Only (Tier 1)</option>
                                                <option value="full_plan">Full Plan (Tier 2)</option>
                                                @if (tier.canViewClinicalNotes())
                                                    <option value="clinical_notes">Clinical Notes (Tier 3)</option>
                                                @endif
                                            </select>
                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add") Grant Access</button>
                                        </form>
                                    </div>
                                </details>
                            @endif
                        </div>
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
                                <table class="b3c-table-wide sped-stack">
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
                                            !{String pwnCat = pwn.noticeActionCategory() == null || pwn.noticeActionCategory().isBlank() ? "" : Character.toUpperCase(pwn.noticeActionCategory().charAt(0)) + pwn.noticeActionCategory().substring(1).replace('_', ' ');}
                                            <tr>
                                                <td class="b3c-num" data-label="Notice">PWN-${pwn.id()}</td>
                                                <td data-label="Category">${pwnCat}</td>
                                                <td data-label="Language"><span class="b3c-chip">${pwn.languageCode()}</span></td>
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
                                                        <a class="app-button app-button--text" href="/students/${student.id()}/sped/pwn/${pwn.id()}/print">@template.layout.icon(name = "article")Print (${pwn.languageCode()})</a>
                                                    @endif
                                                </td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>

                    @if (canManageNotices)
                        <div class="tier-manage">
                            <details class="b3c-details">
                                <summary>Draft 7-element Prior Written Notice</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="/students/${student.id()}/sped/pwn" class="sx-form-block">
                                        @template.layout.csrf()
                                        <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                        <label for="pwn-cat">Notice action category</label>
                                        <select id="pwn-cat" name="noticeActionCategory" required>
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
                                        <label for="pwn-lang">Language</label>
                                        <select id="pwn-lang" name="languageCode">
                                            <option value="en">English (PDF + Print)</option>
                                            <option value="es">Español (PDF + Print)</option>
                                            <option value="ar">العربية (RTL Print)</option>
                                            <option value="bn">বাংলা (UTF-8 Print)</option>
                                        </select>
                                        <label for="pwn-1">1. Action proposed or refused</label>
                                        <textarea id="pwn-1" name="actionProposedOrRefused" rows="2" required></textarea>
                                        <label for="pwn-2">2. Explanation why</label>
                                        <textarea id="pwn-2" name="explanationWhy" rows="2" required></textarea>
                                        <label for="pwn-3">3. Evaluation procedures, tests, or records used as basis</label>
                                        <textarea id="pwn-3" name="evaluationBasis" rows="2" required></textarea>
                                        <label for="pwn-4">4. Other options considered and rejected</label>
                                        <textarea id="pwn-4" name="otherOptionsConsidered" rows="2" required></textarea>
                                        <label for="pwn-5">5. Other relevant factors</label>
                                        <textarea id="pwn-5" name="otherRelevantFactors" rows="2"></textarea>
                                        <label for="pwn-6">6. Procedural safeguards statement</label>
                                        <textarea id="pwn-6" name="safeguardsStatement" rows="2" required>Parents of a child with a disability have protection under IDEA procedural safeguards.</textarea>
                                        <label for="pwn-7">7. Sources for parents to contact for assistance</label>
                                        <textarea id="pwn-7" name="parentAssistanceContacts" rows="2" required>District Special Education Desk and Michigan Alliance for Families.</textarea>
                                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "edit_note")Save PWN draft</button>
                                    </form>
                                </div>
                            </details>

                            <details class="b3c-details">
                                <summary>Schedule compliance meeting</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="/students/${student.id()}/sped/meetings" class="sx-form-block">
                                        @template.layout.csrf()
                                        <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                        <label for="mtg-type">Meeting type</label>
                                        <select id="mtg-type" name="meetingType" required>
                                            <option value="annual_iep">Annual IEP</option>
                                            <option value="initial_iep">Initial IEP</option>
                                            <option value="iep_amendment">IEP amendment</option>
                                            <option value="reeval_reed">REED review</option>
                                            <option value="met_eligibility">MET eligibility</option>
                                            <option value="mdr">MDR</option>
                                            <option value="section_504_initial">Section 504 initial</option>
                                            <option value="section_504_review">Section 504 review</option>
                                        </select>
                                        <label for="mtg-start">Scheduled start (UTC)</label>
                                        <input id="mtg-start" type="datetime-local" name="scheduledStartUtc" required>
                                        <label for="mtg-loc">Location or mode</label>
                                        <input id="mtg-loc" type="text" name="locationOrMode" maxlength="200" required>
                                        <label for="mtg-interp">Interpreter language (optional)</label>
                                        <input id="mtg-interp" type="text" name="interpreterLanguageCode" maxlength="16" placeholder="es, ar, bn">
                                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "calendar_month")Schedule meeting</button>
                                    </form>
                                </div>
                            </details>

                            <details class="b3c-details">
                                <summary>Log Procedural Safeguards delivery</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="/students/${student.id()}/sped/safeguards" class="sx-form-block">
                                        @template.layout.csrf()
                                        <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                        <label for="sg-trigger">Trigger event</label>
                                        <select id="sg-trigger" name="triggerEvent" required>
                                            <option value="annual_notice">Annual notice</option>
                                            <option value="initial_referral">Initial referral</option>
                                            <option value="discipline_removal">Discipline removal</option>
                                            <option value="parent_request">Parent request</option>
                                            <option value="transfer_of_rights">Transfer of rights</option>
                                            <option value="due_process_complaint">Due process complaint</option>
                                        </select>
                                        <label for="sg-method">Delivery method</label>
                                        <select id="sg-method" name="deliveryMethod" required>
                                            <option value="portal">Portal</option>
                                            <option value="in_person_meeting">In-person meeting</option>
                                            <option value="postal_mail">Postal mail</option>
                                            <option value="email">Email</option>
                                        </select>
                                        <label for="sg-lang">Language</label>
                                        <select id="sg-lang" name="languageCode">
                                            <option value="en">English</option>
                                            <option value="es">Español</option>
                                            <option value="ar">العربية</option>
                                            <option value="bn">বাংলা</option>
                                        </select>
                                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "assignment_turned_in")Log safeguards</button>
                                    </form>
                                </div>
                            </details>

                            <details class="b3c-details">
                                <summary>Record wet-ink consent signature</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="/students/${student.id()}/sped/consents/wet-ink" class="sx-form-block">
                                        @template.layout.csrf()
                                        <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                        <label for="wi-purpose">Consent purpose</label>
                                        <select id="wi-purpose" name="consentPurpose" required>
                                            <option value="initial_iep_services">Initial IEP services</option>
                                            <option value="annual_iep_ack">Annual IEP acknowledgment</option>
                                            <option value="section_504_plan">Section 504 plan</option>
                                            <option value="initial_evaluation">Initial evaluation</option>
                                            <option value="reevaluation">Re-evaluation</option>
                                            <option value="team_member_excusal">Team member excusal</option>
                                        </select>
                                        <label for="wi-decision">Decision</label>
                                        <select id="wi-decision" name="decision" required>
                                            <option value="consented">Consented</option>
                                            <option value="partial_consent">Partial consent</option>
                                            <option value="declined">Declined</option>
                                            <option value="acknowledged">Acknowledged</option>
                                        </select>
                                        <label for="wi-role">Signer role</label>
                                        <select id="wi-role" name="signerRole" required>
                                            <option value="guardian">Guardian</option>
                                            <option value="adult_student">Adult student (18+)</option>
                                            <option value="surrogate_parent">Surrogate parent</option>
                                            <option value="court_guardian">Court guardian</option>
                                        </select>
                                        <label for="wi-name">Signer full legal name</label>
                                        <input id="wi-name" type="text" name="typedSignatureName" maxlength="200" required>
                                        <label for="wi-doc">Document attestation text</label>
                                        <textarea id="wi-doc" name="documentText" rows="2" required>Signed written consent received on paper form.</textarea>
                                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "verified")Record wet-ink consent</button>
                                    </form>
                                </div>
                            </details>
                        </div>
                    @endif

                    @if (!meetings.isEmpty() || !safeguards.isEmpty() || !consents.isEmpty())
                        <section class="b3c-box" aria-labelledby="compliance-ledger-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="compliance-ledger-title">Meetings, safeguards &amp; consent signatures</h2>
                                <span class="b3c-box__meta b3c-num">${meetings.size()} ${meetings.size() == 1 ? "meeting" : "meetings"} · ${safeguards.size()} safeguards · ${consents.size()} ${consents.size() == 1 ? "consent" : "consents"}</span>
                            </div>
                            <dl class="sped-dl">
                                <div>
                                    <dt>Scheduled meetings</dt>
                                    <dd class="b3c-num">${meetings.size()}</dd>
                                </div>
                                <div>
                                    <dt>Safeguards logged</dt>
                                    <dd class="b3c-num">${safeguards.size()}</dd>
                                </div>
                                <div>
                                    <dt>Consent signatures</dt>
                                    <dd class="b3c-num">${consents.size()}</dd>
                                </div>
                            </dl>
                        </section>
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
                                    !{String bpKindLabel = switch (bp.planKind() != null ? bp.planKind() : "") {
                                        case "fba_bip" -> "FBA & BIP";
                                        case "fba" -> "FBA";
                                        case "bip" -> "BIP";
                                        default -> bp.planKind() != null ? bp.planKind().replace('_', ' ') : "";
                                    };
                                    String bpStatusLabel = bp.status() == null || bp.status().isBlank() ? "" : Character.toUpperCase(bp.status().charAt(0)) + bp.status().substring(1).replace('_', ' ');}
                                    <li>
                                        <span><strong>${bpKindLabel}</strong> · <span data-pii-blur>${bp.hypothesizedFunction() != null ? bp.hypothesizedFunction() : "Behavior support plan"}</span></span>
                                        <span class="b3c-chip">${bpStatusLabel}</span>
                                    </li>
                                @endfor
                                @for (var ev : evaluations)
                                    !{String evTypeLabel = ev.evaluationType() == null || ev.evaluationType().isBlank() ? "" : Character.toUpperCase(ev.evaluationType().charAt(0)) + ev.evaluationType().substring(1).replace('_', ' ');}
                                    <li>
                                        <span><strong>${evTypeLabel}</strong> · Due <span class="b3c-num">${ev.effectiveDueOn() != null ? ev.effectiveDueOn().toString() : "Pending consent"}</span></span>
                                        <a class="app-button app-button--text" href="/students/${student.id()}/sped/evaluations/${ev.id()}">Open evaluation</a>
                                    </li>
                                @endfor
                            </ul>
                        @endif
                    </section>

                    @if (canManageMdr || access.canManagePlanType(selectedPlan.planType()))
                        <div class="tier-manage">
                            <details class="b3c-details">
                                <summary>Save FBA / BIP behavior plan</summary>
                                <div class="b3c-details__body">
                                    <form method="post" action="/students/${student.id()}/sped/plans/${selectedPlan.id()}/behavior-plans" class="sx-form-block">
                                        @template.layout.csrf()
                                        <label for="bp-kind">Plan kind</label>
                                        <select id="bp-kind" name="planKind" required>
                                            <option value="fba_bip">FBA &amp; BIP</option>
                                            <option value="fba">FBA only</option>
                                            <option value="bip">BIP only</option>
                                        </select>
                                        <label for="bp-status">Status</label>
                                        <select id="bp-status" name="status">
                                            <option value="active">Active</option>
                                            <option value="draft">Draft</option>
                                        </select>
                                        <label for="bp-func">Hypothesized function</label>
                                        <input id="bp-func" type="text" name="hypothesizedFunction" maxlength="1000">
                                        <label for="bp-prev">Prevention strategies</label>
                                        <textarea id="bp-prev" name="preventionStrategies" rows="2"></textarea>
                                        <label for="bp-repl">Replacement behaviors</label>
                                        <textarea id="bp-repl" name="replacementBehaviors" rows="2"></textarea>
                                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "save")Save behavior plan</button>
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
                                <table class="b3c-table-wide">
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
                                                <td class="admin-list__name"><span data-pii-blur>${grant.userDisplayName()}</span></td>
                                                <td>${grant.grantLevelLabel()}</td>
                                                <td>
                                                    @if (grant.isActive())
                                                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                                                    @else
                                                        <span class="b3c-chip b3c-chip--warn">Revoked</span>
                                                    @endif
                                                </td>
                                                <td><span data-pii-blur>${grant.grantedByName() != null ? grant.grantedByName() : "—"}</span></td>
                                                @if (access.canManageGrants())
                                                    <td class="b3c-table-wide__actions">
                                                        @if (grant.isActive())
                                                            <form method="post" action="/students/${student.id()}/sped/grants/${grant.id()}/revoke">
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
                @endif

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
                                <form method="post" action="/students/${student.id()}/sped/plans" class="sx-form-block">
                                    @template.layout.csrf()
                                    <label for="new-plan-type">Plan type</label>
                                    <select id="new-plan-type" name="planType" required>
                                        @if (access.canManageIep())
                                            <option value="iep">IEP</option>
                                        @endif
                                        @if (access.canManage504() || access.canManageIep())
                                            <option value="plan_504">Section 504</option>
                                        @endif
                                    </select>
                                    <label for="new-plan-status">Initial status</label>
                                    <select id="new-plan-status" name="status">
                                        <option value="draft">Draft</option>
                                        <option value="active">Active</option>
                                    </select>
                                    <label for="new-plan-effective">Effective date</label>
                                    <input id="new-plan-effective" type="date" name="effectiveOn">
                                    <label for="new-plan-review">Annual review due</label>
                                    <input id="new-plan-review" type="date" name="annualReviewDueOn">
                                    <label for="new-plan-reeval">Re-evaluation due</label>
                                    <input id="new-plan-reeval" type="date" name="reevalDueOn">
                                    <label for="new-plan-disability">Primary disability code</label>
                                    <input id="new-plan-disability" type="text" name="primaryDisabilityCode" maxlength="20">
                                    <label for="new-plan-lre">LRE code</label>
                                    <input id="new-plan-lre" type="text" name="lreCode" maxlength="20">
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add") Create Plan</button>
                                </form>
                            </div>
                        </details>
                    </div>
                @endif
            @endif
        </div>
    `
)
