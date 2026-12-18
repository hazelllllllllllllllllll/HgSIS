@import java.time.ZoneId
@import java.time.format.DateTimeFormatter
@import java.util.List
@import java.util.Locale
@import java.util.Set
@import java.util.stream.Collectors
@import org.hydrogen.domain.actioncenter.StudentActionCenterModels
@import org.hydrogen.domain.actioncenter.StudentActionCenterModels.ActionPlan
@import org.hydrogen.domain.actioncenter.StudentActionCenterModels.ExecutionResult
@import org.hydrogen.domain.actioncenter.StudentActionCenterModels.RunHistoryItem
@import org.hydrogen.domain.actioncenter.StudentActionCenterModels.SmartGroupView
@import org.hydrogen.domain.actioncenter.StudentActionCenterModels.StudentGroupView
@import org.hydrogen.domain.actioncenter.StudentActionCenterModels.StudentRow
@import org.hydrogen.web.security.TemplateSecurity
@import org.hydrogen.web.ui.shell.UiShellContext
@param String districtName
@param boolean privacyBlurred
@param List<StudentRow> allStudents
@param Set<Long> selectedIds
@param List<StudentGroupView> groups
@param List<SmartGroupView> smartGroups
@param List<String> counselorNames = List.of()
@param String activeGroupKey = ""
@param String prompt = ""
@param ActionPlan previewPlan = null
@param String previewToken = null
@param ExecutionResult lastResult = null
@param List<RunHistoryItem> recentRuns = List.of()
@param String notice = null
@param String errorMessage = null
!{
    var safeStudents = allStudents == null ? List.<StudentRow>of() : allStudents;
    var safeSelected = selectedIds == null ? Set.<Long>of() : selectedIds;
    var safeGroups = groups == null ? List.<StudentGroupView>of() : groups;
    var safeSmartGroups = smartGroups == null ? List.<SmartGroupView>of() : smartGroups;
    var safeCounselors = counselorNames == null ? List.<String>of() : counselorNames;
    var safeRecentRuns = recentRuns == null ? List.<RunHistoryItem>of() : recentRuns;
    String safeActiveGroup = activeGroupKey == null ? "" : activeGroupKey;
    String safePrompt = prompt == null ? "" : prompt;
    String initialSelectedCsv = safeSelected.stream().map(String::valueOf).collect(Collectors.joining(","));
    DateTimeFormatter detroitFormatter = DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US)
            .withZone(ZoneId.of("America/Detroit"));
    var terms = UiShellContext.terminology();
    String cspNonce = TemplateSecurity.cspNonce();
    String sampleCounselor = safeCounselors.isEmpty() ? "Jordan Alvarez" : safeCounselors.getFirst();
    boolean hasPreview = previewPlan != null;
    boolean hasHighRiskStep = hasPreview && previewPlan.steps().stream()
            .anyMatch(s -> StudentActionCenterModels.RISK_HIGH.equals(s.riskLevel()));
    boolean canExecutePlan = hasPreview
            && previewToken != null && !previewToken.isBlank()
            && previewPlan.targetCount() > 0
            && !previewPlan.steps().isEmpty();
}
@template.layout.b3c_shell(
    pageTitle = "Student Action Center",
    districtName = districtName,
    schoolName = UiShellContext.activeSchoolLabel(),
    privacyBlurred = privacyBlurred,
    currentPath = "/students/action-center",
    activeModule = "Students",
    extraCss = "/css/action_center.css",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num" data-sac-header-count>${safeSelected.size()}</b> of <b class="b3c-num">${safeStudents.size()}</b> selected</span>`,
    heading = "Student Action Center",
    headerActions = @`
        <a class="app-button app-button--standard" href="/students">@template.layout.icon(name = "arrow_back")Student Directory</a>
    `,
    main = @`
        <div class="sac-page" data-sac-workspace>
            <p class="sac-lead sac-print-hide">Select students or a smart group, describe the SIS actions in plain English, review the read-only plan, and confirm before anything changes.</p>

            @if (errorMessage != null && !errorMessage.isBlank())
                <div class="sac-banner sac-banner--error sac-print-hide" role="alert">
                    @template.layout.icon(name = "error")
                    <span>${errorMessage}</span>
                </div>
            @endif
            @if (notice != null && !notice.isBlank())
                <div class="sac-banner sac-banner--ok sac-print-hide" role="status" aria-live="polite" data-no-toast>
                    @template.layout.icon(name = "check_circle")
                    <span>${notice}</span>
                </div>
            @endif

            <div class="sac-grid">
                <div class="sac-col sac-col--left sac-print-hide">
                    <section class="sac-card" aria-labelledby="sac-smart-heading">
                        <div class="sac-card__head">
                            <h2 id="sac-smart-heading" class="sac-card__title">@template.layout.icon(name = "bolt")Smart Groups</h2>
                            <span class="sac-card__meta">Live counts</span>
                        </div>
                        <div class="sac-card__body">
                            @if (safeSmartGroups.isEmpty())
                                <p class="sac-empty">No smart groups are available for this scope.</p>
                            @else
                                <div class="sac-smart-grid">
                                    @for (var sg : safeSmartGroups)
                                        !{
                                            String tileTone = switch (sg.key()) {
                                                case StudentActionCenterModels.SMART_ALL_ACTIVE -> "sac-tile--accent";
                                                case StudentActionCenterModels.SMART_NO_COUNSELOR -> "sac-tile--indigo";
                                                case StudentActionCenterModels.SMART_MISSING_GUARDIAN_EMAIL -> "sac-tile--purple";
                                                case StudentActionCenterModels.SMART_GRADE_9_12 -> "sac-tile--blue";
                                                default -> "sac-tile--slate";
                                            };
                                            boolean isCurrentSmart = sg.key().equals(safeActiveGroup);
                                        }
                                        <a class="sac-tile ${tileTone}${isCurrentSmart ? " sac-tile--active" : ""}" href="/students/action-center?smartGroup=${sg.key()}" aria-current="${isCurrentSmart ? "true" : null}">
                                            <span class="sac-tile__count b3c-num">${sg.count()}</span>
                                            <span class="sac-tile__label">${sg.label()}</span>
                                            @if (!sg.description().isBlank())
                                                <span class="sac-tile__desc">${sg.description()}</span>
                                            @endif
                                        </a>
                                    @endfor
                                </div>
                            @endif
                        </div>
                    </section>

                    <section class="sac-card" aria-labelledby="sac-groups-heading">
                        <div class="sac-card__head">
                            <h2 id="sac-groups-heading" class="sac-card__title">@template.layout.icon(name = "groups")Saved Custom Groups</h2>
                            <span class="b3c-chip b3c-num">${safeGroups.size()}</span>
                        </div>
                        <div class="sac-card__body sac-stack">
                            @if (safeGroups.isEmpty())
                                <p class="sac-empty">No saved student groups yet. Check students below and save them as a reusable group.</p>
                            @else
                                <ul class="sac-group-list" role="list">
                                    @for (var g : safeGroups)
                                        !{boolean isCurrentGroup = ("group:" + g.id()).equals(safeActiveGroup);}
                                        <li class="sac-group-item${isCurrentGroup ? " sac-group-item--active" : ""}">
                                            <div class="sac-group-item__info">
                                                <span class="sac-group-item__name">${g.name()}</span>
                                                @if (!g.description().isBlank())
                                                    <span class="sac-group-item__desc">${g.description()}</span>
                                                @endif
                                            </div>
                                            <div class="sac-group-item__actions">
                                                <span class="b3c-chip b3c-num">${g.memberCount()} ${g.memberCount() == 1 ? "student" : "students"}</span>
                                                <a class="app-button app-button--standard sac-btn-sm" href="/students/action-center?groupId=${g.id()}">Load</a>
                                                <form method="post" action="/students/action-center/groups/${g.id()}/delete" class="sac-inline-form" data-sac-confirm="Delete saved group &quot;${g.name()}&quot;? Students and records are not affected.">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--standard app-button--danger sac-btn-sm" aria-label="Delete group ${g.name()}">@template.layout.icon(name = "delete")Delete</button>
                                                </form>
                                            </div>
                                        </li>
                                    @endfor
                                </ul>
                            @endif

                            <form method="post" action="/students/action-center/groups" class="sac-save-group" data-sac-group-form>
                                @template.layout.csrf()
                                <input type="hidden" name="ids" value="${initialSelectedCsv}" data-sac-group-ids>
                                <h3 class="sac-subhead">Save Selection as Group</h3>
                                <p class="sac-hint" data-sac-group-selected-hint>
                                    @if (safeSelected.isEmpty())
                                        Check students in the picker below, then save them here.
                                    @else
                                        Saves the ${safeSelected.size()} currently selected ${safeSelected.size() == 1 ? "student" : "students"}.
                                    @endif
                                </p>
                                <div class="sac-field">
                                    <label class="sac-label" for="sac-group-name">Group name</label>
                                    <input id="sac-group-name" class="sac-input" type="text" name="name" maxlength="120" required placeholder="Credit Recovery Cohort">
                                </div>
                                <div class="sac-field">
                                    <label class="sac-label" for="sac-group-desc">Description (optional)</label>
                                    <input id="sac-group-desc" class="sac-input" type="text" name="description" maxlength="400" placeholder="Who belongs to this cohort">
                                </div>
                                <div class="sac-actions">
                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "save")Save Group</button>
                                </div>
                            </form>
                        </div>
                    </section>

                    <section class="sac-card" aria-labelledby="sac-picker-heading">
                        <div class="sac-card__head">
                            <h2 id="sac-picker-heading" class="sac-card__title">@template.layout.icon(name = "person")Student Picker</h2>
                            <span class="sac-count-badge b3c-num" data-sac-selected-badge aria-live="polite">${safeSelected.size()} selected</span>
                        </div>
                        <div class="sac-card__body sac-stack">
                            @if (safeStudents.isEmpty())
                                <p class="sac-empty">No students are available in your active scope.</p>
                            @else
                                <div class="sac-picker-controls">
                                    <div class="sac-field sac-picker-controls__search">
                                        <label class="sac-label" for="sac-student-filter">Filter students</label>
                                        <input id="sac-student-filter" class="sac-input" type="search" placeholder="Name, ${terms.localIdLabel()}, grade, or counselor" autocomplete="off" data-sac-filter>
                                    </div>
                                    <div class="sac-picker-controls__btns">
                                        <button type="button" class="app-button app-button--standard sac-btn-sm" data-sac-select-all>Select All</button>
                                        <button type="button" class="app-button app-button--standard sac-btn-sm" data-sac-clear-all>Clear</button>
                                    </div>
                                </div>

                                <ul class="sac-student-list" role="list" data-sac-student-list>
                                    @for (var st : safeStudents)
                                        !{
                                            String searchKey = (st.displayName() + " " + st.sisId() + " " + st.gradeLevel()
                                                    + " " + st.schoolName() + " " + st.counselorName() + " " + st.status())
                                                    .toLowerCase(Locale.ROOT);
                                            boolean isChecked = safeSelected.contains(st.studentId());
                                        }
                                        <li class="sac-student-row" data-sac-student-row data-sac-search="${searchKey}">
                                            <label class="sac-student-row__label">
                                                <input type="checkbox" class="app-check__input sac-student-row__check" name="studentIds" value="${st.studentId()}" form="sac-plan-form" data-sac-student-checkbox checked="${isChecked}">
                                                <span class="sac-student-row__text">
                                                    <span class="sac-student-row__name" data-pii-blur>${st.displayName()}</span>
                                                    <span class="sac-student-row__meta">
                                                        @if (!st.sisId().isBlank())
                                                            <span class="b3c-num" data-pii-blur>${st.sisId()}</span>
                                                        @endif
                                                        @if (!st.gradeLevel().isBlank())
                                                            <span>· Gr ${st.gradeLevel()}</span>
                                                        @endif
                                                        @if (!st.schoolName().isBlank())
                                                            <span>· ${st.schoolName()}</span>
                                                        @endif
                                                        @if (!st.counselorName().isBlank())
                                                            <span>· Counselor: ${st.counselorName()}</span>
                                                        @endif
                                                    </span>
                                                </span>
                                                <span class="sac-student-row__badges">
                                                    @if (st.hasPortalAccount())
                                                        <span class="sac-pill sac-pill--ok">Portal</span>
                                                    @endif
                                                    @if (!st.status().isBlank() && !"active".equalsIgnoreCase(st.status()))
                                                        <span class="sac-pill sac-pill--warn">${st.status()}</span>
                                                    @endif
                                                </span>
                                            </label>
                                        </li>
                                    @endfor
                                </ul>
                                <p class="sac-hint" data-sac-filter-empty hidden>No students match your filter. Checked students outside the filter remain selected.</p>
                            @endif
                        </div>
                    </section>
                </div>

                <div class="sac-col sac-col--right">
                    <section class="sac-card sac-print-hide" aria-labelledby="sac-composer-heading">
                        <div class="sac-card__head">
                            <h2 id="sac-composer-heading" class="sac-card__title">@template.layout.icon(name = "edit_note")Plain-English Action Composer</h2>
                            <span class="sac-card__meta">Preview before executing</span>
                        </div>
                        <div class="sac-card__body sac-stack">
                            <form id="sac-plan-form" method="post" action="/students/action-center/preview" class="sac-stack" data-sac-plan-form>
                                @template.layout.csrf()
                                <div class="sac-field">
                                    <label class="sac-label" for="sac-prompt">What should happen for the selected students?</label>
                                    <textarea id="sac-prompt" class="sac-textarea" name="prompt" rows="4" maxlength="1000" required placeholder="Example: Add to group Credit Recovery, assign counselor ${sampleCounselor}, and flag for counselor check-in" data-sac-prompt>${safePrompt}</textarea>
                                    <p class="sac-hint">Chain multiple actions with commas, semicolons, or “and”. Each action becomes an audited step in the preview.</p>
                                </div>

                                <div class="sac-starters" role="group" aria-labelledby="sac-starters-label">
                                    <p id="sac-starters-label" class="sac-label">Quick Starters (1-click fill)</p>
                                    <div class="sac-starters-grid">
                                        <button type="button" class="sac-starter sac-starter--indigo" data-prompt-template="Assign counselor ${sampleCounselor}">
                                            <span class="sac-starter__top">@template.layout.icon(name = "assignment_ind")<span class="sac-starter__title">Assign Counselor</span></span>
                                            <span class="sac-starter__body">Set primary counselor to ${sampleCounselor}</span>
                                        </button>
                                        <button type="button" class="sac-starter sac-starter--purple" data-prompt-template="Flag for counselor check-in: Academic progress review; Email guardians: Your student is scheduled for a brief counselor check-in this week.">
                                            <span class="sac-starter__top">@template.layout.icon(name = "mail")<span class="sac-starter__title">Check-In + Family Notice</span></span>
                                            <span class="sac-starter__body">Log conference note and queue guardian email</span>
                                        </button>
                                        <button type="button" class="sac-starter sac-starter--teal" data-prompt-template="Generate student portal login slips">
                                            <span class="sac-starter__top">@template.layout.icon(name = "description")<span class="sac-starter__title">Portal Handout Slips</span></span>
                                            <span class="sac-starter__body">Prepare printable student login cards</span>
                                        </button>
                                        <button type="button" class="sac-starter sac-starter--blue" data-prompt-template="Add to group Credit Recovery">
                                            <span class="sac-starter__top">@template.layout.icon(name = "group_add")<span class="sac-starter__title">Group Enrollment</span></span>
                                            <span class="sac-starter__body">Add selected students to a saved cohort</span>
                                        </button>
                                    </div>
                                </div>

                                @if (!safeCounselors.isEmpty())
                                    <p class="sac-hint">Active counselors in scope: @for (int ci = 0; ci < Math.min(safeCounselors.size(), 8); ci++)@if (ci > 0), @endif<strong>${safeCounselors.get(ci)}</strong>@endfor@if (safeCounselors.size() > 8) and ${safeCounselors.size() - 8} more@endif.</p>
                                @endif

                                <div class="sac-composer-footer">
                                    <button type="submit" class="app-button app-button--main sac-btn-lg">@template.layout.icon(name = "fact_check")Preview Action Plan</button>
                                    <span class="sac-target-summary b3c-num" data-sac-target-summary aria-live="polite">
                                        @if (safeSelected.isEmpty())
                                            No students selected yet.
                                        @else
                                            Ready to preview on ${safeSelected.size()} ${safeSelected.size() == 1 ? "student" : "students"}.
                                        @endif
                                    </span>
                                </div>
                            </form>
                        </div>
                    </section>

                    @if (hasPreview)
                        <section class="sac-card sac-card--preview sac-print-hide" aria-labelledby="sac-preview-heading" data-sac-preview-card>
                            <div class="sac-card__head">
                                <h2 id="sac-preview-heading" class="sac-card__title">@template.layout.icon(name = "fact_check")Review &amp; Confirm Action Plan</h2>
                                <div class="sac-inline-chips">
                                    <span class="b3c-chip">${StudentActionCenterModels.PLANNER_MODE_AI_ASSISTED.equals(previewPlan.plannerMode()) ? "AI-Assisted Planner" : "Deterministic Planner"}</span>
                                    <span class="b3c-chip b3c-chip--ok b3c-num">${previewPlan.targetCount()} ${previewPlan.targetCount() == 1 ? "student" : "students"}</span>
                                </div>
                            </div>
                            <div class="sac-card__body sac-stack">
                                <div class="sac-callout sac-callout--info">
                                    @template.layout.icon(name = "info")
                                    <span><strong>Read-only preview:</strong> nothing has changed yet. Confirm below to run all planned steps on ${previewPlan.targetCount()} ${previewPlan.targetCount() == 1 ? "student" : "students"}.</span>
                                </div>

                                <div class="sac-callout sac-callout--warn" data-sac-stale-warning role="status" hidden>
                                    @template.layout.icon(name = "warning")
                                    <span><strong>Selection or instruction changed.</strong> Preview again so this plan matches your updated students and prompt.</span>
                                </div>

                                <p class="sac-prompt-quote"><strong>Instruction:</strong> ${previewPlan.prompt()}</p>

                                @if (!previewPlan.warnings().isEmpty())
                                    <div class="sac-callout sac-callout--warn" role="status">
                                        @template.layout.icon(name = "warning")
                                        <ul class="sac-callout__list">
                                            @for (var w : previewPlan.warnings())
                                                <li>${w}</li>
                                            @endfor
                                        </ul>
                                    </div>
                                @endif

                                @if (!previewPlan.unrecognizedFragments().isEmpty())
                                    <div class="sac-callout sac-callout--warn" role="status">
                                        @template.layout.icon(name = "help_outline")
                                        <div>
                                            <strong>Unrecognized instruction fragments (will be skipped):</strong>
                                            <ul class="sac-callout__list">
                                                @for (var frag : previewPlan.unrecognizedFragments())
                                                    <li><code>${frag}</code></li>
                                                @endfor
                                            </ul>
                                        </div>
                                    </div>
                                @endif

                                @if (previewPlan.steps().isEmpty())
                                    <p class="sac-empty">No executable actions were matched. Edit the instruction above and preview again.</p>
                                @else
                                    <ol class="sac-steps" role="list">
                                        @for (int idx = 0; idx < previewPlan.steps().size(); idx++)
                                            !{
                                                var step = previewPlan.steps().get(idx);
                                                String riskClass = StudentActionCenterModels.RISK_HIGH.equals(step.riskLevel())
                                                        ? "sac-risk--high"
                                                        : (StudentActionCenterModels.RISK_MEDIUM.equals(step.riskLevel()) ? "sac-risk--medium" : "sac-risk--low");
                                                String riskText = StudentActionCenterModels.RISK_HIGH.equals(step.riskLevel())
                                                        ? "High Risk"
                                                        : (StudentActionCenterModels.RISK_MEDIUM.equals(step.riskLevel()) ? "Medium Risk" : "Low Risk");
                                            }
                                            <li class="sac-step">
                                                <span class="sac-step__num b3c-num">${idx + 1}</span>
                                                <div class="sac-step__main">
                                                    <div class="sac-step__head">
                                                        <strong class="sac-step__label">${step.label()}</strong>
                                                        <div class="sac-inline-chips">
                                                            <span class="sac-risk ${riskClass}">${riskText}</span>
                                                            <span class="sac-pill">${step.reversible() ? "Reversible" : "Audited Log"}</span>
                                                        </div>
                                                    </div>
                                                    <p class="sac-step__detail">${step.detail()}</p>
                                                </div>
                                            </li>
                                        @endfor
                                    </ol>
                                @endif

                                <div class="sac-preview-actions">
                                    <form method="post" action="/students/action-center/execute" class="sac-inline-form">
                                        @template.layout.csrf()
                                        <input type="hidden" name="previewToken" value="${previewToken != null ? previewToken : ""}">
                                        <input type="hidden" name="confirmRun" value="true">
                                        <button type="submit" class="app-button app-button--main sac-btn-lg${hasHighRiskStep ? " app-button--danger" : ""}" disabled="${!canExecutePlan}">
                                            @template.layout.icon(name = "check")Confirm &amp; Execute on ${previewPlan.targetCount()} ${previewPlan.targetCount() == 1 ? "Student" : "Students"}
                                        </button>
                                    </form>
                                    <form method="post" action="/students/action-center/cancel" class="sac-inline-form">
                                        @template.layout.csrf()
                                        <button type="submit" class="app-button app-button--standard sac-btn-lg">@template.layout.icon(name = "close")Cancel</button>
                                    </form>
                                </div>
                            </div>
                        </section>
                    @endif

                    @if (lastResult != null)
                        <section class="sac-card sac-card--results" aria-labelledby="sac-results-heading" data-sac-results-card>
                            <div class="sac-card__head sac-print-hide">
                                <h2 id="sac-results-heading" class="sac-card__title">@template.layout.icon(name = "task_alt")Execution Results</h2>
                                <div class="sac-inline-chips">
                                    <span class="b3c-chip b3c-num">Run #${lastResult.runId()}</span>
                                    @if (StudentActionCenterModels.RUN_COMPLETED.equals(lastResult.status()))
                                        <span class="b3c-chip b3c-chip--ok">Completed</span>
                                    @elseif (StudentActionCenterModels.RUN_PARTIAL.equals(lastResult.status()))
                                        <span class="b3c-chip b3c-chip--warn">Partial</span>
                                    @else
                                        <span class="b3c-chip b3c-chip--danger">Failed</span>
                                    @endif
                                </div>
                            </div>
                            <div class="sac-card__body sac-stack">
                                @if (!lastResult.summaryText().isBlank())
                                    <p class="sac-hint sac-print-hide">${lastResult.summaryText()}</p>
                                @endif

                                <div class="sac-summary-strip sac-print-hide">
                                    <div class="sac-summary-tile sac-summary-tile--ok">
                                        <span class="sac-summary-tile__value b3c-num">${lastResult.succeededCount()}</span>
                                        <span class="sac-summary-tile__label">Succeeded</span>
                                    </div>
                                    <div class="sac-summary-tile sac-summary-tile--skip">
                                        <span class="sac-summary-tile__value b3c-num">${lastResult.skippedCount()}</span>
                                        <span class="sac-summary-tile__label">Skipped</span>
                                    </div>
                                    <div class="sac-summary-tile sac-summary-tile--fail">
                                        <span class="sac-summary-tile__value b3c-num">${lastResult.failedCount()}</span>
                                        <span class="sac-summary-tile__label">Failed</span>
                                    </div>
                                </div>

                                @if (!lastResult.slips().isEmpty())
                                    <section class="sac-slips" aria-labelledby="sac-slips-heading" data-sac-slips>
                                        <div class="sac-slips__head sac-print-hide">
                                            <div>
                                                <h3 id="sac-slips-heading" class="sac-subhead">Printable Classroom Handout Slips</h3>
                                                <p class="sac-hint">${lastResult.slips().size()} ${lastResult.slips().size() == 1 ? "slip" : "slips"} ready. Cut along the dashed lines to hand out in class.</p>
                                            </div>
                                            <button type="button" class="app-button app-button--main" data-sac-print-slips>@template.layout.icon(name = "description")Print Slips</button>
                                        </div>
                                        <ul class="sac-slip-grid" role="list">
                                            @for (var slip : lastResult.slips())
                                                <li class="sac-slip">
                                                    <p class="sac-slip__header">${slip.schoolName()} · ${slip.slipTitle()}</p>
                                                    <p class="sac-slip__student" data-pii-blur>${slip.studentName()}</p>
                                                    <p class="sac-slip__meta">
                                                        @if (!slip.gradeLevel().isBlank())
                                                            <span>Grade ${slip.gradeLevel()}</span>
                                                        @endif
                                                        @if (!slip.sisId().isBlank())
                                                            <span> · ${terms.localIdLabel()}: <strong class="b3c-num" data-pii-blur>${slip.sisId()}</strong></span>
                                                        @endif
                                                    </p>
                                                    <p class="sac-slip__code b3c-num">${slip.codeOrLink()}</p>
                                                    <p class="sac-slip__instructions">${slip.instructions()}</p>
                                                </li>
                                            @endfor
                                        </ul>
                                    </section>
                                @endif

                                @if (!lastResult.outcomes().isEmpty())
                                    <div class="sac-table-wrap sac-print-hide">
                                        <table class="sac-table" data-no-row-select>
                                            <caption class="visually-hidden">Per-student execution outcomes for Student Action Center run ${lastResult.runId()}</caption>
                                            <thead>
                                                <tr>
                                                    <th scope="col">Student</th>
                                                    <th scope="col">${terms.localIdLabel()}</th>
                                                    <th scope="col">Action</th>
                                                    <th scope="col">Outcome</th>
                                                    <th scope="col">Details</th>
                                                </tr>
                                            </thead>
                                            <tbody>
                                                @for (var outcome : lastResult.outcomes())
                                                    !{
                                                        String actionText = outcome.actionKind().replace('_', ' ');
                                                        if (!actionText.isBlank()) {
                                                            actionText = Character.toUpperCase(actionText.charAt(0)) + actionText.substring(1);
                                                        }
                                                    }
                                                    <tr>
                                                        <td><a href="/students/${outcome.studentId()}/record"><span data-pii-blur>${outcome.studentName()}</span></a></td>
                                                        <td class="b3c-num"><span data-pii-blur>${outcome.sisId().isBlank() ? "Not on file" : outcome.sisId()}</span></td>
                                                        <td>${actionText}</td>
                                                        <td>
                                                            @if (StudentActionCenterModels.OUTCOME_OK.equals(outcome.status()))
                                                                <span class="b3c-chip b3c-chip--ok">Succeeded</span>
                                                            @elseif (StudentActionCenterModels.OUTCOME_SKIPPED.equals(outcome.status()))
                                                                <span class="b3c-chip b3c-chip--warn">Skipped</span>
                                                            @else
                                                                <span class="b3c-chip b3c-chip--danger">Failed</span>
                                                            @endif
                                                        </td>
                                                        <td>${outcome.message()}</td>
                                                    </tr>
                                                @endfor
                                            </tbody>
                                        </table>
                                    </div>
                                @endif
                            </div>
                        </section>
                    @endif

                    <section class="sac-card sac-print-hide" aria-labelledby="sac-history-heading">
                        <div class="sac-card__head">
                            <h2 id="sac-history-heading" class="sac-card__title">@template.layout.icon(name = "history")Recent Audited Runs</h2>
                            <span class="b3c-chip b3c-num">${safeRecentRuns.size()}</span>
                        </div>
                        <div class="sac-card__body">
                            @if (safeRecentRuns.isEmpty())
                                <p class="sac-empty">No Action Center runs have been recorded yet.</p>
                            @else
                                <div class="sac-table-wrap">
                                    <table class="sac-table" data-no-row-select>
                                        <caption class="visually-hidden">Recent audited Student Action Center runs</caption>
                                        <thead>
                                            <tr>
                                                <th scope="col">When</th>
                                                <th scope="col">Staff Member</th>
                                                <th scope="col">Instruction</th>
                                                <th scope="col">Targets</th>
                                                <th scope="col">Outcomes</th>
                                                <th scope="col">Status</th>
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for (var run : safeRecentRuns)
                                                !{String whenLabel = run.createdAt() != null ? detroitFormatter.format(run.createdAt()) : "Not on file";}
                                                <tr>
                                                    <td class="b3c-num sac-nowrap">${whenLabel}</td>
                                                    <td>${run.actorName().isBlank() ? "Staff" : run.actorName()}</td>
                                                    <td>${run.prompt()}</td>
                                                    <td class="b3c-num">${run.targetCount()}</td>
                                                    <td class="b3c-num sac-nowrap">${run.succeededCount()} ok · ${run.skippedCount()} skip · ${run.failedCount()} fail</td>
                                                    <td>
                                                        @if (StudentActionCenterModels.RUN_COMPLETED.equals(run.status()))
                                                            <span class="b3c-chip b3c-chip--ok">Completed</span>
                                                        @elseif (StudentActionCenterModels.RUN_PARTIAL.equals(run.status()))
                                                            <span class="b3c-chip b3c-chip--warn">Partial</span>
                                                        @else
                                                            <span class="b3c-chip b3c-chip--danger">Failed</span>
                                                        @endif
                                                    </td>
                                                </tr>
                                            @endfor
                                        </tbody>
                                    </table>
                                </div>
                            @endif
                        </div>
                    </section>
                </div>
            </div>
            <script src="/js/student_action_center.js" defer nonce="${cspNonce}"></script>
        </div>
    `
)
