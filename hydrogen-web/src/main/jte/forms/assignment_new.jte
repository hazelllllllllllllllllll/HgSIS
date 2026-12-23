@import java.util.List
@import org.hydrogen.domain.forms.DigitalFormModels.FeeCatalogOption
@import org.hydrogen.domain.forms.DigitalFormModels.FormTemplate
@import org.hydrogen.domain.forms.DigitalFormModels.FormsWorkspaceAccess
@import org.hydrogen.domain.forms.DigitalFormModels.SchoolOption
@import org.hydrogen.domain.forms.DigitalFormModels.SectionOption
@import org.hydrogen.domain.forms.DigitalFormModels.StudentGroupOption
@import org.hydrogen.web.forms.StaffFormsController
@import org.hydrogen.web.forms.StaffFormsController.StudentChoice
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param Long selectedSchoolId
@param FormsWorkspaceAccess workspace
@param List<FormTemplate> templates
@param FormTemplate preselectedTemplate = null
@param List<SectionOption> sections
@param List<StudentGroupOption> groups
@param List<FeeCatalogOption> feeOptions
@param List<String> gradeLevels
@param List<StudentChoice> students
@param String notice = null
@param String error = null
!{Long preTemplateId = preselectedTemplate != null ? preselectedTemplate.id() : null;
  String preTitle = preselectedTemplate != null ? preselectedTemplate.englishTitle() : "";
  Long preFeeId = preselectedTemplate != null ? preselectedTemplate.defaultFeeCatalogId() : null;}
