@param org.hydrogen.web.account.AccountSecurityPage page
@if (page.canManageDistrictPasskeys())
    @template.layout.b3c_shell(
        pageTitle = "Account security",
        districtName = page.districtName(),
        schoolName = page.accountScopeLabel(),
        privacyBlurred = page.privacyBlurred(),
        currentPath = "/account/security",
        activeModule = "Home",
        heading = "Account security",
        stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.activePasskeyCount()}</b> active passkey(s) · ${page.mfaSummaryLabel()}</span>`,
        pivots = @`
            @template.layout.pivot(label = "my security", href = "/account/security", current = true)
            @template.layout.pivot(label = "district passkeys", href = "/district/security/passkeys", current = false)
        `,
        main = @`@template.account.security_main(page = page)`
    )
@else
    @template.layout.b3c_shell(
        pageTitle = "Account security",
        districtName = page.districtName(),
        schoolName = page.accountScopeLabel(),
        privacyBlurred = page.privacyBlurred(),
        currentPath = "/account/security",
        activeModule = "Home",
        heading = "Account security",
        stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.activePasskeyCount()}</b> active passkey(s) · ${page.mfaSummaryLabel()}</span>`,
        main = @`@template.account.security_main(page = page)`
    )
@endif
