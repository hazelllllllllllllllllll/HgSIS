# Hydrogen SIS — Multi-AZ ECS Fargate Role-Split Services (web, worker, reporting, optional hub)
# Zero-downtime rolling upgrades (100% min healthy / 200% max), /healthz probes,
# HYDROGEN_PROXY_TRUSTED_CIDRS pinned to ALB subnets, Secrets Manager secret refs,
# and dedicated pre-deploy db-migrate-status task definition.

locals {
  control_jdbc_url = "jdbc:sqlserver://${var.db_endpoint}:1433;databaseName=hydrogen_control;encrypt=true;trustServerCertificate=false"
  ops_jdbc_url     = "jdbc:sqlserver://${var.db_endpoint}:1433;databaseName=hydrogen_ops;encrypt=true;trustServerCertificate=false"
  county_jdbc_url  = "jdbc:sqlserver://${var.db_endpoint}:1433;databaseName=hydrogen_county;encrypt=true;trustServerCertificate=false"
  trusted_cidrs    = join(",", var.public_subnet_cidrs)

  common_environment = [
    {
      name  = "SERVER_PORT"
      value = "8080"
    },
    {
      name  = "HYDROGEN_TENANCY_MODE"
      value = "multi"
    },
    {
      name  = "HYDROGEN_SQL_URL"
      value = local.control_jdbc_url
    },
    {
      name  = "HYDROGEN_PROXY_TRUSTED_CIDRS"
      value = local.trusted_cidrs
    },
    {
      name  = "HYDROGEN_TENANCY_MULTI_CONTROL_JDBC_URL"
      value = local.control_jdbc_url
    },
    {
      name  = "HYDROGEN_TENANCY_MULTI_CONTROL_USERNAME"
      value = var.control_db_username
    },
    {
      name  = "HYDROGEN_TENANCY_MULTI_OPS_JDBC_URL"
      value = local.ops_jdbc_url
    },
    {
      name  = "HYDROGEN_TENANCY_MULTI_OPS_USERNAME"
      value = var.ops_db_username
    },
    {
      name  = "HYDROGEN_DR_KMS_KEY_ARN"
      value = var.kms_key_arn
    }
  ]

  common_secrets = [
    {
      name      = "HYDROGEN_TENANCY_MULTI_CONTROL_PASSWORD"
      valueFrom = var.control_db_password_secret_arn
    },
    {
      name      = "HYDROGEN_TENANCY_MULTI_OPS_PASSWORD"
      valueFrom = var.ops_db_password_secret_arn
    }
  ]

  app_secret_arns = compact([
    var.control_db_password_secret_arn,
    var.ops_db_password_secret_arn,
    var.migrator_db_password_secret_arn,
    var.hub_db_password_secret_arn
  ])
}

resource "aws_security_group_rule" "ecs_egress_rds_1433" {
  type                     = "egress"
  from_port                = 1433
  to_port                  = 1433
  protocol                 = "tcp"
  security_group_id        = var.ecs_security_group_id
  source_security_group_id = var.rds_security_group_id
  description              = "Allow Hydrogen ECS tasks to reach Multi-AZ RDS SQL Server on TCP 1433"
}

resource "aws_cloudwatch_log_group" "ecs" {
  name              = "/ecs/${var.name_prefix}-hydrogen"
  retention_in_days = 90
  kms_key_id        = var.kms_key_arn
  tags              = var.tags
}

resource "aws_ecs_cluster" "this" {
  name = "${var.name_prefix}-cluster"

  setting {
    name  = "containerInsights"
    value = "enabled"
  }

  tags = var.tags
}

resource "aws_ecs_cluster_capacity_providers" "this" {
  cluster_name       = aws_ecs_cluster.this.name
  capacity_providers = ["FARGATE", "FARGATE_SPOT"]

  default_capacity_provider_strategy {
    capacity_provider = "FARGATE"
    weight            = 1
    base              = 2
  }
}

data "aws_iam_policy_document" "ecs_assume_role" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["ecs-tasks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "execution" {
  name               = "${var.name_prefix}-ecs-execution-role"
  assume_role_policy = data.aws_iam_policy_document.ecs_assume_role.json
  tags               = var.tags
}

resource "aws_iam_role_policy_attachment" "execution_managed" {
  role       = aws_iam_role.execution.name
  policy_arn = "arn:aws:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy"
}

data "aws_iam_policy_document" "execution_secrets" {
  statement {
    effect    = "Allow"
    actions   = ["secretsmanager:GetSecretValue"]
    resources = local.app_secret_arns
  }

  statement {
    effect    = "Allow"
    actions   = ["kms:Decrypt"]
    resources = [var.kms_key_arn]
  }
}

