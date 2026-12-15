@param String activeTab
<nav class="b3c-pivots" aria-label="District settings sections">
    <a class="b3c-pivot${"profile".equals(activeTab) ? " is-active" : ""}" href="/district/settings" aria-current="${"profile".equals(activeTab) ? "page" : null}">Profile &amp; Branding</a>
    <a class="b3c-pivot${"schools".equals(activeTab) ? " is-active" : ""}" href="/district/settings/schools" aria-current="${"schools".equals(activeTab) ? "page" : null}">Schools &amp; Campuses</a>
    <a class="b3c-pivot${"modules".equals(activeTab) ? " is-active" : ""}" href="/district/settings/modules" aria-current="${"modules".equals(activeTab) ? "page" : null}">Module Switches</a>
</nav>
