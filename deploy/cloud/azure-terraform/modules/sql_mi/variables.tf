variable "resource_group_name" {
  type = string
}

variable "location" {
  type = string
}

variable "name_prefix" {
  type = string
}

variable "sql_mi_subnet_id" {
  type = string
}

variable "private_endpoints_subnet_id" {
  type = string
}

variable "sql_private_dns_zone_id" {
  type = string
}

variable "administrator_login" {
  type = string
}

variable "administrator_password" {
  type      = string
  sensitive = true
}

variable "vcores" {
  type    = number
  default = 8
}

variable "storage_size_gb" {
  type    = number
  default = 512
}

variable "enable_failover_group" {
  type    = bool
  default = false
}

variable "partner_managed_instance_id" {
  type    = string
  default = ""
}

variable "enable_hub_database" {
  type    = bool
  default = false
}

variable "tags" {
  type    = map(string)
  default = {}
}
