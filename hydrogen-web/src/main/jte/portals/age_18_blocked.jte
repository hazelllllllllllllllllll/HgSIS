@param String districtName
@param boolean privacyBlurred
@param String currentPath
<%-- The blocked card: one flat box that says why, in plain words. It names no student and carries no record. --%>
@template.layout.b3c_shell(
    pageTitle = "Adult Student Consent Required",
    districtName = districtName,
    schoolName = "Family Portal",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Home",
    heading = "FERPA Age-18 Transfer of Rights",
    stepper = @`<a class="b3c-step" href="/portal">‹ Back to Family Portal</a>`,
    headerActions = @`<a class="app-button app-button--standard" href="/portal">Return to Portal</a>`,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/portals.css">
        <div class="pt-page">
            <section class="b3c-box pt-card pt-card--blocked" aria-labelledby="blocked-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="blocked-title">@template.layout.icon(name = "lock") Access restricted under FERPA</h2><span class="b3c-box__meta">Adult student consent required</span></div>
                <p>
                    Under the Family Educational Rights and Privacy Act (FERPA), educational record rights transfer
                    directly to the student on their 18th birthday. Guardian portal access to grades, assignments,
                    and attendance is blocked unless an active adult consent waiver is on file.
                </p>
            </section>
        </div>
    `
)
