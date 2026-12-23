@import java.util.List
@import org.hydrogen.domain.lottery.LotteryModels
@import org.hydrogen.domain.lottery.LotteryModels.PublicLotteryStatus
@import org.hydrogen.web.lottery.LotteryAdminController
@import org.hydrogen.web.lottery.PublicLotteryStatusController.PublicCycleOption
@param String districtName
@param List<PublicCycleOption> publicCycles
@param String cycleCode
@param String publicLookupCode
@param PublicLotteryStatus statusResult
@param boolean notFound
@param boolean rateLimited
@param String error
!{var cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();}
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="no-referrer">
    <title>Lottery Status Lookup · ${districtName}</title>
    <link rel="preload" href="/css/fonts/l24-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="preload" href="/css/fonts/segoe-ui-symbol-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/lottery.css">
</head>
<body class="school-color--blue lot-public-body">
<a class="b3c-skip" href="#lottery-public-main">Skip to lottery status lookup</a>
<header class="lot-public-header">
    <div class="lot-public-header__inner">
        <div class="lot-public-brand">
            <span class="lot-public-brand__eyebrow">${districtName}</span>
            <p class="lot-public-brand__title">Admissions Lottery &amp; Waitlist Status</p>
        </div>
    </div>
</header>

<main id="lottery-public-main" class="lot-public-main">
    <div class="lot-live-region" data-lottery-live aria-live="polite" aria-atomic="true"></div>

    <section class="lot-public-intro" aria-labelledby="lot-public-heading">
        <h1 class="lot-public-intro__title" id="lot-public-heading">Check Your Lottery &amp; Waitlist Status</h1>
        <p class="lot-public-intro__lead">
            Enter your opaque lottery lookup code (for example, <code class="lot-code">LOT-XXXX-XXXX</code>) and optional cycle code below.
            To protect family privacy, this page displays only anonymized seat status and never shows student or guardian names.
        </p>
    </section>

    @if(rateLimited || (error != null && !error.isBlank()))
        <div class="lot-banner lot-banner--danger" role="alert">
            @template.layout.icon(name = "error")
            <div class="lot-banner__body">
                <p class="lot-banner__text">${error}</p>
            </div>
        </div>
    @elseif(notFound)
        <div class="lot-banner lot-banner--warn" role="alert">
            @template.layout.icon(name = "warning")
            <div class="lot-banner__body">
                <p class="lot-banner__text">No lottery record matched that code. Check your lookup code and cycle code and try again.</p>
            </div>
        </div>
    @endif

    <section class="lot-public-card" aria-labelledby="lot-lookup-form-heading">
        <div class="lot-public-card__head">
            <h2 class="lot-public-card__title" id="lot-lookup-form-heading">Anonymized Status Lookup</h2>
        </div>
        <div class="lot-public-card__body">
            <form method="post" action="/lottery/status" class="lot-form-grid">
                @template.layout.csrf()
                <div class="lot-field">
                    <label for="cycleCode">Lottery Cycle Code (optional)</label>
                    <input id="cycleCode" name="cycleCode" type="text" maxlength="40" value="${cycleCode}" list="lottery-cycle-options" autocomplete="off" placeholder="e.g., FALL26-KG-01" data-lottery-code-input>
                    @if(!publicCycles.isEmpty())
                        <datalist id="lottery-cycle-options">
                            @for(var opt : publicCycles)
                                <option value="${opt.cycleCode()}">${opt.title()} — ${opt.schoolName()} (Grade ${opt.gradeLevel()})</option>
                            @endfor
                        </datalist>
                    @endif
                </div>
                <div class="lot-field">
                    <label for="publicLookupCode">Public Lookup Code</label>
                    <input id="publicLookupCode" name="publicLookupCode" type="text" required maxlength="24" value="${publicLookupCode}" autocomplete="off" placeholder="LOT-XXXX-XXXX" data-lottery-code-input>
                </div>
                <div class="lot-field lot-field--full">
                    <div class="lot-actions-row">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Check Status</button>
                    </div>
                </div>
            </form>
        </div>
    </section>

    @if(statusResult != null)
        !{var heroMod = LotteryModels.APP_OFFERED.equals(statusResult.status())
                || LotteryModels.APP_ACCEPTED.equals(statusResult.status())
                || LotteryModels.APP_ENROLLED.equals(statusResult.status())
                ? " lot-public-status-hero--ok"
                : (LotteryModels.APP_WAITLISTED.equals(statusResult.status())
                        ? " lot-public-status-hero--warn"
                        : (LotteryModels.APP_EXPIRED.equals(statusResult.status())
                                || LotteryModels.APP_DECLINED.equals(statusResult.status())
                                ? " lot-public-status-hero--danger" : ""));}
        <section class="lot-public-card" aria-labelledby="lot-result-heading">
            <div class="lot-public-card__head">
                <h2 class="lot-public-card__title" id="lot-result-heading">Lottery Application Status</h2>
                <span class="lot-badge lot-badge--${statusResult.status()}">${statusResult.statusLabel()}</span>
            </div>
            <div class="lot-public-card__body">
                <div class="lot-public-status-hero${heroMod}" role="status">
                    <span class="lot-public-status-hero__label">Current Status</span>
                    <p class="lot-public-status-hero__value">${statusResult.statusLabel()}</p>
                </div>

                <dl class="lot-dl">
                    <dt>Lookup Code</dt><dd><code class="lot-code">${statusResult.publicLookupCode()}</code></dd>
                    <dt>Cycle</dt><dd><code class="lot-code">${statusResult.cycleCode()}</code> · ${statusResult.cycleTitle()}</dd>
                    <dt>School</dt><dd>${statusResult.schoolName()}</dd>
                    <dt>Grade Level</dt><dd class="b3c-num">${statusResult.gradeLevel()}</dd>
                    @if(statusResult.waitlistPosition() != null)
                        <dt>Waitlist Position</dt><dd class="b3c-num">#${statusResult.waitlistPosition()}</dd>
                    @endif
                    @if(statusResult.offerExpiresAt() != null)
                        <dt>Offer Response Deadline</dt><dd class="b3c-num">${LotteryAdminController.formatInstant(statusResult.offerExpiresAt())}</dd>
                    @endif
                    <dt>Last Updated</dt><dd class="b3c-num">${LotteryAdminController.formatInstant(statusResult.updatedAt())}</dd>
                </dl>
            </div>
        </section>
    @endif
</main>

<footer class="lot-public-footer">
    <span>${districtName} · Hydrogen SIS</span>
    <span>Anonymized Public Lottery Status Portal</span>
</footer>
<script src="/js/lottery.js" defer nonce="${cspNonce}"></script>
</body>
</html>
