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
@template.layout.b3c_shell(
    pageTitle = (tier == SpedAccessTier.ACCOMMODATIONS_ONLY ? "Accommodations · " : "IEP & 504 Plan · ") + student.displayName(),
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
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/students/${student.id()}/record">General / Summary</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/guardians">Family &amp; Contacts</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/enrollments">Enrollment &amp; FTE</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/schedule">Schedule</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/attendance">Attendance</a></li>
            <li><a class="b3c-tree-item is-active" href="/students/${student.id()}/sped" aria-current="page">IEP / 504 Plan</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/history">Change History</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            @template.layout.student_header(
                displayName = student.displayName(),
                generationCode = student.generationCode(),
                sisId = student.sisId(),
                stateId = student.stateStudentId(),
                gradeLevel = student.gradeLevel(),
                schoolName = student.schoolName(),
                status = student.status(),
                statusLabel = student.statusLabel()
            )

            @if (notice != null && !notice.isBlank())
                <div class="b3c-flag" role="status">${notice}</div>
            @endif

            @if (tier == SpedAccessTier.ACCOMMODATIONS_ONLY)
                <div class="b3c-sec-head">
                    <span>@template.layout.icon(name = "accessibility_new") Classroom Accommodations</span>
                    <span class="b3c-sec-meta">
                        @if (access.hostOnlyAccommodations())
                            Host / Visiting Building View (Approved Shared Accommodations Only)
                        @else
                            Classroom Accommodations Strip
                        @endif
                    </span>
                </div>
                @if (access.hostOnlyAccommodations())
                    <p class="b3c-note">Showing only active accommodations approved for host and visiting buildings. Eligibility codes, annual goals, related services, and restricted notes are withheld under IDEA and FERPA.</p>
                @else
                    <p class="b3c-note">Showing active classroom accommodations for your scheduled section. Eligibility codes, annual goals, related services, and restricted notes require plan-level authorization.</p>
                @endif

                @if (workspace.accommodations().isEmpty())
                    <p class="b3c-note">No active accommodations are shared for this student.</p>
                @else
                    <div class="sx-table-wrap">
                        <table class="b3c-table">
                            <thead>
                                <tr>
                                    <th scope="col">Plan</th>
                                    <th scope="col">Category</th>
                                    <th scope="col">Accommodation</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var acc : workspace.accommodations())
                                    <tr>
                                        <td><span class="b3c-flag">${acc.planTypeLabel()}</span></td>
                                        <td><strong>${acc.categoryLabel()}</strong></td>
                                        <td>${acc.description()}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            @else
                <div class="b3c-sec-head">
                    <span>@template.layout.icon(name = "accessibility_new") IEP &amp; Section 504 Plans</span>
                    <span class="b3c-sec-meta">${workspace.plans().size()} permitted plan(s)</span>
                </div>

                @if (!workspace.plans().isEmpty())
                    <div class="sx-plan-switcher" aria-label="Student support plans">
                        @for (var p : workspace.plans())
                            <a class="b3c-step@if (selectedPlan != null && p.id() == selectedPlan.id()) is-active@endif"
                               href="/students/${student.id()}/sped?planId=${p.id()}">
                                ${p.planTypeLabel()} · ${p.statusLabel()} (#${p.id()})
                            </a>
                        @endfor
                    </div>
                @endif

                @if (selectedPlan == null)
                    <p class="b3c-note">No support plans are currently on file for this student.</p>
                @else
                    <div class="b3c-sec-head">
                        <span>${selectedPlan.planTypeLabel()} Overview</span>
                        <span class="b3c-sec-meta">Plan #${selectedPlan.id()} · ${selectedPlan.statusLabel()}</span>
                    </div>
                    <div class="sx-table-wrap">
                        <table class="b3c-table">
                            <tbody>
                                <tr>
                                    <th scope="row">Plan Type</th>
                                    <td>${selectedPlan.planTypeLabel()}</td>
                                    <th scope="row">Status</th>
                                    <td>
                                        <span class="b3c-flag@if (!selectedPlan.isActive()) b3c-flag-warn@endif">${selectedPlan.statusLabel()}</span>
                                    </td>
                                </tr>
                                <tr>
                                    <th scope="row">Home School</th>
                                    <td>${selectedPlan.schoolName()}</td>
                                    <th scope="row">Case Manager</th>
                                    <td>${selectedPlan.caseManagerName() != null ? selectedPlan.caseManagerName() : "Unassigned"}</td>
                                </tr>
                                <tr>
                                    <th scope="row">Effective Date</th>
                                    <td class="b3c-num">${selectedPlan.effectiveOn() != null ? selectedPlan.effectiveOn().toString() : "Not on file"}</td>
                                    <th scope="row">Annual Review Due</th>
                                    <td class="b3c-num">${selectedPlan.annualReviewDueOn() != null ? selectedPlan.annualReviewDueOn().toString() : "Not on file"}</td>
                                </tr>
                                <tr>
                                    <th scope="row">Re-evaluation Due</th>
                                    <td class="b3c-num">${selectedPlan.reevalDueOn() != null ? selectedPlan.reevalDueOn().toString() : "Not on file"}</td>
                                    <th scope="row">Disability / LRE Code</th>
                                    <td>
                                        <span data-pii-blur>${selectedPlan.primaryDisabilityCode() != null ? selectedPlan.primaryDisabilityCode() : "Not on file"}</span>
                                        · LRE: <span data-pii-blur>${selectedPlan.lreCode() != null ? selectedPlan.lreCode() : "Not on file"}</span>
                                    </td>
                                </tr>
                            </tbody>
                        </table>
                    </div>

                    <div class="b3c-sec-head">
                        <span>Accommodations &amp; Host-School Boundary</span>
                        <span class="b3c-sec-meta">${workspace.accommodations().size()} item(s)</span>
                    </div>
                    @if (workspace.accommodations().isEmpty())
                        <p class="b3c-note">No accommodations recorded on this plan yet.</p>
                    @else
                        <div class="sx-table-wrap">
                            <table class="b3c-table">
                                <thead>
                                    <tr>
                                        <th scope="col">Category</th>
                                        <th scope="col">Description</th>
                                        <th scope="col">Host Schools</th>
                                        @if (access.canManagePlanType(selectedPlan.planType()))
                                            <th scope="col">Visibility</th>
                                        @endif
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var acc : workspace.accommodations())
                                        <tr>
                                            <td><strong>${acc.categoryLabel()}</strong></td>
                                            <td>${acc.description()}</td>
                                            <td>
                                                @if (acc.appliesToHostSchools())
                                                    <span class="b3c-flag">Shared with Host Schools</span>
                                                @else
                                                    <span class="b3c-flag b3c-flag-warn">Home School Only</span>
                                                @endif
                                            </td>
                                            @if (access.canManagePlanType(selectedPlan.planType()))
                                                <td>
                                                    <form method="post" action="/students/${student.id()}/sped/accommodations/${acc.id()}/host-visibility">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                                        <input type="hidden" name="appliesToHostSchools" value="${acc.appliesToHostSchools() ? "false" : "true"}">
                                                        <button type="submit" class="b3c-step">
                                                            ${acc.appliesToHostSchools() ? "Restrict to Home" : "Share with Host"}
                                                        </button>
                                                    </form>
                                                </td>
                                            @endif
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif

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
                            <button type="submit" class="b3c-primary">@template.layout.icon(name = "add") Add Accommodation</button>
                        </form>
                    @endif

                    <div class="b3c-sec-head">
                        <span>Measurable Annual Goals</span>
                        <span class="b3c-sec-meta">${workspace.goals().size()} goal(s)</span>
                    </div>
                    @if (workspace.goals().isEmpty())
                        <p class="b3c-note">No measurable annual goals recorded on this plan yet.</p>
                    @else
                        <div class="sx-table-wrap">
                            <table class="b3c-table">
                                <thead>
                                    <tr>
                                        <th scope="col">Domain</th>
                                        <th scope="col">Annual Goal</th>
                                        <th scope="col">Baseline</th>
                                        <th scope="col">Target Criteria</th>
                                        <th scope="col">Progress</th>
                                        <th scope="col">Target Date</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var g : workspace.goals())
                                        <tr>
                                            <td><strong>${g.domain()}</strong></td>
                                            <td>${g.goalText()}</td>
                                            <td>${g.baseline() != null ? g.baseline() : "—"}</td>
                                            <td>${g.targetCriteria() != null ? g.targetCriteria() : "—"}</td>
                                            <td>${g.progressStatus() != null ? g.progressStatus() : "In progress"}</td>
                                            <td class="b3c-num">${g.targetDate() != null ? g.targetDate().toString() : "—"}</td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif

                    @if (access.canManagePlanType(selectedPlan.planType()))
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
                            <button type="submit" class="b3c-primary">@template.layout.icon(name = "add") Add Goal</button>
                        </form>
                    @endif

                    <div class="b3c-sec-head">
                        <span>Related Services &amp; Service Minutes</span>
                        <span class="b3c-sec-meta">${workspace.serviceLogs().size()} service(s)</span>
                    </div>
                    @if (workspace.serviceLogs().isEmpty())
                        <p class="b3c-note">No related services or service minutes recorded on this plan yet.</p>
                    @else
                        <div class="sx-table-wrap">
                            <table class="b3c-table">
                                <thead>
                                    <tr>
                                        <th scope="col">Service</th>
                                        <th scope="col">Provider Role</th>
                                        <th scope="col">Minutes</th>
                                        <th scope="col">Frequency</th>
                                        <th scope="col">Setting</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var svc : workspace.serviceLogs())
                                        <tr>
                                            <td><strong>${svc.serviceType()}</strong></td>
                                            <td>${svc.providerRole() != null ? svc.providerRole() : "—"}</td>
                                            <td class="b3c-num">${svc.minutesPerPeriod().toPlainString()}</td>
                                            <td>${svc.frequencyLabel()}</td>
                                            <td>${svc.setting() != null ? svc.setting() : "—"}</td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif

                    @if (access.canManagePlanType(selectedPlan.planType()))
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
                            <button type="submit" class="b3c-primary">@template.layout.icon(name = "add") Add Service Minutes</button>
                        </form>
                    @endif

                    <div class="b3c-sec-head">
                        <span>Explicit Plan Access Grants</span>
                        <span class="b3c-sec-meta">${workspace.accessGrants().size()} grant record(s)</span>
                    </div>
                    @if (workspace.accessGrants().isEmpty())
                        <p class="b3c-note">No explicit per-plan access grants recorded.</p>
                    @else
                        <div class="sx-table-wrap">
                            <table class="b3c-table">
                                <thead>
                                    <tr>
                                        <th scope="col">Staff Member</th>
                                        <th scope="col">Grant Level</th>
                                        <th scope="col">Status</th>
                                        <th scope="col">Granted By</th>
                                        @if (access.canManageGrants())
                                            <th scope="col">Action</th>
                                        @endif
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var grant : workspace.accessGrants())
                                        <tr>
                                            <td><span data-pii-blur>${grant.userDisplayName()}</span></td>
                                            <td>${grant.grantLevelLabel()}</td>
                                            <td>
                                                @if (grant.isActive())
                                                    <span class="b3c-flag">Active</span>
                                                @else
                                                    <span class="b3c-flag b3c-flag-warn">Revoked</span>
                                                @endif
                                            </td>
                                            <td><span data-pii-blur>${grant.grantedByName() != null ? grant.grantedByName() : "—"}</span></td>
                                            @if (access.canManageGrants())
                                                <td>
                                                    @if (grant.isActive())
                                                        <form method="post" action="/students/${student.id()}/sped/grants/${grant.id()}/revoke">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="supportPlanId" value="${selectedPlan.id()}">
                                                            <button type="submit" class="b3c-step">Revoke</button>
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
                            <button type="submit" class="b3c-primary">@template.layout.icon(name = "group_add") Grant Access</button>
                        </form>
                    @endif
                @endif

                @if (access.canManageIep() || access.canManage504())
                    <div class="b3c-sec-head">
                        <span>Start a New Support Plan</span>
                        <span class="b3c-sec-meta">Audited write under ActorContextConnection</span>
                    </div>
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
                        <button type="submit" class="b3c-primary">@template.layout.icon(name = "add") Create Plan</button>
                    </form>
                @endif
            @endif
        </div>
    `,
    rail = @`
        <a class="b3c-primary sx-rail-primary" href="/students/${student.id()}/record">Back to Record</a>
        @if (selectedPlan != null && tier.canViewFullPlan())
            <h2 class="b3c-act-head">Plan Documents</h2>
            <ul class="b3c-act-list">
                <li>
                    <a class="b3c-act-link" href="/students/${student.id()}/sped/plans/${selectedPlan.id()}/pdf">
                        @template.layout.icon(name = "download") Download ${selectedPlan.planTypeLabel()} PDF Packet
                    </a>
                </li>
            </ul>
            @if (tier.canViewClinicalNotes())
                <h2 class="b3c-act-head">Tier 3 Restricted</h2>
                <ul class="b3c-act-list">
                    <li>
                        <a class="b3c-act-link" href="/students/${student.id()}/sped/plans/${selectedPlan.id()}/clinical-notes">
                            @template.layout.icon(name = "lock") Clinical Notes (${workspace.clinicalNoteCount()})
                        </a>
                    </li>
                </ul>
            @endif
        @endif
    `
)
