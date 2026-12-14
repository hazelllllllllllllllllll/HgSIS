@import java.util.List
@import java.util.Map
@import org.hydrogen.web.api.OAuthController.ScopeLine
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String clientName
@param List<ScopeLine> scopeLines
@param Map<String, String> hiddenFields
@template.layout.b3c_shell(
    pageTitle = "Authorize Application",
    districtName = districtName,
    schoolName = "Hydrogen SIS",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Home",
    heading = "Authorize Application",
    stepper = @`<span class="b3c-sec-meta">Sign-in verified</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><span class="b3c-tree-item is-active" aria-current="page">Authorize</span></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            <div class="b3c-sec-head">
                <span>@template.layout.icon(name = "lock")Allow <strong>${clientName}</strong> to access your account?</span>
                <span class="b3c-sec-meta">Only approve applications you trust</span>
            </div>
            <p class="b3c-note">This application is asking to:</p>
            <ul class="b3c-tree-list">
                @for (var line : scopeLines)
                    <li><span class="b3c-tree-item"><strong>${line.scope()}</strong> · ${line.description()}</span></li>
                @endfor
            </ul>
            <p class="b3c-note">It will see only the records your own role already permits. You can revoke access later.</p>
            <form method="post" action="/oauth/authorize" class="sx-form">
                @template.layout.csrf()
                @for (var field : hiddenFields.entrySet())
                    <input type="hidden" name="${field.getKey()}" value="${field.getValue()}">
                @endfor
                <button type="submit" name="decision" value="approve" class="b3c-primary">Approve</button>
                <button type="submit" name="decision" value="deny" class="b3c-secondary">Deny</button>
            </form>
        </div>
    `,
    rail = @`
        <p class="b3c-note">Approving sends a one-time code to the application's registered address.</p>
    `
)
