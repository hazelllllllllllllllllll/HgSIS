@import java.util.List
@import java.util.Map
@import org.hydrogen.web.api.OAuthController.ScopeLine
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String clientName
@param List<ScopeLine> scopeLines
@param Map<String, String> hiddenFields
<%-- The consent card: who is asking, what it may do, and the two answers. Approve is the one main button. --%>
@template.layout.b3c_shell(
    pageTitle = "Authorize Application",
    districtName = districtName,
    schoolName = "Hydrogen SIS",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Home",
    heading = "Authorize Application",
    stepper = @`<span class="b3c-list-meta">Sign-in verified</span>`,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/portals.css">
        <div class="pt-page">
            <section class="b3c-box pt-card" aria-labelledby="authorize-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="authorize-title">@template.layout.icon(name = "lock") Allow <strong>${clientName}</strong> to access your account?</h2><span class="b3c-box__meta">Only approve applications you trust</span></div>
                <p>This application is asking to:</p>
                <ul class="pt-scopes">
                    @for (var line : scopeLines)
                        <li><strong>${line.scope()}</strong> · ${line.description()}</li>
                    @endfor
                </ul>
                <p>It will see only the records your own role already permits. You can revoke access later. Approving sends a one-time code to the application's registered address.</p>
                <form method="post" action="/oauth/authorize" class="pt-answers">
                    @template.layout.csrf()
                    @for (var field : hiddenFields.entrySet())
                        <input type="hidden" name="${field.getKey()}" value="${field.getValue()}">
                    @endfor
                    <button type="submit" name="decision" value="deny" class="app-button app-button--standard">Deny</button>
                    <button type="submit" name="decision" value="approve" class="app-button app-button--main">Approve</button>
                </form>
            </section>
        </div>
    `
)
