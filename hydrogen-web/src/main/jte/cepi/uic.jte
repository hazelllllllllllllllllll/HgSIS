@import java.util.List
@import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiDashboardSnapshot
@import org.hydrogen.domain.cepi.CepiWorkbenchModels.UicQueueItemView
@import org.hydrogen.web.cepi.CepiWorkbenchController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param CepiDashboardSnapshot snapshot
@param List<UicQueueItemView> queue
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
                <p class="cepi-callout__text">Scan active enrollments for students missing a 10-digit CEPI UIC, export a batch request CSV for state lookup, and upload or paste the matched UIC file to update student records in one step.</p>
            </div>
            <div class="cepi-callout__actions">
                @if (snapshot.canManage())
                    <form method="post" action="/state-reporting/cepi/uic/scan" class="cepi-inline-form">
                        @template.layout.csrf()
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "search")Scan Missing UICs</button>
                    </form>
                @endif
                <a class="app-button app-button--main" href="/state-reporting/cepi/uic/export.csv">@template.layout.icon(name = "download")Download CEPI UIC Request CSV</a>
            </div>
        </section>

        @if (snapshot.canManage())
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
                                    boolean isMatched = "matched".equalsIgnoreCase(item.status()) || "resolved".equalsIgnoreCase(item.status());
                                    String chipClass = isMatched ? "b3c-chip--ok" : "b3c-chip--warn";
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
