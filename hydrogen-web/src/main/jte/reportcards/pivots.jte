@param String current
@param long schoolId = 0L
@param boolean canBulkPrint = false
@param boolean canConfigure = false
!{String suffix = schoolId > 0 ? "?schoolId=" + schoolId : "";}
@template.layout.pivot(label = "publish", href = "/report-cards" + suffix, current = "publish".equals(current))
@if (canBulkPrint)
    @template.layout.pivot(label = "bulk print", href = "/report-cards/bulk-print" + suffix, current = "bulk print".equals(current))
@endif
@if (canConfigure)
    @template.layout.pivot(label = "settings", href = "/report-cards/settings" + suffix, current = "settings".equals(current))
@endif
