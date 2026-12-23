# Hydrogen SIS — Multi-AZ Cloud High-Availability IaC Blueprints

Production-grade, Multi-AZ Infrastructure-as-Code blueprints for deploying Hydrogen SIS (`Dockerfile`) and the optional County Superintendent DMZ Hub (`Dockerfile.hub`) on **Microsoft Azure** (Bicep + Terraform parity) and **Amazon Web Services** (Terraform).

Every stack enforces private database isolation, TLS 1.3 edge termination, active-blocking WAF, HSM/KMS envelope key wrapping for `hydrogen-dr`, role-split compute pools (`web`, `worker`, `reporting`, optional `hub`), zero-downtime rolling upgrades, and zero hardcoded credentials.

## Blueprint Parity Matrix

| Layer | Azure Bicep (`azure-bicep/`) | Azure Terraform (`azure-terraform/`) | AWS Terraform (`aws-terraform/`) |
|---|---|---|---|
| **Edge & WAF** | Application Gateway `WAF_v2` (`Prevention`, OWASP 3.2, `TLSv1_3` / `AppGwSslPolicy20220101S`) | `azurerm_application_gateway` `WAF_v2` (`Prevention`, OWASP 3.2, `TLSv1_3` / `AppGwSslPolicy20220101S`) | Multi-AZ ALB + `REGIONAL` AWS WAFv2 (Managed Rules + rate-limit `block`, `ELBSecurityPolicy-TLS13-1-2-2021-06`) |
| **Network Isolation** | Multi-AZ VNet, delegated `snet-apps` & `snet-sqlmi`, NSGs denying `Internet` TCP `1433`, Private Endpoints + Private DNS | Identical VNet, subnets, NSGs denying `Internet` TCP `1433`, Private Endpoints + Private DNS | 3-AZ VPC (public ALB, private app + per-AZ NAT, isolated DB with zero internet route) + Interface Endpoints (KMS, ECR API/DKR, Logs, Secrets Manager) + S3 Gateway Endpoint |
| **Database HA** | Zone-Redundant SQL Managed Instance (`BC_Gen5`, `publicDataEndpointEnabled: false`, encrypted backups, optional failover group) | `azurerm_mssql_managed_instance` (`BC_Gen5`, `zone_redundant_enabled = true`, `public_data_endpoint_enabled = false`, optional failover group) | Multi-AZ RDS for SQL Server (`multi_az = true`, `publicly_accessible = false`, `storage_encrypted = true`, KMS TDE, `rds.force_ssl = 1`, SG allowing TCP `1433` strictly from ECS app SG) |
| **Role-Split Compute** | Zone-Redundant Internal Container Apps (`web`, `worker`, `reporting`, optional `hub` on `8081`), `Multiple` revisions, `/healthz` probes | Identical Container Apps environment, role-split apps, `Multiple` revisions, `/healthz` probes | Multi-AZ ECS Fargate services (`web`, `worker`, `reporting`, optional `hub` on `8081`), `100%` min healthy / `200%` max, circuit-breaker rollback, `/healthz` probes |
| **Pre-Deploy Schema Gate** | Container Apps manual job (`db-migrate-status`) | `azurerm_container_app_job` (`db-migrate-status`) | Dedicated Fargate task definition (`db-migrate-status`) |
| **Envelope KEK & Secrets** | Premium HSM Key Vault (`RSA-HSM` 4096, RBAC, purge protection, Private Endpoint, Managed Identity secret refs) | `azurerm_key_vault` Premium HSM (`RSA-HSM` 4096, RBAC, purge protection, Private Endpoint, Managed Identity secret refs) | AWS KMS CMK (`enable_key_rotation = true`) + AWS Secrets Manager task secret refs + RDS-managed master secret |

## Hydrogen SIS Runtime Contract

All three blueprints align directly with `hydrogen-app/src/main/resources/application.yml`, `hydrogen-hub/src/main/resources/application.yml`, `Dockerfile`, and `Dockerfile.hub`:

