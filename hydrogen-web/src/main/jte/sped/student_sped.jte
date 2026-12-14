@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.sped.SpedAccessTier
@import org.hydrogen.domain.sped.StudentSpedWorkspace
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentSpedWorkspace workspace
@param String notice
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
<%-- A student's plans, the third page of the record after the header and pivots. The tier is separated three ways:
     position (most shared at the left), a labelled kicker with a "Seen by" sentence, and the surface. A person who lacks
     a tier gets no empty column: the Tier 1 view is the Accommodations card at full width and nothing else, and Tiers 2
     and 3 are not in its HTML at all. Tier 3 content is never in this page; its Open button goes to the notes page. --%>
@template.layout.b3c_shell(
    pageTitle = tier == SpedAccessTier.ACCOMMODATIONS_ONLY ? "Accommodations" : "IEP & 504 Plan",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    stepper = @`
        @if (tier.canViewFullPlan())
            <a class="b3c-step" href="/sped">‹ SpEd Caseload</a>
        @endif
        <a class="b3c-step" href="/students/${student.id()}/record">‹ Student Record</a>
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
        @if (tier.canViewFullPlan())
            @template.layout.student_pivots(studentId = student.id(), current = "plans")
        @else
            @template.layout.pivot(label = "Plans", href = "/students/" + student.id() + "/sped" + (selectedPlan != null ? "?planId=" + selectedPlan.id() : ""), current = true)
        @endif
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/sped.css">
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
                                        <div class="tier-goal">
                                            <div class="tier-goal__top"><span><strong>${g.domain()}</strong> · ${g.goalText()}</span><span>${g.progressStatus() != null ? g.progressStatus() : "In progress"}</span></div>
                                            <p class="tier-goal__meta">Baseline ${g.baseline() != null ? g.baseline() : "—"} · Target ${g.targetCriteria() != null ? g.targetCriteria() : "—"}@if (g.targetDate() != null) · by <span class="b3c-num">${g.targetDate().toString()}</span>@endif</p>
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

                    @if (access.canManagePlanType(selectedPlan.planType()) || (access.canManageGrants() && !workspace.staffOptions().isEmpty()))
                        <div class="b3c-sec-head">
                            <span>Manage this plan</span>
                            <span class="b3c-sec-meta">Each change is audited</span>
                        </div>
                        <div class="tier-manage">
                            @if (access.canManagePlanType(selectedPlan.planType()))
                                <form method="post" action="/students/${student.id()}/sped/accommodations" class="sx-form-block">
                                    @template.layout.csrf()
                                    <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                    <h3>Add Accommodation</h3>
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

                                <form method="post" action="/students/${student.id()}/sped/goals" class="sx-form-block">
                                    @template.layout.csrf()
                                    <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                    <h3>Add Annual Goal</h3>
                                    <label for="goal-domain">Domain</label>
                                    <input id="goal-domain" type="text" name="domain" maxlength="80" placeholder="Reading, Math, Behavior..." required>
                                    <label for="goal-text">Goal Statement</label>
                                    <textarea id="goal-text" name="goalText" rows="2" maxlength="2000" required></textarea>
                                    <label for="goal-baseline">Baseline</label>
                                    <input id="goal-baseline" type="text" name="baseline" maxlength="1000">
                                    <label for="goal-target">Target Criteria</label>
                                    <input id="goal-target" type="text" name="targetCriteria" maxlength="1000">
                                    <label for="goal-date">Target Date</label>
                                    <input id="goal-date" type="date" name="targetDate">
                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add") Add Goal</button>
                                </form>

                                <form method="post" action="/students/${student.id()}/sped/service-logs" class="sx-form-block">
                                    @template.layout.csrf()
                                    <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                    <h3>Add Related Service</h3>
                                    <label for="svc-type">Service Type</label>
                                    <input id="svc-type" type="text" name="serviceType" maxlength="100" placeholder="Speech-Language Therapy" required>
                                    <label for="svc-role">Provider Role</label>
                                    <input id="svc-role" type="text" name="providerRole" maxlength="100" placeholder="SLP">
                                    <label for="svc-minutes">Minutes Per Period</label>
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
                            @endif

                            @if (access.canManageGrants() && !workspace.staffOptions().isEmpty())
                                <form method="post" action="/students/${student.id()}/sped/grants" class="sx-form-block">
                                    @template.layout.csrf()
                                    <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                    <h3>Grant Explicit Plan Access</h3>
                                    <label for="grant-user">Staff Member</label>
                                    <select id="grant-user" name="userId" required>
                                        @for (var staff : workspace.staffOptions())
                                            <option value="${staff.userId()}">${staff.displayName()} (${staff.email()})</option>
                                        @endfor
                                    </select>
                                    <label for="grant-level">Access Level</label>
                                    <select id="grant-level" name="grantLevel" required>
                                        <option value="accommodations_only">Accommodations Only (Tier 1)</option>
                                        <option value="full_plan">Full Plan (Tier 2)</option>
                                        @if (tier.canViewClinicalNotes())
                                            <option value="clinical_notes">Clinical Notes (Tier 3)</option>
                                        @endif
                                    </select>
                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add") Grant Access</button>
                                </form>
                            @endif
                        </div>
                    @endif

                    <section class="b3c-box b3c-box--flush" aria-labelledby="grants-title">
                        <div class="b3c-box__head"><h2 class="b3c-box__title" id="grants-title">Explicit plan access grants</h2><span class="b3c-box__meta b3c-num">${workspace.accessGrants().size()} grant record(s)</span></div>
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

                @if (access.canManageIep() || access.canManage504())
                    <div class="b3c-sec-head">
                        <span>Start a new support plan</span>
                        <span class="b3c-sec-meta">Audited write</span>
                    </div>
                    <div class="tier-manage">
                        <form method="post" action="/students/${student.id()}/sped/plans" class="sx-form-block">
                            @template.layout.csrf()
                            <label for="new-plan-type">Plan Type</label>
                            <select id="new-plan-type" name="planType" required>
                                @if (access.canManageIep())
                                    <option value="iep">IEP</option>
                                @endif
                                @if (access.canManage504() || access.canManageIep())
                                    <option value="plan_504">Section 504</option>
                                @endif
                            </select>
                            <label for="new-plan-status">Initial Status</label>
                            <select id="new-plan-status" name="status">
                                <option value="draft">Draft</option>
                                <option value="active">Active</option>
                            </select>
                            <label for="new-plan-effective">Effective Date</label>
                            <input id="new-plan-effective" type="date" name="effectiveOn">
                            <label for="new-plan-review">Annual Review Due</label>
                            <input id="new-plan-review" type="date" name="annualReviewDueOn">
                            <label for="new-plan-reeval">Re-evaluation Due</label>
                            <input id="new-plan-reeval" type="date" name="reevalDueOn">
                            <label for="new-plan-disability">Primary Disability Code</label>
                            <input id="new-plan-disability" type="text" name="primaryDisabilityCode" maxlength="20">
                            <label for="new-plan-lre">LRE Code</label>
                            <input id="new-plan-lre" type="text" name="lreCode" maxlength="20">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add") Create Plan</button>
                        </form>
                    </div>
                @endif
            @endif
        </div>
    `
)
