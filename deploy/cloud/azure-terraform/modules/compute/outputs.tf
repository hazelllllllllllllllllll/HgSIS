output "container_environment_id" {
  value = azurerm_container_app_environment.this.id
}

output "web_app_fqdn" {
  value = azurerm_container_app.web.ingress[0].fqdn
}

output "reporting_app_fqdn" {
  value = azurerm_container_app.reporting.ingress[0].fqdn
}

output "hub_app_fqdn" {
  value = length(azurerm_container_app.hub) > 0 ? azurerm_container_app.hub[0].ingress[0].fqdn : ""
}

output "migrate_status_job_name" {
  value = azurerm_container_app_job.db_migrate_status.name
}
