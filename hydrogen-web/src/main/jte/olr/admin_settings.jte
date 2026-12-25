@import java.util.List
@import java.util.Map
@import java.util.Set
@import org.hydrogen.domain.olr.OlrModels.ConfirmationCompletionSummary
@import org.hydrogen.domain.olr.OlrModels.OlrAttachableFormTemplate
@import org.hydrogen.domain.olr.OlrModels.OlrCampaignFormView
@import org.hydrogen.domain.olr.OlrModels.OlrCampaignView
@import org.hydrogen.domain.olr.OlrModels.PublicOlrSchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param OlrCampaignView campaign
@param List<PublicOlrSchoolOption> allSchools
@param Set<Long> allowedSchoolIdSet
@param List<OlrAttachableFormTemplate> availableTemplates = List.of()
@param Map<Long, OlrCampaignFormView> attachedFormsByTemplateId = Map.of()
@param List<ConfirmationCompletionSummary> summaries
@param String notice
@param String error
@template.layout.b3c_shell(
    pageTitle = "Online Registration Settings",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Pre-Enrollment",
    stepper = @`<span class="b3c-list-meta">${campaign.publicOlrEnabled() ? "Public OLR open" : "Public OLR closed"}</span>`,
    heading = "Online registration settings",
    headerActions = @`
        <a class="app-button app-button--standard" href="/pre-enrollment">@template.layout.icon(name = "arrow_back")Back to queue</a>
        <a class="app-button app-button--standard" href="/register">@template.layout.icon(name = "open_in_new")Open public portal</a>
    `,
    pivots = @`
        @template.layout.pivot(label = "Registration queue", href = "/pre-enrollment", current = false)
        @template.layout.pivot(label = "OLR & Confirmation settings", href = "/pre-enrollment/olr-settings", current = true)
    `,
    extraCss = "/css/preenrollment.css,/css/olr_public.css",
    main = @`
        @if(notice != null && !notice.isBlank())
            <div class="pe-banner pe-banner--ok" role="status">${notice}</div>
        @endif
        @if(error != null && !error.isBlank())
            <div class="pe-banner pe-banner--danger" role="alert">${error}</div>
        @endif

        <form method="post" action="/pre-enrollment/olr-settings">
            @template.layout.csrf()

            <section class="b3c-box" aria-labelledby="olr-campaign-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="olr-campaign-heading">Public Online Registration campaign</h2>
                    <span class="b3c-box__meta">@if(campaign.schoolYearName() != null && !campaign.schoolYearName().isBlank())${campaign.schoolYearName()}@else Current year @endif</span>
                </div>
                <div class="b3c-box__body">
                    <div class="olr-admin-grid">
                        <div class="olr-toggle-card">
                            <label class="olr-check" for="publicOlrEnabled">
                                <input id="publicOlrEnabled" name="publicOlrEnabled" type="checkbox" value="true" checked="${campaign.publicOlrEnabled()}">
                                <span><strong>Enable public Online Registration portal</strong></span>
                            </label>
                            <p class="olr-toggle-card__help">When enabled, families can submit new student registration packets at <span class="olr-public-url">/register</span> and check status at <span class="olr-public-url">/register/resume</span>.</p>
                        </div>

                        <div class="olr-toggle-card">
                            <label class="olr-check" for="dataConfirmationEnabled">
                                <input id="dataConfirmationEnabled" name="dataConfirmationEnabled" type="checkbox" value="true" checked="${campaign.dataConfirmationEnabled()}">
                                <span><strong>Enable Annual Data Confirmation</strong></span>
                            </label>
                            <p class="olr-toggle-card__help">Allows returning families in the Family Portal to review demographics, emergency contacts, and annual permissions.</p>
                        </div>

                        <div class="olr-toggle-card">
                            <label class="olr-check" for="gateScheduleUntilConfirmed">
                                <input id="gateScheduleUntilConfirmed" name="gateScheduleUntilConfirmed" type="checkbox" value="true" checked="${campaign.gateScheduleUntilConfirmed()}">
                                <span><strong>Hold student schedule display until confirmed</strong></span>
                            </label>
                            <p class="olr-toggle-card__help">Optional district policy (off by default). When enabled alongside Annual Data Confirmation, Family Portal schedule access waits until a guardian confirms data.</p>
                        </div>
                    </div>

                    <div class="olr-field pe-field--spaced">
                        <label for="welcomeMessage">Family welcome message (optional)</label>
                        <p class="olr-field__hint">Shown at the top of the public registration page when the registration window is open.</p>
                        <textarea id="welcomeMessage" name="welcomeMessage" maxlength="1000">${campaign.welcomeMessage() != null ? campaign.welcomeMessage() : ""}</textarea>
                    </div>

                    <fieldset class="olr-field">
                        <legend>Eligible schools for public registration</legend>
                        <p class="olr-field__hint">Select specific schools, or leave all unchecked to open registration for every active school in the district.</p>
                        @if(allSchools.isEmpty())
                            <p class="b3c-note">No active schools are configured in this district yet.</p>
                        @else
                            <div class="olr-school-list">
                                @for(var school : allSchools)
                                    <label class="olr-check" for="school-${school.id()}">
                                        <input id="school-${school.id()}" name="allowedSchoolIds" type="checkbox" value="${school.id()}" checked="${allowedSchoolIdSet.contains(school.id())}">
                                        <span>${school.name()}</span>
                                    </label>
                                @endfor
                            </div>
                        @endif
                    </fieldset>
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="olr-custom-forms-settings-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="olr-custom-forms-settings-heading">Custom district forms &amp; program opt-ins</h2>
                    <a class="app-button app-button--standard" href="/forms/templates/new?preset=device_1to1">@template.layout.icon(name = "add")Create 1:1 / custom form</a>
                </div>
                <div class="b3c-box__body">
                    <p class="olr-field__hint">Attach any active Digital Form template (for example, a 1:1 Take-Home Device Program agreement, Acceptable Use Policy, or Media Release) to Open Enrollment. Signed responses appear in registrar review and automatically save to the student's permanent record on approval.</p>
                    @if(availableTemplates.isEmpty())
                        <p class="b3c-note">No active Digital Form templates yet. Use <strong>Create 1:1 / custom form</strong> above to build one from a preset or from scratch.</p>
                    @else
                        <div class="olr-cf-admin-list">
                            @for(var tpl : availableTemplates)
                                !{var existing = attachedFormsByTemplateId.get(tpl.templateId());
                                  boolean attached = existing != null;
                                  String reqMode = attached ? existing.requirementMode() : "optional";
                                  String gradesVal = attached ? existing.gradeLevelsCsv() : "";
                                  boolean inConfirm = attached && existing.includeInDataConfirmation();}
                                <div class="olr-cf-admin-row">
                                    <div class="olr-cf-admin-row__main">
                                        <label class="olr-check" for="cf-attach-${tpl.templateId()}">
                                            <input id="cf-attach-${tpl.templateId()}" name="attachedTemplateIds" type="checkbox" value="${tpl.templateId()}" checked="${attached}">
                                            <span><strong>${tpl.title()}</strong> <span class="b3c-quiet">(${tpl.category()} · <span class="b3c-num">${tpl.fieldCount()}</span> fields)</span></span>
                                        </label>
                                    </div>
                                    <div class="olr-cf-admin-row__controls">
                                        <label class="olr-cf-admin-field">
                                            <span class="olr-cf-admin-field__label">Mode</span>
                                            <select class="olr-select" name="cfMode_${tpl.templateId()}">
                                                <option value="optional" selected="${!"required".equalsIgnoreCase(reqMode)}">Optional (Opt-in)</option>
                                                <option value="required" selected="${"required".equalsIgnoreCase(reqMode)}">Required</option>
                                            </select>
                                        </label>
                                        <label class="olr-cf-admin-field">
                                            <span class="olr-cf-admin-field__label">Grades (blank = all)</span>
                                            <input class="olr-input" type="text" name="cfGrades_${tpl.templateId()}" value="${gradesVal}" placeholder="e.g. 06, 07, 08, 09, 10, 11, 12">
                                        </label>
                                        <label class="olr-check olr-cf-admin-confirm">
                                            <input type="checkbox" name="cfConfirm_${tpl.templateId()}" value="true" checked="${inConfirm}">
                                            <span>Include in Annual Confirmation</span>
                                        </label>
                                    </div>
                                </div>
                            @endfor
                        </div>
                    @endif
                </div>
            </section>

            <div class="pe-actions-bar">
                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save campaign settings</button>
                <span class="b3c-list-meta">Status: <span class="olr-badge ${campaign.publicOlrEnabled() ? "olr-badge--open" : "olr-badge--closed"}">${campaign.publicOlrEnabled() ? "Open" : "Closed"}</span></span>
            </div>
        </form>

        <section class="b3c-box b3c-box--flush" aria-labelledby="olr-completion-heading">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="olr-completion-heading">Annual Data Confirmation completion by school</h2>
                <span class="b3c-box__meta">${summaries.size()} schools</span>
            </div>
            @if(summaries.isEmpty())
                <div class="b3c-box__body">
                    <p class="b3c-note">We do not have active schools with enrolled students to summarize yet.</p>
                </div>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Annual Data Confirmation completion counts by school</caption>
                        <thead>
                            <tr>
                                <th scope="col">School</th>
                                <th scope="col">Active students</th>
                                <th scope="col">Confirmed</th>
                                <th scope="col">Residency review</th>
                                <th scope="col">Pending</th>
                                <th scope="col">Completion</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for(var row : summaries)
                                !{int completed = row.confirmedCount() + row.residencyReviewCount();
                                  int pct = row.totalStudents() > 0 ? (completed * 100) / row.totalStudents() : 0;}
                                <tr>
                                    <td>${row.schoolName()}</td>
                                    <td class="b3c-num">${row.totalStudents()}</td>
                                    <td class="b3c-num">${row.confirmedCount()}</td>
                                    <td class="b3c-num">${row.residencyReviewCount()}</td>
                                    <td class="b3c-num">${row.pendingCount()}</td>
                                    <td class="b3c-num">${pct}%</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>
    `
)
