@import java.util.List
@import org.hydrogen.domain.midatahub.MiDataHubSisModels
@import org.hydrogen.domain.midatahub.MiDataHubSisModels.SettingsView
@import org.hydrogen.domain.midatahub.MiDataHubSisModels.SnackPackImportView
@import org.hydrogen.domain.midatahub.MiDataHubSisModels.SnackPackProfile
@import org.hydrogen.web.midatahub.MiDataHubController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param SettingsView settings
@param List<SnackPackImportView> recentImports
@param SnackPackProfile snackPackProfile = null
@param String notice = null
@param String errorMessage = null
@param boolean canManageMiDataHub = false

@template.layout.b3c_shell(
    pageTitle = "MiDataHub Snack-Pack",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Integrations",
    heading = "Michigan Snack-Pack Transfer Intake",
    extraCss = extraCss,
    stepper = @``,
    pivots = @``,
    headerActions = @`
        @if (canManageMiDataHub)
            <a class="app-button app-button--standard" href="/admin/midatahub">@template.layout.icon(name = "sync_alt")MiDataHub Ed-Fi Cockpit</a>
        @endif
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

        @if (!settings.snackpackEnabled())
            <div class="b3c-banner b3c-banner--warn" role="status">
                @template.layout.icon(name = "warning")
                <span>Michigan Snack-Pack transfer intake is currently disabled in district MiDataHub settings.</span>
            </div>
        @endif

        <div class="b3c-banner b3c-banner--info">
            @template.layout.icon(name = "lock")
            <span>FERPA Audit Notice: Every Snack-Pack lookup is logged with your staff account and timestamp. Program flags show boolean indicators only; clinical IEP records and confidential counseling notes remain sealed per FERPA.</span>
        </div>

        <section class="b3c-box">
            <div class="b3c-box__head b3c-box__head--action">
                <h2 class="b3c-box__title">Look Up Incoming Transfer Student by 10-Digit Michigan UIC</h2>
                <span class="b3c-box__meta">
                    @if (MiDataHubSisModels.API_MODE_SANDBOX.equals(settings.apiMode()))
                        <span class="b3c-chip b3c-chip--warn">Built-in Sandbox Simulator</span>
                    @else
                        <span class="b3c-chip b3c-chip--info">Ed-Fi ODS/API v7.x</span>
                    @endif
                </span>
            </div>
            <form method="post" action="/midatahub/snackpack/lookup" class="ds-stack">
                @template.layout.csrf()
                <div class="ds-lookup">
                    <label class="ds-field ds-lookup__field">
                        <span class="ds-field__label">10-Digit Michigan CEPI UIC</span>
                        <input class="ds-input ds-code"
                               type="text"
                               name="uic"
                               inputmode="numeric"
                               pattern="[0-9]{10}"
                               minlength="10"
                               maxlength="10"
                               required
                               autocomplete="off"
                               aria-describedby="snackpack-uic-hint"
                               placeholder="1029384756"
                               value="${snackPackProfile != null ? snackPackProfile.uic() : ""}">
                    </label>
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Look Up Snack-Pack Summary</button>
                </div>
                <p class="ds-field__hint" id="snackpack-uic-hint">Enter exactly 10 digits with no dashes or spaces. Built-in Sandbox Simulator mode accepts any 10-digit UIC (for example 1029384756).</p>
            </form>
        </section>

        @if (snackPackProfile != null)
            <section class="b3c-box">
                <div class="b3c-box__head b3c-box__head--ok">
                    <h2 class="b3c-box__title">Transfer Mobility Summary</h2>
                    <span class="b3c-box__meta b3c-num">${MiDataHubController.formatApiMode(snackPackProfile.apiMode())} · Retrieved ${MiDataHubController.formatTimestamp(snackPackProfile.retrievedAt())}</span>
                </div>
                <div class="ds-stack">
                    <dl class="ds-facts">
                        <div>
                            <dt>Student Name</dt>
                            <dd data-pii-blur>${snackPackProfile.lastName()}, ${snackPackProfile.firstName()}</dd>
                        </div>
                        <div>
                            <dt>Michigan UIC</dt>
                            <dd class="ds-code" data-pii-blur>${snackPackProfile.uic()}</dd>
                        </div>
                        <div>
                            <dt>Date of Birth</dt>
                            <dd class="b3c-num" data-pii-blur>${MiDataHubController.formatDate(snackPackProfile.birthDate())}</dd>
                        </div>
                        <div>
                            <dt>Grade Level</dt>
                            <dd>${snackPackProfile.gradeLevel() != null && !snackPackProfile.gradeLevel().isBlank() ? snackPackProfile.gradeLevel() : "Not on file"}</dd>
                        </div>
                        <div>
                            <dt>Prior District &amp; LEA</dt>
                            <dd>
                                ${snackPackProfile.sourceDistrictName() != null && !snackPackProfile.sourceDistrictName().isBlank() ? snackPackProfile.sourceDistrictName() : "Not on file"}
                                @if (snackPackProfile.sourceLeaCode() != null && !snackPackProfile.sourceLeaCode().isBlank())
                                    <small>LEA <span class="ds-code">${snackPackProfile.sourceLeaCode()}</span></small>
                                @endif
                            </dd>
                        </div>
                        <div>
                            <dt>Prior School</dt>
                            <dd>${snackPackProfile.sourceSchoolName() != null && !snackPackProfile.sourceSchoolName().isBlank() ? snackPackProfile.sourceSchoolName() : "Not on file"}</dd>
                        </div>
                        <div>
                            <dt>Prior Attendance Rate</dt>
                            <dd class="b3c-num">${MiDataHubController.formatPercent(snackPackProfile.attendanceRatePct())}</dd>
                        </div>
                    </dl>

                    <div class="ds-stack">
                        <div class="ds-row-actions">
                            <span class="b3c-chip ${snackPackProfile.hasIepIndicator() ? "b3c-chip--plan" : ""}">IEP Indicator: ${snackPackProfile.hasIepIndicator() ? "Yes" : "No"}</span>
                            <span class="b3c-chip ${snackPackProfile.hasElIndicator() ? "b3c-chip--info" : ""}">EL Indicator: ${snackPackProfile.hasElIndicator() ? "Yes" : "No"}</span>
                            <span class="b3c-chip ${snackPackProfile.hasStabilityIndicator() ? "b3c-chip--warn" : ""}">Stability Indicator: ${snackPackProfile.hasStabilityIndicator() ? "Yes" : "No"}</span>
                        </div>
                        <p class="ds-field__hint">Program indicators are boolean transfer coordination flags only. Clinical IEP documents, evaluations, and confidential counseling details remain sealed per FERPA.</p>
                    </div>

                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide" data-no-row-select>
                            <caption class="b3c-sr-only">Recent courses and credits from Michigan Snack-Pack transfer summary</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Course Code</th>
                                    <th scope="col">Course Title</th>
                                    <th scope="col">Term</th>
                                    <th scope="col">Letter Grade</th>
                                    <th scope="col">Credits Earned</th>
                                </tr>
                            </thead>
                            <tbody>
                                @if (snackPackProfile.recentCourses().isEmpty())
                                    <tr>
                                        <td colspan="5">No recent course transcript records were returned in this Snack-Pack summary.</td>
                                    </tr>
                                @else
                                    @for (var course : snackPackProfile.recentCourses())
                                        <tr>
                                            <td class="ds-code">${course.courseCode() != null ? course.courseCode() : "\u2014"}</td>
                                            <td>${course.courseTitle() != null ? course.courseTitle() : "Not on file"}</td>
                                            <td>${course.termName() != null ? course.termName() : "\u2014"}</td>
                                            <td>${course.letterGrade() != null && !course.letterGrade().isBlank() ? course.letterGrade() : "\u2014"}</td>
                                            <td class="b3c-num">${MiDataHubController.formatCredits(course.creditsEarned())}</td>
                                        </tr>
                                    @endfor
                                @endif
                            </tbody>
                        </table>
                    </div>
                </div>
            </section>
        @endif

        <section class="b3c-box b3c-box--flush">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title">Recent Audited Snack-Pack Lookups</h2>
                <span class="b3c-box__meta">Latest ${recentImports.size()} FERPA-audited ${recentImports.size() == 1 ? "lookup" : "lookups"}</span>
            </div>
            <div class="b3c-box__scroll">
                <table class="b3c-table-wide" data-no-row-select>
                    <caption class="b3c-sr-only">Recent FERPA-audited Michigan Snack-Pack transfer lookups</caption>
                    <thead>
                        <tr>
                            <th scope="col">Looked Up</th>
                            <th scope="col">Michigan UIC</th>
                            <th scope="col">Prior District</th>
                            <th scope="col">Prior School</th>
                            <th scope="col">LEA Code</th>
                            <th scope="col">Mode</th>
                            <th scope="col">Local Match</th>
                            <th scope="col">Looked Up By</th>
                        </tr>
                    </thead>
                    <tbody>
                        @if (recentImports.isEmpty())
                            <tr>
                                <td colspan="8">No Michigan Snack-Pack transfer lookups have been recorded yet.</td>
                            </tr>
                        @else
                            @for (var row : recentImports)
                                <tr>
                                    <td class="b3c-num">${MiDataHubController.formatTimestamp(row.importedAt())}</td>
                                    <td class="ds-code" data-pii-blur>${row.uic()}</td>
                                    <td>${row.sourceDistrictName() != null && !row.sourceDistrictName().isBlank() ? row.sourceDistrictName() : "Not on file"}</td>
                                    <td>${row.sourceSchoolName() != null && !row.sourceSchoolName().isBlank() ? row.sourceSchoolName() : "Not on file"}</td>
                                    <td class="ds-code">${row.sourceLeaCode() != null && !row.sourceLeaCode().isBlank() ? row.sourceLeaCode() : "\u2014"}</td>
                                    <td>
                                        @if (MiDataHubSisModels.API_MODE_SANDBOX.equals(row.apiMode()))
                                            <span class="b3c-chip b3c-chip--warn">Sandbox</span>
                                        @else
                                            <span class="b3c-chip b3c-chip--info">Ed-Fi v7.x</span>
                                        @endif
                                    </td>
                                    <td>
                                        @if (row.studentId() != null)
                                            <a href="/students/${row.studentId()}">Matched (#${row.studentId()})</a>
                                        @else
                                            <span class="b3c-chip">Prospective transfer</span>
                                        @endif
                                    </td>
                                    <td>${row.importedByName() != null ? row.importedByName() : "Staff"}</td>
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
