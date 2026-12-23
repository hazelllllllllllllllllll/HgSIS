variable "resource_group_name" {
  type = string
}

variable "location" {
  type = string
}

variable "name_prefix" {
  type = string
}

variable "apps_subnet_id" {
  type = string
}

variable "gateway_subnet_cidr" {
  type = string
}

variable "sql_mi_fqdn" {
  type = string
}

variable "key_vault_uri" {
  type = string
}

variable "dr_envelope_kek_uri" {
  type = string
}

variable "app_identity_id" {
  type = string
}

variable "app_identity_client_id" {
  type = string
}

variable "app_container_image" {
  type = string
}

variable "hub_container_image" {
  type    = string
  default = ""
}

variable "enable_hub" {
  type    = bool
  default = false
}

variable "control_db_username" {
  type    = string
  default = "hydrogen_control"
}

variable "ops_db_username" {
  type    = string
  default = "hydrogen_ops"
}

variable "migrator_db_username" {
  type    = string
  default = "hydrogen_migrator"
}

variable "hub_db_username" {
  type    = string
  default = "hydrogen_hub"
}

variable "tags" {
  type    = map(string)
  default = {}
}
