@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.sped.intake.TransferIepDraftModels.IntakeAiPosture
@import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ParsedAccommodation
@import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ParsedGoal
@import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ParsedService
@import org.hydrogen.domain.sped.intake.TransferIepDraftModels.TransferIepDraft
@import org.hydrogen.domain.sped.intake.TransferIepDraftModels.TransferIepDraftPayload
@import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.DisabilityCategorySpec
@import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.LreSettingSpec
@import org.hydrogen.web.sped.SpedLabels
@import org.hydrogen.web.sped.SpedWeb
@import org.hydrogen.web.sped.TransferIepIntakeController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param TransferIepDraft draft
@param IntakeAiPosture aiPosture
@param boolean canCommit = false
@param List<DisabilityCategorySpec> disabilityCategories = List.of()
@param List<LreSettingSpec> lreSettings = List.of()
@param Map<String, String> disabilityMap = Map.of()
@param Map<String, String> lreMap = Map.of()
@param List<SpedWeb.StaffOption> staffOptions = List.of()
@param String notice = null
@param String error = null
@param boolean canViewCaseload = true
@param boolean canViewCompliance = true
@param boolean canViewReferrals = false
@param boolean canViewMdr = false
@param boolean canViewServices = false
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
@param boolean canManageSettings = false
@param boolean canViewEl = false
@param boolean canViewPrograms = false
@param boolean canViewStability = false
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = false
!{
    final TransferIepDraftPayload payload = draft.payload();
    final List<ParsedGoal> goals = payload.goals();
    final List<ParsedAccommodation> accommodations = payload.accommodations();
    final List<ParsedService> services = payload.services();
    final String shortSha = draft.sourceSha256().length() >= 16
            ? draft.sourceSha256().substring(0, 16) + "..."
            : draft.sourceSha256();
}
<%-- Side-by-Side Human Review Screen for Transfer IEP Intake Drafts (T2-09, V093).
     Zero student names in <title>. Student name/SIS ID wrapped with data-pii-blur.
     Mandatory staff attestation checkbox required before committing a transferred_in draft plan. --%>
