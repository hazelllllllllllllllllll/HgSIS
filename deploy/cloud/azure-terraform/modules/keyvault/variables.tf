variable "resource_group_name" {
  type = string
}

variable "location" {
  type = string
}

variable "tenant_id" {
  type = string
}

variable "name_prefix" {
  type = string
}

variable "private_endpoints_subnet_id" {
  type = string
}

variable "key_vault_private_dns_zone_id" {
  type = string
}

variable "sql_mi_principal_id" {
  type    = string
  default = ""
}

variable "tags" {
  type    = map(string)
  default = {}
}
