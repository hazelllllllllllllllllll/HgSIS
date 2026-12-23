terraform {
  required_version = ">= 1.7.0"

  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.0"
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.6"
    }
  }
}

provider "azurerm" {
  features {
    key_vault {
      purge_soft_delete_on_destroy    = false
      recover_soft_deleted_key_vaults = true
    }
  }
}

data "azurerm_client_config" "current" {}

resource "azurerm_resource_group" "this" {
  name     = "${var.name_prefix}-rg"
  location = var.location
  tags     = var.tags
}

module "network" {
  source = "./modules/network"

  resource_group_name             = azurerm_resource_group.this.name
  location                        = azurerm_resource_group.this.location
  name_prefix                     = var.name_prefix
  vnet_address_prefix             = var.vnet_address_prefix
  gateway_subnet_prefix           = var.gateway_subnet_prefix
  apps_subnet_prefix              = var.apps_subnet_prefix
  sql_mi_subnet_prefix            = var.sql_mi_subnet_prefix
  private_endpoints_subnet_prefix = var.private_endpoints_subnet_prefix
  tags                            = var.tags
}

module "sql_mi" {
  source = "./modules/sql_mi"

  resource_group_name         = azurerm_resource_group.this.name
  location                    = azurerm_resource_group.this.location
  name_prefix                 = var.name_prefix
  sql_mi_subnet_id            = module.network.sql_mi_subnet_id
  private_endpoints_subnet_id = module.network.private_endpoints_subnet_id
  sql_private_dns_zone_id     = module.network.sql_private_dns_zone_id
  administrator_login         = var.sql_admin_login
  administrator_password      = var.sql_admin_password
  vcores                      = var.sql_vcores
  storage_size_gb             = var.sql_storage_size_gb
  enable_failover_group       = var.enable_sql_failover_group
  partner_managed_instance_id = var.partner_managed_instance_id
  enable_hub_database         = var.enable_hub
  tags                        = var.tags
}

module "keyvault" {
  source = "./modules/keyvault"

  resource_group_name           = azurerm_resource_group.this.name
  location                      = azurerm_resource_group.this.location
  tenant_id                     = data.azurerm_client_config.current.tenant_id
  name_prefix                   = var.name_prefix
  private_endpoints_subnet_id   = module.network.private_endpoints_subnet_id
  key_vault_private_dns_zone_id = module.network.key_vault_private_dns_zone_id
  sql_mi_principal_id           = module.sql_mi.managed_instance_principal_id
  tags                          = var.tags
}

module "compute" {
  source = "./modules/compute"

  resource_group_name    = azurerm_resource_group.this.name
  location               = azurerm_resource_group.this.location
  name_prefix            = var.name_prefix
  apps_subnet_id         = module.network.apps_subnet_id
  gateway_subnet_cidr    = module.network.gateway_subnet_cidr
  sql_mi_fqdn            = module.sql_mi.managed_instance_fqdn
  key_vault_uri          = module.keyvault.key_vault_uri
  dr_envelope_kek_uri    = module.keyvault.dr_envelope_kek_uri
  app_identity_id        = module.keyvault.app_identity_id
  app_identity_client_id = module.keyvault.app_identity_client_id
  app_container_image    = var.app_container_image
  hub_container_image    = var.hub_container_image
  enable_hub             = var.enable_hub
  tags                   = var.tags
}

module "waf_gateway" {
  source = "./modules/waf_gateway"

  resource_group_name                 = azurerm_resource_group.this.name
  location                            = azurerm_resource_group.this.location
  name_prefix                         = var.name_prefix
  gateway_subnet_id                   = module.network.gateway_subnet_id
  gateway_identity_id                 = module.keyvault.gateway_identity_id
  tls_certificate_key_vault_secret_id = var.tls_certificate_key_vault_secret_id
  web_backend_fqdn                    = module.compute.web_app_fqdn
  hub_backend_fqdn                    = module.compute.hub_app_fqdn
  enforce_tls13_minimum               = var.enforce_tls13_minimum
  tags                                = var.tags
}
