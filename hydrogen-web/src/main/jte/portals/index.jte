@import org.hydrogen.domain.portals.PortalAccessService.AccessStatus
@import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView
@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalHomeView home
!{var portalLabel = home.primaryRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal";}
<%-- The family or student portal's front page: the linked students in one flat box. A child the person may open is a
     pivot and a row with an Open link; a child locked at age 18 is a row with the consent words and no link and no
     student number. Names, numbers and contact details keep data-pii-blur. --%>
@template.layout.b3c_shell(
    pageTitle = portalLabel,
    districtName = districtName,
    schoolName = portalLabel,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Home",
    heading = portalLabel,
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${home.linkedStudents().size()}</b> student record(s)</span>`,
    pivots = @`
        @template.layout.pivot(label = "Overview", href = "/portal", current = true)
        @for (var st : home.linkedStudents())
            @if (st.allowed())
                <a class="app-pivot" href="/portal/students/${st.studentId()}" data-pii-blur>${st.displayName()}</a>
            @endif
        @endfor
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/portals.css">
        <div class="pt-page">
            <section class="b3c-box b3c-box--flush" aria-labelledby="linked-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="linked-title">Linked students</h2><span class="b3c-box__meta">Published academic standing and attendance</span></div>
                @if (home.linkedStudents().isEmpty())
                    <p class="b3c-box__empty">No active student links are available on this account.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide pt-table">
                            <caption class="b3c-sr-only">Students linked to this account</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Student ID</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">School</th>
                                    <th scope="col">Relationship</th>
                                    <th scope="col">Portal status</th>
                                    <th scope="col"><span class="b3c-sr-only">Action</span></th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var card : home.linkedStudents())
                                    @if (card.allowed())
                                        <tr>
                                            <td class="admin-list__name" data-label="Student"><span data-pii-blur>${card.displayName()}</span></td>
                                            <td class="b3c-num" data-label="Student ID"><span data-pii-blur>${card.sisId()}</span></td>
                                            <td class="b3c-num" data-label="Grade">${card.gradeLevel() != null ? card.gradeLevel() : "Not on file"}</td>
                                            <td data-label="School">${card.schoolName()}</td>
                                            <td data-label="Relationship">${card.relationship() != null ? card.relationship() : "Linked"}</td>
                                            <td data-label="Portal status"><span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span></td>
                                            <td class="b3c-table-wide__actions" data-label="Action"><a class="app-button app-button--main" href="/portal/students/${card.studentId()}">Open Portal</a></td>
                                        </tr>
                                    @else
                                        <tr class="pt-table__locked">
                                            <td class="admin-list__name" data-label="Student"><span data-pii-blur>${card.displayName()}</span></td>
                                            <td colspan="6" data-label="Portal status">
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "lock")Locked · Age 18 · Adult Consent Required</span>
                                                <span class="b3c-quiet">FERPA transfer of rights at age 18</span>
                                            </td>
                                        </tr>
                                    @endif
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" aria-labelledby="account-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="account-title">Account</h2></div>
                <div class="pt-account-meta">
                    <p class="pt-account-line"><strong data-pii-blur>${home.viewerDisplayName()}</strong></p>
                    @if (home.safeViewerEmail() != null)
                        <p class="pt-account-line" data-pii-blur>${home.safeViewerEmail()}</p>
                    @endif
                    @if (home.safeViewerPhone() != null)
                        <p class="pt-account-line b3c-num" data-pii-blur>${home.safeViewerPhone()}</p>
                    @endif
                </div>
                <div class="pt-account-actions"><a class="app-button app-button--standard" href="/account/security">@template.layout.icon(name = "verified")Passkeys &amp; sign-in security</a></div>
            </section>
        </div>
    `
)
