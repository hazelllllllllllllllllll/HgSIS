@param String current
@param boolean canViewCaseload = false
@param boolean canViewCompliance = false
@param boolean canViewReferrals = false
@param boolean canViewMdr = false
@param boolean canViewServices = false
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
@param boolean canViewEl = false
@param boolean canViewPrograms = false
@param boolean canViewStability = false
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = false
@param boolean canManageSettings = false
!{
    final String activeKey = current == null ? "" : current;
    final boolean hasMorePrograms = canViewEl
            || canViewPrograms
            || canViewStability
            || canViewMedicaid
            || canViewMyReceipts
            || canViewReceiptAudit
            || canManageSettings;
    final String activeMoreLabel = switch (activeKey) {
        case "el" -> canViewEl ? "English Learners" : null;
        case "programs" -> canViewPrograms ? "Gifted & Title I" : null;
        case "stability" -> canViewStability ? "Stability Liaison" : null;
        case "medicaid" -> canViewMedicaid ? "Medicaid / SBS" : null;
        case "my-receipts" -> canViewMyReceipts ? "My Accommodations" : null;
        case "receipts-audit" -> canViewReceiptAudit ? "Read Receipts" : null;
        case "settings" -> canManageSettings ? "Settings" : null;
        default -> null;
    };
}
<%-- Special Programs module pivots: 6 primary top-level pivots + an accessible native <details> More Programs
     disclosure menu for secondary/specialized programs. Unpermitted items are omitted from the DOM. --%>
@if (canViewCaseload)
    @template.layout.pivot(label = "Caseload & Plans", href = "/sped", current = "caseload".equals(activeKey))
@endif
@if (canViewCompliance)
    @template.layout.pivot(label = "Compliance & Clocks", href = "/sped/compliance", current = "compliance".equals(activeKey))
@endif
@if (canViewReferrals)
    @template.layout.pivot(label = "Referrals & Evaluations", href = "/sped/referrals", current = "referrals".equals(activeKey))
@endif
@if (canViewServices)
    @template.layout.pivot(label = "Service Logs", href = "/sped/services", current = "services".equals(activeKey))
@endif
@if (canViewProgress)
    @template.layout.pivot(label = "Progress Reports", href = "/sped/progress", current = "progress".equals(activeKey))
@endif
@if (canViewMdr)
    @template.layout.pivot(label = "MDR & Behavior", href = "/sped/mdr", current = "mdr".equals(activeKey))
@endif
@if (hasMorePrograms)
    <details class="b3c-pivots__more sped-pivots-more">
        <summary class="app-pivot" aria-current="${activeMoreLabel != null ? "page" : null}">
            @if (activeMoreLabel != null)
                <span>More Programs: ${activeMoreLabel}</span>
            @else
                <span>More Programs</span>
            @endif
            @template.layout.icon(name = "expand_more", extraClass = "sped-pivots-more__caret")
        </summary>
        <div class="b3c-pivots__menu" role="menu" aria-label="More Special Programs">
            @if (canViewEl)
                <a href="/special-programs/el" role="menuitem" aria-current="${"el".equals(activeKey) ? "page" : null}">English Learners</a>
            @endif
            @if (canViewPrograms)
                <a href="/special-programs/programs" role="menuitem" aria-current="${"programs".equals(activeKey) ? "page" : null}">Gifted &amp; Title I</a>
            @endif
            @if (canViewStability)
                <a href="/special-programs/stability" role="menuitem" aria-current="${"stability".equals(activeKey) ? "page" : null}">Stability Liaison</a>
            @endif
            @if (canViewMedicaid)
                <a href="/sped/medicaid" role="menuitem" aria-current="${"medicaid".equals(activeKey) ? "page" : null}">Medicaid / SBS</a>
            @endif
            @if (canViewMyReceipts)
                <a href="/sped/accommodations/my-receipts" role="menuitem" aria-current="${"my-receipts".equals(activeKey) ? "page" : null}">My Accommodations</a>
            @endif
            @if (canViewReceiptAudit)
                <a href="/sped/accommodations/audit" role="menuitem" aria-current="${"receipts-audit".equals(activeKey) ? "page" : null}">Read Receipts</a>
            @endif
            @if (canManageSettings)
                <a href="/sped/settings" role="menuitem" aria-current="${"settings".equals(activeKey) ? "page" : null}">Settings</a>
            @endif
        </div>
    </details>
@endif
