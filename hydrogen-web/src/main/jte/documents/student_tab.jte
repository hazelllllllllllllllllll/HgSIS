@import java.util.List
@import org.hydrogen.domain.documents.StudentDocumentModels
@import org.hydrogen.domain.documents.StudentDocumentModels.DocumentAccessDecision
@import org.hydrogen.domain.documents.StudentDocumentModels.DocumentCategory
@import org.hydrogen.domain.documents.StudentDocumentModels.DocumentSummary
@import org.hydrogen.web.documents.StudentDocumentsController
@import org.hydrogen.web.students.StudentFrame
@param StudentFrame frame
@param DocumentAccessDecision decision
@param List<DocumentSummary> documents
@param List<DocumentCategory> categories
@param String selectedCategory = ""
@param boolean includeSuperseded = false
@param String notice = null
@param String error = null
@param String prefillCategory = ""
@param String prefillLinkedEntityKind = ""
@param Long prefillLinkedEntityId = null
@param boolean openUploadPanel = false
!{
    long studentId = frame.student().id();
    String q = frame.q() == null ? "" : frame.q();
    var safeDocs = documents == null ? List.<DocumentSummary>of() : documents;
    var safeCategories = categories == null ? List.<DocumentCategory>of() : categories;
    String safeSelected = selectedCategory == null ? "" : selectedCategory;
    String safePrefillCat = (prefillCategory != null && !prefillCategory.isBlank()) ? prefillCategory : DocumentCategory.CUMULATIVE_OTHER.key();
    String cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();
}
@template.students.frame(
    frame = frame,
    extraCss = "/css/students.css,/css/student_documents.css",
    main = @`
        <div class="sdoc-page">
            @if (notice != null && !notice.isBlank())
                <div class="sdoc-banner sdoc-banner--ok" role="status">
                    <div class="sdoc-banner__body">
                        @template.layout.icon(name = "check_circle")
                        <div>
                            <p class="sdoc-banner__title">${notice}</p>
                        </div>
                    </div>
                </div>
            @endif

            @if (error != null && !error.isBlank())
                <div class="sdoc-banner sdoc-banner--danger" role="alert">
                    <div class="sdoc-banner__body">
                        @template.layout.icon(name = "error")
                        <div>
                            <p class="sdoc-banner__title">${error}</p>
                        </div>
                    </div>
                </div>
            @endif

            @if (decision.legalHoldActive())
                <div class="sdoc-banner sdoc-banner--hold" role="alert">
                    <div class="sdoc-banner__body">
                        @template.layout.icon(name = "policy")
                        <div>
                            <p class="sdoc-banner__title">Active legal or FERPA destruction hold</p>
                            <p class="sdoc-banner__text">Archiving documents is locked for this student while a legal hold or open FERPA inspection request is active. Blocked attempts are logged in the chain of custody.</p>
                        </div>
                    </div>
                </div>
            @endif

            <nav class="sdoc-filter-bar" aria-label="Filter documents by category">
                <div class="sdoc-filter-pills">
                    <a class="sdoc-filter-pill${safeSelected.isEmpty() ? " sdoc-filter-pill--active" : ""}"
                       href="${StudentDocumentsController.filterHref(studentId, q, "", includeSuperseded)}"
                       aria-current="${safeSelected.isEmpty() ? "page" : null}">All categories</a>
                    @for (var cat : safeCategories)
                        !{boolean activeCat = cat.key().equals(safeSelected);}
                        <a class="sdoc-filter-pill${activeCat ? " sdoc-filter-pill--active" : ""}"
                           href="${StudentDocumentsController.filterHref(studentId, q, cat.key(), includeSuperseded)}"
                           aria-current="${activeCat ? "page" : null}">${cat.label()}</a>
                    @endfor
                </div>
                <div class="sdoc-filter-controls">
                    <a class="app-button app-button--standard"
                       href="${StudentDocumentsController.filterHref(studentId, q, safeSelected, !includeSuperseded)}">
                        @template.layout.icon(name = "history")${includeSuperseded ? "Hide superseded" : "Show superseded"}
                    </a>
                </div>
            </nav>

            @if (decision.canManage())
                <section class="b3c-box" aria-labelledby="sdoc-upload-heading">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="sdoc-upload-heading">Upload cumulative folder document</h2>
                        <span class="b3c-box__meta">AES-256-GCM encrypted · PDF, JPEG, PNG, or WebP up to 10 MB</span>
                    </div>
                    <details class="sdoc-disclosure" open="${openUploadPanel}">
                        <summary class="app-button app-button--main sdoc-disclosure__summary">
                            @template.layout.icon(name = "upload_file")Upload document
                        </summary>
                        <div class="sdoc-disclosure__panel">
                            <form class="sdoc-form-grid"
                                  method="post"
                                  action="/students/${studentId}/documents"
                                  enctype="multipart/form-data"
                                  data-no-boost>
                                @template.layout.csrf()
                                <input type="hidden" name="q" value="${q}">
                                <input type="hidden" name="category" value="${safeSelected}">
                                <input type="hidden" name="includeSuperseded" value="${includeSuperseded ? "true" : "false"}">
                                @if (prefillLinkedEntityKind != null && !prefillLinkedEntityKind.isBlank() && prefillLinkedEntityId != null)
                                    <input type="hidden" name="linkedEntityKind" value="${prefillLinkedEntityKind}">
                                    <input type="hidden" name="linkedEntityId" value="${prefillLinkedEntityId}">
                                @endif

                                <div class="app-field">
                                    <label class="app-field__label" for="sdoc-upload-category">Document category</label>
                                    <select id="sdoc-upload-category" class="app-field__select" name="categoryKey" required>
                                        @for (var cat : safeCategories)
                                            <option value="${cat.key()}" selected="${cat.key().equals(safePrefillCat)}">${cat.label()} (${StudentDocumentsController.tierLabel(cat.minimumTier().key())})</option>
                                        @endfor
                                    </select>
                                    <p class="sdoc-field-hint">Minimum confidentiality tier is enforced automatically by category.</p>
                                </div>

                                <div class="app-field">
                                    <label class="app-field__label" for="sdoc-upload-title">Document title</label>
                                    <input id="sdoc-upload-title"
                                           class="app-field__input"
                                           type="text"
                                           name="title"
                                           required
                                           maxlength="200"
                                           placeholder="e.g. Certified birth certificate"
                                           autocomplete="off">
                                </div>

                                <div class="app-field sdoc-form-grid__full">
                                    <label class="app-field__label" for="sdoc-upload-file">File (PDF, JPEG, PNG, or WebP)</label>
                                    <input id="sdoc-upload-file"
                                           class="app-field__input"
                                           type="file"
                                           name="file"
                                           accept="application/pdf,image/jpeg,image/png,image/webp"
                                           required>
                                    <p class="sdoc-field-hint">Maximum size 10 MB. File headers are verified server-side; SVG and HTML files are rejected.</p>
                                </div>

                                <div class="app-field">
                                    <label class="app-field__label" for="sdoc-upload-date">Document date (optional)</label>
                                    <input id="sdoc-upload-date" class="app-field__input" type="date" name="documentDate">
                                </div>

                                <div class="app-field">
                                    <label class="app-field__label" for="sdoc-upload-expires">Expiration date (optional)</label>
                                    <input id="sdoc-upload-expires" class="app-field__input" type="date" name="expiresOn">
                                </div>

                                @if (prefillLinkedEntityKind != null && !prefillLinkedEntityKind.isBlank() && prefillLinkedEntityId != null)
                                    <p class="sdoc-field-hint sdoc-form-grid__full">
                                        <span class="sdoc-link-chip">@template.layout.icon(name = "link")${StudentDocumentsController.linkedEntityLabel(prefillLinkedEntityKind)} #${prefillLinkedEntityId}</span>
                                    </p>
                                @endif

                                <div class="sdoc-form-actions">
                                    <button type="submit" class="app-button app-button--main">
                                        @template.layout.icon(name = "upload_file")Upload &amp; encrypt
                                    </button>
                                </div>
                            </form>
                        </div>
                    </details>
                </section>
            @endif

            <section class="sdoc-preview-pane"
                     data-sdoc-preview-pane
                     hidden
                     aria-labelledby="sdoc-preview-heading"
                     role="region">
                <div class="sdoc-preview-pane__head">
                    <div class="sdoc-preview-pane__ident">
                        <h2 id="sdoc-preview-heading"
                            class="sdoc-preview-pane__title"
                            tabindex="-1"
                            data-sdoc-preview-title
                            data-pii-blur>Document preview</h2>
                        <p class="sdoc-preview-pane__meta" data-sdoc-preview-meta></p>
                    </div>
                    <div class="sdoc-preview-pane__actions">
                        <a class="app-button app-button--standard"
                           href="#"
                           target="_blank"
                           rel="noopener"
                           data-sdoc-preview-open
                           data-no-boost>@template.layout.icon(name = "open_in_new")Open in new tab</a>
                        <a class="app-button app-button--standard"
                           href="#"
                           data-sdoc-preview-download
                           data-no-boost>@template.layout.icon(name = "download")Download</a>
                        <button type="button" class="app-button app-button--standard" data-sdoc-preview-close>
                            @template.layout.icon(name = "close")Close preview
                        </button>
                    </div>
                </div>
                <div class="sdoc-preview-pane__stage">
                    <iframe class="sdoc-preview-pane__frame"
                            title="Sandboxed document preview"
                            sandbox=""
                            hidden
                            data-sdoc-preview-frame></iframe>
                    <img class="sdoc-preview-pane__img"
                         alt=""
                         hidden
                         data-sdoc-preview-img
                         data-pii-blur>
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="sdoc-list-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="sdoc-list-heading">@template.layout.icon(name = "folder")Cumulative folder documents</h2>
                    <span class="b3c-box__meta b3c-num">${safeDocs.size()} ${safeDocs.size() == 1 ? "document" : "documents"} visible</span>
                </div>

                @if (safeDocs.isEmpty())
                    <p class="sdoc-empty">No documents match the selected filter and your confidentiality access level.</p>
                @else
                    <div class="sdoc-table-wrap">
                        <table class="sdoc-table">
                            <caption class="b3c-sr-only">Student cumulative folder documents, newest first</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Document</th>
                                    <th scope="col">Category &amp; Tier</th>
                                    <th scope="col">Dates</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var doc : safeDocs)
                                    !{
                                        boolean isActive = StudentDocumentModels.STATUS_ACTIVE.equals(doc.status());
                                        boolean isSuperseded = StudentDocumentModels.STATUS_SUPERSEDED.equals(doc.status());
                                        String previewUrl = "/students/" + studentId + "/documents/" + doc.id() + "/preview";
                                        String downloadUrl = "/students/" + studentId + "/documents/" + doc.id() + "/download";
                                        String previewMeta = doc.categoryLabel() + " · "
                                                + StudentDocumentsController.tierLabel(doc.confidentialityTier()) + " · "
                                                + StudentDocumentsController.mimeShortLabel(doc.contentType()) + " · "
                                                + StudentDocumentsController.formatBytes(doc.plaintextByteSize());
                                    }
                                    <tr class="${isSuperseded ? "sdoc-row--superseded" : ""}">
                                        <td>
                                            <p class="sdoc-doc-title" data-pii-blur>${doc.title()}</p>
                                            <p class="sdoc-doc-meta">
                                                <span data-pii-blur>${doc.originalFilename()}</span>
                                                <span class="b3c-num">${StudentDocumentsController.mimeShortLabel(doc.contentType())} · ${StudentDocumentsController.formatBytes(doc.plaintextByteSize())}</span>
                                                @if (doc.linkedEntityKind() != null && !doc.linkedEntityKind().isBlank())
                                                    <span class="sdoc-link-chip">@template.layout.icon(name = "link")${StudentDocumentsController.linkedEntityLabel(doc.linkedEntityKind())}</span>
                                                @endif
                                            </p>
                                        </td>
                                        <td>
                                            <div>${doc.categoryLabel()}</div>
                                            <div class="sdoc-doc-meta">
                                                <span class="${StudentDocumentsController.tierChipClass(doc.confidentialityTier())}">
                                                    @if ("tier3_confidential".equals(doc.confidentialityTier()))@template.layout.icon(name = "lock")@endif
                                                    ${StudentDocumentsController.tierLabel(doc.confidentialityTier())}
                                                </span>
                                            </div>
                                        </td>
                                        <td class="b3c-num">
                                            @if (doc.documentDate() != null)
                                                <div>Dated ${doc.documentDate().toString()}</div>
                                            @else
                                                <div class="b3c-quiet">Date not set</div>
                                            @endif
                                            @if (doc.expiresOn() != null)
                                                <div class="sdoc-doc-meta">Expires ${doc.expiresOn().toString()}</div>
                                            @endif
                                        </td>
                                        <td>
                                            @if (isActive)
                                                <span class="sdoc-status-chip sdoc-status-chip--active">Active</span>
                                            @elseif (isSuperseded)
                                                <span class="sdoc-status-chip sdoc-status-chip--superseded">Superseded</span>
                                                @if (doc.supersededByDocumentId() != null)
                                                    <div class="sdoc-doc-meta b3c-num">Replaced by #${doc.supersededByDocumentId()}</div>
                                                @endif
                                            @else
                                                <span class="sdoc-status-chip sdoc-status-chip--archived">Archived</span>
                                            @endif
                                        </td>
                                        <td>
                                            <div class="sdoc-row-actions">
                                                <a class="app-button app-button--standard"
                                                   href="${previewUrl}"
                                                   data-sdoc-preview
                                                   data-sdoc-title="${doc.title()}"
                                                   data-sdoc-content-type="${doc.contentType()}"
                                                   data-sdoc-meta="${previewMeta}"
                                                   data-sdoc-download-url="${downloadUrl}"
                                                   aria-expanded="false"
                                                   data-no-boost>@template.layout.icon(name = "visibility")Preview</a>
                                                <a class="app-button app-button--standard"
                                                   href="${downloadUrl}"
                                                   data-no-boost>@template.layout.icon(name = "download")Download</a>

                                                @if (decision.canManage() && isActive)
                                                    <details class="sdoc-disclosure sdoc-disclosure--compact">
                                                        <summary class="app-button app-button--standard sdoc-disclosure__summary">
                                                            @template.layout.icon(name = "sync")Supersede
                                                        </summary>
                                                        <div class="sdoc-disclosure__panel">
                                                            <form class="sdoc-form-grid"
                                                                  method="post"
                                                                  action="/students/${studentId}/documents/${doc.id()}/supersede"
                                                                  enctype="multipart/form-data"
                                                                  data-no-boost>
                                                                @template.layout.csrf()
                                                                <input type="hidden" name="q" value="${q}">
                                                                <input type="hidden" name="category" value="${safeSelected}">
                                                                <input type="hidden" name="includeSuperseded" value="${includeSuperseded ? "true" : "false"}">
                                                                <div class="app-field sdoc-form-grid__full">
                                                                    <label class="app-field__label" for="sdoc-sup-file-${doc.id()}">Replacement file</label>
                                                                    <input id="sdoc-sup-file-${doc.id()}"
                                                                           class="app-field__input"
                                                                           type="file"
                                                                           name="file"
                                                                           accept="application/pdf,image/jpeg,image/png,image/webp"
                                                                           required>
                                                                </div>
                                                                <div class="app-field">
                                                                    <label class="app-field__label" for="sdoc-sup-title-${doc.id()}">Title (optional override)</label>
                                                                    <input id="sdoc-sup-title-${doc.id()}"
                                                                           class="app-field__input"
                                                                           type="text"
                                                                           name="title"
                                                                           value="${doc.title()}"
                                                                           maxlength="200">
                                                                </div>
                                                                <div class="app-field">
                                                                    <label class="app-field__label" for="sdoc-sup-date-${doc.id()}">Document date</label>
                                                                    <input id="sdoc-sup-date-${doc.id()}"
                                                                           class="app-field__input"
                                                                           type="date"
                                                                           name="documentDate"
                                                                           value="${doc.documentDate() != null ? doc.documentDate().toString() : ""}">
                                                                </div>
                                                                <div class="sdoc-form-actions">
                                                                    <button type="submit" class="app-button app-button--main">Upload replacement</button>
                                                                </div>
                                                            </form>
                                                        </div>
                                                    </details>

                                                    <details class="sdoc-disclosure sdoc-disclosure--compact">
                                                        <summary class="app-button app-button--danger sdoc-disclosure__summary">
                                                            @template.layout.icon(name = "delete")Archive
                                                        </summary>
                                                        <div class="sdoc-disclosure__panel">
                                                            @if (decision.legalHoldActive())
                                                                <p class="sdoc-field-hint">Archiving is locked while a legal hold or FERPA inspection destruction hold is active.</p>
                                                            @endif
                                                            <form class="sdoc-form-grid"
                                                                  method="post"
                                                                  action="/students/${studentId}/documents/${doc.id()}/archive"
                                                                  data-no-boost>
                                                                @template.layout.csrf()
                                                                <input type="hidden" name="q" value="${q}">
                                                                <input type="hidden" name="category" value="${safeSelected}">
                                                                <input type="hidden" name="includeSuperseded" value="${includeSuperseded ? "true" : "false"}">
                                                                <div class="app-field sdoc-form-grid__full">
                                                                    <label class="app-field__label" for="sdoc-arch-reason-${doc.id()}">Archive reason (optional)</label>
                                                                    <input id="sdoc-arch-reason-${doc.id()}"
                                                                           class="app-field__input"
                                                                           type="text"
                                                                           name="reason"
                                                                           maxlength="300"
                                                                           placeholder="e.g. Duplicate upload"
                                                                           disabled="${decision.legalHoldActive()}">
                                                                </div>
                                                                <div class="sdoc-form-actions">
                                                                    <button type="submit"
                                                                            class="app-button app-button--danger"
                                                                            disabled="${decision.legalHoldActive()}">Confirm archive</button>
                                                                </div>
                                                            </form>
                                                        </div>
                                                    </details>
                                                @endif
                                            </div>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <script src="/js/student_documents.js" defer nonce="${cspNonce}"></script>
        </div>
    `
)
