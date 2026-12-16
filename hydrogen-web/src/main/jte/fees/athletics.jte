@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.fees.FeeAccessService.DeskAccess
@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeeModels.*
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess desk
@param List<SchoolOption> schools
@param Long selectedSchoolId
@param String activePivot
@param String notice
@param String error
@param List<AthleticSeason> seasons
@param List<AthleticProgram> programs
@param List<CatalogItem> athleticCatalog
@param DistrictSettings settings
@template.layout.b3c_shell(
    pageTitle = "Athletics",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Athletics",
    stepper = @`<span class="b3c-list-meta">Pay-to-participate rosters and family caps · <b>${schoolName}</b></span>`,
    pivots = @`@template.fees.pivots(desk = desk, activePivot = activePivot)`,
    extraCss = "/css/fees.css",
    main = @`
        <div class="fee-page">
            @if (notice != null && !notice.isBlank())
                <div class="fee-banner fee-banner--ok" role="status"><p class="fee-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="fee-banner fee-banner--danger" role="alert"><p class="fee-banner__title">${error}</p></div>
            @endif

            <div class="b3c-cols">
                <section class="b3c-box b3c-box--flush">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Athletic programs</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${programs.size()}</span> program(s)</span>
                    </div>
                    @if (programs.isEmpty())
                        <p class="b3c-box__empty">No athletic programs configured for the current school year.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Athletic programs">
                            <table class="b3c-table-wide fee-stack">
                                <caption class="b3c-sr-only">Athletic programs</caption>
                                <thead>
                                <tr>
                                    <th scope="col">Program</th>
                                    <th scope="col">Season</th>
                                    <th scope="col">School</th>
                                    <th scope="col">On roster</th>
                                    <th scope="col">Cleared</th>
                                    <th scope="col">Pending</th>
                                    <th scope="col">Actions</th>
                                </tr>
                                </thead>
                                <tbody>
                                @for (var p : programs)
                                    <tr>
                                        <td data-label="Program">${p.levelCode()} ${p.sportName()}</td>
                                        <td data-label="Season">${p.seasonDisplayName()}</td>
                                        <td data-label="School">${p.schoolName()}</td>
                                        <td data-label="On roster" class="b3c-table-wide__num b3c-num">${p.activeRosterCount()}</td>
                                        <td data-label="Cleared" class="b3c-table-wide__num b3c-num">${p.clearedCount()}</td>
                                        <td data-label="Pending" class="b3c-table-wide__num b3c-num">${p.pendingCount()}</td>
                                        <td data-label="Actions" class="b3c-table-wide__actions">
                                            <a class="app-button app-button--text" href="/fees/athletics/programs/${p.id()}">Clearance roster</a>
                                            @if (desk.canManageAthletics())
                                                <a class="app-button app-button--text" href="/fees/athletics/programs/${p.id()}/manage">Manage</a>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

                <div class="fee-page">
                    <section class="b3c-box">
                        <div class="b3c-box__head"><h2 class="b3c-box__title">Family caps</h2></div>
                        <dl class="fee-list">
                            <div><dt>Per student per year</dt><dd class="b3c-num">${settings.studentAthleticAnnualCap() != null ? FeeModels.formatUsd(settings.studentAthleticAnnualCap()) : "No cap"}</dd></div>
                            <div><dt>Per household per season</dt><dd class="b3c-num">${settings.householdAthleticSeasonCap() != null ? FeeModels.formatUsd(settings.householdAthleticSeasonCap()) : "No cap"}</dd></div>
                            <div><dt>Per household per year</dt><dd class="b3c-num">${settings.householdAthleticAnnualCap() != null ? FeeModels.formatUsd(settings.householdAthleticAnnualCap()) : "No cap"}</dd></div>
                        </dl>
                    </section>

                    @if (desk.canManageAthletics())
                        <section class="b3c-box">
                            <div class="b3c-box__head"><h2 class="b3c-box__title">Add season</h2></div>
                            <form method="post" action="/fees/athletics/seasons">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="sn-code">Season</label>
                                    <select class="app-field__select" id="sn-code" name="seasonCode" required>
                                        <option value="fall">Fall</option>
                                        <option value="winter">Winter</option>
                                        <option value="spring">Spring</option>
                                        <option value="year_round">Year round</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="sn-name">Display name</label>
                                    <input class="app-field__input" id="sn-name" name="displayName" required placeholder="Fall 2026">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="sn-start">Starts on</label>
                                    <input class="app-field__input b3c-num" id="sn-start" name="startsOn" type="date" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="sn-end">Ends on</label>
                                    <input class="app-field__input b3c-num" id="sn-end" name="endsOn" type="date" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="sn-cap">Household season cap override (optional)</label>
                                    <input class="app-field__input b3c-num" id="sn-cap" name="householdSeasonCapOverride" inputmode="decimal">
                                </div>
                                <div class="fee-form-actions">
                                    <button type="submit" class="app-button app-button--standard">Save season</button>
                                </div>
                            </form>
                        </section>

                        @if (!seasons.isEmpty() && !athleticCatalog.isEmpty() && !schools.isEmpty())
                            <section class="b3c-box">
                                <div class="b3c-box__head"><h2 class="b3c-box__title">Add program</h2></div>
                                <form method="post" action="/fees/athletics/programs">
                                    @template.layout.csrf()
                                    <div class="app-field">
                                        <label class="app-field__label" for="pr-season">Season</label>
                                        <select class="app-field__select" id="pr-season" name="seasonId" required>
                                            @for (var sn : seasons)
                                                <option value="${sn.id()}">${sn.displayName()}</option>
                                            @endfor
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="pr-school">School</label>
                                        <select class="app-field__select" id="pr-school" name="schoolId" required>
                                            @for (var sc : schools)
                                                <option value="${sc.id()}">${sc.name()}</option>
                                            @endfor
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="pr-sport">Sport name</label>
                                        <input class="app-field__input" id="pr-sport" name="sportName" required placeholder="Girls soccer">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="pr-level">Level</label>
                                        <select class="app-field__select" id="pr-level" name="levelCode" required>
                                            <option value="varsity">Varsity</option>
                                            <option value="jv">JV</option>
                                            <option value="freshman">Freshman</option>
                                            <option value="middle_school">Middle school</option>
                                            <option value="club">Club</option>
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="pr-cat">Fee catalog item</label>
                                        <select class="app-field__select" id="pr-cat" name="feeCatalogId" required>
                                            @for (var c : athleticCatalog)
                                                <option value="${c.id()}">${c.title()} (${FeeModels.formatUsd(c.defaultAmount())})</option>
                                            @endfor
                                        </select>
                                    </div>
                                    <div class="fee-form-actions">
                                        <button type="submit" class="app-button app-button--main">Create program</button>
                                    </div>
                                </form>
                            </section>
                        @endif
                    @endif
                </div>
            </div>
        </div>
    `
)
