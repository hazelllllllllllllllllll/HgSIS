@import java.util.List
@import org.hydrogen.domain.cepi.CepiUicXmlBatchService.UicBatchRow
@import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiDashboardSnapshot
@import org.hydrogen.domain.cepi.CepiWorkbenchModels.UicQueueItemView
@import org.hydrogen.web.cepi.CepiWorkbenchController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param CepiDashboardSnapshot snapshot
@param List<UicQueueItemView> queue
@param List<UicBatchRow> uicBatches = null
@param String notice = null
@param String error = null

@template.layout.b3c_shell(
    pageTitle = "CEPI UIC Resolution",
    districtName = districtName,
    schoolName = CepiWorkbenchController.schoolContextLabel(snapshot),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "CEPI State Reporting",
    heading = "UIC Resolution Queue",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.cepi.pivots(activeTab = "uic")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/state-reporting/cepi/uic/export.csv">@template.layout.icon(name = "download")Download UIC Request CSV</a>
        @if (snapshot.canManage())
            <form method="post" action="/state-reporting/cepi/uic/xml-batch" class="cepi-inline-form" data-no-boost>
                @template.layout.csrf()
                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "description")Export Request-for-UIC XML</button>
            </form>
            <form method="post" action="/state-reporting/cepi/uic/scan" class="cepi-inline-form">
                @template.layout.csrf()
                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Scan Missing UICs</button>
            </form>
        @endif
    `,
    main = @`
    <div class="cepi-page">
        @if (notice != null && !notice.isBlank())
            <div class="cepi-banner cepi-banner--ok" role="status" data-toast>
                <div class="cepi-banner__body">
                    @template.layout.icon(name = "check")
                    <div>
                        <p class="cepi-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="cepi-banner cepi-banner--danger" role="alert">
                <div class="cepi-banner__body">
                    @template.layout.icon(name = "warning")
                    <div>
                        <p class="cepi-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <section class="cepi-callout" aria-labelledby="cepi-uic-workflow-title">
            <div class="cepi-callout__copy">
                <h2 class="cepi-callout__title" id="cepi-uic-workflow-title">@template.layout.icon(name = "badge")Michigan Unique Identification Code (UIC) Resolution</h2>
                <p class="cepi-callout__text">Scan active enrollments for students missing a 10-digit CEPI UIC, export an SY 2026-27 Request-for-UIC XML batch or CSV file for state lookup, and import the CEPI XML response or matched CSV to update student records atomically.</p>
            </div>
            <div class="cepi-callout__actions">
                @if (snapshot.canManage())
                    <form method="post" action="/state-reporting/cepi/uic/scan" class="cepi-inline-form">
                        @template.layout.csrf()
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "search")Scan Missing UICs</button>
                    </form>
                    <form method="post" action="/state-reporting/cepi/uic/xml-batch" class="cepi-inline-form" data-no-boost>
                        @template.layout.csrf()
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "download")Download Request-for-UIC XML</button>
                    </form>
                @endif
                <a class="app-button app-button--standard" href="/state-reporting/cepi/uic/export.csv">@template.layout.icon(name = "download")Download CEPI UIC Request CSV</a>
            </div>
        </section>

        @if (snapshot.canManage())
            <section class="b3c-box" aria-labelledby="cepi-uic-xml-import-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cepi-uic-xml-import-title">Import CEPI Request-for-UIC Response XML</h2>
                    <span class="b3c-box__meta">SY 2026-27 RequestForUICResponse · XXE-hardened parser</span>
                </div>
                <form method="post" action="/state-reporting/cepi/uic/xml-response" enctype="multipart/form-data" class="cepi-stack" data-no-boost>
                    @template.layout.csrf()
                    <div class="cepi-form-grid">
                        <label class="cepi-field">
                            <span class="cepi-field__label">Target Request-for-UIC Batch</span>
                            <select class="cepi-select" name="batchId">
                                <option value="">Most Recent Exported Batch</option>
                                @if (uicBatches != null)
                                    @for (UicBatchRow batch : uicBatches)
                                        <option value="${batch.id()}">${batch.batchKey()} · ${CepiWorkbenchController.formatStatusLabel(batch.status())} (${batch.requestCount()} requested)</option>
                                    @endfor
                                @endif
                            </select>
                            <span class="cepi-field__hint">Matches response rows against the selected batch ledger entry.</span>
                        </label>
                        <label class="cepi-field">
                            <span class="cepi-field__label">Upload CEPI Response XML File</span>
                            <input class="cepi-input" type="file" name="xmlFile" accept=".xml,application/xml,text/xml">
                            <span class="cepi-field__hint">Upload the XML response downloaded from Michigan CEPI MSDS.</span>
                        </label>
                        <label class="cepi-field cepi-form-grid--full">
                            <span class="cepi-field__label">Or Paste CEPI Response XML</span>
                            <textarea class="cepi-textarea" name="xmlText" rows="4" placeholder="<RequestForUICResponse>...</RequestForUICResponse>"></textarea>
                            <span class="cepi-field__hint">Exact 10-digit matches update student records atomically; duplicate or near-match conflicts are flagged for manual review.</span>
                        </label>
                    </div>
                    <div class="cepi-form-actions">
                        <span class="cepi-field__hint">Response payload SHA-256 digest and matched/conflict counts are recorded in the batch audit ledger.</span>
                        <div class="cepi-form-actions__group">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "upload_file")Import Response XML</button>
                        </div>
                    </div>
                </form>
            </section>

            <section class="b3c-box" aria-labelledby="cepi-uic-import-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cepi-uic-import-title">Import Matched UICs CSV</h2>
                    <span class="b3c-box__meta">Expected columns: local_id,uic (or sis_id,uic)</span>
                </div>
                <form method="post" action="/state-reporting/cepi/uic/import" enctype="multipart/form-data" class="cepi-stack" data-no-boost>
                    @template.layout.csrf()
                    <div class="cepi-form-grid">
                        <label class="cepi-field">
                            <span class="cepi-field__label">Upload Matched UIC CSV File</span>
                            <input class="cepi-input" type="file" name="csvFile" accept=".csv,text/csv">
                            <span class="cepi-field__hint">Upload the CSV file returned from CEPI UIC resolution.</span>
                        </label>
                        <label class="cepi-field">
                            <span class="cepi-field__label">Or Paste Matched CSV Rows</span>
                            <textarea class="cepi-textarea" name="csvText" rows="4" placeholder="local_id,uic&#10;ST-1001,1000000001"></textarea>
                            <span class="cepi-field__hint">If both file and text are supplied, the uploaded file takes precedence.</span>
                        </label>
                    </div>
                    <div class="cepi-form-actions">
                        <span class="cepi-field__hint">Valid 10-digit UICs update the student record and mark matching queue items resolved.</span>
                        <div class="cepi-form-actions__group">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "upload_file")Import Matched UICs</button>
                        </div>
                    </div>
                </form>
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="cepi-uic-batches-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="cepi-uic-batches-title">Request-for-UIC XML Batch History</h2>
                <span class="b3c-box__meta b3c-num">${uicBatches != null ? uicBatches.size() : 0} batches</span>
            </div>

            @if (uicBatches == null || uicBatches.isEmpty())
                <p class="b3c-box__empty">No Request-for-UIC XML batches exported yet for the current school year.</p>
            @else
                <div class="cepi-table-scroll">
                    <table class="b3c-table-wide cepi-table" data-no-row-select>
                        <caption class="b3c-sr-only">Request-for-UIC XML batch audit history</caption>
                        <thead>
                            <tr>
                                <th scope="col">Batch Key</th>
                                <th scope="col">District EEM</th>
                                <th scope="col">Status</th>
                                <th scope="col">Requested</th>
                                <th scope="col">Matched / Conflict / Error</th>
                                <th scope="col">Request SHA-256</th>
                                <th scope="col">Response SHA-256</th>
                                <th scope="col">Activity</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (UicBatchRow batch : uicBatches)
                                !{
                                    String stLower = batch.status() == null ? "" : batch.status().trim().toLowerCase(java.util.Locale.ROOT);
                                    String batchChip = switch (stLower) {
                                        case "imported" -> "b3c-chip--ok";
                                        case "exported" -> "b3c-chip--info";
                                        case "partial_conflict" -> "b3c-chip--warn";
                                        case "error" -> "b3c-chip--alert";
                                        default -> "";
                                    };
                                }
                                <tr>
                                    <th scope="row">
                                        <div class="cepi-cell-stack">
                                            <code class="cepi-code b3c-num">${batch.batchKey()}</code>
                                            @if (batch.notes() != null && !batch.notes().isBlank())
                                                <span class="cepi-cell-meta">${batch.notes()}</span>
                                            @endif
                                        </div>
                                    </th>
                                    <td class="b3c-num"><code class="cepi-code">${batch.districtEemCode()}</code></td>
                                    <td><span class="b3c-chip ${batchChip}">${CepiWorkbenchController.formatStatusLabel(batch.status())}</span></td>
                                    <td class="b3c-num">${batch.requestCount()}</td>
                                    <td class="b3c-num">${batch.matchedCount()} matched · ${batch.conflictCount()} conflict · ${batch.errorCount()} error</td>
                                    <td>
                                        <span class="cepi-sha" title="${batch.requestXmlSha256() != null ? batch.requestXmlSha256() : ""}">
                                            <span>${CepiWorkbenchController.shortSha256(batch.requestXmlSha256())}</span>
                                        </span>
                                    </td>
                                    <td>
                                        @if (batch.responseXmlSha256() != null && !batch.responseXmlSha256().isBlank())
                                            <span class="cepi-sha" title="${batch.responseXmlSha256()}">
                                                <span>${CepiWorkbenchController.shortSha256(batch.responseXmlSha256())}</span>
                                            </span>
                                        @else
                                            <span class="b3c-quiet">Awaiting response</span>
                                        @endif
                                    </td>
                                    <td class="b3c-num">${CepiWorkbenchController.formatTimestamp(batch.importedAt() != null ? batch.importedAt() : batch.exportedAt())}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <section class="b3c-box b3c-box--flush" aria-labelledby="cepi-uic-table-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="cepi-uic-table-title">UIC Queue Items</h2>
                <span class="b3c-box__meta b3c-num">${queue != null ? queue.size() : 0} records</span>
            </div>

            @if (queue == null || queue.isEmpty())
                <p class="b3c-box__empty">No students are currently queued for UIC resolution. Run Scan Missing UICs to detect active students without a state UIC.</p>
            @else
                <div class="cepi-table-scroll">
                    <table class="b3c-table-wide cepi-table" data-no-row-select>
                        <caption class="b3c-sr-only">UIC resolution queue</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Local ID</th>
                                <th scope="col">Birth Date</th>
                                <th scope="col">Grade &amp; School</th>
                                <th scope="col">Batch Key</th>
                                <th scope="col">Status</th>
                                <th scope="col">Matched UIC</th>
                                <th scope="col">Updated</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (UicQueueItemView item : queue)
                                !{
                                    String itemStatus = item.status() == null ? "" : item.status().trim().toLowerCase(java.util.Locale.ROOT);
                                    String chipClass = switch (itemStatus) {
                                        case "matched", "resolved" -> "b3c-chip--ok";
                                        case "exported" -> "b3c-chip--info";
                                        case "conflict", "error" -> "b3c-chip--alert";
                                        default -> "b3c-chip--warn";
                                    };
                                }
                                <tr>
                                    <th scope="row">
                                        <a class="cepi-link" href="/students/${item.studentId()}" data-pii-blur>${item.studentName()}</a>
                                    </th>
                                    <td><code class="cepi-code b3c-num" data-pii-blur>${item.localId() != null ? item.localId() : "—"}</code></td>
                                    <td class="b3c-num" data-pii-blur>${CepiWorkbenchController.formatDate(item.birthDate())}</td>
                                    <td>
                                        <div class="cepi-cell-stack">
                                            <span>${item.schoolName() != null && !item.schoolName().isBlank() ? item.schoolName() : "—"}</span>
                                            <span class="cepi-cell-meta">Grade ${item.gradeLevel() != null && !item.gradeLevel().isBlank() ? item.gradeLevel() : "—"}</span>
                                        </div>
                                    </td>
                                    <td>
                                        @if (item.requestBatchKey() != null && !item.requestBatchKey().isBlank())
                                            <code class="cepi-code b3c-num">${item.requestBatchKey()}</code>
                                        @else
                                            <span class="b3c-quiet">—</span>
                                        @endif
                                    </td>
                                    <td>
                                        <span class="b3c-chip ${chipClass}">${CepiWorkbenchController.formatStatusLabel(item.status())}</span>
                                    </td>
                                    <td>
                                        @if (item.matchedUic() != null && !item.matchedUic().isBlank())
                                            <code class="cepi-code b3c-num" data-pii-blur>${item.matchedUic()}</code>
                                        @else
                                            <span class="b3c-quiet">Pending</span>
                                        @endif
                                    </td>
                                    <td class="b3c-num">${CepiWorkbenchController.formatTimestamp(item.resolvedAt() != null ? item.resolvedAt() : item.createdAt())}</td>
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
