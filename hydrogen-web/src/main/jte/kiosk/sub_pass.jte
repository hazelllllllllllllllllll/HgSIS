@import org.hydrogen.domain.kiosk.KioskStationModels.ResolvedStation
@param ResolvedStation station
@param String notice = null
@param String error = null
@template.layout.kiosk_shell(
    pageTitle = "Substitute Day-Pass Sign-In",
    districtName = station.districtName(),
    station = station,
    main = @`
        <div class="ksk-pair-wrap ksk-stack">
            @if (notice != null && !notice.isBlank())
                <div class="ksk-banner ksk-banner--ok" role="status">
                    @template.layout.icon(name = "check")
                    <span>${notice}</span>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="ksk-banner ksk-banner--error" role="alert">
                    @template.layout.icon(name = "warning")
                    <span>${error}</span>
                </div>
            @endif

            <section class="ksk-card" aria-labelledby="ksk-sub-title">
                <div class="ksk-card__head">
                    <h1 class="ksk-card__title" id="ksk-sub-title">Substitute Day-Pass sign-in</h1>
                </div>
                <div class="ksk-card__body">
                    <p class="ksk-hint">
                        Enter the 1-day access code from the front office to open your attendance sheet for today's covered classes.
                    </p>
                    <form method="post" action="/sub/redeem" class="ksk-stack">
                        @template.layout.csrf()
                        <label class="ksk-field">
                            <span class="ksk-field__label">Substitute Day-Pass code</span>
                            <input class="ksk-input ksk-code-input" type="text" name="code" required
                                   maxlength="16" autocomplete="off" autofocus placeholder="ABCD-1234">
                        </label>
                        <button type="submit" class="app-button app-button--main ksk-btn-touch ksk-btn-full">
                            @template.layout.icon(name = "login")
                            <span>Activate today's pass</span>
                        </button>
                    </form>
                </div>
            </section>
        </div>
    `
)
