@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.reportcards.ReportCardModels.RunRow
@import org.hydrogen.domain.standards.StandardsPhase2Models.BulkPrintJobSummary
@import org.hydrogen.domain.standards.StandardsPhase2Models.BulkPrintLanguagePacket
@import org.hydrogen.domain.standards.StandardsPhase2Models.BulkPrintLanguageSummary
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param List<RunRow> runs
@param long selectedRunId
@param BulkPrintJobSummary job = null
@param boolean canBulkPrint = true
@param boolean canConfigure = false
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Bulk report card print",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Report Cards",
    heading = "Report cards",
    stepper = @`<span class="b3c-list-meta">${schoolName} · Packets auto-purge after <b class="b3c-num">24 h</b></span>`,
    pivots = @`@template.reportcards.pivots(current = "bulk print", schoolId = selectedSchoolId, canBulkPrint = canBulkPrint, canConfigure = canConfigure)`,
    extraCss = "/css/students.css,/css/standards.css",
    main = @`
        <div class="std-page">
            @if (error != null && !error.isBlank())
                <div class="sbg-banner sbg-banner--danger" role="alert"><p class="sbg-banner__title">${error}</p></div>
            @elseif (job != null && job.failed())
                <div class="sbg-banner sbg-banner--danger" role="alert"><p class="sbg-banner__title">Bulk print job failed · rebuild packets below</p></div>
            @elseif (notice != null && !notice.isBlank())
                <div class="sbg-banner sbg-banner--ok" role="status"><p class="sbg-banner__title">${notice}</p></div>
            @elseif (job != null && job.hasBengaliQueue())
                <div class="sbg-banner sbg-banner--warn" role="status">
                    <div>
                        <p class="sbg-banner__title">${job.bengaliCount()} Bengali report cards print via the browser print queue</p>
                        <p class="sbg-banner__text">English and Spanish cards assemble into native duplex PDF packets. Print Bengali cards in one click so Bengali script shapes cleanly.</p>
                    </div>
                    <a class="app-button app-button--standard" href="/report-cards/bulk-print/${job.runId()}/print/bn">Open Bengali print queue</a>
                </div>
            @endif

            <form class="b3c-filter" method="get" action="/report-cards/bulk-print">
                <div class="app-field std-filter-field">
                    <label class="app-field__label" for="bp-school">School</label>
                    <select class="app-field__select" id="bp-school" name="schoolId">
                        @for (SchoolOption sc : schools)
                            <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                @if (!runs.isEmpty())
                    <div class="app-field std-filter-field">
                        <label class="app-field__label" for="bp-run-filter">Published run</label>
                        <select class="app-field__select" id="bp-run-filter" name="runId">
                            @for (RunRow r : runs)
                                <option value="${r.id()}" selected="${r.id() == selectedRunId}">#${r.id()} · ${r.periodCode()} · ${r.runLabel() != null && !r.runLabel().isBlank() ? r.runLabel() : "Report card"} (${r.studentCount()})</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <button type="submit" class="app-button app-button--standard">Open</button>
            </form>

            @if (job == null)
                <section class="b3c-box" aria-labelledby="bp-empty-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="bp-empty-title">Bulk print queue</h2></div>
                    <p class="b3c-box__empty">No published report card runs exist for this school yet. Publish a run on the publish tab first.</p>
                </section>
            @else
                <dl class="b3c-figures" aria-label="Run language breakdown">
                    <div>
                        <dt>Total cards</dt>
                        <dd class="b3c-num">${job.totalStudents()}</dd>
                    </div>
                    <div>
                        <dt>English (en)</dt>
                        <dd class="b3c-num">${job.englishCount()}</dd>
                    </div>
                    <div>
                        <dt>Spanish (es)</dt>
                        <dd class="b3c-num">${job.spanishCount()}</dd>
                    </div>
                    <div>
                        <dt>Arabic RTL (ar)</dt>
                        <dd class="b3c-num">${job.arabicCount()}</dd>
                    </div>
                    <div class="${job.bengaliCount() > 0 ? "sbg-fig--warn" : ""}">
                        <dt>Bengali queue (bn)</dt>
                        <dd class="b3c-num">${job.bengaliCount()}</dd>
                    </div>
                </dl>

                <div class="b3c-cols">
                    <div class="std-page">
                        <section class="b3c-box" aria-labelledby="bp-build-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="bp-build-title">Build print and mailing packet</h2>
                                <span class="b3c-box__meta">Run <span class="b3c-num">#${job.runId()}</span> · ${job.periodCode()}</span>
                            </div>
                            <form class="sbg-form-grid" method="post" action="/report-cards/bulk-print">
                                @template.layout.csrf()
                                <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                <input type="hidden" name="runId" value="${job.runId()}">
                                <div class="app-field">
                                    <label class="app-field__label" for="bp-sort">Sort and mailing order</label>
                                    <select class="app-field__select" id="bp-sort" name="sortOrder">
                                        <option value="homeroom">Homeroom to last name</option>
                                        <option value="grade">Grade to last name</option>
                                        <option value="zip">Guardian ZIP to last name</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="bp-lang">Language group</label>
                                    <select class="app-field__select" id="bp-lang" name="languageFilter">
                                        <option value="all">All PDF languages (en, es, ar fallback)</option>
                                        <option value="en">English (en)</option>
                                        <option value="es">Spanish (es)</option>
                                        <option value="ar">Arabic fallback PDF (ar)</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="bp-scope">Recipient scope</label>
                                    <select class="app-field__select" id="bp-scope" name="recipientScope">
                                        <option value="all">All students in run</option>
                                        <option value="unviewed_only">Families not yet viewed in Portal</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="bp-format">Output format</label>
                                    <select class="app-field__select" id="bp-format" name="outputFormat">
                                        <option value="merged_duplex_pdf">Merged duplex-safe PDF (copier ready)</option>
                                        <option value="zip_per_student">ZIP of per-student PDFs</option>
                                    </select>
                                </div>
                                <fieldset class="sbg-form-grid__full sbg-fieldset">
                                    <legend class="app-field__label">Print options</legend>
                                    <div class="std-check-group">
                                        <label class="app-check">
                                            <input class="app-check__input" type="checkbox" name="duplexPad" value="true" checked>
                                            <span>Pad odd-page cards with a blank trailing page (duplex privacy)</span>
                                        </label>
                                        <label class="app-check">
                                            <input class="app-check__input" type="checkbox" name="includeCoverSheets" value="true" checked>
                                            <span>Insert homeroom or ZIP cover sheets</span>
                                        </label>
                                        <label class="app-check">
                                            <input class="app-check__input" type="checkbox" name="includeDualEnglish" value="true">
                                            <span>Include dual English copy for non-English cards</span>
                                        </label>
                                    </div>
                                </fieldset>
                                <div class="std-form-actions">
                                    <button type="submit" class="app-button app-button--main">Build print packet</button>
                                </div>
                            </form>
                        </section>

                        <section class="b3c-box" aria-labelledby="bp-progress-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="bp-progress-title">Batch job progress</h2>
                                <span class="b3c-chip ${job.ready() ? "b3c-chip--ok" : (job.failed() ? "b3c-chip--alert" : "b3c-chip--info")}">${job.bulkPrintStatus()}</span>
                            </div>
                            <div class="sbg-job" role="status" aria-live="polite">
                                <progress class="sbg-progress" value="${job.processedStudents()}" max="${job.progressMax()}"></progress>
                                <p class="b3c-num">${job.processedStudents()} / ${job.totalStudents()} cards processed · Format: ${job.bulkPrintFormat() != null ? job.bulkPrintFormat() : "Not queued yet"}</p>
                            </div>
                        </section>

                        <section class="b3c-box b3c-box--flush" aria-labelledby="bp-packets-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="bp-packets-title">Ready print packets (24-hour store)</h2>
                                <span class="b3c-box__meta"><span class="b3c-num">${job.packets().size()}</span> active packet(s)</span>
                            </div>
                            @if (job.packets().isEmpty())
                                <p class="b3c-box__empty">No active packets yet. Build print packets above to assemble language-grouped PDFs or ZIP archives.</p>
                            @else
                                <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Ready print packets table">
                                    <table class="b3c-table-wide sbg-stack">
                                        <caption class="b3c-sr-only">Ready report card print packets</caption>
                                        <thead>
                                            <tr>
                                                <th scope="col">Packet</th>
                                                <th scope="col">Format</th>
                                                <th scope="col">Language</th>
                                                <th scope="col" class="b3c-table-wide__num">Size</th>
                                                <th scope="col">Expires (UTC)</th>
                                                <th scope="col" class="b3c-table-wide__actions">Download</th>
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for (BulkPrintLanguagePacket pkt : job.packets())
                                                <tr>
                                                    <td data-label="Packet" class="b3c-num">${pkt.fileName()}</td>
                                                    <td data-label="Format">
                                                        @if ("merged_duplex_pdf".equals(pkt.formatCode()))
                                                            <span class="b3c-chip b3c-chip--info">Duplex PDF</span>
                                                        @else
                                                            <span class="b3c-chip">Per-student ZIP</span>
                                                        @endif
                                                    </td>
                                                    <td data-label="Language"><span class="b3c-chip">${pkt.languageCode()} (${pkt.studentCount()})</span></td>
                                                    <td data-label="Size" class="b3c-table-wide__num b3c-num">${pkt.formattedSize()}</td>
                                                    <td data-label="Expires (UTC)" class="b3c-num">${pkt.expiresAtUtc() != null ? pkt.expiresAtUtc().toString() : "—"}</td>
                                                    <td data-label="Download" class="b3c-table-wide__actions">
                                                        @if (pkt.pdfDownloadable())
                                                            <a class="app-button app-button--text" href="/report-cards/bulk-print/${pkt.runId()}/packet/${pkt.languageCode()}.pdf">@template.layout.icon(name = "download")Download PDF</a>
                                                        @else
                                                            <a class="app-button app-button--text" href="/report-cards/bulk-print/packets/${pkt.packetId()}/download">@template.layout.icon(name = "download")Download ZIP</a>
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

                    <div class="std-page">
                        <section class="b3c-box b3c-box--flush" aria-labelledby="bp-lang-title">
                            <div class="b3c-box__head"><h2 class="b3c-box__title" id="bp-lang-title">Language and portal read summary</h2></div>
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Language summary table">
                                <table class="b3c-table-wide sbg-stack">
                                    <caption class="b3c-sr-only">Language and portal read summary</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Language</th>
                                            <th scope="col" class="b3c-table-wide__num">Cards</th>
                                            <th scope="col" class="b3c-table-wide__num">Viewed</th>
                                            <th scope="col">Output</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (BulkPrintLanguageSummary ls : job.languageSummaries())
                                            <tr>
                                                <td data-label="Language">${ls.label()}</td>
                                                <td data-label="Cards" class="b3c-table-wide__num b3c-num">${ls.totalCards()}</td>
                                                <td data-label="Viewed" class="b3c-table-wide__num b3c-num">${ls.portalViewedCount()}</td>
                                                <td data-label="Output">
                                                    @if (ls.nativePdf())
                                                        <span class="b3c-chip b3c-chip--ok">Native PDF</span>
                                                    @else
                                                        <span class="b3c-chip b3c-chip--warn">Browser print</span>
                                                    @endif
                                                </td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                            @if (job.hasBengaliQueue() || job.hasArabicQueue())
                                <div class="sbg-side-actions">
                                    @if (job.hasBengaliQueue())
                                        <a class="app-button app-button--standard" href="/report-cards/bulk-print/${job.runId()}/print/bn">@template.layout.icon(name = "description")Open Bengali print queue (${job.bengaliCount()})</a>
                                    @endif
                                    @if (job.hasArabicQueue())
                                        <a class="app-button app-button--standard" href="/report-cards/bulk-print/${job.runId()}/print/ar">@template.layout.icon(name = "description")Open Arabic RTL print queue (${job.arabicCount()})</a>
                                    @endif
                                </div>
                            @endif
                        </section>

                        <section class="b3c-box" aria-labelledby="bp-rules-title">
                            <div class="b3c-box__head"><h2 class="b3c-box__title" id="bp-rules-title">Duplex and retention rules</h2></div>
                            <p class="b3c-note">Odd-page report cards are padded with a blank trailing side when duplex padding is enabled so one student's record never prints on the back of another student's card.</p>
                            <p class="b3c-note">Packets are stored in the district database so multiple web nodes can serve downloads safely, and expire automatically after 24 hours.</p>
                        </section>
                    </div>
                </div>
            @endif
        </div>
    `
)
