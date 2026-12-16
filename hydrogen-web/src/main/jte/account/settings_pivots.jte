@param String activeTab
@param boolean showAppearance = true
@template.layout.pivot(label = "Security & Sign-In", href = "/account/security", current = "security".equals(activeTab))
@if (showAppearance)
    @template.layout.pivot(label = "Appearance & Display", href = "/ui/appearance", current = "appearance".equals(activeTab))
@endif
