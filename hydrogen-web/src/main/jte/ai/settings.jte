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
@template.layout.b3c_shell(
    pageTitle = "AI settings",
    districtName = districtName,
    schoolName = "District administration",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Roles",
    stepper = @`<span class="b3c-list-meta"><b>${availability.available() ? "Enabled" : "Disabled"}</b></span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/district/roles">Roles and permissions</a></li>
            <li><span class="b3c-tree-item is-active" aria-current="page">AI settings</span></li>
            <li><a class="b3c-tree-item" href="/district/custom-fields">Custom fields</a></li>
        </ul>
    `,
    main = @`
        <h1 class="b3c-name">AI settings</h1>
        @if (error != null)
            <p class="b3c-flag b3c-flag-warn" role="alert">${error}</p>
        @endif
        @if (notice != null)
            <p class="b3c-flag" role="status">${notice}</p>
        @endif

        <div class="b3c-sec-head">
            <span>@template.layout.icon(name = "admin_panel_settings")Runtime and Zero Data Retention posture</span>
            <span class="b3c-sec-meta">${districtName}</span>
        </div>
        <table class="b3c-table">
            <caption class="b3c-sr-only">Detected AI provider and ZDR posture</caption>
            <tbody>
                <tr>
                    <th scope="row">Provider JAR</th>
                    <td>${availability.providerPresent() ? "Installed (" + availability.detectedProviderId() + ")" : "Not installed"}</td>
                </tr>
                <tr>
                    <th scope="row">Provider ZDR status</th>
                    <td>${availability.providerZdrVerified() ? "Verified" : "Unverified"}</td>
                </tr>
                <tr>
                    <th scope="row">District ZDR status</th>
                    <td>${settings.zdrStatus()}</td>
                </tr>
                <tr>
                    <th scope="row">Operational status</th>
                    <td>${availability.reason()}</td>
                </tr>
            </tbody>
        </table>

        <div class="b3c-sec-head">
            <span>@template.layout.icon(name = "build")Configuration</span>
            <span class="b3c-sec-meta">Fails closed unless ZDR is verified_none</span>
        </div>
        <form method="post" action="/district/ai-settings">
            @template.layout.csrf()
            <table class="b3c-table">
                <tbody>
                    <tr>
                        <th scope="row"><label for="ai-enabled">Enable Ask AI</label></th>
                        <td><input id="ai-enabled" name="enabled" type="checkbox" value="true" checked="${form.enabled()}"></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="ai-zdr-status">District ZDR status</label></th>
                        <td>
                            <select id="ai-zdr-status" name="zdrStatus">
                                <option value="unverified" selected="${"unverified".equals(form.zdrStatus())}">unverified</option>
                                <option value="verified_none" selected="${"verified_none".equals(form.zdrStatus())}">verified_none</option>
                                <option value="blocked" selected="${"blocked".equals(form.zdrStatus())}">blocked</option>
                                <option value="error" selected="${"error".equals(form.zdrStatus())}">error</option>
                            </select>
                        </td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="ai-provider-id">Provider ID</label></th>
                        <td><input id="ai-provider-id" name="providerId" type="text" maxlength="64" value="${form.providerId()}"></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="ai-aws-region">Cloud region</label></th>
                        <td><input id="ai-aws-region" name="awsRegion" type="text" maxlength="32" value="${form.awsRegion()}"></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="ai-daily-cap">Daily token cap</label></th>
                        <td><input id="ai-daily-cap" name="dailyTokenCap" type="number" min="0" value="${form.dailyTokenCap()}"></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="ai-monthly-budget">Monthly budget (cents)</label></th>
                        <td><input id="ai-monthly-budget" name="monthlyBudgetCents" type="number" min="0" value="${form.monthlyBudgetCents()}"></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="ai-hourly-cap">Per-user hourly cap</label></th>
                        <td><input id="ai-hourly-cap" name="perUserHourlyCap" type="number" min="0" value="${form.perUserHourlyCap()}"></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="ai-haiku-why">Enable short explanations</label></th>
                        <td><input id="ai-haiku-why" name="haikuWhyEnabled" type="checkbox" value="true" checked="${form.haikuWhyEnabled()}"></td>
                    </tr>
                </tbody>
            </table>
            <button type="submit" class="b3c-primary">Save AI settings</button>
        </form>
    `,
    rail = @`
        <a class="b3c-primary" href="/ai">Open Ask AI</a>
        <h2 class="b3c-act-head">Separable JAR</h2>
        <p class="b3c-note">
            Districts that omit the AI provider JAR from disk run with zero AI code loaded and Ask AI remains unavailable.
        </p>
    `
)
