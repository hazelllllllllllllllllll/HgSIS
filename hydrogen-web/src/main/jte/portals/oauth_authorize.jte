@import java.util.List
@import java.util.Map
@import org.hydrogen.web.api.OAuthController.ScopeLine
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String clientName
@param List<ScopeLine> scopeLines
@param Map<String, String> hiddenFields
@param String clientLogoKey = null
@param String publisherName = null
@param String redirectHost = null
@param boolean verifiedDistrictApp = true
<%-- The consent card: Hydrogen ⇄ Partner App handshake, who is asking, what it may do, and the two answers. Approve is the one main button. --%>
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
        <link rel="stylesheet" href="/css/integrations.css">
        <div class="pt-page">
            <section class="b3c-box b3c-box--flush pt-card int-oauth-card" aria-labelledby="authorize-title">
                <div class="int-handshake" aria-label="Hydrogen SIS connecting to ${clientName}">
                    <div class="int-handshake__node">
                        @template.integrations.logo(key = "hydrogen", fallbackName = "Hydrogen SIS", size = "lg")
                        <span class="int-handshake__label">Hydrogen SIS</span>
                    </div>
                    <div class="int-handshake__bridge" aria-hidden="true">
                        <span class="int-handshake__line"></span>
                        <span class="int-handshake__lock">@template.layout.icon(name = "lock")</span>
                        <span class="int-handshake__line"></span>
                    </div>
                    <div class="int-handshake__node">
                        @template.integrations.logo(key = clientLogoKey, fallbackName = clientName, size = "lg")
                        <span class="int-handshake__label">${clientName}</span>
                    </div>
                </div>

                <div class="int-oauth-card__body">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="authorize-title">Allow <strong>${clientName}</strong> to access your account?</h2>
                        <span class="b3c-box__meta">Only approve applications you trust</span>
                    </div>

                    <div class="int-oauth-trust">
                        @if (verifiedDistrictApp)
                            <span class="b3c-chip b3c-chip--ok"><span class="b3c-dot" aria-hidden="true"></span>Verified district app</span>
                        @endif
                        @if (publisherName != null && !publisherName.isBlank())
                            <span class="b3c-quiet">Publisher: <strong>${publisherName}</strong></span>
                        @endif
                        @if (redirectHost != null && !redirectHost.isBlank())
                            <span class="b3c-quiet">Redirects to <code class="int-spi-tag">${redirectHost}</code></span>
                        @endif
                    </div>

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
                </div>
            </section>
        </div>
    `
)
