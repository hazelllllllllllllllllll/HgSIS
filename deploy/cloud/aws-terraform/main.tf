terraform {
  required_version = ">= 1.7.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 5.70"
    }
  }
}

provider "aws" {
  region = var.aws_region

  default_tags {
    tags = var.tags
  }
}

module "vpc" {
  source = "./modules/vpc"

  aws_region               = var.aws_region
  name_prefix              = var.name_prefix
  vpc_cidr                 = var.vpc_cidr
  availability_zones       = var.availability_zones
  public_subnet_cidrs      = var.public_subnet_cidrs
  private_app_subnet_cidrs = var.private_app_subnet_cidrs
  isolated_db_subnet_cidrs = var.isolated_db_subnet_cidrs
  tags                     = var.tags
}

module "kms_kek" {
  source = "./modules/kms_kek"

  name_prefix = var.name_prefix
  tags        = var.tags
}

module "rds_sqlserver" {
  source = "./modules/rds_sqlserver"

  name_prefix            = var.name_prefix
  vpc_id                 = module.vpc.vpc_id
  isolated_db_subnet_ids = module.vpc.isolated_db_subnet_ids
  app_security_group_ids = [module.vpc.ecs_security_group_id]
  kms_key_arn            = module.kms_kek.kms_key_arn
  engine                 = var.db_engine
  engine_version         = var.db_engine_version
  instance_class         = var.db_instance_class
  allocated_storage      = var.db_allocated_storage
  max_allocated_storage  = var.db_max_allocated_storage
  master_username        = var.db_master_username
  tags                   = var.tags
}

module "alb_waf" {
  source = "./modules/alb_waf"

  name_prefix           = var.name_prefix
  vpc_id                = module.vpc.vpc_id
  public_subnet_ids     = module.vpc.public_subnet_ids
  ecs_security_group_id = module.vpc.ecs_security_group_id
  acm_certificate_arn   = var.acm_certificate_arn
  enable_hub            = var.enable_hub
  tags                  = var.tags
}

module "ecs_roles" {
  source = "./modules/ecs_roles"

  aws_region                      = var.aws_region
  name_prefix                     = var.name_prefix
  private_app_subnet_ids          = module.vpc.private_app_subnet_ids
  public_subnet_cidrs             = module.vpc.public_subnet_cidrs
  ecs_security_group_id           = module.vpc.ecs_security_group_id
  rds_security_group_id           = module.rds_sqlserver.db_security_group_id
  db_endpoint                     = module.rds_sqlserver.db_endpoint
  kms_key_arn                     = module.kms_kek.kms_key_arn
  web_target_group_arn            = module.alb_waf.web_target_group_arn
  hub_target_group_arn            = module.alb_waf.hub_target_group_arn
  app_container_image             = var.app_container_image
  hub_container_image             = var.hub_container_image
  enable_hub                      = var.enable_hub
  control_db_password_secret_arn  = var.control_db_password_secret_arn
  ops_db_password_secret_arn      = var.ops_db_password_secret_arn
  migrator_db_password_secret_arn = var.migrator_db_password_secret_arn
  hub_db_password_secret_arn      = var.hub_db_password_secret_arn
  tags                            = var.tags
}
