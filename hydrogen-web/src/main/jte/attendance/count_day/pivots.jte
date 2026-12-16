@param String activeTab
@param boolean canViewAudit = true
@param boolean showMyAttestations = true
@if (canViewAudit)
    @template.layout.pivot(label = "Audit Workbench", href = "/attendance/count-day", current = "workbench".equals(activeTab))
    @template.layout.pivot(label = "Teacher Attestations", href = "/attendance/count-day/attestations", current = "attestations".equals(activeTab))
@endif
@if (showMyAttestations)
    @template.layout.pivot(label = "Certify My Classes", href = "/attendance/count-day/my-attestations", current = "my_attestations".equals(activeTab))
@endif
