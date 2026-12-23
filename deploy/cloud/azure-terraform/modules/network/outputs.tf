output "vnet_id" {
  value = azurerm_virtual_network.this.id
}

output "gateway_subnet_id" {
  value = azurerm_subnet.gateway.id
}

output "gateway_subnet_cidr" {
  value = var.gateway_subnet_prefix
}

output "apps_subnet_id" {
  value = azurerm_subnet.apps.id
}

output "sql_mi_subnet_id" {
  value = azurerm_subnet.sql_mi.id
}

output "private_endpoints_subnet_id" {
  value = azurerm_subnet.private_endpoints.id
}

output "key_vault_private_dns_zone_id" {
  value = azurerm_private_dns_zone.key_vault.id
}

output "sql_private_dns_zone_id" {
  value = azurerm_private_dns_zone.sql.id
}
