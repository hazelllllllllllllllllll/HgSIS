@import org.hydrogen.domain.ai.AiAvailability
@import org.hydrogen.domain.ai.AiDistrictSettings
@import org.hydrogen.web.ai.AiDrawerController.SettingsForm
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param AiDistrictSettings settings
@param AiAvailability availability
@param SettingsForm form
@param String error
@param String notice
<%-- AI settings: the detected runtime posture, then the configuration form. Every field name is unchanged. --%>
@template.layout.b3c_shell(
    pageTitle = "AI settings",
    heading = "AI settings",
    districtName = districtName,
    schoolName = "District administration",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Roles",
    stepper = @`<span class="b3c-list-meta"><b>${availability.available() ? "Enabled" : "Disabled"}</b></span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/ai">@template.layout.icon(name = "auto_awesome")Open Ask AI</a>`,
    pivots = @`
        @template.layout.pivot(label = "Roles and permissions", href = "/district/roles")
        @template.layout.pivot(label = "AI settings", href = "/district/ai-settings", current = true)
        @template.layout.pivot(label = "Custom fields", href = "/district/custom-fields")
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/ai.css">
        <div class="ai-page">
            @if (error != null)
                <p class="sx-problems" role="alert">${error}</p>
            @endif
            @if (notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <section class="b3c-box" aria-labelledby="ai-posture-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="ai-posture-title">Runtime and Zero Data Retention posture</h2><span class="b3c-box__meta">${districtName}</span></div>
                <dl class="ai-facts">
                    <dt>Provider JAR</dt>
                    <dd>${availability.providerPresent() ? "Installed (" + availability.detectedProviderId() + ")" : "Not installed"}</dd>
                    <dt>Provider ZDR status</dt>
                    <dd>${availability.providerZdrVerified() ? "Verified" : "Unverified"}</dd>
                    <dt>District ZDR status</dt>
                    <dd>${settings.zdrStatus()}</dd>
                    <dt>Operational status</dt>
                    <dd>${availability.reason()}</dd>
                </dl>
                <p class="b3c-note ai-gap">Districts that omit the AI provider JAR from disk run with zero AI code loaded, and Ask AI stays unavailable.</p>
            </section>

            <section class="b3c-box" aria-labelledby="ai-config-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="ai-config-title">Configuration</h2><span class="b3c-box__meta">ZDR status is read from the installed provider; it cannot be typed in</span></div>
                <form method="post" action="/district/ai-settings">
                    @template.layout.csrf()
                    <div class="ai-config">
                        <label for="ai-enabled">Enable Ask AI</label>
                        <div><input id="ai-enabled" name="enabled" type="checkbox" value="true" checked="${form.enabled()}"></div>
                        <label for="ai-provider-id">Provider ID</label>
                        <div><input id="ai-provider-id" name="providerId" type="text" maxlength="64" value="${form.providerId()}"></div>
                        <label for="ai-aws-region">Cloud region</label>
                        <div><input id="ai-aws-region" name="awsRegion" type="text" maxlength="32" value="${form.awsRegion()}"></div>
                        <label for="ai-daily-cap">Daily token cap</label>
                        <div><input id="ai-daily-cap" name="dailyTokenCap" type="number" min="0" value="${form.dailyTokenCap()}"></div>
                        <label for="ai-monthly-budget">Monthly budget (cents)</label>
                        <div><input id="ai-monthly-budget" name="monthlyBudgetCents" type="number" min="0" value="${form.monthlyBudgetCents()}"></div>
                        <label for="ai-hourly-cap">Per-user hourly cap</label>
                        <div><input id="ai-hourly-cap" name="perUserHourlyCap" type="number" min="0" value="${form.perUserHourlyCap()}"></div>
                        <label for="ai-haiku-why">Enable short explanations</label>
                        <div><input id="ai-haiku-why" name="haikuWhyEnabled" type="checkbox" value="true" checked="${form.haikuWhyEnabled()}"></div>
                    </div>
                    <div class="ai-form-actions"><button type="submit" class="app-button app-button--main">Save AI settings</button></div>
                </form>
            </section>
        </div>
    `
)
