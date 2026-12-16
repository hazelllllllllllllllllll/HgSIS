@import org.hydrogen.domain.assets.AssetAccessService.DeskAccess
@param DeskAccess access
@param String current
@param Long schoolId = null
!{
    Long effectiveSchoolId = schoolId;
    if (effectiveSchoolId == null) {
        var reqAttrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (reqAttrs instanceof org.springframework.web.context.request.ServletRequestAttributes sra) {
            String raw = sra.getRequest().getParameter("schoolId");
            if (raw != null && !raw.isBlank()) {
                try {
                    long parsed = Long.parseLong(raw.trim());
                    if (parsed > 0) {
                        effectiveSchoolId = parsed;
                    }
                } catch (NumberFormatException ignored) {
                    // Ignore malformed schoolId query parameter.
                }
            }
        }
    }
    String schoolQs = effectiveSchoolId != null ? "?schoolId=" + effectiveSchoolId : "";
}
<%-- Wave 7B top lower-case pivots for Assets: scan, inventory, repairs, withdrawals, sync, settings.
     Unpermitted pivots are omitted (never greyed out). Preserves active ?schoolId= across tabs. --%>
@if (access.canKioskScan())
    @template.layout.pivot(label = "Scan", href = "/assets/scan" + schoolQs, current = "scan".equals(current))
@endif
@if (access.canDesk() || access.canManageCatalog())
    @template.layout.pivot(label = "Inventory", href = "/assets/inventory" + schoolQs, current = "inventory".equals(current))
@endif
@if (access.canManageRepairs())
    @template.layout.pivot(label = "Repairs", href = "/assets/repairs" + schoolQs, current = "repairs".equals(current))
@endif
@if (access.canWithdrawalClearance())
    @template.layout.pivot(label = "Withdrawals", href = "/assets/withdrawals" + schoolQs, current = "withdrawals".equals(current))
@endif
@if (access.canMdmSync())
    @template.layout.pivot(label = "Sync", href = "/assets/sync" + schoolQs, current = "sync".equals(current))
@endif
@if (access.canManageSettings())
    @template.layout.pivot(label = "Settings", href = "/assets/settings" + schoolQs, current = "settings".equals(current))
@endif
