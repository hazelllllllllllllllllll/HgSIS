@import org.hydrogen.domain.fees.FeeAccessService.DeskAccess
@param DeskAccess desk
@param String activePivot
@if (desk.canCollectDesk() || desk.canViewAccounts())
    @template.layout.pivot(label = "Desk", href = "/fees/desk", current = "desk".equals(activePivot))
@endif
@if (desk.canViewAccounts() || desk.canSendReminders())
    @template.layout.pivot(
        label = "Accounts",
        href = desk.canViewAccounts() ? "/fees/accounts" : "/fees/accounts/reminders",
        current = "accounts".equals(activePivot))
@endif
@if (desk.canOpenDrawersTab())
    @template.layout.pivot(label = "Drawers", href = "/fees/drawers", current = "drawers".equals(activePivot))
@endif
@if (desk.canOpenAthleticsTab())
    @template.layout.pivot(label = "Athletics", href = "/fees/athletics", current = "athletics".equals(activePivot))
@endif
@if (desk.canManageCatalog() || desk.canAssessCharges())
    @template.layout.pivot(label = "Catalog", href = "/fees/catalog", current = "catalog".equals(activePivot))
@endif
@if (desk.canOpenWaiversTab())
    @template.layout.pivot(label = "Waivers", href = "/fees/waivers", current = "waivers".equals(activePivot))
@endif
@if (desk.canExportGl())
    @template.layout.pivot(label = "GL & reports", href = "/fees/gl", current = "gl".equals(activePivot))
@endif
@if (desk.canOpenSettingsTab())
    @template.layout.pivot(
        label = "Settings",
        href = desk.canManageCatalog() ? "/fees/settings" : "/fees/settings/gateways",
        current = "settings".equals(activePivot))
@endif
