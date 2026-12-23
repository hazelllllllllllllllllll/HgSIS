# Hydrogen SIS — Zone-Redundant Azure SQL Managed Instance (Business Critical)
# Private-only data endpoint, encrypted automated backups, optional failover group, and Private Endpoint.

resource "random_string" "sql_suffix" {
  length  = 6
  special = false
  upper   = false
}

resource "azurerm_mssql_managed_instance" "this" {
  name                         = substr("${var.name_prefix}-sqlmi-${random_string.sql_suffix.result}", 0, 40)
  resource_group_name          = var.resource_group_name
  location                     = var.location
  subnet_id                    = var.sql_mi_subnet_id
  sku_name                     = "BC_Gen5"
  vcores                       = var.vcores
  storage_size_in_gb           = var.storage_size_gb
  license_type                 = "LicenseIncluded"
  administrator_login          = var.administrator_login
  administrator_login_password = var.administrator_password
  zone_redundant_enabled       = true
  public_data_endpoint_enabled = false
  proxy_override               = "Proxy"
  minimum_tls_version          = "1.2"
  storage_account_type         = "GRS"
  tags                         = var.tags

  identity {
    type = "SystemAssigned"
  }
}

resource "azurerm_mssql_managed_database" "control" {
  name                      = "hydrogen_control"
  managed_instance_id       = azurerm_mssql_managed_instance.this.id
  short_term_retention_days = 35
}

resource "azurerm_mssql_managed_database" "ops" {
  name                      = "hydrogen_ops"
  managed_instance_id       = azurerm_mssql_managed_instance.this.id
  short_term_retention_days = 35
}

resource "azurerm_mssql_managed_database" "county" {
  count                     = var.enable_hub_database ? 1 : 0
  name                      = "hydrogen_county"
  managed_instance_id       = azurerm_mssql_managed_instance.this.id
  short_term_retention_days = 35
}

resource "azurerm_mssql_managed_instance_failover_group" "this" {
  count                                     = var.enable_failover_group && var.partner_managed_instance_id != "" ? 1 : 0
  name                                      = "${var.name_prefix}-sqlmi-fog"
  location                                  = var.location
  managed_instance_id                       = azurerm_mssql_managed_instance.this.id
  partner_managed_instance_id               = var.partner_managed_instance_id
  readonly_endpoint_failover_policy_enabled = true

  read_write_endpoint_failover_policy {
    mode          = "Automatic"
    grace_minutes = 60
  }
}

resource "azurerm_private_endpoint" "this" {
  name                = "${var.name_prefix}-pe-sqlmi"
  location            = var.location
  resource_group_name = var.resource_group_name
  subnet_id           = var.private_endpoints_subnet_id
  tags                = var.tags

  private_service_connection {
    name                           = "${var.name_prefix}-plsc-sqlmi"
    private_connection_resource_id = azurerm_mssql_managed_instance.this.id
    subresource_names              = ["managedInstance"]
    is_manual_connection           = false
  }

  private_dns_zone_group {
    name                 = "default"
    private_dns_zone_ids = [var.sql_private_dns_zone_id]
  }
}
