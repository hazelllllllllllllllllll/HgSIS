output "managed_instance_id" {
  value = azurerm_mssql_managed_instance.this.id
}

output "managed_instance_fqdn" {
  value = azurerm_mssql_managed_instance.this.fqdn
}

output "managed_instance_principal_id" {
  value = azurerm_mssql_managed_instance.this.identity[0].principal_id
}

output "failover_group_id" {
  value = length(azurerm_mssql_managed_instance_failover_group.this) > 0 ? azurerm_mssql_managed_instance_failover_group.this[0].id : ""
}
