@import java.util.List
@import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView
@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@import org.hydrogen.web.forms.PortalFormsController.LanguageOption
@import org.hydrogen.web.forms.PortalFormsController.LocalizedUiStrings
@import org.hydrogen.web.forms.PortalFormsController.PortalFormRowView
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param StudentPortalView view
@param PortalChromeModel portalChrome = null
@param String activeLang = "en"
@param boolean isRtl = false
@param List<LanguageOption> languageOptions
@param LocalizedUiStrings ui
@param List<PortalFormRowView> forms
@param int pendingCount = 0
@param int overdueCount = 0
@param int signedCount = 0
@param int totalCount = 0
@param String householdHref
@param String notice = null
@param String error = null
@template.layout.portal_shell(
    pageTitle = (view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal") + " · Digital Forms",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal",
    studentViewer = view.access().viewerRole() == ViewerRole.STUDENT,
    extraCss = "/css/forms.css",
    main = @`
        !{boolean isStudent = view.access().viewerRole() == ViewerRole.STUDENT;}
        @template.portals.nav(
            studentId = view.studentId(),
            studentDisplayName = view.studentDisplayName(),
            gradeLevel = view.gradeLevel(),
            schoolName = view.schoolName(),
            sisId = view.sisId(),
            activeTab = "overview",
            portalChrome = portalChrome
        )

        <div class="df-page${isRtl ? " df-lang-panel--rtl" : ""}" dir="${isRtl ? "rtl" : "ltr"}" lang="${activeLang}">
            @if (notice != null && !notice.isBlank())
                <div class="b3c-banner b3c-banner--ok" role="status" data-toast>
                    @template.layout.icon(name = "check_circle")
                    <span>${notice}</span>
                </div>
            @endif

            @if (error != null && !error.isBlank())
                <div class="b3c-banner b3c-banner--danger" role="alert">
                    @template.layout.icon(name = "error")
                    <span>${error}</span>
                </div>
            @endif

            <section class="b3c-box" aria-labelledby="pt-forms-title">
                <div class="b3c-box__head">
                    <div>
                        <h2 class="b3c-box__title" id="pt-forms-title">@template.layout.icon(name = "assignment")${ui.formsHeading()}</h2>
                        <p class="b3c-quiet">
                            @if (isStudent && view.access().adultStudent())
                                Adult student signing rights are active under FERPA. Signed forms are archived with a verification PDF.
                            @elseif (isStudent)
                                Review forms assigned for your student signature and download signed certificates.
                            @else
                                Review permission slips, handbooks, and annual acknowledgments, sign electronically, and download archived PDFs.
                            @endif
                        </p>
                    </div>
                    <nav class="df-lang-tabs" role="tablist" aria-label="Form display language">
                        @for (LanguageOption langOpt : languageOptions)
                            <a class="df-lang-tab"
                               role="tab"
                               href="${langOpt.href()}"
                               lang="${langOpt.code()}"
                               dir="${langOpt.rtl() ? "rtl" : "ltr"}"
                               aria-selected="${langOpt.selected() ? "true" : "false"}"
                               aria-current="${langOpt.selected() ? "page" : null}">${langOpt.label()}</a>
                        @endfor
                    </nav>
                </div>

                <dl class="b3c-figures" aria-label="Digital forms summary">
                    <div class="${pendingCount > 0 ? "df-fig--warn" : "df-fig--neutral"}">
                        <dt>Pending</dt>
                        <dd class="b3c-num">${pendingCount}</dd>
                    </div>
                    <div class="${overdueCount > 0 ? "df-fig--danger" : "df-fig--neutral"}">
                        <dt>Overdue</dt>
                        <dd class="b3c-num">${overdueCount}</dd>
                    </div>
                    <div class="${signedCount > 0 ? "df-fig--ok" : "df-fig--neutral"}">
                        <dt>Signed</dt>
                        <dd class="b3c-num">${signedCount}</dd>
                    </div>
                    <div class="df-fig--accent">
                        <dt>Total forms</dt>
                        <dd class="b3c-num">${totalCount}</dd>
                    </div>
                </dl>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="pt-forms-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pt-forms-table-title">Assigned forms &amp; signed records</h2>
                    <span class="b3c-box__meta b3c-num">${totalCount} ${totalCount == 1 ? "form" : "forms"}</span>
                </div>

                @if (forms.isEmpty())
                    <div class="df-empty-box">
                        <p class="b3c-note">No digital forms or permission slips are currently assigned for this student.</p>
                    </div>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide pt-stack">
                            <caption class="b3c-sr-only">Assigned digital forms and signed records</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Form</th>
                                    <th scope="col">Category</th>
                                    <th scope="col">Due date</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Linked fee</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (PortalFormRowView form : forms)
                                    <tr class="${"overdue".equals(form.statusCode()) ? "df-row--overdue" : (form.alreadySigned() ? "df-row--signed" : "")}">
                                        <td data-label="Form">
                                            <strong>${form.title()}</strong>
                                            @if (form.alreadySigned() && !form.signedAtLabel().isBlank())
                                                <div class="df-hint">
                                                    Signed <span class="b3c-num">${form.signedAtLabel()}</span>
                                                    @if (!form.signedName().isBlank())
                                                        by <span data-pii-blur>${form.signedName()}</span>
                                                    @endif
                                                </div>
                                            @endif
                                        </td>
                                        <td data-label="Category">
                                            <span class="df-pill df-pill--neutral">${form.categoryLabel()}</span>
                                        </td>
                                        <td data-label="Due date" class="b3c-num">${form.dueOnLabel()}</td>
                                        <td data-label="Status">
                                            <span class="${form.statusPillClass()}">${form.statusLabel()}</span>
                                        </td>
                                        <td data-label="Linked fee">
                                            @if (form.feeAttached())
                                                <div class="df-action-stack">
                                                    @if (!form.feeStatusLabel().isBlank())
                                                        <span class="${form.feePillClass()}">${form.feeStatusLabel()}</span>
                                                    @endif
                                                    @if (!form.feeAmountLabel().isBlank())
                                                        <span class="b3c-num">${form.feeAmountLabel()}</span>
                                                    @endif
                                                    <a class="app-button app-button--text" href="${householdHref}">Fees</a>
                                                </div>
                                            @else
                                                <span class="b3c-quiet">None</span>
                                            @endif
                                        </td>
                                        <td data-label="Actions" class="b3c-table-wide__actions">
                                            <div class="df-action-stack">
                                                @if (form.canSign())
                                                    <a class="app-button app-button--main" href="${form.openHref()}">@template.layout.icon(name = "edit")Review &amp; sign</a>
                                                @else
                                                    <a class="app-button app-button--standard" href="${form.openHref()}">@template.layout.icon(name = "description")View details</a>
                                                @endif
                                                @if (form.pdfHref() != null)
                                                    <a class="app-button app-button--standard" href="${form.pdfHref()}">@template.layout.icon(name = "download")Signed PDF</a>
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
        </div>
    `
)
