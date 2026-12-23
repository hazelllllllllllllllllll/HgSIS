# Hydrogen SIS — Role-Split Multi-AZ Azure Container Apps (web, worker, reporting, optional hub)
# Enforces /healthz readiness/liveness probes, HYDROGEN_PROXY_TRUSTED_CIDRS pinned to gateway subnet,
# Key Vault secret references via Managed Identity, zero-downtime rolling revisions, and db-migrate-status job.

locals {
  control_jdbc_url = "jdbc:sqlserver://${var.sql_mi_fqdn}:1433;databaseName=hydrogen_control;encrypt=true;trustServerCertificate=false"
  ops_jdbc_url     = "jdbc:sqlserver://${var.sql_mi_fqdn}:1433;databaseName=hydrogen_ops;encrypt=true;trustServerCertificate=false"
  county_jdbc_url  = "jdbc:sqlserver://${var.sql_mi_fqdn}:1433;databaseName=hydrogen_county;encrypt=true;trustServerCertificate=false"

  common_env = [
    {
      name  = "SERVER_PORT"
      value = "8080"
    },
    {
      name  = "AZURE_CLIENT_ID"
      value = var.app_identity_client_id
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
      value = var.gateway_subnet_cidr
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
      name  = "HYDROGEN_DR_KEK_URI"
      value = var.dr_envelope_kek_uri
    }
  ]
}

resource "azurerm_log_analytics_workspace" "this" {
  name                = "${var.name_prefix}-law"
  location            = var.location
  resource_group_name = var.resource_group_name
  sku                 = "PerGB2018"
  retention_in_days   = 90
  tags                = var.tags
}

resource "azurerm_container_app_environment" "this" {
  name                           = "${var.name_prefix}-cae"
  location                       = var.location
  resource_group_name            = var.resource_group_name
  log_analytics_workspace_id     = azurerm_log_analytics_workspace.this.id
  infrastructure_subnet_id       = var.apps_subnet_id
  internal_load_balancer_enabled = true
  zone_redundancy_enabled        = true
  tags                           = var.tags
}

resource "azurerm_container_app" "web" {
  name                         = "${var.name_prefix}-web"
  container_app_environment_id = azurerm_container_app_environment.this.id
  resource_group_name          = var.resource_group_name
  revision_mode                = "Multiple"
  tags                         = var.tags

  identity {
    type         = "UserAssigned"
    identity_ids = [var.app_identity_id]
  }

  secret {
    name                = "control-db-password"
    key_vault_secret_id = "${var.key_vault_uri}secrets/hydrogen-control-db-password"
    identity            = var.app_identity_id
  }

  secret {
    name                = "ops-db-password"
    key_vault_secret_id = "${var.key_vault_uri}secrets/hydrogen-ops-db-password"
    identity            = var.app_identity_id
  }

  ingress {
    external_enabled           = false
    target_port                = 8080
    transport                  = "http"
    allow_insecure_connections = true

    traffic_weight {
      latest_revision = true
      percentage      = 100
    }
  }

  template {
    min_replicas                     = 2
    max_replicas                     = 10
    termination_grace_period_seconds = 30

    container {
      name   = "hydrogen-web"
      image  = var.app_container_image
      cpu    = 1.0
      memory = "2Gi"

      env {
        name  = "HYDROGEN_ROLES"
        value = "web"
      }

      dynamic "env" {
        for_each = local.common_env
        content {
          name  = env.value.name
          value = env.value.value
        }
      }

      env {
        name        = "HYDROGEN_TENANCY_MULTI_CONTROL_PASSWORD"
        secret_name = "control-db-password"
      }

      env {
        name        = "HYDROGEN_TENANCY_MULTI_OPS_PASSWORD"
        secret_name = "ops-db-password"
      }

      startup_probe {
        transport               = "HTTP"
        port                    = 8080
        path                    = "/healthz"
        interval_seconds        = 10
        failure_count_threshold = 12
      }

      readiness_probe {
        transport               = "HTTP"
        port                    = 8080
        path                    = "/healthz"
        interval_seconds        = 10
        timeout                 = 5
        failure_count_threshold = 3
      }

      liveness_probe {
        transport               = "HTTP"
        port                    = 8080
        path                    = "/healthz"
        interval_seconds        = 30
        timeout                 = 5
        failure_count_threshold = 3
      }
    }
  }
}

