@import java.util.List
@import org.hydrogen.domain.midatahub.MiDataHubSisModels
@import org.hydrogen.domain.midatahub.MiDataHubSisModels.ConnectionTestResult
@import org.hydrogen.domain.midatahub.MiDataHubSisModels.PublishRunResult
@import org.hydrogen.domain.midatahub.MiDataHubSisModels.PublishRunView
@import org.hydrogen.domain.midatahub.MiDataHubSisModels.SettingsView
@import org.hydrogen.web.midatahub.MiDataHubController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param SettingsView settings
@param List<PublishRunView> recentRuns
@param ConnectionTestResult testResult = null
@param PublishRunResult publishResult = null
@param String notice = null
@param String errorMessage = null
@param boolean canViewSnackPack = true

@template.layout.b3c_shell(
    pageTitle = "MiDataHub Ed-Fi Sync",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Integrations",
    heading = "MiDataHub Ed-Fi Sync",
    extraCss = extraCss,
    stepper = @``,
    pivots = @``,
    headerActions = @`
        @if (canViewSnackPack)
            <a class="app-button app-button--standard" href="/midatahub/snackpack">@template.layout.icon(name = "assignment_ind")Open Snack-Pack Transfer Intake</a>
        @endif
        <a class="app-button app-button--standard" href="/integrations">@template.layout.icon(name = "sync_alt")Integration Hub</a>
    `,
    main = @`
    <div class="ds-stack">
        @if (notice != null && !notice.isBlank())
            <div class="ds-banner ds-banner--ok" role="status">
                <span>${notice}</span>
            </div>
        @endif

        @if (errorMessage != null && !errorMessage.isBlank())
            <div class="ds-banner ds-banner--error" role="alert">
                @template.layout.icon(name = "warning")
                <span>${errorMessage}</span>
            </div>
        @endif

        <dl class="b3c-figures">
            <div>
                <dt>Sync Status</dt>
                <dd>
                    @if (settings.enabled())
                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Enabled</span>
                    @else
                        <span class="b3c-chip">Disabled</span>
                    @endif
                </dd>
            </div>
            <div>
                <dt>API Mode</dt>
                <dd>
                    @if (MiDataHubSisModels.API_MODE_SANDBOX.equals(settings.apiMode()))
                        <span class="b3c-chip b3c-chip--warn">Built-in Sandbox Simulator</span>
                    @else
                        <span class="b3c-chip b3c-chip--info">Ed-Fi ODS/API v7.x</span>
                    @endif
                </dd>
            </div>
            <div>
                <dt>School Year</dt>
                <dd class="b3c-num">${settings.schoolYear()}</dd>
            </div>
            <div>
                <dt>Last Test</dt>
                <dd>
                    @if ("ok".equals(settings.lastTestStatus()))
                        <span class="b3c-chip b3c-chip--ok">Passed</span>
                    @elseif (settings.lastTestStatus() != null && !settings.lastTestStatus().isBlank())
                        <span class="b3c-chip b3c-chip--alert">Failed</span>
                    @else
                        <span class="b3c-chip">Not tested</span>
                    @endif
                    @if (settings.lastTestedAt() != null)
                        <small class="b3c-num">${MiDataHubController.formatTimestamp(settings.lastTestedAt())}</small>
                    @endif
                </dd>
            </div>
            <div>
                <dt>Last Publish</dt>
                <dd>
                    @if (settings.lastPublishedAt() != null)
                        <span class="b3c-chip">Published</span>
                        <small class="b3c-num">${MiDataHubController.formatTimestamp(settings.lastPublishedAt())}</small>
                    @else
                        <span class="b3c-chip">Never published</span>
                    @endif
                </dd>
            </div>
        </dl>

        @if (testResult != null)
            <section class="b3c-box">
                <div class="b3c-box__head ${testResult.ok() ? "b3c-box__head--ok" : "b3c-box__head--warn"}">
                    <h2 class="b3c-box__title">Connection Test Result</h2>
                    <span class="b3c-box__meta b3c-num">${MiDataHubController.formatApiMode(testResult.apiMode())} · ${testResult.durationMs()} ms</span>
                </div>
                <div class="ds-stack">
                    <div class="ds-row-actions">
                        @if (testResult.ok())
                            <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Connected</span>
                        @else
                            <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "warning")Failed</span>
                        @endif
                        @if (testResult.apiVersion() != null && !testResult.apiVersion().isBlank())
                            <span class="b3c-chip b3c-chip--info">API Version: ${testResult.apiVersion()}</span>
                        @endif
                        @for (var dm : testResult.dataModels())
                            <span class="b3c-chip">${dm}</span>
                        @endfor
                    </div>
                    @if (testResult.message() != null && !testResult.message().isBlank())
                        <p class="ds-meta-line">${testResult.message()}</p>
                    @endif
                </div>
            </section>
        @endif

        @if (publishResult != null)
            <section class="b3c-box">
                <div class="b3c-box__head ${"ok".equals(publishResult.status()) ? "b3c-box__head--ok" : "b3c-box__head--warn"}">
                    <h2 class="b3c-box__title">${publishResult.dryRun() ? "Dry-Run Pre-Flight Check Result" : "MiDataHub Ed-Fi Publish Result"}</h2>
                    <span class="b3c-box__meta b3c-num">Run #${publishResult.runId()} · ${MiDataHubController.formatApiMode(publishResult.apiMode())} · ${publishResult.durationMs()} ms</span>
                </div>
                <div class="ds-stack">
                    <dl class="b3c-figures">
                        <div>
                            <dt>Schools</dt>
                            <dd class="b3c-num">${publishResult.schoolsPushed()}</dd>
                        </div>
                        <div>
                            <dt>Students</dt>
                            <dd class="b3c-num">${publishResult.studentsPushed()}</dd>
                        </div>
                        <div>
                            <dt>Staff</dt>
                            <dd class="b3c-num">${publishResult.staffPushed()}</dd>
                        </div>
                        <div>
                            <dt>Sections</dt>
                            <dd class="b3c-num">${publishResult.sectionsPushed()}</dd>
                        </div>
                        <div>
                            <dt>Enrollments</dt>
                            <dd class="b3c-num">${publishResult.enrollmentsPushed()}</dd>
                        </div>
                        <div>
                            <dt>Attendance</dt>
                            <dd class="b3c-num">${publishResult.attendancePushed()}</dd>
                        </div>
                        <div>
                            <dt>Grades</dt>
                            <dd class="b3c-num">${publishResult.gradesPushed()}</dd>
                        </div>
                    </dl>

                    @if (!publishResult.warnings().isEmpty())
                        <div class="b3c-banner b3c-banner--warn ds-issues" role="status">
                            @template.layout.icon(name = "warning")
                            <div class="ds-issues__body">
                                <strong>Pre-Flight Warnings (${publishResult.warnings().size()})</strong>
                                <ul class="ds-issues__list" tabindex="0" aria-label="Pre-flight warnings">
                                    @for (var warning : publishResult.warnings())
                                        <li>${warning}</li>
                                    @endfor
                                </ul>
                            </div>
                        </div>
                    @endif

                    @if (!publishResult.errors().isEmpty())
                        <div class="b3c-banner b3c-banner--danger ds-issues" role="alert">
                            @template.layout.icon(name = "error")
                            <div class="ds-issues__body">
                                <strong>Publish Errors (${publishResult.errors().size()})</strong>
                                <ul class="ds-issues__list" tabindex="0" aria-label="Publish errors">
                                    @for (var err : publishResult.errors())
                                        <li>${err}</li>
                                    @endfor
                                </ul>
                            </div>
                        </div>
                    @endif
                </div>
            </section>
        @endif

        <section class="b3c-box">
            <div class="b3c-box__head b3c-box__head--action">
                <h2 class="b3c-box__title">Connection &amp; Publish Operations</h2>
                <span class="b3c-box__meta">Verify OAuth2 discovery, run a read-only UIC pre-flight check, or publish Ed-Fi v7.x resources</span>
            </div>
            <div class="ds-row-actions">
                <form method="post" action="/admin/midatahub/test" class="ds-inline-form">
                    @template.layout.csrf()
                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "verified")Test Connection</button>
                </form>
                <form method="post" action="/admin/midatahub/publish" class="ds-inline-form">
                    @template.layout.csrf()
                    <input type="hidden" name="dryRun" value="true">
                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "fact_check")Dry-Run Pre-Flight Check</button>
                </form>
                <form method="post" action="/admin/midatahub/publish" class="ds-inline-form">
                    @template.layout.csrf()
                    <input type="hidden" name="dryRun" value="false">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "sync")Publish to MiDataHub Now</button>
                </form>
            </div>
        </section>

        <section class="b3c-box">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title">Michigan Data Hub Ed-Fi ODS/API v7.x Settings</h2>
                <span class="b3c-box__meta">Write-only encrypted OAuth2 client secret · Michigan CEPI / EEM identifiers</span>
            </div>
            <form method="post" action="/admin/midatahub/settings" class="ds-stack">
                @template.layout.csrf()

                <div class="ds-form-grid">
                    <label class="ds-field">
                        <span class="ds-field__label">API Mode</span>
                        <select class="ds-select" name="apiMode">
                            <option value="edfi_v7" selected="${!MiDataHubSisModels.API_MODE_SANDBOX.equals(settings.apiMode())}">Ed-Fi ODS/API v7.x</option>
                            <option value="sandbox" selected="${MiDataHubSisModels.API_MODE_SANDBOX.equals(settings.apiMode())}">Built-in Sandbox Simulator</option>
                        </select>
                        <span class="ds-field__hint">Use Built-in Sandbox Simulator to preview Ed-Fi counts and Snack-Pack intake without live credentials.</span>
                    </label>

                    <label class="ds-field">
                        <span class="ds-field__label">School Year</span>
                        <input class="ds-input b3c-num"
                               type="number"
                               name="schoolYear"
                               min="2020"
                               max="2100"
                               required
                               value="${settings.schoolYear()}">
                        <span class="ds-field__hint">Ed-Fi reporting school year (for example 2026 for 2025-2026).</span>
                    </label>

                    <label class="ds-field ds-form-grid--full">
                        <span class="ds-field__label">MiDataHub Ed-Fi API Base URL</span>
                        <input class="ds-input"
                               type="url"
                               name="apiBaseUrl"
                               maxlength="500"
                               value="${settings.apiBaseUrl() != null ? settings.apiBaseUrl() : ""}"
                               placeholder="https://api.midatahub.org/v7.3/api">
                        <span class="ds-field__hint">HTTPS endpoint for the district MiDataHub Ed-Fi ODS/API v7.x instance. Required when enabling Ed-Fi ODS/API v7.x mode.</span>
                    </label>

                    <label class="ds-field ds-form-grid--full">
                        <span class="ds-field__label">Optional OAuth2 Token URL</span>
                        <input class="ds-input"
                               type="url"
                               name="oauthTokenUrl"
                               maxlength="500"
                               value="${settings.oauthTokenUrl() != null ? settings.oauthTokenUrl() : ""}"
                               placeholder="Leave blank to use discovery oauth/token URL">
                        <span class="ds-field__hint">Override only when MiDataHub issues tokens from a separate HTTPS host or path.</span>
                    </label>

                    <label class="ds-field">
                        <span class="ds-field__label">Michigan 5-Digit LEA Code</span>
                        <input class="ds-input ds-code"
                               type="text"
                               name="leaCode"
                               maxlength="32"
                               value="${settings.leaCode() != null ? settings.leaCode() : ""}"
                               placeholder="82015">
                        <span class="ds-field__hint">Michigan EEM 5-digit Local Education Agency district code.</span>
                    </label>

                    <label class="ds-field">
                        <span class="ds-field__label">OAuth2 Client ID (Key)</span>
                        <input class="ds-input ds-code"
                               type="text"
                               name="clientId"
                               maxlength="200"
                               value="${settings.clientId() != null ? settings.clientId() : ""}"
                               placeholder="Enter MiDataHub ODS API key">
                        <span class="ds-field__hint">Client key provisioned in the MiDataHub Cockpit for this district.</span>
                    </label>

                    <label class="ds-field ds-form-grid--full">
                        <span class="ds-field__label">OAuth2 Client Secret (Write-Only)</span>
                        <input class="ds-input"
                               type="password"
                               name="clientSecret"
                               value=""
                               maxlength="512"
                               autocomplete="new-password"
                               placeholder="${settings.hasClientSecret() ? "Secret stored (leave blank to keep existing secret)" : "Enter MiDataHub OAuth2 client secret"}">
                        <span class="ds-field__hint">Encrypted at rest with district AES-256-GCM envelope keys. Stored secrets are never echoed back to the browser or written to audit logs.</span>
                    </label>

                </div>

                <div class="ds-check-group" role="group" aria-labelledby="mdh-services-heading">
                    <div class="ds-check-group__title" id="mdh-services-heading">Services</div>

                    <label class="ds-check">
                        <input type="checkbox" class="app-check__input" name="enabled" value="true" checked="${settings.enabled()}">
                        <span class="ds-check__text">
                            <span class="ds-field__label">Enable MiDataHub Publishing</span>
                            <span class="ds-field__hint">Allows live Ed-Fi publish runs. Dry-run pre-flight checks remain available while disabled.</span>
                        </span>
                    </label>

                    <label class="ds-check">
                        <input type="checkbox" class="app-check__input" name="snackpackEnabled" value="true" checked="${settings.snackpackEnabled()}">
                        <span class="ds-check__text">
                            <span class="ds-field__label">Enable Michigan Snack-Pack Transfer Intake</span>
                            <span class="ds-field__hint">Allows authorized registrars, counselors, and school administrators to look up incoming transfer summaries by 10-digit UIC.</span>
                        </span>
                    </label>
                </div>

                <div class="ds-check-group" role="group" aria-labelledby="mdh-scope-heading">
                    <div class="ds-check-group__title" id="mdh-scope-heading">Data Included in Each Publish</div>

                    <label class="ds-check">
                        <input type="checkbox" class="app-check__input" name="publishDemographics" value="true" checked="${settings.publishDemographics()}">
                        <span class="ds-check__text">
                            <span class="ds-field__label">Publish Demographics (Students &amp; Enrollments)</span>
                            <span class="ds-field__hint">Publishes active students with valid 10-digit Michigan UICs and school associations.</span>
                        </span>
                    </label>

                    <label class="ds-check">
                        <input type="checkbox" class="app-check__input" name="publishRosters" value="true" checked="${settings.publishRosters()}">
                        <span class="ds-check__text">
                            <span class="ds-field__label">Publish Rosters (Courses, Sections &amp; Staff)</span>
                            <span class="ds-field__hint">Publishes active courses, sections, staff with Michigan PICs, and student section enrollments.</span>
                        </span>
                    </label>

                    <label class="ds-check">
                        <input type="checkbox" class="app-check__input" name="publishAttendance" value="true" checked="${settings.publishAttendance()}">
                        <span class="ds-check__text">
                            <span class="ds-field__label">Publish Attendance Events</span>
                            <span class="ds-field__hint">Publishes daily student school attendance events mapped to Ed-Fi attendance descriptors.</span>
                        </span>
                    </label>

                    <label class="ds-check">
                        <input type="checkbox" class="app-check__input" name="publishGrades" value="true" checked="${settings.publishGrades()}">
                        <span class="ds-check__text">
                            <span class="ds-field__label">Publish Posted Term Grades</span>
                            <span class="ds-field__hint">Publishes posted and approved grading period marks to Ed-Fi grades.</span>
                        </span>
                    </label>
                </div>

                <div class="ds-actions">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save MiDataHub Settings</button>
                    @if (settings.hasClientSecret())
                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "lock")Client secret stored</span>
                    @else
                        <span class="b3c-chip">No client secret stored</span>
                    @endif
                </div>
            </form>
        </section>

        <section class="b3c-box b3c-box--flush">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title">Recent Publish &amp; Test Runs</h2>
                <span class="b3c-box__meta">Latest ${recentRuns.size()} immutable run ${recentRuns.size() == 1 ? "record" : "records"}</span>
            </div>
            <div class="b3c-box__scroll">
                <table class="b3c-table-wide" data-no-row-select>
                    <caption class="b3c-sr-only">Recent Michigan Data Hub publish and connection test runs</caption>
                    <thead>
                        <tr>
                            <th scope="col">Started</th>
                            <th scope="col">Run Type</th>
                            <th scope="col">Mode</th>
                            <th scope="col">Status</th>
                            <th scope="col">Schools / Students / Staff</th>
                            <th scope="col">Sections / Enrollments</th>
                            <th scope="col">Attendance / Grades</th>
                            <th scope="col">Warnings / Errors</th>
                            <th scope="col">Duration</th>
                            <th scope="col">Triggered By</th>
                        </tr>
                    </thead>
                    <tbody>
                        @if (recentRuns.isEmpty())
                            <tr>
                                <td colspan="10">No MiDataHub connection tests or publish runs have been recorded yet.</td>
                            </tr>
                        @else
                            @for (var row : recentRuns)
                                <tr>
                                    <td class="b3c-num">${MiDataHubController.formatTimestamp(row.startedAt())}</td>
                                    <td>${MiDataHubController.formatRunKind(row.runKind())}</td>
                                    <td>
                                        @if (MiDataHubSisModels.API_MODE_SANDBOX.equals(row.apiMode()))
                                            <span class="b3c-chip b3c-chip--warn">Sandbox</span>
                                        @else
                                            <span class="b3c-chip b3c-chip--info">Ed-Fi v7.x</span>
                                        @endif
                                    </td>
                                    <td>
                                        @if ("ok".equals(row.status()))
                                            <span class="b3c-chip b3c-chip--ok">OK</span>
                                        @elseif ("warning".equals(row.status()))
                                            <span class="b3c-chip b3c-chip--warn">Warning</span>
                                        @else
                                            <span class="b3c-chip b3c-chip--alert">Failed</span>
                                        @endif
                                        @if (row.errorMessage() != null && !row.errorMessage().isBlank())
                                            <p class="ds-meta-line">${row.errorMessage()}</p>
                                        @endif
                                    </td>
                                    <td class="b3c-num">${row.schoolsPushed()} / ${row.studentsPushed()} / ${row.staffPushed()}</td>
                                    <td class="b3c-num">${row.sectionsPushed()} / ${row.enrollmentsPushed()}</td>
                                    <td class="b3c-num">${row.attendancePushed()} / ${row.gradesPushed()}</td>
                                    <td class="b3c-num">${row.warningCount()} / ${row.errorCount()}</td>
                                    <td class="b3c-num">${row.durationMs()} ms</td>
                                    <td>${row.triggeredByName() != null ? row.triggeredByName() : "System"}</td>
                                </tr>
                            @endfor
                        @endif
                    </tbody>
                </table>
            </div>
        </section>
    </div>
    `
)
