@import org.hydrogen.domain.assets.AssetModels
@import org.hydrogen.domain.assets.AssetModels.ParentPortalDevicesSummary
@param ParentPortalDevicesSummary summary
<%-- Read-only Parent and Student Portal card (FERPA Age-18 aware; never displays internal technician notes). --%>
@if (summary != null && summary.moduleEnabled() && summary.allowed())
    <section class="b3c-box b3c-box--flush" aria-labelledby="portal-devices-title">
        <div class="b3c-box__head">
            <h2 class="b3c-box__title" id="portal-devices-title">Devices and district equipment</h2>
            @if (summary.agreement() != null && ("signed_portal".equals(summary.agreement().aupStatus()) || "signed_paper".equals(summary.agreement().aupStatus())))
                <span class="b3c-chip b3c-chip--ok">${summary.agreement().adpEnrolled() ? "Agreement signed · ADP enrolled" : "Agreement signed"}</span>
            @else
                <span class="b3c-chip b3c-chip--warn">Agreement pending</span>
            @endif
        </div>

        @if (summary.assignedItems().isEmpty())
            <p class="b3c-box__empty">No district devices or equipment are currently checked out.</p>
        @else
            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Assigned devices">
                <table class="b3c-table-wide">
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
                                <td>${AssetModels.categoryLabel(item.category())} · ${item.modelDisplay()}</td>
                                <td class="b3c-num">${item.assetTag()}</td>
                                <td class="b3c-num">${item.checkedOutAt() != null ? item.checkedOutAt().toString().substring(0, 10) : "-"}</td>
                                <td class="b3c-num">${item.dueOn() != null ? item.dueOn().toString() : "End of year"}</td>
                                <td>${item.chargerIssued() ? "Issued" : "Not issued"}</td>
                            </tr>
                        @endfor
                    </tbody>
                </table>
            </div>
        @endif

        @if (!summary.assessments().isEmpty())
            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Equipment assessments">
                <table class="b3c-table-wide">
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
                                <td class="b3c-num">${a.assetTag()}</td>
                                <td>${AssetModels.damageCodeLabel(a.assessmentReason())}</td>
                                <td>${AssetModels.coverageLabel(a.coverageType())}</td>
                                <td class="b3c-table-wide__num b3c-num">${AssetModels.formatCents(a.billableAmountCents())}</td>
                                <td><span class="b3c-chip">${AssetModels.feeSyncLabel(a.feeSyncStatus())}</span></td>
                            </tr>
                        @endfor
                    </tbody>
                </table>
            </div>
        @endif
    </section>
@endif