@template.layout.b3c_shell(
    pageTitle = "New Form Assignment",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Digital Forms",
    heading = "Assign a Digital Form",
    stepper = @`<span class="b3c-list-meta">Target a school, grade, section, group, or student and push to portals</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/forms">Back to overview</a>`,
    pivots = @`
        @template.layout.pivot(label = "Overview", href = "/forms", current = false)
        @template.layout.pivot(label = "New Template", href = "/forms/templates/new", current = false)
        @template.layout.pivot(label = "New Assignment", href = "/forms/assignments/new", current = true)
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

            @if (templates.isEmpty())
                <section class="b3c-box">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Create a template first</h2>
                    </div>
                    <p class="b3c-box__empty">There are no active form templates available to assign yet. Create a reusable template first, then return here to push it to students and families.</p>
                    <div class="df-form-actions">
                        <a class="app-button app-button--main" href="/forms/templates/new">New template</a>
                    </div>
                </section>
            @else
                <form method="post" action="/forms/assignments" data-df-assignment-form="true">
                    @template.layout.csrf()

                    <section class="b3c-box" aria-labelledby="df-assign-basics-heading">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="df-assign-basics-heading">Form &amp; schedule</h2>
                            <span class="b3c-box__meta">Freezes the current template version on creation</span>
                        </div>
                        <div class="df-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="df-template-select">Reusable template</label>
                                <select class="app-field__select" id="df-template-select" name="templateId" required>
                                    <option value="">Choose an active template…</option>
                                    @for (var t : templates)
                                        <option value="${t.id()}"
                                                selected="${preTemplateId != null && preTemplateId.longValue() == t.id()}"
                                                data-default-title="${t.englishTitle()}"
                                                data-default-fee-id="${t.defaultFeeCatalogId() != null ? t.defaultFeeCatalogId().toString() : ""}">
                                            ${t.englishTitle()} (${StaffFormsController.categoryLabel(t.category())} · v${t.versionNumber()})
                                        </option>
                                    @endfor
                                </select>
                            </div>

                            <div class="app-field">
                                <label class="app-field__label" for="df-assignment-title">Assignment title</label>
                                <input class="app-field__input" id="df-assignment-title" type="text"
                                       name="title" maxlength="200" value="${preTitle}"
                                       placeholder="Defaults to template title if left blank">
                            </div>

                            <div class="app-field">
                                <label class="app-field__label" for="df-portal-targets">Portal visibility</label>
                                <select class="app-field__select" id="df-portal-targets" name="portalTargets">
                                    <option value="family" selected>Family Portal (guardians)</option>
                                    <option value="student">Student Portal</option>
                                    <option value="both">Family &amp; Student Portals</option>
                                </select>
                                <p class="df-hint">Age-18 / eligible student rules are enforced automatically at signing time.</p>
                            </div>

                            <div class="app-field">
                                <label class="app-field__label" for="df-due-on">Due date (optional)</label>
                                <input class="app-field__input b3c-num" id="df-due-on" type="date" name="dueOn">
                                <p class="df-hint">Unsigned forms past this date appear as Overdue in the completion tracker.</p>
                            </div>
                        </div>
                    </section>

                    <section class="b3c-box" aria-labelledby="df-assign-target-heading">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="df-assign-target-heading">Target audience</h2>
                            <span class="b3c-box__meta">Choose who receives this form</span>
                        </div>
                        <div class="df-form-grid">
                            <div class="app-field df-form-grid__full">
                                <label class="app-field__label" for="df-target-scope">Target scope</label>
                                <select class="app-field__select" id="df-target-scope" name="targetScope" required>
                                    <option value="school" selected>Entire school</option>
                                    <option value="grade">Grade level (school or district)</option>
                                    <option value="section">Class section roster</option>
                                    <option value="group">Saved student group (trip / club roster)</option>
                                    <option value="student">Individual student</option>
                                </select>
                            </div>

                            <div class="df-form-grid__full df-scope-box">
                                <div class="df-scope-panel" data-df-scope-panel="school,grade,group">
                                    <div class="app-field">
                                        <label class="app-field__label" for="df-target-school">School</label>
                                        <select class="app-field__select" id="df-target-school" name="targetSchoolId">
                                            @if (workspace.districtWideManage())
                                                <option value="">All schools (district-wide for grade/group)</option>
                                            @endif
                                            @for (var sc : schools)
                                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                                            @endfor
                                        </select>
                                    </div>
                                    <div class="app-field" data-df-scope-panel="grade" hidden>
                                        <label class="app-field__label" for="df-target-grade">Grade level</label>
                                        <select class="app-field__select" id="df-target-grade" name="targetGradeLevel">
                                            <option value="">Choose a grade level…</option>
                                            @for (var g : gradeLevels)
                                                <option value="${g}">Grade ${g}</option>
                                            @endfor
                                        </select>
                                    </div>
                                </div>

                                <div class="df-scope-panel" data-df-scope-panel="section" hidden>
                                    <div class="app-field df-form-grid__full">
                                        <label class="app-field__label" for="df-target-section">Active class section</label>
                                        <select class="app-field__select" id="df-target-section" name="targetSectionId">
                                            <option value="">Choose a section…</option>
                                            @for (var sec : sections)
                                                <option value="${sec.id()}">${sec.schoolName()} · ${sec.label()}</option>
                                            @endfor
                                        </select>
                                    </div>
                                </div>

                                <div class="df-scope-panel" data-df-scope-panel="group" hidden>
                                    <div class="app-field df-form-grid__full">
                                        <label class="app-field__label" for="df-target-group">Saved student group</label>
                                        <select class="app-field__select" id="df-target-group" name="targetGroupId">
                                            <option value="">Choose a student group…</option>
                                            @for (var grp : groups)
                                                <option value="${grp.id()}">${grp.name()} (${grp.memberCount()} students)</option>
                                            @endfor
                                        </select>
                                    </div>
                                </div>

                                <div class="df-scope-panel" data-df-scope-panel="student" hidden>
                                    <div class="app-field">
                                        <label class="app-field__label" for="df-target-student">Select student</label>
                                        <select class="app-field__select" id="df-target-student" name="targetStudentId" data-pii-blur="true">
                                            <option value="">Choose an active student…</option>
                                            @for (var st : students)
                                                <option value="${st.id()}">${st.displayName()}${st.sisId() != null && !st.sisId().isBlank() ? " · " + st.sisId() : ""}${st.gradeLevel() != null && !st.gradeLevel().isBlank() ? " · Gr " + st.gradeLevel() : ""}</option>
                                            @endfor
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="df-target-sis">Or enter Student ID</label>
                                        <input class="app-field__input b3c-num" id="df-target-sis" type="text"
                                               name="targetStudentSisId" maxlength="64" autocomplete="off"
                                               placeholder="Optional if selected on the left">
                                    </div>
                                </div>
                            </div>
                        </div>
                    </section>

                    <section class="b3c-box" aria-labelledby="df-assign-fee-heading">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="df-assign-fee-heading">Optional field-trip or activity fee link</h2>
                            <span class="b3c-box__meta">Idempotent fee assessment via Fees ledger</span>
                        </div>
                        <div class="df-fee-box">
                            <div class="app-field">
                                <label class="app-field__label" for="df-fee-catalog-id">Fee catalog item (optional)</label>
                                <select class="app-field__select" id="df-fee-catalog-id" name="feeCatalogId">
                                    <option value="">No fee attached</option>
                                    @for (var fee : feeOptions)
                                        <option value="${fee.id()}" selected="${preFeeId != null && preFeeId.longValue() == fee.id()}">${fee.title()} (${fee.itemCode()} · ${StaffFormsController.formatMoney(fee.defaultAmount())})</option>
                                    @endfor
                                </select>
                            </div>
                            <div>
                                <label class="app-check">
                                    <input type="checkbox" id="df-auto-assess-fee" name="autoAssessFee" value="true">
                                    <span>Auto-assess fee obligation idempotently when guardian signs</span>
                                </label>
                                <p class="df-hint">Tracker pills show only neutral Fee Paid / Fee Open status with zero waiver details.</p>
                            </div>
                        </div>

                        <div class="df-form-actions">
                            <label class="app-check">
                                <input type="checkbox" name="publishImmediately" value="true" checked>
                                <span>Publish immediately to portals</span>
                            </label>
                            <button type="submit" class="app-button app-button--main">Create assignment</button>
                            <a class="app-button app-button--standard" href="/forms">Cancel</a>
                        </div>
                    </section>
                </form>
            @endif
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/islands/forms_builder.js")}" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
