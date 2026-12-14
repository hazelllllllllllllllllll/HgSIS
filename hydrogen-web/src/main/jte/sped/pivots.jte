@param String current
@param boolean canViewCaseload = false
@param boolean canViewCompliance = false
@param boolean canViewReferrals = false
@param boolean canViewMdr = false
@param boolean canViewServices = false
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
<%-- Special Programs module pivots (Phase 1 + Phase 2). Unpermitted pivots are omitted from the DOM. --%>
@if (canViewCaseload)
    @template.layout.pivot(label = "Caseload & Plans", href = "/sped", current = "caseload".equals(current))
@endif
@if (canViewCompliance)
    @template.layout.pivot(label = "Compliance & Clocks", href = "/sped/compliance", current = "compliance".equals(current))
@endif
@if (canViewReferrals)
    @template.layout.pivot(label = "Referrals & Evaluations", href = "/sped/referrals", current = "referrals".equals(current))
@endif
@if (canViewMdr)
    @template.layout.pivot(label = "MDR & Behavior", href = "/sped/mdr", current = "mdr".equals(current))
@endif
@if (canViewServices)
    @template.layout.pivot(label = "Service Logs", href = "/sped/services", current = "services".equals(current))
@endif
@if (canViewProgress)
    @template.layout.pivot(label = "Progress Reports", href = "/sped/progress", current = "progress".equals(current))
@endif
@if (canViewMedicaid)
    @template.layout.pivot(label = "Medicaid / SBS", href = "/sped/medicaid", current = "medicaid".equals(current))
@endif
