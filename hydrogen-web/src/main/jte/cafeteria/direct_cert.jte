@import java.util.LinkedHashMap
@import java.util.ArrayList
@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.cafeteria.CafeteriaModels.DirectCertPageView
@import org.hydrogen.domain.cafeteria.CafeteriaModels.SiblingExtensionCandidate
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param DirectCertPageView page
@param String notice = null
@param String error = null
!{
    Map<String, List<SiblingExtensionCandidate>> groupedSiblings = new LinkedHashMap<>();
    for (var s : page.pendingSiblingExtensions()) {
        groupedSiblings.computeIfAbsent(s.householdLabel(), k -> new ArrayList<>()).add(s);
    }
}
@template.layout.b3c_shell(
    pageTitle = "Direct certification",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Meal eligibility",
    stepper = @`<span class="b3c-list-meta">School year <b class="b3c-num">${page.schoolYearName()}</b> · Nutrition Desk</span>`,
    pivots = @`
        @template.cafeteria.subnav(
            current = "eligibility",
            section = "pivots",
            posEnabled = deskAccess.posEnabled(),
            canOperatePos = deskAccess.canOperatePos(),
            canAccounts = deskAccess.canViewAccounts(),
            canVoidAdjust = deskAccess.canVoidAdjust(),
            canMenus = deskAccess.canManageMenus(),
            canViewTier3 = deskAccess.canViewEligibilityConfidential(),
            canManageTier3 = deskAccess.canManageEligibility(),
            canCep = deskAccess.canCepAudit(),
            canClaims = deskAccess.canClaimsAndGl(),
            canSettings = deskAccess.canManageSettings())
    `,
    extraCss = "/css/cafeteria.css",
    main = @`
        <div class="caf-page">
            @template.cafeteria.subnav(current = "direct-cert", canViewTier3 = deskAccess.canViewEligibilityConfidential(), canManageTier3 = deskAccess.canManageEligibility(), canCep = deskAccess.canCepAudit())

            <div class="caf-banner caf-banner--teal" role="note">
                <div>
                    <p class="caf-banner__title">Confidential meal eligibility</p>
                    <p class="caf-banner__text">USDA 7 CFR 245.6 · every record you open is logged</p>
                </div>
            </div>

            @if (notice != null && !notice.isBlank())
                <div class="caf-banner caf-banner--ok" role="status"><p class="caf-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="caf-banner caf-banner--danger" role="alert"><p class="caf-banner__title">${error}</p></div>
            @endif

            <div class="b3c-forms">
                <section class="b3c-box" aria-labelledby="dc-upload-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="dc-upload-title">Upload CEPI direct certification</h2>
                    </div>
                    <form method="post" action="/cafeteria/eligibility/direct-cert/import" enctype="multipart/form-data">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="dc-file">CEPI direct cert file</label>
                            <input class="app-field__input" id="dc-file" name="file" type="file" accept=".csv" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="dc-checkpoint">Checkpoint</label>
                            <select class="app-field__select" id="dc-checkpoint" name="checkpointCode">
                                <option value="boy">Beginning of year</option>
                                <option value="month_3">+3 months</option>
                                <option value="month_6">+6 months</option>
                                <option value="adhoc">Ad hoc</option>
                            </select>
                        </div>
                        <div class="caf-form-actions">
                            <button type="submit" class="app-button app-button--main">Upload and match</button>
                        </div>
                    </form>
                </section>

                <section class="b3c-box" aria-labelledby="dc-last-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="dc-last-title">Last import</h2>
                    </div>
                    @if (page.lastBatch() == null)
                        <p class="b3c-box__empty">No direct certification files imported this school year.</p>
                    @else
                        <dl class="caf-dl">
                            <dt>File</dt>
                            <dd>${page.lastBatch().fileName()}</dd>
                            <dt>Checkpoint</dt>
                            <dd>${page.lastBatch().checkpointCode()}</dd>
                            <dt>Imported on</dt>
                            <dd class="b3c-num">${page.lastBatch().importedAt().toString()}</dd>
                            <dt>Rows processed</dt>
                            <dd class="b3c-num">${page.lastBatch().totalRows()}</dd>
                            <dt>Imported by</dt>
                            <dd>${page.lastBatch().importedByName()}</dd>
                        </dl>
                    @endif
                </section>
            </div>

            @if (page.lastBatch() != null)
                <dl class="b3c-figures" aria-label="Last import results">
                    <div class="caf-fig--ok">
                        <dt>Exact matches</dt>
                        <dd class="b3c-num">${page.lastBatch().matchedCount()}</dd>
                    </div>
                    <div class="caf-fig--warn">
                        <dt>Near-matches</dt>
                        <dd class="b3c-num">${page.lastBatch().nearMatchCount()}</dd>
                    </div>
                    <div class="caf-fig--danger">
                        <dt>Unmatched</dt>
                        <dd class="b3c-num">${page.lastBatch().unmatchedCount()}</dd>
                    </div>
                    <div>
                        <dt>Sibling extensions</dt>
                        <dd class="b3c-num">${page.lastBatch().siblingExtendedCount()}</dd>
                    </div>
                </dl>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="dc-near-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="dc-near-title">Near-matches to confirm</h2>
                </div>
                @if (page.pendingNearMatches().isEmpty())
                    <p class="b3c-box__empty">No near-matches to confirm.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Near-match review queue">
                        <table class="b3c-table-wide caf-stack">
                            <caption class="b3c-sr-only">Direct certification near-match review queue</caption>
                            <thead>
                                <tr>
                                    <th scope="col">File record</th>
                                    <th scope="col">Hydrogen student</th>
                                    <th scope="col" class="b3c-table-wide__num">Score</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : page.pendingNearMatches())
                                    <tr>
                                        <td data-label="File record">
                                            <span data-pii-blur="true">${row.rawLastName() != null ? row.rawLastName() : ""}, ${row.rawFirstName() != null ? row.rawFirstName() : ""}</span>
                                            <span class="b3c-quiet"> · <span class="b3c-num" data-pii-blur="true">${row.rawBirthDate() != null ? row.rawBirthDate().toString() : "No DOB"}</span> · UIC <span class="b3c-num" data-pii-blur="true">${row.uicRaw() != null ? row.uicRaw() : "—"}</span> · ${row.programCode()}</span>
                                        </td>
                                        <td data-label="Hydrogen student">
                                            <span data-pii-blur="true">${row.candidateDisplayName()}</span>
                                            <span class="b3c-quiet"> · <span class="b3c-num" data-pii-blur="true">${row.candidateBirthDate() != null ? row.candidateBirthDate().toString() : "No DOB"}</span> · ID <span class="b3c-num" data-pii-blur="true">${row.candidateSisId() != null ? row.candidateSisId() : "—"}</span></span>
                                        </td>
                                        <td data-label="Score" class="b3c-table-wide__num b3c-num">${row.matchScore() != null ? row.matchScore().toPlainString() : "0.00"}</td>
                                        <td data-label="Actions" class="b3c-table-wide__actions">
                                            <form class="caf-inline-form" method="post" action="/cafeteria/eligibility/direct-cert/rows/${row.rowId()}/confirm">
                                                @template.layout.csrf()
                                                <button type="submit" class="app-button app-button--text">Confirm</button>
                                            </form>
                                            <form class="caf-inline-form" method="post" action="/cafeteria/eligibility/direct-cert/rows/${row.rowId()}/reject">
                                                @template.layout.csrf()
                                                <button type="submit" class="app-button app-button--text">Not a match</button>
                                            </form>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" aria-labelledby="dc-sib-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="dc-sib-title">Household sibling extensions</h2>
                </div>
                @if (groupedSiblings.isEmpty())
                    <p class="b3c-box__empty">No pending household sibling extensions.</p>
                @else
                    @for (var entry : groupedSiblings.entrySet())
                        <div class="caf-hh-group">
                            <h3 class="caf-hh-group__title" data-pii-blur="true">${entry.getKey()}</h3>
                            <ul class="caf-hh-list">
                                @for (var sib : entry.getValue())
                                    <li>
                                        <span><strong data-pii-blur="true">${sib.siblingDisplayName()}</strong> <span class="b3c-quiet">(${sib.siblingSchoolName()} · ID <span class="b3c-num" data-pii-blur="true">${sib.siblingSisId()}</span>)</span></span>
                                        <span class="b3c-quiet">Extended from <span data-pii-blur="true">${sib.sourceStudentName()}</span> · ${sib.sourceProgramCode()}</span>
                                    </li>
                                @endfor
                            </ul>
                        </div>
                    @endfor
                    <div class="caf-form-actions">
                        <form class="caf-inline-form" method="post" action="/cafeteria/eligibility/direct-cert/siblings/apply">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--main">Apply extensions and create notices</button>
                        </form>
                    </div>
                @endif
            </section>
        </div>
    `
)
