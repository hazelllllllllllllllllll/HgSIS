output "key_vault_id" {
  value = azurerm_key_vault.this.id
}

output "key_vault_uri" {
  value = azurerm_key_vault.this.vault_uri
}

output "dr_envelope_kek_uri" {
  value = azurerm_key_vault_key.dr_envelope_kek.versioned_id
}

output "sql_tde_kek_uri" {
  value = azurerm_key_vault_key.sql_tde_kek.versioned_id
}

output "app_identity_id" {
  value = azurerm_user_assigned_identity.app.id
}

output "app_identity_client_id" {
  value = azurerm_user_assigned_identity.app.client_id
}

output "gateway_identity_id" {
  value = azurerm_user_assigned_identity.gateway.id
}
