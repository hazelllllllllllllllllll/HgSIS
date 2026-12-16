@import org.hydrogen.web.staff.StaffPageModels.PortalActivatePage
@param PortalActivatePage page
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="no-referrer">
    <title>Activate Parent Portal · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/auth.css">
    <link rel="stylesheet" href="/css/staff_admin.css">
    <script src="/js/auth.js" defer nonce="${page.nonce()}"></script>
</head>
<body class="school-color--blue h-auth-page">
<a class="b3c-skip" href="#b3c-main">Skip to portal activation</a>
<div class="h-auth-shell">
    <aside class="h-auth-hero" aria-label="Parent Portal activation help">
        <svg class="h-auth-chevrons" viewBox="0 0 760 900" preserveAspectRatio="xMaxYMid slice" aria-hidden="true" focusable="false">
            <polygon class="h-auth-chevrons__band-primary" points="290,-40 480,-40 770,450 480,940 290,940 580,450"></polygon>
            <polygon class="h-auth-chevrons__band-secondary" points="110,-40 230,-40 520,450 230,940 110,940 400,450"></polygon>
            <polyline class="h-auth-chevrons__line-primary" points="420,-40 710,450 420,940"></polyline>
            <polyline class="h-auth-chevrons__line-secondary" points="250,-40 540,450 250,940"></polyline>
        </svg>
        <nav class="h-auth-rail" aria-label="Portal activation options">
            <div class="h-auth-rail__item">
                <a class="h-auth-rail__row" href="/sign-in">
                    <span class="h-auth-rail__text">
                        <span class="h-auth-rail__title">Already activated?</span>
                        <span class="h-auth-rail__sub">Sign in to Parent Portal</span>
                    </span>
                    <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                </a>
            </div>
            <div class="h-auth-rail__item">
                <details class="h-auth-rail__details">
                    <summary class="h-auth-rail__row">
                        <span class="h-auth-rail__text">
                            <span class="h-auth-rail__title">Missing or expired code</span>
                            <span class="h-auth-rail__sub">Request a new invitation</span>
                        </span>
                        <span class="h-auth-arrow h-auth-arrow--disclosure" aria-hidden="true"></span>
                    </summary>
                    <p class="h-auth-rail__drawer">Contact your student's school front desk to reissue a portal activation letter or email.</p>
                </details>
            </div>
            <div class="h-auth-rail__item">
                <details class="h-auth-rail__details">
                    <summary class="h-auth-rail__row">
                        <span class="h-auth-rail__text">
                            <span class="h-auth-rail__title">Privacy and security</span>
                            <span class="h-auth-rail__sub">How activation protects student records</span>
                        </span>
                        <span class="h-auth-arrow h-auth-arrow--disclosure" aria-hidden="true"></span>
                    </summary>
                    <p class="h-auth-rail__drawer">Activation codes work once and expire automatically. No student information is shown until your code and verification details match school records.</p>
                </details>
            </div>
        </nav>
    </aside>

    <main class="h-auth-panel" id="b3c-main">
        <div class="h-auth-panel__inner">
            <div class="h-auth-top">
                <span class="h-auth-arrow h-auth-arrow--motif" aria-hidden="true"></span>
            </div>

            <div class="h-auth-content">
                <div class="h-auth-loader" data-auth-loader aria-hidden="true">
                    <span></span><span></span><span></span><span></span><span></span>
                </div>

                @if (page.completed())
                    <h1 class="h-auth-title">portal activated</h1>
                    <p class="h-auth-notice">Your guardian account is now linked for <b data-pii-blur>${page.completedEmail()}</b>. Sign in on the next screen using a six-digit email code or a passkey.</p>
                    <a class="h-auth-btn h-auth-btn--primary" href="/sign-in?notice=portal_activated">
                        <span>Continue to sign in</span>
                        <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                    </a>
                @else
                    <h1 class="h-auth-title">Activate portal</h1>
                    @if (page.error() != null)
                        <p class="h-auth-error" role="alert">
                            <span class="h-auth-error__icon" aria-hidden="true"></span>
                            <span>${page.error()}</span>
                        </p>
                    @endif
                    <p class="h-auth-notice">Enter the single-use code from your ${page.districtName()} invitation letter, your student's date of birth, and your email address.</p>
                    <form class="h-auth-form" method="post" action="/portal/activate" data-auth-form>
                        @if (page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                        <label class="h-auth-field" for="activateTokenInput">
                            <span class="h-auth-field__label">Activation code</span>
                            <input class="h-auth-input app-code" id="activateTokenInput" name="token" type="text"
                                   value="${page.prefilledToken()}" autocomplete="off" spellcheck="false" required autofocus>
                        </label>
                        <label class="h-auth-field" for="activateDobInput">
                            <span class="h-auth-field__label">Student date of birth</span>
                            <input class="h-auth-input" id="activateDobInput" name="studentBirthDate" type="date">
                        </label>
                        <label class="h-auth-field" for="activateEmailInput">
                            <span class="h-auth-field__label">Guardian email address</span>
                            <input class="h-auth-input" id="activateEmailInput" name="email" type="email"
                                   value="${page.prefilledEmail()}" autocomplete="email" required>
                        </label>
                        <details class="h-auth-more">
                            <summary class="h-auth-more__summary">
                                <span class="h-auth-arrow h-auth-arrow--disclosure" aria-hidden="true"></span>
                                <span>Student date of birth not on file?</span>
                            </summary>
                            <div class="h-auth-more__panel">
                                <label class="h-auth-field" for="activateLastNameInput">
                                    <span class="h-auth-field__label">Student last name</span>
                                    <input class="h-auth-input" id="activateLastNameInput" name="studentLastName" type="text" autocomplete="off">
                                </label>
                            </div>
                        </details>
                        <button type="submit" class="h-auth-btn h-auth-btn--primary">
                            <span>Activate my account</span>
                            <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                        </button>
                    </form>
                    <p class="h-auth-secondary"><a class="h-auth-link" href="/sign-in">Return to sign in</a></p>
                @endif
            </div>

            <footer class="h-auth-footer" data-auth-footer hidden>
                <button type="button" class="h-auth-util" data-auth-toggle="dark" aria-pressed="false">Dark mode</button>
                <button type="button" class="h-auth-util" data-auth-toggle="contrast" aria-pressed="false">High contrast</button>
            </footer>
        </div>
    </main>
</div>
</body>
</html>
