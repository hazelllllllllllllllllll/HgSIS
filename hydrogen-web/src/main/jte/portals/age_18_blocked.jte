@param String districtName
@param boolean privacyBlurred
@param String currentPath
@template.layout.portal_shell(
    pageTitle = "Adult Student Consent Required",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = null,
    portalLabel = "Family Portal",
    studentViewer = false,
    main = @`
        <div class="pt-context">
            <div class="pt-context__identity">
                <h1 class="pt-title">FERPA Age-18 Transfer of Rights</h1>
                <p class="pt-ids">Adult student consent required</p>
            </div>
        </div>
        <section class="b3c-box pt-card pt-card--blocked" aria-labelledby="blocked-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="blocked-title">@template.layout.icon(name = "lock")Access restricted under FERPA</h2>
                <span class="b3c-box__meta">Adult student consent required</span>
            </div>
            <p>
                Under the Family Educational Rights and Privacy Act (FERPA), educational record rights transfer
                directly to the student on their 18th birthday. Guardian portal access to grades, assignments,
                and attendance is blocked unless an active adult consent waiver is on file.
            </p>
        </section>
        <div class="pt-quick-links">
            <a class="app-button app-button--standard" href="/portal">@template.layout.icon(name = "arrow_back")Return to Family Portal</a>
        </div>
    `
)
