@import java.util.List
@import org.hydrogen.domain.onboarding.LegacyImportModels.ImportJobSummary
@import org.hydrogen.domain.onboarding.LegacyImportModels.ImportKind
@import org.hydrogen.domain.onboarding.LegacyImportModels.MappingProfileView
@import org.hydrogen.web.onboarding.LegacyImportController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param boolean sandboxMode
@param List<ImportJobSummary> recentJobs
@param List<MappingProfileView> profiles
@param String notice = null
@param String error = null

@template.layout.b3c_shell(
    pageTitle = "Legacy Data Import",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Legacy Data Import",
    heading = "Legacy Data Import Workbench",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.onboarding.pivots(activeTab = "import")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/district/onboarding">@template.layout.icon(name = "arrow_back")Launch Checklist</a>
        <a class="app-button app-button--standard" href="/district/onboarding/handoff">@template.layout.icon(name = "article")Printable Handoff</a>
    `,
    main = @`
    <div class="onb-page">
        @if (notice != null && !notice.isBlank())
            <div class="onb-banner onb-banner--ok" role="status">
                <div class="onb-banner__body">
                    @template.layout.icon(name = "check")
                    <div><p class="onb-banner__title">${notice}</p></div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="onb-banner onb-banner--danger" role="alert">
                <div class="onb-banner__body">
                    @template.layout.icon(name = "warning")
                    <div><p class="onb-banner__title">${error}</p></div>
                </div>
            </div>
        @endif

        @if (sandboxMode)
            <div class="onb-banner onb-banner--warn" role="status">
                <div class="onb-banner__body">
                    @template.layout.icon(name = "warning")
                    <div>
                        <p class="onb-banner__title">Sandbox sample data is currently active.</p>
                        <p class="onb-banner__text">Before committing production rosters, return to the Launch Checklist and clear Sandbox sample data.</p>
                    </div>
                </div>
                <a class="app-button app-button--standard" href="/district/onboarding">Manage Sandbox</a>
            </div>
        @endif

        <div class="onb-source-grid">
            <section class="b3c-box onb-source-card" aria-labelledby="src-oneroster-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="src-oneroster-title">OneRoster 1.1/1.2 CSV Zip</h2>
                    <span class="b3c-chip b3c-chip--info">Full Migration</span>
                </div>
                <div class="onb-source-card__body">
                    <p class="onb-source-card__desc">Upload a standard OneRoster CSV zip bundle (<span class="onb-code">orgs.csv</span>, <span class="onb-code">academicSessions.csv</span>, <span class="onb-code">users.csv</span>, <span class="onb-code">courses.csv</span>, <span class="onb-code">classes.csv</span>, <span class="onb-code">enrollments.csv</span>) for one-shot staged dry-run and atomic commit.</p>
                    <form method="post" action="/district/onboarding/import/upload" enctype="multipart/form-data" class="onb-source-card__form">
                        @template.layout.csrf()
                        <input type="hidden" name="kind" value="${ImportKind.ONEROSTER_ZIP.dbValue()}">
                        <label class="onb-field">
                            <span class="onb-field__label">OneRoster Zip Archive</span>
                            <input class="onb-file-input" type="file" name="file" accept=".zip,application/zip" required>
                        </label>
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "upload_file")Upload &amp; Dry-Run Zip</button>
                    </form>
                </div>
            </section>

            <section class="b3c-box onb-source-card onb-source-card--msds" aria-labelledby="src-msds-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="src-msds-title">Michigan CEPI MSDS XML</h2>
                    <span class="b3c-chip b3c-chip--info">State-Verified</span>
                </div>
                <div class="onb-source-card__body">
                    <p class="onb-source-card__desc">Import your Michigan MSDS Student Record Maintenance or General Collection XML export for state-verified 10-digit UICs, legal names, dates of birth, grade levels, and building codes.</p>
                    <form method="post" action="/district/onboarding/import/upload" enctype="multipart/form-data" class="onb-source-card__form">
                        @template.layout.csrf()
                        <input type="hidden" name="kind" value="${ImportKind.MSDS_XML.dbValue()}">
                        <label class="onb-field">
                            <span class="onb-field__label">MSDS XML File</span>
                            <input class="onb-file-input" type="file" name="file" accept=".xml,application/xml,text/xml" required>
                        </label>
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "upload_file")Upload &amp; Dry-Run XML</button>
                    </form>
                </div>
            </section>

            <section class="b3c-box onb-source-card onb-source-card--csv" aria-labelledby="src-csv-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="src-csv-title">Flexible Legacy CSV</h2>
                    <span class="b3c-chip b3c-chip--ok">Interactive Mapper</span>
                </div>
                <div class="onb-source-card__body">
                    <p class="onb-source-card__desc">Upload any CSV export from a prior student system. Inspect headers with live sample rows, map columns to Hydrogen fields, and optionally save a reusable mapping profile.</p>
                    <form method="post" action="/district/onboarding/import/upload" enctype="multipart/form-data" class="onb-source-card__form">
                        @template.layout.csrf()
                        <label class="onb-field">
                            <span class="onb-field__label">Target Record Type</span>
                            <select class="onb-select" name="kind" required>
                                <option value="${ImportKind.CSV_SCHOOLS.dbValue()}">Buildings &amp; Tracks</option>
                                <option value="${ImportKind.CSV_STAFF.dbValue()}">Staff &amp; Teachers</option>
                                <option value="${ImportKind.CSV_STUDENTS.dbValue()}" selected="true">Students &amp; Enrollments</option>
                                <option value="${ImportKind.CSV_GUARDIANS.dbValue()}">Parents &amp; Guardians</option>
                                <option value="${ImportKind.CSV_SCHEDULES.dbValue()}">Courses, Sections &amp; Schedules</option>
                            </select>
                        </label>
                        @if (profiles != null && !profiles.isEmpty())
                            <label class="onb-field">
                                <span class="onb-field__label">Saved Mapping Profile (Optional)</span>
                                <select class="onb-select" name="profileId">
                                    <option value="">Auto-detect column headers</option>
                                    @for (MappingProfileView p : profiles)
                                        <option value="${p.id()}">${p.profileName()} (${p.kind().displayLabel()})</option>
                                    @endfor
                                </select>
                            </label>
                        @endif
                        <label class="onb-field">
                            <span class="onb-field__label">CSV File</span>
                            <input class="onb-file-input" type="file" name="file" accept=".csv,text/csv" required>
                        </label>
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "tune")Upload &amp; Map Columns</button>
                    </form>
                </div>
            </section>
        </div>

        <div class="onb-template-bar" aria-label="Downloadable CSV templates">
            <span class="onb-template-bar__label">@template.layout.icon(name = "download")Download CSV Templates:</span>
            <a class="app-button app-button--text" href="/district/onboarding/import/templates/csv_schools.csv">Buildings CSV</a>
            <a class="app-button app-button--text" href="/district/onboarding/import/templates/csv_staff.csv">Staff CSV</a>
            <a class="app-button app-button--text" href="/district/onboarding/import/templates/csv_students.csv">Students CSV</a>
            <a class="app-button app-button--text" href="/district/onboarding/import/templates/csv_guardians.csv">Guardians CSV</a>
            <a class="app-button app-button--text" href="/district/onboarding/import/templates/csv_schedules.csv">Schedules CSV</a>
        </div>

        <section class="b3c-box" aria-labelledby="onb-profiles-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="onb-profiles-title">Saved Regional Mapping Profiles</h2>
                <span class="b3c-box__meta">Export once and reuse across an entire regional consortium</span>
            </div>
            <div class="onb-profile-split">
                <div>
                    @if (profiles == null || profiles.isEmpty())
                        <p class="b3c-quiet">No reusable column mapping profiles saved yet. Save a profile during CSV column mapping or import a consortium profile JSON file.</p>
                    @else
                        <ul class="onb-profile-list">
                            @for (MappingProfileView profile : profiles)
                                <li class="onb-profile-item">
                                    <div class="onb-profile-item__info">
                                        <div class="onb-profile-item__name">${profile.profileName()}</div>
                                        <div class="onb-profile-item__meta">${profile.kind().displayLabel()} · <span class="b3c-num">${profile.columnMap().size()}</span> mapped columns · Updated ${LegacyImportController.formatTimestamp(profile.updatedAt())}</div>
                                    </div>
                                    <a class="app-button app-button--standard" href="/district/onboarding/profiles/${profile.id()}.json">@template.layout.icon(name = "download")Export JSON</a>
                                </li>
                            @endfor
                        </ul>
                    @endif
                </div>
                <div class="onb-profile-import-box">
                    <h3 class="onb-profile-import-box__title">Import Consortium Profile JSON</h3>
                    <p class="onb-field__hint">Upload a mapping profile JSON exported from another Hydrogen district or regional service agency.</p>
                    <form method="post" action="/district/onboarding/profiles/import" enctype="multipart/form-data" class="onb-stack">
                        @template.layout.csrf()
                        <label class="onb-field">
                            <span class="onb-field__label">Profile JSON File</span>
                            <input class="onb-file-input" type="file" name="profileFile" accept=".json,application/json" required>
                        </label>
                        <div>
                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "upload_file")Import Profile JSON</button>
                        </div>
                    </form>
                </div>
            </div>
        </section>

        <section class="b3c-box b3c-box--flush" aria-labelledby="onb-history-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="onb-history-title">Recent Import History</h2>
                <span class="b3c-box__meta b3c-num">${recentJobs != null ? recentJobs.size() : 0} job(s)</span>
            </div>
            @if (recentJobs == null || recentJobs.isEmpty())
                <p class="b3c-box__empty">No legacy import jobs have been staged yet. Choose a source above to upload your first file.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Recent legacy import jobs</caption>
                        <thead>
                            <tr>
                                <th scope="col">Job</th>
                                <th scope="col">Source</th>
                                <th scope="col">File</th>
                                <th scope="col">Status</th>
                                <th scope="col">Rows</th>
                                <th scope="col">Diff Summary</th>
                                <th scope="col">Created</th>
                                <th scope="col">Action</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (ImportJobSummary job : recentJobs)
                                !{
                                    String st = job.status() == null ? "" : job.status().toLowerCase(java.util.Locale.ROOT);
                                    String chipClass = switch (st) {
                                        case "committed" -> "b3c-chip--ok";
                                        case "staged" -> "b3c-chip--info";
                                        case "mapping" -> "b3c-chip--warn";
                                        default -> "";
                                    };
                                    String chipLabel = LegacyImportController.formatJobStatus(job.status());
                                    String actionHref = "mapping".equals(st)
                                            ? "/district/onboarding/import/" + job.id() + "/map"
                                            : "/district/onboarding/import/" + job.id() + "/review";
                                    String actionText = "mapping".equals(st)
                                            ? "Resume Mapping"
                                            : ("staged".equals(st) ? "Review & Commit" : "View Summary");
                                }
                                <tr>
                                    <td class="b3c-num">#${job.id()}</td>
                                    <td>${job.kind().displayLabel()}</td>
                                    <td><span class="onb-code">${job.fileName()}</span></td>
                                    <td><span class="b3c-chip ${chipClass}">${chipLabel}</span></td>
                                    <td class="b3c-num">${job.totalRows()}</td>
                                    <td class="b3c-num">+${job.createCount()} create · ${job.updateCount()} update · ${job.skipCount()} skip · ${job.errorCount()} err</td>
                                    <td class="b3c-num">${LegacyImportController.formatTimestamp(job.createdAt())}</td>
                                    <td><a class="app-button app-button--standard" href="${actionHref}">${actionText}</a></td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>
    </div>
    `
)
