variable "location" {
  description = "Azure region supporting Availability Zones (for example eastus2 or centralus)."
  type        = string
  default     = "eastus2"
}

variable "name_prefix" {
  description = "Resource naming prefix (lowercase letters, digits, hyphens)."
  type        = string
  default     = "hydrogen-prod"
}

variable "vnet_address_prefix" {
  description = "VNet CIDR block."
  type        = string
  default     = "10.40.0.0/16"
}

variable "gateway_subnet_prefix" {
  description = "Application Gateway WAF_v2 subnet CIDR. Pinned into hydrogen.proxy.trusted-cidrs."
  type        = string
  default     = "10.40.1.0/24"
}

variable "apps_subnet_prefix" {
  description = "Delegated Container Apps environment subnet CIDR."
  type        = string
  default     = "10.40.16.0/21"
}

variable "sql_mi_subnet_prefix" {
  description = "Delegated SQL Managed Instance subnet CIDR."
  type        = string
  default     = "10.40.32.0/24"
}

variable "private_endpoints_subnet_prefix" {
  description = "Private Endpoints subnet CIDR for SQL MI and Key Vault."
  type        = string
  default     = "10.40.48.0/24"
}

variable "sql_admin_login" {
  description = "Azure SQL Managed Instance administrator login."
  type        = string
  default     = "hydrogen_sqladmin"
}

variable "sql_admin_password" {
  description = "Azure SQL Managed Instance administrator password (inject via TF_VAR_sql_admin_password or Vault)."
  type        = string
  sensitive   = true
}

variable "sql_vcores" {
  description = "Business Critical SQL MI vCore count."
  type        = number
  default     = 8
}

variable "sql_storage_size_gb" {
  description = "Business Critical SQL MI storage capacity in GB."
  type        = number
  default     = 512
}

variable "enable_sql_failover_group" {
  description = "Create a cross-region SQL MI failover group when partner_managed_instance_id is supplied."
  type        = bool
  default     = false
}

variable "partner_managed_instance_id" {
  description = "Secondary region SQL Managed Instance resource ID for failover group pairing."
  type        = string
  default     = ""
}

variable "app_container_image" {
  description = "OCI image reference for hydrogen-app (Dockerfile)."
  type        = string
}

variable "hub_container_image" {
  description = "Optional OCI image reference for hydrogen-hub (Dockerfile.hub)."
  type        = string
  default     = ""
}

variable "enable_hub" {
  description = "Deploy optional hydrogen-hub Container App (HYDROGEN_ROLES=hub on port 8081) and hydrogen_county DB."
  type        = bool
  default     = false
}

variable "tls_certificate_key_vault_secret_id" {
  description = "Key Vault secret URI for the Application Gateway HTTPS certificate."
  type        = string
  sensitive   = true
}

variable "enforce_tls13_minimum" {
  description = "When true, uses CustomV2 with TLSv1_3 minimum; when false, uses AppGwSslPolicy20220101S."
  type        = bool
  default     = true
}

variable "tags" {
  description = "Resource tags applied across all Azure resources."
  type        = map(string)
  default = {
    application = "hydrogen-sis"
    tier        = "production-ha"
    managed_by  = "terraform"
  }
}
