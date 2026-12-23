variable "name_prefix" {
  type = string
}

variable "vpc_id" {
  type = string
}

variable "isolated_db_subnet_ids" {
  type = list(string)
}

variable "app_security_group_ids" {
  type = list(string)
}

variable "kms_key_arn" {
  type = string
}

variable "engine" {
  type    = string
  default = "sqlserver-ee"
}

variable "engine_version" {
  type    = string
  default = "16.00.4135.4.v1"
}

variable "instance_class" {
  type    = string
  default = "db.m6i.2xlarge"
}

variable "allocated_storage" {
  type    = number
  default = 500
}

variable "max_allocated_storage" {
  type    = number
  default = 2000
}

variable "master_username" {
  type    = string
  default = "hydrogen_sqladmin"
}

variable "backup_retention_period" {
  type    = number
  default = 35
}

variable "tags" {
  type    = map(string)
  default = {}
}
