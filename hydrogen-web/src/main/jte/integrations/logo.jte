@import org.hydrogen.web.integrations.IntegrationLogoCatalog
@param String key = null
@param String fallbackName = ""
@param String size = "md"
@param boolean onBanner = false
!{var builtInSlug = IntegrationLogoCatalog.resolveBuiltInSlug(key);}
!{var initials = IntegrationLogoCatalog.monogramInitials(fallbackName);}
!{var monoClass = IntegrationLogoCatalog.monogramBrandClass(key != null && !key.isBlank() ? key : fallbackName);}
!{var bannerMod = onBanner ? " int-logo--banner" : "";}
@if (builtInSlug != null)
    <span class="int-logo int-logo--${size}${bannerMod}" aria-hidden="true">
        <img class="int-logo__img" src="/img/integrations/${builtInSlug}.svg" alt="" decoding="async">
    </span>
@else
    <span class="int-logo int-logo--${size} int-logo--monogram ${monoClass}${bannerMod}" aria-hidden="true">${initials}</span>
@endif
