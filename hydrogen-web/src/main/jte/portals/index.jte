@import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView
@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalHomeView home
@param PortalChromeModel portalChrome = null
@param boolean feesEnabled = false
@param boolean dataConfirmationEnabled = false
@param boolean dataConfirmationBannerOpen = false
@param int dataConfirmationPendingCount = 0
@param String dataConfirmationSchoolYear = null
@param boolean publicOlrEnabled = false
@param int pendingEnrollmentApplications = 0
@template.layout.portal_shell(
    pageTitle = home.primaryRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = home.primaryRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal",
    studentViewer = home.primaryRole() == ViewerRole.STUDENT,
    main = @`
        !{boolean isStudent = home.primaryRole() == ViewerRole.STUDENT;
          boolean singleActiveChild = home.linkedStudents().size() == 1 && home.linkedStudents().getFirst().allowed();}
        <div class="pt-context">
            <div class="pt-context__identity">
                <h1 class="pt-title">${isStudent ? "Welcome back" : "Your family"}</h1>
                <p class="pt-ids">Grades, attendance, and school updates</p>
            </div>
        </div>

        @if (!isStudent && dataConfirmationBannerOpen)
            <section class="b3c-banner b3c-banner--info" aria-labelledby="confirm-banner-title">
                <div class="pt-strip-bar">
                    <div class="pt-strip-bar__info">
                        @template.layout.icon(name = "verified")
                        <div>
                            <h2 class="b3c-box__title" id="confirm-banner-title">Annual data confirmation is open</h2>
                            <p class="b3c-quiet">
                                We ask families to review contact details, address, emergency pickup contacts, and permissions
                                @if (dataConfirmationSchoolYear != null && !dataConfirmationSchoolYear.isBlank()) for <span class="b3c-num">${dataConfirmationSchoolYear}</span>@endif.
                                <strong class="b3c-num">${dataConfirmationPendingCount}</strong>
                                ${dataConfirmationPendingCount == 1 ? "child still needs" : "children still need"} confirmation.
                            </p>
                        </div>
                    </div>
                    <a class="app-button app-button--main" href="/portal/confirm">@template.layout.icon(name = "verified")Review &amp; confirm</a>
                </div>
            </section>
        @endif

        @if (home.linkedStudents().isEmpty())
            <section class="b3c-box" aria-labelledby="linked-empty-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="linked-empty-title">Linked students</h2>
                </div>
                <p class="b3c-box__empty">No active student links are available on this account.</p>
            </section>
        @elseif (singleActiveChild)
            !{var child = home.linkedStudents().getFirst();}
            <section class="pt-child-card" aria-labelledby="spotlight-student-name">
                <div class="pt-child-card__head">
                    <div>
                        <h2 class="pt-child-card__name" id="spotlight-student-name" data-pii-blur>${child.displayName()}</h2>
                        <p class="pt-child-card__meta">
                            Grade <b class="b3c-num">${child.gradeLevel() != null && !child.gradeLevel().isBlank() ? child.gradeLevel() : "—"}</b>
                            · ${child.schoolName()}
                            · ID <b class="b3c-num" data-pii-blur>${child.sisId()}</b>
                        </p>
                    </div>
                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                </div>
                <div class="pt-quick-links" aria-label="Jump directly to section">
                    <a class="app-button app-button--main" href="/portal/students/${child.studentId()}">@template.layout.icon(name = "grid_view")Open Portal</a>
                    @if (child.canViewGrades())
                        <a class="app-button app-button--standard" href="/portal/students/${child.studentId()}/academics">@template.layout.icon(name = "school")${isStudent ? "My Classes" : "Academics"}</a>
                    @endif
                    @if (child.canViewAttendance())
                        <a class="app-button app-button--standard" href="/portal/students/${child.studentId()}/attendance">@template.layout.icon(name = "event_available")${isStudent ? "Attendance" : "Attendance & Dismissal"}</a>
                    @endif
                    <a class="app-button app-button--standard" href="/portal/students/${child.studentId()}/household">@template.layout.icon(name = "payments")Meals, Fees &amp; Devices</a>
                    <a class="app-button app-button--standard" href="/portal/students/${child.studentId()}/support">@template.layout.icon(name = "assignment_ind")${isStudent && child.adultStudent() ? "Privacy & Support" : "Health & Support"}</a>
                </div>
            </section>
        @else
            <ul class="pt-child-grid" aria-label="Linked students">
                @for (var card : home.linkedStudents())
                    @if (card.allowed())
                        <li class="pt-child-card">
                            <div class="pt-child-card__head">
                                <div>
                                    <h2 class="pt-child-card__name" data-pii-blur>${card.displayName()}</h2>
                                    <p class="pt-child-card__meta">
                                        Grade <b class="b3c-num">${card.gradeLevel() != null && !card.gradeLevel().isBlank() ? card.gradeLevel() : "—"}</b>
                                        · ${card.schoolName()}
                                    </p>
                                    <p class="pt-child-card__meta">
                                        ID <b class="b3c-num" data-pii-blur>${card.sisId()}</b>
                                        @if (card.relationship() != null && !card.relationship().isBlank()) · ${card.relationship()}@endif
                                    </p>
                                </div>
                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                            </div>
                            <div class="pt-child-card__actions">
                                <a class="app-button app-button--main" href="/portal/students/${card.studentId()}">Open Portal</a>
                            </div>
                        </li>
                    @else
                        <li class="pt-child-card pt-child-card--locked">
                            <div class="pt-child-card__head">
                                <div>
                                    <h2 class="pt-child-card__name" data-pii-blur>${card.displayName()}</h2>
                                    <p class="pt-child-card__meta">FERPA transfer of rights at age 18 — student must grant consent to share records.</p>
                                </div>
                            </div>
                            <div class="pt-child-card__actions">
                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "lock")Locked · Age 18 · Adult Consent Required</span>
                            </div>
                        </li>
                    @endif
                @endfor
            </ul>
        @endif

        <section class="b3c-box" aria-labelledby="household-actions-title">
            <div class="pt-strip-bar">
                <div class="pt-strip-bar__info">
                    @template.layout.icon(name = "verified")
                    <h2 class="b3c-box__title" id="household-actions-title">${isStudent ? "Account & security" : "Household quick actions"}</h2>
                </div>
                <div class="pt-quick-links">
                    @if (!isStudent && (publicOlrEnabled || pendingEnrollmentApplications > 0))
                        <a class="app-button app-button--standard" href="/portal/enroll">
                            @template.layout.icon(name = "person_add")Enroll a new student@if (pendingEnrollmentApplications > 0) (<span class="b3c-num">${pendingEnrollmentApplications}</span> pending)@endif
                        </a>
                    @endif
                    @if (!isStudent)
                        <a class="app-button app-button--standard" href="/portal/conferences">@template.layout.icon(name = "calendar_month")Parent-Teacher Conferences</a>
                    @endif
                    @if (!isStudent && dataConfirmationEnabled)
                        <a class="app-button app-button--standard" href="/portal/confirm">@template.layout.icon(name = "verified")Annual data confirmation</a>
                    @endif
                    @if (!isStudent && feesEnabled)
                        <a class="app-button app-button--standard" href="/portal/fees">@template.layout.icon(name = "payments")Pay fees for all children</a>
                    @endif
                    <a class="app-button app-button--standard" href="/account/security">@template.layout.icon(name = "verified")Passkeys &amp; sign-in security</a>
                </div>
            </div>
        </section>
    `
)
