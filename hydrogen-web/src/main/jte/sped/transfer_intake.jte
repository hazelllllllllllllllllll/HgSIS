@import java.util.List
@import org.hydrogen.domain.sped.intake.TransferIepDraftModels
@import org.hydrogen.domain.sped.intake.TransferIepDraftModels.IntakeAiPosture
@import org.hydrogen.domain.sped.intake.TransferIepDraftModels.TransferIepDraft
@import org.hydrogen.web.sped.SpedWeb
@import org.hydrogen.web.sped.TransferIepIntakeController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String statusFilter = "all"
@param Long preselectStudentId = null
@param List<TransferIepDraft> drafts = List.of()
@param List<SpedWeb.StudentOption> students = List.of()
@param IntakeAiPosture aiPosture
@param String notice = null
@param String error = null
@param boolean canViewCaseload = true
@param boolean canViewCompliance = true
@param boolean canViewReferrals = false
@param boolean canViewMdr = false
@param boolean canViewServices = false
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
@param boolean canManageSettings = false
@param boolean canViewEl = false
@param boolean canViewPrograms = false
@param boolean canViewStability = false
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = false
!{
    long pendingCount = drafts.stream().filter(TransferIepDraft::isPendingReview).count();
    long committedCount = drafts.stream().filter(TransferIepDraft::isCommitted).count();
}
<%-- Strictly Human-Reviewed Transfer IEP Intake Queue & Parser Upload Form (T2-09, V093).
     Tier 2+ SPED access required. Parsing writes ONLY to staging drafts; zero auto-commits. --%>
