@import org.hydrogen.domain.cafeteria.CafeteriaModels.PortalMealBenefitsCard
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param PortalMealBenefitsCard card
@param PortalChromeModel portalChrome = null
@param String studentDisplayName = null
@param String gradeLevel = null
@param String sisId = null
@template.layout.portal_shell(
    pageTitle = "Family Portal · Meal benefits",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = "Family Portal",
    extraCss = "/css/cafeteria.css",
    main = @`
        @if (studentDisplayName != null && !studentDisplayName.isBlank())
            @template.portals.nav(
                studentId = card.studentId(),
                studentDisplayName = studentDisplayName,
                gradeLevel = gradeLevel,
                schoolName = schoolName,
                sisId = sisId,
                activeTab = "household",
                portalChrome = portalChrome
            )
        @else
            <div class="pt-context">
                <div class="pt-context__identity">
                    <h1 class="pt-title">Meal benefits</h1>
                    <p class="pt-ids">School year <b class="b3c-num">${card.schoolYearName()}</b></p>
                </div>
                <a class="app-button app-button--text" href="/portal/students/${card.studentId()}/household">@template.layout.icon(name = "arrow_back")Back to Meals, Fees &amp; Devices</a>
            </div>
        @endif

        <nav class="pt-subtabs" aria-label="Household sections">
            <a class="app-button app-button--standard" href="/portal/students/${card.studentId()}/household">
                @template.layout.icon(name = "payments")Meals, Fees &amp; Devices
            </a>
            <a class="app-button app-button--main" href="/portal/cafeteria/students/${card.studentId()}" aria-current="page">
                @template.layout.icon(name = "shopping_bag")Meal benefits
            </a>
        </nav>

        <section class="b3c-box" aria-labelledby="portal-meal-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="portal-meal-title">Meal benefits</h2>
                <span class="b3c-box__meta">${card.formTitle()} · <span class="b3c-num">${card.schoolYearName()}</span></span>
            </div>
            <dl class="pt-dl">
                <div>
                    <dt>Application status</dt>
                    <dd>
                        @if (card.actionNeeded())
                            <span class="b3c-chip b3c-chip--warn">${card.statusLabel()}</span>
                        @else
                            <span class="b3c-chip">${card.statusLabel()}</span>
                        @endif
                    </dd>
                </div>
                @if (card.applicationNumber() != null)
                    <div>
                        <dt>Reference number</dt>
                        <dd class="b3c-num" data-pii-blur>${card.applicationNumber()}</dd>
                    </div>
                @endif
                @if (card.lastUpdatedOn() != null)
                    <div>
                        <dt>Updated on</dt>
                        <dd class="b3c-num">${card.lastUpdatedOn().toString()}</dd>
                    </div>
                @endif
            </dl>
            <p class="b3c-quiet">Your determination letter is private and available only inside the downloadable PDF notice.</p>
            <div class="pt-card-actions">
                @if (card.canDownloadNoticePdf())
                    <a class="app-button app-button--main" href="/portal/cafeteria/students/${card.studentId()}/notice.pdf">@template.layout.icon(name = "download")Download decision notice (PDF)</a>
                @endif
                <a class="app-button app-button--standard" href="/portal/students/${card.studentId()}/household">Back to Meals, Fees &amp; Devices</a>
            </div>
        </section>
    `
)
