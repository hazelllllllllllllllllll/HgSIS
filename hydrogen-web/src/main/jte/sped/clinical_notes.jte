@import java.util.List
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.sped.ClinicalNote
@import org.hydrogen.domain.sped.SupportPlan
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param SupportPlan plan
@param List<ClinicalNote> notes
@param boolean canCreateNotes
@param String notice
<%-- Tier 3 opened: the dark head says what this is and who sees it, then the notes the person asked to open. The
     title, body and author keep data-pii-blur. --%>
@template.layout.b3c_shell(
    pageTitle = "Clinical Notes · " + student.displayName(),
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    stepper = @`
        <a class="b3c-step" href="/students/${student.id()}/sped?planId=${plan.id()}">‹ Back to ${plan.planTypeLabel()} Plan</a>
    `,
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
            actions = @`<a class="app-button app-button--standard" href="/students/${student.id()}/sped/plans/${plan.id()}/clinical-notes/pdf">@template.layout.icon(name = "download")Download Packet with Clinical Addendum</a>`
        )
    `,
    pivots = @`
        @template.layout.student_pivots(studentId = student.id(), current = "")
        @template.layout.pivot(label = "Plans", href = "/students/" + student.id() + "/sped?planId=" + plan.id(), current = true)
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/sped.css">
        <div class="tier-page">
            @if (notice != null && !notice.isBlank())
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <div class="tier-grid tier-grid--solo">
                <section class="tier tier--3" aria-labelledby="tier-3-title">
                    <div class="tier__head">
                        <p class="tier__kicker">@template.layout.icon(name = "lock")Tier 3 of 3 · Restricted</p>
                        <h2 class="tier__title" id="tier-3-title">Clinical notes</h2>
                        <p class="tier__who"><b>Seen by:</b> the named clinician and the SpEd director only. Notes are encrypted before they are stored, and are left out of the standard IEP and 504 packets. Plan #${plan.id()}.</p>
                    </div>
                    <div class="tier__body">
                        @if (notes.isEmpty())
                            <p class="tier-empty">No clinical notes recorded for this support plan.</p>
                        @else
                            <section class="b3c-box b3c-box--flush" aria-label="Clinical notes">
                                <div class="b3c-box__scroll">
                                    <table class="b3c-table-wide">
                                        <caption class="b3c-sr-only">Clinical notes on this plan</caption>
                                        <thead>
                                            <tr>
                                                <th scope="col">Type</th>
                                                <th scope="col">Title</th>
                                                <th scope="col">Note content</th>
                                                <th scope="col">Author</th>
                                                <th scope="col" class="b3c-table-wide__num">Key version</th>
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for (var note : notes)
                                                <tr>
                                                    <td><span class="b3c-chip">${note.noteTypeLabel()}</span></td>
                                                    <td class="admin-list__name"><span data-pii-blur>${note.title()}</span></td>
                                                    <td><span data-pii-blur>${note.bodyPlaintext()}</span></td>
                                                    <td><span data-pii-blur>${note.authorName() != null ? note.authorName() : "—"}</span></td>
                                                    <td class="b3c-table-wide__num b3c-num">${note.kekVersion()}</td>
                                                </tr>
                                            @endfor
                                        </tbody>
                                    </table>
                                </div>
                            </section>
                        @endif
                    </div>
                    <div class="tier__foot"><span>AES-256-GCM encrypted at rest</span></div>
                </section>
            </div>

            @if (canCreateNotes)
                <div class="b3c-sec-head">
                    <span>Add an encrypted clinical note</span>
                    <span class="b3c-sec-meta">Plaintext is encrypted before it is saved</span>
                </div>
                <div class="tier-manage">
                    <form method="post" action="/students/${student.id()}/sped/plans/${plan.id()}/clinical-notes" class="sx-form-block">
                        @template.layout.csrf()
                        <label for="cn-type">Note Type</label>
                        <select id="cn-type" name="noteType" required>
                            <option value="psych_eval">Psychological Evaluation</option>
                            <option value="clinical">Clinical Note</option>
                            <option value="meeting_notes">Confidential Meeting Notes</option>
                            <option value="behavior_plan">Behavior Support Assessment</option>
                        </select>
                        <label for="cn-title">Title</label>
                        <input id="cn-title" type="text" name="title" maxlength="200" required aria-describedby="cn-title-help">
                        <p id="cn-title-help" class="b3c-note">Titles appear in lists and logs. Use a neutral label such as "Fall evaluation summary" and put no clinical details or diagnoses in the title.</p>
                        <label for="cn-body">Confidential Body</label>
                        <textarea id="cn-body" name="bodyPlaintext" rows="5" required></textarea>
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "lock") Encrypt &amp; Save Note</button>
                    </form>
                </div>
            @endif
        </div>
    `
)
