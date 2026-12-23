variable "resource_group_name" {
  type = string
}

variable "location" {
  type = string
}

variable "name_prefix" {
  type = string
}

variable "vnet_address_prefix" {
  type = string
}

variable "gateway_subnet_prefix" {
  type = string
}

variable "apps_subnet_prefix" {
  type = string
}

variable "sql_mi_subnet_prefix" {
  type = string
}

variable "private_endpoints_subnet_prefix" {
  type = string
}

variable "key_vault_private_dns_zone_name" {
  type    = string
  default = "privatelink.vaultcore.azure.net"
}

variable "sql_private_dns_zone_name" {
  type    = string
  default = "sqlmi.hydrogen.internal"
}

variable "tags" {
  type    = map(string)
  default = {}
}