@template.layout.b3c_shell(
    pageTitle = "Transfer IEP Intake",
    districtName = districtName,
    schoolName = "Special Education",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    extraCss = "/css/students.css,/css/sped.css,/css/transfer_intake.css",
    heading = "Transfer IEP intake",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${pendingCount}</b> pending review · <b class="b3c-num">${committedCount}</b> committed</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/sped">@template.layout.icon(name = "arrow_back")Caseload &amp; plans</a>
    `,
    pivots = @`
        @template.sped.pivots(
            current = "caseload",
            canViewCaseload = canViewCaseload,
            canViewCompliance = canViewCompliance,
            canViewReferrals = canViewReferrals,
            canViewMdr = canViewMdr,
            canViewServices = canViewServices,
            canViewProgress = canViewProgress,
            canViewMedicaid = canViewMedicaid,
            canViewEl = canViewEl,
            canViewPrograms = canViewPrograms,
            canViewStability = canViewStability,
            canViewMyReceipts = canViewMyReceipts,
            canViewReceiptAudit = canViewReceiptAudit,
            canManageSettings = canManageSettings
        )
    `,
    main = @`
        <div class="ti-page">
            @if (notice != null && !notice.isBlank())
                <div class="ti-banner ti-banner--ok" role="status">
                    @template.layout.icon(name = "check_circle")
                    <span>${notice}</span>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="ti-banner ti-banner--error" role="alert">
                    @template.layout.icon(name = "error")
                    <span>${error}</span>
                </div>
            @endif

            <div class="ti-posture ${aiPosture.aiActive() ? "ti-posture--ai" : "ti-posture--local"}" role="region" aria-label="Extraction mode and safety policy">
                <div class="ti-posture__head">
                    @if (aiPosture.aiActive())
                        @template.layout.icon(name = "verified")
                        <strong>ZDR-verified AI drafting enabled</strong>
                    @else
                        @template.layout.icon(name = "lock")
                        <strong>Deterministic local parser active</strong>
                    @endif
                    <span class="ti-badge ti-badge--guard">Human review required before plan creation</span>
                </div>
                <p class="ti-posture__text">${aiPosture.summary()}</p>
            </div>

            <section class="b3c-box" aria-labelledby="ti-parse-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ti-parse-heading">Parse incoming transfer IEP into a review draft</h2>
                    <span class="b3c-box__meta">PDF up to 10 MB or pasted text · Writes staging draft only</span>
                </div>

                <form method="post"
                      action="/sped/transfer-intake/parse"
                      enctype="multipart/form-data"
                      class="ti-form"
                      data-no-boost>
                    @template.layout.csrf()

                    <div class="ti-form-grid">
                        <div class="app-field">
                            <label class="app-field__label" for="ti-student">Student</label>
                            <select id="ti-student" class="app-field__select" name="studentId" required>
                                <option value="">Select enrolled student...</option>
                                @for (var st : students)
                                    !{boolean sel = preselectStudentId != null && preselectStudentId.longValue() == st.id();}
                                    <option value="${st.id()}" selected="${sel}">${st.displayName()} (${st.sisId()}) · Grade ${st.gradeLevel() != null ? st.gradeLevel() : "—"} · ${st.schoolName()}</option>
                                @endfor
                            </select>
                            <p class="ti-hint">Only students inside your Tier 2+ Special Education scope appear here.</p>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="ti-source-name">Document label (optional)</label>
                            <input id="ti-source-name"
                                   class="app-field__input"
                                   type="text"
                                   name="sourceFilename"
                                   maxlength="200"
                                   placeholder="e.g. Prior_District_IEP_2026.pdf"
                                   autocomplete="off">
                        </div>

                        <div class="app-field ti-form-grid__full">
                            <label class="app-field__label" for="ti-pdf-file">Upload transfer IEP PDF (optional if pasting text)</label>
                            <input id="ti-pdf-file"
                                   class="app-field__input"
                                   type="file"
                                   name="pdfFile"
                                   accept="application/pdf,.pdf">
                            <p class="ti-hint">PDF files are validated by magic header (%PDF-), hashed with SHA-256, and extracted in-process with zero external transmission.</p>
                        </div>

                        <div class="app-field ti-form-grid__full">
                            <label class="app-field__label" for="ti-pasted-text">Or paste transfer IEP text</label>
                            <textarea id="ti-pasted-text"
                                      class="app-field__input ti-textarea"
                                      name="pastedText"
                                      rows="8"
                                      placeholder="Paste eligibility, effective/annual/reevaluation dates, LRE, PLAAFP, measurable goals, accommodations, and service minutes from the incoming transfer IEP..."></textarea>
                        </div>
                    </div>

                    <div class="ti-actions">
                        <button type="submit" class="app-button app-button--main">
                            @template.layout.icon(name = "fact_check")Parse into review draft
                        </button>
                        <span class="ti-hint">Parsing never creates or activates a support plan. You will verify every field before committing.</span>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="ti-queue-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ti-queue-heading">Transfer IEP intake drafts</h2>
                    <div class="ti-filter-tabs" role="navigation" aria-label="Filter drafts by review status">
                        <a class="ti-filter-tab${"all".equals(statusFilter) ? " ti-filter-tab--active" : ""}" href="/sped/transfer-intake?status=all">All</a>
                        <a class="ti-filter-tab${TransferIepDraftModels.STATUS_PENDING_REVIEW.equals(statusFilter) ? " ti-filter-tab--active" : ""}" href="/sped/transfer-intake?status=pending_review">Pending review</a>
                        <a class="ti-filter-tab${TransferIepDraftModels.STATUS_COMMITTED_DRAFT.equals(statusFilter) ? " ti-filter-tab--active" : ""}" href="/sped/transfer-intake?status=committed_draft">Committed</a>
                        <a class="ti-filter-tab${TransferIepDraftModels.STATUS_DISCARDED.equals(statusFilter) ? " ti-filter-tab--active" : ""}" href="/sped/transfer-intake?status=discarded">Discarded</a>
                    </div>
                </div>

                @if (drafts.isEmpty())
                    <p class="ti-empty">No transfer IEP intake drafts match the selected status filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="ti-queue-heading">
                        <table class="b3c-table-wide" data-no-row-select>
                            <caption class="b3c-sr-only">Transfer IEP intake staging drafts</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Student ID</th>
                                    <th scope="col">School</th>
                                    <th scope="col">Source file</th>
                                    <th scope="col">Parser mode</th>
                                    <th scope="col">Confidence</th>
                                    <th scope="col">Review status</th>
                                    <th scope="col">Uploaded</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var d : drafts)
                                    <tr>
                                        <td class="admin-list__name">
                                            <a href="/sped/transfer-intake/${d.id()}"><span data-pii-blur>${d.studentDisplayName()}</span></a>
                                        </td>
                                        <td class="b3c-num"><span data-pii-blur>${d.studentSisId()}</span></td>
                                        <td>${d.schoolName()}</td>
                                        <td>
                                            <span class="ti-filename">${d.sourceFilename()}</span>
                                            <span class="ti-counts b3c-num">${d.payload().goals().size()} goals · ${d.payload().accommodations().size()} acc · ${d.payload().services().size()} svc</span>
                                        </td>
                                        <td>
                                            @if (d.confidence().aiUsed())
                                                <span class="ti-badge ti-badge--ai">ZDR AI</span>
                                            @else
                                                <span class="ti-badge ti-badge--local">Deterministic</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${TransferIepIntakeController.confidencePercent(d.confidence().overall())}</td>
                                        <td>
                                            @if (d.isPendingReview())
                                                <span class="ti-badge ti-badge--pending">${TransferIepIntakeController.reviewStatusLabel(d.reviewStatus())}</span>
                                            @elseif (d.isCommitted())
                                                <span class="ti-badge ti-badge--ok">${TransferIepIntakeController.reviewStatusLabel(d.reviewStatus())}</span>
                                            @else
                                                <span class="ti-badge ti-badge--muted">${TransferIepIntakeController.reviewStatusLabel(d.reviewStatus())}</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${SpedWeb.formatUtcTimestamp(d.createdAt())}</td>
                                        <td class="b3c-table-wide__actions">
                                            @if (d.isPendingReview())
                                                <a class="app-button app-button--main" href="/sped/transfer-intake/${d.id()}">@template.layout.icon(name = "rate_review")Review draft</a>
                                            @elseif (d.isCommitted() && d.committedSupportPlanId() != null)
                                                <a class="app-button app-button--standard" href="/students/${d.studentId()}/sped/plans/${d.committedSupportPlanId()}/write">@template.layout.icon(name = "edit_note")Open in IEP Studio</a>
                                                <a class="app-button app-button--text" href="/sped/transfer-intake/${d.id()}">Audit</a>
                                            @else
                                                <a class="app-button app-button--text" href="/sped/transfer-intake/${d.id()}">View</a>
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
