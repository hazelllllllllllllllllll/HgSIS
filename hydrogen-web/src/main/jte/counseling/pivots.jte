@param String current
@param boolean canOpenCaseload = false
@param boolean canOpenEws = false
@param boolean canOpenMtss = false
@param boolean canOpenEdp = false
@param boolean canOpenReferrals = false
@param boolean canOpenRules = false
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
<%-- Counseling module pivots in Wave 7B order: caseload · ews · mtss · edp · referrals · rules.
     Preserves active ?schoolId= across tabs. --%>
@if (canOpenCaseload)
    @template.layout.pivot(label = "Caseload", href = "/counseling" + schoolQs, current = "caseload".equals(current))
@endif
@if (canOpenEws)
    @template.layout.pivot(label = "EWS", href = "/counseling/ews" + schoolQs, current = "ews".equals(current))
@endif
@if (canOpenMtss)
    @template.layout.pivot(label = "MTSS", href = "/counseling/mtss" + schoolQs, current = "mtss".equals(current))
    @template.layout.pivot(label = "Groups", href = "/counseling/mtss/groups" + schoolQs, current = "groups".equals(current))
@endif
@if (canOpenEdp)
    @template.layout.pivot(label = "EDP", href = "/counseling/edp" + schoolQs, current = "edp".equals(current))
@endif
@if (canOpenReferrals)
    @template.layout.pivot(label = "Referrals", href = "/counseling/referrals" + schoolQs, current = "referrals".equals(current))
@endif
@if (canOpenRules)
    @template.layout.pivot(label = "Rules", href = "/counseling/rules" + schoolQs, current = "rules".equals(current))
@endif
