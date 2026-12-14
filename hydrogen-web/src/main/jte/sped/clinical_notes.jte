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
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/students/${student.id()}/sped?planId=${plan.id()}">Plan Overview</a></li>
            <li><a class="b3c-tree-item is-active" href="/students/${student.id()}/sped/plans/${plan.id()}/clinical-notes" aria-current="page">@template.layout.icon(name = "lock") Clinical Notes</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            @template.layout.student_header(
                displayName = student.displayName(),
                generationCode = student.generationCode(),
                sisId = student.sisId(),
                stateId = student.stateStudentId(),
                gradeLevel = student.gradeLevel(),
                schoolName = student.schoolName(),
                status = student.status(),
                statusLabel = student.statusLabel()
            )

            @if (notice != null && !notice.isBlank())
                <div class="b3c-flag" role="status">${notice}</div>
            @endif

            <div class="b3c-sec-head">
                <span>@template.layout.icon(name = "lock") Tier 3 Restricted Clinical Notes</span>
                <span class="b3c-sec-meta">AES-256-GCM envelope encrypted at rest · Plan #${plan.id()}</span>
            </div>
            <p class="b3c-note">Clinical and psychological evaluation notes are encrypted before database storage with row-bound authenticated data. They are excluded from standard IEP and 504 PDF packets.</p>

            @if (notes.isEmpty())
                <p class="b3c-note">No clinical notes recorded for this support plan.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">Type</th>
                                <th scope="col">Title</th>
                                <th scope="col">Note Content</th>
                                <th scope="col">Author</th>
                                <th scope="col">Key Version</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var note : notes)
                                <tr>
                                    <td><span class="b3c-flag">${note.noteTypeLabel()}</span></td>
                                    <td><strong><span data-pii-blur>${note.title()}</span></strong></td>
                                    <td><span data-pii-blur>${note.bodyPlaintext()}</span></td>
                                    <td><span data-pii-blur>${note.authorName() != null ? note.authorName() : "—"}</span></td>
                                    <td class="b3c-num">${note.kekVersion()}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif

            @if (canCreateNotes)
                <div class="b3c-sec-head">
                    <span>Add Encrypted Clinical Note</span>
                    <span class="b3c-sec-meta">Plaintext is encrypted before persistence</span>
                </div>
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
                    <button type="submit" class="b3c-primary">@template.layout.icon(name = "lock") Encrypt &amp; Save Note</button>
                </form>
            @endif
        </div>
    `,
    rail = @`
        <a class="b3c-primary sx-rail-primary" href="/students/${student.id()}/sped?planId=${plan.id()}">Back to Plan</a>
        <h2 class="b3c-act-head">Restricted Packet</h2>
        <ul class="b3c-act-list">
            <li>
                <a class="b3c-act-link" href="/students/${student.id()}/sped/plans/${plan.id()}/clinical-notes/pdf">
                    @template.layout.icon(name = "download") Download Packet with Clinical Addendum
                </a>
            </li>
        </ul>
    `
)
