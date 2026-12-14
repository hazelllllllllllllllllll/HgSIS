@import org.hydrogen.domain.counseling.CounselingPhase2Models.PortalIripCardView
@param PortalIripCardView iripCard = null
<%-- Parent / Student Portal read-only IRIP and Tier 2-3 Support Goals card (FERPA Age-18 gated).
     Hard privacy rule: never renders EWS risk tiers, discipline counts, conference notes, referrals, or Tier-3 notes. --%>
@if (iripCard != null && iripCard.moduleEnabled() && !iripCard.items().isEmpty())
    <section class="b3c-box" aria-labelledby="portal-irip-title">
        <div class="b3c-box__head">
            <h2 class="b3c-box__title" id="portal-irip-title">Reading improvement plan (IRIP) and support goals</h2>
            <span class="b3c-box__meta b3c-num">${iripCard.schoolYearName()}</span>
        </div>
        @for (var item : iripCard.items())
            <dl class="cns-dl">
                <div>
                    <dt>Plan</dt>
                    <dd>${item.title()}</dd>
                </div>
                @if (item.irip())
                    <div>
                        <dt>Literacy focus area</dt>
                        <dd>${item.focusAreaLabel()}</dd>
                    </div>
                    <div>
                        <dt>Read-at-Home plan</dt>
                        <dd>
                            @if (item.readAtHomeProvided())
                                <span class="b3c-chip b3c-chip--ok">Read-at-Home plan provided</span>
                            @else
                                <span class="b3c-chip">In progress</span>
                            @endif
                        </dd>
                    </div>
                @endif
                <div>
                    <dt>Most recent check</dt>
                    <dd class="b3c-num">${item.latestProbeDate() != null ? item.latestProbeDate().toString() + " · " + item.latestTrendLabel() : "Scheduled every " + item.monitoringCadenceDays() + " days"}</dd>
                </div>
                <div>
                    <dt>Support goal</dt>
                    <dd data-pii-blur="true">${item.goalStatement()}</dd>
                </div>
            </dl>
        @endfor
    </section>
@endif
