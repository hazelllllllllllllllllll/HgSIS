@param String current
@template.layout.pivot(label = "Roles & Permissions", href = "/district/roles", current = "roles".equals(current))
@template.layout.pivot(label = "OIDC & Portal SSO", href = "/district/security/sso", current = "sso".equals(current))
@template.layout.pivot(label = "SAML 2.0", href = "/district/security/saml", current = "saml".equals(current))
@template.layout.pivot(label = "District Passkeys", href = "/district/security/passkeys", current = "passkeys".equals(current))
@template.layout.pivot(label = "Custom Fields", href = "/district/custom-fields", current = "custom-fields".equals(current))
@template.layout.pivot(label = "AI Settings", href = "/district/ai-settings", current = "ai-settings".equals(current))
