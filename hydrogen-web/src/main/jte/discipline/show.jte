@import java.math.BigDecimal
@import java.time.ZoneOffset
@import java.time.format.DateTimeFormatter
@import java.util.List
@import java.util.Locale
@import java.util.Map
@import org.hydrogen.domain.discipline.DisciplineBehaviorConfigService
@import org.hydrogen.domain.discipline.DisciplineModels.IncidentDetail
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param IncidentDetail detail
@param boolean canManage
@param Map<String, String> actionTypes
@param Map<String, String> statuses
@param Map<String, String> notificationMethods
@param String todayIso
@param String notice = null
@param String error = null
@param Map<Long, String> actionStatuses = Map.of()
@param List<DisciplineBehaviorConfigService.IncidentFormResponseView> attachedForms = List.of()
@param List<DisciplineBehaviorConfigService.AttachableFormOption> attachableTemplates = List.of()
!{
    var inc = detail.incident();
    var safeAttachedForms = attachedForms == null
            ? List.<DisciplineBehaviorConfigService.IncidentFormResponseView>of()
            : attachedForms;
    var safeAttachableTemplates = attachableTemplates == null
            ? List.<DisciplineBehaviorConfigService.AttachableFormOption>of()
            : attachableTemplates;
    var mdrWatchThreshold = new BigDecimal("7.00");
    var utcDateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);
    var restorativeKeys = List.of(
            "restorative_conference",
            "counseling_referral",
            "parent_conference",
            "detention",
            "loss_of_privileges",
            "other");
    var removalKeys = List.of(
            "in_school_suspension",
            "out_of_school_suspension",
            "expulsion_hearing");
    String firstActionKey = actionTypes.isEmpty() ? "" : actionTypes.keySet().iterator().next();
}
@template.layout.b3c_shell(
    pageTitle = "Incident " + inc.incidentNumber(),
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Discipline",
    heading = "Incident " + inc.incidentNumber(),
    stepper = @`<a class="b3c-step" href="/discipline">‹ Discipline Console</a>`,
    extraCss = "/css/students.css,/css/discipline.css,/css/discipline_resolution.css",
    main = @`
        <div class="disc-page">
            @if (notice != null && !notice.isBlank())
                <div class="sx-notice" role="status">${notice}</div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            @if (inc.ideaMdrRequired())
                <div class="disc-alert" role="alert">
                    <p class="disc-alert__title">IDEA Manifestation Determination Review (MDR) required</p>
                    <p>A student with an active IEP or 504 plan has reached 10.00 or more cumulative school-year removal days. Coordinate with the Special Education team within 10 school days under 34 CFR 300.530.</p>
                </div>
            @endif

            <section class="b3c-box" aria-labelledby="inc-summary-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="inc-summary-title">${inc.behaviorLabel()}</h2>
                    <span class="b3c-box__meta">
                        <span class="b3c-chip">${inc.statusLabel()}</span>
                        <span class="b3c-chip${!"minor".equals(inc.severity()) ? " b3c-chip--warn" : ""}">${inc.severityLabel()}</span>
                        @if (inc.seclusionUsed())<span class="b3c-chip b3c-chip--warn">Seclusion (PA 394)</span>@endif
                        @if (inc.restraintUsed())<span class="b3c-chip b3c-chip--warn">Restraint (PA 394)</span>@endif
                        @if (inc.seclusionUsed() || inc.restraintUsed())
                            <a class="app-button app-button--standard" href="/discipline/seclusion-restraint?incidentId=${inc.id()}">MCL 380.1307 Log</a>
                        @endif
                    </span>
                </div>
                <p class="disc-meta">
                    <span>Date: <strong class="b3c-num">${inc.occurredOn().toString()}</strong>@if (inc.occurredTime() != null) at <span class="b3c-num">${inc.occurredTime()}</span>@endif</span>
                    <span>School: <strong>${inc.schoolName()}</strong></span>
                    <span>Location: <strong>${inc.locationLabel()}</strong></span>
                    <span>Logged by: <strong>${detail.reportedByName()}</strong></span>
                </p>
                <p class="disc-summary-text" data-pii-blur>${inc.summary()}</p>

                @if (canManage)
                    <form method="post" action="/discipline/${inc.id()}/status" class="disc-status-bar" aria-label="Update incident status">
                        @template.layout.csrf()
                        <span class="disc-status-bar__label">Status</span>
                        <div class="disc-status-bar__group" role="group" aria-label="Incident workflow status">
                            @for (var st : statuses.entrySet())
                                !{boolean isCurrent = st.getKey().equals(inc.status());}
                                <button type="submit"
                                        name="status"
                                        value="${st.getKey()}"
                                        class="disc-status-pill${isCurrent ? " is-active" : ""}"
                                        aria-pressed="${isCurrent ? "true" : "false"}"
                                        disabled="${isCurrent}">
                                    @if (isCurrent)@template.layout.icon(name = "check")@endif${st.getValue()}
                                </button>
                            @endfor
                        </div>
                    </form>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="inc-participants-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="inc-participants-title">Participants &amp; family contact</h2>
                    <span class="b3c-box__meta b3c-num">${detail.participants().size()} student(s)</span>
                </div>
                <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Incident participants">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Incident participants</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Role</th>
                                <th scope="col">Support Plan / YTD Removal</th>
                                <th scope="col">Parent Notification</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var p : detail.participants())
                                <tr>
                                    <td class="admin-list__name">
                                        <a href="/students/${p.studentId()}/discipline" data-pii-blur>${p.studentDisplayName()}</a>
                                        <span class="b3c-quiet b3c-num" data-pii-blur> · ${p.sisId()}</span>
                                        @if (p.notes() != null && !p.notes().isBlank())
                                            <div class="disc-participant-notes">${p.notes()}</div>
                                        @endif
                                    </td>
                                    <td><span class="b3c-chip">${p.roleLabel()}</span></td>
                                    <td>
                                        <span class="b3c-num">${p.cumulativeRemovalDaysYtd().toPlainString()} days YTD</span>
                                        @if (p.hasActiveSupportPlan())
                                            <span class="b3c-chip b3c-chip--plan">${p.activePlanType().toUpperCase()}</span>
                                        @endif
                                        @if (p.ideaMdrThresholdReached())
                                            <span class="b3c-chip b3c-chip--warn">10-day MDR</span>
                                        @elseif (p.hasActiveSupportPlan() && p.cumulativeRemovalDaysYtd().compareTo(mdrWatchThreshold) >= 0)
                                            <span class="b3c-chip disc-chip--caution">Approaching 10-day MDR</span>
                                        @endif
                                    </td>
                                    <td>
                                        @if (p.parentNotified())
                                            <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Notified (${p.notificationMethodLabel()})</span>
                                        @elseif (canManage)
                                            <form method="post" action="/discipline/${inc.id()}/participants/${p.id()}/notify" class="disc-notify-group" aria-label="Log family notification">
                                                @template.layout.csrf()
                                                @if (notificationMethods.containsKey("phone"))
                                                    <button type="submit" name="method" value="phone" class="disc-notify-btn">Phone</button>
                                                @endif
                                                @if (notificationMethods.containsKey("email"))
                                                    <button type="submit" name="method" value="email" class="disc-notify-btn">Email</button>
                                                @endif
                                                @if (notificationMethods.containsKey("portal"))
                                                    <button type="submit" name="method" value="portal" class="disc-notify-btn">Portal</button>
                                                @endif
                                                @if (notificationMethods.containsKey("in_person"))
                                                    <button type="submit" name="method" value="in_person" class="disc-notify-btn">In-person</button>
                                                @endif
                                            </form>
                                        @else
                                            <span class="b3c-quiet">Pending</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="inc-actions-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="inc-actions-title">Actions &amp; restorative dispositions</h2>
                    <span class="b3c-box__meta b3c-num">${detail.actions().size()} recorded</span>
                </div>
                @if (detail.actions().isEmpty())
                    <p class="b3c-box__empty">No disciplinary or restorative actions recorded yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Recorded actions">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Recorded disciplinary and restorative actions</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Action</th>
                                    <th scope="col" class="b3c-table-wide__num">Removal days</th>
                                    <th scope="col">Dates</th>
                                    <th scope="col">IDEA MDR</th>
                                    <th scope="col">Restorative plan / notes</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var a : detail.actions())
                                    <tr>
                                        <td class="admin-list__name"><span data-pii-blur>${a.studentDisplayName()}</span></td>
                                        <td><strong>${a.actionTypeLabel()}</strong></td>
                                        <td class="b3c-table-wide__num b3c-num">${a.removalDays().toPlainString()}</td>
                                        <td class="b3c-num">@if (a.startsOn() != null)${a.startsOn().toString()}@if (a.endsOn() != null) → ${a.endsOn().toString()}@endif@else —@endif</td>
                                        <td>
                                            !{String actStatus = actionStatuses.getOrDefault(a.id(), "executed");}
                                            @if (a.ideaMdrRequired())
                                                @if (a.ideaMdrCompletedOn() != null)
                                                    <span class="b3c-chip b3c-chip--ok">Completed <span class="b3c-num">${a.ideaMdrCompletedOn().toString()}</span></span>
                                                    @if ("reversed_manifestation".equals(actStatus))
                                                        <span class="b3c-chip">Reversed (Manifestation)</span>
                                                    @elseif ("iaes_45d".equals(actStatus))
                                                        <span class="b3c-chip b3c-chip--warn">45-Day IAES</span>
                                                    @endif
                                                @else
                                                    @if ("iaes_45d".equals(actStatus))
                                                        <span class="b3c-chip b3c-chip--warn">45-Day IAES</span>
                                                    @elseif ("pending_mdr_hold".equals(actStatus))
                                                        <span class="b3c-chip b3c-chip--warn">Pending MDR Hold</span>
                                                    @else
                                                        <span class="b3c-chip b3c-chip--warn">MDR Required</span>
                                                    @endif
                                                    <a class="app-button app-button--standard" href="/students/${a.studentId()}/sped">SpEd MDR Workflow</a>
                                                @endif
                                            @else
                                                <span class="b3c-quiet">—</span>
                                            @endif
                                        </td>
                                        <td><span data-pii-blur>${a.restorativePlan() != null ? a.restorativePlan() : "—"}</span></td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (canManage && !detail.participants().isEmpty())
                <section class="b3c-box" aria-labelledby="add-action-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="add-action-title">Record action or restorative disposition</h2>
                        <span class="b3c-box__meta">Automatically checks IDEA 10-day MDR threshold</span>
                    </div>
                    <form method="post" action="/discipline/${inc.id()}/actions" class="disc-form-grid" data-disc-action-form>
                        @template.layout.csrf()

                        <div class="sx-field disc-form-grid__full">
                            <label for="act-student">Student</label>
                            <select id="act-student" name="studentId" required data-disc-student-select>
                                @for (var p : detail.participants())
                                    <option value="${p.studentId()}"
                                            data-has-plan="${p.hasActiveSupportPlan() ? "true" : "false"}"
                                            data-plan-type="${p.activePlanType() != null ? p.activePlanType().toUpperCase() : ""}"
                                            data-ytd-days="${p.cumulativeRemovalDaysYtd().toPlainString()}">${p.studentDisplayName()} (${p.sisId()})@if (p.hasActiveSupportPlan()) · ${p.activePlanType().toUpperCase()} (${p.cumulativeRemovalDaysYtd().toPlainString()}d YTD)@endif</option>
                                @endfor
                            </select>
                            <div class="disc-mdr-headsup" data-disc-mdr-headsup role="status" aria-live="polite" hidden></div>
                        </div>

                        <div class="disc-action-picker" role="group" aria-label="Quick-select disposition type">
                            <div class="disc-action-group">
                                <span class="disc-action-group__label">Restorative &amp; Support</span>
                                <div class="disc-action-chips">
                                    @for (var key : restorativeKeys)
                                        @if (actionTypes.containsKey(key))
                                            !{boolean isFirst = key.equals(firstActionKey);}
                                            <button type="button"
                                                    class="disc-action-chip${isFirst ? " is-active" : ""}"
                                                    data-disc-action-chip="${key}"
                                                    aria-pressed="${isFirst ? "true" : "false"}">${actionTypes.get(key)}</button>
                                        @endif
                                    @endfor
                                </div>
                            </div>
                            <div class="disc-action-group">
                                <span class="disc-action-group__label disc-action-group__label--removal">Removal / Suspension</span>
                                <div class="disc-action-chips">
                                    @for (var key : removalKeys)
                                        @if (actionTypes.containsKey(key))
                                            !{boolean isFirst = key.equals(firstActionKey);}
                                            <button type="button"
                                                    class="disc-action-chip disc-action-chip--removal${isFirst ? " is-active" : ""}"
                                                    data-disc-action-chip="${key}"
                                                    aria-pressed="${isFirst ? "true" : "false"}">${actionTypes.get(key)}</button>
                                        @endif
                                    @endfor
                                </div>
                            </div>
                        </div>

                        <div class="sx-field disc-form-grid__full">
                            <label for="act-type">Action type</label>
                            <select id="act-type" name="actionType" required data-disc-action-select>
                                @for (var t : actionTypes.entrySet())
                                    <option value="${t.getKey()}">${t.getValue()}</option>
                                @endfor
                            </select>
                        </div>

                        <div class="disc-removal-fields" data-disc-removal-fields hidden>
                            <div class="disc-removal-fields__head">
                                <p class="disc-removal-fields__title">Removal duration &amp; dates</p>
                                <div class="disc-day-presets" role="group" aria-label="Quick removal day presets">
                                    <span class="disc-day-presets__label">Quick days:</span>
                                    <button type="button" class="disc-day-preset" data-disc-day-preset="0.50" aria-pressed="false">0.5d</button>
                                    <button type="button" class="disc-day-preset" data-disc-day-preset="1.00" aria-pressed="false">1d</button>
                                    <button type="button" class="disc-day-preset" data-disc-day-preset="2.00" aria-pressed="false">2d</button>
                                    <button type="button" class="disc-day-preset" data-disc-day-preset="3.00" aria-pressed="false">3d</button>
                                    <button type="button" class="disc-day-preset" data-disc-day-preset="5.00" aria-pressed="false">5d</button>
                                </div>
                            </div>
                            <div class="sx-field">
                                <label for="act-days">Removal days</label>
                                <input id="act-days" type="text" name="removalDays" value="0.00" required class="b3c-num">
                            </div>
                            <div class="sx-field">
                                <label for="act-start">Start date (optional)</label>
                                <input id="act-start" type="date" name="startsOn" value="${todayIso}" class="b3c-num">
                            </div>
                            <div class="sx-field">
                                <label for="act-end">End date (optional)</label>
                                <input id="act-end" type="date" name="endsOn" class="b3c-num">
                            </div>
                        </div>

                        <div class="sx-field disc-form-grid__full">
                            <label for="act-plan">Restorative plan / disposition details</label>
                            <textarea id="act-plan" name="restorativePlan" rows="2" maxlength="1000"></textarea>
                        </div>
                        <div class="sx-actions disc-form-grid__full">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Record action</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box" aria-labelledby="inc-forms-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="inc-forms-title">Attached district forms &amp; investigations</h2>
                    <span class="b3c-box__meta b3c-num">${safeAttachedForms.size()} attached</span>
                </div>

                @if (safeAttachedForms.isEmpty())
                    <p class="b3c-quiet">No district forms or investigations have been attached to this incident yet.</p>
                @else
                    <div class="disc-attached-list">
                        @for (var form : safeAttachedForms)
                            <article class="disc-attached-card">
                                <div class="disc-attached-card__head">
                                    <h3 class="disc-attached-card__title">${form.formTitle()}</h3>
                                    <span class="disc-attached-card__badges">
                                        @if ("auto_trigger".equals(form.triggerSource()))
                                            <span class="b3c-chip b3c-chip--plan">Auto-triggered</span>
                                        @else
                                            <span class="b3c-chip">Admin attached</span>
                                        @endif
                                        @if ("pending".equalsIgnoreCase(form.status()))
                                            <span class="b3c-chip b3c-chip--warn">Pending</span>
                                        @else
                                            <span class="b3c-chip b3c-chip--ok">Completed</span>
                                        @endif
                                    </span>
                                </div>
                                <p class="disc-attached-card__meta">
                                    Completed by <strong>${form.completedByName()}</strong>@if (form.completedAt() != null) · <span class="b3c-num">${utcDateFmt.format(form.completedAt())}</span>@endif · Version <span class="b3c-num">${form.templateVersion()}</span>
                                </p>
                                @if (!form.answers().isEmpty())
                                    <dl class="disc-form-answers">
                                        @for (var ans : form.answers())
                                            <div class="disc-form-answers__row">
                                                <dt>${ans.label()}</dt>
                                                <dd data-pii-blur>${ans.displayValue()}</dd>
                                            </div>
                                        @endfor
                                    </dl>
                                @else
                                    <p class="b3c-quiet">No field responses recorded.</p>
                                @endif
                            </article>
                        @endfor
                    </div>
                @endif

                @if (canManage && !safeAttachableTemplates.isEmpty())
                    <details class="disc-attach-drawer" data-disc-attach-drawer>
                        <summary class="disc-attach-drawer__summary">@template.layout.icon(name = "add")Attach a custom form (Bullying Investigation, Restorative Reflection, Behavior Contract…)</summary>
                        <form method="post" action="/discipline/${inc.id()}/forms" class="disc-attach-form" data-disc-attach-form>
                            @template.layout.csrf()
                            <div class="sx-field">
                                <label for="disc-attach-template">Form template</label>
                                <select id="disc-attach-template" name="templateId" required data-disc-template-select>
                                    <option value="">— Select a district form template —</option>
                                    @for (var tpl : safeAttachableTemplates)
                                        <option value="${tpl.templateId()}">${tpl.title()} (v${tpl.versionNumber()})</option>
                                    @endfor
                                </select>
                            </div>

                            @for (var tpl : safeAttachableTemplates)
                                <fieldset class="disc-tpl-fields" data-disc-template-panel="${tpl.templateId()}" hidden disabled>
                                    <legend class="disc-tpl-fields__legend">${tpl.title()}</legend>
                                    @if (tpl.body() != null && !tpl.body().isBlank())
                                        <p class="disc-tpl-fields__body">${tpl.body()}</p>
                                    @endif
                                    @if (tpl.fields().isEmpty())
                                        <p class="b3c-quiet">This template has no additional fields; submit to attach it to the incident.</p>
                                    @else
                                        <div class="disc-form-grid">
                                            @for (var field : tpl.fields())
                                                !{
                                                    String inputName = "df_" + tpl.templateId() + "_" + field.key();
                                                    String inputId = "disc-df-" + tpl.templateId() + "-" + field.key();
                                                    String fieldLabel = tpl.fieldLabel(field.key());
                                                    String fType = field.type() == null ? "text" : field.type().toLowerCase(Locale.ROOT);
                                                    String defVal = field.defaultValue() != null ? field.defaultValue() : "";
                                                }
                                                @if ("checkbox".equals(fType) || "attestation".equals(fType))
                                                    <div class="sx-field disc-form-grid__full">
                                                        <label class="disc-check-row" for="${inputId}">
                                                            <input id="${inputId}"
                                                                   type="checkbox"
                                                                   name="${inputName}"
                                                                   value="true"
                                                                   checked="${"true".equalsIgnoreCase(defVal)}"
                                                                   required="${field.required()}">
                                                            <span>${fieldLabel}@if (field.required()) <span class="disc-req" aria-hidden="true">*</span>@endif</span>
                                                        </label>
                                                    </div>
                                                @elseif ("yes_no".equals(fType))
                                                    <div class="sx-field">
                                                        <label for="${inputId}">${fieldLabel}@if (field.required()) <span class="disc-req" aria-hidden="true">*</span>@endif</label>
                                                        <select id="${inputId}" name="${inputName}" required="${field.required()}">
                                                            <option value="">— Select —</option>
                                                            <option value="yes" selected="${"yes".equalsIgnoreCase(defVal)}">Yes</option>
                                                            <option value="no" selected="${"no".equalsIgnoreCase(defVal)}">No</option>
                                                        </select>
                                                    </div>
                                                @elseif ("select".equals(fType))
                                                    <div class="sx-field">
                                                        <label for="${inputId}">${fieldLabel}@if (field.required()) <span class="disc-req" aria-hidden="true">*</span>@endif</label>
                                                        <select id="${inputId}" name="${inputName}" required="${field.required()}">
                                                            <option value="">— Select —</option>
                                                            @for (var opt : field.options())
                                                                <option value="${opt}" selected="${opt.equals(defVal)}">${opt}</option>
                                                            @endfor
                                                        </select>
                                                    </div>
                                                @elseif ("date".equals(fType))
                                                    <div class="sx-field">
                                                        <label for="${inputId}">${fieldLabel}@if (field.required()) <span class="disc-req" aria-hidden="true">*</span>@endif</label>
                                                        <input id="${inputId}"
                                                               type="date"
                                                               name="${inputName}"
                                                               value="${defVal}"
                                                               required="${field.required()}"
                                                               class="b3c-num">
                                                    </div>
                                                @elseif ("emergency_contact".equals(fType))
                                                    <div class="sx-field disc-form-grid__full">
                                                        <label for="${inputId}">${fieldLabel}@if (field.required()) <span class="disc-req" aria-hidden="true">*</span>@endif</label>
                                                        <input id="${inputId}"
                                                               type="text"
                                                               name="${inputName}"
                                                               maxlength="500"
                                                               value="${defVal}"
                                                               placeholder="Full name, relationship, and phone number"
                                                               required="${field.required()}">
                                                    </div>
                                                @else
                                                    <div class="sx-field disc-form-grid__full">
                                                        <label for="${inputId}">${fieldLabel}@if (field.required()) <span class="disc-req" aria-hidden="true">*</span>@endif</label>
                                                        <textarea id="${inputId}"
                                                                  name="${inputName}"
                                                                  rows="2"
                                                                  maxlength="500"
                                                                  required="${field.required()}">${defVal}</textarea>
                                                    </div>
                                                @endif
                                            @endfor
                                        </div>
                                    @endif
                                </fieldset>
                            @endfor

                            <div class="disc-attach-form__actions">
                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Attach form</button>
                            </div>
                        </form>
                    </details>
                @endif
            </section>
        </div>
        <script src="/js/discipline_resolution.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `
)
