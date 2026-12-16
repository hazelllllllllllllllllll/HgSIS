@import org.hydrogen.domain.onboarding.DistrictOnboardingModels.CheckStatus
@import org.hydrogen.domain.onboarding.DistrictOnboardingModels.DataCounts
@import org.hydrogen.domain.onboarding.DistrictOnboardingModels.LaunchStatus
@import org.hydrogen.domain.onboarding.DistrictOnboardingModels.LaunchpadSnapshot
@import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingStage
@import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingState
@import org.hydrogen.domain.onboarding.DistrictOnboardingModels.ReadinessCheck
@import org.hydrogen.web.onboarding.DistrictOnboardingController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param LaunchpadSnapshot snapshot
@param String notice = null
@param String error = null
!{
    OnboardingState state = snapshot.state();
    DataCounts counts = snapshot.counts();
    int totalRecords = counts.schools() + counts.staff() + counts.students() + counts.guardians() + counts.sections() + counts.schedules();
    boolean isLive = state.status() == LaunchStatus.LIVE;
    boolean canLaunch = !isLive && snapshot.blockerCount() == 0 && !state.sandboxMode();
    String statusTileClass = isLive ? "onb-fig--ok"
            : (state.status() == LaunchStatus.READY_FOR_LAUNCH ? "onb-fig--accent"
                    : (state.sandboxMode() ? "onb-fig--warn" : "onb-fig--neutral"));
    String statusLabel = DistrictOnboardingController.formatLaunchStatus(state.status());
}

