@import java.util.List
@import org.hydrogen.domain.counseling.CounselingPhase2Models.MtssWorkbenchView
@import org.hydrogen.domain.counseling.MtssInterventionService.StudentOption
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param MtssWorkbenchView workbench
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param boolean canOpenCaseload = false
@param boolean canOpenEws = false
@param boolean canOpenMtss = true
@param boolean canOpenEdp = false
@param boolean canOpenReferrals = false
@param boolean canOpenRules = false
@param boolean canManageMtss = false
@param List<StudentOption> eligibleStudents = List.of()
@param Long preselectedStudentId = null
@param String selectedTier = "all"
@param String selectedDomain = "all"
@param String selectedStatus = "all"
@param boolean myAssignedOnly = false
@param String searchQuery = ""
@param String todayIso = ""
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "MTSS interventions",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Counseling",
    heading = "Counseling",
    stepper = @`<span class="b3c-list-meta">${schoolName} · <b class="b3c-num">${workbench.schoolYearName()}</b> · MTSS / RTI Tier 2–3 and Michigan IRIP</span>`,
    headerActions = @`
        @if (canManageMtss)
            <a class="app-button app-button--main" href="#new-plan-box">@template.layout.icon(name = "add")New intervention plan</a>
        @endif
    `,
    pivots = @`
        @template.counseling.pivots(
            current = "mtss",
            canOpenCaseload = canOpenCaseload,
            canOpenEws = canOpenEws,
            canOpenMtss = canOpenMtss,
            canOpenEdp = canOpenEdp,
            canOpenReferrals = canOpenReferrals,
            canOpenRules = canOpenRules
        )
    `,
    extraCss = "/css/counseling.css",
    main = @`
        <div class="cns-page cns-touch">
            @if (error != null && !error.isBlank())
                <div class="cns-banner cns-banner--danger" role="alert"><p class="cns-banner__title">${error}</p></div>
            @elseif (notice != null && !notice.isBlank())
                <div class="cns-banner cns-banner--ok" role="status"><p class="cns-banner__title">${notice}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="MTSS intervention summary">
                <div>
                    <dt>Active Tier 2</dt>
                    <dd class="b3c-num">${workbench.activeTier2Count()}</dd>
                </div>
                <div class="${workbench.activeTier3Count() > 0 ? "cns-fig--warn" : ""}">
                    <dt>Active Tier 3</dt>
                    <dd class="b3c-num">${workbench.activeTier3Count()}</dd>
                </div>
                <div class="${workbench.overdueChecksCount() > 0 ? "cns-fig--danger" : "cns-fig--ok"}">
                    <dt>Progress checks overdue</dt>
                    <dd class="b3c-num">${workbench.overdueChecksCount()}</dd>
                </div>
                <div class="${workbench.iripUrgentCount() > 0 ? "cns-fig--danger" : "cns-fig--ok"}">
                    <dt>IRIP deadline &lt;= 7 days</dt>
                    <dd class="b3c-num">${workbench.iripUrgentCount()}</dd>
                </div>
                <div>
                    <dt>Mean fidelity</dt>
                    <dd class="b3c-num">${workbench.meanFidelityPct() != null ? workbench.meanFidelityPct().toPlainString() + "%" : "—"}</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/counseling/mtss">
                @if (schools.size() > 1)
                    <div class="app-field">
                        <label class="app-field__label" for="mtss-school">School</label>
                        <select class="app-field__select" id="mtss-school" name="schoolId">
                            <option value="">All schools</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <div class="app-field">
                    <label class="app-field__label" for="mtss-tier">Tier</label>
                    <select class="app-field__select" id="mtss-tier" name="tier">
                        <option value="all" selected="${"all".equals(selectedTier)}">All tiers</option>
                        <option value="tier_2" selected="${"tier_2".equals(selectedTier)}">Tier 2</option>
                        <option value="tier_3" selected="${"tier_3".equals(selectedTier)}">Tier 3</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="mtss-domain">Domain</label>
                    <select class="app-field__select" id="mtss-domain" name="domain">
                        <option value="all" selected="${"all".equals(selectedDomain)}">All domains</option>
                        <option value="reading_irip" selected="${"reading_irip".equals(selectedDomain)}">Reading - IRIP (K-3)</option>
                        <option value="reading_general" selected="${"reading_general".equals(selectedDomain)}">Reading (4-12)</option>
                        <option value="math" selected="${"math".equals(selectedDomain)}">Math</option>
                        <option value="behavior_cico" selected="${"behavior_cico".equals(selectedDomain)}">Behavior - CICO</option>
                        <option value="attendance_support" selected="${"attendance_support".equals(selectedDomain)}">Attendance support</option>
                        <option value="credit_recovery" selected="${"credit_recovery".equals(selectedDomain)}">Credit recovery</option>
                        <option value="social_emotional" selected="${"social_emotional".equals(selectedDomain)}">Social-emotional</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="mtss-status">Status</label>
                    <select class="app-field__select" id="mtss-status" name="status">
                        <option value="all" selected="${"all".equals(selectedStatus)}">All statuses</option>
                        <option value="active" selected="${"active".equals(selectedStatus)}">Active</option>
                        <option value="overdue_check" selected="${"overdue_check".equals(selectedStatus)}">Overdue check</option>
                        <option value="irip_deadline" selected="${"irip_deadline".equals(selectedStatus)}">IRIP 30-day deadline</option>
                        <option value="met_goal" selected="${"met_goal".equals(selectedStatus)}">Goal met</option>
                        <option value="escalated" selected="${"escalated".equals(selectedStatus)}">Escalated</option>
                        <option value="discontinued" selected="${"discontinued".equals(selectedStatus)}">Discontinued</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="mtss-q">Search student</label>
                    <input class="app-field__input" id="mtss-q" name="q" type="search" value="${searchQuery}" placeholder="Last name or Student ID">
                </div>
                <label class="app-check">
                    <input class="app-check__input" type="checkbox" name="mine" value="true" checked="${myAssignedOnly}">
                    My assigned plans
                </label>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="mtss-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="mtss-list-title">MTSS and IRIP intervention plans</h2>
                    <span class="b3c-box__meta b3c-num">${workbench.plans().size()} shown</span>
                </div>
                @if (workbench.plans().isEmpty())
                    <p class="b3c-box__empty">No intervention plans match the current filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="MTSS intervention plans table">
                        <table class="b3c-table-wide cns-stack">
                            <caption class="b3c-sr-only">MTSS intervention plans</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Tier and domain</th>
                                    <th scope="col">Last probe / trend</th>
                                    <th scope="col" class="b3c-table-wide__num">Fidelity</th>
                                    <th scope="col">IRIP / target date</th>
                                    <th scope="col">Lead staff</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var p : workbench.plans())
                                    <tr>
                                        <td data-label="Student">
                                            <a href="/counseling/mtss/${p.planId()}" data-pii-blur="true">${p.studentDisplayName()}</a>
                                            <span class="cns-subline">
                                                ID <span class="b3c-num" data-pii-blur="true">${p.sisId()}</span> · Grade <span class="b3c-num">${p.gradeLevel()}</span>
                                            </span>
                                        </td>
                                        <td data-label="Tier and domain">
                                            <span class="b3c-chip ${"tier_3".equals(p.tier()) ? "b3c-chip--warn" : "b3c-chip--info"}">${p.tierLabel()}</span>
                                            <span class="cns-subline">${p.domainLabel()}</span>
                                        </td>
                                        <td data-label="Last probe / trend">
                                            <span class="b3c-num">${p.latestProbeDate() != null ? p.latestProbeDate().toString() : "None"}</span>
                                            <span class="cns-subline">
                                                @if (p.probeOverdue())
                                                    <span class="b3c-chip b3c-chip--alert">Overdue</span>
                                                @elseif ("above_aimline".equals(p.latestTrendStatus()))
                                                    <span class="b3c-chip b3c-chip--ok">Above aimline</span>
                                                @elseif ("on_aimline".equals(p.latestTrendStatus()))
                                                    <span class="b3c-chip b3c-chip--info">On aimline</span>
                                                @elseif ("below_aimline".equals(p.latestTrendStatus()))
                                                    <span class="b3c-chip b3c-chip--warn">Below aimline</span>
                                                @else
                                                    <span class="b3c-chip">${p.latestTrendLabel()}</span>
                                                @endif
                                            </span>
                                        </td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Fidelity">${p.fidelityDeliveryPct() != null ? p.fidelityDeliveryPct().toPlainString() + "%" : "—"}</td>
                                        <td class="b3c-num" data-label="IRIP / target date">
                                            @if (p.isIrip() && p.iripDeadlineOn() != null)
                                                IRIP ${p.iripDeadlineOn().toString()}
                                            @elseif (p.targetEndOn() != null)
                                                ${p.targetEndOn().toString()}
                                            @else
                                                —
                                            @endif
                                        </td>
                                        <td data-label="Lead staff">${p.leadStaffName()}</td>
                                        <td class="b3c-table-wide__actions" data-label="Actions">
                                            <a href="/counseling/mtss/${p.planId()}">Open</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (canManageMtss)
                <section class="b3c-box" id="new-plan-box" aria-labelledby="mtss-new-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="mtss-new-title">New intervention plan</h2>
                        <span class="b3c-box__meta">Tier 2–3 academic, behavior CICO, or Michigan Read by Grade Three IRIP</span>
                    </div>
                    <form method="post" action="/counseling/mtss/plans">
                        @template.layout.csrf()
                        <div class="cns-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="np-student">Student</label>
                                <select class="app-field__select" id="np-student" name="studentId" required>
                                    <option value="">Select student</option>
                                    @for (var st : eligibleStudents)
                                        <option value="${st.studentId()}" selected="${preselectedStudentId != null && preselectedStudentId.longValue() == st.studentId()}">${st.displayName()} (${st.sisId()} · Grade ${st.gradeLevel()})</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="np-tier">MTSS tier</label>
                                <select class="app-field__select" id="np-tier" name="tier" required>
                                    <option value="tier_2">Tier 2 (targeted small-group)</option>
                                    <option value="tier_3">Tier 3 (intensive individualized)</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="np-domain">Intervention domain</label>
                                <select class="app-field__select" id="np-domain" name="domain" required>
                                    <option value="reading_irip">Reading - IRIP (K-3, MCL 380.1280f)</option>
                                    <option value="reading_general">Reading (4-12)</option>
                                    <option value="math">Math</option>
                                    <option value="behavior_cico">Behavior - CICO</option>
                                    <option value="attendance_support">Attendance support</option>
                                    <option value="credit_recovery">Credit recovery</option>
                                    <option value="social_emotional">Social-emotional</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="np-focus">IRIP literacy focus area (K-3 reading)</label>
                                <select class="app-field__select" id="np-focus" name="iripFocusArea">
                                    <option value="">Not applicable</option>
                                    <option value="phonemic_awareness">Phonemic awareness</option>
                                    <option value="phonics">Phonics</option>
                                    <option value="fluency">Fluency</option>
                                    <option value="vocabulary">Vocabulary</option>
                                    <option value="comprehension">Comprehension</option>
                                </select>
                            </div>
                            <div class="app-field cns-form-grid__full">
                                <label class="app-field__label" for="np-goal">Measurable goal statement</label>
                                <textarea class="app-field__input app-field__input--multiline" id="np-goal" name="goalStatement" rows="2" required></textarea>
                            </div>
                            <div class="app-field cns-form-grid__full">
                                <label class="app-field__label" for="np-strategy">Evidence-based intervention strategy</label>
                                <textarea class="app-field__input app-field__input--multiline" id="np-strategy" name="strategySummary" rows="2" required></textarea>
                            </div>
                            <div class="app-field cns-form-grid__full">
                                <label class="app-field__label" for="np-classroom">Classroom supports summary (Tier 1 visible to classroom teachers)</label>
                                <textarea class="app-field__input app-field__input--multiline" id="np-classroom" name="classroomSupportsSummary" rows="2"></textarea>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="np-metric">Progress metric name</label>
                                <input class="app-field__input" id="np-metric" name="metricName" type="text" placeholder="Oral Reading Fluency" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="np-unit">Metric unit</label>
                                <input class="app-field__input" id="np-unit" name="metricUnit" type="text" placeholder="WCPM" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="np-baseline">Baseline score</label>
                                <input class="app-field__input b3c-num" id="np-baseline" name="baselineScore" type="text" inputmode="decimal" placeholder="42.00">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="np-target">Target score</label>
                                <input class="app-field__input b3c-num" id="np-target" name="targetScore" type="text" inputmode="decimal" placeholder="80.00">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="np-starts">Start date</label>
                                <input class="app-field__input b3c-num" id="np-starts" name="startsOn" type="date" value="${todayIso}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="np-target-end">Target end date</label>
                                <input class="app-field__input b3c-num" id="np-target-end" name="targetEndOn" type="date">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="np-cadence">Monitoring cadence (days)</label>
                                <input class="app-field__input b3c-num" id="np-cadence" name="monitoringCadenceDays" type="number" inputmode="numeric" min="1" max="90" value="14" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="np-irip-id">IRIP identified date (MCL 380.1280f)</label>
                                <input class="app-field__input b3c-num" id="np-irip-id" name="iripIdentifiedOn" type="date">
                            </div>
                            <label class="app-check cns-form-grid__full">
                                <input class="app-check__input" type="checkbox" name="appliesToHostSchools" value="true">
                                Share classroom supports summary with host or CTE school teachers
                            </label>
                        </div>
                        <div class="cns-actions-row">
                            <button type="submit" class="app-button app-button--main">Create intervention plan</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
