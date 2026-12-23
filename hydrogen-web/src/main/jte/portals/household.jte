@import org.hydrogen.domain.assets.AssetModels.ParentPortalDevicesSummary
@import org.hydrogen.domain.cafeteria.CafeteriaModels.PortalMealBenefitsCard
@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeeModels.PortalStudentFeeSummary
@import org.hydrogen.domain.lockers.LockerParkingModels.PortalLockerParkingSummary
@import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView
@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@import org.hydrogen.domain.registrar.RegistrarDataOpsModels.ResidencyChangeRequestRow
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param StudentPortalView view
@param PortalChromeModel portalChrome = null
@param PortalMealBenefitsCard mealBenefitsCard = null
@param PortalStudentFeeSummary feeStudentSummary = null
@param ParentPortalDevicesSummary portalAssetsSummary = null
@param PortalLockerParkingSummary portalLockerParkingSummary = null
@param boolean cafeteriaPosEnabled = false
@param java.util.List<ResidencyChangeRequestRow> residencyRequests = java.util.List.of()
@param boolean residencyEnabled = false
@param String notice = null
@param String error = null
@template.layout.portal_shell(
    pageTitle = (view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal") + " · Household, Meals, Fees & Devices",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal",
    studentViewer = view.access().viewerRole() == ViewerRole.STUDENT,
    main = @`
        !{boolean isStudent = view.access().viewerRole() == ViewerRole.STUDENT;
          boolean canSubmitResidency = residencyEnabled && (!isStudent || view.access().adultStudent());
          boolean hasMeals = mealBenefitsCard != null && mealBenefitsCard.moduleEnabled();
          boolean hasFees = feeStudentSummary != null && feeStudentSummary.moduleEnabled() && feeStudentSummary.allowed();
          boolean hasDevices = portalAssetsSummary != null && portalAssetsSummary.moduleEnabled() && portalAssetsSummary.allowed();
          boolean hasLockerParking = portalLockerParkingSummary != null && portalLockerParkingSummary.hasContent();
          boolean hasResidencySection = canSubmitResidency || (residencyRequests != null && !residencyRequests.isEmpty());}
        @template.portals.nav(
            studentId = view.studentId(),
            studentDisplayName = view.studentDisplayName(),
            gradeLevel = view.gradeLevel(),
            schoolName = view.schoolName(),
            sisId = view.sisId(),
            activeTab = "household",
            portalChrome = portalChrome
        )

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

        @if (!hasMeals && !hasFees && !hasDevices && !hasLockerParking && !hasResidencySection)
            <section class="b3c-box">
                <div class="pt-all-clear">
                    @template.layout.icon(name = "check_circle")
                    <div>
                        <h2>No household items on file</h2>
                        <p>School meal notices, fees, checked-out district devices, and address updates will appear here when active.</p>
                    </div>
                </div>
            </section>
        @endif

        @if (hasResidencySection)
            <section class="b3c-box" aria-labelledby="hh-residency-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="hh-residency-title">@template.layout.icon(name = "route")Home Address &amp; Residency Update</h2>
                    <span class="b3c-box__meta">Reviewed by the district registrar before household records are updated</span>
                </div>
                <p class="b3c-note">Moving or correcting your residential address? Submit the updated street address below for registrar verification and bus routing review.</p>

                @if (canSubmitResidency)
                    <form method="post" action="/portal/students/${view.studentId()}/residency-request" class="b3c-inline-grid">
                        @template.layout.csrf()
                        <div class="app-field b3c-inline-grid__full">
                            <label class="app-field__label" for="pt-res-street1">Street address</label>
                            <input id="pt-res-street1" class="app-field__input" type="text" name="streetLine1" maxlength="200" required placeholder="e.g., 425 Maple Grove Dr" autocomplete="street-address">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pt-res-street2">Apt, suite, or unit (optional)</label>
                            <input id="pt-res-street2" class="app-field__input" type="text" name="streetLine2" maxlength="100" placeholder="e.g., Apt 2B">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pt-res-city">City</label>
                            <input id="pt-res-city" class="app-field__input" type="text" name="city" maxlength="100" required placeholder="e.g., Ann Arbor">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pt-res-state">State</label>
                            <input id="pt-res-state" class="app-field__input" type="text" name="stateCode" maxlength="2" value="MI" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pt-res-zip">ZIP code</label>
                            <input id="pt-res-zip" class="app-field__input b3c-num" type="text" name="postalCode" maxlength="10" required placeholder="e.g., 48104" autocomplete="postal-code">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pt-res-date">Effective / move-in date</label>
                            <input id="pt-res-date" class="app-field__input b3c-num" type="date" name="effectiveDate">
                        </div>
                        <div class="app-field b3c-inline-grid__full">
                            <label class="app-field__label" for="pt-res-note">Notes for registrar (optional)</label>
                            <input id="pt-res-note" class="app-field__input" type="text" name="note" maxlength="500" placeholder="e.g., New lease effective this week; applies to all children at home">
                        </div>
                        <div class="b3c-inline-grid__full pt-card-actions">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "send")Submit Address Change Request</button>
                        </div>
                    </form>
                @endif

                @if (residencyRequests != null && !residencyRequests.isEmpty())
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide pt-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Recent home address and residency change requests</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Proposed Address</th>
                                    <th scope="col">Effective Date</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Registrar Note</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (ResidencyChangeRequestRow req : residencyRequests)
                                    !{String reqStatus = req.status() == null ? "pending" : req.status().trim().toLowerCase(java.util.Locale.ROOT);
                                      String reqChip = "approved".equals(reqStatus) ? "b3c-chip--ok"
                                              : ("denied".equals(reqStatus) ? "b3c-chip--alert" : "b3c-chip--warn");
                                      String reqLabel = "approved".equals(reqStatus) ? "Approved"
                                              : ("denied".equals(reqStatus) ? "Denied" : "Pending Review");
                                      var prop = req.proposedAddress();
                                      String propFormatted = prop == null ? "—"
                                              : prop.streetLine1()
                                                  + (prop.streetLine2() != null && !prop.streetLine2().isBlank() ? ", " + prop.streetLine2() : "")
                                                  + ", " + prop.city() + ", " + prop.stateCode() + " " + prop.postalCode();}
                                    <tr>
                                        <td data-label="Proposed Address" data-pii-blur>${propFormatted}</td>
                                        <td data-label="Effective Date" class="b3c-num">${req.effectiveDate() != null ? req.effectiveDate().toString() : "Immediate"}</td>
                                        <td data-label="Status"><span class="b3c-chip ${reqChip}">${reqLabel}</span></td>
                                        <td data-label="Registrar Note">${req.reviewNote() != null && !req.reviewNote().isBlank() ? req.reviewNote() : "Awaiting registrar verification"}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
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

        @if (hasLockerParking)
            @template.parking.portal_locker_parking_card(summary = portalLockerParkingSummary)
        @endif
    `
)
