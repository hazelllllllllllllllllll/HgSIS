@import java.util.List
@import org.hydrogen.domain.forms.DigitalFormModels.FormAssignment
@import org.hydrogen.domain.forms.DigitalFormModels.FormTemplate
@import org.hydrogen.domain.forms.DigitalFormModels.FormsWorkspaceAccess
@import org.hydrogen.domain.forms.DigitalFormModels.SchoolOption
@import org.hydrogen.web.forms.StaffFormsController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param Long selectedSchoolId
@param FormsWorkspaceAccess workspace
@param List<FormTemplate> templates
@param List<FormAssignment> assignments
@param String selectedStatus
@param long activeTemplateCount
@param long publishedCount
@param long draftCount
@param long closedCount
@param String notice = null
@param String error = null
!{String schoolQuery = selectedSchoolId != null ? "?schoolId=" + selectedSchoolId : "";}
@template.layout.b3c_shell(
    pageTitle = "Digital Forms",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Digital Forms",
    heading = "Digital Forms & Field-Trip Slips",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${publishedCount}</b> published · <b class="b3c-num">${draftCount}</b> draft · <b class="b3c-num">${activeTemplateCount}</b> active templates</span>`,
    headerActions = @`
        @if (workspace.canManage())
            <a class="app-button app-button--standard" href="/forms/templates/new${schoolQuery}">New template</a>
            <a class="app-button app-button--main" href="/forms/assignments/new${schoolQuery}">Assign form</a>
        @endif
    `,
    pivots = @`
        @template.layout.pivot(label = "Overview", href = "/forms" + schoolQuery, current = true)
        @if (workspace.canManage())
            @template.layout.pivot(label = "New Template", href = "/forms/templates/new" + schoolQuery, current = false)
            @template.layout.pivot(label = "New Assignment", href = "/forms/assignments/new" + schoolQuery, current = false)
        @endif
    `,
    extraCss = "/css/students.css,/css/forms.css",
    main = @`
        <div class="df-page">
            @if (notice != null && !notice.isBlank())
                <div class="df-banner df-banner--ok" role="status">
                    <div class="df-banner__body"><p class="df-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="df-banner df-banner--danger" role="alert">
                    <div class="df-banner__body"><p class="df-banner__title">${error}</p></div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Digital forms summary">
                <div class="df-fig--accent">
                    <dt>Active templates</dt>
                    <dd class="b3c-num">${activeTemplateCount}</dd>
                    <dd class="df-fig__sub">${templates.size()} total versioned templates</dd>
                </div>
                <div class="df-fig--ok">
                    <dt>Published forms</dt>
                    <dd class="b3c-num">${publishedCount}</dd>
                    <dd class="df-fig__sub">Live in family and student portals</dd>
                </div>
                <div class="df-fig--warn">
                    <dt>Draft assignments</dt>
                    <dd class="b3c-num">${draftCount}</dd>
                    <dd class="df-fig__sub">Ready to review and publish</dd>
                </div>
                <div class="df-fig--neutral">
                    <dt>Closed archives</dt>
                    <dd class="b3c-num">${closedCount}</dd>
                    <dd class="df-fig__sub">Signed records retained for PDF export</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/forms">
                @if (schools.size() > 1)
                    <div class="app-field df-filter-field">
                        <label class="app-field__label" for="df-filter-school">School</label>
                        <select class="app-field__select" id="df-filter-school" name="schoolId">
                            <option value="">All assigned schools</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @elseif (selectedSchoolId != null)
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif
                <div class="app-field df-filter-field">
                    <label class="app-field__label" for="df-filter-status">Assignment status</label>
                    <select class="app-field__select" id="df-filter-status" name="status">
                        <option value="all" selected="${"all".equals(selectedStatus)}">All statuses</option>
                        <option value="published" selected="${"published".equals(selectedStatus)}">Published</option>
                        <option value="draft" selected="${"draft".equals(selectedStatus)}">Draft</option>
                        <option value="closed" selected="${"closed".equals(selectedStatus)}">Closed</option>
                    </select>
                </div>
                <div class="df-filter-actions">
                    <button type="submit" class="app-button app-button--main">Apply filter</button>
                    <a class="app-button app-button--standard" href="/forms">Reset</a>
                </div>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="df-assignments-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="df-assignments-heading">Form assignments</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${assignments.size()}</span> assignment(s)</span>
                </div>
                @if (assignments.isEmpty())
                    <p class="b3c-box__empty">No digital form assignments match this filter yet.
                        @if (workspace.canManage())
                            Create a template or push a new assignment to families and students.
                        @endif
                    </p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Digital form assignments">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Active, draft, and closed digital form assignments</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Assignment</th>
                                    <th scope="col">Target audience</th>
                                    <th scope="col">Portals &amp; signers</th>
                                    <th scope="col">Fee link</th>
                                    <th scope="col">Due date</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var a : assignments)
                                    <tr>
                                        <td>
                                            <a href="/forms/assignments/${a.id()}/tracker"><strong>${a.title()}</strong></a>
                                            <div class="b3c-quiet">
                                                ${StaffFormsController.categoryLabel(a.category())} ·
                                                <span class="df-code-key">${a.templateKey()}</span> v${a.templateVersion()}
                                            </div>
                                        </td>
                                        <td>
                                            <span>${StaffFormsController.scopeSummary(a)}</span>
                                        </td>
                                        <td>
                                            <div>${StaffFormsController.portalTargetsLabel(a.portalTargets())}</div>
                                            <div class="b3c-quiet">Signer: ${StaffFormsController.audienceLabel(a.signerAudience())}</div>
                                        </td>
                                        <td>
                                            @if (a.feeCatalogId() != null)
                                                <span class="df-pill df-pill--neutral">${a.feeTitle() != null ? a.feeTitle() : "Linked fee"} · <span class="b3c-num">${StaffFormsController.formatMoney(a.feeAmount())}</span></span>
                                                @if (a.autoAssessFee())
                                                    <div class="b3c-quiet">Auto-assesses on consent</div>
                                                @endif
                                            @else
                                                <span class="b3c-quiet">No fee</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${StaffFormsController.formatDate(a.dueOn())}</td>
                                        <td>
                                            @if ("published".equalsIgnoreCase(a.status()))
                                                <span class="df-pill df-pill--ok">Published</span>
                                            @elseif ("draft".equalsIgnoreCase(a.status()))
                                                <span class="df-pill df-pill--warn">Draft</span>
                                            @else
                                                <span class="df-pill df-pill--neutral">Closed</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <div class="df-action-stack">
                                                <a class="app-button app-button--standard" href="/forms/assignments/${a.id()}/tracker">Tracker</a>
                                                <a class="app-button app-button--standard" href="/forms/assignments/${a.id()}/archive.pdf">Batch PDF</a>
                                                @if (workspace.canManageSchool(a.targetSchoolId()) && "draft".equalsIgnoreCase(a.status()))
                                                    <form method="post" action="/forms/assignments/${a.id()}/publish" class="df-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="returnTo" value="index">
                                                        <button type="submit" class="app-button app-button--main">Publish</button>
                                                    </form>
                                                @elseif (workspace.canManageSchool(a.targetSchoolId()) && "published".equalsIgnoreCase(a.status()))
                                                    <form method="post" action="/forms/assignments/${a.id()}/close" class="df-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="returnTo" value="index">
                                                        <button type="submit" class="app-button app-button--standard">Close</button>
                                                    </form>
                                                @endif
                                            </div>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="df-templates-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="df-templates-heading">Reusable form templates</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${templates.size()}</span> template(s)</span>
                </div>
                @if (templates.isEmpty())
                    <p class="b3c-box__empty">No reusable templates have been authored yet. Create handbook, acceptable use, photo release, field trip, or athletic templates to reuse every year.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Reusable digital form templates">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Reusable digital form templates</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Template</th>
                                    <th scope="col">Category &amp; scope</th>
                                    <th scope="col">Fields &amp; languages</th>
                                    <th scope="col">Default fee</th>
                                    <th scope="col">Version</th>
                                    <th scope="col">State</th>
                                    @if (workspace.canManage())
                                        <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                    @endif
                                </tr>
                            </thead>
                            <tbody>
                                @for (var t : templates)
                                    <tr>
                                        <td>
                                            <strong>${t.englishTitle()}</strong>
                                            <div class="b3c-quiet"><span class="df-code-key">${t.templateKey()}</span></div>
                                        </td>
                                        <td>
                                            <div>${StaffFormsController.categoryLabel(t.category())}</div>
                                            <div class="b3c-quiet">${t.schoolName() != null ? t.schoolName() : "District-wide"} · ${StaffFormsController.audienceLabel(t.signerAudience())}</div>
                                        </td>
                                        <td>
                                            <div class="b3c-num">${t.fields().size()} field(s)</div>
                                            <div class="b3c-quiet">${String.join(" · ", StaffFormsController.languageSummary(t))}</div>
                                        </td>
                                        <td>
                                            @if (t.defaultFeeCatalogId() != null)
                                                <span class="df-pill df-pill--neutral">${t.defaultFeeTitle() != null ? t.defaultFeeTitle() : "Fee"} · <span class="b3c-num">${StaffFormsController.formatMoney(t.defaultFeeAmount())}</span></span>
                                            @else
                                                <span class="b3c-quiet">None</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num">v${t.versionNumber()}</td>
                                        <td>
                                            @if (t.active())
                                                <span class="df-pill df-pill--ok">Active</span>
                                            @else
                                                <span class="df-pill df-pill--neutral">Archived</span>
                                            @endif
                                        </td>
                                        @if (workspace.canManage())
                                            <td class="b3c-table-wide__actions">
                                                <div class="df-action-stack">
                                                    @if (workspace.canManageSchool(t.schoolId()))
                                                        <a class="app-button app-button--standard" href="/forms/templates/${t.id()}/edit">Edit</a>
                                                    @endif
                                                    @if (t.active())
                                                        <a class="app-button app-button--main" href="/forms/assignments/new?templateId=${t.id()}">Assign</a>
                                                    @endif
                                                </div>
                                            </td>
                                        @endif
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        </div>
    `
)
