@param String current
@param long schoolId = 0L
@param boolean canBulkPrint = false
@param boolean canConfigure = false
!{String suffix = schoolId > 0 ? "?schoolId=" + schoolId : "";}
@template.layout.pivot(label = "Publish", href = "/report-cards" + suffix, current = "publish".equalsIgnoreCase(current))
@if (canBulkPrint)
    @template.layout.pivot(label = "Bulk print", href = "/report-cards/bulk-print" + suffix, current = "bulk print".equalsIgnoreCase(current))
@endif
