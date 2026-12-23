@import org.hydrogen.domain.lottery.LotteryModels
@import org.hydrogen.domain.lottery.LotteryModels.VerificationTranscript
@import org.hydrogen.web.lottery.LotteryAdminController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param VerificationTranscript transcript
!{var chain = transcript.chainVerification();
  var cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();}
@template.layout.b3c_shell(
    pageTitle = "Lottery Audit " + transcript.cycleCode(),
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Admissions Lottery",
    stepper = @`<span class="lot-badge ${chain.valid() ? "lot-badge--valid" : "lot-badge--invalid"}">${chain.valid() ? "Chain Verified" : "Chain Tampered"}</span>`,
    heading = "Cryptographic Audit · " + transcript.cycleCode(),
    pivots = @`
        @template.layout.pivot(label = "All cycles", href = "/admissions/lottery", current = false)
        @template.layout.pivot(label = "Cycle " + transcript.cycleCode(), href = "/admissions/lottery/cycles/" + transcript.cycleId(), current = false)
        @template.layout.pivot(label = "Cryptographic Audit", href = "/admissions/lottery/cycles/" + transcript.cycleId() + "/audit", current = true)
    `,
    headerActions = @`
        <a class="app-button app-button--main" href="/admissions/lottery/cycles/${transcript.cycleId()}/transcript.json">@template.layout.icon(name = "download")Download Transcript JSON</a>
    `,
    extraCss = "/css/lottery.css",
    main = @`
        <div class="lot-live-region" data-lottery-live aria-live="polite" aria-atomic="true"></div>

        <div class="lot-kpi-row" aria-label="Cryptographic verification checks">
            <div class="lot-kpi ${chain.valid() ? "lot-kpi--ok" : "lot-kpi--warn"}">
                <div class="lot-kpi__label">Audit Hash Chain</div>
                <div class="lot-kpi__value">${chain.valid() ? "PASS" : "FAIL"}</div>
                <div class="lot-kpi__sub">${chain.entryCount()} append-only entries</div>
            </div>
            <div class="lot-kpi ${transcript.commitmentMatchesRevealedSeed() ? "lot-kpi--ok" : "lot-kpi--indigo"}">
                <div class="lot-kpi__label">Commitment Verification</div>
                <div class="lot-kpi__value">${transcript.revealedSeedHex() == null ? "PENDING" : (transcript.commitmentMatchesRevealedSeed() ? "PASS" : "FAIL")}</div>
                <div class="lot-kpi__sub">SHA-256(seed) == commitment</div>
            </div>
            <div class="lot-kpi ${transcript.drawReplayValid() ? "lot-kpi--ok" : "lot-kpi--indigo"}">
                <div class="lot-kpi__label">Deterministic Replay</div>
                <div class="lot-kpi__value">${transcript.replayEntries().isEmpty() ? "N/A" : (transcript.drawReplayValid() ? "PASS" : "FAIL")}</div>
                <div class="lot-kpi__sub">${transcript.replayEntries().size()} ranked entries checked</div>
            </div>
            <div class="lot-kpi">
                <div class="lot-kpi__label">Cycle Status</div>
                <div class="lot-kpi__value">${LotteryAdminController.cycleStatusLabel(transcript.status())}</div>
                <div class="lot-kpi__sub">Zero PII in audit ledger</div>
            </div>
        </div>

        @if(!chain.valid() && chain.failureReason() != null)
            <div class="lot-banner lot-banner--danger" role="alert">
                @template.layout.icon(name = "error")
                <div class="lot-banner__body">
                    <p class="lot-banner__title">Audit Chain Verification Failed</p>
                    <p class="lot-banner__text">${chain.failureReason()}</p>
                </div>
            </div>
        @endif

        <section class="b3c-box lot-section-gap" aria-labelledby="lot-audit-proof-heading">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="lot-audit-proof-heading">Commitment &amp; Revealed Seed Proof</h2>
                <span class="b3c-box__meta">Exported ${LotteryAdminController.formatInstant(transcript.exportedAt())}</span>
            </div>
            <div class="b3c-box__body">
                <dl class="lot-dl">
                    <dt>Cycle</dt><dd><code class="lot-code">${transcript.cycleCode()}</code> · ${transcript.title()} (Grade ${transcript.gradeLevel()})</dd>
                    <dt>School &amp; Year</dt><dd>${transcript.schoolName()} (${transcript.schoolYearName()})</dd>
                    <dt>Seat Capacity</dt><dd class="b3c-num">${transcript.seatCapacity()}</dd>
                    <dt>Seed Commitment (SHA-256)</dt>
                    <dd>
                        @if(transcript.seedCommitmentSha256() != null)
                            <code id="audit-commit-sha" class="lot-code">${transcript.seedCommitmentSha256()}</code>
                            <button type="button" class="app-button app-button--text" data-lottery-copy="audit-commit-sha" data-lottery-copy-label="Seed commitment SHA-256">Copy</button>
                        @else
                            Not yet committed
                        @endif
                    </dd>
                    <dt>Revealed Secret Seed</dt>
                    <dd>
                        @if(transcript.revealedSeedHex() != null)
                            <code id="audit-revealed-seed" class="lot-code">${transcript.revealedSeedHex()}</code>
                            <button type="button" class="app-button app-button--text" data-lottery-copy="audit-revealed-seed" data-lottery-copy-label="Revealed secret seed">Copy</button>
                        @else
                            Not yet revealed (draw pending)
                        @endif
                    </dd>
                    <dt>Chain Head SHA-256</dt><dd><code class="lot-code">${chain.headEntrySha256()}</code></dd>
                    <dt>Committed / Drawn At</dt><dd class="b3c-num">${LotteryAdminController.formatInstant(transcript.committedAt())} / ${LotteryAdminController.formatInstant(transcript.drawnAt())}</dd>
                </dl>
            </div>
        </section>

        @if(!transcript.replayEntries().isEmpty())
            <section class="b3c-box b3c-box--flush lot-section-gap" aria-labelledby="lot-replay-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="lot-replay-heading">Independent Draw Replay Verification</h2>
                    <span class="lot-badge ${transcript.drawReplayValid() ? "lot-badge--valid" : "lot-badge--invalid"}">${transcript.drawReplayValid() ? "All Hashes & Ranks Match" : "Replay Discrepancy"}</span>
                </div>
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Independent cryptographic replay verification for each ranked lottery entry</caption>
                        <thead>
                            <tr>
                                <th scope="col">Stored Rank</th>
                                <th scope="col">Recomputed Rank</th>
                                <th scope="col">Public Code</th>
                                <th scope="col">Effective Tier</th>
                                <th scope="col">Draw Hash (SHA-256)</th>
                                <th scope="col">Verification</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for(var row : transcript.replayEntries())
                                <tr>
                                    <td class="b3c-num">#${row.storedRank() != null ? String.valueOf(row.storedRank()) : "—"}</td>
                                    <td class="b3c-num">#${row.recomputedRank()}</td>
                                    <td><code class="lot-code">${row.publicLookupCode()}</code></td>
                                    <td>${LotteryModels.priorityTierLabel(row.effectivePriorityTier())}</td>
                                    <td><code class="lot-code">${row.recomputedDrawHashSha256()}</code></td>
                                    <td>
                                        <span class="lot-badge ${row.hashMatches() && row.rankMatches() ? "lot-badge--valid" : "lot-badge--invalid"}">
                                            ${row.hashMatches() && row.rankMatches() ? "Verified" : "Mismatch"}
                                        </span>
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="lot-ledger-heading">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="lot-ledger-heading">Append-Only Hash-Chained Audit Log (<span class="b3c-num">${transcript.auditLog().size()}</span>)</h2>
                <span class="b3c-box__meta">Protected by database immutability trigger</span>
            </div>
            @if(transcript.auditLog().isEmpty())
                <div class="b3c-box__body">
                    <p class="b3c-note">No audit entries recorded yet.</p>
                </div>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Append-only SHA-256 hash-chained lottery audit ledger</caption>
                        <thead>
                            <tr>
                                <th scope="col">Seq</th>
                                <th scope="col">Timestamp (UTC)</th>
                                <th scope="col">Event</th>
                                <th scope="col">Previous SHA-256</th>
                                <th scope="col">Entry SHA-256</th>
                                <th scope="col">Payload (Zero PII)</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for(var entry : transcript.auditLog())
                                <tr>
                                    <td class="b3c-num">${entry.sequenceNum()}</td>
                                    <td class="b3c-num">${LotteryAdminController.formatInstant(entry.createdAt())}</td>
                                    <td><span class="lot-badge">${entry.eventType()}</span></td>
                                    <td><code class="lot-code">${LotteryAdminController.shortHash(entry.prevEntrySha256())}</code></td>
                                    <td><code class="lot-code">${LotteryAdminController.shortHash(entry.entrySha256())}</code></td>
                                    <td><pre class="lot-json-payload">${entry.payloadJson()}</pre></td>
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
