@import java.util.List
@import java.util.Locale
@import java.util.Map
@import org.hydrogen.domain.discipline.DisciplineBehaviorConfigService
@import org.hydrogen.domain.discipline.DisciplineModels.StudentOption
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param List<StudentOption> students
@param Long preselectedStudentId = null
@param Map<String, String> locations
@param Map<String, String> behaviors
@param Map<String, String> severities
@param Map<String, String> roles
@param String todayIso
@param String error = null
@param List<DisciplineBehaviorConfigService.BehaviorChip> behaviorChips = DisciplineBehaviorConfigService.defaultChips()
@param List<DisciplineBehaviorConfigService.FormTriggerRule> formTriggers = List.of()
@param List<String> alreadyTriedStrategies = DisciplineBehaviorConfigService.DEFAULT_ALREADY_TRIED_STRATEGIES
!{
    List<DisciplineBehaviorConfigService.BehaviorChip> effectiveChips =
            (behaviorChips != null && !behaviorChips.isEmpty())
                    ? behaviorChips
                    : DisciplineBehaviorConfigService.defaultChips();
    List<DisciplineBehaviorConfigService.FormTriggerRule> effectiveTriggers =
            formTriggers != null ? formTriggers : List.of();
    List<String> effectiveStrategies =
            alreadyTriedStrategies != null
                    ? alreadyTriedStrategies
                    : DisciplineBehaviorConfigService.DEFAULT_ALREADY_TRIED_STRATEGIES;
    String defaultSeverity = (severities != null && severities.containsKey("minor"))
            ? "minor"
            : (severities != null && !severities.isEmpty() ? severities.keySet().iterator().next() : "minor");
    final boolean hasDefaultTierChips = effectiveChips.stream()
            .anyMatch(c -> defaultSeverity.equalsIgnoreCase(c.severityTier()));
    final DisciplineBehaviorConfigService.BehaviorChip initialChip = effectiveChips.stream()
            .filter(c -> defaultSeverity.equalsIgnoreCase(c.severityTier()))
            .findFirst()
            .orElse(effectiveChips.isEmpty() ? null : effectiveChips.getFirst());
    String defaultBehaviorCode = initialChip != null
            ? initialChip.msdsBehaviorCode()
            : (behaviors != null && !behaviors.isEmpty() ? behaviors.keySet().iterator().next() : "disruption");
    String defaultBehaviorLabel = (behaviors != null && behaviors.containsKey(defaultBehaviorCode))
            ? behaviors.get(defaultBehaviorCode)
            : (initialChip != null ? initialChip.msdsBehaviorLabel() : defaultBehaviorCode);
    long initialChipId = initialChip != null ? initialChip.id() : 0L;
    String defaultLocationCode = (locations != null && locations.containsKey("classroom"))
            ? "classroom"
            : (locations != null && !locations.isEmpty() ? locations.keySet().iterator().next() : "classroom");
    String defaultLocationLabel = (locations != null && locations.containsKey(defaultLocationCode))
            ? locations.get(defaultLocationCode)
            : defaultLocationCode;
    boolean singleSchool = schools != null && schools.size() == 1;
    SchoolOption onlySchool = singleSchool ? schools.getFirst() : null;
}
@template.layout.b3c_shell(
    pageTitle = "Behavior Referral",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Discipline",
    heading = "Behavior referral",
    stepper = @`<a class="b3c-step" href="/discipline">‹ Discipline Console</a>`,
    extraCss = "/css/students.css,/css/discipline.css,/css/discipline_intake.css",
    main = @`
        <div class="disc-page disc-intake" data-disc-intake>
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            <form method="post" action="/discipline" class="disc-intake-form" data-disc-intake-form>
                @template.layout.csrf()

                <section class="b3c-box disc-step" aria-labelledby="disc-step-1-title">
                    <div class="b3c-box__head disc-step__head">
                        <div class="disc-step__title-wrap">
                            <span class="disc-step__num" aria-hidden="true">1</span>
                            <h2 class="b3c-box__title" id="disc-step-1-title">Who &amp; when</h2>
                        </div>
                        @if (singleSchool)
                            <span class="disc-school-chip">${onlySchool.name()}</span>
                        @else
                            <span class="b3c-box__meta">Select school &amp; student</span>
                        @endif
                    </div>

                    @if (singleSchool)
                        <input type="hidden" name="schoolId" value="${onlySchool.id()}" data-disc-school-input>
                    @endif

                    <div class="disc-step-1-grid${singleSchool ? " disc-step-1-grid--single" : ""}">
                        @if (!singleSchool)
                            <div class="sx-field">
                                <label for="disc-school">School</label>
                                <select id="disc-school" name="schoolId" required data-disc-school-input>
                                    @for (var sc : schools)
                                        <option value="${sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                        @endif

                        <div class="sx-field disc-student-picker">
                            <label for="disc-student-filter">Student</label>
                            <div class="disc-student-picker__controls">
                                <input id="disc-student-filter"
                                       type="search"
                                       class="disc-student-filter"
                                       placeholder="Type student name, SIS ID, or grade..."
                                       autocomplete="off"
                                       aria-label="Filter students by name, SIS ID, or grade"
                                       aria-controls="disc-student"
                                       data-disc-student-filter>
                                <select id="disc-student"
                                        name="primaryStudentId"
                                        required
                                        aria-label="Select student"
                                        data-disc-student-select>
                                    @for (var st : students)
                                        <option value="${st.id()}"
                                                data-school-id="${st.schoolId()}"
                                                selected="${preselectedStudentId != null && preselectedStudentId.longValue() == st.id()}">${st.displayName()} (${st.sisId()} · Gr ${st.gradeLevel() != null ? st.gradeLevel() : "—"})</option>
                                    @endfor
                                </select>
                            </div>
                            <p class="disc-filter-status" data-disc-student-status aria-live="polite" hidden></p>
                        </div>
                    </div>

                    <details class="disc-time-toggle" data-disc-time-toggle>
                        <summary class="disc-time-toggle__summary">
                            <span class="disc-time-toggle__when" data-disc-time-label>Happened today</span>
                            <span class="disc-time-toggle__action">Change date or time</span>
                        </summary>
                        <div class="disc-time-toggle__body">
                            <div class="sx-field">
                                <label for="disc-date">Date occurred</label>
                                <input id="disc-date"
                                       type="date"
                                       name="occurredOn"
                                       value="${todayIso}"
                                       required
                                       data-disc-date-input
                                       data-today-iso="${todayIso}">
                            </div>
                            <div class="sx-field">
                                <label for="disc-time">Time (optional)</label>
                                <input id="disc-time"
                                       type="text"
                                       name="occurredTime"
                                       maxlength="16"
                                       placeholder="10:15"
                                       data-disc-time-input>
                            </div>
                        </div>
                    </details>
                </section>

                <section class="b3c-box disc-step" aria-labelledby="disc-step-2-title">
                    <div class="b3c-box__head disc-step__head">
                        <div class="disc-step__title-wrap">
                            <span class="disc-step__num" aria-hidden="true">2</span>
                            <h2 class="b3c-box__title" id="disc-step-2-title">Level</h2>
                        </div>
                        <span class="b3c-box__meta">Sets routing &amp; quick-chips</span>
                    </div>

                    <fieldset class="disc-fieldset">
                        <legend class="b3c-sr-only">Incident severity level</legend>
                        <div class="disc-severity-grid">
                            <label class="disc-severity-card disc-severity-card--minor">
                                <input type="radio"
                                       name="severity"
                                       value="minor"
                                       checked="${"minor".equals(defaultSeverity)}"
                                       required
                                       data-disc-severity-radio
                                       data-severity-short="Minor">
                                <span class="disc-severity-card__face">
                                    <span class="disc-severity-card__title">Minor — Classroom-managed</span>
                                    <span class="disc-severity-card__desc">Documented for patterns; no immediate admin dispatch.</span>
                                </span>
                            </label>

                            <label class="disc-severity-card disc-severity-card--major">
                                <input type="radio"
                                       name="severity"
                                       value="major"
                                       checked="${"major".equals(defaultSeverity)}"
                                       required
                                       data-disc-severity-radio
                                       data-severity-short="Major">
                                <span class="disc-severity-card__face">
                                    <span class="disc-severity-card__title">Major — Send to dean / admin</span>
                                    <span class="disc-severity-card__desc">Routes immediately to building administration for follow-up.</span>
                                </span>
                            </label>

                            <label class="disc-severity-card disc-severity-card--critical">
                                <input type="radio"
                                       name="severity"
                                       value="safety_critical"
                                       checked="${"safety_critical".equals(defaultSeverity)}"
                                       required
                                       data-disc-severity-radio
                                       data-severity-short="Safety-critical">
                                <span class="disc-severity-card__face">
                                    <span class="disc-severity-card__title">Safety-critical</span>
                                    <span class="disc-severity-card__desc">Weapons, substances, or immediate safety emergency.</span>
                                </span>
                            </label>
                        </div>
                    </fieldset>
                </section>

                <section class="b3c-box disc-step" aria-labelledby="disc-step-3-title">
                    <div class="b3c-box__head disc-step__head">
                        <div class="disc-step__title-wrap">
                            <span class="disc-step__num" aria-hidden="true">3</span>
                            <h2 class="b3c-box__title" id="disc-step-3-title">What happened &amp; where</h2>
                        </div>
                        <span class="b3c-box__meta" data-disc-behavior-readout>State category: ${defaultBehaviorLabel}</span>
                    </div>

                    <input type="hidden"
                           name="behaviorCode"
                           id="disc-behavior-code"
                           value="${defaultBehaviorCode}"
                           data-disc-behavior-input>

                    <div class="disc-subsection">
                        <div class="disc-subsection__head">
                            <span class="disc-sublabel" id="disc-behavior-heading">Behavior</span>
                            <button type="button"
                                    class="disc-text-toggle"
                                    data-disc-show-all-chips
                                    aria-pressed="false">Show all quick-chips</button>
                        </div>

                        <div class="disc-chip-grid" data-disc-behavior-chips role="group" aria-labelledby="disc-behavior-heading">
                            @for (var chip : effectiveChips)
                                !{
                                    boolean isInitialChip = (chip.id() == initialChipId);
                                    boolean isInitialTier = !hasDefaultTierChips || defaultSeverity.equalsIgnoreCase(chip.severityTier());
                                    String mappedLabel = (behaviors != null && behaviors.containsKey(chip.msdsBehaviorCode()))
                                            ? behaviors.get(chip.msdsBehaviorCode())
                                            : chip.msdsBehaviorLabel();
                                }
                                <button type="button"
                                        class="disc-chip-btn disc-chip-btn--${chip.severityTier()}${isInitialChip ? " is-selected" : ""}"
                                        data-disc-behavior-chip
                                        data-chip-tier="${chip.severityTier()}"
                                        data-chip-code="${chip.msdsBehaviorCode()}"
                                        data-chip-label="${chip.label()}"
                                        data-chip-msds-label="${mappedLabel}"
                                        aria-pressed="${isInitialChip ? "true" : "false"}"
                                        hidden="${!isInitialTier}">
                                    <span class="disc-chip-btn__label">${chip.label()}</span>
                                </button>
                            @endfor
                        </div>

                        <details class="disc-alt-code" data-disc-alt-code>
                            <summary class="disc-alt-code__summary">Other / all state codes</summary>
                            <div class="disc-alt-code__body">
                                <div class="sx-field">
                                    <label for="disc-behavior">Michigan MSDS behavior category</label>
                                    <select id="disc-behavior" data-disc-behavior-select>
                                        @for (var b : behaviors.entrySet())
                                            <option value="${b.getKey()}" selected="${b.getKey().equals(defaultBehaviorCode)}">${b.getValue()}</option>
                                        @endfor
                                    </select>
                                </div>
                            </div>
                        </details>
                    </div>

                    <fieldset class="disc-fieldset disc-subsection disc-subsection--separated">
                        <legend class="disc-sublabel">Location</legend>
                        <div class="disc-choice-grid" data-disc-location-chips>
                            @for (var l : locations.entrySet())
                                <label class="disc-choice-chip">
                                    <input type="radio"
                                           name="locationCode"
                                           value="${l.getKey()}"
                                           checked="${l.getKey().equals(defaultLocationCode)}"
                                           required
                                           data-disc-location-radio
                                           data-location-label="${l.getValue()}">
                                    <span class="disc-choice-chip__face">${l.getValue()}</span>
                                </label>
                            @endfor
                        </div>
                    </fieldset>
                </section>

                @if (!effectiveTriggers.isEmpty())
                    <div class="disc-trigger-drawer" data-disc-trigger-drawer>
                        <p class="b3c-sr-only" data-disc-trigger-live aria-live="polite"></p>
                        @for (var rule : effectiveTriggers)
                            <section class="b3c-box disc-triggered-form"
                                     data-disc-trigger-form
                                     data-disc-trigger-kind="${rule.triggerKind()}"
                                     data-disc-trigger-value="${rule.triggerValue() != null ? rule.triggerValue() : ""}"
                                     data-disc-template-id="${rule.templateId()}"
                                     data-disc-trigger-school="${rule.schoolId() != null ? String.valueOf(rule.schoolId()) : ""}"
                                     data-disc-required-intake="${rule.requiredOnIntake() ? "1" : "0"}"
                                     aria-labelledby="disc-tf-title-${rule.id()}"
                                     hidden>
                                <div class="b3c-box__head disc-triggered-form__head">
                                    <div class="disc-triggered-form__title-wrap">
                                        <span class="disc-tf-badge${rule.requiredOnIntake() ? " disc-tf-badge--req" : ""}">
                                            @if (rule.requiredOnIntake())
                                                Required form
                                            @else
                                                Supplemental form
                                            @endif
                                        </span>
                                        <h2 class="b3c-box__title" id="disc-tf-title-${rule.id()}">${rule.formTitle()}</h2>
                                    </div>
                                    <span class="b3c-box__meta">${rule.triggerSummary()}</span>
                                </div>

                                @if (rule.formBody() != null && !rule.formBody().isBlank())
                                    <p class="disc-triggered-form__body">${rule.formBody()}</p>
                                @endif

                                <div class="disc-tf-grid">
                                    @for (var field : rule.fields())
                                        !{
                                            String paramName = "df_" + rule.templateId() + "_" + field.key();
                                            String fieldId = "df-" + rule.id() + "-" + rule.templateId() + "-" + field.key();
                                            String fieldLabel = rule.fieldLabel(field.key());
                                            String fType = field.type() == null ? "text" : field.type().toLowerCase(Locale.ROOT);
                                            String defVal = field.defaultValue() != null ? field.defaultValue() : "";
                                            boolean fieldReq = rule.requiredOnIntake() && field.required();
                                        }
                                        @if ("checkbox".equals(fType))
                                            <div class="disc-tf-field disc-tf-field--full">
                                                <label class="disc-tf-check" for="${fieldId}">
                                                    <input id="${fieldId}"
                                                           type="checkbox"
                                                           name="${paramName}"
                                                           value="true"
                                                           checked="${"true".equalsIgnoreCase(defVal)}"
                                                           data-disc-tf-control
                                                           data-disc-tf-req="${fieldReq ? "1" : "0"}"
                                                           disabled>
                                                    <span>${fieldLabel}@if (fieldReq) <span class="disc-req" aria-hidden="true">*</span>@endif</span>
                                                </label>
                                            </div>
                                        @elseif ("attestation".equals(fType))
                                            <div class="disc-tf-field disc-tf-field--full disc-tf-attestation">
                                                <label class="disc-tf-check" for="${fieldId}">
                                                    <input id="${fieldId}"
                                                           type="checkbox"
                                                           name="${paramName}"
                                                           value="true"
                                                           checked="${"true".equalsIgnoreCase(defVal)}"
                                                           data-disc-tf-control
                                                           data-disc-tf-req="${fieldReq ? "1" : "0"}"
                                                           disabled>
                                                    <span>${fieldLabel}@if (fieldReq) <span class="disc-req" aria-hidden="true">*</span>@endif</span>
                                                </label>
                                            </div>
                                        @elseif ("yes_no".equals(fType))
                                            <div class="sx-field disc-tf-field">
                                                <label for="${fieldId}">${fieldLabel}@if (fieldReq) <span class="disc-req" aria-hidden="true">*</span>@endif</label>
                                                <select id="${fieldId}"
                                                        name="${paramName}"
                                                        data-disc-tf-control
                                                        data-disc-tf-req="${fieldReq ? "1" : "0"}"
                                                        disabled>
                                                    <option value="">-- Select --</option>
                                                    <option value="yes" selected="${"yes".equalsIgnoreCase(defVal)}">Yes</option>
                                                    <option value="no" selected="${"no".equalsIgnoreCase(defVal)}">No</option>
                                                </select>
                                            </div>
                                        @elseif ("select".equals(fType))
                                            <div class="sx-field disc-tf-field">
                                                <label for="${fieldId}">${fieldLabel}@if (fieldReq) <span class="disc-req" aria-hidden="true">*</span>@endif</label>
                                                <select id="${fieldId}"
                                                        name="${paramName}"
                                                        data-disc-tf-control
                                                        data-disc-tf-req="${fieldReq ? "1" : "0"}"
                                                        disabled>
                                                    <option value="">-- Select --</option>
                                                    @for (var opt : field.options())
                                                        <option value="${opt}" selected="${opt.equals(defVal)}">${opt}</option>
                                                    @endfor
                                                </select>
                                            </div>
                                        @elseif ("date".equals(fType))
                                            <div class="sx-field disc-tf-field">
                                                <label for="${fieldId}">${fieldLabel}@if (fieldReq) <span class="disc-req" aria-hidden="true">*</span>@endif</label>
                                                <input id="${fieldId}"
                                                       type="date"
                                                       name="${paramName}"
                                                       value="${defVal}"
                                                       data-disc-tf-control
                                                       data-disc-tf-req="${fieldReq ? "1" : "0"}"
                                                       disabled>
                                            </div>
                                        @elseif ("emergency_contact".equals(fType))
                                            <div class="sx-field disc-tf-field disc-tf-field--full">
                                                <label for="${fieldId}">${fieldLabel}@if (fieldReq) <span class="disc-req" aria-hidden="true">*</span>@endif</label>
                                                <input id="${fieldId}"
                                                       type="text"
                                                       name="${paramName}"
                                                       value="${defVal}"
                                                       maxlength="500"
                                                       placeholder="Name, relationship, and phone number"
                                                       data-disc-tf-control
                                                       data-disc-tf-req="${fieldReq ? "1" : "0"}"
                                                       disabled>
                                            </div>
                                        @else
                                            <div class="sx-field disc-tf-field disc-tf-field--full">
                                                <label for="${fieldId}">${fieldLabel}@if (fieldReq) <span class="disc-req" aria-hidden="true">*</span>@endif</label>
                                                <textarea id="${fieldId}"
                                                          name="${paramName}"
                                                          rows="2"
                                                          maxlength="500"
                                                          data-disc-tf-control
                                                          data-disc-tf-req="${fieldReq ? "1" : "0"}"
                                                          disabled>${defVal}</textarea>
                                            </div>
                                        @endif
                                    @endfor
                                </div>
                            </section>
                        @endfor
                    </div>
                @endif

                <section class="b3c-box disc-step" aria-labelledby="disc-step-4-title">
                    <div class="b3c-box__head disc-step__head">
                        <div class="disc-step__title-wrap">
                            <span class="disc-step__num" aria-hidden="true">4</span>
                            <h2 class="b3c-box__title" id="disc-step-4-title">Brief factual note</h2>
                        </div>
                        <span class="b3c-box__meta">Audited to record history</span>
                    </div>

                    <div class="sx-field">
                        <label for="disc-summary">Factual incident summary</label>
                        <textarea id="disc-summary"
                                  name="summary"
                                  rows="3"
                                  maxlength="1000"
                                  required
                                  placeholder="What happened? Stick to objective facts — avoid naming other students."></textarea>
                    </div>

                    @if (!effectiveStrategies.isEmpty())
                        <fieldset class="disc-fieldset disc-subsection">
                            <legend class="disc-sublabel">Already tried <span class="disc-sublabel__opt">(optional)</span></legend>
                            <div class="disc-check-grid">
                                @for (var strategy : effectiveStrategies)
                                    <label class="disc-check-chip">
                                        <input type="checkbox" name="alreadyTried" value="${strategy}">
                                        <span class="disc-check-chip__face">${strategy}</span>
                                    </label>
                                @endfor
                            </div>
                        </fieldset>
                    @endif

                    <details class="disc-more-options">
                        <summary class="disc-more-options__summary">Additional options (student role, PA 394 safety flags, private notes)</summary>
                        <div class="disc-more-options__body">
                            <div class="sx-field">
                                <label for="disc-role">Student role</label>
                                <select id="disc-role" name="participantRole" required>
                                    @for (var r : roles.entrySet())
                                        <option value="${r.getKey()}" selected="${"offender".equals(r.getKey())}">${r.getValue()}</option>
                                    @endfor
                                </select>
                            </div>

                            <div class="disc-pa394-flags">
                                <span class="disc-sublabel">Michigan PA 394 emergency safety reporting</span>
                                <div class="disc-checks">
                                    <label><input type="checkbox" name="seclusionUsed" value="true"> Emergency seclusion used (PA 394)</label>
                                    <label><input type="checkbox" name="restraintUsed" value="true"> Emergency physical restraint used (PA 394)</label>
                                </div>
                            </div>

                            <div class="sx-field disc-more-options__full">
                                <label for="disc-notes">Participant notes (optional)</label>
                                <textarea id="disc-notes"
                                          name="participantNotes"
                                          rows="2"
                                          maxlength="1000"
                                          placeholder="Private notes or follow-up context for building administration."></textarea>
                            </div>
                        </div>
                    </details>
                </section>

                <div class="disc-submit-bar">
                    <p class="disc-submit-bar__summary" data-disc-live-summary>
                        ${severities.getOrDefault(defaultSeverity, "Minor")} · ${initialChip != null ? initialChip.label() : defaultBehaviorLabel} · ${defaultLocationLabel}
                    </p>
                    <div class="disc-submit-bar__actions">
                        <a class="app-button app-button--standard" href="/discipline">Cancel</a>
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save referral</button>
                    </div>
                </div>
            </form>
        </div>
        <script src="/js/discipline_intake.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `
)
