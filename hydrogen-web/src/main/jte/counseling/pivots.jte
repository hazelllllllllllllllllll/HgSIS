@param String current
@param boolean canOpenCaseload = false
@param boolean canOpenEdp = false
@param boolean canOpenReferrals = false
@param boolean canOpenRules = false
<%-- Phase 1 Counseling pivots: caseload · edp · referrals · rules (Phase 2 inserts ews · mtss after caseload). --%>
@if (canOpenCaseload)
    @template.layout.pivot(label = "caseload", href = "/counseling", current = "caseload".equals(current))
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
