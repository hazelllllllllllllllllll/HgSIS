@import java.util.List
@import org.hydrogen.domain.registrar.RegistrarLifecycleModels.FeederRuleRow
@import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverAction
@import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverDashboard
@import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverDecisionRow
@import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverRunSummary
@import org.hydrogen.domain.registrar.RegistrarLifecycleModels.SchoolOption
@import org.hydrogen.domain.registrar.RegistrarLifecycleModels.SchoolYearOption
@import org.hydrogen.domain.registrar.RolloverAsyncDispatcher.RolloverJobStatus
@import org.hydrogen.web.registrar.RegistrarLifecycleController
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param RolloverDashboard dashboard
@param RolloverJobStatus pendingJob = null
@param Long filterSchoolId = null
@param String filterGrade = ""
@param String filterAction = ""
@param List<String> gradeOptions
@param RolloverAction[] actions
@param String notice = null
@param String error = null
!{
    RolloverRunSummary selected = dashboard.selectedRun();
    boolean isPreview = selected != null && "preview".equalsIgnoreCase(selected.status());
    boolean isExecuted = selected != null && "executed".equalsIgnoreCase(selected.status());
    boolean hasPendingJob = pendingJob != null;
    boolean canEditRun = isPreview && dashboard.canManageRollover() && !hasPendingJob;
    int totalStudents = selected != null ? selected.totalStudents() : 0;
    int promoteCount = selected != null ? selected.promoteCount() : 0;
    int graduateCount = selected != null ? selected.graduateCount() : 0;
    int retainedHoldCount = selected != null ? (selected.retainCount() + selected.holdCount()) : 0;
    int transferOutCount = selected != null ? selected.transferOutCount() : 0;
    String retainTileClass = retainedHoldCount > 0 ? "rg-fig--warn" : "rg-fig--neutral";
    String cleanGradeFilter = filterGrade == null ? "" : filterGrade.trim();
    String cleanActionFilter = filterAction == null ? "" : filterAction.trim();
    boolean isFiltered = filterSchoolId != null || !cleanGradeFilter.isEmpty() || !cleanActionFilter.isEmpty();
    boolean feederDrawerOpen = dashboard.feederRules() == null || dashboard.feederRules().isEmpty();
    Long defaultSourceYearId = null;
    Long defaultTargetYearId = null;
    if (dashboard.schoolYears() != null) {
        for (SchoolYearOption sy : dashboard.schoolYears()) {
            if (sy.active() && defaultSourceYearId == null) {
                defaultSourceYearId = sy.id();
            } else if (!sy.active() && defaultTargetYearId == null) {
                defaultTargetYearId = sy.id();
            }
        }
        if (defaultSourceYearId == null && !dashboard.schoolYears().isEmpty()) {
            defaultSourceYearId = dashboard.schoolYears().getFirst().id();
        }
        if (defaultTargetYearId == null && dashboard.schoolYears().size() > 1) {
            for (SchoolYearOption sy : dashboard.schoolYears()) {
                if (defaultSourceYearId == null || sy.id() != defaultSourceYearId.longValue()) {
                    defaultTargetYearId = sy.id();
                    break;
                }
            }
        }
    }
    final Long finalDefaultSourceYearId = defaultSourceYearId;
    final Long finalDefaultTargetYearId = defaultTargetYearId;
}
@template.layout.b3c_shell(
    pageTitle = "Year-End Rollover",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Registrar Operations",
    heading = "Year-End Rollover",
    extraCss = extraCss,
    stepper = @`
        @if (selected != null)
            <span class="b3c-list-meta">Run <b class="b3c-num">#${selected.id()}</b> · ${selected.sourceYearName()} → ${selected.targetYearName()}</span>
        @endif
    `,
    pivots = @`@template.registrar.pivots(activeTab = "rollover")`,
    headerActions = @`
        @if (selected != null)
            <span class="b3c-chip ${RegistrarLifecycleController.runStatusChipClass(selected.status())}">${RegistrarLifecycleController.runStatusLabel(selected.status())}</span>
            @if (isPreview && dashboard.canManageRollover())
                <form method="post" action="/registrar/rollover/${selected.id()}/execute" class="rg-inline-form">
                    @template.layout.csrf()
                    <button type="submit" class="app-button app-button--main" disabled="${hasPendingJob}" aria-disabled="${hasPendingJob ? "true" : null}">@template.layout.icon(name = "play_arrow")${hasPendingJob ? "Rollover Queued" : "Execute Rollover"}</button>
                </form>
            @elseif (isExecuted && dashboard.canManageRollover())
                <form method="post" action="/registrar/rollover/${selected.id()}/rollback" class="rg-inline-form">
                    @template.layout.csrf()
                    <button type="submit" class="app-button app-button--standard" disabled="${hasPendingJob}" aria-disabled="${hasPendingJob ? "true" : null}">@template.layout.icon(name = "restore")${hasPendingJob ? "Rollback Queued" : "Roll Back Run"}</button>
                </form>
            @endif
        @endif
    `,
    main = @`
    <div class="rg-page">
        @if (notice != null && !notice.isBlank())
            <div class="rg-banner rg-banner--ok" role="status" data-toast>
                <div class="rg-banner__body">
                    @template.layout.icon(name = "check_circle")
                    <div>
                        <p class="rg-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="rg-banner rg-banner--danger" role="alert">
                <div class="rg-banner__body">
                    @template.layout.icon(name = "error")
                    <div>
                        <p class="rg-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (pendingJob != null)
            !{
                boolean jobRetrying = "retrying".equalsIgnoreCase(pendingJob.state());
                String jobBannerClass = jobRetrying ? "rg-banner--warn" : "rg-banner--info";
            }
            <div class="rg-banner ${jobBannerClass}" role="status" data-rollover-job-status="${pendingJob.state()}">
                <div class="rg-banner__body">
                    @if (jobRetrying)
                        @template.layout.icon(name = "warning")
                    @else
                        @template.layout.icon(name = "schedule")
                    @endif
                    <div>
                        <p class="rg-banner__title">${RegistrarLifecycleController.rolloverJobOperationLabel(pendingJob.operation())} · ${RegistrarLifecycleController.rolloverJobStateLabel(pendingJob.state())}</p>
                        <p class="rg-banner__text">
                            Scheduled for ${RegistrarLifecycleController.formatTimestamp(pendingJob.scheduledAt())} in the background worker queue.
                            @if (pendingJob.consecutiveFailures() > 0)
                                Consecutive failures: ${pendingJob.consecutiveFailures()}.
                            @endif
                            @if (pendingJob.lastFailureSummary() != null && !pendingJob.lastFailureSummary().isBlank())
                                ${pendingJob.lastFailureSummary()}
                            @endif
                        </p>
                    </div>
                </div>
                @if (selected != null)
                    <div class="rg-banner__actions">
                        <a class="app-button app-button--standard" href="/registrar/rollover?runId=${selected.id()}">@template.layout.icon(name = "sync")Refresh Status</a>
                    </div>
                @endif
            </div>
        @endif

        <dl class="b3c-figures" aria-label="Year-end rollover metrics">
            <div class="rg-fig--accent">
                <dt>Students in Run</dt>
                <dd class="b3c-num">${totalStudents} <small>@if (selected != null)${selected.sourceYearName()} → ${selected.targetYearName()}@else No run selected @endif</small></dd>
            </div>
            <div class="rg-fig--ok">
                <dt>Promoting</dt>
                <dd class="b3c-num">${promoteCount} <small>Advancing via grade &amp; feeder rules</small></dd>
            </div>
            <div class="rg-fig--indigo">
                <dt>Graduating</dt>
                <dd class="b3c-num">${graduateCount} <small>Completing grade 12</small></dd>
            </div>
            <div class="${retainTileClass}">
                <dt>Retained / Hold</dt>
                <dd class="b3c-num">${retainedHoldCount} <small>${transferOutCount} transfer out</small></dd>
            </div>
        </dl>

        <section class="rg-toolbar" aria-label="Rollover run selector and new preview generator">
            @if (dashboard.recentRuns() != null && !dashboard.recentRuns().isEmpty())
                <form method="get" action="/registrar/rollover" class="rg-inline-form">
                    <label class="rg-field rg-field--compact">
                        <span class="rg-field__label">Run History</span>
                        <select class="rg-select" name="runId">
                            @for (RolloverRunSummary run : dashboard.recentRuns())
                                <option value="${run.id()}" selected="${selected != null && selected.id() == run.id()}">#${run.id()} · ${run.sourceYearName()} → ${run.targetYearName()} (${RegistrarLifecycleController.runStatusLabel(run.status())})</option>
                            @endfor
                        </select>
                    </label>
                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "history")Load Run</button>
                </form>
            @endif

            @if (dashboard.canManageRollover())
                <form method="post" action="/registrar/rollover/preview" class="rg-inline-form">
                    @template.layout.csrf()
                    <label class="rg-field rg-field--compact">
                        <span class="rg-field__label">Source School Year</span>
                        <select class="rg-select" name="sourceYearId" required>
                            <option value="">Choose source year</option>
                            @for (SchoolYearOption sy : dashboard.schoolYears())
                                <option value="${sy.id()}" selected="${finalDefaultSourceYearId != null && finalDefaultSourceYearId.longValue() == sy.id()}">${sy.name()}@if (sy.active()) (Current)@endif</option>
                            @endfor
                        </select>
                    </label>
                    <label class="rg-field rg-field--compact">
                        <span class="rg-field__label">Target School Year</span>
                        <select class="rg-select" name="targetYearId" required>
                            <option value="">Choose target year</option>
                            @for (SchoolYearOption sy : dashboard.schoolYears())
                                <option value="${sy.id()}" selected="${finalDefaultTargetYearId != null && finalDefaultTargetYearId.longValue() == sy.id()}">${sy.name()}</option>
                            @endfor
                        </select>
                    </label>
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "sync")New Preview Run</button>
                </form>
            @endif
        </section>

        <details class="rg-drawer" open="${feederDrawerOpen}">
            <summary class="rg-drawer__summary">
                <span class="rg-drawer__title">@template.layout.icon(name = "rule")School Feeder Progression Rules</span>
                <span class="rg-drawer__meta">
                    <span class="b3c-num">${dashboard.feederRules() != null ? dashboard.feederRules().size() : 0} active rule(s)</span>
                    @template.layout.icon(name = "expand_more")
                </span>
            </summary>
            <div class="rg-drawer__body">
                @if (dashboard.feederRules() == null || dashboard.feederRules().isEmpty())
                    <p class="rg-field__hint">No cross-building feeder rules configured yet. Add rules such as Elementary Grade 05 → Middle School Grade 06 before generating a rollover preview.</p>
                @else
                    <div class="rg-rule-list">
                        @for (FeederRuleRow rule : dashboard.feederRules())
                            <div class="rg-rule-item">
                                <div class="rg-rule-item__path">
                                    <strong>${rule.fromSchoolName()}</strong>
                                    <span class="rg-code b3c-num">Gr ${rule.fromGrade()}</span>
                                    @template.layout.icon(name = "arrow_forward")
                                    <strong>${rule.toSchoolName()}</strong>
                                    <span class="rg-code b3c-num">Gr ${rule.toGrade()}</span>
                                </div>
                                @if (dashboard.canManageRollover())
                                    <form method="post" action="/registrar/rollover/feeder-rules/${rule.id()}/delete" class="rg-inline-form">
                                        @template.layout.csrf()
                                        @if (selected != null)
                                            <input type="hidden" name="runId" value="${selected.id()}">
                                        @endif
                                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "delete")Remove</button>
                                    </form>
                                @endif
                            </div>
                        @endfor
                    </div>
                @endif

                @if (dashboard.canManageRollover())
                    <form method="post" action="/registrar/rollover/feeder-rules" class="rg-stack">
                        @template.layout.csrf()
                        @if (selected != null)
                            <input type="hidden" name="runId" value="${selected.id()}">
                        @endif
                        <div class="rg-form-grid rg-form-grid--4">
                            <label class="rg-field">
                                <span class="rg-field__label">From School</span>
                                <select class="rg-select" name="fromSchoolId" required>
                                    <option value="">Choose school</option>
                                    @for (SchoolOption sc : dashboard.schools())
                                        <option value="${sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </label>
                            <label class="rg-field">
                                <span class="rg-field__label">From Grade</span>
                                <select class="rg-select" name="fromGrade" required>
                                    <option value="">Grade</option>
                                    @for (String g : gradeOptions)
                                        <option value="${g}">${g}</option>
                                    @endfor
                                </select>
                            </label>
                            <label class="rg-field">
                                <span class="rg-field__label">To School</span>
                                <select class="rg-select" name="toSchoolId" required>
                                    <option value="">Choose school</option>
                                    @for (SchoolOption sc : dashboard.schools())
                                        <option value="${sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </label>
                            <label class="rg-field">
                                <span class="rg-field__label">To Grade</span>
                                <select class="rg-select" name="toGrade" required>
                                    <option value="">Grade</option>
                                    @for (String g : gradeOptions)
                                        <option value="${g}">${g}</option>
                                    @endfor
                                </select>
                            </label>
                        </div>
                        <div class="rg-form-actions">
                            <span class="rg-field__hint">Feeder rules automatically route promoting students to their next building during preview generation.</span>
                            <div class="rg-form-actions__group">
                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add")Save Feeder Rule</button>
                            </div>
                        </div>
                    </form>
                @endif
            </div>
        </details>

        @if (selected == null)
            <section class="b3c-box">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">@template.layout.icon(name = "calendar_month")No Rollover Preview Generated Yet</h2>
                </div>
                <p class="b3c-box__empty">Select a source and target school year above to generate a non-destructive Year-End Rollover preview. You can inspect and override any student's action or destination before executing.</p>
            </section>
        @else
            <section class="b3c-box b3c-box--flush" aria-labelledby="rg-decisions-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="rg-decisions-title">@template.layout.icon(name = "groups")Student Rollover Decisions · ${selected.sourceYearName()} → ${selected.targetYearName()}</h2>
                    <span class="b3c-box__meta b3c-num">
                        ${dashboard.decisions() != null ? dashboard.decisions().size() : 0} shown · Created ${RegistrarLifecycleController.formatTimestamp(selected.createdAt())}
                        @if (selected.executedAt() != null)
                            · Executed ${RegistrarLifecycleController.formatTimestamp(selected.executedAt())}
                        @elseif (selected.rolledBackAt() != null)
                            · Rolled Back ${RegistrarLifecycleController.formatTimestamp(selected.rolledBackAt())}
                        @endif
                    </span>
                </div>

                <form method="get" action="/registrar/rollover" class="b3c-filter rg-filter" aria-label="Filter rollover student decisions">
                    <input type="hidden" name="runId" value="${selected.id()}">
                    <label class="rg-field rg-field--compact">
                        <span class="rg-field__label">Current School</span>
                        <select class="rg-select" name="schoolId">
                            <option value="" selected="${filterSchoolId == null}">All schools</option>
                            @for (SchoolOption sc : dashboard.schools())
                                <option value="${sc.id()}" selected="${filterSchoolId != null && filterSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </label>
                    <label class="rg-field rg-field--compact">
                        <span class="rg-field__label">Current Grade</span>
                        <select class="rg-select" name="grade">
                            <option value="" selected="${cleanGradeFilter.isEmpty()}">All grades</option>
                            @for (String g : gradeOptions)
                                <option value="${g}" selected="${g.equalsIgnoreCase(cleanGradeFilter)}">Grade ${g}</option>
                            @endfor
                        </select>
                    </label>
                    <label class="rg-field rg-field--compact">
                        <span class="rg-field__label">Rollover Action</span>
                        <select class="rg-select" name="action">
                            <option value="" selected="${cleanActionFilter.isEmpty()}">All actions</option>
                            @for (RolloverAction act : actions)
                                <option value="${act.dbValue()}" selected="${act.dbValue().equalsIgnoreCase(cleanActionFilter)}">${act.displayLabel()}</option>
                            @endfor
                        </select>
                    </label>
                    <div class="rg-filter__actions">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Filter</button>
                        @if (isFiltered)
                            <a class="app-button app-button--standard" href="/registrar/rollover?runId=${selected.id()}">Clear</a>
                        @endif
                    </div>
                </form>

                @if (dashboard.decisions() == null || dashboard.decisions().isEmpty())
                    <p class="b3c-box__empty">No student rollover decisions match the selected filters.</p>
                @else
                    <form method="post" action="/registrar/rollover/${selected.id()}/overrides" data-rollover-form data-run-editable="${canEditRun}">
                        @template.layout.csrf()
                        @if (filterSchoolId != null)
                            <input type="hidden" name="filterSchoolId" value="${filterSchoolId}">
                        @endif
                        @if (!cleanGradeFilter.isEmpty())
                            <input type="hidden" name="filterGrade" value="${cleanGradeFilter}">
                        @endif
                        @if (!cleanActionFilter.isEmpty())
                            <input type="hidden" name="filterAction" value="${cleanActionFilter}">
                        @endif

                        <div class="rg-table-scroll">
                            <table class="b3c-table rg-table" data-no-row-select>
                                <caption class="b3c-sr-only">Student year-end rollover decisions and inline overrides</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Student</th>
                                        <th scope="col">Current School &amp; Grade</th>
                                        <th scope="col">Rollover Action</th>
                                        <th scope="col">Target School</th>
                                        <th scope="col">Target Grade</th>
                                        <th scope="col">Override Note</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (RolloverDecisionRow row : dashboard.decisions())
                                        !{
                                            String origAction = row.action() == null ? "" : row.action().trim();
                                            String origTargetSchool = row.targetSchoolId() != null ? row.targetSchoolId().toString() : "";
                                            String origTargetGrade = row.targetGrade() == null ? "" : row.targetGrade().trim();
                                            String origNote = row.note() == null ? "" : row.note().trim();
                                        }
                                        <tr data-rollover-row="${row.id()}">
                                            <th scope="row">
                                                <div class="rg-cell-stack">
                                                    <a class="rg-link" href="/students/${row.studentId()}/withdraw-wizard" data-pii-blur>${row.studentName()}</a>
                                                    <div class="rg-cell-meta b3c-num">
                                                        <span data-pii-blur>${row.localId() != null && !row.localId().isBlank() ? row.localId() : "No local ID"}</span>
                                                        @if (row.manualOverride())
                                                            <span class="b3c-chip b3c-chip--info">Override</span>
                                                        @endif
                                                        @if (row.applied())
                                                            <span class="b3c-chip b3c-chip--ok">Applied</span>
                                                        @endif
                                                    </div>
                                                </div>
                                            </th>
                                            <td>
                                                <div class="rg-cell-stack">
                                                    <span class="rg-cell-primary">${row.fromSchoolName()}</span>
                                                    <span class="rg-cell-meta b3c-num">Grade ${row.fromGrade() != null ? row.fromGrade() : "—"}</span>
                                                </div>
                                            </td>
                                            <td>
                                                @if (canEditRun)
                                                    <input type="hidden" name="orig[${row.id()}][action]" value="${origAction}">
                                                    <select class="rg-select rg-select--cell" name="decisions[${row.id()}][action]" aria-label="Rollover action for decision ${row.id()}" data-rollover-input data-orig-value="${origAction}">
                                                        @for (RolloverAction act : actions)
                                                            <option value="${act.dbValue()}" selected="${act.dbValue().equalsIgnoreCase(origAction)}">${act.displayLabel()}</option>
                                                        @endfor
                                                    </select>
                                                @else
                                                    <span class="b3c-chip ${RegistrarLifecycleController.actionChipClass(row.action())}">${RegistrarLifecycleController.actionLabel(row.action())}</span>
                                                @endif
                                            </td>
                                            <td>
                                                @if (canEditRun)
                                                    <input type="hidden" name="orig[${row.id()}][targetSchoolId]" value="${origTargetSchool}">
                                                    <select class="rg-select rg-select--cell" name="decisions[${row.id()}][targetSchoolId]" aria-label="Target school for decision ${row.id()}" data-rollover-input data-orig-value="${origTargetSchool}">
                                                        <option value="" selected="${row.targetSchoolId() == null}">— None (Exit / Graduate) —</option>
                                                        @for (SchoolOption sc : dashboard.schools())
                                                            <option value="${sc.id()}" selected="${row.targetSchoolId() != null && row.targetSchoolId().longValue() == sc.id()}">${sc.name()}</option>
                                                        @endfor
                                                    </select>
                                                @else
                                                    <span>${row.targetSchoolName() != null && !row.targetSchoolName().isBlank() ? row.targetSchoolName() : "—"}</span>
                                                @endif
                                            </td>
                                            <td>
                                                @if (canEditRun)
                                                    <input type="hidden" name="orig[${row.id()}][targetGrade]" value="${origTargetGrade}">
                                                    <input class="rg-input rg-input--cell rg-input--grade b3c-num" type="text" maxlength="10" name="decisions[${row.id()}][targetGrade]" value="${origTargetGrade}" aria-label="Target grade for decision ${row.id()}" placeholder="—" data-rollover-input data-orig-value="${origTargetGrade}">
                                                @else
                                                    <span class="b3c-num">${row.targetGrade() != null && !row.targetGrade().isBlank() ? row.targetGrade() : "—"}</span>
                                                @endif
                                            </td>
                                            <td>
                                                @if (canEditRun)
                                                    <input type="hidden" name="orig[${row.id()}][note]" value="${origNote}">
                                                    <input class="rg-input rg-input--cell" type="text" maxlength="250" name="decisions[${row.id()}][note]" value="${origNote}" aria-label="Override note for decision ${row.id()}" placeholder="Optional rationale" data-rollover-input data-orig-value="${origNote}">
                                                @else
                                                    <span class="rg-cell-meta">${row.note() != null && !row.note().isBlank() ? row.note() : "—"}</span>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>

                        @if (canEditRun)
                            <div class="rg-fallback-bar" data-rollover-fallback-bar>
                                <span class="rg-field__hint">Edit any student's rollover action, destination school, grade, or note, then save overrides.</span>
                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save overrides</button>
                            </div>
                        @endif
                    </form>
                @endif
            </section>
        @endif

        @if (canEditRun)
            <div class="app-bar rg-app-bar" data-rollover-app-bar role="region" aria-label="Rollover override actions" hidden>
                <div class="app-bar__note rg-app-bar__note">
                    <strong class="app-bar__count rg-app-bar__title" data-rollover-dirty-count>0 unsaved rollover overrides</strong>
                    <span class="app-bar__sub rg-app-bar__sub">Ctrl+S to save · Esc to discard</span>
                </div>
                <div class="app-bar__commands rg-app-bar__commands">
                    <button type="button" class="app-bar__command rg-app-bar__command" data-rollover-save disabled>
                        <span class="app-bar__ring rg-app-bar__ring">@template.layout.icon(name = "save")</span>
                        <span class="app-bar__label">Save overrides</span>
                    </button>
                    <button type="button" class="app-bar__command rg-app-bar__command" data-rollover-discard disabled>
                        <span class="app-bar__ring rg-app-bar__ring">@template.layout.icon(name = "close")</span>
                        <span class="app-bar__label">Discard</span>
                    </button>
                </div>
            </div>
        @endif
    </div>
    <script src="/js/registrar_rollover.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
