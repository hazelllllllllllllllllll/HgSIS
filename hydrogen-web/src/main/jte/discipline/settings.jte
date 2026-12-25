@import java.util.List
@import java.util.Map
@import java.util.Set
@import org.hydrogen.domain.discipline.DisciplineBehaviorConfigService.AttachableFormOption
@import org.hydrogen.domain.discipline.DisciplineBehaviorConfigService.BehaviorChip
@import org.hydrogen.domain.discipline.DisciplineBehaviorConfigService.FormTriggerRule
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param boolean districtWideManage
@param Set<Long> manageableSchoolIds
@param List<SchoolOption> schools
@param List<BehaviorChip> configuredChips
@param List<BehaviorChip> defaultChips
@param List<FormTriggerRule> activeTriggers
@param List<AttachableFormOption> attachableTemplates
@param Map<String, String> behaviors
@param Map<String, String> locations
@param Map<String, String> severities
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Behavior Quick-Chips & Forms",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Discipline",
    heading = "Behavior Quick-Chips & Conditional Forms",
    stepper = @`<a class="b3c-step" href="/discipline">‹ Discipline Console</a>`,
    headerActions = @`
        <a class="app-button app-button--main" href="/forms/templates/new?preset=bullying_investigation">@template.layout.icon(name = "edit")Design a behavior form</a>
    `,
    extraCss = "/css/students.css,/css/discipline.css",
    main = @`
        <div class="disc-page">
            @if (notice != null && !notice.isBlank())
                <div class="sx-notice" role="status">${notice}</div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            <dl class="b3c-figures" aria-label="Behavior configuration summary">
                <div>
                    <dt>Active quick-chips</dt>
                    <dd class="b3c-num">${configuredChips.isEmpty() ? defaultChips.size() : configuredChips.size()}</dd>
                </div>
                <div>
                    <dt>Chip mode</dt>
                    <dd>${configuredChips.isEmpty() ? "Built-in defaults" : "Custom configured"}</dd>
                </div>
                <div>
                    <dt>Active form triggers</dt>
                    <dd class="b3c-num">${activeTriggers.size()}</dd>
                </div>
                <div>
                    <dt>Available form templates</dt>
                    <dd class="b3c-num">${attachableTemplates.size()}</dd>
                </div>
            </dl>

            <section class="b3c-box b3c-box--flush" aria-labelledby="chips-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="chips-table-title">Teacher Referral Quick-Chips</h2>
                    <span class="b3c-box__meta">Plain-English teacher buttons mapped silently to Michigan MSDS codes</span>
                </div>

                @if (configuredChips.isEmpty())
                    <div class="sx-notice" role="status">
                        Built-in default quick-chips are currently active for teacher referrals. Add a custom chip below to tailor your district or building choices.
                    </div>
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Built-in default behavior quick-chips">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Built-in default teacher referral quick-chips</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Plain-English Chip Label</th>
                                    <th scope="col">Severity Tier</th>
                                    <th scope="col">Michigan MSDS Code</th>
                                    <th scope="col">School Scope</th>
                                    <th scope="col" class="b3c-table-wide__num">Order</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var chip : defaultChips)
                                    <tr>
                                        <td class="admin-list__name">${chip.label()}</td>
                                        <td>
                                            <span class="b3c-chip${!"minor".equals(chip.severityTier()) ? " b3c-chip--warn" : ""}">${chip.severityLabel()}</span>
                                        </td>
                                        <td>
                                            <span>${chip.msdsBehaviorLabel()}</span>
                                            <span class="b3c-quiet"> · ${chip.msdsBehaviorCode()}</span>
                                        </td>
                                        <td><span class="b3c-chip">Built-in default</span></td>
                                        <td class="b3c-table-wide__num b3c-num">${chip.sortOrder()}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Configured behavior quick-chips">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Configured teacher referral quick-chips</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Plain-English Chip Label</th>
                                    <th scope="col">Severity Tier</th>
                                    <th scope="col">Michigan MSDS Code</th>
                                    <th scope="col">School Scope</th>
                                    <th scope="col" class="b3c-table-wide__num">Order</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var chip : configuredChips)
                                    !{boolean canRemoveChip = districtWideManage || (chip.schoolId() != null && manageableSchoolIds.contains(chip.schoolId()));}
                                    <tr>
                                        <td class="admin-list__name">${chip.label()}</td>
                                        <td>
                                            <span class="b3c-chip${!"minor".equals(chip.severityTier()) ? " b3c-chip--warn" : ""}">${chip.severityLabel()}</span>
                                        </td>
                                        <td>
                                            <span>${chip.msdsBehaviorLabel()}</span>
                                            <span class="b3c-quiet"> · ${chip.msdsBehaviorCode()}</span>
                                        </td>
                                        <td>${chip.schoolName()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${chip.sortOrder()}</td>
                                        <td>
                                            @if (canRemoveChip)
                                                <form method="post" action="/discipline/settings/chips/${chip.id()}/delete" class="disc-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "delete")Remove</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">District-managed</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" aria-labelledby="add-chip-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="add-chip-title">Add Quick-Chip</h2>
                    <span class="b3c-box__meta">Teachers tap plain-English labels; MSDS reporting codes stay automatic</span>
                </div>
                <form method="post" action="/discipline/settings/chips" class="disc-form-grid">
                    @template.layout.csrf()

                    <div class="sx-field">
                        <label for="chip-label">Plain-English chip label</label>
                        <input id="chip-label" type="text" name="label" maxlength="80" required placeholder="e.g. Hallway horseplay or hallway disruption">
                    </div>

                    <div class="sx-field">
                        <label for="chip-severity">Severity tier</label>
                        <select id="chip-severity" name="severityTier" required>
                            @for (var sev : severities.entrySet())
                                <option value="${sev.getKey()}">${sev.getValue()}</option>
                            @endfor
                        </select>
                    </div>

                    <div class="sx-field">
                        <label for="chip-msds">Underlying Michigan MSDS code</label>
                        <select id="chip-msds" name="msdsBehaviorCode" required>
                            @for (var b : behaviors.entrySet())
                                <option value="${b.getKey()}">${b.getValue()}</option>
                            @endfor
                        </select>
                    </div>

                    <div class="sx-field">
                        <label for="chip-school">School scope</label>
                        <select id="chip-school" name="schoolId">
                            @if (districtWideManage)
                                <option value="">All schools (district-wide)</option>
                            @endif
                            @for (var sc : schools)
                                <option value="${sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>

                    <div class="sx-field">
                        <label for="chip-order">Display order</label>
                        <input id="chip-order" type="number" name="sortOrder" value="100" min="1" max="999">
                    </div>

                    <div class="sx-actions disc-form-grid__full">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add quick-chip</button>
                    </div>
                </form>
            </section>

            <div class="disc-filters" role="navigation" aria-label="Behavior form starter presets">
                <span class="b3c-quiet">Start a behavior form from a preset:</span>
                <a class="app-button app-button--standard" href="/forms/templates/new?preset=bullying_investigation">@template.layout.icon(name = "description")Bullying / Harassment Investigation</a>
                <a class="app-button app-button--standard" href="/forms/templates/new?preset=bus_conduct_slip">@template.layout.icon(name = "description")Bus Conduct Slip</a>
                <a class="app-button app-button--standard" href="/forms/templates/new?preset=restorative_reflection">@template.layout.icon(name = "description")Restorative Reflection Sheet</a>
                <a class="app-button app-button--standard" href="/forms/templates/new?preset=behavior_support_contract">@template.layout.icon(name = "description")Behavior Support Contract</a>
            </div>

            <section class="b3c-box b3c-box--flush" aria-labelledby="triggers-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="triggers-table-title">Conditional Custom Forms</h2>
                    <span class="b3c-box__meta b3c-num">${activeTriggers.size()} active rule(s)</span>
                </div>

                @if (activeTriggers.isEmpty())
                    <p class="b3c-box__empty">No conditional form triggers configured yet. Create a form in the Visual Form Designer using a preset above, then link it to a behavior, location, or severity below.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Conditional behavior form triggers">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Active conditional behavior form triggers</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Form Title</th>
                                    <th scope="col">Trigger Rule</th>
                                    <th scope="col">Required on Intake</th>
                                    <th scope="col">School Scope</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var rule : activeTriggers)
                                    !{boolean canRemoveRule = districtWideManage || (rule.schoolId() != null && manageableSchoolIds.contains(rule.schoolId()));}
                                    <tr>
                                        <td class="admin-list__name">
                                            <a href="/forms/templates/${rule.templateId()}/edit">${rule.formTitle()}</a>
                                            <span class="b3c-quiet b3c-num"> · v${rule.templateVersion()}</span>
                                        </td>
                                        <td>${rule.triggerSummary()}</td>
                                        <td>
                                            @if (rule.requiredOnIntake())
                                                <span class="b3c-chip b3c-chip--warn">Required</span>
                                            @else
                                                <span class="b3c-chip">Optional</span>
                                            @endif
                                        </td>
                                        <td>${rule.schoolName()}</td>
                                        <td>
                                            @if (canRemoveRule)
                                                <form method="post" action="/discipline/settings/triggers/${rule.id()}/delete" class="disc-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "delete")Remove</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">District-managed</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" aria-labelledby="add-trigger-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="add-trigger-title">Attach Visual Form Designer Template</h2>
                    <span class="b3c-box__meta">Automatically prompt or require a form when a matching incident is logged</span>
                </div>

                @if (attachableTemplates.isEmpty())
                    <p class="b3c-box__empty">
                        No active form templates exist yet.
                        <a href="/forms/templates/new?preset=bullying_investigation">Create your first behavior form</a> in the Visual Form Designer.
                    </p>
                @else
                    <form method="post" action="/discipline/settings/triggers" class="disc-form-grid">
                        @template.layout.csrf()

                        <div class="sx-field">
                            <label for="trigger-template">Form template</label>
                            <select id="trigger-template" name="templateId" required>
                                @for (var tpl : attachableTemplates)
                                    <option value="${tpl.templateId()}">${tpl.title()} (v${tpl.versionNumber()})</option>
                                @endfor
                            </select>
                        </div>

                        <div class="sx-field">
                            <label for="trigger-kind">Trigger type</label>
                            <select id="trigger-kind" name="triggerKind" required>
                                <option value="behavior">When behavior matches</option>
                                <option value="location">When location matches</option>
                                <option value="severity">When severity matches</option>
                                <option value="manual_only">Manual admin attachment only</option>
                            </select>
                        </div>

                        <div class="sx-field">
                            <label for="trigger-value">Trigger match value</label>
                            <select id="trigger-value" name="triggerValue">
                                <option value="">None (manual attachment only)</option>
                                <optgroup label="Behaviors">
                                    @for (var b : behaviors.entrySet())
                                        <option value="${b.getKey()}">${b.getValue()}</option>
                                    @endfor
                                </optgroup>
                                <optgroup label="Locations">
                                    @for (var l : locations.entrySet())
                                        <option value="${l.getKey()}">${l.getValue()}</option>
                                    @endfor
                                </optgroup>
                                <optgroup label="Severities">
                                    @for (var s : severities.entrySet())
                                        <option value="${s.getKey()}">${s.getValue()}</option>
                                    @endfor
                                </optgroup>
                            </select>
                            <span class="sx-hint">Select a value from the group matching the Trigger type above, or leave blank for manual attachment.</span>
                        </div>

                        <div class="sx-field">
                            <label for="trigger-school">School scope</label>
                            <select id="trigger-school" name="schoolId">
                                @if (districtWideManage)
                                    <option value="">All schools (district-wide)</option>
                                @endif
                                @for (var sc : schools)
                                    <option value="${sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>

                        <div class="disc-form-grid__full disc-checks">
                            <label><input type="checkbox" name="requiredOnIntake" value="true"> Required on intake (staff must complete when triggered)</label>
                        </div>

                        <div class="sx-actions disc-form-grid__full">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save form trigger</button>
                        </div>
                    </form>
                @endif
            </section>
        </div>
    `
)