resource "aws_iam_role_policy" "execution_secrets" {
  name   = "${var.name_prefix}-ecs-execution-secrets"
  role   = aws_iam_role.execution.id
  policy = data.aws_iam_policy_document.execution_secrets.json
}

resource "aws_iam_role" "task" {
  name               = "${var.name_prefix}-ecs-task-role"
  assume_role_policy = data.aws_iam_policy_document.ecs_assume_role.json
  tags               = var.tags
}

data "aws_iam_policy_document" "task_kms_dr" {
  statement {
    sid    = "HydrogenDrEnvelopeKek"
    effect = "Allow"
    actions = [
      "kms:Encrypt",
      "kms:Decrypt",
      "kms:GenerateDataKey",
      "kms:DescribeKey"
    ]
    resources = [var.kms_key_arn]
  }
}

resource "aws_iam_role_policy" "task_kms_dr" {
  name   = "${var.name_prefix}-ecs-task-kms-dr"
  role   = aws_iam_role.task.id
  policy = data.aws_iam_policy_document.task_kms_dr.json
}

resource "aws_ecs_task_definition" "web" {
  family                   = "${var.name_prefix}-web"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "1024"
  memory                   = "2048"
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.task.arn

  container_definitions = jsonencode([
    {
      name      = "hydrogen-web"
      image     = var.app_container_image
      essential = true
      portMappings = [
        {
          containerPort = 8080
          protocol      = "tcp"
        }
      ]
      environment = concat(local.common_environment, [
        {
          name  = "HYDROGEN_ROLES"
          value = "web"
        }
      ])
      secrets = local.common_secrets
      healthCheck = {
        command     = ["CMD-SHELL", "curl -fsS -o /dev/null http://127.0.0.1:8080/healthz || exit 1"]
        interval    = 15
        timeout     = 5
        retries     = 3
        startPeriod = 60
      }
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.ecs.name
          "awslogs-region"        = var.aws_region
          "awslogs-stream-prefix" = "web"
        }
      }
    }
  ])

  tags = var.tags
}

resource "aws_ecs_service" "web" {
  name                               = "${var.name_prefix}-web"
  cluster                            = aws_ecs_cluster.this.id
  task_definition                    = aws_ecs_task_definition.web.arn
  desired_count                      = var.web_desired_count
  launch_type                        = "FARGATE"
  deployment_minimum_healthy_percent = 100
  deployment_maximum_percent         = 200
  health_check_grace_period_seconds  = 60

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  network_configuration {
    subnets          = var.private_app_subnet_ids
    security_groups  = [var.ecs_security_group_id]
    assign_public_ip = false
  }

  load_balancer {
    target_group_arn = var.web_target_group_arn
    container_name   = "hydrogen-web"
    container_port   = 8080
  }

  tags = var.tags
}

resource "aws_ecs_task_definition" "worker" {
  family                   = "${var.name_prefix}-worker"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "1024"
  memory                   = "2048"
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.task.arn

  container_definitions = jsonencode([
    {
      name      = "hydrogen-worker"
      image     = var.app_container_image
      essential = true
      environment = concat(local.common_environment, [
        {
          name  = "HYDROGEN_ROLES"
          value = "worker"
        }
      ])
      secrets = local.common_secrets
      healthCheck = {
        command     = ["CMD-SHELL", "curl -fsS -o /dev/null http://127.0.0.1:8080/healthz || exit 1"]
        interval    = 30
        timeout     = 5
        retries     = 3
        startPeriod = 60
      }
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.ecs.name
          "awslogs-region"        = var.aws_region
          "awslogs-stream-prefix" = "worker"
        }
      }
    }
  ])

  tags = var.tags
}

resource "aws_ecs_service" "worker" {
  name                               = "${var.name_prefix}-worker"
  cluster                            = aws_ecs_cluster.this.id
  task_definition                    = aws_ecs_task_definition.worker.arn
  desired_count                      = var.worker_desired_count
  launch_type                        = "FARGATE"
  deployment_minimum_healthy_percent = 100
  deployment_maximum_percent         = 200

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  network_configuration {
    subnets          = var.private_app_subnet_ids
    security_groups  = [var.ecs_security_group_id]
    assign_public_ip = false
  }

  tags = var.tags
}

resource "aws_ecs_task_definition" "reporting" {
  family                   = "${var.name_prefix}-reporting"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "2048"
  memory                   = "4096"
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.task.arn

  container_definitions = jsonencode([
    {
      name      = "hydrogen-reporting"
      image     = var.app_container_image
      essential = true
      environment = concat(local.common_environment, [
        {
          name  = "HYDROGEN_ROLES"
          value = "reporting"
        }
      ])
      secrets = local.common_secrets
      healthCheck = {
        command     = ["CMD-SHELL", "curl -fsS -o /dev/null http://127.0.0.1:8080/healthz || exit 1"]
        interval    = 30
        timeout     = 5
        retries     = 3
        startPeriod = 60
      }
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.ecs.name
          "awslogs-region"        = var.aws_region
          "awslogs-stream-prefix" = "reporting"
        }
      }
    }
  ])

  tags = var.tags
}

