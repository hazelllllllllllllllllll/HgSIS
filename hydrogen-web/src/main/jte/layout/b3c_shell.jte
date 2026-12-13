@import gg.jte.Content
@param String pageTitle
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String activeModule
@param Content stepper
@param Content tree
@param Content main
@param Content rail
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>${pageTitle} · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
</head>
<body class="b3c-page${privacyBlurred ? " is-privacy-blurred" : ""}">
<a class="b3c-skip" href="#b3c-main">Skip to the record</a>
<div class="b3c-shell${privacyBlurred ? " is-privacy-blurred" : ""}" data-b3c-shell>
    <header class="b3c-header">
        <div class="b3c-brand">
            <strong class="b3c-brand-name">Hydrogen SIS</strong>
            <span class="b3c-brand-scope">${districtName} · ${schoolName}</span>
        </div>
        <div class="b3c-quick" role="search">
            <label class="b3c-sr-only" for="b3c-quick-jump">Jump to student, section, screen</label>
            <input id="b3c-quick-jump" class="b3c-quick-input" type="search" data-quick-jump
                   placeholder="Jump to student, section, screen…" autocomplete="off"
                   aria-keyshortcuts="Control+K Meta+K /">
            <kbd class="b3c-kbd" data-quick-jump-hint aria-hidden="true">Ctrl K</kbd>
        </div>
        <div class="b3c-tools">
            <form class="b3c-blur-form" method="post" action="/ui/privacy-blur" data-privacy-blur-toggle>
                @template.layout.csrf()
                <input type="hidden" name="blur" value="${privacyBlurred ? "off" : "on"}">
                <input type="hidden" name="next" value="${currentPath}">
                <button type="submit" class="b3c-tool" aria-pressed="${privacyBlurred ? "true" : "false"}">Privacy Blur: <span data-privacy-blur-state>${privacyBlurred ? "On" : "Off"}</span></button>
            </form>
            !{var currentUser = org.hydrogen.web.security.TemplateSecurity.currentUser();}
            @if(currentUser != null)
                <span class="b3c-user">${currentUser.displayName()}</span>
                <form class="b3c-blur-form" method="post" action="/sign-out">
                    @template.layout.csrf()
                    <button type="submit" class="b3c-tool">Sign out</button>
                </form>
            @else
                <span class="b3c-user">Not signed in</span>
            @endif
        </div>
    </header>
    <div class="b3c-tabstrip" data-b3c-tabstrip>
        <nav class="b3c-modules" aria-label="Modules">
            <ul class="b3c-tabs">
                !{var modules = new String[] {"Home", "Students", "Attendance", "Gradebook", "Scheduling", "Special Ed", "Outreach", "Data"};}
                @for (var module : modules)
                    @if (module.equals(activeModule))
                        <li><span class="b3c-tab is-active" aria-current="page">${module}</span></li>
                    @else
                        <li><span class="b3c-tab" aria-disabled="true" title="Not available in this build">${module}</span></li>
                    @endif
                @endfor
            </ul>
        </nav>
        <div class="b3c-stepper">${stepper}</div>
    </div>
    <div class="b3c-body">
        <aside class="b3c-tree" aria-label="Record sections" data-b3c-tree>${tree}</aside>
        <main id="b3c-main" class="b3c-sheet" tabindex="-1">${main}</main>
        <aside class="b3c-actions" aria-label="Actions" data-b3c-actions>${rail}</aside>
    </div>
</div>
<script src="/js/hydrogen_shell.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
</body>
</html>
