variable "resource_group_name" {
  type = string
}

variable "location" {
  type = string
}

variable "name_prefix" {
  type = string
}

variable "gateway_subnet_id" {
  type = string
}

variable "gateway_identity_id" {
  type = string
}

variable "tls_certificate_key_vault_secret_id" {
  type      = string
  sensitive = true
}

variable "web_backend_fqdn" {
  type = string
}

variable "hub_backend_fqdn" {
  type    = string
  default = ""
}

variable "enforce_tls13_minimum" {
  type    = bool
  default = true
}

variable "tags" {
  type    = map(string)
  default = {}
}
