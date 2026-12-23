@import org.hydrogen.web.ui.shell.UiShellContext
@param String activeTab
!{var t = UiShellContext.terminology();}
@template.layout.pivot(label = "Profile & Branding", href = "/district/settings", current = "profile".equals(activeTab))
@template.layout.pivot(label = "Buildings & " + t.buildingPlural(), href = "/district/settings/schools", current = "schools".equals(activeTab))
@template.layout.pivot(label = "Enabled Features", href = "/district/settings/modules", current = "modules".equals(activeTab))
@template.layout.pivot(label = "LMS Federation", href = "/district/settings/lms-federation", current = "federation".equals(activeTab))
