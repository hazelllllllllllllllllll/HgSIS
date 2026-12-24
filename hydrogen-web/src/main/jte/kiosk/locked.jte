@import org.hydrogen.domain.kiosk.KioskStationModels.ResolvedStation
@param ResolvedStation station
@param String notice = null
@param String error = null
@template.layout.kiosk_shell(
    pageTitle = "Station Paused",
    districtName = station.districtName(),
    station = station,
    autoRefresh = true,
    main = @`
        <div class="ksk-pair-wrap ksk-stack">
            @if (error != null && !error.isBlank())
                <div class="ksk-banner ksk-banner--error" role="alert">
                    @template.layout.icon(name = "warning")
                    <span>${error}</span>
                </div>
            @endif
            <section class="ksk-card" aria-labelledby="ksk-locked-title">
                <div class="ksk-card__head ksk-card__head--slate">
                    <h1 class="ksk-card__title" id="ksk-locked-title">This kiosk station is paused</h1>
                </div>
                <div class="ksk-card__body">
                    <p class="ksk-hint">
                        <strong>${station.stationName()}</strong> (${station.mode().label()}) has been paused by a school administrator.
                        This screen will automatically resume once unlocked.
                    </p>
                </div>
            </section>
        </div>
    `
)
