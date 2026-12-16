@import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumBlueprintView
@import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumConsoleSnapshot
@import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumSettingsView
@import org.hydrogen.domain.consortium.ConsortiumModels.EntityKind
@import org.hydrogen.domain.consortium.ConsortiumModels.HostedDistrictView
@import org.hydrogen.web.consortium.ConsortiumConsoleController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param ConsortiumConsoleSnapshot snapshot
@param String notice = null
@param String error = null
!{
    ConsortiumSettingsView settings = snapshot.settings();
}

@template.layout.b3c_shell(
    pageTitle = "Regional Blueprints",
    districtName = districtName,
    schoolName = settings.consortiumName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Consortium Console",
    heading = "Regional Blueprints",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.consortium.pivots(activeTab = "blueprints")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/consortium">@template.layout.icon(name = "arrow_back")Hosted Districts</a>
        <a class="app-button app-button--main" href="#create-blueprint">@template.layout.icon(name = "add")Create Blueprint</a>
    `,
    main = @`
    <div class="con-page">
        @if (notice != null && !notice.isBlank())
            <div class="con-banner con-banner--ok" role="status" data-toast>
                <div class="con-banner__body">
                    @template.layout.icon(name = "check")
                    <div>
                        <p class="con-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="con-banner con-banner--danger" role="alert">
                <div class="con-banner__body">
                    @template.layout.icon(name = "warning")
                    <div>
                        <p class="con-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <section class="con-stack" aria-labelledby="con-bp-list-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="con-bp-list-title">Regional Blueprints &amp; Mapping Profile Bundles</h2>
                <span class="b3c-box__meta b3c-num">${snapshot.blueprints().size()} blueprints configured</span>
            </div>

            @if (snapshot.blueprints().isEmpty())
                <div class="b3c-box">
                    <p class="b3c-box__empty">No regional blueprints configured yet. Create a blueprint below to standardize terminology, modules, SSO, and import mapping bundles across districts.</p>
                </div>
            @else
                <div class="con-bp-grid">
                    @for (ConsortiumBlueprintView bp : snapshot.blueprints())
                        !{
                            String cardMod = switch (bp.entityKind()) {
                                case LEA -> "";
                                case PSA -> "con-bp-card--psa";
                                case ISD_CENTER -> "con-bp-card--center";
                                case CTE_CONSORTIUM -> "con-bp-card--cte";
                            };
                        }
                        <article class="b3c-box con-bp-card ${cardMod}">
                            <div class="b3c-box__head">
                                <h3 class="b3c-box__title">${bp.displayName()}</h3>
                                <span class="b3c-chip b3c-chip--info">${bp.entityKind().displayLabel()}</span>
                            </div>
                            @if (bp.description() != null && !bp.description().isBlank())
                                <p class="con-bp-card__desc">${bp.description()}</p>
                            @endif
                            <dl class="con-bp-card__meta">
                                <div>
                                    <dt>Assigned Districts</dt>
                                    <dd>${bp.assignedDistrictCount()}</dd>
                                </div>
                                <div>
                                    <dt>Default SSO</dt>
                                    <dd>${ConsortiumConsoleController.formatSsoProvider(bp.ssoProvider())}</dd>
                                </div>
                                <div>
                                    <dt>MiDataHub</dt>
                                    <dd>${bp.midatahubEnabled() ? "Enabled" : "Disabled"}</dd>
                                </div>
                                <div>
                                    <dt>Status</dt>
                                    <dd>${bp.active() ? "Active" : "Inactive"}</dd>
                                </div>
                            </dl>
                            <div class="con-bp-card__foot">
                                <code class="con-code">${bp.blueprintKey()}</code>
                                <span class="b3c-box__meta">Updated ${ConsortiumConsoleController.formatTimestamp(bp.updatedAt())}</span>
                            </div>
                        </article>
                    @endfor
                </div>
            @endif
        </section>

        <section class="b3c-box" aria-labelledby="con-bp-push-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="con-bp-push-title">Push Blueprint to Hosted District</h2>
                <span class="b3c-box__meta">Applies blueprint defaults and logs an auditable provisioning run</span>
            </div>
            @if (snapshot.districts().isEmpty() || snapshot.blueprints().isEmpty())
                <p class="b3c-box__empty">Register at least one hosted district and one blueprint to push configuration bundles.</p>
            @else
                <div class="con-stack">
                    @for (HostedDistrictView d : snapshot.districts())
                        <form method="post" action="/consortium/districts/${d.id()}/blueprint" class="con-script-card">
                            @template.layout.csrf()
                            <div class="con-script-card__copy">
                                <h3 class="con-script-card__title">@template.layout.icon(name = "school")${d.displayName()}</h3>
                                <p class="con-script-card__text">
                                    Current blueprint: <strong>${d.blueprintName() != null && !d.blueprintName().isBlank() ? d.blueprintName() : "None assigned"}</strong>
                                    · <code class="con-code">${d.hostname()}</code>
                                </p>
                            </div>
                            <div class="con-script-card__actions">
                                <label class="b3c-sr-only" for="bp-for-${d.id()}">Blueprint for ${d.displayName()}</label>
                                <select class="con-select" id="bp-for-${d.id()}" name="blueprintId" required>
                                    @for (ConsortiumBlueprintView bp : snapshot.blueprints())
                                        <option value="${bp.id()}" selected="${d.blueprintId() != null && d.blueprintId().longValue() == bp.id()}">${bp.displayName()}</option>
                                    @endfor
                                </select>
                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "send")Push Blueprint</button>
                            </div>
                        </form>
                    @endfor
                </div>
            @endif
        </section>

        <section class="b3c-box" id="create-blueprint" aria-labelledby="con-bp-create-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="con-bp-create-title">Create Regional Blueprint</h2>
                <span class="b3c-box__meta">Reusable terminology, enabled modules, SSO, and import mapping profile bundle</span>
            </div>
            <form method="post" action="/consortium/blueprints" class="con-stack">
                @template.layout.csrf()
                <div class="con-form-grid">
                    <label class="con-field">
                        <span class="con-field__label">Blueprint Name</span>
                        <input class="con-input" type="text" name="displayName" required maxlength="140" placeholder="e.g. Rural K-12 District Standard">
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Blueprint Key</span>
                        <input class="con-input" type="text" name="blueprintKey" required maxlength="64" placeholder="e.g. rural-k12-standard">
                        <span class="con-field__hint">Unique lowercase identifier (letters, digits, hyphens, underscores).</span>
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Target Entity Kind</span>
                        <select class="con-select" name="entityKind" required>
                            @for (EntityKind kind : EntityKind.values())
                                <option value="${kind.dbValue()}">${kind.displayLabel()}</option>
                            @endfor
                        </select>
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Default SSO Provider</span>
                        <select class="con-select" name="ssoProvider" required>
                            <option value="oidc_entra" selected="${"oidc_entra".equals(settings.defaultSsoProvider())}">Microsoft Entra ID (OIDC)</option>
                            <option value="oidc_google" selected="${"oidc_google".equals(settings.defaultSsoProvider())}">Google Workspace (OIDC)</option>
                            <option value="oidc_adfs" selected="${"oidc_adfs".equals(settings.defaultSsoProvider())}">ADFS / On-Premises OIDC</option>
                            <option value="passwordless_only" selected="${"passwordless_only".equals(settings.defaultSsoProvider())}">Email Passcode / Passkeys Only</option>
                        </select>
                    </label>
                    <label class="con-field con-form-grid--full">
                        <span class="con-field__label">Description</span>
                        <input class="con-input" type="text" name="description" maxlength="400" placeholder="Summary of school structure, grading terms, and shared regional defaults">
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Terminology JSON</span>
                        <textarea class="con-textarea con-code" name="terminologyJson" rows="3">{}</textarea>
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Enabled Modules JSON</span>
                        <textarea class="con-textarea con-code" name="modulesJson" rows="3">{}</textarea>
                    </label>
                    <label class="con-field con-form-grid--full">
                        <span class="con-field__label">Mapping Profiles Bundle JSON</span>
                        <textarea class="con-textarea con-code" name="mappingProfilesJson" rows="3">[]</textarea>
                        <span class="con-field__hint">Optional JSON array of regional legacy import mapping profiles bundled with this blueprint.</span>
                    </label>
                </div>

                <div class="con-checks-row">
                    <label class="con-check-label">
                        <input type="checkbox" name="midatahubEnabled" value="true" checked="${settings.defaultMidatahubEnabled()}">
                        <span>Enable MiDataHub integration by default</span>
                    </label>
                </div>

                <div class="con-form-actions">
                    <span class="con-field__hint">New blueprints are immediately selectable when registering or updating hosted districts.</span>
                    <div class="con-form-actions__group">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Create Regional Blueprint</button>
                    </div>
                </div>
            </form>
        </section>
    </div>
    `
)
