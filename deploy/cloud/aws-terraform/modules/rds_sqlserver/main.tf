# Hydrogen SIS — Multi-AZ Amazon RDS for SQL Server
# Strictly private (publicly_accessible = false), TCP 1433 allowed ONLY from ECS app security groups,
# ForceEncryption (rds.force_ssl = 1), KMS TDE, automated encrypted backups, and Secrets Manager master credentials.

locals {
  major_engine_version = join(".", slice(split(".", var.engine_version), 0, 2))
  parameter_family     = "${var.engine}-${local.major_engine_version}"
}

resource "aws_db_subnet_group" "this" {
  name        = "${var.name_prefix}-rds-isolated-subnets"
  description = "Isolated Multi-AZ DB subnet group for Hydrogen SIS SQL Server"
  subnet_ids  = var.isolated_db_subnet_ids

  tags = merge(var.tags, {
    Name = "${var.name_prefix}-rds-isolated-subnets"
  })
}

resource "aws_security_group" "rds" {
  name        = "${var.name_prefix}-rds-sqlserver-sg"
  description = "Allows TCP 1433 ONLY from Hydrogen SIS ECS Fargate app security groups."
  vpc_id      = var.vpc_id

  ingress {
    description     = "SQL Server TDS 1433 from Hydrogen ECS app tasks only"
    from_port       = 1433
    to_port         = 1433
    protocol        = "tcp"
    security_groups = var.app_security_group_ids
  }

  tags = merge(var.tags, {
    Name = "${var.name_prefix}-rds-sqlserver-sg"
  })
}

resource "aws_db_parameter_group" "force_encryption" {
  name        = "${var.name_prefix}-sqlserver-force-tls"
  family      = local.parameter_family
  description = "Enforces SQL Server ForceEncryption (rds.force_ssl = 1) for all TDS connections."

  parameter {
    name         = "rds.force_ssl"
    value        = "1"
    apply_method = "pending-reboot"
  }

  parameter {
    name         = "contained database authentication"
    value        = "0"
    apply_method = "immediate"
  }

  tags = var.tags
}

resource "aws_db_option_group" "tde" {
  name                     = "${var.name_prefix}-sqlserver-tde"
  option_group_description = "Enables KMS-backed Transparent Data Encryption (TDE) on RDS SQL Server."
  engine_name              = var.engine
  major_engine_version     = local.major_engine_version

  option {
    option_name = "TDE"
  }

  tags = var.tags
}

resource "aws_db_instance" "this" {
  identifier                            = "${var.name_prefix}-sqlserver"
  engine                                = var.engine
  engine_version                        = var.engine_version
  license_model                         = "license-included"
  instance_class                        = var.instance_class
  allocated_storage                     = var.allocated_storage
  max_allocated_storage                 = var.max_allocated_storage
  storage_type                          = "gp3"
  storage_encrypted                     = true
  kms_key_id                            = var.kms_key_arn
  multi_az                              = true
  publicly_accessible                   = false
  port                                  = 1433
  username                              = var.master_username
  manage_master_user_password           = true
  master_user_secret_kms_key_id         = var.kms_key_arn
  db_subnet_group_name                  = aws_db_subnet_group.this.name
  vpc_security_group_ids                = [aws_security_group.rds.id]
  parameter_group_name                  = aws_db_parameter_group.force_encryption.name
  option_group_name                     = aws_db_option_group.tde.name
  ca_cert_identifier                    = "rds-ca-rsa2048-g1"
  backup_retention_period               = var.backup_retention_period
  backup_window                         = "03:00-04:00"
  maintenance_window                    = "sun:05:00-sun:06:00"
  copy_tags_to_snapshot                 = true
  deletion_protection                   = true
  skip_final_snapshot                   = false
  final_snapshot_identifier             = "${var.name_prefix}-sqlserver-final"
  auto_minor_version_upgrade            = true
  enabled_cloudwatch_logs_exports       = ["error", "agent"]
  performance_insights_enabled          = true
  performance_insights_kms_key_id       = var.kms_key_arn
  performance_insights_retention_period = 7

  tags = merge(var.tags, {
    Name = "${var.name_prefix}-sqlserver"
  })
}
