@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeePhase2Models.PortalChildBalance
@import org.hydrogen.domain.fees.FeePhase2Models.PortalFeesWorkspace
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalFeesWorkspace workspace
@param PortalChildBalance selectedChild
@param String lang
@param String error
@param PortalChromeModel portalChrome = null
!{
    boolean rtl = "ar".equals(lang);
    boolean isStudent = "STUDENT".equals(workspace.viewerRole());
    String portalLabel = isStudent ? "Student Portal" : "Family Portal";
    String bannerTitle = switch (lang) {
        case "es" -> "Solicitud confidencial de ajuste de cuotas";
        case "ar" -> "طلب سري لتعديل الرسوم المدرسية";
        case "bn" -> "গোপনীয় ফি সমন্বয়ের আবেদন";
        default -> "Confidential fee adjustment request";
    };
    String bannerText = switch (lang) {
        case "es" -> "Su informacion se cifra de inmediato y solo la revisa personal escolar autorizado. Maestros, entrenadores y cajeros no pueden ver su solicitud ni el motivo.";
        case "ar" -> "يتم تشفير معلوماتك فورًا ولا يراجعها إلا الموظفون المصرح لهم فقط. لا يمكن للمعلمين أو المدربين أو موظفي الصندوق رؤية طلبك أو السبب.";
        case "bn" -> "আপনার তথ্য তাৎক্ষণিকভাবে এনক্রিপ্ট করা হয় এবং শুধুমাত্র নির্ধারিত স্কুল কর্মকর্তারা তা পর্যালোচনা করেন। শিক্ষক, কোচ বা ক্যাশিয়ার আপনার আবেদন বা কারণ দেখতে পারবেন না।";
        default -> "Your information is encrypted and reviewed only by designated school staff. Teachers, coaches, and desk cashiers cannot view your request or reason.";
    };
    String submitLabel = switch (lang) {
        case "es" -> "Enviar solicitud confidencial";
        case "ar" -> "إرسال الطلب السري";
        case "bn" -> "গোপনীয় আবেদন জমা দিন";
        default -> "Submit confidential request";
    };
}
@template.layout.portal_shell(
    pageTitle = "Confidential fee adjustment request",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = portalLabel,
    studentViewer = isStudent,
    extraCss = "/css/fees.css",
    main = @`
        <div class="pt-context">
            <div class="pt-context__identity">
                <h1 class="pt-title">Confidential fee adjustment request</h1>
                <p class="pt-ids">Private encrypted request</p>
            </div>
            <a class="app-button app-button--text" href="/portal/fees">@template.layout.icon(name = "arrow_back")Back to Fees &amp; accounts</a>
        </div>

        <div class="fee-page fee-touch">
            <nav class="fee-subnav" aria-label="Language">
                <a class="app-button ${"en".equals(lang) ? "app-button--main" : "app-button--standard"}" href="/portal/fees/waiver-request?lang=en${selectedChild != null ? "&studentId=" + selectedChild.studentId() : ""}">English</a>
                <a class="app-button ${"es".equals(lang) ? "app-button--main" : "app-button--standard"}" href="/portal/fees/waiver-request?lang=es${selectedChild != null ? "&studentId=" + selectedChild.studentId() : ""}">Español</a>
                <a class="app-button ${"ar".equals(lang) ? "app-button--main" : "app-button--standard"}" href="/portal/fees/waiver-request?lang=ar${selectedChild != null ? "&studentId=" + selectedChild.studentId() : ""}">العربية</a>
                <a class="app-button ${"bn".equals(lang) ? "app-button--main" : "app-button--standard"}" href="/portal/fees/waiver-request?lang=bn${selectedChild != null ? "&studentId=" + selectedChild.studentId() : ""}">বাংলা</a>
            </nav>

            <div class="fee-banner fee-banner--teal" dir="${rtl ? "rtl" : null}">
                <div>
                    <p class="fee-banner__title">@template.layout.icon(name = "lock")${bannerTitle}</p>
                    <p class="fee-banner__text">${bannerText}</p>
                </div>
            </div>

            @if (error != null && !error.isBlank())
                <div class="fee-banner fee-banner--danger" role="alert"><p class="fee-banner__title">${error}</p></div>
            @endif

            <section class="b3c-box fee-waiver-sheet" dir="${rtl ? "rtl" : null}">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">${bannerTitle}</h2>
                </div>
                @if (selectedChild == null)
                    <p class="b3c-box__empty">No accessible student accounts are available for a confidential adjustment request.</p>
                @else
                    <form method="post" action="/portal/fees/waiver-request">
                        @template.layout.csrf()

                        @if (workspace.children().size() == 1)
                            <input type="hidden" name="studentId" value="${selectedChild.studentId()}">
                            <div class="app-field">
                                <span class="app-field__label">Student</span>
                                <p><strong data-pii-blur>${selectedChild.studentDisplayName()}</strong> · ${selectedChild.schoolName()}</p>
                            </div>
                        @else
                            <div class="app-field">
                                <label class="app-field__label" for="wvr-student">Student</label>
                                <select class="app-field__select" id="wvr-student" name="studentId" required data-pii-blur>
                                    @for (var c : workspace.children())
                                        <option value="${c.studentId()}" selected="${c.studentId() == selectedChild.studentId()}">
                                            ${c.studentDisplayName()} · ${c.schoolName()}
                                        </option>
                                    @endfor
                                </select>
                            </div>
                        @endif

                        <fieldset class="fee-fieldset">
                            <legend>Eligible fees included in this request</legend>
                            !{var eligibleObs = selectedChild.waiverEligibleObligations();}
                            @if (eligibleObs.isEmpty())
                                <p class="b3c-box__empty">No waiver-eligible open fees are currently on this account.</p>
                            @else
                                <div class="app-check-boxes">
                                    @for (var ob : eligibleObs)
                                        <label class="app-check">
                                            <input class="app-check__input" type="checkbox" name="obligationId" value="${ob.obligationId()}" checked>
                                            <span>${ob.description()} · <span class="b3c-num">${FeeModels.formatUsd(ob.remainingBalance())}</span></span>
                                        </label>
                                    @endfor
                                </div>
                            @endif
                        </fieldset>

                        <div class="app-field">
                            <label class="app-field__label" for="wvr-reason">Reason for request</label>
                            <textarea class="app-field__input app-field__input--multiline" id="wvr-reason"
                                      name="evidencePlaintext" rows="6" data-pii-blur required></textarea>
                            <p class="b3c-quiet">Encrypted immediately on submission</p>
                        </div>

                        <div class="fee-form-actions">
                            <a class="app-button app-button--text" href="/portal/fees">Cancel</a>
                            <button type="submit" class="app-button app-button--main">${submitLabel}</button>
                        </div>
                    </form>
                @endif
            </section>
        </div>
    `
)
