@import org.hydrogen.domain.auth.AuthUser
@import org.hydrogen.web.ui.shell.UiShellContext
@param String activeShellId
@param boolean privacyBlurred
@param String safePath
@param boolean allowUserOverride
@param boolean focusMode
@param AuthUser currentUser
@param boolean hasLmsFederation = false
<div class="b3c-account__panel">
    <form class="b3c-blur-form" method="post" action="/ui/privacy-blur" data-privacy-blur-toggle>
        @template.layout.csrf()
        <input type="hidden" name="blur" value="${privacyBlurred ? "off" : "on"}">
        <input type="hidden" name="next" value="${safePath}">
        <button type="submit" class="b3c-account__item" aria-pressed="${privacyBlurred ? "true" : "false"}" aria-label="Privacy Mode: ${privacyBlurred ? "On" : "Off"}" title="Hide student names and IDs on screen">
            @template.layout.icon(name = privacyBlurred ? "lock" : "visibility")
            <span class="b3c-account__label">Privacy Mode</span>
            <b class="b3c-account__state" data-privacy-blur-state>${privacyBlurred ? "On" : "Off"}</b>
        </button>
    </form>
    @if (allowUserOverride && !focusMode)
        @for (var otherShell : UiShellContext.allShells())
            @if (!otherShell.id().equals(activeShellId))
                <form class="b3c-skin-switch-form" method="post" action="/ui/skin">
                    @template.layout.csrf()
                    <input type="hidden" name="shell" value="${otherShell.id()}">
                    <input type="hidden" name="next" value="${safePath}">
                    <button type="submit" class="b3c-account__item">
                        @template.layout.icon(name = "tune")
                        <span class="b3c-account__label">Switch to ${otherShell.displayName()}</span>
                    </button>
                </form>
            @endif
        @endfor
    @endif
    @if (currentUser != null)
        @if (org.hydrogen.web.security.TemplateSecurity.canImpersonate())
            <a class="b3c-account__item" href="/district/impersonate">@template.layout.icon(name = "visibility")<span class="b3c-account__label">View as user</span></a>
        @endif
        @if (hasLmsFederation)
            <a class="b3c-account__item" href="/choose-track?reset=1" data-no-boost="true">@template.layout.icon(name = "sync")<span class="b3c-account__label">Change sign-in track</span></a>
        @endif
        <a class="b3c-account__item" href="/account/settings">@template.layout.icon(name = "settings")<span class="b3c-account__label">Account settings</span></a>
        <form class="b3c-sign-out" method="post" action="/sign-out">
            @template.layout.csrf()
            <button type="submit" class="b3c-account__item b3c-account__item--divider">@template.layout.icon(name = "logout")<span class="b3c-account__label">Sign out</span></button>
        </form>
    @endif
</div>