@template.layout.b3c_shell(
    pageTitle = "District Onboarding",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "District Onboarding",
    heading = "District Onboarding",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.onboarding.pivots(activeTab = "checklist")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/district/onboarding/import">@template.layout.icon(name = "upload_file")Legacy Data Import</a>
        <a class="app-button app-button--standard" href="/district/onboarding/handoff">@template.layout.icon(name = "article")Printable Handoff</a>
    `,
    main = @`
    <div class="onb-page">
        @if (notice != null && !notice.isBlank())
            <div class="onb-banner onb-banner--ok" role="status">
                <div class="onb-banner__body">
                    @template.layout.icon(name = "check")
                    <div>
                        <p class="onb-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="onb-banner onb-banner--danger" role="alert">
                <div class="onb-banner__body">
                    @template.layout.icon(name = "warning")
                    <div>
                        <p class="onb-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <dl class="b3c-figures">
            <div class="onb-fig--accent">
                <dt>Launch Progress</dt>
                <dd class="b3c-num">${snapshot.percentComplete()}% <small>${snapshot.completedStages()} of ${snapshot.totalStages()} stages</small></dd>
            </div>
            <div class="onb-fig--neutral">
                <dt>Data Loaded</dt>
                <dd class="b3c-num">${totalRecords} <small>${counts.schools()} schools · ${counts.students()} students · ${counts.staff()} staff</small></dd>
            </div>
            <div class="${snapshot.blockerCount() > 0 ? "onb-fig--danger" : "onb-fig--ok"}">
                <dt>Critical Blockers</dt>
                <dd class="b3c-num">${snapshot.blockerCount()} <small>${snapshot.blockerCount() == 0 ? "Clear to launch" : "Action required"}</small></dd>
            </div>
            <div class="${statusTileClass}">
                <dt>Go-Live Status</dt>
                <dd>${statusLabel} <small>${state.sandboxMode() ? "Sandbox sample data" : (state.targetGoLiveDate() != null ? "Target " + state.targetGoLiveDate() : "Target date not set")}</small></dd>
            </div>
        </dl>

        <section class="b3c-box" aria-labelledby="onb-overview-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="onb-overview-title">Readiness Progress &amp; Live Data Inventory</h2>
                <span class="b3c-box__meta">${snapshot.completedStages()} of ${snapshot.totalStages()} stages complete</span>
            </div>
            <div class="onb-stack">
                <div class="onb-progress-wrap">
                    <div class="onb-progress-head">
                        <span class="onb-progress-label">Overall launch readiness</span>
                        <span class="onb-progress-meta">${snapshot.percentComplete()}%</span>
                    </div>
                    <progress class="onb-progress-bar" value="${snapshot.percentComplete()}" max="100" aria-label="Overall launch readiness"></progress>
                </div>
                <div class="onb-counts-grid">
                    <div class="onb-count-cell"><div class="onb-count-cell__label">Buildings / Schools</div><div class="onb-count-cell__value">${counts.schools()}</div></div>
                    <div class="onb-count-cell"><div class="onb-count-cell__label">School Years</div><div class="onb-count-cell__value">${counts.schoolYears()}</div></div>
                    <div class="onb-count-cell"><div class="onb-count-cell__label">Marking Terms</div><div class="onb-count-cell__value">${counts.terms()}</div></div>
                    <div class="onb-count-cell"><div class="onb-count-cell__label">Staff Accounts</div><div class="onb-count-cell__value">${counts.staff()}</div></div>
                    <div class="onb-count-cell"><div class="onb-count-cell__label">Active Students</div><div class="onb-count-cell__value">${counts.students()}</div></div>
                    <div class="onb-count-cell"><div class="onb-count-cell__label">Guardians Linked</div><div class="onb-count-cell__value">${counts.guardians()}</div></div>
                    <div class="onb-count-cell"><div class="onb-count-cell__label">Class Sections</div><div class="onb-count-cell__value">${counts.sections()}</div></div>
                    <div class="onb-count-cell"><div class="onb-count-cell__label">Student Schedules</div><div class="onb-count-cell__value">${counts.schedules()}</div></div>
                </div>
            </div>
        </section>

        @if (!isLive)
            @if (!state.sandboxMode())
                <section class="onb-sandbox" aria-labelledby="onb-sandbox-title">
                    <div class="onb-sandbox__copy">
                        <h2 class="onb-sandbox__title" id="onb-sandbox-title">@template.layout.icon(name = "play_arrow")Try Sandbox Mode</h2>
                        <p class="onb-sandbox__text">Load realistic sample buildings, staff, students, guardians, and schedules so your team can walk through daily attendance, gradebook, and print packets before running your real legacy SIS migration.</p>
                    </div>
                    <div class="onb-sandbox__actions">
                        <form method="post" action="/district/onboarding/sandbox/load" class="onb-inline-form">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "play_arrow")Try Sandbox Mode</button>
                        </form>
                        <a class="app-button app-button--main" href="/district/onboarding/import">@template.layout.icon(name = "upload_file")Start Real Import</a>
                    </div>
                </section>
            @else
                <section class="onb-sandbox onb-sandbox--active" role="region" aria-labelledby="onb-sandbox-active-title">
                    <div class="onb-sandbox__copy">
                        <h2 class="onb-sandbox__title" id="onb-sandbox-active-title">@template.layout.icon(name = "warning")Sandbox Mode Active — Sample Data Loaded</h2>
                        <p class="onb-sandbox__text">Your district currently contains sandbox sample records for training and testing. Clear sample data before importing your real rosters or marking the district live.</p>
                    </div>
                    <div class="onb-sandbox__actions">
                        <form method="post" action="/district/onboarding/sandbox/clear" class="onb-inline-form">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--danger">@template.layout.icon(name = "delete")Clear Sample Data &amp; Start Real Import</button>
                        </form>
                    </div>
                </section>
            @endif
        @endif

        <div class="onb-stage-list" aria-label="Seven-stage district readiness checklist">
            @for (OnboardingStage stage : snapshot.stages())
                !{
                    boolean hasBlocker = stage.checks().stream().anyMatch(c -> c.status() == CheckStatus.BLOCKER);
                    String headMod = stage.complete() ? "b3c-box__head--ok" : (hasBlocker ? "b3c-box__head--action" : "b3c-box__head--warn");
                }
                <section class="b3c-box onb-stage-card" id="stage-${stage.key()}" aria-labelledby="stage-title-${stage.key()}">
                    <div class="b3c-box__head ${headMod}">
                        <h2 class="b3c-box__title" id="stage-title-${stage.key()}">Stage ${stage.number()}: ${stage.title()}</h2>
                        <div class="onb-stage-head__right">
                            <span class="b3c-box__meta b3c-num">${stage.completedChecks()} / ${stage.totalChecks()} checks</span>
                            @if (stage.complete())
                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Complete</span>
                            @elseif (hasBlocker)
                                <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "error")Blocker</span>
                            @else
                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")Action Needed</span>
                            @endif
                        </div>
                    </div>
                    @if (stage.description() != null && !stage.description().isBlank())
                        <p class="onb-stage-desc">${stage.description()}</p>
                    @endif
                    <ul class="onb-checks">
                        @for (ReadinessCheck check : stage.checks())
                            !{
                                String rowMod = switch (check.status()) {
                                    case COMPLETE -> "onb-check--complete";
                                    case ACTION_NEEDED -> "onb-check--action";
                                    case BLOCKER -> "onb-check--blocker";
                                    case SKIPPED -> "onb-check--skipped";
                                };
                                String chipClass = switch (check.status()) {
                                    case COMPLETE -> "b3c-chip--ok";
                                    case ACTION_NEEDED -> "b3c-chip--warn";
                                    case BLOCKER -> "b3c-chip--alert";
                                    case SKIPPED -> "b3c-chip--info";
                                };
                                String chipIcon = switch (check.status()) {
                                    case COMPLETE -> "check";
                                    case ACTION_NEEDED -> "warning";
                                    case BLOCKER -> "error";
                                    case SKIPPED -> "block";
                                };
                                String chipLabel = switch (check.status()) {
                                    case COMPLETE -> "Complete";
                                    case ACTION_NEEDED -> "Action Needed";
                                    case BLOCKER -> "Blocker";
                                    case SKIPPED -> "Skipped (N/A)";
                                };
                            }
                            <li class="onb-check ${rowMod}">
                                <div class="onb-check__status">
                                    <span class="b3c-chip ${chipClass}">@template.layout.icon(name = chipIcon)${chipLabel}</span>
                                </div>
                                <div class="onb-check__info">
                                    <p class="onb-check__label">${check.label()}</p>
                                    @if (check.detail() != null && !check.detail().isBlank())
                                        <p class="onb-check__detail">${check.detail()}</p>
                                    @endif
                                    @if (check.overrideNote() != null && !check.overrideNote().isBlank())
                                        <p class="onb-check__note">Note: ${check.overrideNote()}</p>
                                    @endif
                                </div>
                                <div class="onb-check__actions">
                                    @if (check.actionHref() != null && !check.actionHref().isBlank())
                                        <a class="app-button app-button--standard" href="${check.actionHref()}">${check.actionLabel() != null && !check.actionLabel().isBlank() ? check.actionLabel() : "Open"}</a>
                                    @endif
                                    @if (check.optional() && !isLive)
                                        <form method="post" action="/district/onboarding/checks/override" class="onb-inline-form">
                                            @template.layout.csrf()
                                            <input type="hidden" name="checkKey" value="${check.key()}">
                                            <input type="hidden" name="skipped" value="${check.status() != CheckStatus.SKIPPED ? "true" : "false"}">
                                            <input type="hidden" name="note" value="${check.status() != CheckStatus.SKIPPED ? "Marked N/A by district admin" : ""}">
                                            @if (check.status() == CheckStatus.SKIPPED)
                                                <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "restore")Restore</button>
                                            @else
                                                <button type="submit" class="app-button app-button--text">Mark N/A</button>
                                            @endif
                                        </form>
                                    @endif
                                </div>
                            </li>
                        @endfor
                    </ul>
                </section>
            @endfor
        </div>

        <section class="b3c-box" id="implementation-plan" aria-labelledby="onb-plan-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="onb-plan-title">Implementation Plan &amp; Go-Live Sign-Off</h2>
                <span class="b3c-box__meta">Included on the printable District Handoff Sheet</span>
            </div>
            <div class="onb-stack">
                <form method="post" action="/district/onboarding/plan" class="onb-stack">
                    @template.layout.csrf()
                    <div class="onb-form-grid">
                        <label class="onb-field">
                            <span class="onb-field__label">Target Go-Live Date</span>
                            <input class="onb-input" type="date" name="targetGoLiveDate" value="${state.targetGoLiveDate() != null ? state.targetGoLiveDate().toString() : ""}">
                            <span class="onb-field__hint">Planned cutover date for daily attendance and teacher sign-in.</span>
                        </label>
                        <label class="onb-field">
                            <span class="onb-field__label">Implementation Lead</span>
                            <input class="onb-input" type="text" name="implementationLead" value="${state.implementationLead() != null ? state.implementationLead() : ""}" maxlength="120" placeholder="e.g. Jordan Rivera, Director of Student Data">
                            <span class="onb-field__hint">Primary district or regional coordinator overseeing cutover.</span>
                        </label>
                        <label class="onb-field onb-form-grid--full">
                            <span class="onb-field__label">Handoff Notes &amp; Cutover Runbook</span>
                            <textarea class="onb-textarea" name="handoffNotes" maxlength="4000" placeholder="Record key milestones, legacy export cutoff timestamps, bell-schedule verification notes, and Day-1 support contacts.">${state.handoffNotes() != null ? state.handoffNotes() : ""}</textarea>
                        </label>
                    </div>
                    <div class="onb-actions">
                        <span class="onb-field__hint">Changes are saved to your district onboarding record and appear immediately on the Printable Handoff sheet.</span>
                        <div class="onb-actions__group">
                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "save")Save Implementation Plan</button>
                        </div>
                    </div>
                </form>

                <div class="onb-signoff-bar">
                    @if (!isLive)
                        <div class="onb-signoff-bar__copy">
                            <h3 class="onb-signoff-bar__title">Go-Live Sign-Off</h3>
                            @if (state.sandboxMode())
                                <p class="onb-signoff-bar__text">Clear Sandbox sample data before marking the district live.</p>
                            @elseif (snapshot.blockerCount() > 0)
                                <p class="onb-signoff-bar__text">Resolve all ${snapshot.blockerCount()} critical blocker(s) in the checklist above to enable Go-Live sign-off.</p>
                            @else
                                <p class="onb-signoff-bar__text">All critical blockers are clear. Mark your district live to record the official launch timestamp and lock Sandbox Mode.</p>
                            @endif
                        </div>
                        <form method="post" action="/district/onboarding/launch" class="onb-inline-form">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--main" disabled="${!canLaunch}">@template.layout.icon(name = "verified")Mark District Live</button>
                        </form>
                    @else
                        <div class="onb-signoff-bar__copy">
                            <h3 class="onb-signoff-bar__title">District Marked Live</h3>
                            <p class="onb-signoff-bar__text">Launched on ${DistrictOnboardingController.formatTimestamp(state.launchedAt())}. You can reopen setup if you need to re-run onboarding checklist items.</p>
                        </div>
                        <div class="onb-actions__group">
                            <a class="app-button app-button--standard" href="/district/onboarding/handoff">@template.layout.icon(name = "article")Open Printable Handoff</a>
                            <form method="post" action="/district/onboarding/reopen" class="onb-inline-form">
                                @template.layout.csrf()
                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "replay")Reopen Setup</button>
                            </form>
                        </div>
                    @endif
                </div>
            </div>
        </section>
    </div>
    `
)
