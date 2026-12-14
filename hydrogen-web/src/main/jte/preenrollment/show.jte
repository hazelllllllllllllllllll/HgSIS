@import java.util.Map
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
        <a class="app-button" href="/pre-enrollment">Back to queue</a>
        @if(packet.promotedStudentId() != null)
            <a class="app-button app-button--main" href="/students/${packet.promotedStudentId()}/record">Open student record</a>
        @endif
    `,
    main = @`
        <link rel="stylesheet" href="/css/preenrollment.css">
        @if(notice != null && !notice.isBlank())
            <div class="pe-banner pe-banner--ok" role="status">${notice}</div>
        @endif
        @if(error != null && !error.isBlank())
            <div class="pe-banner pe-banner--danger" role="alert">${error}</div>
        @endif

        @if(packet.promotedStudentId() != null)
            <div class="pe-banner pe-banner--ok" role="status">
                <strong>Enrolled in Hydrogen SIS.</strong>
                Student record created with SIS ID <strong class="b3c-num">${packet.promotedSisId()}</strong>.
                <a href="/students/${packet.promotedStudentId()}/record">View student profile</a>.
            </div>
        @endif

        @if(packet.hasExactStateIdConflict())
            <div class="pe-banner pe-banner--danger" role="alert">
                <strong>State student ID conflict:</strong> Another student already holds state ID <code>${packet.stateStudentId()}</code>. Promotion is blocked until resolved.
            </div>
        @elseif(packet.hasPossibleDuplicate())
            <div class="pe-banner pe-banner--warn" role="alert">
                <strong>Possible duplicate student detected:</strong>
                @if(!packet.inScopeDuplicates().isEmpty())
                    <ul style="margin:6px 0 0 18px;padding:0;">
                        @for(var dup : packet.inScopeDuplicates())
                            <li>
                                <a href="/students/${dup.studentId()}/record"><span data-pii-blur>${dup.lastName()}, ${dup.firstName()}</span></a>
                                (DOB <span data-pii-blur>${dup.birthDate() != null ? dup.birthDate().toString() : "—"}</span> · Grade ${dup.gradeLevel()} · ${dup.schoolName()} · ${dup.status()})
                            </li>
                        @endfor
                    </ul>
                @endif
                @if(packet.outOfScopeDuplicateSuspected())
                    <p style="margin:6px 0 0;">A matching student record may exist at another school in this district. Confirm this is a distinct student or coordinate with the district registrar.</p>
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
                        <dt>Grade level</dt><dd>${packet.gradeLevel()}</dd>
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
                        <p class="b3c-note" style="margin-top:0;"><strong>Latest note:</strong> ${packet.reviewNotes()}</p>
                    @endif
                    @if(!packet.isFinalized())
                        @if("draft".equals(packet.status()) || "info_requested".equals(packet.status()))
                            <form method="post" action="/pre-enrollment/${packet.id()}/submit" style="margin-bottom:12px;">
                                @template.layout.csrf()
                                <button type="submit" class="app-button">Mark submitted for review</button>
                            </form>
                        @endif

                        <form method="post" action="/pre-enrollment/${packet.id()}/approve" style="padding:10px;border:1px solid #d1d5db;margin-bottom:12px;">
                            @template.layout.csrf()
                            <h3 style="margin:0 0 8px;font-size:14px;">Approve &amp; enroll student</h3>
                            @if(!packet.hasRequiredChecklistComplete())
                                <p class="b3c-note" style="margin:0 0 8px;color:#92400e;">Verify or waive Proof of Residency, Birth Certificate, and Immunization below before enrolling.</p>
                            @endif
                            <div class="pe-field" style="margin-bottom:8px;">
                                <label for="approveNotes">Approval note (optional)</label>
                                <input id="approveNotes" name="reviewNotes" type="text" maxlength="1000" placeholder="Verified residency and MCIR record">
                            </div>
                            @if(packet.hasPossibleDuplicate() && !packet.hasExactStateIdConflict())
                                <label style="display:block;margin-bottom:8px;">
                                    <input type="checkbox" name="confirmedNotDuplicate" value="true"> Confirmed this is a new student, not a duplicate
                                </label>
                            @endif
                            <button type="submit" class="app-button app-button--main" disabled="${!packet.hasRequiredChecklistComplete() || packet.hasExactStateIdConflict()}">Approve &amp; enroll into SIS</button>
                        </form>

                        <form method="post" action="/pre-enrollment/${packet.id()}/request-info" style="margin-bottom:10px;">
                            @template.layout.csrf()
                            <div class="pe-inline-form">
                                <input name="reviewNotes" type="text" required placeholder="Missing utility bill or immunization waiver..." aria-label="Information needed">
                                <button type="submit" class="app-button">Request info</button>
                            </div>
                        </form>

                        <form method="post" action="/pre-enrollment/${packet.id()}/deny">
                            @template.layout.csrf()
                            <div class="pe-inline-form">
                                <input name="reviewNotes" type="text" required placeholder="Reason for denial (e.g., outside residency boundary)..." aria-label="Denial reason">
                                <button type="submit" class="app-button">Deny packet</button>
                            </div>
                        </form>
                    @else
                        <p class="b3c-note">Packet is finalized as <strong>${PreEnrollmentTaxonomy.packetStatusLabel(packet.status())}</strong>.</p>
                    @endif
                </div>
            </section>
        </div>

        <section class="b3c-box b3c-box--flush" aria-labelledby="pe-checklist-heading" style="margin-bottom:16px;">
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
                                    <div class="b3c-note" style="margin:2px 0 0;">${item.description()}</div>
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
                                            <button type="submit" class="app-button">Save</button>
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

        <section class="b3c-box" aria-labelledby="pe-guardians-heading">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pe-guardians-heading">Parents &amp; guardians (${packet.guardians().size()})</h2>
            </div>
            <div class="b3c-box__body">
                @if(packet.guardians().isEmpty())
                    <p class="b3c-note">No guardians attached yet.</p>
                @else
                    <table class="b3c-table-wide" style="margin-bottom:14px;">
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
                                        <span data-pii-blur>${g.phoneMobile() != null ? g.phoneMobile() : "—"}</span>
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
                @endif

                @if(!packet.isFinalized())
                    <form method="post" action="/pre-enrollment/${packet.id()}/guardians" class="pe-form-grid">
                        @template.layout.csrf()
                        <div class="pe-field">
                            <label for="g-first">First name</label>
                            <input id="g-first" name="firstName" type="text" required maxlength="100">
                        </div>
                        <div class="pe-field">
                            <label for="g-last">Last name</label>
                            <input id="g-last" name="lastName" type="text" required maxlength="100">
                        </div>
                        <div class="pe-field">
                            <label for="g-rel">Relationship</label>
                            <input id="g-rel" name="relationship" type="text" value="Father" maxlength="50">
                        </div>
                        <div class="pe-field">
                            <label for="g-phone">Mobile phone</label>
                            <input id="g-phone" name="phoneMobile" type="text" maxlength="30">
                        </div>
                        <div class="pe-field">
                            <label for="g-email">Email</label>
                            <input id="g-email" name="email" type="email" maxlength="320">
                        </div>
                        <div class="pe-field">
                            <label for="g-lang">Preferred language</label>
                            <input id="g-lang" name="preferredLanguage" type="text" value="English" maxlength="50">
                        </div>
                        <div class="pe-field pe-field--full">
                            <button type="submit" class="app-button">Add guardian</button>
                        </div>
                    </form>
                @endif
            </div>
        </section>
    `
)
