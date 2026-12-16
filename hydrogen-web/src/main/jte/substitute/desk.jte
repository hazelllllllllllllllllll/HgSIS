@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.substitute.SubstituteModels.DeskBoard
@import org.hydrogen.domain.substitute.SubstituteModels.DeskFormData
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long schoolId
@param String todayIso
@param DeskBoard board
@param Map<Long, Long> spotCheckSectionIds = java.util.Map.of()
@param DeskFormData form
@param Map<String, String> tiers
@param Map<String, String> spans
@param Map<String, String> vendors
@param boolean canAssign
@param boolean canIssuePass
@param boolean canGrantGradebook
@param boolean canImport = false
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Coverage Desk",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Substitutes",
    heading = "Coverage Desk",
    stepper = @`<span class="b3c-list-meta">Today's coverage, substitute Day Passes and roll-call review</span>`,
    pivots = @`
        @template.layout.pivot(label = "Today", href = "/substitutes?schoolId=" + schoolId, current = true)
        @template.layout.pivot(label = "Feedback", href = "/substitutes/feedback?schoolId=" + schoolId)
        @template.layout.pivot(label = "Payroll", href = "/substitutes/payroll?schoolId=" + schoolId)
        @if (canImport)@template.layout.pivot(label = "Import", href = "/substitutes/import?schoolId=" + schoolId)@endif
        @if (canImport)@template.layout.pivot(label = "Sync & Alerts", href = "/substitutes/webhooks?schoolId=" + schoolId)@endif
    `,
    extraCss = "/css/students.css,/css/substitute.css",
    main = @`
        <div class="sub-page">
            @if (notice != null && !notice.isBlank())
                <div class="sx-notice" role="status">${notice}</div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            @if (schools.size() > 1)
                <form method="get" action="/substitutes" class="b3c-filter">
                    <div class="app-field sub-filter-field">
                        <label class="app-field__label" for="sub-school">School</label>
                        <select class="app-field__select" id="sub-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == schoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">Show</button>
                </form>
            @endif

            <dl class="b3c-figures" aria-label="Coverage summary">
                <div>
                    <dt>Absent teachers</dt>
                    <dd class="b3c-num">${board.absentTeachers()}</dd>
                </div>
                <div class="${board.uncoveredSections() > 0 ? "sub-fig--danger" : "sub-fig--ok"}">
                    <dt>Uncovered sections</dt>
                    <dd class="b3c-num">${board.uncoveredSections()}</dd>
                </div>
                <div>
                    <dt>Sub roll-call done</dt>
                    <dd class="b3c-num">${board.rollCallsDone()}/${board.rollCallsTotal()}</dd>
                </div>
                <div class="${board.needsSpotCheck() > 0 ? "sub-fig--warn" : "sub-fig--ok"}">
                    <dt>Needs spot-check</dt>
                    <dd class="b3c-num">${board.needsSpotCheck()}</dd>
                </div>
            </dl>

            <section class="b3c-box b3c-box--flush" aria-labelledby="sub-board-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="sub-board-title">Today's coverage</h2>
                    <span class="b3c-box__meta b3c-num">${todayIso}</span>
                </div>
                @if (board.rows().isEmpty())
                    <p class="b3c-box__empty">No coverage is set up for today.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Coverage board">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Coverage assignments for today</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Absent teacher</th>
                                    <th scope="col">Coverage and sections</th>
                                    <th scope="col">Access</th>
                                    <th scope="col">Roll-call</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var r : board.rows())
                                    <tr>
                                        <td><strong data-pii-blur="true">${r.absentTeacherName()}</strong></td>
                                        <td>
                                            @if (r.unfilled())
                                                <span class="b3c-chip b3c-chip--alert">Not yet filled</span>
                                            @else
                                                <span data-pii-blur="true">${r.substituteName() == null ? "—" : r.substituteName()}</span>
                                                <span class="b3c-quiet"> · ${r.tierLabel()}</span>
                                            @endif
                                            <div class="b3c-quiet">${r.spanLabel()} · <span class="b3c-num">${r.startsOn()}@if (!r.startsOn().equals(r.endsOn())) to ${r.endsOn()}@endif</span></div>
                                            <div>${r.sectionSummary()}</div>
                                        </td>
                                        <td>
                                            @if (r.passId() != null)
                                                <span class="sub-code-hint">${r.passPrefix()}-••••</span>
                                                <span class="b3c-chip ${r.hasActivePass() ? "b3c-chip--ok" : "b3c-chip--alert"}">${r.passStatus()}</span>
                                                <div class="b3c-quiet b3c-num">${r.passExpires()}</div>
                                            @else
                                                <span class="b3c-quiet">—</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num">
                                            ${r.submittedCount()}/${r.sectionCount()}
                                            @if (r.needsSpotCheckCount() > 0)
                                                <div><span class="b3c-chip b3c-chip--warn">Sub Submitted · Spot-Check</span></div>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <div class="sub-row-actions">
                                                @if (canAssign && r.spotCheckSubmissionId() != null)
                                                    !{var reviewSectionId = spotCheckSectionIds != null ? spotCheckSectionIds.get(r.spotCheckSubmissionId()) : null;}
                                                    @if (reviewSectionId != null)
                                                        <a class="app-button app-button--standard" href="/attendance/sections/${reviewSectionId}?date=${todayIso}">Review roll</a>
                                                    @endif
                                                    <form method="post" action="/substitutes/submissions/${r.spotCheckSubmissionId()}/confirm" class="sub-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="schoolId" value="${schoolId}">
                                                        <button type="submit" class="app-button app-button--main">Confirm Sub Sheet</button>
                                                    </form>
                                                @endif
                                                @if (canIssuePass && r.passId() != null)
                                                    <form method="post" action="/substitutes/assignments/${r.assignmentId()}/reissue" class="sub-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="schoolId" value="${schoolId}">
                                                        <button type="submit" class="app-button app-button--standard">Re-issue Pass</button>
                                                    </form>
                                                    @if (r.hasActivePass())
                                                        <form method="post" action="/substitutes/passes/${r.passId()}/revoke" class="sub-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="schoolId" value="${schoolId}">
                                                            <button type="submit" class="app-button app-button--danger app-button--text">Revoke</button>
                                                        </form>
                                                    @endif
                                                @endif
                                                @if (canAssign)
                                                    <form method="post" action="/substitutes/assignments/${r.assignmentId()}/cancel" class="sub-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="schoolId" value="${schoolId}">
                                                        <button type="submit" class="app-button app-button--danger app-button--text">Cancel coverage</button>
                                                    </form>
                                                @endif
                                            </div>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (canAssign)
                <section class="b3c-box" aria-labelledby="sub-assign-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="sub-assign-title">Assign coverage</h2>
                    </div>
                    <form method="post" action="/substitutes/assignments" class="sub-assign-form">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${schoolId}">
                        <div class="sub-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="sub-absent">Absent teacher</label>
                                <select class="app-field__select" id="sub-absent" name="absentTeacherUserId" required>
                                    <option value="">Choose a teacher</option>
                                    @for (var t : form.teachers())
                                        <option value="${t.id()}">${t.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="sub-span">Scope</label>
                                <select class="app-field__select" id="sub-span" name="coverageSpan">
                                    @for (var sp : spans.entrySet())
                                        <option value="${sp.getKey()}">${sp.getValue()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="sub-starts">First day</label>
                                <input class="app-field__input b3c-num" id="sub-starts" type="date" name="startsOn" value="${todayIso}">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="sub-ends">Last day</label>
                                <input class="app-field__input b3c-num" id="sub-ends" type="date" name="endsOn" value="${todayIso}">
                            </div>
                            <div class="app-field sub-form-grid__full">
                                <label class="app-field__label" for="sub-tier">Who is covering</label>
                                <select class="app-field__select" id="sub-tier" name="coverageTier">
                                    @for (var tr : tiers.entrySet())
                                        @if (canIssuePass || !tr.getKey().equals("day_pass"))
                                            <option value="${tr.getKey()}">${tr.getValue()}</option>
                                        @endif
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field" data-sub-tier-group="day_pass">
                                <label class="app-field__label" for="sub-first">Walk-in or agency substitute: first name</label>
                                <input class="app-field__input" id="sub-first" type="text" name="substituteFirstName" maxlength="100" autocomplete="off">
                            </div>
                            <div class="app-field" data-sub-tier-group="day_pass">
                                <label class="app-field__label" for="sub-last">Last name</label>
                                <input class="app-field__input" id="sub-last" type="text" name="substituteLastName" maxlength="100" autocomplete="off">
                            </div>
                            <div class="app-field" data-sub-tier-group="day_pass">
                                <label class="app-field__label" for="sub-vendor">Agency</label>
                                <select class="app-field__select" id="sub-vendor" name="externalVendor">
                                    <option value="">None</option>
                                    @for (var v : vendors.entrySet())
                                        <option value="${v.getKey()}">${v.getValue()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field" data-sub-tier-group="day_pass">
                                <label class="app-field__label" for="sub-job">Agency job number</label>
                                <input class="app-field__input" id="sub-job" type="text" name="externalJobId" maxlength="80" autocomplete="off">
                            </div>
                            <div class="app-field" data-sub-tier-group="sub_account">
                                <label class="app-field__label" for="sub-account">Rostered substitute account</label>
                                <select class="app-field__select" id="sub-account" name="substituteUserId">
                                    <option value="">None</option>
                                    @for (var p : form.substituteAccounts())
                                        <option value="${p.id()}">${p.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field" data-sub-tier-group="internal_prep">
                                <label class="app-field__label" for="sub-internal">Teacher covering on prep</label>
                                <select class="app-field__select" id="sub-internal" name="internalTeacherUserId">
                                    <option value="">None</option>
                                    @for (var t : form.teachers())
                                        <option value="${t.id()}">${t.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            @if (canGrantGradebook)
                                <div class="sub-form-grid__full sub-check-group" data-sub-tier-group="sub_account internal_prep">
                                    <label class="app-check" for="sub-allow-gb">
                                        <input class="app-check__input" id="sub-allow-gb" type="checkbox" name="allowGradebook" value="true">
                                        <span>Allow gradebook access (rostered substitute or internal coverage only)</span>
                                    </label>
                                </div>
                            @endif
                            <div class="app-field sub-form-grid__full">
                                <label class="app-field__label" for="sub-notes">Desk notes</label>
                                <input class="app-field__input" id="sub-notes" type="text" name="deskNotes" maxlength="500" autocomplete="off">
                            </div>
                        </div>
                        <fieldset class="sub-sections">
                            <legend>Sections to cover (pick only the absent teacher's sections)</legend>
                            @if (form.sections().isEmpty())
                                <p class="b3c-quiet">No sections with teachers were found at this school.</p>
                            @else
                                <div class="sub-section-list">
                                    @for (var s : form.sections())
                                        <label class="app-check" data-teacher-id="${s.teacherUserId()}">
                                            <input class="app-check__input" type="checkbox" name="sectionIds" value="${s.sectionId()}">
                                            <span><span data-pii-blur="true">${s.teacherName()}</span> · ${s.label()}</span>
                                        </label>
                                    @endfor
                                </div>
                            @endif
                        </fieldset>
                        <div class="sub-assign-actions">
                            <button type="submit" class="app-button app-button--main">Save coverage</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
        <script src="/js/substitute_desk.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
