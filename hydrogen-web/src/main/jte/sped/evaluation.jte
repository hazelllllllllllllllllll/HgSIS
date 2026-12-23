@import java.util.List
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.sped.SpecialProgramsModels.DecryptedEvaluationAssessment
@import org.hydrogen.domain.sped.SpecialProgramsModels.EvaluationAssessment
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedEvaluation
@import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.DisabilityCategorySpec
@import org.hydrogen.web.sped.SpedLabels
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param SpedEvaluation evaluation
@param List<EvaluationAssessment> standardAssessments
@param List<EvaluationAssessment> sealedAssessments
@param boolean canViewTier3
@param DecryptedEvaluationAssessment decryptedAssessment = null
@param int clockMaxDays
@param int clockElapsedDays
@param long daysRemaining
@param boolean clockOverdue
@param List<DisabilityCategorySpec> disabilityCategories
@param String notice
!{boolean stepConsentDone = evaluation.parentConsentReceivedOn() != null;
  boolean stepMetDone = "met_complete".equalsIgnoreCase(evaluation.status()) || "eligibility_finalized".equalsIgnoreCase(evaluation.status()) || "closed".equalsIgnoreCase(evaluation.status());
  boolean stepEligDone = "eligibility_finalized".equalsIgnoreCase(evaluation.status()) || "closed".equalsIgnoreCase(evaluation.status());
  String progressClass = clockOverdue ? "sped-progress--danger" : (daysRemaining <= 7 && stepConsentDone && !stepEligDone ? "sped-progress--warn" : "sped-progress--ok");
  String clockBasisLabel = switch (evaluation.clockBasis() != null ? evaluation.clockBasis().trim().toLowerCase(java.util.Locale.ROOT) : "") {
      case "mi_30_school_days" -> "Michigan MARSE 30 school days";
      case "federal_60_calendar_days" -> "Federal 60 calendar days";
      case "section_504_reasonable" -> "Section 504 reasonable timeline";
      case "" -> "Not specified";
      default -> SpedLabels.humanizeFallback(evaluation.clockBasis());
  };}
