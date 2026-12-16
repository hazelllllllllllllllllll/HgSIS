@import java.util.List
@import org.hydrogen.domain.counseling.CounselingAccessService.StudentCounselingAccess
@import org.hydrogen.domain.counseling.CounselingModels.ConfidentialNoteMetadata
@import org.hydrogen.domain.counseling.CounselingModels.CounselingAccessGrantRecord
@import org.hydrogen.domain.counseling.CounselingModels.DecryptedConfidentialNote
@import org.hydrogen.domain.counseling.CounselingModels.ResolvedCounselor
@import org.hydrogen.domain.counseling.CounselingModels.StaffOption
@import org.hydrogen.domain.enrollment.Student
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentCounselingAccess access
@param ResolvedCounselor assignedCounselor = null
@param String edpHeaderStatus = "not_started"
@param boolean edpHeaderRequired = false
@param boolean decrypted = false
@param List<ConfidentialNoteMetadata> lockedNotes = List.of()
@param List<DecryptedConfidentialNote> decryptedNotes = List.of()
@param List<CounselingAccessGrantRecord> accessGrants = List.of()
@param List<StaffOption> counselors = List.of()
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Counseling · Confidential notes",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/students.css,/css/counseling.css",
    stepper = @`<a class="b3c-step" href="/students/${student.id()}/counseling">‹ Student counseling</a>`,
    recordHeader = @`
        @template.layout.student_header(
            displayName = student.displayName(),
            generationCode = student.generationCode(),
            sisId = student.sisId(),
            stateId = student.stateStudentId(),
            gradeLevel = student.gradeLevel(),
            schoolName = student.schoolName(),
            status = student.status(),
            statusLabel = student.statusLabel(),
            preferredName = student.preferredFirstName(),
            compact = true,
            extraMeta = @`
                @if (assignedCounselor != null)
                    Counselor <b data-pii-blur="true">${assignedCounselor.counselorName()}</b>
                @endif
            `
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), current = "counseling")`,
    main = @`
        <div class="cns-page cns-touch">
            @template.counseling.student_subnav(
                studentId = student.id(),
                current = "notes",
                canViewTier2 = access.canViewTier2(),
                canAccessTier3 = access.canAccessTier3()
            )

            <%-- Wave 6 Tier-3 Signature Teal Banner (#007278): reserved strictly for Tier-3 confidential notes. --%>
            <div class="cns-banner cns-banner--teal" role="note">
                <div>
                    <p class="cns-banner__title">Confidential counselor notes</p>
                    <p class="cns-banner__text">Encrypted at rest · every decrypt is logged · not visible to administrators, teachers, nurses or special education staff</p>
                </div>
            </div>

            @if (notice != null && !notice.isBlank())
                <div class="cns-banner cns-banner--ok" role="status"><p class="cns-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="cns-banner cns-banner--danger" role="alert"><p class="cns-banner__title">${error}</p></div>
            @endif

            <%-- Notes Box: Locked Metadata Default vs. On-Demand Decrypted POST View --%>
            <section class="b3c-box" aria-labelledby="cns-notes-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cns-notes-title">Notes</h2>
                    <div class="cns-box-head-actions">
                        <a class="app-button app-button--standard" href="/students/${student.id()}/counseling/notes/pdf" target="_blank">Print addendum (PDF)</a>
                        @if (!decrypted)
                            <form class="cns-inline-form" method="post" action="/students/${student.id()}/counseling/notes/decrypt">
                                @template.layout.csrf()
                                <button type="submit" class="app-button app-button--main">Decrypt and view notes</button>
                            </form>
                        @else
                            <a class="app-button app-button--standard" href="/students/${student.id()}/counseling/notes">Lock again</a>
                        @endif
                    </div>
                </div>

                @if (!decrypted)
                    @if (lockedNotes.isEmpty())
                        <p class="b3c-box__empty">No confidential counselor notes recorded for this student.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Locked confidential note metadata">
                            <table class="b3c-table-wide cns-stack">
                                <caption class="b3c-sr-only">Locked confidential note metadata</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Date</th>
                                        <th scope="col">Type</th>
                                        <th scope="col">Title</th>
                                        <th scope="col">Author</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var n : lockedNotes)
                                        !{String noteTypeLabel = n.noteType() == null || n.noteType().isBlank() ? "" : Character.toUpperCase(n.noteType().charAt(0)) + n.noteType().substring(1).replace('_', ' ');}
                                        <tr>
                                            <td class="b3c-num" data-label="Date">${n.createdAt().toString().substring(0, 10)}</td>
                                            <td data-label="Type">${noteTypeLabel}</td>
                                            <td data-label="Title" data-pii-blur="true">${n.title()}</td>
                                            <td data-label="Author" data-pii-blur="true">${n.authorName() != null ? n.authorName() : "—"}</td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                @else
                    @if (decryptedNotes.isEmpty())
                        <p class="b3c-box__empty">No confidential counselor notes recorded for this student.</p>
                    @else
                        <div class="cns-note-list">
                            @for (var n : decryptedNotes)
                                !{String decTypeLabel = n.noteType() == null || n.noteType().isBlank() ? "" : Character.toUpperCase(n.noteType().charAt(0)) + n.noteType().substring(1).replace('_', ' ');}
                                <article class="cns-note">
                                    <div class="cns-note__head">
                                        <h3 class="cns-note__title" data-pii-blur="true">${n.title()}</h3>
                                        <span class="b3c-quiet">
                                            <span class="b3c-num">${n.createdAt().toString().substring(0, 10)}</span>
                                            · ${decTypeLabel}
                                            · <span data-pii-blur="true">${n.authorName() != null ? n.authorName() : "Unknown"}</span>
                                        </span>
                                    </div>
                                    <p class="cns-note__body" data-pii-blur="true">${n.bodyPlaintext()}</p>
                                </article>
                            @endfor
                        </div>
                    @endif
                @endif
            </section>

            <%-- Add Confidential Note Box --%>
            <section class="b3c-box" aria-labelledby="cns-add-note-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cns-add-note-title">Add confidential note</h2>
                </div>
                <form class="cns-form-grid" method="post" action="/students/${student.id()}/counseling/notes">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="cn-type">Note type</label>
                        <select class="app-field__select" id="cn-type" name="noteType" required>
                            <option value="individual_session">Individual session</option>
                            <option value="crisis_risk_assessment">Crisis risk assessment</option>
                            <option value="family_sensitive">Sensitive family matter</option>
                            <option value="external_clinician_consult">External clinician consult</option>
                            <option value="mandated_report_log">Mandated report log</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cn-title">Title</label>
                        <input class="app-field__input" id="cn-title" name="title" type="text" maxlength="200" required>
                        <span class="cns-subline">Titles are visible in the audit log; keep them general.</span>
                    </div>
                    <div class="app-field cns-form-grid__full">
                        <label class="app-field__label" for="cn-body">Note</label>
                        <textarea class="app-field__input app-field__input--multiline" id="cn-body" name="body" rows="8" required></textarea>
                    </div>
                    <div class="cns-form-grid__full">
                        <button type="submit" class="app-button app-button--main">Encrypt and save</button>
                    </div>
                </form>
            </section>

            <%-- Explicit Per-Student Access Grants Box --%>
            <section class="b3c-box" aria-labelledby="cns-grants-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cns-grants-title">Access grants</h2>
                    <span class="b3c-box__meta">Explicit per-student delegation</span>
                </div>
                @if (accessGrants.isEmpty())
                    <p class="b3c-box__empty">No explicit per-student access grants are active.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Active access grants">
                        <table class="b3c-table-wide cns-stack">
                            <caption class="b3c-sr-only">Active per-student access grants</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Staff member</th>
                                    <th scope="col">Level</th>
                                    <th scope="col">Expires</th>
                                    <th scope="col">Reason</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var g : accessGrants)
                                    !{String grantLevelLabel = g.grantLevel() == null || g.grantLevel().isBlank() ? "" : Character.toUpperCase(g.grantLevel().charAt(0)) + g.grantLevel().substring(1).replace('_', ' ');}
                                    <tr>
                                        <td data-label="Staff member" data-pii-blur="true">${g.userName()}</td>
                                        <td data-label="Level">${grantLevelLabel}</td>
                                        <td class="b3c-num" data-label="Expires">${g.expiresAt() != null ? g.expiresAt().toString().substring(0, 10) : "No expiry"}</td>
                                        <td data-label="Reason">${g.reason()}</td>
                                        <td class="b3c-table-wide__actions" data-label="Actions">
                                            <form class="cns-inline-form" method="post" action="/students/${student.id()}/counseling/notes/grants/${g.id()}/revoke">
                                                @template.layout.csrf()
                                                <button type="submit" class="app-button app-button--text">Revoke</button>
                                            </form>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
                <details class="cns-disclosure">
                    <summary class="app-button app-button--standard">Grant access</summary>
                    <div class="cns-disclosure__panel">
                        <form class="cns-form-grid" method="post" action="/students/${student.id()}/counseling/notes/grants">
                            @template.layout.csrf()
                            <div class="app-field">
                                <label class="app-field__label" for="gr-user">Staff member</label>
                                <select class="app-field__select" id="gr-user" name="targetUserId" required>
                                    @for (var c : counselors)
                                        <option value="${c.userId()}">${c.displayName()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="gr-level">Grant level</label>
                                <select class="app-field__select" id="gr-level" name="grantLevel" required>
                                    <option value="confidential_notes">Confidential notes</option>
                                    <option value="counseling_desk">Counseling desk</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="gr-exp">Expires on (optional)</label>
                                <input class="app-field__input b3c-num" id="gr-exp" name="expiresOn" type="date">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="gr-reason">Reason</label>
                                <input class="app-field__input" id="gr-reason" name="reason" type="text" maxlength="300" required placeholder="Temporary caseload coverage">
                            </div>
                            <div class="cns-form-grid__full">
                                <button type="submit" class="app-button app-button--main">Save access grant</button>
                            </div>
                        </form>
                    </div>
                </details>
            </section>
        </div>
    `
)
