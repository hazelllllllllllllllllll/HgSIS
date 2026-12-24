@param String districtName
@param String notice = null
@param String error = null
@template.layout.kiosk_shell(
    pageTitle = "Pair Kiosk Station",
    districtName = districtName,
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

            <section class="ksk-card" aria-labelledby="ksk-pair-heading">
                <div class="ksk-card__head">
                    <h1 class="ksk-card__title" id="ksk-pair-heading">Pair this kiosk station</h1>
                </div>
                <div class="ksk-card__body">
                    <p class="ksk-hint">
                        Enter the 6-character pairing code from <strong>District Settings → Kiosk stations</strong>.
                        This device will run only its assigned kiosk mode with no personal staff login.
                    </p>
                    <form method="post" action="/kiosk/pair" class="ksk-stack">
                        @template.layout.csrf()
                        <label class="ksk-field">
                            <span class="ksk-field__label">6-character station pairing code</span>
                            <input class="ksk-input ksk-code-input"
                                   type="text"
                                   name="pairingCode"
                                   data-kiosk-pairing-input
                                   maxlength="7"
                                   autocomplete="off"
                                   required
                                   autofocus
                                   placeholder="K7P-49M">
                        </label>
                        <button type="submit" class="app-button app-button--main ksk-btn-touch ksk-btn-full">
                            @template.layout.icon(name = "verified")
                            <span>Pair this device</span>
                        </button>
                    </form>
                </div>
            </section>
        </div>
    `
)