<%-- REED, MARSE 30-day evaluation clock, MET assessments, Tier-3A sealed psych compartment (strict teal lock),
     and Eligibility Determination workspace. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Ed · Evaluation Workspace",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    stepper = @`
        <a class="b3c-step" href="/sped/referrals">‹ Referrals &amp; Evaluations</a>
        <a class="b3c-step" href="/students/${student.id()}/sped">‹ Student Plans</a>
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
            extraFlags = @`<span class="b3c-chip b3c-chip--info">Evaluation #${evaluation.id()} · ${SpedLabels.evaluationType(evaluation.evaluationType())}</span>`
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), current = "plans")`,
    extraCss = "/css/students.css,/css/sped.css",
    main = @`
        <div class="tier-page">
            @if (notice != null && !notice.isBlank())
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <ol class="sped-stepper" aria-label="Evaluation workflow">
                <li class="sped-step sped-step--done">
                    <span class="sped-step__head">@template.layout.icon(name = "check")1 · Referral &amp; REED</span>
                    <span class="sped-step__meta b3c-num">${evaluation.reedCompletedOn() != null ? "REED " + evaluation.reedCompletedOn().toString() : "REED open"}</span>
                </li>
                <li class="sped-step ${stepConsentDone ? "sped-step--done" : "sped-step--current"}">
                    <span class="sped-step__head">@template.layout.icon(name = stepConsentDone ? "check" : "radio_button_checked")2 · Written Consent</span>
                    <span class="sped-step__meta b3c-num">${stepConsentDone ? "Signed " + evaluation.parentConsentReceivedOn().toString() : "Awaiting parent consent"}</span>
                </li>
                <li class="sped-step ${stepMetDone ? "sped-step--done" : (clockOverdue ? "sped-step--overdue" : (stepConsentDone ? "sped-step--current" : ""))}">
                    <span class="sped-step__head">@template.layout.icon(name = stepMetDone ? "check" : (stepConsentDone ? "radio_button_checked" : "radio_button_unchecked"))3 · MET Assessments</span>
                    <span class="sped-step__meta b3c-num">${standardAssessments.size()} educational assessment(s)</span>
                </li>
                <li class="sped-step ${stepEligDone ? "sped-step--done" : (stepMetDone ? "sped-step--current" : "")}">
                    <span class="sped-step__head">@template.layout.icon(name = stepEligDone ? "check" : "radio_button_unchecked")4 · Eligibility</span>
                    <span class="sped-step__meta">${evaluation.eligibilityOutcome() != null ? SpedLabels.evaluationOutcome(evaluation.eligibilityOutcome()) : "Pending determination"}</span>
                </li>
            </ol>

            <section class="b3c-box" aria-labelledby="clock-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="clock-title">MARSE 30-school-day evaluation clock</h2>
                    @if (clockOverdue)
                        <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "error")Overdue</span>
                    @elseif (evaluation.mutuallyExtendedDueOn() != null)
                        <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "info")Mutual written extension</span>
                    @elseif (stepConsentDone)
                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "timer")Clock active</span>
                    @else
                        <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "hourglass_empty")Pending consent</span>
                    @endif
                </div>
                <dl class="sped-dl">
                    <div>
                        <dt>Clock basis</dt>
                        <dd>${clockBasisLabel}</dd>
                    </div>
                    <div>
                        <dt>Consent signed</dt>
                        <dd class="b3c-num">${evaluation.parentConsentReceivedOn() != null ? evaluation.parentConsentReceivedOn().toString() : "Pending"}</dd>
                    </div>
                    <div>
                        <dt>Statutory due date</dt>
                        <dd class="b3c-num">${evaluation.statutoryDueOn() != null ? evaluation.statutoryDueOn().toString() : "Starts on consent"}</dd>
                    </div>
                    <div>
                        <dt>Extended due date</dt>
                        <dd class="b3c-num">${evaluation.mutuallyExtendedDueOn() != null ? evaluation.mutuallyExtendedDueOn().toString() : "None"}</dd>
                    </div>
                </dl>
                <div class="sped-meter">
                    <progress class="sped-progress ${progressClass}" value="${clockElapsedDays}" max="${clockMaxDays}" aria-label="${clockElapsedDays} of ${clockMaxDays} statutory days elapsed"></progress>
                    <span class="b3c-quiet b3c-num">${clockElapsedDays} / ${clockMaxDays} statutory day(s) elapsed</span>
                </div>

                <form method="post" action="/students/${student.id()}/sped/evaluations/${evaluation.id()}/consent" class="sped-form-grid">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="ev-consent-on">Parent consent received date</label>
                        <input id="ev-consent-on" class="app-field__input b3c-num" type="date" name="parentConsentReceivedOn" value="${evaluation.parentConsentReceivedOn() != null ? evaluation.parentConsentReceivedOn().toString() : ""}" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="ev-clock-basis">Clock basis</label>
                        <select id="ev-clock-basis" class="app-field__select" name="clockBasis">
                            <option value="mi_30_school_days" selected="${"mi_30_school_days".equalsIgnoreCase(evaluation.clockBasis())}">Michigan MARSE 30 school days</option>
                            <option value="federal_60_calendar_days" selected="${"federal_60_calendar_days".equalsIgnoreCase(evaluation.clockBasis())}">Federal 60 calendar days</option>
                            <option value="section_504_reasonable" selected="${"section_504_reasonable".equalsIgnoreCase(evaluation.clockBasis())}">Section 504 reasonable timeline</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="ev-ext-due">Mutual written extension due date (optional)</label>
                        <input id="ev-ext-due" class="app-field__input b3c-num" type="date" name="mutuallyExtendedDueOn" value="${evaluation.mutuallyExtendedDueOn() != null ? evaluation.mutuallyExtendedDueOn().toString() : ""}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="ev-ext-reason">Written extension reason</label>
                        <input id="ev-ext-reason" class="app-field__input" type="text" name="extensionReason" maxlength="500" value="${evaluation.extensionReason() != null ? evaluation.extensionReason() : ""}">
                    </div>
                    <div class="sped-actions-row sped-form-grid__full">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "assignment_turned_in")Record consent and update clock</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="met-assessments-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="met-assessments-title">MET multidisciplinary assessments (Tier 2)</h2>
                    <span class="b3c-box__meta b3c-num">${standardAssessments.size()} educational report(s)</span>
                </div>
                @if (standardAssessments.isEmpty())
                    <p class="b3c-box__empty">No educational MET assessments recorded yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="met-assessments-title">
                        <table class="b3c-table-wide sped-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Educational MET assessments</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Domain</th>
                                    <th scope="col">Instrument</th>
                                    <th scope="col">Evaluator</th>
                                    <th scope="col">Administered</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Educational summary</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var a : standardAssessments)
                                    <tr>
                                        <td data-label="Domain">${SpedLabels.humanizeFallback(a.domain())}</td>
                                        <td class="admin-list__name" data-label="Instrument">${a.instrumentName()}</td>
                                        <td data-label="Evaluator">${a.evaluatorName() != null ? a.evaluatorName() : "—"}</td>
                                        <td class="b3c-num" data-label="Administered">${a.administeredOn() != null ? a.administeredOn().toString() : "—"}</td>
                                        <td data-label="Status"><span class="b3c-chip">${SpedLabels.evaluationStatus(a.status())}</span></td>
                                        <td data-label="Summary"><span data-pii-blur>${a.educationalSummary() != null ? a.educationalSummary() : "—"}</span></td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (canViewTier3)
                <section class="tier tier--3" aria-labelledby="sealed-psych-title">
                    <div class="tier__head">
                        <p class="tier__kicker">@template.layout.icon(name = "lock")Tier 3A of 3 · Restricted sealed compartment</p>
                        <h2 class="tier__title" id="sealed-psych-title">Sealed psychological &amp; clinical MET assessments</h2>
                        <p class="tier__who"><b>Seen by:</b> evaluating school psychologist, named clinician, and SpEd director only. Encrypted with AES-256-GCM at rest.</p>
                    </div>
                    <div class="tier__body">
                        @if (sealedAssessments.isEmpty())
                            <p class="tier-empty">No sealed Tier-3A clinical assessments recorded on this evaluation.</p>
                        @else
                            @for (var sa : sealedAssessments)
                                <div class="tier-sealed">
                                    <div class="tier-sealed__top">
                                        <span>
                                            <strong>${sa.instrumentName()} (${SpedLabels.humanizeFallback(sa.domain())})</strong>
                                            <small>Administered <span class="b3c-num">${sa.administeredOn() != null ? sa.administeredOn().toString() : "Pending"}</span> · Key <span class="b3c-num">${sa.kekVersion() != null ? sa.kekVersion() : "—"}</span></small>
                                        </span>
                                        <a class="tier-open" href="/students/${student.id()}/sped/evaluations/${evaluation.id()}/assessments/${sa.id()}/sealed">@template.layout.icon(name = "lock")Open Sealed Report</a>
                                    </div>
                                    @if (decryptedAssessment != null && decryptedAssessment.metadata().id() == sa.id())
                                        <p class="b3c-note" data-pii-blur>${decryptedAssessment.sealedReportPlaintext()}</p>
                                    @else
                                        <div class="tier-sealed__lines" aria-hidden="true"><i></i><i></i><i></i></div>
                                    @endif
                                </div>
                            @endfor
                        @endif
                    </div>
                    <div class="tier__foot"><span>Decryption audited as decrypted_eval_assessment</span></div>
                </section>
            @endif

            <section class="b3c-box" aria-labelledby="add-assessment-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="add-assessment-title">Add MET assessment</h2>
                    <span class="b3c-box__meta">Audited write</span>
                </div>
                <form method="post" action="/students/${student.id()}/sped/evaluations/${evaluation.id()}/assessments" class="sped-form-grid">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="as-domain">Assessment domain</label>
                        <select id="as-domain" class="app-field__select" name="domain" required>
                            <option value="academic">Academic achievement</option>
                            <option value="cognitive_psych">Cognitive / psychological</option>
                            <option value="speech_language">Speech-language</option>
                            <option value="occupational_therapy">Occupational therapy</option>
                            <option value="physical_therapy">Physical therapy</option>
                            <option value="social_emotional_behavior">Social-emotional / behavioral</option>
                            <option value="adaptive">Adaptive behavior</option>
                            <option value="vision_hearing">Vision / hearing</option>
                            <option value="medical_health">Medical / health</option>
                            <option value="transition_vocational">Transition / vocational</option>
                            <option value="observation">Classroom observation</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="as-instrument">Instrument name</label>
                        <input id="as-instrument" class="app-field__input" type="text" name="instrumentName" maxlength="200" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="as-date">Date administered</label>
                        <input id="as-date" class="app-field__input b3c-num" type="date" name="administeredOn">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="as-status">Status</label>
                        <select id="as-status" class="app-field__select" name="status">
                            <option value="completed">Completed</option>
                            <option value="in_progress">In progress</option>
                            <option value="assigned">Assigned</option>
                            <option value="waived">Waived</option>
                        </select>
                    </div>
                    <div class="app-field sped-form-grid__full">
                        <label class="app-field__label" for="as-summary">Educational summary (Tier 2)</label>
                        <textarea id="as-summary" class="app-field__input app-field__input--multiline" name="educationalSummary" rows="2" maxlength="2000"></textarea>
                    </div>
                    @if (canViewTier3)
                        <label class="app-check sped-form-grid__full">
                            <input class="app-check__input" type="checkbox" name="tier3Sealed" value="true">
                            <span>Seal clinical psychological protocol in Tier-3A encrypted compartment</span>
                        </label>
                        <div class="app-field sped-form-grid__full">
                            <label class="app-field__label" for="as-sealed-text">Sealed clinical report text (AES-256-GCM encrypted)</label>
                            <textarea id="as-sealed-text" class="app-field__input app-field__input--multiline" name="sealedReportPlaintext" rows="3"></textarea>
                        </div>
                    @endif
                    <div class="sped-actions-row sped-form-grid__full">
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add")Save MET assessment</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box" aria-labelledby="elig-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="elig-title">Eligibility determination</h2>
                    <span class="b3c-box__meta">Computes 3-year triennial re-evaluation schedule</span>
                </div>
                <form method="post" action="/students/${student.id()}/sped/evaluations/${evaluation.id()}/eligibility" class="sped-form-grid">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="el-outcome">Eligibility outcome</label>
                        <select id="el-outcome" class="app-field__select" name="eligibilityOutcome" required>
                            <option value="eligible_iep" selected="${"eligible_iep".equalsIgnoreCase(evaluation.eligibilityOutcome())}">Eligible for IDEA Special Education (IEP)</option>
                            <option value="eligible_504" selected="${"eligible_504".equalsIgnoreCase(evaluation.eligibilityOutcome())}">Eligible for Section 504 plan</option>
                            <option value="continued_eligible" selected="${"continued_eligible".equalsIgnoreCase(evaluation.eligibilityOutcome())}">Continued eligible (triennial)</option>
                            <option value="not_eligible" selected="${"not_eligible".equalsIgnoreCase(evaluation.eligibilityOutcome())}">Not eligible (return to general education / MTSS)</option>
                            <option value="exited_no_longer_eligible" selected="${"exited_no_longer_eligible".equalsIgnoreCase(evaluation.eligibilityOutcome())}">Exited (no longer eligible)</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="el-primary">Primary disability category (MARSE)</label>
                        <select id="el-primary" class="app-field__select" name="determinedPrimaryDisability">
                            <option value="">None / Section 504</option>
                            @for (var cat : disabilityCategories)
                                <option value="${cat.code()}" selected="${cat.code().equalsIgnoreCase(evaluation.determinedPrimaryDisability())}">${cat.code()} · ${cat.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="el-secondary">Secondary disability codes (comma-separated)</label>
                        <input id="el-secondary" class="app-field__input" type="text" name="determinedSecondaryDisabilities" value="${String.join(", ", evaluation.determinedSecondaryDisabilities())}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="el-met-date">MET team completion date</label>
                        <input id="el-met-date" class="app-field__input b3c-num" type="date" name="metCompletedOn" value="${evaluation.metCompletedOn() != null ? evaluation.metCompletedOn().toString() : ""}">
                    </div>
                    <div class="app-field sped-form-grid__full">
                        <label class="app-field__label" for="el-504">Section 504 impairment summary (optional)</label>
                        <textarea id="el-504" class="app-field__input app-field__input--multiline" name="section504ImpairmentSummary" rows="2" maxlength="1000">${evaluation.section504ImpairmentSummary() != null ? evaluation.section504ImpairmentSummary() : ""}</textarea>
                    </div>
                    <div class="sped-actions-row sped-form-grid__full">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "fact_check")Finalize eligibility determination</button>
                    </div>
                </form>
            </section>
        </div>
    `
)
