@param String current
@param boolean canOpenCaseload = false
@param boolean canOpenEws = false
@param boolean canOpenMtss = false
@param boolean canOpenEdp = false
@param boolean canOpenReferrals = false
@param boolean canOpenRules = false
<%-- Counseling module pivots in Wave 7B order: caseload · ews · mtss · edp · referrals · rules. --%>
@if (canOpenCaseload)
    @template.layout.pivot(label = "caseload", href = "/counseling", current = "caseload".equals(current))
@endif
@if (canOpenEws)
    @template.layout.pivot(label = "ews", href = "/counseling/ews", current = "ews".equals(current))
@endif
@if (canOpenMtss)
    @template.layout.pivot(label = "mtss", href = "/counseling/mtss", current = "mtss".equals(current))
@endif
@if (canOpenEdp)
    @template.layout.pivot(label = "edp", href = "/counseling/edp", current = "edp".equals(current))
@endif
@if (canOpenReferrals)
    @template.layout.pivot(label = "referrals", href = "/counseling/referrals", current = "referrals".equals(current))
@endif
@if (canOpenRules)
    @template.layout.pivot(label = "rules", href = "/counseling/rules", current = "rules".equals(current))
@endif
