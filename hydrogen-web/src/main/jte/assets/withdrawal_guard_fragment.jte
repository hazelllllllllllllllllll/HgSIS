@import org.hydrogen.domain.assets.AssetModels
@import org.hydrogen.domain.assets.AssetModels.WithdrawalGuardSummary
@param WithdrawalGuardSummary guard
@param boolean transferMode = false
<%-- Non-blocking deep-orange equipment guard banner for students/enrollments.jte Withdraw and Transfer details.
     Never blocks a statutory withdrawal or transfer. Link /css/assets.css only when guard.hasUnreturned() is true. --%>
@if (guard != null && guard.hasUnreturned())
    <link rel="stylesheet" href="/css/assets.css">
    <div class="ast-banner ast-banner--warn" role="note">
        <div>
            @if (transferMode)
                <p class="ast-banner__title">
                    <span class="b3c-num">${guard.returnsToOrigin().size()}</span> item(s) return to ${guard.schoolName()} · <span class="b3c-num">${guard.followsStudent().size()}</span> device(s) follow the student
                </p>
                @if (!guard.returnsToOrigin().isEmpty())
                    <p class="ast-guard-subhead">Returns to this school</p>
                    <ul class="ast-banner__text">
                        @for (var item : guard.returnsToOrigin())
                            <li><span class="b3c-num">${item.assetTag()}</span> · ${item.modelDisplay()} · est. <span class="b3c-num">${AssetModels.formatCents(item.replacementCostCents())}</span></li>
                        @endfor
                    </ul>
                @endif
                @if (!guard.followsStudent().isEmpty())
                    <p class="ast-guard-subhead">Moves with the student</p>
                    <ul class="ast-banner__text">
                        @for (var item : guard.followsStudent())
                            <li><span class="b3c-num">${item.assetTag()}</span> · ${item.modelDisplay()}${item.chargerIssued() ? ", charger" : ""}</li>
                        @endfor
                    </ul>
                @endif
            @else
                <p class="ast-banner__title"><span class="b3c-num">${guard.allUnreturned().size()}</span> unreturned item(s)</p>
                <ul class="ast-banner__text">
                    @for (var item : guard.allUnreturned())
                        <li>
                            <span class="b3c-num">${item.assetTag()}</span> · ${item.modelDisplay()} · ${AssetModels.assignmentKindLabel(item.assignmentKind())}${item.chargerIssued() ? ", charger" : ""} · est. <span class="b3c-num">${AssetModels.formatCents(item.replacementCostCents())}</span>
                        </li>
                    @endfor
                </ul>
            @endif
        </div>
        <div class="ast-banner__actions">
            <a class="app-button app-button--standard" href="/assets/withdrawals/slip?student=${guard.studentId()}">Print clearance slip (PDF)</a>
            <a class="app-button app-button--text" href="/assets/scan?mode=collection">Open Tech Desk kiosk</a>
        </div>
    </div>
    @if (guard.requireAck())
        <div class="ast-ack-row">
            <label class="app-check">
                <input class="app-check__input" type="checkbox" name="acknowledgeUnreturnedAssets" value="true" required>
                <span>I see <span class="b3c-num">${guard.allUnreturned().size()}</span> unreturned item(s). Tech Desk will be notified.</span>
            </label>
        </div>
    @endif
@endif
