@import java.util.Map
@import org.hydrogen.domain.lottery.LotteryModels
@import org.hydrogen.domain.lottery.LotteryModels.LotteryApplicationRow
@import org.hydrogen.domain.lottery.LotteryModels.LotteryCycleDetail
@import org.hydrogen.web.lottery.LotteryAdminController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param LotteryCycleDetail detail
@param Map<Long, LotteryApplicationRow> applicationsById
@param boolean canManage
@param String escrowedSeedHex
@param String notice
@param String error
!{var cycle = detail.cycle();
  var chain = detail.chainVerification();
  var cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();}
@template.layout.b3c_shell(
    pageTitle = "Lottery Cycle " + cycle.cycleCode(),
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Admissions Lottery",
    stepper = @`<span class="lot-badge lot-badge--${cycle.status()}">${LotteryAdminController.cycleStatusLabel(cycle.status())}</span>`,
    heading = "Cycle " + cycle.cycleCode() + " · " + cycle.title(),
    pivots = @`
        @template.layout.pivot(label = "All cycles", href = "/admissions/lottery", current = false)
        @template.layout.pivot(label = "Cycle " + cycle.cycleCode(), href = "/admissions/lottery/cycles/" + cycle.id(), current = true)
        @template.layout.pivot(label = "Cryptographic Audit", href = "/admissions/lottery/cycles/" + cycle.id() + "/audit", current = false)
    `,
    headerActions = @`
        <a class="app-button app-button--standard" href="/admissions/lottery/cycles/${cycle.id()}/transcript.json">@template.layout.icon(name = "download")Download Transcript JSON</a>
    `,
    extraCss = "/css/lottery.css",
    main = @`
        <div class="lot-live-region" data-lottery-live aria-live="polite" aria-atomic="true"></div>

        @if(notice != null && !notice.isBlank())
            <div class="lot-banner lot-banner--ok" role="status">
                @template.layout.icon(name = "check_circle")
                <div class="lot-banner__body"><p class="lot-banner__text">${notice}</p></div>
            </div>
        @endif
        @if(error != null && !error.isBlank())
            <div class="lot-banner lot-banner--danger" role="alert">
                @template.layout.icon(name = "error")
                <div class="lot-banner__body"><p class="lot-banner__text">${error}</p></div>
            </div>
        @endif

        @if(escrowedSeedHex != null && !escrowedSeedHex.isBlank())
            <section class="lot-escrow-panel" role="region" aria-labelledby="lot-escrow-heading">
                <h2 class="lot-escrow-panel__title" id="lot-escrow-heading">One-Time Escrowed Secret Seed — Save Before Leaving</h2>
                <p class="lot-escrow-panel__warn">
                    This 256-bit secret seed is shown once and is not stored in the database until the draw runs.
                    Record it securely and paste it into Step 2 below to execute the verifiable deterministic draw.
                </p>
                <div class="lot-escrow-panel__seed-row">
                    <code id="lot-escrowed-seed" class="lot-code">${escrowedSeedHex}</code>
                    <button type="button" class="app-button app-button--standard" data-lottery-copy="lot-escrowed-seed" data-lottery-copy-label="Escrowed secret seed">Copy</button>
                </div>
            </section>
        @endif

        <div class="lot-kpi-row" aria-label="Cycle seat capacity and applicant counts">
            <div class="lot-kpi">
                <div class="lot-kpi__label">Seat Capacity</div>
                <div class="lot-kpi__value b3c-num">${cycle.seatCapacity()}</div>
                <div class="lot-kpi__sub">${cycle.seatsRemaining()} seat(s) remaining</div>
            </div>
            <div class="lot-kpi lot-kpi--indigo">
                <div class="lot-kpi__label">Applications</div>
                <div class="lot-kpi__value b3c-num">${cycle.totalApplications()}</div>
                <div class="lot-kpi__sub">Grade ${cycle.gradeLevel()} · ${cycle.schoolYearName()}</div>
            </div>
            <div class="lot-kpi lot-kpi--ok">
                <div class="lot-kpi__label">Offered / Accepted</div>
                <div class="lot-kpi__value b3c-num">${cycle.offeredCount()} / ${cycle.acceptedCount() + cycle.enrolledCount()}</div>
                <div class="lot-kpi__sub">${cycle.seatsFilled()} active seat(s) occupied</div>
            </div>
            <div class="lot-kpi lot-kpi--warn">
                <div class="lot-kpi__label">Waitlisted</div>
                <div class="lot-kpi__value b3c-num">${cycle.waitlistedCount()}</div>
                <div class="lot-kpi__sub">Offer deadline: ${cycle.offerExpiryHours()}h</div>
            </div>
        </div>

        <div class="lot-grid-2">
            <section class="b3c-box" aria-labelledby="lot-summary-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="lot-summary-heading">Cycle Summary &amp; Lifecycle</h2>
                    <span class="lot-badge lot-badge--${cycle.status()}">${LotteryAdminController.cycleStatusLabel(cycle.status())}</span>
                </div>
                <div class="b3c-box__body">
                    <dl class="lot-dl">
                        <dt>Cycle Code</dt><dd><code class="lot-code">${cycle.cycleCode()}</code></dd>
                        <dt>School &amp; Year</dt><dd>${cycle.schoolName()} (${cycle.schoolYearName()})</dd>
                        <dt>Grade Level</dt><dd class="b3c-num">${cycle.gradeLevel()}</dd>
                        <dt>Intake Period</dt><dd class="b3c-num">${LotteryAdminController.formatInstant(cycle.opensAt())} to ${LotteryAdminController.formatInstant(cycle.closesAt())}</dd>
                        <dt>Offer Response Limit</dt><dd class="b3c-num">${cycle.offerExpiryHours()} hours</dd>
                        <dt>Audit Hash Chain</dt>
                        <dd>
                            <span class="lot-badge ${chain.valid() ? "lot-badge--valid" : "lot-badge--invalid"}">${chain.valid() ? "Verified Intact" : "Chain Mismatch"}</span>
                            <span class="b3c-num">(${chain.entryCount()} entries)</span>
                        </dd>
                    </dl>
                    @if(canManage)
                        <div class="lot-actions-row">
                            @if(LotteryModels.CYCLE_DRAFT.equals(cycle.status()))
                                <form method="post" action="/admissions/lottery/cycles/${cycle.id()}/open">
                                    @template.layout.csrf()
                                    <button type="submit" class="app-button app-button--main">Open Cycle for Intake</button>
                                </form>
                            @endif
                            @if(!LotteryModels.CYCLE_CLOSED.equals(cycle.status()))
                                <form method="post" action="/admissions/lottery/cycles/${cycle.id()}/close">
                                    @template.layout.csrf()
                                    <button type="submit" class="app-button app-button--standard">Close Cycle</button>
                                </form>
                            @endif
                        </div>
                    @endif
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="lot-crypto-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="lot-crypto-heading">Two-Step Cryptographic Draw</h2>
                    <span class="b3c-box__meta">SHA-256 Commit-Reveal</span>
                </div>
                <div class="b3c-box__body">
                    <div class="lot-crypto-step">
                        <h3 class="lot-crypto-step__title">Step 1 · Commit Draw Seed</h3>
                        @if(cycle.hasCommitment())
                            <p class="lot-crypto-step__desc">Committed at <span class="b3c-num">${LotteryAdminController.formatInstant(cycle.committedAt())}</span>:</p>
                            <code id="lot-commit-sha" class="lot-code lot-code--block">${cycle.seedCommitmentSha256()}</code>
                        @elseif(canManage && LotteryModels.CYCLE_OPEN.equals(cycle.status()))
                            <p class="lot-crypto-step__desc">
                                Lock applicant intake and publish <code class="lot-code">SHA-256(seed)</code> before drawing.
                                Leave the optional field blank to generate a fresh 256-bit random seed automatically.
                            </p>
                            <form method="post" action="/admissions/lottery/cycles/${cycle.id()}/commit-seed" class="lot-form-grid">
                                @template.layout.csrf()
                                <div class="lot-field lot-field--full">
                                    <label for="lot-supplied-seed">Optional Custom 64-Hex Seed (leave blank for SecureRandom)</label>
                                    <input id="lot-supplied-seed" name="suppliedSeedHex" type="text" maxlength="64" autocomplete="off" placeholder="Auto-generated if left blank">
                                </div>
                                <div class="lot-field lot-field--full">
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "lock")Commit Draw Seed</button>
                                </div>
                            </form>
                        @else
                            <p class="lot-crypto-step__desc">Open the cycle before committing a cryptographic draw seed.</p>
                        @endif
                    </div>

                    <div class="lot-crypto-step">
                        <h3 class="lot-crypto-step__title">Step 2 · Reveal Seed &amp; Execute Deterministic Draw</h3>
                        @if(cycle.revealedSeedHex() != null)
                            <p class="lot-crypto-step__desc">Draw executed at <span class="b3c-num">${LotteryAdminController.formatInstant(cycle.drawnAt())}</span>. Revealed seed:</p>
                            <code id="lot-revealed-seed" class="lot-code lot-code--block">${cycle.revealedSeedHex()}</code>
                        @elseif(canManage && LotteryModels.CYCLE_COMMITTED.equals(cycle.status()))
                            <p class="lot-crypto-step__desc">
                                Enter the escrowed 64-character hex seed matching the committed SHA-256 hash above.
                                The engine verifies <code class="lot-code">SHA-256(seed)</code> fail-closed before ranking applicants and issuing initial offers.
                            </p>
                            <form method="post" action="/admissions/lottery/cycles/${cycle.id()}/execute-draw" class="lot-form-grid">
                                @template.layout.csrf()
                                <div class="lot-field lot-field--full">
                                    <label for="lot-reveal-seed">Escrowed Secret Seed (64 hex chars)</label>
                                    <input id="lot-reveal-seed" name="revealedSeedHex" type="text" required minlength="64" maxlength="64" autocomplete="off" value="${escrowedSeedHex != null ? escrowedSeedHex : ""}" data-lottery-seed-input data-lottery-seed-meter="lot-seed-meter">
                                    <p id="lot-seed-meter" class="lot-seed-meter">Enter the 64-character hexadecimal seed escrowed at commitment.</p>
                                </div>
                                <div class="lot-field lot-field--full">
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "verified")Execute Deterministic Draw</button>
                                </div>
                            </form>
                        @else
                            <p class="lot-crypto-step__desc">Complete Step 1 seed commitment before executing the deterministic draw.</p>
                        @endif
                    </div>
                </div>
            </section>
        </div>

        @if(canManage && LotteryModels.CYCLE_OPEN.equals(cycle.status()))
            <section class="b3c-box lot-section-gap" aria-labelledby="lot-intake-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="lot-intake-heading">Submit Lottery Application</h2>
                    <span class="b3c-box__meta">Assigns opaque public lookup code (LOT-XXXX-XXXX)</span>
                </div>
                <div class="b3c-box__body">
                    <form method="post" action="/admissions/lottery/cycles/${cycle.id()}/applications" class="lot-form-grid lot-form-grid--3">
                        @template.layout.csrf()
                        <div class="lot-field">
                            <label for="app-first">Applicant First Name</label>
                            <input id="app-first" name="applicantFirstName" type="text" required maxlength="100" data-pii-blur="true">
                        </div>
                        <div class="lot-field">
                            <label for="app-last">Applicant Last Name</label>
                            <input id="app-last" name="applicantLastName" type="text" required maxlength="100" data-pii-blur="true">
                        </div>
                        <div class="lot-field">
                            <label for="app-dob">Applicant Birth Date</label>
                            <input id="app-dob" name="applicantBirthDate" type="date" required data-pii-blur="true">
                        </div>
                        <div class="lot-field">
                            <label for="app-guardian">Parent / Guardian Full Name</label>
                            <input id="app-guardian" name="guardianName" type="text" required maxlength="160" data-pii-blur="true">
                        </div>
                        <div class="lot-field">
                            <label for="app-email">Guardian Email (optional)</label>
                            <input id="app-email" name="guardianEmail" type="email" maxlength="320" data-pii-blur="true">
                        </div>
                        <div class="lot-field">
                            <label for="app-phone">Guardian Phone (optional)</label>
                            <input id="app-phone" name="guardianPhone" type="tel" maxlength="30" data-pii-blur="true">
                        </div>
                        <div class="lot-field">
                            <label for="app-tier">Declared Statutory Priority Tier</label>
                            <select id="app-tier" name="priorityTier" required>
                                <option value="4">Tier 4 — General</option>
                                <option value="1">Tier 1 — Sibling</option>
                                <option value="2">Tier 2 — Staff Child</option>
                                <option value="3">Tier 3 — Boundary Resident</option>
                            </select>
                            <p class="lot-field__hint">Priority tiers 1–3 require staff proof verification before taking effect.</p>
                        </div>
                        <div class="lot-field lot-field--full">
                            <div class="lot-actions-row">
                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Record Application</button>
                            </div>
                        </div>
                    </form>
                </div>
            </section>
        @endif

        <section class="b3c-box b3c-box--flush lot-section-gap" aria-labelledby="lot-apps-heading">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="lot-apps-heading">Applications &amp; Priority Verification (<span class="b3c-num">${detail.applications().size()}</span>)</h2>
                <span class="b3c-box__meta">Ranked by verified priority tier, then SHA-256 draw hash</span>
            </div>
            @if(detail.applications().isEmpty())
                <div class="b3c-box__body">
                    <p class="b3c-note">No applications recorded in this cycle yet.</p>
                </div>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Lottery applications, priority proof verification, rankings, and Pre-Enrollment handoff</caption>
                        <thead>
                            <tr>
                                <th scope="col">Rank</th>
                                <th scope="col">Public Code</th>
                                <th scope="col">Applicant</th>
                                <th scope="col">Birth Date</th>
                                <th scope="col">Guardian</th>
                                <th scope="col">Declared / Effective Tier</th>
                                <th scope="col">Priority Proof</th>
                                <th scope="col">Status</th>
                                <th scope="col">Pre-Enrollment</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for(var app : detail.applications())
                                <tr>
                                    <td class="b3c-num">${app.lotteryRank() != null ? "#" + app.lotteryRank() : "—"}</td>
                                    <td><code class="lot-code">${app.publicLookupCode()}</code></td>
                                    <td><strong data-pii-blur="true">${app.applicantDisplayName()}</strong></td>
                                    <td class="b3c-num"><span data-pii-blur="true">${app.applicantBirthDate() != null ? app.applicantBirthDate().toString() : "—"}</span></td>
                                    <td>
                                        <span data-pii-blur="true">${app.guardianName()}</span>
                                        @if(app.guardianEmail() != null && !app.guardianEmail().isBlank())
                                            <div class="lot-field__hint"><span data-pii-blur="true">${app.guardianEmail()}</span></div>
                                        @endif
                                        @if(app.guardianPhone() != null && !app.guardianPhone().isBlank())
                                            <div class="lot-field__hint"><span data-pii-blur="true">${app.guardianPhone()}</span></div>
                                        @endif
                                    </td>
                                    <td>
                                        <div>${LotteryModels.priorityTierLabel(app.priorityTier())}</div>
                                        <div class="lot-field__hint">Effective: <strong>${app.effectivePriorityLabel()}</strong></div>
                                    </td>
                                    <td>
                                        @if(canManage && !cycle.isDrawn())
                                            <form method="post" action="/admissions/lottery/applications/${app.id()}/verify-priority" class="lot-inline-form">
                                                @template.layout.csrf()
                                                <input type="hidden" name="cycleId" value="${cycle.id()}">
                                                <label class="lot-check">
                                                    <input type="checkbox" name="verified" value="true" checked="${app.priorityVerified()}">
                                                    <span>Verified</span>
                                                </label>
                                                <input type="text" name="verificationNote" maxlength="200" placeholder="Verification note" aria-label="Priority verification note for ${app.publicLookupCode()}">
                                                <button type="submit" class="app-button app-button--standard">Save</button>
                                            </form>
                                        @else
                                            <span class="lot-badge ${app.priorityVerified() ? "lot-badge--verified" : "lot-badge--draft"}">${app.priorityVerified() ? "Verified" : "Unverified"}</span>
                                        @endif
                                    </td>
                                    <td><span class="lot-badge lot-badge--${app.status()}">${LotteryModels.publicStatusLabel(app.status(), null)}</span></td>
                                    <td>
                                        @if(app.preEnrollmentPacketId() != null)
                                            <a class="app-button app-button--text" href="/pre-enrollment/${app.preEnrollmentPacketId()}">Packet #${app.preEnrollmentPacketId()}</a>
                                        @elseif(canManage && (LotteryModels.APP_ACCEPTED.equals(app.status()) || LotteryModels.APP_ENROLLED.equals(app.status())))
                                            <form method="post" action="/admissions/lottery/applications/${app.id()}/handoff">
                                                @template.layout.csrf()
                                                <input type="hidden" name="cycleId" value="${cycle.id()}">
                                                <button type="submit" class="app-button app-button--standard">Hand off to Pre-Enrollment</button>
                                            </form>
                                        @else
                                            —
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <section class="b3c-box b3c-box--flush" aria-labelledby="lot-offers-heading">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="lot-offers-heading">Waitlist Offers &amp; Promotion Controls (<span class="b3c-num">${detail.offers().size()}</span>)</h2>
                @if(canManage && LotteryModels.CYCLE_DRAWN.equals(cycle.status()))
                    <div class="lot-actions-inline">
                        <form method="post" action="/admissions/lottery/cycles/${cycle.id()}/issue-offers">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--main">Issue Next Offers</button>
                        </form>
                        <form method="post" action="/admissions/lottery/cycles/${cycle.id()}/expire-overdue">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--standard">Expire Overdue</button>
                        </form>
                    </div>
                @endif
            </div>
            @if(detail.offers().isEmpty())
                <div class="b3c-box__body">
                    <p class="b3c-note">No seat offers have been issued yet. Execute the deterministic draw to issue initial offers.</p>
                </div>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Issued lottery seat offers, deadlines, responses, and waitlist promotion links</caption>
                        <thead>
                            <tr>
                                <th scope="col">Offer #</th>
                                <th scope="col">Rank</th>
                                <th scope="col">Public Code</th>
                                <th scope="col">Applicant</th>
                                <th scope="col">Offered (UTC)</th>
                                <th scope="col">Expires (UTC)</th>
                                <th scope="col">Status</th>
                                <th scope="col">Actions / Handoff</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for(var offer : detail.offers())
                                !{var appRow = applicationsById.get(offer.applicationId());}
                                <tr>
                                    <td class="b3c-num">#${offer.offerSequence()}</td>
                                    <td class="b3c-num">#${offer.offeredRank()}</td>
                                    <td><code class="lot-code">${offer.publicLookupCode()}</code></td>
                                    <td>
                                        @if(appRow != null)
                                            <span data-pii-blur="true">${appRow.applicantDisplayName()}</span>
                                        @else
                                            Application #${offer.applicationId()}
                                        @endif
                                    </td>
                                    <td class="b3c-num">${LotteryAdminController.formatInstant(offer.offeredAt())}</td>
                                    <td class="b3c-num">${LotteryAdminController.formatInstant(offer.expiresAt())}</td>
                                    <td><span class="lot-badge lot-badge--${offer.responseStatus()}">${LotteryAdminController.offerStatusLabel(offer.responseStatus())}</span></td>
                                    <td>
                                        @if(canManage && LotteryModels.OFFER_PENDING.equals(offer.responseStatus()))
                                            <div class="lot-actions-inline">
                                                <form method="post" action="/admissions/lottery/offers/${offer.id()}/respond">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="cycleId" value="${cycle.id()}">
                                                    <input type="hidden" name="accept" value="true">
                                                    <button type="submit" class="app-button app-button--main">Accept</button>
                                                </form>
                                                <form method="post" action="/admissions/lottery/offers/${offer.id()}/respond">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="cycleId" value="${cycle.id()}">
                                                    <input type="hidden" name="accept" value="false">
                                                    <button type="submit" class="app-button app-button--standard">Decline</button>
                                                </form>
                                            </div>
                                        @elseif(appRow != null && appRow.preEnrollmentPacketId() != null)
                                            <a class="app-button app-button--text" href="/pre-enrollment/${appRow.preEnrollmentPacketId()}">Open Pre-Enrollment #${appRow.preEnrollmentPacketId()}</a>
                                        @elseif(offer.respondedAt() != null)
                                            <span class="b3c-num">Responded ${LotteryAdminController.formatInstant(offer.respondedAt())}</span>
                                        @else
                                            —
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <script src="/js/lottery.js" defer nonce="${cspNonce}"></script>
    `
)
