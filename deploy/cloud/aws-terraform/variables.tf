variable "aws_region" {
  description = "AWS region supporting at least 3 Availability Zones (for example us-east-2)."
  type        = string
  default     = "us-east-2"
}

variable "name_prefix" {
  description = "Resource naming prefix (lowercase letters, digits, hyphens)."
  type        = string
  default     = "hydrogen-prod"
}

variable "vpc_cidr" {
  description = "VPC IPv4 CIDR block."
  type        = string
  default     = "10.50.0.0/16"
}

variable "availability_zones" {
  description = "Three Availability Zones for Multi-AZ ALB, ECS Fargate, and RDS SQL Server."
  type        = list(string)
  default     = ["us-east-2a", "us-east-2b", "us-east-2c"]
}

variable "public_subnet_cidrs" {
  description = "Public ALB subnet CIDRs (pinned into HYDROGEN_PROXY_TRUSTED_CIDRS / hydrogen.proxy.trusted-cidrs)."
  type        = list(string)
  default     = ["10.50.1.0/24", "10.50.2.0/24", "10.50.3.0/24"]
}

variable "private_app_subnet_cidrs" {
  description = "Private ECS Fargate app subnet CIDRs."
  type        = list(string)
  default     = ["10.50.16.0/22", "10.50.20.0/22", "10.50.24.0/22"]
}

variable "isolated_db_subnet_cidrs" {
  description = "Isolated RDS SQL Server subnet CIDRs (zero internet or NAT egress)."
  type        = list(string)
  default     = ["10.50.48.0/24", "10.50.49.0/24", "10.50.50.0/24"]
}

variable "acm_certificate_arn" {
  description = "ACM TLS certificate ARN attached to the HTTPS 443 ALB listener."
  type        = string
}

variable "app_container_image" {
  description = "ECR OCI image URI for hydrogen-app (built from Dockerfile)."
  type        = string
}

variable "hub_container_image" {
  description = "Optional ECR OCI image URI for hydrogen-hub (built from Dockerfile.hub)."
  type        = string
  default     = ""
}

variable "enable_hub" {
  description = "Deploy the optional hydrogen-hub ECS Fargate service (HYDROGEN_ROLES=hub on port 8081)."
  type        = bool
  default     = false
}

variable "control_db_password_secret_arn" {
  description = "Secrets Manager ARN storing the hydrogen_control runtime DB password."
  type        = string
  sensitive   = true
}

variable "ops_db_password_secret_arn" {
  description = "Secrets Manager ARN storing the hydrogen_ops runtime DB password."
  type        = string
  sensitive   = true
}

variable "migrator_db_password_secret_arn" {
  description = "Secrets Manager ARN storing the db-migrate-status migrator DB password."
  type        = string
  sensitive   = true
}

variable "hub_db_password_secret_arn" {
  description = "Optional Secrets Manager ARN storing the hydrogen_county DB password for hydrogen-hub."
  type        = string
  default     = ""
  sensitive   = true
}

variable "db_instance_class" {
  description = "RDS for SQL Server instance class."
  type        = string
  default     = "db.m6i.2xlarge"
}

variable "db_engine" {
  description = "RDS SQL Server engine edition (sqlserver-ee or sqlserver-se)."
  type        = string
  default     = "sqlserver-ee"
}

variable "db_engine_version" {
  description = "RDS SQL Server major/minor engine version."
  type        = string
  default     = "16.00.4135.4.v1"
}

variable "db_allocated_storage" {
  description = "Initial RDS gp3 storage in GB."
  type        = number
  default     = 500
}

variable "db_max_allocated_storage" {
  description = "Autoscaling ceiling for RDS gp3 storage in GB."
  type        = number
  default     = 2000
}

variable "db_master_username" {
  description = "RDS master administrator username (password is AWS Secrets Manager-managed)."
  type        = string
  default     = "hydrogen_sqladmin"
}

variable "tags" {
  description = "Resource tags applied across all AWS resources."
  type        = map(string)
  default = {
    application = "hydrogen-sis"
    tier        = "production-ha"
    managed_by  = "terraform"
  }
}
