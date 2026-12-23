output "vpc_id" {
  description = "Multi-AZ VPC ID."
  value       = module.vpc.vpc_id
}

output "alb_dns_name" {
  description = "Public DNS name of the WAFv2-protected Application Load Balancer."
  value       = module.alb_waf.alb_dns_name
}

output "waf_web_acl_arn" {
  description = "Regional AWS WAFv2 Web ACL ARN associated with the ALB."
  value       = module.alb_waf.waf_web_acl_arn
}

output "rds_endpoint" {
  description = "Private Multi-AZ RDS for SQL Server endpoint address."
  value       = module.rds_sqlserver.db_endpoint
}

output "kms_kek_arn" {
  description = "AWS KMS CMK ARN wrapping the hydrogen-dr envelope KEK and RDS TDE."
  value       = module.kms_kek.kms_key_arn
}

output "ecs_cluster_name" {
  description = "ECS Fargate cluster name hosting web, worker, reporting, and optional hub services."
  value       = module.ecs_roles.ecs_cluster_name
}

output "db_migrate_status_task_definition_arn" {
  description = "Pre-deploy ECS task definition ARN executing db-migrate-status."
  value       = module.ecs_roles.db_migrate_status_task_definition_arn
}
