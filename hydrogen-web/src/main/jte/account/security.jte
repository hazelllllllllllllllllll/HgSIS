@param org.hydrogen.web.account.AccountSecurityPage page
!{var passkeyWord = page.activePasskeyCount() == 1 ? "active passkey" : "active passkeys";}
@if (page.portalOnly())
    @template.layout.portal_shell(
        pageTitle = "Account security",
        districtName = page.districtName(),
        privacyBlurred = page.privacyBlurred(),
        currentPath = "/account/security",
        portalChrome = page.portalChrome(),
        portalLabel = page.accountScopeLabel(),
        studentViewer = page.studentViewer(),
        extraCss = "/css/passkeys.css",
        main = @`
            <div class="pt-context">
                <div class="pt-context__identity">
                    <h1 class="pt-title">Account security</h1>
                    <p class="pt-ids"><b class="b3c-num">${page.activePasskeyCount()}</b> ${passkeyWord} · ${page.mfaSummaryLabel()}</p>
                </div>
                <div class="pt-quick-links">
                    <a class="app-button app-button--text" href="/portal">@template.layout.icon(name = "arrow_back")Back to portal</a>
                </div>
            </div>
            @template.account.security_main(page = page)
        `
    )
@else
    @template.layout.b3c_shell(
        pageTitle = "Account Settings · Security & Sign-In",
        districtName = page.districtName(),
        schoolName = page.accountScopeLabel(),
        privacyBlurred = page.privacyBlurred(),
        currentPath = "/account/security",
        activeModule = "Home",
        heading = "Account Settings",
        stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.activePasskeyCount()}</b> ${passkeyWord} · ${page.mfaSummaryLabel()}</span>`,
        headerActions = @`
            @if (page.canManageDistrictPasskeys())
                <a class="app-button app-button--standard" href="/district/security/passkeys">@template.layout.icon(name = "admin_panel_settings")District Passkeys</a>
            @endif
        `,
        pivots = @`@template.account.settings_pivots(activeTab = "security")`,
        extraCss = "/css/passkeys.css",
        main = @`@template.account.security_main(page = page)`
    )
@endif
