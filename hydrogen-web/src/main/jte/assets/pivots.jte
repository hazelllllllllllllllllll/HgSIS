@import org.hydrogen.domain.assets.AssetAccessService.DeskAccess
@param DeskAccess access
@param String current
<%-- Wave 7B top lower-case pivots for Assets: scan, inventory, repairs, withdrawals, sync, settings.
     Unpermitted pivots are omitted (never greyed out). --%>
@if (access.canKioskScan())
    @template.layout.pivot(label = "scan", href = "/assets/scan", current = "scan".equals(current))
@endif
@if (access.canDesk() || access.canManageCatalog())
    @template.layout.pivot(label = "inventory", href = "/assets/inventory", current = "inventory".equals(current))
@endif
@if (access.canManageRepairs())
    @template.layout.pivot(label = "repairs", href = "/assets/repairs", current = "repairs".equals(current))
@endif
@if (access.canWithdrawalClearance())
    @template.layout.pivot(label = "withdrawals", href = "/assets/withdrawals", current = "withdrawals".equals(current))
@endif
@if (access.canMdmSync())
    @template.layout.pivot(label = "sync", href = "/assets/sync", current = "sync".equals(current))
@endif
@if (access.canManageSettings())
    @template.layout.pivot(label = "settings", href = "/assets/settings", current = "settings".equals(current))
@endif
