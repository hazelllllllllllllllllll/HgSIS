@import org.hydrogen.domain.auth.ImpersonationState
@param ImpersonationState state
@if (state != null)
<div class="imp-strip" role="region" aria-label="Impersonation active" data-impersonation-strip>
    <div class="imp-strip__body">
        <span class="imp-strip__icon" aria-hidden="true">@template.layout.icon(name = "visibility")</span>
        <span class="imp-strip__text">
            <strong>Viewing as ${state.effectiveUser().displayName()}</strong>
            @if (!state.targetRoleSummary().isBlank())
                <span> (${state.targetRoleSummary()})</span>
            @endif
            <span class="imp-strip__sep" aria-hidden="true">·</span>
            <span>Signed in as ${state.realDisplayName()}</span>
            <span class="imp-strip__sep" aria-hidden="true">·</span>
            <span>Reason: ${state.reason()}</span>
        </span>
    </div>
    <form class="imp-strip__form" method="post" action="/district/impersonate/stop">
        @template.layout.csrf()
        <button type="submit" class="imp-strip__stop">
            @template.layout.icon(name = "stop")
            <span>Stop viewing as</span>
        </button>
    </form>
</div>
@endif
