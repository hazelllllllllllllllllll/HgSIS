@import org.hydrogen.domain.assets.AssetAccessService.DeskAccess
@import org.hydrogen.domain.assets.AssetModels
@import org.hydrogen.domain.assets.AssetModels.ClearanceStudentDetailView
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess access
@param ClearanceStudentDetailView detail
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Assets · Clearance detail",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Assets",
    heading = "Equipment clearance",
    stepper = @`<span class="b3c-list-meta"><span data-pii-blur="true">${detail.studentName()}</span> · <span class="b3c-num" data-pii-blur="true">${detail.sisId()}</span> · <b>${detail.schoolName()}</b></span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/assets/withdrawals">Back to queue</a>
        <a class="app-button app-button--main" href="/assets/withdrawals/slip?student=${detail.studentId()}">Print clearance slip (PDF)</a>
    `,
    pivots = @`@template.assets.pivots(access = access, current = "withdrawals")`,
    extraCss = "/css/assets.css",
    main = @`
        <div class="ast-page">
            @if (notice != null && !notice.isBlank())
                <div class="ast-banner ast-banner--ok" role="status"><p class="ast-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="ast-banner ast-banner--danger" role="alert"><p class="ast-banner__title">${error}</p></div>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="ast-wd-items-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ast-wd-items-title">Unreturned items</h2>
                    <span class="b3c-box__meta">Estimated replacement <span class="b3c-num">${AssetModels.formatCents(detail.totalReplacementCents())}</span></span>
                </div>
                @if (detail.flaggedItems().isEmpty())
                    <p class="b3c-box__empty">All equipment for this student has been cleared.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Unreturned equipment">
                        <table class="b3c-table-wide ast-stack">
                            <caption class="b3c-sr-only">Unreturned equipment</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Asset tag</th>
                                    <th scope="col">Equipment</th>
                                    <th scope="col">Kind</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Est. value</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var item : detail.flaggedItems())
                                    <tr>
                                        <td data-label="Asset tag"><a class="b3c-num" href="/assets/items/${item.assetId()}">${item.assetTag()}</a></td>
                                        <td data-label="Equipment">${item.modelDisplay()}${item.chargerIssued() ? " · charger" : ""}</td>
                                        <td data-label="Kind">${AssetModels.assignmentKindLabel(item.assignmentKind())}</td>
                                        <td data-label="Status">
                                            <span class="b3c-chip ${"withdrawn_unreturned".equals(item.clearanceStatus()) ? "b3c-chip--alert" : "b3c-chip--warn"}">${item.clearanceStatus().replace('_', ' ')}</span>
                                        </td>
                                        <td data-label="Est. value" class="b3c-table-wide__num b3c-num">${AssetModels.formatCents(item.replacementCostCents())}</td>
                                        <td data-label="Actions" class="b3c-table-wide__actions">
                                            <form method="post" action="/assets/withdrawals/${detail.studentId()}/clear" class="ast-inline-form">
                                                @template.layout.csrf()
                                                <input type="hidden" name="assignmentId" value="${item.assignmentId()}">
                                                <button type="submit" class="app-button app-button--text">Mark cleared</button>
                                            </form>
                                            @if (access.canAssessDamage())
                                                <form method="post" action="/assets/withdrawals/${detail.studentId()}/mark-lost" class="ast-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="assignmentId" value="${item.assignmentId()}">
                                                    <button type="submit" class="app-button app-button--text">Mark lost</button>
                                                </form>
                                            @endif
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
