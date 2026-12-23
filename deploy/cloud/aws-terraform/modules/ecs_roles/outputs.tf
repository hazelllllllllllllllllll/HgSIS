output "ecs_cluster_name" {
  value = aws_ecs_cluster.this.name
}

output "ecs_cluster_arn" {
  value = aws_ecs_cluster.this.arn
}

output "web_service_name" {
  value = aws_ecs_service.web.name
}

output "worker_service_name" {
  value = aws_ecs_service.worker.name
}

output "reporting_service_name" {
  value = aws_ecs_service.reporting.name
}

output "hub_service_name" {
  value = length(aws_ecs_service.hub) > 0 ? aws_ecs_service.hub[0].name : ""
}

output "db_migrate_status_task_definition_arn" {
  value = aws_ecs_task_definition.db_migrate_status.arn
}
