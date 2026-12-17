@import java.util.List
@import org.hydrogen.domain.federation.LmsFederationModels.FederationSettingsView
@import org.hydrogen.domain.federation.LmsFederationModels.RecentPassbackRow
@import org.hydrogen.web.federation.LmsFederationSettingsController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param FederationSettingsView settings
@param List<RecentPassbackRow> passbacks
@param String errorMessage = null
@param String notice = null
@param java.util.List<org.hydrogen.domain.federation.LmsFederationModels.SchoolLmsTrackView> schoolTracks = java.util.List.of()
!{int trackTotal = schoolTracks == null ? 0 : schoolTracks.size();}
!{int trackLmsOn = schoolTracks == null ? 0 : (int) schoolTracks.stream().filter(t -> t.lmsEnabled()).count();}

@template.layout.b3c_shell(
    pageTitle = "LMS Federation",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "District Settings",
    heading = "LMS Federation",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.district.settings_pivots(activeTab = "federation")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/district/settings">@template.layout.icon(name = "settings")District Settings</a>
    `,
    main = @`
    <div class="ds-stack">
        @if (notice != null && !notice.isBlank())
            <div class="ds-banner ds-banner--ok" role="status">
                @template.layout.icon(name = "check")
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
                <dt>Unified Suite Mode</dt>
                <dd>${settings.enabled() ? "Enabled" : "Disabled"}</dd>
            </div>
            <div>
                <dt>HMAC Shared Secret</dt>
                <dd>${settings.hasSharedSecret() ? "Configured" : "Not configured"}</dd>
            </div>
            <div>
                <dt>Coursework Tab</dt>
                <dd>${settings.courseworkTabEnabled() ? "Visible" : "Hidden"}</dd>
            </div>
            <div>
                <dt>Gradebook Passback</dt>
                <dd>${settings.gradePassbackEnabled() ? "Auto-apply on" : "Log only"}</dd>
            </div>
        </dl>

        <section class="b3c-box">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title">Hydrogen LMS Unified Suite Mode</h2>
                <span class="b3c-box__meta">Shared Orbit navigation, Coursework class tab, and HMAC-signed grade passback</span>
            </div>
            <div class="b3c-box__body">
                <form method="post" action="/district/settings/lms-federation" class="ds-stack">
                    @template.layout.csrf()

                    <div class="ds-form-grid">
                        <label class="ds-field ds-form-grid--full">
                            <span class="ds-field__label">Hydrogen LMS base URL</span>
                            <input class="ds-input"
                                   type="url"
                                   name="lmsBaseUrl"
                                   value="${settings.lmsBaseUrl() != null ? settings.lmsBaseUrl() : ""}"
                                   maxlength="500"
                                   placeholder="https://lms.example.k12.mi.us">
                            <span class="ds-field__hint">Must use https:// (or http://localhost for local testing). Trailing slashes are removed automatically.</span>
                        </label>

                        <label class="ds-field ds-form-grid--full">
                            <span class="ds-field__label">Shared HMAC-SHA256 secret</span>
                            <input class="ds-input"
                                   type="password"
                                   name="sharedSecret"
                                   value=""
                                   maxlength="512"
                                   autocomplete="new-password"
                                   placeholder="${settings.hasSharedSecret() ? "Secret stored (leave blank to keep existing secret)" : "Enter a strong shared secret for HMAC-SHA256 signing"}">
                            <span class="ds-field__hint">Encrypted at rest with district AES-256-GCM envelope keys. Raw secrets are never displayed or written to audit logs.</span>
                        </label>
                    </div>

                    <div class="ds-check-group" role="group" aria-labelledby="fed-options-heading">
                        <div class="ds-check-group__title" id="fed-options-heading">Suite options</div>

                        <label class="ds-check">
                            <input type="checkbox" class="app-check__input" name="enabled" value="true" checked="${settings.enabled()}">
                            <span class="ds-check__text">
                                <span class="ds-field__label">Enable Unified Suite Mode</span>
                                <span class="ds-field__hint">Activates HMAC federation endpoints and links Hydrogen SIS and Hydrogen LMS into one unified workspace.</span>
                            </span>
                        </label>

                        <label class="ds-check">
                            <input type="checkbox" class="app-check__input" name="courseworkTabEnabled" value="true" checked="${settings.courseworkTabEnabled()}">
                            <span class="ds-check__text">
                                <span class="ds-field__label">Show Coursework tab in Class Workspace</span>
                                <span class="ds-field__hint">Adds a direct Coursework pivot right after Gradebook on every section header when federation is enabled.</span>
                            </span>
                        </label>

                        <label class="ds-check">
                            <input type="checkbox" class="app-check__input" name="gradePassbackEnabled" value="true" checked="${settings.gradePassbackEnabled()}">
                            <span class="ds-check__text">
                                <span class="ds-field__label">Apply LMS grade passbacks directly to SIS Gradebook</span>
                                <span class="ds-field__hint">Upserts matching assignments and scores in the section's active open grading period when passbacks arrive.</span>
                            </span>
                        </label>

                        <label class="ds-check">
                            <input type="checkbox" class="app-check__input" name="clearSecret" value="true">
                            <span class="ds-check__text">
                                <span class="ds-field__label">Clear stored shared secret</span>
                                <span class="ds-field__hint">Removes the stored HMAC secret (Unified Suite Mode must be disabled to clear the secret).</span>
                            </span>
                        </label>
                    </div>

                    <div class="ds-actions">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save federation settings</button>
                        <span class="ds-field__hint">Last updated: ${LmsFederationSettingsController.formatTimestamp(settings.updatedAt())}</span>
                    </div>
                </form>
            </div>
        </section>

        <section class="b3c-box b3c-box--flush" id="school-tracks" aria-labelledby="school-tracks-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="school-tracks-title">School Tracks &amp; LMS Access</h2>
                <span class="b3c-box__meta b3c-num">@if (trackTotal == 0)No active schools@elseif (trackTotal == 1)${trackLmsOn} of 1 school opens Hydrogen LMS@else${trackLmsOn} of ${trackTotal} schools open Hydrogen LMS@endif</span>
            </div>
            @if (trackTotal == 0)
                <p class="b3c-box__empty">No active schools yet. Add a school in District Settings, then choose here whether it opens Hydrogen LMS.</p>
            @else
                <form method="post" action="/district/settings/lms-federation/schools" class="ds-track-form">
                    @template.layout.csrf()
                    <p class="ds-track-note">A school with Hydrogen LMS on opens the unified SIS + Learning home. A school with it off stays on Hydrogen SIS only. The track label is the small line shown above the school's name on the sign-in track picker.@if (!settings.enabled()) <strong>Unified Suite Mode is off, so these choices take effect once it is on.</strong>@endif</p>
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide ds-track-table" data-no-row-select>
                            <caption class="b3c-sr-only">School tracks and LMS access</caption>
                            <thead>
                                <tr>
                                    <th scope="col">School</th>
                                    <th scope="col">Code</th>
                                    <th scope="col">Hydrogen LMS</th>
                                    <th scope="col">Track label (optional)</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var track : schoolTracks)
                                    <tr>
                                        <th scope="row">${track.schoolName()}</th>
                                        <td class="ds-code">${track.schoolCode() != null ? track.schoolCode() : ""}</td>
                                        <td>
                                            <label class="ds-check ds-track-check">
                                                <input type="checkbox" class="app-check__input" name="enabledSchoolIds" value="${track.schoolId()}" checked="${track.lmsEnabled()}">
                                                <span class="ds-track-check__text">Enable Hydrogen LMS on this school track<span class="b3c-sr-only">: ${track.schoolName()}</span></span>
                                            </label>
                                        </td>
                                        <td>
                                            <label class="b3c-sr-only" for="trackLabel_${track.schoolId()}">Track label for ${track.schoolName()}</label>
                                            <input class="ds-input ds-track-input"
                                                   type="text"
                                                   id="trackLabel_${track.schoolId()}"
                                                   name="trackLabel_${track.schoolId()}"
                                                   value="${track.trackLabel() != null ? track.trackLabel() : ""}"
                                                   maxlength="80"
                                                   autocomplete="off"
                                                   placeholder="e.g. Virtual / Hybrid, Credit Recovery, Elementary">
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                    <div class="ds-track-actions">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save school track settings</button>
                        <span class="ds-field__hint">Changes apply the next time someone opens Home or the track picker.</span>
                    </div>
                </form>
            @endif
        </section>

        <section class="b3c-box b3c-box--flush">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title">Recent LMS Grade Passbacks</h2>
                <span class="b3c-box__meta b3c-num">@if (passbacks.isEmpty())None received yet@elseif (passbacks.size() == 1)Latest passback record@else Latest ${passbacks.size()} passback records@endif</span>
            </div>
            <div class="b3c-box__scroll">
                <table class="b3c-table-wide" data-no-row-select>
                    <caption class="b3c-sr-only">Recent LMS grade passbacks</caption>
                    <thead>
                        <tr>
                            <th scope="col">Received</th>
                            <th scope="col">Section</th>
                            <th scope="col">Student</th>
                            <th scope="col">Assignment</th>
                            <th scope="col">Score</th>
                            <th scope="col">Status</th>
                            <th scope="col">Gradebook Link</th>
                        </tr>
                    </thead>
                    <tbody>
                        @if (passbacks.isEmpty())
                            <tr>
                                <td colspan="7" class="b3c-quiet">No LMS grade passbacks have been received yet.</td>
                            </tr>
                        @else
                            @for (var row : passbacks)
                                <tr>
                                    <td class="b3c-num">${LmsFederationSettingsController.formatTimestamp(row.receivedAt())}</td>
                                    <td>${row.sectionLabel()}</td>
                                    <td data-pii-blur>${row.studentDisplayName()}</td>
                                    <td>
                                        <strong>${row.assignmentTitle()}</strong>
                                        @if (row.categoryName() != null && !row.categoryName().isBlank())
                                            <span class="ds-field__hint"> · ${row.categoryName()}</span>
                                        @endif
                                    </td>
                                    <td class="b3c-num">
                                        @if (row.pointsEarned() != null)
                                            ${row.pointsEarned().toPlainString()} / ${row.pointsPossible().toPlainString()}
                                        @else
                                            &mdash; / ${row.pointsPossible().toPlainString()}
                                        @endif
                                        @if (row.letterGrade() != null && !row.letterGrade().isBlank())
                                            (${row.letterGrade()})
                                        @endif
                                    </td>
                                    <td>
                                        @if ("scored".equals(row.status()))
                                            <span class="ds-pill ds-pill--active">Scored</span>
                                        @else
                                            <span class="ds-pill ds-pill--inactive">${row.status()}</span>
                                        @endif
                                    </td>
                                    <td class="b3c-num">
                                        @if (row.appliedScoreId() != null)
                                            <span class="ds-pill ds-pill--active">Applied (#${row.appliedScoreId()})</span>
                                        @else
                                            <span class="ds-pill ds-pill--inactive">Recorded only</span>
                                        @endif
                                    </td>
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
