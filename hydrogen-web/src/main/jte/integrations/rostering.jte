@import org.hydrogen.web.rostering.RosteringAdminController.RosteringPageModel
@param RosteringPageModel page
@template.layout.district_admin_shell(
    pageTitle = "OneRoster + Clever rostering · Integrations",
    districtName = page.districtName(),
    schoolName = "District administration",
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Integrations",
    activeSection = "rostering",
    heading = "OneRoster + Clever rostering",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.activeClientCount()}</b> active API ${page.activeClientCount() == 1 ? "client" : "clients"}</span>`,
    headerActions = @``,
    extraCss = "/css/integrations.css",
    main = @`
        <div class="int-page">
            @if (page.notice() != null)
                <div class="int-banner int-banner--${page.noticeLevel()}" role="status">
                    <div>
                        <p class="int-banner__title">${page.notice()}</p>
                    </div>
                </div>
            @endif

            @if (page.newClientSecret() != null)
                <section class="b3c-box" role="alert" aria-labelledby="rostering-secret-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="rostering-secret-title">Copy your one-time client secret</h2>
                        <span class="b3c-chip b3c-chip--warn"><span class="b3c-dot" aria-hidden="true"></span>Shown once</span>
                    </div>
                    <p>We only show this secret once for <strong>${page.newClientName()}</strong>. Copy these credentials into your rostering partner now; we store only a SHA-256 digest.</p>
                    <dl class="sis-kv">
                        <div>
                            <dt>Client ID</dt>
                            <dd><code>${page.newClientId()}</code></dd>
                        </div>
                        <div>
                            <dt>Client secret</dt>
                            <dd><code>${page.newClientSecret()}</code></dd>
                        </div>
                        <div>
                            <dt>Token endpoint</dt>
                            <dd><code>POST /ims/oneroster/oauth/token</code></dd>
                        </div>
                    </dl>
                </section>
            @endif

            <dl class="b3c-figures" aria-label="Outbound rostering summary">
                <div class="${page.activeClientCount() > 0 ? "int-fig--ok" : ""}">
                    <dt>Active OAuth2 clients</dt>
                    <dd class="b3c-num">${page.activeClientCount()}</dd>
                </div>
                <div>
                    <dt>OneRoster REST versions</dt>
                    <dd class="b3c-num">1.1 + 1.2</dd>
                </div>
                <div>
                    <dt>Writable gradebook</dt>
                    <dd>Enabled</dd>
                </div>
                <div>
                    <dt>Export bundles logged</dt>
                    <dd class="b3c-num">${page.exportRunCount()}</dd>
                </div>
            </dl>

            <div class="b3c-cols">
                <section class="b3c-box" aria-labelledby="rostering-new-client-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="rostering-new-client-title">Create OAuth2 API client</h2>
                        <span class="b3c-box__meta">OAuth 2.0 client credentials</span>
                    </div>
                    <p>We issue scoped Bearer tokens for OneRoster 1.1 and 1.2 roster reads and writable gradebook sync. Every student-record request is logged under FERPA.</p>
                    <form method="post" action="/integrations/rostering/clients" class="int-form-grid">
                        @template.layout.csrf()
                        <div class="app-field int-form-grid__full">
                            <label class="app-field__label" for="rostering-client-name">Partner or tool name</label>
                            <input class="app-field__input" id="rostering-client-name" name="name" type="text"
                                   maxlength="160" required placeholder="e.g. Clever Roster Sync or Canvas Gradebook">
                        </div>

                        <div class="app-field int-form-grid__full">
                            <label class="app-field__label" for="rostering-version">Allowed OneRoster version</label>
                            <select class="app-field__select" id="rostering-version" name="oneRosterVersion">
                                <option value="both" selected>OneRoster 1.1 + 1.2 (both)</option>
                                <option value="1.2">OneRoster 1.2 only</option>
                                <option value="1.1">OneRoster 1.1 only</option>
                            </select>
                        </div>

                        <div class="app-field int-form-grid__full">
                            <span class="app-field__label">Permitted scopes</span>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="scopes" value="roster.readonly" checked>
                                <span><code>roster.readonly</code> — orgs, terms, courses, classes, users, and enrollments</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="scopes" value="demographics.readonly" checked>
                                <span><code>demographics.readonly</code> — student birth date and demographic attributes</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="scopes" value="gradebook.readonly">
                                <span><code>gradebook.readonly</code> — categories, line items, and student scores</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="scopes" value="gradebook.createput">
                                <span><code>gradebook.createput</code> — write line items and scores into open grading periods</span>
                            </label>
                        </div>

                        @if (!page.schools().isEmpty())
                            <div class="app-field int-form-grid__full">
                                <span class="app-field__label">Limit to specific schools (leave unchecked for all district schools)</span>
                                @for (var school : page.schools())
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" name="schoolIds" value="${school.id()}">
                                        <span>${school.name()}</span>
                                    </label>
                                @endfor
                            </div>
                        @endif

                        <div class="int-form-actions">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Create OAuth2 client</button>
                        </div>
                    </form>
                </section>

                <aside class="b3c-box" aria-labelledby="rostering-exports-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="rostering-exports-title">OneRoster + Clever ZIP exports</h2>
                        <span class="b3c-box__meta">Formula-safe RFC-4180 CSV</span>
                    </div>
                    <p>Download a fresh ZIP archive for SFTP or manual roster upload. We neutralize spreadsheet formulas, exclude ended or no-contact guardians, and record every run in our append-only audit log.</p>

                    <div class="int-form-grid">
                        <div class="int-form-grid__full">
                            <form method="post" action="/integrations/rostering/export/oneroster-1-1" class="int-inline-form">
                                @template.layout.csrf()
                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "download")Download OneRoster 1.1 CSV ZIP</button>
                            </form>
                        </div>
                        <div class="int-form-grid__full">
                            <form method="post" action="/integrations/rostering/export/oneroster-1-2" class="int-inline-form">
                                @template.layout.csrf()
                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "download")Download OneRoster 1.2 CSV ZIP</button>
                            </form>
                        </div>
                        <div class="int-form-grid__full">
                            <form method="post" action="/integrations/rostering/export/clever" class="int-inline-form">
                                @template.layout.csrf()
                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "download")Download Clever 5-file + contacts ZIP</button>
                            </form>
                        </div>
                    </div>

                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">REST endpoint reference</h2>
                        <span class="b3c-box__meta">Bearer token auth</span>
                    </div>
                    <dl class="sis-kv">
                        <div>
                            <dt>Token exchange</dt>
                            <dd><code>POST /ims/oneroster/oauth/token</code></dd>
                        </div>
                        <div>
                            <dt>OneRoster 1.1 base</dt>
                            <dd><code>GET /ims/oneroster/v1p1/{orgs|academicSessions|courses|classes|users|enrollments|demographics|categories|lineItems|results}</code></dd>
                        </div>
                        <div>
                            <dt>OneRoster 1.2 base</dt>
                            <dd><code>GET /ims/oneroster/v1p2/{collection}</code></dd>
                        </div>
                        <div>
                            <dt>Writable gradebook</dt>
                            <dd><code>PUT /ims/oneroster/v1p2/lineItems/{sourcedId}</code> and <code>PUT /ims/oneroster/v1p2/results/{sourcedId}</code></dd>
                        </div>
                    </dl>
                </aside>
            </div>

            <section class="b3c-box" aria-labelledby="rostering-parentsquare-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="rostering-parentsquare-title">ParentSquare Crossover Export (6-File CSV)</h2>
                    <span class="b3c-box__meta">Transition bridge</span>
                </div>
                <p>Moving off an existing SIS before your ParentSquare contract ends? Download the six roster files ParentSquare imports (<code>schools.csv</code>, <code>staff.csv</code>, <code>students.csv</code>, <code>guardians.csv</code>, <code>sections.csv</code>, and <code>enrollments.csv</code>) straight from our records. Your district can retire its prior SIS on schedule and keep ParentSquare synced until its contract ends.</p>
                <p>We include active records only, leave out ended guardian links and any guardian marked no-contact, neutralize spreadsheet formulas, and record every run in the audit log below.</p>
                <form method="post" action="/integrations/rostering/export/parentsquare" class="int-inline-form">
                    @template.layout.csrf()
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "download")Download ParentSquare 6-file CSV ZIP</button>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="rostering-clients-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="rostering-clients-title">OAuth2 API clients</h2>
                    <span class="b3c-box__meta"><b class="b3c-num">${page.totalClientCount()}</b> total</span>
                </div>
                @if (page.clients().isEmpty())
                    <p class="b3c-box__empty">We have not created any outbound OneRoster OAuth2 clients yet.</p>
                @else
                    <div class="b3c-table-wrap">
                        <table class="b3c-table">
                            <caption class="b3c-sr-only">Outbound OneRoster OAuth2 clients</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Partner</th>
                                    <th scope="col">Client ID</th>
                                    <th scope="col">Version</th>
                                    <th scope="col">Scopes</th>
                                    <th scope="col">School reach</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Last used</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var client : page.clients())
                                    <tr>
                                        <td><strong>${client.name()}</strong></td>
                                        <td><code>${client.clientId()}</code></td>
                                        <td class="b3c-num">${client.oneRosterVersion()}</td>
                                        <td>${client.scopesSummary()}</td>
                                        <td>${client.schoolScopeLabel()}</td>
                                        <td>
                                            @if (client.active())
                                                <span class="b3c-chip b3c-chip--ok"><span class="b3c-dot" aria-hidden="true"></span>Active</span>
                                            @else
                                                <span class="b3c-chip"><span class="b3c-dot" aria-hidden="true"></span>Revoked</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${client.lastUsedLabel()}</td>
                                        <td>
                                            @if (client.active())
                                                <form method="post" action="/integrations/rostering/clients/${client.id()}/rotate" class="int-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--standard">Rotate secret</button>
                                                </form>
                                                <form method="post" action="/integrations/rostering/clients/${client.id()}/revoke" class="int-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--text">Revoke</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">Inactive</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="rostering-runs-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="rostering-runs-title">Recent export runs</h2>
                    <span class="b3c-box__meta">Append-only audit log</span>
                </div>
                @if (page.recentRuns().isEmpty())
                    <p class="b3c-box__empty">No OneRoster or Clever ZIP export bundles have been generated yet.</p>
                @else
                    <div class="b3c-table-wrap">
                        <table class="b3c-table">
                            <caption class="b3c-sr-only">Recent OneRoster and Clever export runs</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Format</th>
                                    <th scope="col">Trigger</th>
                                    <th scope="col">Run by</th>
                                    <th scope="col">Schools</th>
                                    <th scope="col">Rows</th>
                                    <th scope="col">Size</th>
                                    <th scope="col">SHA-256</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Generated</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var run : page.recentRuns())
                                    <tr>
                                        <td><strong>${run.formatLabel()}</strong></td>
                                        <td>${run.triggerSource()}</td>
                                        <td>${run.actorLabel()}</td>
                                        <td class="b3c-num">${run.schoolCount()}</td>
                                        <td class="b3c-num">${run.rowCount()}</td>
                                        <td class="b3c-num">${run.byteSizeLabel()}</td>
                                        <td><code>${run.sha256Short()}</code></td>
                                        <td>
                                            <span class="b3c-chip ${"succeeded".equals(run.status()) ? "b3c-chip--ok" : "b3c-chip--alert"}">
                                                <span class="b3c-dot" aria-hidden="true"></span>${run.status()}
                                            </span>
                                        </td>
                                        <td class="b3c-num">${run.createdLabel()}</td>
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