- **`HYDROGEN_ROLES`**: Split cleanly into dedicated services (`web`, `worker`, `reporting`, and optional `hub` running `Dockerfile.hub` on `SERVER_PORT=8081`).
- **`HYDROGEN_PROXY_TRUSTED_CIDRS`** (`hydrogen.proxy.trusted-cidrs`): Strictly pinned to the Application Gateway subnet CIDR (`snet-appgw`) on Azure or the ALB public subnet CIDRs on AWS — never `0.0.0.0/0` — so `DistrictRoutingFilter` only trusts `X-Forwarded-Host` from the managed edge proxy.
- **`HYDROGEN_SQL_URL`** & Tenancy JDBC URLs: Always enforce `encrypt=true;trustServerCertificate=false` over private VNet/VPC endpoints on TCP `1433`.
- **`/healthz`**: Used by startup, readiness, liveness, Application Gateway, and ALB target-group probes. `/healthz` bypasses district `Host` routing.
- **`hydrogen-dr` Envelope KEK**: Exported via `HYDROGEN_DR_KEK_URI` (Azure Premium HSM Key Vault) or `HYDROGEN_DR_KMS_KEY_ARN` (AWS KMS CMK) for envelope key wrapping with automated rotation.

## Pre-Deploy Zero-Downtime Rolling Upgrade Flow

Before shifting traffic to a new OCI release tag, run the pre-deploy `db-migrate-status` gate job/task (exit `0` = current, exit `1` = pending/failed migrations requiring DBA coordination):

1. Build and push immutable OCI images (`Dockerfile` and optionally `Dockerfile.hub`) to ACR or ECR.
2. Execute the `db-migrate-status` Container Apps Job (Azure) or ECS Fargate task definition (AWS). The command runs `java -jar /app/hydrogen-app.jar db-migrate-status --url <HYDROGEN_SQL_URL> --user <migrator> --password-env HYDROGEN_MIGRATOR_PASSWORD --json` without passing raw passwords on the command line.
3. Roll out `worker` and `reporting` pools, then `web` (and optional `hub`). Both Azure Container Apps (`Multiple` active revisions) and ECS Fargate (`deployment_minimum_healthy_percent = 100`, `deployment_maximum_percent = 200`) require passing `/healthz` checks before draining prior tasks.

## Credentials & Secret Hygiene

Never commit passwords, TLS private keys, or cloud access keys to source control:

- **Azure Bicep:** Sensitive parameters use `@secure()`, and `params/district-ha.bicepparam` reads secrets from CI environment variables (`readEnvironmentVariable(...)`). Runtime database passwords are stored in Premium HSM Key Vault (`hydrogen-control-db-password`, `hydrogen-ops-db-password`, `hydrogen-migrator-db-password`, optional `hydrogen-hub-db-password`) and resolved at runtime via User-Assigned Managed Identity.
- **Azure Terraform:** Sensitive variables are marked `sensitive = true` with no defaults (`TF_VAR_sql_admin_password`, `TF_VAR_tls_certificate_key_vault_secret_id`). Remote state uses OIDC (`backend.tf.example`).
- **AWS Terraform:** RDS uses `manage_master_user_password = true` (Secrets Manager-managed master credential encrypted with the CMK). Application DB passwords are passed strictly as Secrets Manager ARNs into ECS `secrets` blocks (`valueFrom`), never plaintext `environment` entries.

## Local Validation Commands

Run the zero-dependency policy & syntax validator from the repository root:

```bash
node deploy/cloud/validate-iac.mjs
```

Where cloud CLIs are installed, also run native format and schema checks:

```bash
# Azure Bicep compile check
bicep build deploy/cloud/azure-bicep/main.bicep --stdout > /dev/null

# Azure Terraform format & validation checks
terraform -chdir=deploy/cloud/azure-terraform fmt -check -recursive
terraform -chdir=deploy/cloud/azure-terraform init -backend=false
terraform -chdir=deploy/cloud/azure-terraform validate

# AWS Terraform format & validation checks
terraform -chdir=deploy/cloud/aws-terraform fmt -check -recursive
terraform -chdir=deploy/cloud/aws-terraform init -backend=false
terraform -chdir=deploy/cloud/aws-terraform validate
```
