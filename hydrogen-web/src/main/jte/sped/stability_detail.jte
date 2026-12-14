@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.DecryptedStabilityCase
@import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StabilityCaseSummary
@import org.hydrogen.domain.sped.StabilityAccessService.StabilityAccessDecision
@import org.hydrogen.web.sped.SpedWeb
@import org.hydrogen.web.sped.SpedWeb.SchoolOption
@import org.hydrogen.web.sped.SpedWeb.StaffOption
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param DecryptedStabilityCase detail
@param StabilityAccessDecision decision
@param List<SchoolOption> schools = List.of()
@param List<StaffOption> grantableStaff = List.of()
@param String today = ""
@param String defaultGrantExpiry = ""
@param String notice = null
@param boolean canViewCaseload = false
@param boolean canViewCompliance = false
@param boolean canViewReferrals = false
@param boolean canViewMdr = false
@param boolean canViewServices = false
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
@param boolean canViewEl = false
@param boolean canViewPrograms = false
@param boolean canViewStability = true
!{StabilityCaseSummary summary = detail.summary();}
<%-- Tier-3B Sealed Liaison Case Detail (click-to-decrypt). Intentionally omits student record tabs for strict liaison isolation. --%>
@template.layout.b3c_shell(
    pageTitle = "Stability Liaison · Sealed Case",
    districtName = districtName,
    schoolName = "Tier-3B Liaison Compartment",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Stability Liaison",
    heading = "Sealed stability case",
    stepper = @`<a class="b3c-step" href="/special-programs/stability">‹ Stability Liaison Console</a>`,
    pivots = @`
        @template.sped.pivots(
            current = "stability",
            canViewCaseload = canViewCaseload,
            canViewCompliance = canViewCompliance,
            canViewReferrals = canViewReferrals,
            canViewMdr = canViewMdr,
            canViewServices = canViewServices,
            canViewProgress = canViewProgress,
            canViewMedicaid = canViewMedicaid,
            canViewEl = canViewEl,
            canViewPrograms = canViewPrograms,
            canViewStability = canViewStability
        )
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/sped.css">
        <div class="tier-page">
            @if (notice != null && !notice.isBlank())
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <div class="tier-grid tier-grid--solo">
                <section class="tier tier--3" aria-labelledby="tier-3b-title">
                    <div class="tier__head">
                        <p class="tier__kicker">@template.layout.icon(name = "lock")Tier-3B Sealed Liaison Compartment · Logged Access · AES-256-GCM Encrypted</p>
                        <h2 class="tier__title" id="tier-3b-title">${summary.programLabel()} · Case <span class="b3c-num">#${summary.id()}</span></h2>
                        <p class="tier__who"><b>Seen by:</b> designated ${summary.programLabel()} liaison and explicit time-limited case grantees only. Distinct from Tier-3A clinical notes and excluded from SpEd, grades, transcripts, and Ask AI. This decryption was logged.</p>
                        @if (decision.viaExplicitGrant())
                            <p class="tier__who"><b>Access mode:</b> read-only explicit time-limited grant.</p>
                        @endif
                    </div>

                    <div class="tier__body">
                        <dl class="sped-dl">
                            <div>
                                <dt>Student</dt>
                                <dd>
                                    <span data-pii-blur>${summary.studentDisplayName()}</span>
                                    <span class="sped-subline">SIS <span class="b3c-num" data-pii-blur>${summary.studentSisId()}</span> · Grade <span class="b3c-num">${summary.gradeLevel() != null ? summary.gradeLevel() : "—"}</span></span>
                                </dd>
                            </div>
                            <div>
                                <dt>Program &amp; status</dt>
                                <dd>
                                    ${summary.programLabel()} · ${summary.isActive() ? "Active" : "Ended"}
                                    <span class="sped-subline b3c-num">Identified ${summary.identifiedOn() != null ? summary.identifiedOn().toString() : "—"}${summary.exitedOn() != null ? " · Ended " + summary.exitedOn().toString() : ""}</span>
                                </dd>
                            </div>
                            <div>
                                <dt>Nighttime residence</dt>
                                <dd data-pii-blur>${summary.nighttimeResidenceLabel() != null && !summary.nighttimeResidenceLabel().isBlank() ? summary.nighttimeResidenceLabel() : "Not recorded"}</dd>
                            </div>
                            <div>
                                <dt>Unaccompanied youth</dt>
                                <dd>${summary.unaccompaniedYouth() ? "Yes" : "No"}</dd>
                            </div>
                            <div>
                                <dt>School of origin</dt>
                                <dd>${summary.schoolOfOriginName()}</dd>
                            </div>
                            <div>
                                <dt>Best-interest determination</dt>
                                <dd class="b3c-num">${summary.bestInterestDeterminedOn() != null ? summary.bestInterestDeterminedOn().toString() : "Pending"}</dd>
                            </div>
                            <div>
                                <dt>Assigned liaison</dt>
                                <dd>${summary.liaisonDisplayName() != null ? summary.liaisonDisplayName() : "—"} <span class="sped-subline">${summary.schoolYearName()}</span></dd>
                            </div>
                        </dl>

                        <section class="b3c-box" aria-labelledby="decrypted-narrative-title">
                            <div class="b3c-box__head">
                                <h3 class="b3c-box__title" id="decrypted-narrative-title">Decrypted liaison narrative</h3>
                                <span class="b3c-box__meta b3c-num">${summary.hasEncryptedNotes() ? "AES-256-GCM · KEK " + (summary.kekVersion() != null ? summary.kekVersion() : "v1") : "No narrative stored"}</span>
                            </div>
                            @if (detail.decryptedNotes() != null && !detail.decryptedNotes().isBlank())
                                <p data-pii-blur>${detail.decryptedNotes()}</p>
                            @else
                                <p class="tier-empty">No encrypted narrative has been recorded on this case.</p>
                            @endif
                        </section>

                        <section class="b3c-box" aria-labelledby="coordination-indicators-title">
                            <div class="b3c-box__head">
                                <h3 class="b3c-box__title" id="coordination-indicators-title">Coordination indicators (zero-stigma operational handoffs)</h3>
                            </div>
                            <ul class="sped-checklist">
                                <li>
                                    <span>Confidential transportation arrangement</span>
                                    @if (summary.linkedTransportArrangementId() != null)
                                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "route")Linked arrangement #<span class="b3c-num">${summary.linkedTransportArrangementId().toString()}</span></span>
                                    @else
                                        <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")Not yet linked</span>
                                    @endif
                                </li>
                                <li>
                                    <span>USDA categorical free meal eligibility (neutral direct certification — zero POS disclosure)</span>
                                    @if (summary.isActive())
                                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "shopping_bag")Categorically eligible</span>
                                    @else
                                        <span class="b3c-chip">Case ended</span>
                                    @endif
                                </li>
                                <li>
                                    <span>${"foster_care".equalsIgnoreCase(summary.programType()) ? "Child welfare agency & school-of-origin best-interest review" : "McKinney-Vento immediate enrollment & school-of-origin review"}</span>
                                    @if (summary.bestInterestDeterminedOn() != null)
                                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "verified")Completed <span class="b3c-num">${summary.bestInterestDeterminedOn().toString()}</span></span>
                                    @else
                                        <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")Pending determination</span>
                                    @endif
                                </li>
                            </ul>
                        </section>
                    </div>

                    <div class="tier__foot">
                        <span>AES-256-GCM envelope · AAD bound to district, case <span class="b3c-num">#${summary.id()}</span>, and student · SHA-256-only audit digest</span>
                    </div>
                </section>
            </div>

            @if (decision.canManageCase())
                <section class="b3c-box" aria-labelledby="stab-update-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="stab-update-title">Update sealed stability case</h2>
                        <span class="b3c-box__meta">Re-encrypts narrative in JVM memory before save</span>
                    </div>
                    <form method="post" action="/students/${summary.studentId()}/special-programs/stability/${summary.id()}">
                        @template.layout.csrf()
                        <input type="hidden" name="unaccompaniedYouthPresent" value="1">
                        <div class="sped-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="upd-status">Case status</label>
                                <select id="upd-status" class="app-field__select" name="status" required>
                                    <option value="active" selected="${summary.isActive()}">Active</option>
                                    <option value="ended" selected="${!summary.isActive()}">Ended</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="upd-exited-on">Ended date</label>
                                <input id="upd-exited-on" class="app-field__input b3c-num" type="date" name="exitedOn" value="${summary.exitedOn() != null ? summary.exitedOn().toString() : ""}">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="upd-residence">Nighttime residence</label>
                                !{String curRes = summary.nighttimeResidenceCode() != null ? summary.nighttimeResidenceCode() : "";}
                                <select id="upd-residence" class="app-field__select" name="nighttimeResidenceCode">
                                    <option value="" selected="${curRes.isBlank()}">Not recorded</option>
                                    <option value="doubled_up" selected="${"doubled_up".equalsIgnoreCase(curRes)}">Doubled-Up Housing</option>
                                    <option value="shelter_transitional" selected="${"shelter_transitional".equalsIgnoreCase(curRes)}">Shelter / Transitional Housing</option>
                                    <option value="hotel_motel" selected="${"hotel_motel".equalsIgnoreCase(curRes)}">Hotel / Motel</option>
                                    <option value="unsheltered" selected="${"unsheltered".equalsIgnoreCase(curRes)}">Unsheltered</option>
                                    <option value="foster_home" selected="${"foster_home".equalsIgnoreCase(curRes)}">Foster Home</option>
                                    <option value="group_home" selected="${"group_home".equalsIgnoreCase(curRes)}">Group Home</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="upd-origin-school">School of origin</label>
                                <select id="upd-origin-school" class="app-field__select" name="schoolOfOriginId">
                                    @for (var sch : schools)
                                        <option value="${sch.id()}" selected="${sch.id() == summary.schoolOfOriginId()}">${sch.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="upd-best-interest">Best-interest determination date</label>
                                <input id="upd-best-interest" class="app-field__input b3c-num" type="date" name="bestInterestDeterminedOn" value="${summary.bestInterestDeterminedOn() != null ? summary.bestInterestDeterminedOn().toString() : ""}">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="upd-transport-id">Linked confidential transport arrangement ID</label>
                                <input id="upd-transport-id" class="app-field__input b3c-num" type="number" min="1" step="1" name="linkedTransportArrangementId" value="${summary.linkedTransportArrangementId() != null ? summary.linkedTransportArrangementId().toString() : ""}">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="upd-liaison-user">Assigned liaison</label>
                                <select id="upd-liaison-user" class="app-field__select" name="liaisonUserId">
                                    @for (var staff : grantableStaff)
                                        <option value="${staff.id()}" selected="${staff.id() == summary.liaisonUserId()}">${staff.displayName()}</option>
                                    @endfor
                                </select>
                            </div>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="unaccompaniedYouth" value="true" checked="${summary.unaccompaniedYouth()}">
                                <span>Unaccompanied youth</span>
                            </label>
                            <div class="app-field sped-form-grid__full">
                                <label class="app-field__label" for="upd-notes">Confidential liaison narrative (encrypted at rest)</label>
                                <textarea id="upd-notes" class="app-field__input app-field__input--multiline" name="notesPlaintext" rows="4" data-pii-blur>${detail.decryptedNotes() != null ? detail.decryptedNotes() : ""}</textarea>
                            </div>
                        </div>
                        <div class="sped-actions-row">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "lock")Re-encrypt &amp; save changes</button>
                        </div>
                    </form>
                </section>

                @if (summary.isActive())
                    <section class="b3c-box" aria-labelledby="stab-close-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="stab-close-title">End stability case</h2>
                            <span class="b3c-box__meta">Preserves encrypted audit history intact</span>
                        </div>
                        <form method="post" action="/students/${summary.studentId()}/special-programs/stability/${summary.id()}/close">
                            @template.layout.csrf()
                            <div class="sped-form-grid">
                                <div class="app-field">
                                    <label class="app-field__label" for="close-exited-on">Case end date</label>
                                    <input id="close-exited-on" class="app-field__input b3c-num" type="date" name="exitedOn" value="${today}" required>
                                </div>
                            </div>
                            <div class="sped-actions-row">
                                <button type="submit" class="app-button app-button--danger">@template.layout.icon(name = "block")End stability case</button>
                            </div>
                        </form>
                    </section>
                @endif
            @endif

            @if (decision.canManageGrants())
                <section class="b3c-box b3c-box--flush" aria-labelledby="stab-grants-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="stab-grants-title">Explicit time-limited case access grants</h2>
                        <span class="b3c-box__meta b3c-num">${detail.accessGrants().size()} grant(s)</span>
                    </div>
                    @if (detail.accessGrants().isEmpty())
                        <p class="b3c-box__empty">No explicit case access grants have been issued for this sealed case.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="stab-grants-title">
                            <table class="b3c-table-wide sped-stack">
                                <caption class="b3c-sr-only">Explicit Tier-3B time-limited access grants for this stability case</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Staff member</th>
                                        <th scope="col">Granted by</th>
                                        <th scope="col">Granted at</th>
                                        <th scope="col">Expires at</th>
                                        <th scope="col">Status</th>
                                        <th scope="col">Action</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var g : detail.accessGrants())
                                        <tr>
                                            <td class="admin-list__name" data-label="Staff member">
                                                <span data-pii-blur>${g.userDisplayName()}</span>
                                                <span class="sped-subline" data-pii-blur>${g.userEmail()}</span>
                                            </td>
                                            <td data-label="Granted by">${g.grantedByDisplayName() != null ? g.grantedByDisplayName() : "—"}</td>
                                            <td class="b3c-num" data-label="Granted at">${SpedWeb.formatUtcTimestamp(g.grantedAt())}</td>
                                            <td class="b3c-num" data-label="Expires at">${g.expiresAt() != null ? SpedWeb.formatUtcTimestamp(g.expiresAt()) : "No expiration"}</td>
                                            <td data-label="Status">
                                                @if (g.active())
                                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                                                @elseif (g.revokedAt() != null)
                                                    <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "block")Revoked</span>
                                                @else
                                                    <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")Expired</span>
                                                @endif
                                            </td>
                                            <td class="b3c-table-wide__actions" data-label="Action">
                                                @if (g.active())
                                                    <form method="post" action="/students/${summary.studentId()}/special-programs/stability/${summary.id()}/grants/${g.id()}/revoke" class="sped-inline-form">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--danger">@template.layout.icon(name = "person_remove")Revoke</button>
                                                    </form>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

                <section class="b3c-box" aria-labelledby="stab-grant-form-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="stab-grant-form-title">Grant temporary read access</h2>
                        <span class="b3c-box__meta">Single-case read-only share; revocable immediately</span>
                    </div>
                    <form method="post" action="/students/${summary.studentId()}/special-programs/stability/${summary.id()}/grants">
                        @template.layout.csrf()
                        <div class="sped-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="grant-target-user">Staff member</label>
                                <select id="grant-target-user" class="app-field__select" name="targetUserId" required>
                                    <option value="">Select staff member</option>
                                    @for (var staff : grantableStaff)
                                        <option value="${staff.id()}">${staff.displayName()} (${staff.email()})</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="grant-expires-at">Expiration (UTC date/time)</label>
                                <input id="grant-expires-at" class="app-field__input b3c-num" type="datetime-local" name="expiresAt" value="${defaultGrantExpiry}" required>
                            </div>
                        </div>
                        <div class="sped-actions-row">
                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "person_add")Grant temporary read access</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