resource "azurerm_container_app" "worker" {
  name                         = "${var.name_prefix}-worker"
  container_app_environment_id = azurerm_container_app_environment.this.id
  resource_group_name          = var.resource_group_name
  revision_mode                = "Multiple"
  tags                         = var.tags

  identity {
    type         = "UserAssigned"
    identity_ids = [var.app_identity_id]
  }

  secret {
    name                = "control-db-password"
    key_vault_secret_id = "${var.key_vault_uri}secrets/hydrogen-control-db-password"
    identity            = var.app_identity_id
  }

  secret {
    name                = "ops-db-password"
    key_vault_secret_id = "${var.key_vault_uri}secrets/hydrogen-ops-db-password"
    identity            = var.app_identity_id
  }

  template {
    min_replicas                     = 2
    max_replicas                     = 6
    termination_grace_period_seconds = 60

    container {
      name   = "hydrogen-worker"
      image  = var.app_container_image
      cpu    = 1.0
      memory = "2Gi"

      env {
        name  = "HYDROGEN_ROLES"
        value = "worker"
      }

      dynamic "env" {
        for_each = local.common_env
        content {
          name  = env.value.name
          value = env.value.value
        }
      }

      env {
        name        = "HYDROGEN_TENANCY_MULTI_CONTROL_PASSWORD"
        secret_name = "control-db-password"
      }

      env {
        name        = "HYDROGEN_TENANCY_MULTI_OPS_PASSWORD"
        secret_name = "ops-db-password"
      }

      readiness_probe {
        transport               = "HTTP"
        port                    = 8080
        path                    = "/healthz"
        interval_seconds        = 15
        timeout                 = 5
        failure_count_threshold = 3
      }

      liveness_probe {
        transport               = "HTTP"
        port                    = 8080
        path                    = "/healthz"
        interval_seconds        = 30
        timeout                 = 5
        failure_count_threshold = 3
      }
    }
  }
}

resource "azurerm_container_app" "reporting" {
  name                         = "${var.name_prefix}-reporting"
  container_app_environment_id = azurerm_container_app_environment.this.id
  resource_group_name          = var.resource_group_name
  revision_mode                = "Multiple"
  tags                         = var.tags

  identity {
    type         = "UserAssigned"
    identity_ids = [var.app_identity_id]
  }

  secret {
    name                = "control-db-password"
    key_vault_secret_id = "${var.key_vault_uri}secrets/hydrogen-control-db-password"
    identity            = var.app_identity_id
  }

  secret {
    name                = "ops-db-password"
    key_vault_secret_id = "${var.key_vault_uri}secrets/hydrogen-ops-db-password"
    identity            = var.app_identity_id
  }

  ingress {
    external_enabled           = false
    target_port                = 8080
    transport                  = "http"
    allow_insecure_connections = true

    traffic_weight {
      latest_revision = true
      percentage      = 100
    }
  }

  template {
    min_replicas                     = 2
    max_replicas                     = 6
    termination_grace_period_seconds = 60

    container {
      name   = "hydrogen-reporting"
      image  = var.app_container_image
      cpu    = 2.0
      memory = "4Gi"

      env {
        name  = "HYDROGEN_ROLES"
        value = "reporting"
      }

      dynamic "env" {
        for_each = local.common_env
        content {
          name  = env.value.name
          value = env.value.value
        }
      }

      env {
        name        = "HYDROGEN_TENANCY_MULTI_CONTROL_PASSWORD"
        secret_name = "control-db-password"
      }

      env {
        name        = "HYDROGEN_TENANCY_MULTI_OPS_PASSWORD"
        secret_name = "ops-db-password"
      }

      readiness_probe {
        transport               = "HTTP"
        port                    = 8080
        path                    = "/healthz"
        interval_seconds        = 15
        timeout                 = 5
        failure_count_threshold = 3
      }

      liveness_probe {
        transport               = "HTTP"
        port                    = 8080
        path                    = "/healthz"
        interval_seconds        = 30
        timeout                 = 5
        failure_count_threshold = 3
      }
    }
  }
}