resource "aws_ecs_service" "reporting" {
  name                               = "${var.name_prefix}-reporting"
  cluster                            = aws_ecs_cluster.this.id
  task_definition                    = aws_ecs_task_definition.reporting.arn
  desired_count                      = var.reporting_desired_count
  launch_type                        = "FARGATE"
  deployment_minimum_healthy_percent = 100
  deployment_maximum_percent         = 200

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  network_configuration {
    subnets          = var.private_app_subnet_ids
    security_groups  = [var.ecs_security_group_id]
    assign_public_ip = false
  }

  tags = var.tags
}

resource "aws_ecs_task_definition" "hub" {
  count                    = var.enable_hub && var.hub_container_image != "" ? 1 : 0
  family                   = "${var.name_prefix}-hub"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "512"
  memory                   = "1024"
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.task.arn

  container_definitions = jsonencode([
    {
      name      = "hydrogen-hub"
      image     = var.hub_container_image
      essential = true
      portMappings = [
        {
          containerPort = 8081
          protocol      = "tcp"
        }
      ]
      environment = [
        {
          name  = "SERVER_PORT"
          value = "8081"
        },
        {
          name  = "HYDROGEN_ROLES"
          value = "hub"
        },
        {
          name  = "HYDROGEN_PROXY_TRUSTED_CIDRS"
          value = local.trusted_cidrs
        },
        {
          name  = "HYDROGEN_HUB_DB_JDBC_URL"
          value = local.county_jdbc_url
        },
        {
          name  = "HYDROGEN_HUB_DB_USERNAME"
          value = var.hub_db_username
        }
      ]
      secrets = [
        {
          name      = "HYDROGEN_HUB_DB_PASSWORD"
          valueFrom = var.hub_db_password_secret_arn
        }
      ]
      healthCheck = {
        command     = ["CMD-SHELL", "curl -fsS -o /dev/null http://127.0.0.1:8081/healthz || exit 1"]
        interval    = 15
        timeout     = 5
        retries     = 3
        startPeriod = 60
      }
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.ecs.name
          "awslogs-region"        = var.aws_region
          "awslogs-stream-prefix" = "hub"
        }
      }
    }
  ])

  tags = var.tags
}

resource "aws_ecs_service" "hub" {
  count                              = var.enable_hub && var.hub_container_image != "" ? 1 : 0
  name                               = "${var.name_prefix}-hub"
  cluster                            = aws_ecs_cluster.this.id
  task_definition                    = aws_ecs_task_definition.hub[0].arn
  desired_count                      = var.hub_desired_count
  launch_type                        = "FARGATE"
  deployment_minimum_healthy_percent = 100
  deployment_maximum_percent         = 200
  health_check_grace_period_seconds  = 60

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  network_configuration {
    subnets          = var.private_app_subnet_ids
    security_groups  = [var.ecs_security_group_id]
    assign_public_ip = false
  }

  load_balancer {
    target_group_arn = var.hub_target_group_arn
    container_name   = "hydrogen-hub"
    container_port   = 8081
  }

  tags = var.tags
}

# Dedicated pre-deploy schema verification gate (exits 0 when current, 1 on pending/failed migrations).
resource "aws_ecs_task_definition" "db_migrate_status" {
  family                   = "${var.name_prefix}-db-migrate-status"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "512"
  memory                   = "1024"
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.task.arn

  container_definitions = jsonencode([
    {
      name      = "db-migrate-status"
      image     = var.app_container_image
      essential = true
      command = [
        "java",
        "-jar",
        "/app/hydrogen-app.jar",
        "db-migrate-status",
        "--url",
        local.control_jdbc_url,
        "--user",
        var.migrator_db_username,
        "--password-env",
        "HYDROGEN_MIGRATOR_PASSWORD",
        "--json"
      ]
      environment = [
        {
          name  = "HYDROGEN_SQL_URL"
          value = local.control_jdbc_url
        }
      ]
      secrets = [
        {
          name      = "HYDROGEN_MIGRATOR_PASSWORD"
          valueFrom = var.migrator_db_password_secret_arn
        }
      ]
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = aws_cloudwatch_log_group.ecs.name
          "awslogs-region"        = var.aws_region
          "awslogs-stream-prefix" = "db-migrate-status"
        }
      }
    }
  ])

  tags = var.tags
}
