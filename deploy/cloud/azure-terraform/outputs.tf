output "resource_group_name" {
  description = "Azure Resource Group hosting the Hydrogen SIS HA deployment."
  value       = azurerm_resource_group.this.name
}

output "gateway_public_ip" {
  description = "Zone-redundant public IPv4 address of the WAF_v2 Application Gateway."
  value       = module.waf_gateway.public_ip_address
}

output "gateway_subnet_cidr" {
  description = "Gateway subnet CIDR pinned into HYDROGEN_PROXY_TRUSTED_CIDRS."
  value       = module.network.gateway_subnet_cidr
}

output "sql_managed_instance_fqdn" {
  description = "Private FQDN of the Zone-Redundant Business Critical SQL Managed Instance."
  value       = module.sql_mi.managed_instance_fqdn
}

output "key_vault_uri" {
  description = "URI of the Premium HSM Key Vault."
  value       = module.keyvault.key_vault_uri
}

output "dr_envelope_kek_uri" {
  description = "Versioned HSM key URI for the hydrogen-dr envelope KEK."
  value       = module.keyvault.dr_envelope_kek_uri
}

output "web_internal_fqdn" {
  description = "Internal FQDN of the hydrogen-web Container App."
  value       = module.compute.web_app_fqdn
}

output "migrate_status_job_name" {
  description = "Pre-deploy Container Apps Job name executing db-migrate-status."
  value       = module.compute.migrate_status_job_name
}
