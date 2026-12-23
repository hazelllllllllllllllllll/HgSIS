@import java.math.BigDecimal
@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.sped.PlanServiceLog
@import org.hydrogen.domain.sped.SpecialProgramsModels.PlanGoalBenchmark
@import org.hydrogen.domain.sped.SpecialProgramsModels.PlanTransitionPlan
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedBehaviorPlan
@import org.hydrogen.domain.sped.SpecialProgramsModels.SupportPlanSections
@import org.hydrogen.domain.sped.StudentSpedWorkspace
@import org.hydrogen.domain.sped.SupportPlan
@import org.hydrogen.domain.sped.SupportPlanService.DetailedPlanAccommodation
@import org.hydrogen.domain.sped.SupportPlanService.DetailedPlanGoal
@import org.hydrogen.web.sped.SpedLabels
@import org.hydrogen.web.sped.SpedStudioController.StudentSpedContext
@param String districtName
@param Student student
@param StudentSpedWorkspace workspace
@param SupportPlan plan
@param SupportPlanSections planSections
@param List<String> supplementaryAids
@param List<String> majorLifeActivities
@param List<DetailedPlanGoal> detailedGoals
@param Map<Long, List<PlanGoalBenchmark>> goalBenchmarks
@param List<DetailedPlanAccommodation> detailedAccommodations
@param List<PlanServiceLog> activeServices
@param PlanTransitionPlan transitionPlan
@param boolean transitionRecommended
@param List<SpedBehaviorPlan> behaviorPlans
@param String activeSection
@param boolean meetingMode
@param StudentSpedContext studentContext
@param String studioBase
@param String modeSuffix
@param String planBadge
@param String primaryDisDisplay
@param String secondaryDisDisplay
@param String lreDisplay
@param String specialFactorsSummaryText
@param int contextCount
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
