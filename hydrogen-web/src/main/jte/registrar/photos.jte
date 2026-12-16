@import java.util.List
@import org.hydrogen.domain.registrar.RegistrarDataOpsModels.PspaImportBatchRow
@import org.hydrogen.domain.registrar.RegistrarDataOpsModels.PspaImportResult
@import org.hydrogen.domain.registrar.RegistrarDataOpsModels.PspaMatchRow
@import org.hydrogen.web.registrar.RegistrarDataOpsController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param List<PspaImportBatchRow> batches
@param PspaImportResult lastResult = null
@param boolean lastDryRun = false
@param String notice = null
@param String error = null
!{
    int batchCount = batches != null ? batches.size() : 0;
}
@template.layout.b3c_shell(
    pageTitle = "Bulk Student Photos (PSPA)",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Registrar",
    heading = "Bulk Student Photos (Lifetouch PSPA)",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.registrar.pivots(activeTab = "photos")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/students">@template.layout.icon(name = "groups")Student Directory</a>
    `,
    main = @`
    <div class="rg-page">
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

        <section class="b3c-box" aria-labelledby="pspa-upload-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pspa-upload-title">@template.layout.icon(name = "photo_camera")Upload Lifetouch PSPA Portrait Archive (.zip)</h2>
                <span class="b3c-box__meta">Run a non-destructive dry-run preview or commit matched portraits to student profiles</span>
            </div>

            <form method="post" action="/registrar/photos/import" enctype="multipart/form-data" data-no-boost class="b3c-inline-grid">
                @template.layout.csrf()
                <div class="app-field b3c-inline-grid__full">
                    <label class="app-field__label" for="pspa-zip-file">PSPA ZIP Archive</label>
                    <input id="pspa-zip-file" class="app-field__input" type="file" name="file" accept=".zip,application/zip" required>
                </div>
                <div class="b3c-inline-grid__full b3c-actions-row">
                    <button type="submit" name="dryRun" value="true" class="app-button app-button--standard">@template.layout.icon(name = "fact_check")Preview Match (Dry Run)</button>
                    <button type="submit" name="dryRun" value="false" class="app-button app-button--main">@template.layout.icon(name = "upload_file")Import &amp; Update Portraits</button>
                </div>
            </form>

            <div class="b3c-banner b3c-banner--info">
                @template.layout.icon(name = "info")
                <div>
                    <strong>Supported PSPA Archive Formats:</strong>
                    Upload a standard Lifetouch PSPA ZIP containing a tab-delimited <code>index.txt</code> manifest alongside JPEG portraits, or a flat ZIP where images are named <code>&lt;LocalID&gt;.jpg</code> (matching student Local ID or State UIC). Dry-run mode validates every row without modifying student portraits.
                </div>
            </div>
        </section>

        @if (lastResult != null)
            <section class="b3c-box b3c-box--flush" aria-labelledby="pspa-results-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pspa-results-title">@template.layout.icon(name = "photo")${lastDryRun ? "Live Match Preview (Dry Run)" : "Photo Import Results"} · ${lastResult.fileName()}</h2>
                    <span class="b3c-box__meta b3c-num">
                        Total ${lastResult.totalRows()} · Matched ${lastResult.matchedRows()} · Imported ${lastResult.importedRows()} · Unmatched ${lastResult.unmatchedRows()}
                    </span>
                </div>

                @if (lastResult.previewRows() == null || lastResult.previewRows().isEmpty())
                    <p class="b3c-box__empty">No portrait rows were detected in the uploaded ZIP archive.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide" data-no-row-select>
                            <caption class="b3c-sr-only">PSPA portrait matching preview and import results</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Portrait File</th>
                                    <th scope="col">Archive ID</th>
                                    <th scope="col">Archive Student</th>
                                    <th scope="col">Matched Student</th>
                                    <th scope="col">Matched By</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Message</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (PspaMatchRow row : lastResult.previewRows())
                                    <tr>
                                        <th scope="row" class="b3c-num">${row.fileName()}</th>
                                        <td class="b3c-num" data-pii-blur>${row.rawId() != null && !row.rawId().isBlank() ? row.rawId() : "—"}</td>
                                        <td data-pii-blur>${row.studentLastName() != null && !row.studentLastName().isBlank() ? row.studentLastName() + ", " + (row.studentFirstName() != null ? row.studentFirstName() : "") : "—"}</td>
                                        <td data-pii-blur>
                                            @if (row.studentId() != null)
                                                <a href="/students/${row.studentId()}/record">${row.matchedStudentName()}</a>
                                                <span class="b3c-quiet b3c-num"> (${row.matchedLocalId() != null ? row.matchedLocalId() : "#" + row.studentId()})</span>
                                            @else
                                                <span class="b3c-quiet">Unmatched</span>
                                            @endif
                                        </td>
                                        <td>${row.matchedBy() != null && !row.matchedBy().isBlank() ? RegistrarDataOpsController.formatTableLabel(row.matchedBy()) : "—"}</td>
                                        <td><span class="b3c-chip ${RegistrarDataOpsController.statusChipClass(row.status())}">${RegistrarDataOpsController.statusLabel(row.status())}</span></td>
                                        <td>${row.message() != null && !row.message().isBlank() ? row.message() : "—"}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="pspa-batches-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pspa-batches-title">@template.layout.icon(name = "history")Recent Photo Import Batches</h2>
                <span class="b3c-box__meta b3c-num">${batchCount} ${batchCount == 1 ? "batch" : "batches"}</span>
            </div>
            @if (batches == null || batches.isEmpty())
                <p class="b3c-box__empty">No PSPA photo import batches recorded yet. Upload a Lifetouch ZIP archive above to get started.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide" data-no-row-select>
                        <caption class="b3c-sr-only">Recent PSPA photo import batches</caption>
                        <thead>
                            <tr>
                                <th scope="col">Archive File</th>
                                <th scope="col">Status</th>
                                <th scope="col" class="b3c-table-wide__num">Total</th>
                                <th scope="col" class="b3c-table-wide__num">Matched</th>
                                <th scope="col" class="b3c-table-wide__num">Imported</th>
                                <th scope="col" class="b3c-table-wide__num">Unmatched</th>
                                <th scope="col">Uploaded By</th>
                                <th scope="col">Timestamp</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (PspaImportBatchRow batch : batches)
                                <tr>
                                    <th scope="row">${batch.fileName()}</th>
                                    <td><span class="b3c-chip ${RegistrarDataOpsController.statusChipClass(batch.status())}">${RegistrarDataOpsController.statusLabel(batch.status())}</span></td>
                                    <td class="b3c-table-wide__num b3c-num">${batch.totalRows()}</td>
                                    <td class="b3c-table-wide__num b3c-num">${batch.matchedRows()}</td>
                                    <td class="b3c-table-wide__num b3c-num">${batch.importedRows()}</td>
                                    <td class="b3c-table-wide__num b3c-num">${batch.unmatchedRows()}</td>
                                    <td>${batch.uploadedByName() != null ? batch.uploadedByName() : "Staff"}</td>
                                    <td class="b3c-num">${RegistrarDataOpsController.formatTimestamp(batch.committedAt() != null ? batch.committedAt() : batch.createdAt())}</td>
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
