@param long studentId
@param String current
@param boolean canViewTier2 = false
@param boolean canAccessTier3 = false
<nav class="cns-subnav" aria-label="Student counseling sections">
    <a class="app-button ${"summary".equals(current) ? "app-button--main" : "app-button--standard"}"
       href="/students/${studentId}/counseling"
       aria-current="${"summary".equals(current) ? "page" : null}">Summary</a>
    <a class="app-button ${"edp".equals(current) ? "app-button--main" : "app-button--standard"}"
       href="/students/${studentId}/counseling/edp"
       aria-current="${"edp".equals(current) ? "page" : null}">EDP</a>
    <a class="app-button ${"mtss".equals(current) ? "app-button--main" : "app-button--standard"}"
       href="/students/${studentId}/counseling/mtss"
       aria-current="${"mtss".equals(current) ? "page" : null}">MTSS</a>
    @if (canViewTier2)
        <a class="app-button ${"ews".equals(current) ? "app-button--main" : "app-button--standard"}"
           href="/students/${studentId}/counseling/ews"
           aria-current="${"ews".equals(current) ? "page" : null}">EWS</a>
        <a class="app-button ${"conferences".equals(current) ? "app-button--main" : "app-button--standard"}"
           href="/students/${studentId}/counseling/conferences"
           aria-current="${"conferences".equals(current) ? "page" : null}">Conferences</a>
        <a class="app-button ${"postsecondary".equals(current) ? "app-button--main" : "app-button--standard"}"
           href="/students/${studentId}/counseling/postsecondary"
           aria-current="${"postsecondary".equals(current) ? "page" : null}">Postsecondary</a>
        <a class="app-button ${"referrals".equals(current) ? "app-button--main" : "app-button--standard"}"
           href="/students/${studentId}/counseling/referrals"
           aria-current="${"referrals".equals(current) ? "page" : null}">Referrals</a>
    @endif
    @if (canAccessTier3)
        <a class="app-button ${"notes".equals(current) ? "app-button--main" : "app-button--standard"}"
           href="/students/${studentId}/counseling/notes"
           aria-current="${"notes".equals(current) ? "page" : null}">Confidential notes</a>
    @endif
</nav>