resource "azurerm_container_app" "hub" {
  count                        = var.enable_hub && var.hub_container_image != "" ? 1 : 0
  name                         = "${var.name_prefix}-hub"
  container_app_environment_id = azurerm_container_app_environment.this.id
  resource_group_name          = var.resource_group_name
  revision_mode                = "Multiple"
  tags                         = var.tags

  identity {
    type         = "UserAssigned"
    identity_ids = [var.app_identity_id]
  }

  secret {
    name                = "hub-db-password"
    key_vault_secret_id = "${var.key_vault_uri}secrets/hydrogen-hub-db-password"
    identity            = var.app_identity_id
  }

  ingress {
    external_enabled           = false
    target_port                = 8081
    transport                  = "http"
    allow_insecure_connections = true

    traffic_weight {
      latest_revision = true
      percentage      = 100
    }
  }

  template {
    min_replicas                     = 2
    max_replicas                     = 4
    termination_grace_period_seconds = 30

    container {
      name   = "hydrogen-hub"
      image  = var.hub_container_image
      cpu    = 0.5
      memory = "1Gi"

      env {
        name  = "SERVER_PORT"
        value = "8081"
      }

      env {
        name  = "HYDROGEN_ROLES"
        value = "hub"
      }

      env {
        name  = "HYDROGEN_PROXY_TRUSTED_CIDRS"
        value = var.gateway_subnet_cidr
      }

      env {
        name  = "HYDROGEN_HUB_DB_JDBC_URL"
        value = local.county_jdbc_url
      }

      env {
        name  = "HYDROGEN_HUB_DB_USERNAME"
        value = var.hub_db_username
      }

      env {
        name        = "HYDROGEN_HUB_DB_PASSWORD"
        secret_name = "hub-db-password"
      }

      readiness_probe {
        transport               = "HTTP"
        port                    = 8081
        path                    = "/healthz"
        interval_seconds        = 15
        timeout                 = 5
        failure_count_threshold = 3
      }

      liveness_probe {
        transport               = "HTTP"
        port                    = 8081
        path                    = "/healthz"
        interval_seconds        = 30
        timeout                 = 5
        failure_count_threshold = 3
      }
    }
  }
}

resource "azurerm_container_app_job" "db_migrate_status" {
  name                         = "${var.name_prefix}-db-migrate-status"
  location                     = var.location
  resource_group_name          = var.resource_group_name
  container_app_environment_id = azurerm_container_app_environment.this.id
  replica_timeout_in_seconds   = 300
  replica_retry_limit          = 0
  tags                         = var.tags

  identity {
    type         = "UserAssigned"
    identity_ids = [var.app_identity_id]
  }

  manual_trigger_config {
    parallelism              = 1
    replica_completion_count = 1
  }

  secret {
    name                = "migrator-db-password"
    key_vault_secret_id = "${var.key_vault_uri}secrets/hydrogen-migrator-db-password"
    identity            = var.app_identity_id
  }

  template {
    container {
      name   = "db-migrate-status"
      image  = var.app_container_image
      cpu    = 0.5
      memory = "1Gi"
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

      env {
        name  = "HYDROGEN_SQL_URL"
        value = local.control_jdbc_url
      }

      env {
        name        = "HYDROGEN_MIGRATOR_PASSWORD"
        secret_name = "migrator-db-password"
      }
    }
  }
}
