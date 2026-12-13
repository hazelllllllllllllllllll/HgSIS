@import org.hydrogen.domain.portals.PortalAccessService.AccessStatus
@import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView
@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalHomeView home
!{var portalLabel = home.primaryRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal";}
@template.layout.b3c_shell(
    pageTitle = portalLabel,
    districtName = districtName,
    schoolName = portalLabel,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Home",
    heading = portalLabel,
    stepper = @`<span class="b3c-sec-meta">${home.linkedStudents().size()} student record(s)</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item is-active" href="/portal" aria-current="page">@template.layout.icon(name = "family_restroom")Overview</a></li>
            @for (var st : home.linkedStudents())
                @if (st.allowed())
                    <li><a class="b3c-tree-item" href="/portal/students/${st.studentId()}"><span data-pii-blur>${st.displayName()}</span></a></li>
                @else
                    <li><span class="b3c-tree-item" aria-disabled="true"><span data-pii-blur>${st.displayName()}</span> (Locked)</span></li>
                @endif
            @endfor
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            <div class="b3c-sec-head">
                <span>@template.layout.icon(name = "groups")Linked Students</span>
                <span class="b3c-sec-meta">Published academic standing and attendance</span>
            </div>

            @if (home.linkedStudents().isEmpty())
                <p class="b3c-note">No active student links are available on this account.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Student ID</th>
                                <th scope="col">Grade</th>
                                <th scope="col">School</th>
                                <th scope="col">Relationship</th>
                                <th scope="col">Portal Status</th>
                                <th scope="col">Action</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var card : home.linkedStudents())
                                <tr>
                                    <td><strong data-pii-blur>${card.displayName()}</strong></td>
                                    <td class="b3c-num"><span data-pii-blur>${card.sisId()}</span></td>
                                    <td>${card.gradeLevel() != null ? card.gradeLevel() : "Not on file"}</td>
                                    <td>${card.schoolName()}</td>
                                    <td>${card.relationship() != null ? card.relationship() : "Linked"}</td>
                                    <td>
                                        @if (card.accessStatus() == AccessStatus.AGE_18_CONSENT_REQUIRED)
                                            <span class="b3c-flag b3c-flag-warn">@template.layout.icon(name = "lock")Age 18 · Adult Consent Required</span>
                                        @else
                                            <span class="b3c-flag">@template.layout.icon(name = "check")Active</span>
                                        @endif
                                    </td>
                                    <td>
                                        @if (card.allowed())
                                            <a class="b3c-act-link" href="/portal/students/${card.studentId()}">Open Portal</a>
                                        @else
                                            <span class="b3c-sec-meta">FERPA transfer of rights at age 18</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </div>
    `,
    rail = @`
        <h2 class="b3c-act-head">Account</h2>
        <p class="b3c-note"><strong data-pii-blur>${home.viewerDisplayName()}</strong></p>
        @if (home.safeViewerEmail() != null)
            <p class="b3c-note" data-pii-blur>${home.safeViewerEmail()}</p>
        @endif
        @if (home.safeViewerPhone() != null)
            <p class="b3c-note" data-pii-blur>${home.safeViewerPhone()}</p>
        @endif
    `
)
