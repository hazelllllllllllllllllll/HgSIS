@import java.util.List
@import org.hydrogen.domain.district.DistrictSettingsModels.AccentPreset
@import org.hydrogen.domain.district.DistrictSettingsModels.DistrictProfile
@import org.hydrogen.domain.district.DistrictSettingsModels.DistrictTerminology
@import org.hydrogen.domain.district.DistrictSettingsModels.SettingsOverviewMetrics
@import org.hydrogen.domain.district.DistrictSettingsModels.TerminologyOption
@import org.hydrogen.domain.enrollment.Problem
@import org.hydrogen.web.district.DistrictSettingsController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param SettingsOverviewMetrics metrics
@param DistrictProfile profile
@param DistrictTerminology terminology = DistrictTerminology.DEFAULT
@param List<TerminologyOption> buildingLabelPresets = org.hydrogen.domain.district.DistrictSettingsModels.BUILDING_LABEL_PRESETS
@param List<TerminologyOption> markingPeriodPresets = org.hydrogen.domain.district.DistrictSettingsModels.MARKING_PERIOD_PRESETS
@param List<String> localIdPresets = org.hydrogen.domain.district.DistrictSettingsModels.LOCAL_ID_PRESETS
@param List<String> stateIdPresets = org.hydrogen.domain.district.DistrictSettingsModels.STATE_ID_PRESETS
@param List<String> guardianPresets = org.hydrogen.domain.district.DistrictSettingsModels.GUARDIAN_PRESETS
@param List<String> homeroomPresets = org.hydrogen.domain.district.DistrictSettingsModels.HOMEROOM_PRESETS
@param List<AccentPreset> accentPresets
@param List<String> timeZones
@param List<Problem> problems
@param String notice = null

