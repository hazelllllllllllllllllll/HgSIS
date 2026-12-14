@import org.hydrogen.web.integrations.IntegrationPageModels.SetupPageModel
@param SetupPageModel page
@template.layout.b3c_shell(
    pageTitle = "Set up " + page.banner().displayName(),
    districtName = page.districtName(),
    schoolName = "District administration",
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Integrations",
    heading = null,
    stepper = @`<span class="b3c-list-meta">Service onboarding</span>`,
    recordHeader = @`
        @template.integrations.brand_banner(
            service = page.banner(),
            asPageHeading = true,
            canSyncRun = false,
            canManage = false
        )
    `,
    main = @`
        <link rel="stylesheet" href="/css/integrations.css">
        <div class="int-page">
            <ol class="int-steps" aria-label="Onboarding steps">
                <li class="int-steps__item" aria-current="step">1 · Verify credentials &amp; SPI readiness</li>
                <li class="int-steps__item">2 · Choose schools &amp; scope</li>
                <li class="int-steps__item">3 · Dry-run preview &amp; enable</li>
            </ol>

            @if (page.requiresPluginJar() && !page.pluginJarInstalled())
                <div class="int-banner int-banner--warn" role="status">
                    <div>
                        <p class="int-banner__title">Plugin JAR not installed</p>
                        <p class="int-banner__text">Place the signed connector JAR (${page.pluginJarFileName()}) in the deployment plugin folder to enable live mode. Simulator dry-run remains available.</p>
                    </div>
                </div>
            @endif

            @if (page.error() != null)
                <div class="int-banner int-banner--danger" role="alert">
                    <div>
                        <p class="int-banner__title">${page.error()}</p>
                    </div>
                </div>
            @endif

            <div class="b3c-cols">
                <section class="b3c-box" aria-labelledby="int-setup-form-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="int-setup-form-title">Connect ${page.banner().displayName()}</h2>
                        <span class="b3c-box__meta">Simulator-first default</span>
                    </div>

                    @if (page.canManage())
                        <form method="post" action="/integrations/${page.banner().serviceKey()}/connect" class="int-form-grid">
                            @template.layout.csrf()
                            <div class="app-field int-form-grid__full">
                                <label class="app-field__label" for="int-setup-url">Endpoint URL (optional for simulator)</label>
                                <input class="app-field__input" id="int-setup-url" name="endpointUrl" type="url"
                                       placeholder="https://partner.example.org/api">
                                <p class="int-field-hint">HTTPS required; private network, loopback, and metadata hosts are blocked.</p>
                            </div>

                            <div class="app-field int-form-grid__full">
                                <label class="app-field__label" for="int-setup-mode">Transport mode</label>
                                <select class="app-field__select" id="int-setup-mode" name="transportMode">
                                    <option value="simulator" selected>Simulator / dry-run (recommended first)</option>
                                    <option value="live" disabled="${page.requiresPluginJar() && !page.pluginJarInstalled()}">Live production${page.requiresPluginJar() && !page.pluginJarInstalled() ? " (requires signed JAR)" : ""}</option>
                                    <option value="csv_manual">Manual CSV / XML</option>
                                </select>
                            </div>

                            <div class="int-secret int-form-grid__full">
                                <div class="int-secret__head">
                                    <label class="app-field__label" for="int-setup-secret">API access token or signing secret (write-only)</label>
                                    <span class="b3c-chip"><span class="b3c-dot" aria-hidden="true"></span>Not set</span>
                                </div>
                                @if (page.canCredentials())
                                    <input class="app-field__input" id="int-setup-secret" name="secretValue" type="password"
                                           value="" autocomplete="new-password" spellcheck="false"
                                           placeholder="Optional for simulator; required before switching to live">
                                    <p class="int-field-hint">Encrypted with AES-256-GCM using district and service AAD binding.</p>
                                @else
                                    <p class="int-field-hint">Credential entry requires the <strong>integrations.credentials</strong> permission.</p>
                                @endif
                            </div>

                            <fieldset class="app-field int-form-grid__full">
                                <legend class="app-field__label">Enabled schools</legend>
                                <div class="app-check-boxes">
                                    @for (var school : page.schools())
                                        <label class="app-check">
                                            <input class="app-check__input" type="checkbox" name="schoolIds" value="${school.schoolId()}" checked>
                                            <span>${school.schoolName()}</span>
                                        </label>
                                    @endfor
                                </div>
                            </fieldset>

                            <div class="int-form-actions">
                                <a class="app-button app-button--standard" href="/integrations">Cancel</a>
                                <button type="submit" class="app-button app-button--main">Save &amp; run dry-run test</button>
                            </div>
                        </form>
                    @else
                        <p class="b3c-quiet">Connecting new external services requires the <strong>integrations.manage</strong> permission.</p>
                    @endif
                </section>

                <aside class="b3c-box" aria-labelledby="int-before-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="int-before-title">Before you connect</h2>
                    </div>
                    <dl class="sis-kv">
                        <div>
                            <dt>SPI module</dt>
                            <dd><code class="int-spi-tag">${page.spiModuleName()}</code></dd>
                        </div>
                        <div>
                            <dt>Plugin readiness</dt>
                            <dd>
                                @if (!page.requiresPluginJar())
                                    <span class="b3c-chip b3c-chip--ok"><span class="b3c-dot" aria-hidden="true"></span>Built-in module</span>
                                @elseif (page.pluginJarInstalled())
                                    <span class="b3c-chip b3c-chip--ok"><span class="b3c-dot" aria-hidden="true"></span>Signed JAR verified</span>
                                @else
                                    <span class="b3c-chip b3c-chip--alert"><span class="b3c-dot" aria-hidden="true"></span>Plugin JAR not installed</span>
                                @endif
                            </dd>
                        </div>
                        <div>
                            <dt>Data shared</dt>
                            <dd>${String.join("; ", page.sharedData())}</dd>
                        </div>
                        <div>
                            <dt>Withheld by default</dt>
                            <dd>${String.join("; ", page.withheldData())}</dd>
                        </div>
                    </dl>
                </aside>
            </div>
        </div>
    `
)
