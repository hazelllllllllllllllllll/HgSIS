@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.PescExportHistoryRow
@import org.hydrogen.web.registrar.PescTranscriptExportController
@import org.hydrogen.web.registrar.PescTranscriptExportController.StudentExportOption
@import org.hydrogen.web.registrar.PescTranscriptExportController.TransferRequestOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param List<StudentExportOption> studentOptions
@param StudentExportOption selectedStudent = null
@param List<TransferRequestOption> transferRequests = null
@param List<PescExportHistoryRow> recentExports
@param Long studentIdFilter = null
@param Map<String, String> ferpaExceptionCodes
@param String defaultFerpaExceptionCode = "transfer_enrollment"
@param int totalExports = 0
@param long parchmentCount = 0L
@param long xmlOnlyCount = 0L
@param long ferpaLoggedCount = 0L
@param String notice = null
@param String error = null
!{
    List<StudentExportOption> safeStudents = studentOptions == null ? List.of() : studentOptions;
    List<TransferRequestOption> safeTransfers = transferRequests == null ? List.of() : transferRequests;
    List<PescExportHistoryRow> safeExports = recentExports == null ? List.of() : recentExports;
    String effectiveDefaultException = (defaultFerpaExceptionCode == null || defaultFerpaExceptionCode.isBlank())
            ? "transfer_enrollment"
            : defaultFerpaExceptionCode;
}
@template.layout.b3c_shell(
    pageTitle = "PESC eTranscript & Parchment Export",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Registrar Operations",
    heading = "PESC eTranscripts",
    extraCss = extraCss,
    stepper = @`<span class="b3c-list-meta">PESC High School XML <b>v1.6.0</b> · Parchment Bundle · FERPA 34 CFR § 99.32</span>`,
    pivots = @`@template.registrar.pivots(activeTab = "etranscripts")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/registrar/records-requests">@template.layout.icon(name = "sync_alt")Records Transfers</a>
    `,
    main = @`
    <div class="pe-page">
        @if (notice != null && !notice.isBlank())
            <div class="pe-banner pe-banner--ok" role="status" data-toast>
                <div class="pe-banner__body">
                    @template.layout.icon(name = "check_circle")
                    <div>
                        <p class="pe-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="pe-banner pe-banner--danger" role="alert">
                <div class="pe-banner__body">
                    @template.layout.icon(name = "error")
                    <div>
                        <p class="pe-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <div class="pe-callout" role="note">
            <div class="pe-callout__copy">
                @template.layout.icon(name = "policy")
                <div>
                    <p class="pe-callout__title">Automatic FERPA 34 CFR § 99.32 Disclosure Logging &amp; Missing-Child Hold Enforcement</p>
                    <p class="pe-callout__text">Every PESC XML v1.6.0 document and Parchment ZIP bundle atomically records an immutable FERPA disclosure entry with a 34 CFR § 99.33 redisclosure notice. Exports for students with an active MCL 380.1134 missing-child hold are blocked automatically.</p>
                </div>
            </div>
        </div>

        <dl class="b3c-figures" aria-label="eTranscript export summary metrics">
            <div class="pe-fig--accent">
                <dt>Recent Exports</dt>
                <dd class="b3c-num">${totalExports} <small>Shown in ledger (up to 50)</small></dd>
            </div>
            <div class="pe-fig--indigo">
                <dt>Parchment Bundles</dt>
                <dd class="b3c-num">${parchmentCount} <small>ZIP (XML + Official PDF + manifest)</small></dd>
            </div>
            <div class="pe-fig--neutral">
                <dt>PESC XML v1.6.0</dt>
                <dd class="b3c-num">${xmlOnlyCount} <small>Standalone academic record XML</small></dd>
            </div>
            <div class="pe-fig--ok">
                <dt>FERPA Logged</dt>
                <dd class="b3c-num">${ferpaLoggedCount} <small>Linked to 34 CFR § 99.32 records</small></dd>
            </div>
        </dl>

        <section class="b3c-box" id="pesc-export-builder" aria-labelledby="pe-builder-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pe-builder-title">@template.layout.icon(name = "send")Generate PESC eTranscript or Parchment Bundle</h2>
                <span class="b3c-box__meta">Home-school scoped · UTF-8 PESC v1.6.0 + SHA-256 manifest</span>
            </div>

            <div class="pe-stack">
                <form method="get" action="/registrar/etranscripts" class="pe-form-grid" aria-label="Select student for eTranscript export">
                    <div class="pe-field" data-student-picker data-picker-placeholder="Search by student name or SIS ID">
                        <label class="pe-field__label" for="pe-student-select">Student</label>
                        <select class="pe-select" id="pe-student-select" name="studentId" required data-pii-blur>
                            <option value="">Choose an in-scope student</option>
                            @for (StudentExportOption st : safeStudents)
                                <option value="${st.studentId()}" selected="${studentIdFilter != null && studentIdFilter.longValue() == st.studentId()}">${st.displayName()} · ${st.sisId()}@if (!st.gradeLevel().isEmpty()) · Gr ${st.gradeLevel()}@endif · ${st.schoolName()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="pe-field">
                        <span class="pe-field__label">Selection Actions</span>
                        <div class="pe-form-actions__group">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "school")Load Student</button>
                            @if (selectedStudent != null)
                                <a class="app-button app-button--standard" href="/registrar/etranscripts">Clear Selection</a>
                            @endif
                        </div>
                    </div>
                </form>

                @if (selectedStudent != null)
                    <div class="pe-student-strip" aria-label="Selected student summary">
                        <div class="pe-student-strip__identity">
                            <p class="pe-student-strip__name"><span data-pii-blur>${selectedStudent.displayName()}</span></p>
                            <div class="pe-student-strip__meta">
                                <span>SIS ID: <strong class="b3c-num" data-pii-blur>${selectedStudent.sisId()}</strong></span>
                                @if (!selectedStudent.gradeLevel().isEmpty())
                                    <span>Grade <strong class="b3c-num">${selectedStudent.gradeLevel()}</strong></span>
                                @endif
                                <span>${selectedStudent.schoolName()}</span>
                                <span>${PescTranscriptExportController.studentStatusLabel(selectedStudent.status())}</span>
                            </div>
                        </div>
                        <div class="pe-student-strip__actions">
                            <a class="app-button app-button--standard" href="/students/${selectedStudent.studentId()}/transcript">@template.layout.icon(name = "description")View Transcript</a>
                            <a class="app-button app-button--standard" href="/students/${selectedStudent.studentId()}/guardians#ferpa-disclosures-title">@template.layout.icon(name = "policy")FERPA Disclosures</a>
                        </div>
                    </div>

                    <form method="post" action="/students/${selectedStudent.studentId()}/transcript/pesc.xml" class="pe-stack" autocomplete="off">
                        @template.layout.csrf()
                        <div class="pe-form-grid pe-form-grid--3">
                            <label class="pe-field">
                                <span class="pe-field__label">Recipient Contact or Desk</span>
                                <input class="pe-input" type="text" name="recipientName" required maxlength="240" placeholder="e.g. Undergraduate Admissions">
                            </label>
                            <label class="pe-field">
                                <span class="pe-field__label">Recipient Organization (optional)</span>
                                <input class="pe-input" type="text" name="recipientOrganization" maxlength="240" placeholder="e.g. Michigan State University">
                            </label>
                            <label class="pe-field">
                                <span class="pe-field__label">Recipient CEEB / ACT Code (optional)</span>
                                <input class="pe-input b3c-num" type="text" name="recipientCeebCode" maxlength="16" placeholder="e.g. 1465">
                            </label>
                            <label class="pe-field pe-form-grid__full">
                                <span class="pe-field__label">FERPA Legal Basis (34 CFR § 99.30 / § 99.31)</span>
                                <select class="pe-select" name="ferpaExceptionCode" required>
                                    @for (Map.Entry<String, String> entry : ferpaExceptionCodes.entrySet())
                                        <option value="${entry.getKey()}" selected="${entry.getKey().equalsIgnoreCase(effectiveDefaultException)}">${entry.getValue()}</option>
                                    @endfor
                                </select>
                            </label>
                            <label class="pe-field pe-form-grid__full">
                                <span class="pe-field__label">Link Records Transfer Request (optional)</span>
                                <select class="pe-select" name="recordsTransferRequestId">
                                    <option value="">None (standalone eTranscript export)</option>
                                    @for (TransferRequestOption tr : safeTransfers)
                                        <option value="${tr.id()}">#${tr.id()} · ${tr.direction()} · ${tr.partnerDistrictName()} (${tr.status()}@if (tr.requestedDate() != null), ${tr.requestedDate().toString()}@endif)</option>
                                    @endfor
                                </select>
                            </label>
                        </div>

                        <div class="pe-check-box">
                            <label class="pe-field">
                                <span class="pe-field__label">Parchment ZIP Official PDF Option</span>
                                <select class="pe-select" name="includeOfficialPdf">
                                    <option value="true" selected>Include Official Signed Transcript PDF (recommended)</option>
                                    <option value="false">PESC XML v1.6.0 and SHA-256 manifest.json only (omit Official PDF)</option>
                                </select>
                            </label>
                            <p class="pe-field__hint">Parchment ZIP bundles contain the PESC XML v1.6.0 file, optional Official PDF, and a SHA-256 manifest.json verified on receipt. Standalone PESC XML downloads always return XML only.</p>
                        </div>

                        <div class="pe-form-actions">
                            <span class="pe-field__hint">Download returns an attachment with strict no-store headers and X-FERPA-Disclosure-Log-Id.</span>
                            <div class="pe-form-actions__group">
                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "description")Download PESC v1.6.0 XML</button>
                                <button type="submit" class="app-button app-button--main" formaction="/students/${selectedStudent.studentId()}/transcript/parchment.zip">@template.layout.icon(name = "download")Download Parchment Bundle (ZIP)</button>
                            </div>
                        </div>
                    </form>
                @else
                    <div class="pe-spec-grid">
                        <div class="pe-spec-card">
                            <h3 class="pe-spec-card__title">@template.layout.icon(name = "description")PESC High School Transcript XML v1.6.0</h3>
                            <p class="pe-spec-card__text">Deterministic UTF-8 XML conforming to urn:org:pesc:message:HighSchoolTranscript:v1.6.0 with sending school CEEB/NCES codes, unweighted and weighted GPA, class rank, graduation award data, and academic sessions.</p>
                        </div>
                        <div class="pe-spec-card">
                            <h3 class="pe-spec-card__title">@template.layout.icon(name = "inventory_2")Parchment-Compatible ZIP Bundle</h3>
                            <p class="pe-spec-card__text">Packages the PESC v1.6.0 XML file alongside the signed Official Transcript PDF and manifest.json with SHA-256 digests for direct upload to Parchment or college admissions portals.</p>
                        </div>
                    </div>
                @endif
            </div>
        </section>

        <section class="b3c-box b3c-box--flush" aria-labelledby="pe-history-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pe-history-title">@template.layout.icon(name = "history")eTranscript Export History &amp; FERPA Audit Ledger</h2>
                <span class="b3c-box__meta b3c-num">${safeExports.size()} export(s)</span>
            </div>

            <form method="get" action="/registrar/etranscripts" class="b3c-filter pe-filter" aria-label="Filter export history by student">
                <label class="pe-field pe-field--compact">
                    <span class="pe-field__label">Filter Ledger by Student</span>
                    <select class="pe-select" name="studentId" data-pii-blur>
                        <option value="" selected="${studentIdFilter == null}">All in-scope students</option>
                        @for (StudentExportOption st : safeStudents)
                            <option value="${st.studentId()}" selected="${studentIdFilter != null && studentIdFilter.longValue() == st.studentId()}">${st.displayName()} · ${st.sisId()}</option>
                        @endfor
                    </select>
                </label>
                <div class="pe-filter__actions">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Filter</button>
                    @if (studentIdFilter != null)
                        <a class="app-button app-button--standard" href="/registrar/etranscripts">Clear</a>
                    @endif
                </div>
            </form>

            @if (safeExports.isEmpty())
                <p class="b3c-box__empty">No PESC eTranscript exports have been recorded for the selected scope yet.</p>
            @else
                <div class="pe-table-scroll">
                    <table class="b3c-table pe-table" data-no-row-select>
                        <caption class="b3c-sr-only">Recent PESC eTranscript XML and Parchment bundle exports with linked FERPA disclosure IDs</caption>
                        <thead>
                            <tr>
                                <th scope="col">Exported</th>
                                <th scope="col">Student</th>
                                <th scope="col">Format</th>
                                <th scope="col">Recipient / CEEB</th>
                                <th scope="col">FERPA Disclosure</th>
                                <th scope="col">Document ID / SHA-256</th>
                                <th scope="col">Size &amp; Status</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (PescExportHistoryRow row : safeExports)
                                <tr>
                                    <td class="b3c-num">${PescTranscriptExportController.formatTimestamp(row.exportedAt())}</td>
                                    <td>
                                        <div class="pe-cell-stack">
                                            <a class="pe-link" href="/registrar/etranscripts?studentId=${row.studentId()}" data-pii-blur>${row.studentName()}</a>
                                            <span class="pe-cell-meta">
                                                <span class="b3c-num" data-pii-blur>${row.studentSisId()}</span>
                                                <a class="pe-link" href="/students/${row.studentId()}/transcript">Transcript</a>
                                            </span>
                                        </div>
                                    </td>
                                    <td>
                                        <div class="pe-cell-stack">
                                            <span class="b3c-chip ${PescTranscriptExportController.formatChipClass(row.exportFormat())}">${PescTranscriptExportController.formatLabel(row.exportFormat())}</span>
                                            @if (row.includeOfficialPdf())
                                                <span class="pe-cell-meta">Includes Official PDF</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td>
                                        <div class="pe-cell-stack">
                                            <span class="pe-cell-primary">${row.recipientName()}</span>
                                            <span class="pe-cell-meta">
                                                @if (row.recipientOrganization() != null && !row.recipientOrganization().isBlank())
                                                    <span>${row.recipientOrganization()}</span>
                                                @endif
                                                @if (row.recipientCeebCode() != null && !row.recipientCeebCode().isBlank())
                                                    <code class="pe-code b3c-num">CEEB ${row.recipientCeebCode()}</code>
                                                @endif
                                                @if (row.recordsTransferRequestId() != null)
                                                    <a class="pe-link b3c-num" href="/registrar/records-requests">Transfer #${row.recordsTransferRequestId()}</a>
                                                @endif
                                            </span>
                                        </div>
                                    </td>
                                    <td>
                                        <div class="pe-cell-stack">
                                            @if (row.ferpaDisclosureLogId() != null)
                                                <a class="pe-link b3c-num" href="/students/${row.studentId()}/guardians#ferpa-disclosures-title">@template.layout.icon(name = "verified")Disclosure #${row.ferpaDisclosureLogId()}</a>
                                            @else
                                                <span class="pe-cell-meta">Not linked</span>
                                            @endif
                                            <span class="pe-cell-meta">${PescTranscriptExportController.ferpaExceptionLabel(row.ferpaExceptionCode())}</span>
                                        </div>
                                    </td>
                                    <td>
                                        <div class="pe-cell-stack">
                                            <code class="pe-code b3c-num">${row.documentId()}</code>
                                            <span class="pe-cell-meta">SHA-256 <code class="pe-code b3c-num">${PescTranscriptExportController.shortSha256(row.pescXmlSha256())}</code></span>
                                        </div>
                                    </td>
                                    <td>
                                        <div class="pe-cell-stack">
                                            <span class="b3c-chip ${PescTranscriptExportController.statusChipClass(row.status())}">${PescTranscriptExportController.statusLabel(row.status())}</span>
                                            <span class="pe-cell-meta b3c-num">${PescTranscriptExportController.formatBytes(row.bundleSizeBytes())}</span>
                                        </div>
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
