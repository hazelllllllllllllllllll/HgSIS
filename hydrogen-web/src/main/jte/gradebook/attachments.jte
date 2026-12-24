@import java.util.List
@import org.hydrogen.domain.grading.gradebook.GradebookCalculator
@import org.hydrogen.domain.grading.gradebook.GradebookModels.AssignmentRecord
@import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionGradebookView
@import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.AttachmentMetadata
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SectionGradebookView view
@param AssignmentRecord selectedAssignment
@param List<AttachmentMetadata> files
@param boolean canEdit
@param String notice
@param String error
!{var sec = view.section();}
!{var period = view.selectedPeriod();}
!{var periodLocked = period != null && period.isLocked();}
!{var readOnly = !canEdit || periodLocked;}
!{var periodQuery = period != null ? "?gradingPeriodId=" + period.id() : "";}
!{var periodIdParam = period != null ? Long.toString(period.id()) : "";}
@template.layout.b3c_shell(
    pageTitle = "Assignment Attachments · " + sec.courseCode() + " §" + sec.sectionNumber(),
    districtName = districtName,
    schoolName = sec.teachingBuildingName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Gradebook",
    heading = "Assignment attachments",
    stepper = @`
        <span class="b3c-list-meta">
            <b>${sec.courseCode()}</b> §${sec.sectionNumber()}
            @if (sec.periodCode() != null) · Period <b class="b3c-num">${sec.periodCode()}</b>@endif
            @if (period != null) · ${period.code()}@endif
        </span>
    `,
    headerActions = @`
        <a class="app-button app-button--standard" href="/gradebook/sections/${sec.sectionId()}${periodQuery}">
            @template.layout.icon(name = "arrow_back")Back to gradebook
        </a>
    `,
    extraCss = "/css/students.css,/css/gradebook.css,/css/gradebook_seating.css",
    main = @`
        <div class="gbs-page">
            @if (error != null)
                <div class="gbs-banner gbs-banner--danger" role="alert">
                    <div class="gbs-banner__body">
                        @template.layout.icon(name = "error")
                        <div>
                            <p class="gbs-banner__title">We couldn't finish that attachment change</p>
                            <p class="gbs-banner__text">${error}</p>
                        </div>
                    </div>
                </div>
            @elseif (notice != null)
                <div class="gbs-banner gbs-banner--ok" role="status">
                    <div class="gbs-banner__body">
                        @template.layout.icon(name = "check_circle")
                        <div>
                            <p class="gbs-banner__title">${notice}</p>
                        </div>
                    </div>
                </div>
            @endif

            @if (view.assignments().isEmpty() || selectedAssignment == null)
                <section class="b3c-box">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">No assignments in this grading period</h2>
                    </div>
                    <p class="b3c-note">Create an assignment in this grading period before uploading handouts or rubrics.</p>
                </section>
            @else
                <form method="get" action="/gradebook/sections/${sec.sectionId()}/attachments" class="b3c-filter">
                    @if (period != null)
                        <input type="hidden" name="gradingPeriodId" value="${period.id()}">
                    @endif
                    <div class="app-field">
                        <label for="gbs-att-assignment">Assignment</label>
                        <select id="gbs-att-assignment" name="assignmentId" class="app-field__select">
                            @for (var asgn : view.assignments())
                                <option value="${asgn.id()}" selected="${asgn.id() == selectedAssignment.id()}">
                                    ${asgn.title()} (${GradebookCalculator.formatCompact(asgn.pointsPossible())} pts)
                                </option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">Load</button>
                </form>

                @if (!readOnly)
                    <section class="b3c-box" aria-labelledby="gbs-att-upload-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="gbs-att-upload-title">
                                @template.layout.icon(name = "upload_file")Upload attachment
                            </h2>
                            <span class="b3c-box__meta">${selectedAssignment.title()}</span>
                        </div>
                        <form method="post" enctype="multipart/form-data"
                              action="/gradebook/sections/${sec.sectionId()}/assignments/${selectedAssignment.id()}/attachments"
                              class="gbs-form-grid">
                            @template.layout.csrf()
                            <input type="hidden" name="gradingPeriodId" value="${periodIdParam}">

                            <div class="app-field gbs-form-grid__full">
                                <label for="gbs-att-file">Select file</label>
                                <input id="gbs-att-file" name="file" type="file" class="app-field__input"
                                       accept=".pdf,.png,.jpg,.jpeg,.txt,.docx" required>
                                <p class="gbs-field-hint">Allowed formats: PDF, PNG, JPEG, TXT, or DOCX · up to 2 MB per file (verified by file signature).</p>
                            </div>

                            <div class="app-check gbs-form-grid__full">
                                <input type="hidden" name="visibleToPortal" value="false">
                                <input id="gbs-att-portal" class="app-check__input" type="checkbox" name="visibleToPortal" value="true" checked="checked">
                                <label for="gbs-att-portal">Visible in Student and Parent Portal (when the assignment is published)</label>
                            </div>

                            <div class="gbs-form-actions">
                                <button type="submit" class="app-button app-button--main">
                                    @template.layout.icon(name = "upload_file")Upload attachment
                                </button>
                            </div>
                        </form>
                    </section>
                @endif

                <section class="b3c-box b3c-box--flush" aria-labelledby="gbs-att-list-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="gbs-att-list-title">
                            @template.layout.icon(name = "folder")Attached files
                        </h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${files.size()}</span> ${files.size() == 1 ? "file" : "files"}</span>
                    </div>

                    @if (files.isEmpty())
                        <p class="b3c-box__empty">No files attached to ${selectedAssignment.title()} yet.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Attached files">
                            <table class="b3c-table-wide gbs-stack">
                                <caption class="b3c-sr-only">Attachments for ${selectedAssignment.title()}</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">File</th>
                                        <th scope="col">Format</th>
                                        <th scope="col" class="b3c-table-wide__num">Size</th>
                                        <th scope="col">Visibility</th>
                                        <th scope="col">Uploaded by</th>
                                        <th scope="col">Actions</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var f : files)
                                        <tr>
                                            <th scope="row" data-label="File">
                                                @if ("pdf".equalsIgnoreCase(f.fileKind()))
                                                    @template.layout.icon(name = "picture_as_pdf")
                                                @else
                                                    @template.layout.icon(name = "description")
                                                @endif
                                                ${f.fileName()}
                                            </th>
                                            <td data-label="Format">${f.displayKindLabel()}</td>
                                            <td data-label="Size" class="b3c-table-wide__num b3c-num">${f.formattedSize()}</td>
                                            <td data-label="Visibility">
                                                @if (f.visibleToPortal())
                                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Portal visible</span>
                                                @else
                                                    <span class="b3c-chip">Teacher only</span>
                                                @endif
                                            </td>
                                            <td data-label="Uploaded by">${f.uploadedByName()}</td>
                                            <td data-label="Actions" class="b3c-table-wide__actions">
                                                <a class="app-button app-button--standard" href="/gradebook/attachments/${f.id()}">
                                                    @template.layout.icon(name = "download")Download
                                                </a>
                                                @if (!readOnly)
                                                    <form method="post" action="/gradebook/attachments/${f.id()}/delete" class="gbs-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="gradingPeriodId" value="${periodIdParam}">
                                                        <input type="hidden" name="assignmentId" value="${selectedAssignment.id()}">
                                                        <button type="submit" class="app-button app-button--danger">
                                                            @template.layout.icon(name = "delete")Delete
                                                        </button>
                                                    </form>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            @endif
        </div>
    `
)
