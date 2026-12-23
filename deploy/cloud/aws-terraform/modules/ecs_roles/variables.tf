variable "aws_region" {
  type = string
}

variable "name_prefix" {
  type = string
}

variable "private_app_subnet_ids" {
  type = list(string)
}

variable "public_subnet_cidrs" {
  type = list(string)
}

variable "ecs_security_group_id" {
  type = string
}

variable "rds_security_group_id" {
  type = string
}

variable "db_endpoint" {
  type = string
}

variable "kms_key_arn" {
  type = string
}

variable "web_target_group_arn" {
  type = string
}

variable "hub_target_group_arn" {
  type    = string
  default = ""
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

variable "control_db_password_secret_arn" {
  type      = string
  sensitive = true
}

variable "ops_db_password_secret_arn" {
  type      = string
  sensitive = true
}

variable "migrator_db_password_secret_arn" {
  type      = string
  sensitive = true
}

variable "hub_db_password_secret_arn" {
  type      = string
  default   = ""
  sensitive = true
}

variable "web_desired_count" {
  type    = number
  default = 3
}

variable "worker_desired_count" {
  type    = number
  default = 2
}

variable "reporting_desired_count" {
  type    = number
  default = 2
}

variable "hub_desired_count" {
  type    = number
  default = 2
}

variable "tags" {
  type    = map(string)
  default = {}
}
