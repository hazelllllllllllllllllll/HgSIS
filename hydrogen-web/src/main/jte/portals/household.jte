@import org.hydrogen.domain.assets.AssetModels.ParentPortalDevicesSummary
@import org.hydrogen.domain.cafeteria.CafeteriaModels.PortalMealBenefitsCard
@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeeModels.PortalStudentFeeSummary
@import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView
@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param StudentPortalView view
@param PortalChromeModel portalChrome = null
@param PortalMealBenefitsCard mealBenefitsCard = null
@param PortalStudentFeeSummary feeStudentSummary = null
@param ParentPortalDevicesSummary portalAssetsSummary = null
@param boolean cafeteriaPosEnabled = false
@template.layout.portal_shell(
    pageTitle = (view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal") + " · Meals, Fees & Devices",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal",
    studentViewer = view.access().viewerRole() == ViewerRole.STUDENT,
    main = @`
        !{boolean isStudent = view.access().viewerRole() == ViewerRole.STUDENT;
          boolean hasMeals = mealBenefitsCard != null && mealBenefitsCard.moduleEnabled();
          boolean hasFees = feeStudentSummary != null && feeStudentSummary.moduleEnabled() && feeStudentSummary.allowed();
          boolean hasDevices = portalAssetsSummary != null && portalAssetsSummary.moduleEnabled() && portalAssetsSummary.allowed();}
        @template.portals.nav(
            studentId = view.studentId(),
            studentDisplayName = view.studentDisplayName(),
            gradeLevel = view.gradeLevel(),
            schoolName = view.schoolName(),
            sisId = view.sisId(),
            activeTab = "household",
            portalChrome = portalChrome
        )

        @if (!hasMeals && !hasFees && !hasDevices)
            <section class="b3c-box">
                <div class="pt-all-clear">
                    @template.layout.icon(name = "check_circle")
                    <div>
                        <h2>No household items on file</h2>
                        <p>School meal notices, fees, and checked-out district devices will appear here when active.</p>
                    </div>
                </div>
            </section>
        @endif

        @if (hasMeals)
            <section class="b3c-box" aria-labelledby="hh-meals-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="hh-meals-title">@template.layout.icon(name = "shopping_bag")School meals &amp; meal benefits</h2>
                    <span class="b3c-chip ${mealBenefitsCard.actionNeeded() ? "b3c-chip--warn" : ""}">${mealBenefitsCard.statusLabel()}</span>
                </div>
                <p class="b3c-note">School year <span class="b3c-num">${mealBenefitsCard.schoolYearName()}</span> · Meal benefit notices remain private and are available inside the downloadable PDF.</p>
                <div class="pt-card-actions">
                    <a class="app-button app-button--standard" href="/portal/cafeteria/students/${view.studentId()}">View meal benefits &amp; notices</a>
                    @if (mealBenefitsCard.canDownloadNoticePdf())
                        <a class="app-button app-button--text" href="/portal/cafeteria/students/${view.studentId()}/notice.pdf">@template.layout.icon(name = "download")Download decision notice (PDF)</a>
                    @endif
                </div>
                @if (cafeteriaPosEnabled && !isStudent)
                    <form method="post" action="/cafeteria/portal/prepay" class="pt-prepay-form">
                        @template.layout.csrf()
                        <input type="hidden" name="studentId" value="${view.studentId()}">
                        <div class="app-field">
                            <label class="app-field__label" for="pt-meal-prepay">Add lunch funds ($10, $25, or $50)</label>
                            <input id="pt-meal-prepay" class="app-field__input b3c-num" type="text" inputmode="decimal" name="amountDollars" value="25.00" required>
                        </div>
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "payments")Add funds</button>
                    </form>
                @endif
            </section>
        @endif

        @if (hasFees)
            !{boolean owesBalance = feeStudentSummary.currentBalance().signum() > 0;}
            <section class="b3c-box" aria-labelledby="hh-fees-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="hh-fees-title">@template.layout.icon(name = "payments")School fees &amp; payments</h2>
                    @if (owesBalance)
                        <span class="b3c-chip b3c-chip--warn b3c-num">${FeeModels.formatUsd(feeStudentSummary.currentBalance())} due</span>
                    @else
                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")$0.00 balance · All fees paid</span>
                    @endif
                </div>

                @if (owesBalance)
                    <p class="b3c-note">
                        <span class="b3c-num">${feeStudentSummary.openObligations().size()}</span> open ${feeStudentSummary.openObligations().size() == 1 ? "item" : "items"} totaling <strong class="b3c-num">${FeeModels.formatUsd(feeStudentSummary.currentBalance())}</strong>.
                    </p>
                @else
                    <p class="b3c-note">All school fees are paid ($0.00 balance).</p>
                @endif

                <div class="pt-card-actions">
                    @if (!isStudent)
                        @if (owesBalance)
                            <a class="app-button app-button--main" href="/portal/fees">@template.layout.icon(name = "payments")Pay online</a>
                            <a class="app-button app-button--text" href="/portal/fees/waiver-request?studentId=${view.studentId()}">Request confidential fee adjustment</a>
                        @else
                            <a class="app-button app-button--text" href="/portal/fees">View payment receipts</a>
                            <a class="app-button app-button--text" href="/portal/fees/waiver-request?studentId=${view.studentId()}">Fee adjustment requests</a>
                        @endif
                    @else
                        <a class="app-button app-button--standard" href="/portal/fees">View fee account &amp; receipts</a>
                    @endif
                </div>
            </section>
        @endif

        @if (hasDevices)
            @template.assets.portal_devices_card(summary = portalAssetsSummary)
        @endif
    `
)
