@import java.util.List
@import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext
@import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassRosterStudent
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param ClassHeaderContext header
@param List<ClassRosterStudent> roster
@param boolean deskMode
@param String deskModeHref
!{
    boolean showSupport = deskMode && !privacyBlurred;
    String safeRosterUrl = "/classes/" + header.sectionId() + "/roster";
}
<%-- Roster & Support Tab (/classes/{sectionId}/roster):
     Projection-Safe Default mode hides all individual confidential support flags (IEP, 504, Health Alert, EL).
     Private Desk Mode (?deskMode=1) is server-side locked OFF whenever Privacy Mode (Privacy Blur) is active. --%>
@template.layout.b3c_shell(
    pageTitle = "Roster & Support · " + header.courseCode() + " §" + header.sectionNumber(),
    districtName = districtName,
    schoolName = header.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Classes",
    linkModuleCrumb = false,
    heading = null,
    stepper = @`
        <span class="b3c-list-meta">
            <b class="b3c-num">${roster.size()}</b> ${roster.size() == 1 ? "enrolled student" : "enrolled students"}
        </span>
    `,
    recordHeader = @`
        @template.classes.class_header(
            header = header,
            activeTab = "roster",
            showDeskModeToggle = true,
            deskMode = showSupport,
            privacyBlurred = privacyBlurred,
            deskModeHref = deskModeHref
        )
    `,
    pivots = @`
        @template.classes.class_pivots(
            header = header,
            activeTab = "roster"
        )
    `,
    extraCss = "/css/class_workspace.css",
    main = @`
        <div class="cls-page" data-cls-roster data-desk-mode="${showSupport ? "true" : "false"}">
            @if (showSupport)
                <div class="cls-banner cls-banner--warn cls-desk-banner" role="status" data-cls-desk-banner>
                    <div class="cls-banner__body">
                        @template.layout.icon(name = "warning")
                        <div>
                            <p class="cls-banner__title">Private Desk Mode is active — hide before projecting or sharing your screen.</p>
                            <p class="cls-banner__text">Showing authorized student support flags and classroom accommodations only. Switch back to Projection-Safe mode before sharing your screen.</p>
                        </div>
                    </div>
                    <div class="cls-banner__actions">
                        <a class="app-button app-button--standard" href="/sped/accommodations/my-receipts">
                            @template.layout.icon(name = "receipt_long")Accommodation Receipts
                        </a>
                        <a class="app-button app-button--standard" href="${safeRosterUrl}">
                            @template.layout.icon(name = "lock")Exit Desk Mode
                        </a>
                    </div>
                </div>
            @else
                <div class="cls-info-bar" data-cls-safe-bar>
                    <div class="cls-info-bar__text">
                        @template.layout.icon(name = "verified")
                        <span>
                            <strong>Projection-Safe view active.</strong>
                            Individual IEP, 504, Health, and EL indicators are hidden from this roster table.
                            @if (privacyBlurred)
                                Privacy Mode is on, so Private Desk Mode stays locked.
                            @endif
                        </span>
                    </div>
                    <div class="cls-info-bar__actions">
                        <a class="app-button app-button--standard" href="/sped/accommodations/my-receipts">
                            @template.layout.icon(name = "receipt_long")Accommodation Receipts
                        </a>
                        <a class="app-button app-button--standard" href="/classes/${header.sectionId()}/print/roster">
                            @template.layout.icon(name = "article")Print Roster
                        </a>
                    </div>
                </div>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="cls-roster-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cls-roster-heading">
                        @template.layout.icon(name = "groups")Class Roster
                    </h2>
                    <span class="b3c-box__meta">
                        <span class="b3c-num">${roster.size()}</span> ${roster.size() == 1 ? "student" : "students"}
                    </span>
                </div>

                @if (roster.isEmpty())
                    <p class="b3c-box__empty">No active students are currently enrolled in this section.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide cls-table">
                            <caption class="b3c-sr-only">Students enrolled in ${header.courseTitle()}</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Local ID</th>
                                    <th scope="col">State ID</th>
                                    <th scope="col">Birthday</th>
                                    <th scope="col">Seat</th>
                                    <th scope="col">Current Grade</th>
                                    <th scope="col">Guardian</th>
                                    @if (showSupport)
                                        <th scope="col">Support Flags</th>
                                    @endif
                                    <th scope="col" class="b3c-table-wide__actions">Record</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var s : roster)
                                    <tr>
                                        <th scope="row" data-label="Student">
                                            <div class="cls-student-cell">
                                                <span class="cls-avatar" aria-hidden="true">
                                                    @if (s.hasPhoto() && s.photoUrl() != null && !s.photoUrl().isBlank())
                                                        <img class="cls-avatar__img" src="${s.photoUrl()}" alt="" data-photo-fallback>
                                                    @endif
                                                    <span class="cls-avatar__initials">${s.initials()}</span>
                                                </span>
                                                <span class="cls-student-cell__text">
                                                    <a class="cls-student-link" href="/students/${s.studentId()}/record" data-pii-blur>${s.displayName()}</a>
                                                    <span class="cls-student-cell__sub">
                                                        @if (s.preferredName() != null && !s.preferredName().isBlank())
                                                            <span>Goes by <span data-pii-blur>${s.preferredName()}</span></span>
                                                        @endif
                                                        @if (s.gradeLevel() != null && !s.gradeLevel().isBlank())
                                                            <span>Grade <span class="b3c-num">${s.gradeLevel()}</span></span>
                                                        @endif
                                                    </span>
                                                </span>
                                            </div>
                                        </th>
                                        <td class="b3c-num" data-label="Local ID">
                                            <span data-pii-blur>${s.localId() != null ? s.localId() : "—"}</span>
                                        </td>
                                        <td class="b3c-num" data-label="State ID">
                                            <span data-pii-blur>${s.stateId() != null ? s.stateId() : "—"}</span>
                                        </td>
                                        <td class="b3c-num" data-label="Birthday">
                                            <span data-pii-blur>${s.dateOfBirth() != null ? s.dateOfBirth() : "—"}</span>
                                        </td>
                                        <td class="b3c-num" data-label="Seat">
                                            @if (s.seatCode() != null && !s.seatCode().isBlank())
                                                <span class="b3c-chip">${s.seatCode()}</span>
                                            @else
                                                <span class="cls-quiet">Unseated</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num" data-label="Current Grade">
                                            @if (s.currentPercent() != null || s.currentLetter() != null)
                                                <strong>@if (s.currentLetter() != null)${s.currentLetter()} @endif@if (s.currentPercent() != null)${s.currentPercent()}%@endif</strong>
                                            @else
                                                <span class="cls-quiet">—</span>
                                            @endif
                                        </td>
                                        <td data-label="Guardian">
                                            @if (s.guardianSummary() != null && !s.guardianSummary().isBlank())
                                                <span data-pii-blur>${s.guardianSummary()}</span>
                                            @else
                                                <span class="cls-quiet">Not on file</span>
                                            @endif
                                        </td>
                                        @if (showSupport)
                                            <td data-label="Support Flags">
                                                @if (s.hasIep() || s.has504() || s.hasHealthAlert() || s.hasEl())
                                                    <div class="cls-support-flags" data-cls-support-flags>
                                                        @if (s.hasIep())
                                                            <span class="cls-flag cls-flag--plan" data-cls-flag="iep">IEP</span>
                                                        @endif
                                                        @if (s.has504())
                                                            <span class="cls-flag cls-flag--plan" data-cls-flag="504">504</span>
                                                        @endif
                                                        @if (s.hasHealthAlert())
                                                            <span class="cls-flag cls-flag--health" data-cls-flag="health">Health Alert</span>
                                                        @endif
                                                        @if (s.hasEl())
                                                            <span class="cls-flag cls-flag--el" data-cls-flag="el">EL</span>
                                                        @endif
                                                    </div>
                                                    @if (s.accommodationSummary() != null && !s.accommodationSummary().isBlank())
                                                        <p class="cls-accom-summary" data-cls-accom-summary>${s.accommodationSummary()}</p>
                                                    @endif
                                                    @if (s.hasIep() || s.has504())
                                                        <a class="cls-inline-link" href="/sped/accommodations/my-receipts">View accommodation receipt</a>
                                                    @endif
                                                @else
                                                    <span class="cls-quiet">None</span>
                                                @endif
                                            </td>
                                        @endif
                                        <td class="b3c-table-wide__actions" data-label="Record">
                                            <a class="app-button app-button--standard" href="/students/${s.studentId()}/record">Profile</a>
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