@template.layout.b3c_shell(
    pageTitle = "Review Transfer IEP Draft",
    districtName = districtName,
    schoolName = draft.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    extraCss = "/css/students.css,/css/sped.css,/css/transfer_intake.css",
    heading = "Review transfer IEP draft",
    stepper = @`<span class="b3c-list-meta">Draft #<b class="b3c-num">${draft.id()}</b> · ${TransferIepIntakeController.reviewStatusLabel(draft.reviewStatus())}</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/sped/transfer-intake">@template.layout.icon(name = "arrow_back")All intake drafts</a>
        @if (draft.isCommitted() && draft.committedSupportPlanId() != null)
            <a class="app-button app-button--main" href="/students/${draft.studentId()}/sped/plans/${draft.committedSupportPlanId()}/write">@template.layout.icon(name = "edit_note")Open in IEP Studio</a>
        @endif
    `,
    pivots = @`
        @template.sped.pivots(
            current = "caseload",
            canViewCaseload = canViewCaseload,
            canViewCompliance = canViewCompliance,
            canViewReferrals = canViewReferrals,
            canViewMdr = canViewMdr,
            canViewServices = canViewServices,
            canViewProgress = canViewProgress,
            canViewMedicaid = canViewMedicaid,
            canViewEl = canViewEl,
            canViewPrograms = canViewPrograms,
            canViewStability = canViewStability,
            canViewMyReceipts = canViewMyReceipts,
            canViewReceiptAudit = canViewReceiptAudit,
            canManageSettings = canManageSettings
        )
    `,
    main = @`
        <div class="ti-page">
            @if (notice != null && !notice.isBlank())
                <div class="ti-banner ti-banner--ok" role="status">
                    @template.layout.icon(name = "check_circle")
                    <span>${notice}</span>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="ti-banner ti-banner--error" role="alert">
                    @template.layout.icon(name = "error")
                    <span>${error}</span>
                </div>
            @endif

            <div class="ti-summary-bar" role="region" aria-label="Transfer IEP draft summary">
                <div class="ti-summary-bar__student">
                    <span class="ti-summary-bar__name" data-pii-blur>${draft.studentDisplayName()}</span>
                    <span class="ti-summary-bar__meta">
                        SIS <span class="b3c-num" data-pii-blur>${draft.studentSisId()}</span>
                        · ${draft.schoolName()}
                        · Source: <strong>${draft.sourceFilename()}</strong>
                        · SHA-256 <code class="ti-code">${shortSha}</code>
                    </span>
                </div>
                <div class="ti-summary-bar__badges">
                    @if (draft.confidence().aiUsed())
                        <span class="ti-badge ti-badge--ai">ZDR AI · ${TransferIepIntakeController.confidencePercent(draft.confidence().overall())} confidence</span>
                    @else
                        <span class="ti-badge ti-badge--local">Deterministic · ${TransferIepIntakeController.confidencePercent(draft.confidence().overall())} confidence</span>
                    @endif
                    @if (draft.isPendingReview())
                        <span class="ti-badge ti-badge--pending">Not yet committed to support plans</span>
                    @elseif (draft.isCommitted())
                        <span class="ti-badge ti-badge--ok">Committed as transferred-in draft</span>
                    @else
                        <span class="ti-badge ti-badge--muted">Discarded</span>
                    @endif
                </div>
            </div>

            @if (draft.isCommitted() && draft.committedSupportPlanId() != null)
                <div class="ti-banner ti-banner--ok" role="status">
                    @template.layout.icon(name = "task_alt")
                    <span>
                        Staff review completed by <strong>${draft.reviewedByName() != null ? draft.reviewedByName() : "SPED staff"}</strong>
                        on <span class="b3c-num">${SpedWeb.formatUtcTimestamp(draft.reviewedAt())}</span>.
                        Support Plan #<span class="b3c-num">${draft.committedSupportPlanId()}</span> was created with status <strong>Transferred in</strong>.
                    </span>
                    <a class="app-button app-button--main" href="/students/${draft.studentId()}/sped/plans/${draft.committedSupportPlanId()}/write">Open in IEP Studio</a>
                </div>
            @elseif (draft.isDiscarded())
                <div class="ti-banner ti-banner--muted" role="status">
                    @template.layout.icon(name = "block")
                    <span>
                        This intake draft was discarded by <strong>${draft.reviewedByName() != null ? draft.reviewedByName() : "SPED staff"}</strong>
                        on <span class="b3c-num">${SpedWeb.formatUtcTimestamp(draft.reviewedAt())}</span>. No support plan was created.
                    </span>
                </div>
            @endif

            <div class="ti-split">
                <aside class="ti-source-pane" aria-labelledby="ti-source-heading">
                    <section class="b3c-box">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ti-source-heading">Source document excerpt</h2>
                            <span class="b3c-box__meta">Uploaded by ${draft.uploadedByName()}</span>
                        </div>
                        <div class="ti-source-meta">
                            <dl class="ti-kv">
                                <div><dt>File</dt><dd>${draft.sourceFilename()}</dd></div>
                                <div><dt>SHA-256</dt><dd><code class="ti-code">${draft.sourceSha256()}</code></dd></div>
                                <div><dt>Uploaded</dt><dd class="b3c-num">${SpedWeb.formatUtcTimestamp(draft.createdAt())}</dd></div>
                                <div><dt>Parser</dt><dd>${draft.confidence().aiUsed() ? "ZDR-verified AI" : "Deterministic local parser"}</dd></div>
                            </dl>
                        </div>
                        <pre class="ti-excerpt" tabindex="0">${draft.extractedTextExcerpt()}</pre>
                    </section>

                    @if (!payload.sourceQuotes().isEmpty())
                        <section class="b3c-box" aria-labelledby="ti-quotes-heading">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="ti-quotes-heading">Extracted source quotes</h2>
                                <span class="b3c-box__meta b3c-num">${payload.sourceQuotes().size()} citations</span>
                            </div>
                            <ul class="ti-quote-list">
                                @for (var q : payload.sourceQuotes())
                                    <li class="ti-quote-item">
                                        <div class="ti-quote-item__head">
                                            <strong>${SpedLabels.humanizeFallback(q.field())}</strong>
                                            <span class="ti-badge ti-badge--local b3c-num">${TransferIepIntakeController.confidencePercent(q.confidence())}</span>
                                        </div>
                                        <blockquote class="ti-quote-item__text">${q.quote()}</blockquote>
                                    </li>
                                @endfor
                            </ul>
                        </section>
                    @endif
                </aside>

                <div class="ti-review-pane">
                    <form method="post" action="/sped/transfer-intake/${draft.id()}/commit" class="ti-review-form">
                        @template.layout.csrf()

                        <section class="b3c-box" aria-labelledby="ti-elig-heading">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="ti-elig-heading">1. Eligibility, dates &amp; placement (LRE)</h2>
                                <span class="b3c-box__meta">Editable before commit</span>
                            </div>
                            <div class="ti-form-grid">
                                <div class="app-field">
                                    <label class="app-field__label" for="ti-plan-type">Plan type</label>
                                    <select id="ti-plan-type" class="app-field__select" name="planType" disabled="${!draft.isPendingReview()}">
                                        <option value="iep" selected="${!"plan_504".equalsIgnoreCase(payload.planType())}">IEP</option>
                                        <option value="plan_504" selected="${"plan_504".equalsIgnoreCase(payload.planType())}">Section 504</option>
                                    </select>
                                </div>

                                <div class="app-field">
                                    <label class="app-field__label" for="ti-disability">Primary disability category</label>
                                    @if (!disabilityCategories.isEmpty())
                                        <select id="ti-disability" class="app-field__select" name="primaryDisabilityCode" disabled="${!draft.isPendingReview()}">
                                            <option value="">Not specified</option>
                                            @for (var cat : disabilityCategories)
                                                <option value="${cat.code()}" selected="${cat.code().equalsIgnoreCase(payload.primaryDisabilityCode() != null ? payload.primaryDisabilityCode() : "")}">${cat.code()} — ${cat.label()}</option>
                                            @endfor
                                        </select>
                                    @else
                                        <input id="ti-disability" class="app-field__input" type="text" name="primaryDisabilityCode"
                                               value="${payload.primaryDisabilityCode() != null ? payload.primaryDisabilityCode() : ""}"
                                               maxlength="20" placeholder="e.g. SLD, SLI, OHI, ASD" readonly="${!draft.isPendingReview()}">
                                    @endif
                                </div>

                                <div class="app-field">
                                    <label class="app-field__label" for="ti-effective">Effective date</label>
                                    <input id="ti-effective" class="app-field__input" type="date" name="effectiveOn"
                                           value="${payload.effectiveOn() != null ? payload.effectiveOn().toString() : ""}"
                                           readonly="${!draft.isPendingReview()}">
                                </div>

                                <div class="app-field">
                                    <label class="app-field__label" for="ti-annual">Annual review due</label>
                                    <input id="ti-annual" class="app-field__input" type="date" name="annualReviewDueOn"
                                           value="${payload.annualReviewDueOn() != null ? payload.annualReviewDueOn().toString() : ""}"
                                           readonly="${!draft.isPendingReview()}">
                                </div>

                                <div class="app-field">
                                    <label class="app-field__label" for="ti-reeval">Re-evaluation due</label>
                                    <input id="ti-reeval" class="app-field__input" type="date" name="reevalDueOn"
                                           value="${payload.reevalDueOn() != null ? payload.reevalDueOn().toString() : ""}"
                                           readonly="${!draft.isPendingReview()}">
                                </div>

                                <div class="app-field">
                                    <label class="app-field__label" for="ti-lre">LRE setting</label>
                                    @if (!lreSettings.isEmpty())
                                        <select id="ti-lre" class="app-field__select" name="lreCode" disabled="${!draft.isPendingReview()}">
                                            <option value="">Not specified</option>
                                            @for (var setting : lreSettings)
                                                <option value="${setting.code()}" selected="${setting.code().equalsIgnoreCase(payload.lreCode() != null ? payload.lreCode() : "")}">${setting.label()}</option>
                                            @endfor
                                        </select>
                                    @else
                                        <input id="ti-lre" class="app-field__input" type="text" name="lreCode"
                                               value="${payload.lreCode() != null ? payload.lreCode() : ""}"
                                               maxlength="20" placeholder="e.g. GEN_ED_80_PLUS" readonly="${!draft.isPendingReview()}">
                                    @endif
                                </div>

                                <div class="app-field">
                                    <label class="app-field__label" for="ti-lre-pct">General education %</label>
                                    <input id="ti-lre-pct" class="app-field__input" type="text" name="lreGenEdPct"
                                           value="${payload.lreGenEdPct() != null ? payload.lreGenEdPct().toPlainString() : ""}"
                                           placeholder="e.g. 85.00" readonly="${!draft.isPendingReview()}">
                                </div>

                                <div class="app-field">
                                    <label class="app-field__label" for="ti-cm">Case manager (defaults to you)</label>
                                    <select id="ti-cm" class="app-field__select" name="caseManagerUserId" disabled="${!draft.isPendingReview()}">
                                        <option value="">Assign to me</option>
                                        @for (var staff : staffOptions)
                                            <option value="${staff.id()}">${staff.displayName()} (${staff.email()})</option>
                                        @endfor
                                    </select>
                                </div>
                            </div>
                        </section>

                        <section class="b3c-box" aria-labelledby="ti-plaafp-heading">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="ti-plaafp-heading">2. Present levels (PLAAFP)</h2>
                                <span class="b3c-box__meta">Never copied to Tier 3 clinical notes</span>
                            </div>
                            <div class="ti-form-grid">
                                <div class="app-field ti-form-grid__full">
                                    <label class="app-field__label" for="ti-plaafp-acad">Academic performance</label>
                                    <textarea id="ti-plaafp-acad" class="app-field__input ti-textarea" name="plaafpAcademic" rows="4" readonly="${!draft.isPendingReview()}">${payload.plaafpAcademic() != null ? payload.plaafpAcademic() : (payload.plaafpSummary() != null ? payload.plaafpSummary() : "")}</textarea>
                                </div>
                                <div class="app-field ti-form-grid__full">
                                    <label class="app-field__label" for="ti-plaafp-func">Functional performance</label>
                                    <textarea id="ti-plaafp-func" class="app-field__input ti-textarea" name="plaafpFunctional" rows="3" readonly="${!draft.isPendingReview()}">${payload.plaafpFunctional() != null ? payload.plaafpFunctional() : ""}</textarea>
                                </div>
                            </div>
                        </section>

                        <section class="b3c-box" aria-labelledby="ti-goals-heading">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="ti-goals-heading">3. Measurable annual goals</h2>
                                <span class="b3c-box__meta b3c-num">${goals.size()} extracted</span>
                            </div>
                            @if (goals.isEmpty())
                                <p class="ti-hint">No goals were automatically extracted. You can add one below or in the IEP Writing Studio after commit.</p>
                            @endif
                            <div class="ti-item-stack">
                                @for (int i = 0; i < goals.size(); i++)
                                    !{var g = goals.get(i);}
                                    <fieldset class="ti-card">
                                        <legend class="ti-card__legend">Goal ${i + 1} · ${TransferIepIntakeController.confidencePercent(g.confidence())} confidence</legend>
                                        <div class="ti-form-grid">
                                            <div class="app-field">
                                                <label class="app-field__label" for="ti-goal-dom-${i}">Domain</label>
                                                <input id="ti-goal-dom-${i}" class="app-field__input" type="text" name="goalDomain" value="${g.domain() != null ? g.domain() : "Academic"}" readonly="${!draft.isPendingReview()}">
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="ti-goal-date-${i}">Target date</label>
                                                <input id="ti-goal-date-${i}" class="app-field__input" type="date" name="goalTargetDate" value="${g.targetDate() != null ? g.targetDate().toString() : ""}" readonly="${!draft.isPendingReview()}">
                                            </div>
                                            <div class="app-field ti-form-grid__full">
                                                <label class="app-field__label" for="ti-goal-text-${i}">Measurable goal text (clear to omit)</label>
                                                <textarea id="ti-goal-text-${i}" class="app-field__input ti-textarea" name="goalText" rows="2" readonly="${!draft.isPendingReview()}">${g.goalText()}</textarea>
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="ti-goal-base-${i}">Baseline</label>
                                                <input id="ti-goal-base-${i}" class="app-field__input" type="text" name="goalBaseline" value="${g.baseline() != null ? g.baseline() : ""}" readonly="${!draft.isPendingReview()}">
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="ti-goal-crit-${i}">Target criteria</label>
                                                <input id="ti-goal-crit-${i}" class="app-field__input" type="text" name="goalTargetCriteria" value="${g.targetCriteria() != null ? g.targetCriteria() : ""}" readonly="${!draft.isPendingReview()}">
                                            </div>
                                        </div>
                                    </fieldset>
                                @endfor
                            </div>
                        </section>

                        <section class="b3c-box" aria-labelledby="ti-acc-heading">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="ti-acc-heading">4. Classroom &amp; assessment accommodations</h2>
                                <span class="b3c-box__meta b3c-num">${accommodations.size()} extracted</span>
                            </div>
                            @if (accommodations.isEmpty())
                                <p class="ti-hint">No accommodations were automatically extracted. You can add them in the IEP Writing Studio after commit.</p>
                            @endif
                            <div class="ti-item-stack">
                                @for (int i = 0; i < accommodations.size(); i++)
                                    !{var a = accommodations.get(i);}
                                    <fieldset class="ti-card">
                                        <legend class="ti-card__legend">Accommodation ${i + 1} · ${TransferIepIntakeController.confidencePercent(a.confidence())} confidence</legend>
                                        <div class="ti-form-grid">
                                            <div class="app-field">
                                                <label class="app-field__label" for="ti-acc-cat-${i}">Category</label>
                                                <select id="ti-acc-cat-${i}" class="app-field__select" name="accCategory" disabled="${!draft.isPendingReview()}">
                                                    <option value="instructional" selected="${"instructional".equalsIgnoreCase(a.category())}">Instructional</option>
                                                    <option value="testing" selected="${"testing".equalsIgnoreCase(a.category())}">Testing</option>
                                                    <option value="behavioral" selected="${"behavioral".equalsIgnoreCase(a.category())}">Behavioral</option>
                                                    <option value="assistive_tech" selected="${"assistive_tech".equalsIgnoreCase(a.category())}">Assistive Tech</option>
                                                    <option value="environmental" selected="${"environmental".equalsIgnoreCase(a.category())}">Environmental</option>
                                                </select>
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="ti-acc-scope-${i}">Scope</label>
                                                <select id="ti-acc-scope-${i}" class="app-field__select" name="accScope" disabled="${!draft.isPendingReview()}">
                                                    <option value="classroom" selected="${"classroom".equalsIgnoreCase(a.accommodationScope())}">Classroom</option>
                                                    <option value="district_assessment" selected="${"district_assessment".equalsIgnoreCase(a.accommodationScope())}">District assessment</option>
                                                    <option value="state_assessment" selected="${"state_assessment".equalsIgnoreCase(a.accommodationScope())}">State assessment</option>
                                                    <option value="all" selected="${"all".equalsIgnoreCase(a.accommodationScope())}">All settings</option>
                                                </select>
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="ti-acc-host-${i}">Host school visibility</label>
                                                <select id="ti-acc-host-${i}" class="app-field__select" name="accHostVisible" disabled="${!draft.isPendingReview()}">
                                                    <option value="true" selected="${a.appliesToHostSchools()}">Applies to host schools</option>
                                                    <option value="false" selected="${!a.appliesToHostSchools()}">Home school only</option>
                                                </select>
                                            </div>
                                            <div class="app-field ti-form-grid__full">
                                                <label class="app-field__label" for="ti-acc-desc-${i}">Description (clear to omit)</label>
                                                <input id="ti-acc-desc-${i}" class="app-field__input" type="text" name="accDescription" value="${a.description()}" readonly="${!draft.isPendingReview()}">
                                            </div>
                                        </div>
                                    </fieldset>
                                @endfor
                            </div>
                        </section>

                        <section class="b3c-box" aria-labelledby="ti-svc-heading">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="ti-svc-heading">5. Related &amp; special education service minutes</h2>
                                <span class="b3c-box__meta b3c-num">${services.size()} extracted</span>
                            </div>
                            @if (services.isEmpty())
                                <p class="ti-hint">No service minutes were automatically extracted. You can add them in the IEP Writing Studio after commit.</p>
                            @endif
                            <div class="ti-item-stack">
                                @for (int i = 0; i < services.size(); i++)
                                    !{var s = services.get(i);}
                                    <fieldset class="ti-card">
                                        <legend class="ti-card__legend">Service ${i + 1} · ${TransferIepIntakeController.confidencePercent(s.confidence())} confidence</legend>
                                        <div class="ti-form-grid">
                                            <div class="app-field">
                                                <label class="app-field__label" for="ti-svc-type-${i}">Service type (clear to omit)</label>
                                                <input id="ti-svc-type-${i}" class="app-field__input" type="text" name="svcType" value="${s.serviceType()}" readonly="${!draft.isPendingReview()}">
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="ti-svc-role-${i}">Provider role</label>
                                                <input id="ti-svc-role-${i}" class="app-field__input" type="text" name="svcProviderRole" value="${s.providerRole() != null ? s.providerRole() : ""}" readonly="${!draft.isPendingReview()}">
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="ti-svc-min-${i}">Minutes</label>
                                                <input id="ti-svc-min-${i}" class="app-field__input" type="text" name="svcMinutes" value="${s.minutesPerPeriod() != null ? s.minutesPerPeriod().toPlainString() : "30.00"}" readonly="${!draft.isPendingReview()}">
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="ti-svc-freq-${i}">Frequency</label>
                                                <select id="ti-svc-freq-${i}" class="app-field__select" name="svcFrequency" disabled="${!draft.isPendingReview()}">
                                                    <option value="week" selected="${"week".equalsIgnoreCase(s.frequencyUnit())}">Per week</option>
                                                    <option value="month" selected="${"month".equalsIgnoreCase(s.frequencyUnit())}">Per month</option>
                                                    <option value="grading_period" selected="${"grading_period".equalsIgnoreCase(s.frequencyUnit())}">Per grading period</option>
                                                </select>
                                            </div>
                                            <div class="app-field ti-form-grid__full">
                                                <label class="app-field__label" for="ti-svc-set-${i}">Setting</label>
                                                <input id="ti-svc-set-${i}" class="app-field__input" type="text" name="svcSetting" value="${s.setting() != null ? s.setting() : ""}" readonly="${!draft.isPendingReview()}">
                                            </div>
                                        </div>
                                    </fieldset>
                                @endfor
                            </div>
                        </section>

                        @if (draft.isPendingReview() && canCommit)
                            <section class="ti-attest-box" aria-labelledby="ti-attest-heading">
                                <h2 class="ti-attest-box__title" id="ti-attest-heading">
                                    @template.layout.icon(name = "verified")Mandatory staff verification &amp; commit
                                </h2>
                                <p class="ti-attest-box__note">
                                    Committing creates a <strong>Transferred in</strong> draft plan in Special Education for IEP team adoption.
                                    It never activates a plan automatically and never writes Tier 3 clinical notes.
                                </p>
                                <label class="ti-attest-check" for="ti-staff-attested">
                                    <input id="ti-staff-attested" type="checkbox" name="staffAttested" value="true" required>
                                    <span>I have compared every extracted date, eligibility code, goal, accommodation, and service minute against the source transfer IEP document and confirm accuracy for draft creation.</span>
                                </label>
                                <div class="ti-actions">
                                    <button type="submit" class="app-button app-button--main">
                                        @template.layout.icon(name = "check_circle")Commit to Transferred-In Draft Plan
                                    </button>
                                </div>
                            </section>
                        @elseif (draft.isPendingReview())
                            <div class="ti-banner ti-banner--muted" role="status">
                                @template.layout.icon(name = "info")
                                <span>Your role can review intake drafts, but committing a new IEP draft requires Special Education IEP management permission.</span>
                            </div>
                        @endif
                    </form>

                    @if (draft.isPendingReview())
                        <form method="post" action="/sped/transfer-intake/${draft.id()}/discard" class="ti-discard-form">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--standard">
                                @template.layout.icon(name = "delete")Discard staging draft
                            </button>
                            <span class="ti-hint">Discarding preserves the audit trail and creates zero support plan records.</span>
                        </form>
                    @endif
                </div>
            </div>
        </div>
    `
)