@template.layout.district_admin_shell(
    pageTitle = "District Settings",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "District Settings",
    activeSection = "profile",
    heading = "Profile + branding",
    extraCss = extraCss,
    stepper = @``,
    headerActions = @``,
    main = @`
    <div class="ds-stack">
        @if (notice != null && !notice.isBlank())
            <div class="ds-banner ds-banner--ok" role="status">
                @template.layout.icon(name = "check")
                <span>${notice}</span>
            </div>
        @endif

        @if (problems != null && !problems.isEmpty())
            <div class="ds-banner ds-banner--error" role="alert">
                @template.layout.icon(name = "warning")
                <div>
                    <div>Could not save district settings:</div>
                    <ul class="ds-errors-list">
                        @for (var problem : problems)
                            <li>${problem.message()}</li>
                        @endfor
                    </ul>
                </div>
            </div>
        @endif

        <dl class="b3c-figures">
            <div>
                <dt>Active ${terminology.buildingPlural()}</dt>
                <dd>${metrics.activeSchools()}</dd>
            </div>
            <div>
                <dt>Active students</dt>
                <dd>${metrics.activeStudents()}</dd>
            </div>
            <div>
                <dt>Features enabled</dt>
                <dd>${metrics.enabledModules()} / ${metrics.totalModules()}</dd>
            </div>
            <div>
                <dt>District accent</dt>
                <dd>${metrics.accentLabel()}</dd>
            </div>
        </dl>

        <section class="b3c-box" aria-labelledby="ds-district-logo-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="ds-district-logo-title">District Logo</h2>
                <span class="b3c-box__meta">PNG, JPEG, or WebP · max 512 KB</span>
            </div>
            <div class="b3c-box__body">
                <div class="ds-logo-card">
                    <div class="ds-logo-card__preview">
                        @if (profile.hasLogo())
                            <img class="ds-logo-preview" src="${profile.logoUrl()}" alt="District logo">
                        @else
                            <div class="ds-logo-placeholder" aria-hidden="true">${DistrictSettingsController.initialsFor(profile.effectiveHeaderName())}</div>
                        @endif
                    </div>
                    <div class="ds-logo-card__body ds-stack">
                        <p class="ds-field__hint">Shown on the Sign-In page, Select a Track, &ldquo;All Schools&rdquo; top bar, and any school without its own logo.</p>
                        <form method="post" action="/district/settings/logo" enctype="multipart/form-data" class="ds-logo-form">
                            @template.layout.csrf()
                            <label class="ds-field ds-logo-form__file">
                                <span class="ds-field__label">Upload district logo</span>
                                <input class="ds-input ds-file-input" type="file" name="logoFile" accept="image/png,image/jpeg,image/webp" required>
                                <span class="ds-field__hint">Square or horizontal PNG, JPEG, or WebP image (512 KB or smaller). SVG files are not allowed.</span>
                            </label>
                            <div class="ds-logo-form__actions">
                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "upload_file")Upload logo</button>
                            </div>
                        </form>
                        @if (profile.hasLogo())
                            <div class="ds-logo-meta-row">
                                <form method="post" action="/district/settings/logo/remove" class="ds-inline-form">
                                    @template.layout.csrf()
                                    <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "delete")Remove logo</button>
                                </form>
                                @if (profile.logoUpdatedAt() != null)
                                    <span class="ds-field__hint">Logo updated: ${DistrictSettingsController.formatTimestamp(profile.logoUpdatedAt())}</span>
                                @endif
                            </div>
                        @endif
                    </div>
                </div>
            </div>
        </section>

        <section class="b3c-box">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title">District Profile &amp; Branding</h2>
                <span class="b3c-box__meta">Slug: <span class="ds-code">${profile.slug()}</span> · Year: ${metrics.currentSchoolYearName()}</span>
            </div>
            <div class="b3c-box__body">
                <form method="post" action="/district/settings/profile" class="ds-stack">
                    @template.layout.csrf()

                    <div class="ds-form-grid">
                        <label class="ds-field">
                            <span class="ds-field__label">District display name</span>
                            <input class="ds-input" type="text" name="name" value="${profile.name()}" maxlength="200" required>
                            <span class="ds-field__hint">Shown on the sign-in screen, Family &amp; Student Portal, and printed notices/PDFs.</span>
                        </label>

                        <label class="ds-field">
                            <span class="ds-field__label">Short header name (optional)</span>
                            <input class="ds-input" type="text" name="shortName" value="${profile.shortName() != null ? profile.shortName() : ""}" maxlength="40" placeholder="Leave blank to use full display name">
                            <span class="ds-field__hint">Compact label for the top navigation bar when the full legal name is long.</span>
                        </label>

                        <label class="ds-field">
                            <span class="ds-field__label">State district code (CEPI / EEM)</span>
                            <input class="ds-input" type="text" name="stateDistrictCode" value="${profile.stateDistrictCode() != null ? profile.stateDistrictCode() : ""}" maxlength="20" placeholder="e.g. 82010">
                            <span class="ds-field__hint">Official 5-digit state entity code used on state reporting exports.</span>
                        </label>

                        <label class="ds-field">
                            <span class="ds-field__label">District time zone</span>
                            <select class="ds-select" name="timeZone">
                                !{boolean matchedTz = false;}
                                @for (var tz : timeZones)
                                    !{boolean sel = tz.equals(profile.timeZone()); if (sel) matchedTz = true;}
                                    <option value="${tz}" selected="${sel}">${tz}</option>
                                @endfor
                                @if (!matchedTz && profile.timeZone() != null && !profile.timeZone().isBlank())
                                    <option value="${profile.timeZone()}" selected="true">${profile.timeZone()}</option>
                                @endif
                            </select>
                            <span class="ds-field__hint">${profile.isMtssStandalone() ? "Controls intervention session dates, sync timestamps, and audit logs." : "Controls daily attendance cutoffs, dismissal deadlines, and audit timestamps."}</span>
                        </label>

                        <label class="ds-field">
                            <span class="ds-field__label">Product edition</span>
                            <select class="ds-select" name="productEdition">
                                <option value="full_sis" selected="${!profile.isMtssStandalone()}">Full SIS</option>
                                <option value="mtss_standalone" selected="${profile.isMtssStandalone()}">MTSS Standalone</option>
                            </select>
                            <span class="ds-field__hint">Choose MTSS Standalone when we run alongside an external host SIS. All MTSS plans, probes, and referrals stay intact if you switch later.</span>
                        </label>

                        <label class="ds-field">
                            <span class="ds-field__label">Host SIS label (optional)</span>
                            <input class="ds-input" type="text" name="hostSisLabel" value="${profile.hostSisLabel() != null ? profile.hostSisLabel() : ""}" maxlength="80" placeholder="External SIS — Nightly Sync">
                            <span class="ds-field__hint">Shown on the MTSS Home sync pulse bar and Student 360 snapshot header when running in standalone mode.</span>
                        </label>
                    </div>

                    <fieldset class="ds-swatch-fieldset">
                        <legend class="ds-swatch-legend">District accent color</legend>
                        <p class="ds-field__hint">Updates the navigation bar, sign-in hero, and portal accents immediately. Teal is reserved exclusively for Tier-3 confidential compartments.</p>
                        <div class="ds-swatch-grid">
                            @for (var preset : accentPresets)
                                !{boolean isSelected = preset.key().equals(profile.accentColor());}
                                <label class="ds-swatch-option">
                                    <input class="ds-swatch-radio" type="radio" name="accentColor" value="${preset.key()}" checked="${isSelected}">
                                    <span class="ds-swatch-chip ${preset.swatchClass()}" aria-hidden="true"></span>
                                    <span>${preset.label()}</span>
                                    @if (isSelected)
                                        <span class="ds-swatch-check" aria-hidden="true">@template.layout.icon(name = "check")</span>
                                    @endif
                                </label>
                            @endfor
                        </div>
                        <div class="ds-custom-hex-row">
                            <label class="ds-field ds-custom-hex-field">
                                <span class="ds-field__label">Custom brand hex color (optional)</span>
                                <input class="ds-input ds-code"
                                       type="text"
                                       name="customAccentHex"
                                       value="${profile.customAccentHex() != null ? profile.customAccentHex() : ""}"
                                       maxlength="7"
                                       pattern="^#?[0-9A-Fa-f]{6}$"
                                       placeholder="#1B365D">
                                <span class="ds-field__hint">Leave blank to use the selected preset above. Teal hues are blocked to protect Tier-3 confidential compartments; bright colors are auto-darkened for WCAG AA legibility.</span>
                            </label>
                            @if (profile.customAccentHex() != null && !profile.customAccentHex().isBlank())
                                <label class="ds-check ds-custom-hex-clear">
                                    <input type="checkbox" name="clearCustomHex" value="true">
                                    <span class="ds-check__text">
                                        <span class="ds-field__label">Clear custom hex</span>
                                        <span class="ds-field__hint">Revert to the selected preset above</span>
                                    </span>
                                </label>
                            @endif
                        </div>
                    </fieldset>

                    <div class="ds-form-grid--3">
                        <label class="ds-field ds-form-grid--full">
                            <span class="ds-field__label">Central administration street address</span>
                            <input class="ds-input" type="text" name="streetLine1" value="${profile.streetLine1() != null ? profile.streetLine1() : ""}" maxlength="200" placeholder="e.g. 100 District Plaza">
                        </label>

                        <label class="ds-field">
                            <span class="ds-field__label">City</span>
                            <input class="ds-input" type="text" name="city" value="${profile.city() != null ? profile.city() : ""}" maxlength="100">
                        </label>

                        <label class="ds-field">
                            <span class="ds-field__label">State</span>
                            <input class="ds-input" type="text" name="stateCode" value="${profile.stateCode() != null ? profile.stateCode() : ""}" maxlength="2" placeholder="MI">
                        </label>

                        <label class="ds-field">
                            <span class="ds-field__label">ZIP / Postal code</span>
                            <input class="ds-input" type="text" name="postalCode" value="${profile.postalCode() != null ? profile.postalCode() : ""}" maxlength="20">
                        </label>

                        <label class="ds-field">
                            <span class="ds-field__label">Main phone</span>
                            <input class="ds-input" type="text" name="phone" value="${profile.phone() != null ? profile.phone() : ""}" maxlength="30" placeholder="(734) 555-0100">
                        </label>

                        <label class="ds-field ds-form-grid--full">
                            <span class="ds-field__label">District website</span>
                            <input class="ds-input" type="url" name="websiteUrl" value="${profile.websiteUrl() != null ? profile.websiteUrl() : ""}" maxlength="300" placeholder="https://www.example.k12.mi.us">
                        </label>
                    </div>

                    <div class="ds-actions">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save profile &amp; branding</button>
                        <span class="ds-field__hint">Last updated: ${DistrictSettingsController.formatTimestamp(profile.updatedAt())}</span>
                    </div>
                </form>
            </div>
        </section>

        <section class="b3c-box" id="district-terminology" aria-labelledby="ds-terms-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="ds-terms-title">District Terminology</h2>
                <span class="b3c-box__meta">Use the exact words your staff already know across menus, records, and tables</span>
            </div>
            <div class="b3c-box__body">
                <form method="post" action="/district/settings/terminology" class="ds-stack">
                    @template.layout.csrf()
                    <div class="ds-form-grid">
                        <label class="ds-field">
                            <span class="ds-field__label">Building / Track label</span>
                            <select class="ds-select" name="buildingSingular">
                                @for (var opt : buildingLabelPresets)
                                    <option value="${opt.value()}" selected="${opt.value().equalsIgnoreCase(terminology.buildingSingular())}">${opt.label()}</option>
                                @endfor
                            </select>
                            <span class="ds-field__hint">Used in navigation, district setup, and student building pickers.</span>
                        </label>

                        @if (!profile.isMtssStandalone())
                            <label class="ds-field">
                                <span class="ds-field__label">Marking period label</span>
                                <select class="ds-select" name="markingPeriodSingular">
                                    @for (var opt : markingPeriodPresets)
                                        <option value="${opt.value()}" selected="${opt.value().equalsIgnoreCase(terminology.markingPeriodSingular())}">${opt.label()}</option>
                                    @endfor
                                </select>
                                <span class="ds-field__hint">Used in Gradebook, Report Cards, and Calendar setup.</span>
                            </label>
                        @else
                            <input type="hidden" name="markingPeriodSingular" value="${terminology.markingPeriodSingular()}">
                        @endif

                        <label class="ds-field">
                            <span class="ds-field__label">Local student ID label</span>
                            <select class="ds-select" name="localIdLabel">
                                @for (var opt : localIdPresets)
                                    <option value="${opt}" selected="${opt.equalsIgnoreCase(terminology.localIdLabel())}">${opt}</option>
                                @endfor
                            </select>
                            <span class="ds-field__hint">Shown on student headers, rosters, bulk attendance, and portal lists.</span>
                        </label>

                        <label class="ds-field">
                            <span class="ds-field__label">State student ID label</span>
                            <select class="ds-select" name="stateIdLabel">
                                @for (var opt : stateIdPresets)
                                    <option value="${opt}" selected="${opt.equalsIgnoreCase(terminology.stateIdLabel())}">${opt}</option>
                                @endfor
                            </select>
                            <span class="ds-field__hint">Maps to your state identifier (Michigan 10-digit UIC).</span>
                        </label>

                        <label class="ds-field">
                            <span class="ds-field__label">Parent / Guardian label</span>
                            <select class="ds-select" name="guardianLabel">
                                @for (var opt : guardianPresets)
                                    <option value="${opt}" selected="${opt.equalsIgnoreCase(terminology.guardianLabel())}">${opt}</option>
                                @endfor
                            </select>
                        </label>

                        @if (!profile.isMtssStandalone())
                            <label class="ds-field">
                                <span class="ds-field__label">Homeroom / Advisory label</span>
                                <select class="ds-select" name="homeroomLabel">
                                    @for (var opt : homeroomPresets)
                                        <option value="${opt}" selected="${opt.equalsIgnoreCase(terminology.homeroomLabel())}">${opt}</option>
                                    @endfor
                                </select>
                            </label>
                        @else
                            <input type="hidden" name="homeroomLabel" value="${terminology.homeroomLabel()}">
                        @endif
                    </div>
                    <div class="ds-actions">
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "save")Save terminology</button>
                    </div>
                </form>
            </div>
        </section>
    </div>
    `
)
