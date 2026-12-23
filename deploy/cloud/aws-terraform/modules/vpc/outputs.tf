output "vpc_id" {
  value = aws_vpc.this.id
}

output "public_subnet_ids" {
  value = aws_subnet.public[*].id
}

output "public_subnet_cidrs" {
  value = var.public_subnet_cidrs
}

output "private_app_subnet_ids" {
  value = aws_subnet.private_app[*].id
}

output "isolated_db_subnet_ids" {
  value = aws_subnet.isolated_db[*].id
}

output "ecs_security_group_id" {
  value = aws_security_group.ecs_app.id
}
