@import org.hydrogen.domain.cafeteria.CafeteriaModels.PortalMealBenefitsCard
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param PortalMealBenefitsCard card
@template.layout.b3c_shell(
    pageTitle = "Meal benefits",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Home",
    heading = "Meal benefits",
    stepper = @`<span class="b3c-list-meta">Family Portal · School year <b class="b3c-num">${card.schoolYearName()}</b></span>`,
    main = @`
        <link rel="stylesheet" href="/css/cafeteria.css">
        <div class="caf-page">
            <section class="b3c-box" aria-labelledby="portal-meal-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="portal-meal-title">Meal benefits</h2>
                    <span class="b3c-box__meta">${card.formTitle()}</span>
                </div>
                <dl class="caf-dl">
                    <dt>Application status</dt>
                    <dd>
                        @if (card.actionNeeded())
                            <span class="b3c-chip b3c-chip--warn">${card.statusLabel()}</span>
                        @else
                            <span class="b3c-chip">${card.statusLabel()}</span>
                        @endif
                    </dd>
                    @if (card.applicationNumber() != null)
                        <dt>Reference number</dt>
                        <dd class="b3c-num" data-pii-blur="true">${card.applicationNumber()}</dd>
                    @endif
                    @if (card.lastUpdatedOn() != null)
                        <dt>Updated on</dt>
                        <dd class="b3c-num">${card.lastUpdatedOn().toString()}</dd>
                    @endif
                </dl>
                <p class="b3c-quiet">Your determination letter is private and available only inside the downloadable PDF notice.</p>
                <div class="caf-form-actions">
                    @if (card.canDownloadNoticePdf())
                        <a class="app-button app-button--standard" href="/portal/cafeteria/students/${card.studentId()}/notice.pdf">Download decision notice (PDF)</a>
                    @endif
                </div>
            </section>
        </div>
    `
)
