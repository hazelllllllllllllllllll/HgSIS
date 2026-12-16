@import org.hydrogen.domain.assets.AssetModels
@import org.hydrogen.domain.assets.AssetModels.ParentPortalDevicesSummary
@param ParentPortalDevicesSummary summary
<%-- Read-only Parent and Student Portal devices card (FERPA Age-18 aware; never displays internal technician notes).
     Omits alarming "Agreement pending" chip when no devices are checked out. --%>
@if (summary != null && summary.moduleEnabled() && summary.allowed())
    @if (summary.assignedItems().isEmpty() && summary.assessments().isEmpty())
        <section class="b3c-box" aria-labelledby="portal-devices-title">
            <div class="pt-strip-bar">
                <div class="pt-strip-bar__info">
                    @template.layout.icon(name = "devices")
                    <h2 class="b3c-box__title" id="portal-devices-title">School devices &amp; equipment</h2>
                </div>
                <span class="b3c-quiet">No school devices checked out</span>
            </div>
        </section>
    @else
        <section class="b3c-box b3c-box--flush" aria-labelledby="portal-devices-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="portal-devices-title">@template.layout.icon(name = "devices")School devices &amp; equipment</h2>
                @if (!summary.assignedItems().isEmpty())
                    @if (summary.agreement() != null && ("signed_portal".equals(summary.agreement().aupStatus()) || "signed_paper".equals(summary.agreement().aupStatus())))
                        <span class="b3c-chip b3c-chip--ok">${summary.agreement().adpEnrolled() ? "Agreement signed · ADP enrolled" : "Agreement signed"}</span>
                    @else
                        <span class="b3c-chip b3c-chip--warn">Agreement pending</span>
                    @endif
                @endif
            </div>

            @if (!summary.assignedItems().isEmpty())
                <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Assigned devices">
                    <table class="b3c-table-wide pt-stack">
                        <caption class="b3c-sr-only">Assigned devices</caption>
                        <thead>
                            <tr>
                                <th scope="col">Equipment</th>
                                <th scope="col">Asset tag</th>
                                <th scope="col">Checked out</th>
                                <th scope="col">Due</th>
                                <th scope="col">Charger</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var item : summary.assignedItems())
                                <tr>
                                    <td data-label="Equipment">${AssetModels.categoryLabel(item.category())} · ${item.modelDisplay()}</td>
                                    <td class="b3c-num" data-label="Asset tag">${item.assetTag()}</td>
                                    <td class="b3c-num" data-label="Checked out">${item.checkedOutAt() != null ? item.checkedOutAt().toString().substring(0, 10) : "—"}</td>
                                    <td class="b3c-num" data-label="Due">${item.dueOn() != null ? item.dueOn().toString() : "End of year"}</td>
                                    <td data-label="Charger">${item.chargerIssued() ? "Issued" : "Not issued"}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif

            @if (!summary.assessments().isEmpty())
                <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Equipment assessments">
                    <table class="b3c-table-wide pt-stack">
                        <caption class="b3c-sr-only">Equipment assessments</caption>
                        <thead>
                            <tr>
                                <th scope="col">Asset tag</th>
                                <th scope="col">Reason</th>
                                <th scope="col">Coverage</th>
                                <th scope="col">Balance</th>
                                <th scope="col">Status</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var a : summary.assessments())
                                <tr>
                                    <td class="b3c-num" data-label="Asset tag">${a.assetTag()}</td>
                                    <td data-label="Reason">${AssetModels.damageCodeLabel(a.assessmentReason())}</td>
                                    <td data-label="Coverage">${AssetModels.coverageLabel(a.coverageType())}</td>
                                    <td class="b3c-table-wide__num b3c-num" data-label="Balance">${AssetModels.formatCents(a.billableAmountCents())}</td>
                                    <td data-label="Status"><span class="b3c-chip">${AssetModels.feeSyncLabel(a.feeSyncStatus())}</span></td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>
    @endif
@endif
