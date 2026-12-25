@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.documents.StudentDocumentModels.DocumentSummary
@import org.hydrogen.domain.olr.OlrModels.PacketFormResponseView
@import org.hydrogen.domain.preenrollment.PreEnrollmentModels.PacketDetail
@import org.hydrogen.domain.preenrollment.PreEnrollmentTaxonomy
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param PacketDetail packet
@param Map<String, String> checklistStatuses
@param String notice
@param String error
@param List<DocumentSummary> packetDocuments = List.of()
@param List<PacketFormResponseView> packetCustomForms = List.of()
@param boolean canUploadDocuments = false
@template.layout.b3c_shell(
    pageTitle = "Pre-Enrollment Packet " + packet.packetNumber(),
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Pre-Enrollment",
    stepper = @`<span class="pe-badge pe-badge--${packet.status()}">${PreEnrollmentTaxonomy.packetStatusLabel(packet.status())}</span>`,
    heading = "Packet " + packet.packetNumber(),
    headerActions = @`
        <a class="app-button app-button--standard" href="/pre-enrollment">Back to queue</a>
        @if(packet.promotedStudentId() != null)
            <a class="app-button app-button--main" href="/students/${packet.promotedStudentId()}/record">Open student record</a>
        @endif
    `,
    extraCss = "/css/preenrollment.css",
    main = @`
        @if(notice != null && !notice.isBlank())
            <div class="pe-banner pe-banner--ok" role="status">${notice}</div>
        @endif
        @if(error != null && !error.isBlank())
            <div class="pe-banner pe-banner--danger" role="alert">${error}</div>
        @endif

        @if(packet.promotedStudentId() != null)
            <div class="pe-banner pe-banner--ok" role="status">
                <strong>Enrolled.</strong>
                Student record created with Student ID <strong class="b3c-num" data-pii-blur>${packet.promotedSisId()}</strong>.
                <a href="/students/${packet.promotedStudentId()}/record">View student profile</a>.
            </div>
        @endif

        @if(packet.hasExactStateIdConflict())
            <div class="pe-banner pe-banner--danger" role="alert">
                <strong>State student ID conflict:</strong> Another student already holds state ID <code class="b3c-num" data-pii-blur>${packet.stateStudentId()}</code>. Promotion is blocked until resolved.
            </div>
        @elseif(packet.hasPossibleDuplicate())
            <div class="pe-banner pe-banner--warn" role="alert">
                <strong>Possible duplicate student detected:</strong>
                @if(!packet.inScopeDuplicates().isEmpty())
                    <ul class="pe-dup-list">
                        @for(var dup : packet.inScopeDuplicates())
                            <li>
                                <a href="/students/${dup.studentId()}/record"><span data-pii-blur>${dup.lastName()}, ${dup.firstName()}</span></a>
                                (DOB <span class="b3c-num" data-pii-blur>${dup.birthDate() != null ? dup.birthDate().toString() : "—"}</span> · Grade <span class="b3c-num">${dup.gradeLevel()}</span> · ${dup.schoolName()} · ${dup.status()})
                            </li>
                        @endfor
                    </ul>
                @endif
                @if(packet.outOfScopeDuplicateSuspected())
                    <p class="pe-dup-note">A matching student record may exist at another school in this district. Confirm this is a distinct student or coordinate with the district registrar.</p>
                @endif
            </div>
        @endif

        <div class="pe-grid-2">
            <section class="b3c-box" aria-labelledby="pe-stu-info">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="pe-stu-info">Student intake details</h2></div>
                <div class="b3c-box__body">
                    <dl class="pe-dl">
                        <dt>Legal name</dt><dd><strong data-pii-blur>${packet.studentDisplayName()}</strong></dd>
                        @if(packet.preferredFirstName() != null)
                            <dt>Preferred name</dt><dd><span data-pii-blur>${packet.preferredFirstName()}</span></dd>
                        @endif
                        <dt>Birth date</dt><dd class="b3c-num"><span data-pii-blur>${packet.birthDate().toString()}</span></dd>
                        <dt>School &amp; year</dt><dd>${packet.schoolName()} (${packet.schoolYearName()})</dd>
                        <dt>Grade level</dt><dd class="b3c-num">${packet.gradeLevel()}</dd>
                        <dt>Requested entry</dt><dd class="b3c-num">${packet.requestedEntryDate().toString()}@if(packet.entryCode() != null) · Code ${packet.entryCode()}@endif</dd>
                        <dt>State ID / UIC</dt><dd class="b3c-num"><span data-pii-blur>${packet.stateStudentId() != null ? packet.stateStudentId() : "Pending assignment"}</span></dd>
                        <dt>Home language</dt><dd>${packet.homeLanguage() != null ? packet.homeLanguage() : "—"}</dd>
                        <dt>Prior school</dt><dd>${packet.priorSchoolName() != null ? packet.priorSchoolName() : "—"}</dd>
                        <dt>Household address</dt>
                        <dd>
                            @if(packet.streetLine1() != null)
                                <span data-pii-blur>${packet.streetLine1()}@if(packet.city() != null), ${packet.city()}@endif@if(packet.stateCode() != null) ${packet.stateCode()}@endif@if(packet.postalCode() != null) ${packet.postalCode()}@endif</span>
                            @else
                                Not provided
                            @endif
                        </dd>
                    </dl>
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="pe-decision-heading">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="pe-decision-heading">Registrar decision</h2></div>
                <div class="b3c-box__body">
                    @if(packet.reviewNotes() != null)
                        <p class="b3c-note pe-review-note"><strong>Latest note:</strong> ${packet.reviewNotes()}</p>
                    @endif
                    @if(!packet.isFinalized())
                        @if("draft".equals(packet.status()) || "info_requested".equals(packet.status()))
                            <form method="post" action="/pre-enrollment/${packet.id()}/submit" class="pe-decision-form">
                                @template.layout.csrf()
                                <button type="submit" class="app-button app-button--standard">Mark submitted for review</button>
                            </form>
                        @endif

                        <form method="post" action="/pre-enrollment/${packet.id()}/approve" class="pe-approve-panel">
                            @template.layout.csrf()
                            <h3 class="pe-approve-panel__title">Approve &amp; enroll student</h3>
                            @if(!packet.hasRequiredChecklistComplete())
                                <p class="pe-approve-panel__warn">Verify or waive Proof of Residency, Birth Certificate, and Immunization below before enrolling.</p>
                            @endif
                            <div class="pe-field pe-field--spaced">
                                <label for="approveNotes">Approval note (optional)</label>
                                <input id="approveNotes" name="reviewNotes" type="text" maxlength="1000" placeholder="Verified residency and MCIR record">
                            </div>
                            @if(packet.hasPossibleDuplicate() && !packet.hasExactStateIdConflict())
                                <label class="pe-check pe-field--spaced">
                                    <input type="checkbox" name="confirmedNotDuplicate" value="true"> Confirmed this is a new student, not a duplicate
                                </label>
                            @endif
                            <button type="submit" class="app-button app-button--main" disabled="${!packet.hasRequiredChecklistComplete() || packet.hasExactStateIdConflict()}">Approve &amp; enroll into SIS</button>
                        </form>

                        <form method="post" action="/pre-enrollment/${packet.id()}/request-info" class="pe-decision-form">
                            @template.layout.csrf()
                            <div class="pe-inline-form">
                                <input name="reviewNotes" type="text" required placeholder="Missing utility bill or immunization waiver..." aria-label="Information needed">
                                <button type="submit" class="app-button app-button--standard">Request info</button>
                            </div>
                        </form>

                        <form method="post" action="/pre-enrollment/${packet.id()}/deny">
                            @template.layout.csrf()
                            <div class="pe-inline-form">
                                <input name="reviewNotes" type="text" required placeholder="Reason for denial (e.g., outside residency boundary)..." aria-label="Denial reason">
                                <button type="submit" class="app-button app-button--standard app-button--danger">Deny packet</button>
                            </div>
                        </form>
                    @else
                        <p class="b3c-note">Packet is finalized as <strong>${PreEnrollmentTaxonomy.packetStatusLabel(packet.status())}</strong>.</p>
                    @endif
                </div>
            </section>
        </div>

        <section class="b3c-box b3c-box--flush" aria-labelledby="pe-checklist-heading">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pe-checklist-heading">Verification checklist</h2>
                <span class="b3c-box__meta">Required items marked *</span>
            </div>
            <div class="b3c-box__scroll">
                <table class="b3c-table-wide">
                    <caption class="b3c-sr-only">Registration verification checklist</caption>
                    <thead>
                        <tr>
                            <th scope="col">Requirement</th>
                            <th scope="col">Status</th>
                            <th scope="col">Verified by</th>
                            <th scope="col">Update</th>
                        </tr>
                    </thead>
                    <tbody>
                        @for(var item : packet.checklist())
                            <tr>
                                <td>
                                    <strong>${item.label()}@if(item.requiredForEnrollment()) *@endif</strong>
                                    <div class="pe-item-desc">${item.description()}</div>
                                </td>
                                <td><span class="pe-badge pe-badge--${item.status()}">${PreEnrollmentTaxonomy.checklistStatusLabel(item.status())}</span></td>
                                <td>${item.verifiedByName() != null ? item.verifiedByName() : "—"}@if(item.notes() != null) · ${item.notes()}@endif</td>
                                <td>
                                    @if(!packet.isFinalized())
                                        <form method="post" action="/pre-enrollment/${packet.id()}/checklist" class="pe-inline-form">
                                            @template.layout.csrf()
                                            <input type="hidden" name="itemKey" value="${item.itemKey()}">
                                            <select name="status" aria-label="Status for ${item.label()}">
                                                @for(var entry : checklistStatuses.entrySet())
                                                    <option value="${entry.getKey()}" selected="${entry.getKey().equals(item.status())}">${entry.getValue()}</option>
                                                @endfor
                                            </select>
                                            <input name="notes" type="text" value="${item.notes() != null ? item.notes() : ""}" placeholder="Notes" aria-label="Notes for ${item.label()}">
                                            <button type="submit" class="app-button app-button--standard">Save</button>
                                        </form>
                                    @else
                                        Locked
                                    @endif
                                </td>
                            </tr>
                        @endfor
                    </tbody>
                </table>
            </div>
        </section>

        <section class="b3c-box" aria-labelledby="pe-docs-heading">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pe-docs-heading">Packet verification documents (<span class="b3c-num">${packetDocuments.size()}</span>)</h2>
                @if(packet.promotedStudentId() != null)
                    <a class="app-button app-button--text" href="/students/${packet.promotedStudentId()}/documents">Open cumulative folder</a>
                @else
                    <span class="b3c-box__meta">Transferred automatically to the student's cumulative folder on enrollment</span>
                @endif
            </div>
            <div class="b3c-box__body">
                @if(packetDocuments.isEmpty())
                    <p class="b3c-note">No verification proofs attached yet.</p>
                @else
                    <div class="b3c-box__scroll pe-guardians-table">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Uploaded packet verification documents</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Document</th>
                                    <th scope="col">Category</th>
                                    <th scope="col">Tier</th>
                                    <th scope="col">File</th>
                                    @if(packet.promotedStudentId() != null)
                                        <th scope="col">Folder</th>
                                    @endif
                                </tr>
                            </thead>
                            <tbody>
                                @for(var doc : packetDocuments)
                                    <tr>
                                        <td>
                                            <strong data-pii-blur>${doc.title()}</strong>
                                            @if(doc.documentDate() != null)
                                                <div class="pe-item-desc">Dated <span class="b3c-num">${doc.documentDate().toString()}</span></div>
                                            @endif
                                        </td>
                                        <td>${doc.categoryLabel()}</td>
                                        <td>
                                            <span class="pe-badge">${"tier3_confidential".equals(doc.confidentialityTier()) ? "Tier 3 · Confidential" : ("tier2_restricted".equals(doc.confidentialityTier()) ? "Tier 2 · Restricted" : "Tier 1 · Standard")}</span>
                                        </td>
                                        <td class="b3c-num"><span data-pii-blur>${doc.originalFilename()}</span> · ${doc.contentType()}</td>
                                        @if(packet.promotedStudentId() != null)
                                            <td><a class="app-button app-button--text" href="/students/${packet.promotedStudentId()}/documents?category=${doc.categoryKey()}">View in folder</a></td>
                                        @endif
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif

                @if(canUploadDocuments && !packet.isFinalized())
                    <form method="post" action="/pre-enrollment/${packet.id()}/documents" enctype="multipart/form-data" class="pe-form-grid">
                        @template.layout.csrf()
                        <div class="pe-field">
                            <label for="doc-cat">Document category</label>
                            <select id="doc-cat" name="categoryKey" required>
                                <option value="birth_certificate">Birth certificate (Tier 3)</option>
                                <option value="residency_proof">Proof of residency (Tier 2)</option>
                                <option value="immunization_record">Immunization record (Tier 2)</option>
                                <option value="home_language_survey">Home language survey (Tier 1)</option>
                                <option value="prior_school_records">Prior school records (Tier 1)</option>
                                <option value="custody_court_order">Custody / court order (Tier 3)</option>
                                <option value="cumulative_other">Other verification proof (Tier 1)</option>
                            </select>
                        </div>
                        <div class="pe-field">
                            <label for="doc-title">Document title</label>
                            <input id="doc-title" name="title" type="text" maxlength="200" placeholder="e.g., Certified Birth Certificate">
                        </div>
                        <div class="pe-field">
                            <label for="doc-date">Document date</label>
                            <input id="doc-date" name="documentDate" type="date">
                        </div>
                        <div class="pe-field">
                            <label for="doc-checklist">Link to checklist item (optional)</label>
                            <select id="doc-checklist" name="checklistItemId">
                                <option value="">None</option>
                                @for(var item : packet.checklist())
                                    <option value="${item.id()}">${item.label()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="pe-field pe-field--full">
                            <label for="doc-file">File (PDF, JPEG, PNG, or WebP · max 10 MB)</label>
                            <input id="doc-file" name="file" type="file" accept=".pdf,application/pdf,image/jpeg,image/png,image/webp" required>
                        </div>
                        <div class="pe-field pe-field--full">
                            <button type="submit" class="app-button app-button--standard">Attach verification document</button>
                        </div>
                    </form>
                @endif
            </div>
        </section>

        @if(!packetCustomForms.isEmpty())
            <section class="b3c-box" aria-labelledby="pe-custom-forms-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pe-custom-forms-heading">Custom district forms &amp; program opt-ins (<span class="b3c-num">${packetCustomForms.size()}</span>)</h2>
                </div>
                <div class="b3c-box__body">
                    @for(var cf : packetCustomForms)
                        <div class="pe-cf-card">
                            <div class="pe-cf-card__head">
                                <strong>${cf.formTitle()}</strong>
                                <span class="b3c-quiet">(${cf.category()} · v<span class="b3c-num">${cf.templateVersion()}</span>)</span>
                                @if(cf.optedIn())
                                    <span class="b3c-chip b3c-chip--ok">Opted in</span>
                                @else
                                    <span class="b3c-chip">Declined / skipped</span>
                                @endif
                                @if(cf.promotedSubmissionId() != null)
                                    <span class="b3c-chip b3c-chip--ok">Saved to student record</span>
                                @endif
                            </div>
                            @if(cf.optedIn() && !cf.answers().isEmpty())
                                <dl class="pe-dl">
                                    @for(var ans : cf.answers())
                                        <dt>${ans.label()}</dt>
                                        <dd>${ans.displayValue()}</dd>
                                    @endfor
                                    @if(cf.signedName() != null && !cf.signedName().isBlank())
                                        <dt>Electronic signature</dt>
                                        <dd data-pii-blur>${cf.signedName()}</dd>
                                    @endif
                                </dl>
                            @endif
                        </div>
                    @endfor
                </div>
            </section>
        @endif

        <section class="b3c-box" aria-labelledby="pe-guardians-heading">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pe-guardians-heading">Parents &amp; guardians (<span class="b3c-num">${packet.guardians().size()}</span>)</h2>
            </div>
            <div class="b3c-box__body">
                @if(packet.guardians().isEmpty())
                    <p class="b3c-note">No guardians attached yet.</p>
                @else
                    <div class="b3c-box__scroll pe-guardians-table">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Pre-enrollment guardians</caption>
                        <thead>
                            <tr>
                                <th scope="col">Name</th>
                                <th scope="col">Relationship</th>
                                <th scope="col">Contact</th>
                                <th scope="col">Language / Rights</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for(var g : packet.guardians())
                                <tr>
                                    <td><strong data-pii-blur>${g.fullName()}</strong></td>
                                    <td>${g.relationship()}</td>
                                    <td>
                                        <span class="b3c-num" data-pii-blur>${g.phoneMobile() != null ? g.phoneMobile() : "—"}</span>
                                        @if(g.email() != null) · <span data-pii-blur>${g.email()}</span>@endif
                                    </td>
                                    <td>
                                        ${g.preferredLanguage() != null ? g.preferredLanguage() : "English"}
                                        @if(g.interpreterNeeded()) · Interpreter needed@endif
                                        @if(g.educationalRights()) · Ed. rights@endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                    </div>
                @endif

                @if(!packet.isFinalized())
                    <form method="post" action="/pre-enrollment/${packet.id()}/guardians" class="pe-form-grid">
                        @template.layout.csrf()
                        <div class="pe-field">
                            <label for="g-first">First name</label>
                            <input id="g-first" name="firstName" type="text" required maxlength="100" data-pii-blur>
                        </div>
                        <div class="pe-field">
                            <label for="g-last">Last name</label>
                            <input id="g-last" name="lastName" type="text" required maxlength="100" data-pii-blur>
                        </div>
                        <div class="pe-field">
                            <label for="g-rel">Relationship</label>
                            <input id="g-rel" name="relationship" type="text" value="Father" maxlength="50">
                        </div>
                        <div class="pe-field">
                            <label for="g-phone">Mobile phone</label>
                            <input id="g-phone" name="phoneMobile" type="text" maxlength="30" data-pii-blur>
                        </div>
                        <div class="pe-field">
                            <label for="g-email">Email</label>
                            <input id="g-email" name="email" type="email" maxlength="320" data-pii-blur>
                        </div>
                        <div class="pe-field">
                            <label for="g-lang">Preferred language</label>
                            <input id="g-lang" name="preferredLanguage" type="text" value="English" maxlength="50">
                        </div>
                        <div class="pe-field pe-field--full">
                            <button type="submit" class="app-button app-button--standard">Add guardian</button>
                        </div>
                    </form>
                @endif
            </div>
        </section>
    `
)
