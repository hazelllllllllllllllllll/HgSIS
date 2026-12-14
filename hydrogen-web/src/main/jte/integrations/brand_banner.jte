@import org.hydrogen.web.integrations.ServiceBannerModel
@param ServiceBannerModel service
@param boolean asPageHeading = true
@param boolean canSyncRun = false
@param boolean canManage = false
<link rel="stylesheet" href="/css/integrations.css">
<section class="int-brand-banner ${service.brandClass()}" aria-labelledby="int-service-heading">
    @template.integrations.logo(key = service.logoKey(), fallbackName = service.displayName(), size = "xl", onBanner = true)

    <div class="int-brand-banner__identity">
        <p class="int-brand-banner__kicker">${service.vendorName()} · ${service.categoryLabel()}</p>
        @if (asPageHeading)
            <h1 class="int-brand-banner__title" id="int-service-heading">${service.displayName()}</h1>
        @else
            <h2 class="int-brand-banner__title" id="int-service-heading">${service.displayName()}</h2>
        @endif
        <div class="int-brand-banner__meta">
            <span class="int-brand-banner__chip">
                <span class="b3c-dot" aria-hidden="true"></span>${service.statusLabel()}
            </span>
            <span class="int-brand-banner__fact">@template.layout.icon(name = "sync_alt")${service.directionLabel()}</span>
            <span class="int-brand-banner__fact">Mode: ${service.transportModeLabel()}</span>
            <span class="int-brand-banner__fact b3c-num">Last activity: ${service.lastActivityLabel()}</span>
        </div>
    </div>

    <div class="int-brand-banner__actions">
        @if (canSyncRun && service.isConfigured())
            <form method="post" action="/integrations/${service.serviceKey()}/test" class="int-inline-form">
                @template.layout.csrf()
                <button type="submit" class="app-button app-button--standard">Test connection</button>
            </form>
        @endif
        @if (canManage && service.isConfigured())
            <form method="post" action="/integrations/${service.serviceKey()}/pause" class="int-inline-form">
                @template.layout.csrf()
                <input type="hidden" name="paused" value="${service.isPaused() ? "false" : "true"}">
                <button type="submit" class="app-button app-button--standard">
                    @template.layout.icon(name = service.isPaused() ? "play_arrow" : "pause")${service.isPaused() ? "Resume" : "Pause"}
                </button>
            </form>
        @endif
        @if (canSyncRun && service.isConfigured() && !service.isPaused())
            <form method="post" action="/integrations/${service.serviceKey()}/sync" class="int-inline-form">
                @template.layout.csrf()
                <button type="submit" class="app-button app-button--standard int-banner-action--primary">
                    @template.layout.icon(name = "sync")Sync now
                </button>
            </form>
        @elseif (service.domainConsoleHref() != null && !asPageHeading)
            <a class="app-button app-button--standard int-banner-action--primary" href="/integrations/${service.serviceKey()}">Open integration overview</a>
        @endif
    </div>
</section>
