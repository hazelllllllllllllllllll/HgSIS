@param String districtName
@param boolean privacyBlurred
@param String currentPath
@template.layout.b3c_shell(
    pageTitle = "Adult Student Consent Required",
    districtName = districtName,
    schoolName = "Family Portal",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Home",
    heading = "FERPA Age-18 Transfer of Rights",
    stepper = @`<a class="b3c-step" href="/portal">‹ Back to Family Portal</a>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/portal">Overview</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            <div class="b3c-sec-head">
                <span>@template.layout.icon(name = "lock")Access Restricted Under FERPA</span>
                <span class="b3c-sec-meta">Adult student consent required</span>
            </div>
            <p class="b3c-note">
                Under the Family Educational Rights and Privacy Act (FERPA), educational record rights transfer
                directly to the student on their 18th birthday. Guardian portal access to grades, assignments,
                and attendance is blocked unless an active adult consent waiver is on file.
            </p>
        </div>
    `,
    rail = @`
        <a class="b3c-primary sx-rail-primary" href="/portal">Return to Portal</a>
    `
)
