@import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumConsoleSnapshot
@import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumSettingsView
@import org.hydrogen.domain.consortium.ConsortiumModels.HostedDistrictView
@import org.hydrogen.domain.consortium.ConsortiumModels.ProgramKind
@import org.hydrogen.domain.consortium.ConsortiumModels.RegionalProgramLinkView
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
    pageTitle = "Shared Regional Programs",
    districtName = districtName,
    schoolName = settings.consortiumName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Consortium Console",
    heading = "Shared Regional Programs",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.consortium.pivots(activeTab = "programs")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/consortium">@template.layout.icon(name = "arrow_back")Hosted Districts</a>
        <a class="app-button app-button--main" href="#add-program-link">@template.layout.icon(name = "add_link")Add Shared Program Link</a>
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

        <section class="b3c-box b3c-box--flush" aria-labelledby="con-prog-list-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="con-prog-list-title">Shared Regional CTE &amp; Center-Based Program Links</h2>
                <span class="b3c-box__meta b3c-num">${snapshot.programLinks().size()} program links</span>
            </div>

            @if (snapshot.programLinks().isEmpty())
                <p class="b3c-box__empty">No shared regional program links configured yet. Link a sending district to a host CTE or center-based special education site below.</p>
            @else
                <div class="con-table-scroll">
                    <table class="b3c-table-wide con-fleet-table" data-no-row-select>
                        <caption class="b3c-sr-only">Shared regional program links</caption>
                        <thead>
                            <tr>
                                <th scope="col">Sending LEA</th>
                                <th scope="col">Host District / Center</th>
                                <th scope="col">Program Kind</th>
                                <th scope="col">Program Name</th>
                                <th scope="col">Host Building Code</th>
                                <th scope="col">Status</th>
                                <th scope="col" class="b3c-table-wide__actions">Actions</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (RegionalProgramLinkView link : snapshot.programLinks())
                                !{
                                    String kindChipClass = switch (link.programKind()) {
                                        case CTE -> "b3c-chip--ok";
                                        case CENTER_BASED_SPED -> "b3c-chip--plan";
                                        case EARLY_MIDDLE_COLLEGE -> "b3c-chip--info";
                                        case VIRTUAL_CONSORTIUM -> "b3c-chip--warn";
                                        case ALTERNATIVE_ED -> "";
                                    };
                                }
                                <tr>
                                    <th scope="row">${link.sendingDistrictName()}</th>
                                    <td>${link.hostDistrictName()}</td>
                                    <td><span class="b3c-chip ${kindChipClass}">${link.programKind().displayLabel()}</span></td>
                                    <td>
                                        <div class="con-cell-stack">
                                            <span class="con-cell-primary">${link.programName()}</span>
                                            @if (link.notes() != null && !link.notes().isBlank())
                                                <span class="con-cell-meta">${link.notes()}</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td>
                                        @if (link.hostBuildingCode() != null && !link.hostBuildingCode().isBlank())
                                            <code class="con-code b3c-num">${link.hostBuildingCode()}</code>
                                        @else
                                            <span class="b3c-quiet">—</span>
                                        @endif
                                    </td>
                                    <td>
                                        @if (link.active())
                                            <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                                        @else
                                            <span class="b3c-chip">@template.layout.icon(name = "pause")Inactive</span>
                                        @endif
                                    </td>
                                    <td class="b3c-table-wide__actions">
                                        <form method="post" action="/consortium/programs/${link.id()}/toggle" class="con-inline-form">
                                            @template.layout.csrf()
                                            <input type="hidden" name="active" value="${!link.active() ? "true" : "false"}">
                                            @if (link.active())
                                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "link_off")Deactivate</button>
                                            @else
                                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "link")Activate</button>
                                            @endif
                                        </form>
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <section class="b3c-box" id="add-program-link" aria-labelledby="con-prog-create-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="con-prog-create-title">Add Shared Program Link</h2>
                <span class="b3c-box__meta">Connect a sending member district to a regional CTE or center-based host</span>
            </div>
            @if (snapshot.districts().size() < 2)
                <p class="b3c-box__empty">Register at least two hosted districts (a sending LEA and a host district or regional center) before creating a shared program link.</p>
            @else
                <form method="post" action="/consortium/programs" class="con-stack">
                    @template.layout.csrf()
                    <div class="con-form-grid con-form-grid--3">
                        <label class="con-field">
                            <span class="con-field__label">Sending District (LEA)</span>
                            <select class="con-select" name="sendingDistrictId" required>
                                @for (HostedDistrictView d : snapshot.districts())
                                    <option value="${d.id()}">${d.displayName()} (${d.slug()})</option>
                                @endfor
                            </select>
                        </label>
                        <label class="con-field">
                            <span class="con-field__label">Host District / Center</span>
                            <select class="con-select" name="hostDistrictId" required>
                                @for (HostedDistrictView d : snapshot.districts())
                                    <option value="${d.id()}">${d.displayName()} (${d.slug()})</option>
                                @endfor
                            </select>
                        </label>
                        <label class="con-field">
                            <span class="con-field__label">Program Kind</span>
                            <select class="con-select" name="programKind" required>
                                @for (ProgramKind kind : ProgramKind.values())
                                    <option value="${kind.dbValue()}">${kind.displayLabel()}</option>
                                @endfor
                            </select>
                        </label>
                        <label class="con-field">
                            <span class="con-field__label">Program Name</span>
                            <input class="con-input" type="text" name="programName" required maxlength="160" placeholder="e.g. Regional Career Technical Center">
                        </label>
                        <label class="con-field">
                            <span class="con-field__label">Host Building Code</span>
                            <input class="con-input" type="text" name="hostBuildingCode" maxlength="16" placeholder="e.g. 05410">
                            <span class="con-field__hint">Optional 5-digit state building code for shared-time reporting.</span>
                        </label>
                        <label class="con-field">
                            <span class="con-field__label">Coordination Notes</span>
                            <input class="con-input" type="text" name="notes" maxlength="400" placeholder="e.g. AM/PM bused CTE blocks and shared attendance feed">
                        </label>
                    </div>
                    <div class="con-form-actions">
                        <span class="con-field__hint">Shared program links remain active for regional scheduling, attendance sharing, and count-day coordination.</span>
                        <div class="con-form-actions__group">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add_link")Add Shared Program Link</button>
                        </div>
                    </div>
                </form>
            @endif
        </section>
    </div>
    `
)
