# Azure Container Apps (Free Tier) — Zero-Trust Deployment Guide

This guide deploys the SIS web app + Global Vendor Operator Licensing Console (`/operator/licenses`) + Central TV Pairing Hub (`/tv/pair`) on **Azure Container Apps** (Free Tier grant: 180,000 vCPU-s + 360,000 GiB-s + 2M requests/month) with **Zero-Trust** network and identity controls:

- **Zero public SQL ports:** Azure SQL / SQL Server reachable only over VNet Private Endpoint.
- **Zero static secrets on disk:** All encryption KEKs and DB credentials injected from **Azure Key Vault** via **User-Assigned Managed Identity**.
- **Zero-Trust Operator Console:** `/operator/licenses` protected by **Cloudflare Access** or **Microsoft Entra ID** identity proxy headers (`hydrogen.operator.trusted-idp-header` + `hydrogen.operator.trusted-idp-emails`) — no static operator password required in production.
- **Strict Outbound Egress Allowlist:** Only approved domains (Twilio, SMTP relay, Stripe, MiDataHub, configured SSO IdPs) allowed out of the container subnet.

---

## 1. Prerequisites

```bash
az login
RG="rg-sis-zerotrust"
LOC="eastus2"
ACR="acrsiszerotrust"
KV="kv-sis-zerotrust"
ENV="cae-sis-zerotrust"
APP="ca-sis-web"
ID="id-sis-runtime"
```

## 2. Create Resource Group, Managed Identity & Key Vault

```bash
az group create -n "$RG" -l "$LOC"
az identity create -g "$RG" -n "$ID"
PRINCIPAL_ID=$(az identity show -g "$RG" -n "$ID" --query principalId -o tsv)
ID_RESOURCE=$(az identity show -g "$RG" -n "$ID" --query id -o tsv)

az keyvault create -g "$RG" -n "$KV" --enable-rbac-authorization true
KV_ID=$(az keyvault show -g "$RG" -n "$KV" --query id -o tsv)
az role assignment create --assignee "$PRINCIPAL_ID" --role "Key Vault Secrets User" --scope "$KV_ID"
```

## 3. Store Envelope KEKs & Signing Keys in Key Vault

Generate fresh 32-byte Base64 AES-256 keys (never reuse across purposes):

```bash
az keyvault secret set --vault-name "$KV" --name "auth-secret-key" --value "$(openssl rand -base64 32)"
az keyvault secret set --vault-name "$KV" --name "comms-provider-kek" --value "$(openssl rand -base64 32)"
az keyvault secret set --vault-name "$KV" --name "clinical-notes-kek" --value "$(openssl rand -base64 32)"
az keyvault secret set --vault-name "$KV" --name "stability-liaison-kek" --value "$(openssl rand -base64 32)"
```

## 4. Build & Push Container Image

```bash
az acr create -g "$RG" -n "$ACR" --sku Basic
az acr build --registry "$ACR" --image sis-web:latest .
```

## 5. Deploy Container App With Key Vault Secrets & Zero-Trust Operator Proxy

```bash
az containerapp env create -g "$RG" -n "$ENV" -l "$LOC"

az containerapp create \
  -g "$RG" -n "$APP" --environment "$ENV" \
  --image "${ACR}.azurecr.io/sis-web:latest" \
  --registry-server "${ACR}.azurecr.io" \
  --user-assigned "$ID_RESOURCE" \
  --target-port 8080 --ingress external --min-replicas 0 --max-replicas 3 \
  --secrets \
    "auth-secret-key=keyvaultref:https://${KV}.vault.azure.net/secrets/auth-secret-key,identityref:${ID_RESOURCE}" \
    "comms-kek=keyvaultref:https://${KV}.vault.azure.net/secrets/comms-provider-kek,identityref:${ID_RESOURCE}" \
  --env-vars \
    "SERVER_PORT=8080" \
    "HYDROGEN_AUTH_SESSION_SECURE_COOKIE=true" \
    "HYDROGEN_AUTH_SECRET_KEY=secretref:auth-secret-key" \
    "HYDROGEN_COMMS_PROVIDER_SECRETS_KEK=secretref:comms-kek" \
    "HYDROGEN_OPERATOR_TRUSTED_IDP_HEADER=Cf-Access-Authenticated-User-Email" \
    "HYDROGEN_OPERATOR_TRUSTED_IDP_EMAILS=you@yourdomain.com"
```

## 6. Lock Down `/operator/**` & Outbound Egress

1. **Cloudflare Zero Trust Access (Recommended):** Create an Access Application for `https://your-domain.com/operator/*` requiring hardware passkey / Entra ID MFA. Strip any spoofed `Cf-Access-Authenticated-User-Email` header at the edge and restrict Container App ingress to Cloudflare IP ranges.
2. **Database Private Endpoint:** Disable public network access on Azure SQL (`--public-network-access Disabled`), link a Private Endpoint into the Container App Environment VNet subnet, and authenticate with the User-Assigned Managed Identity (`authentication=ActiveDirectoryMSI`).
3. **Outbound Egress Firewall:** Apply the district's approved allowlist from `/district/security/zero-trust` (`api.twilio.com`, `api.stripe.com`, `api.midatahub.org`, SMTP relay, and configured SSO IdP hostnames) on Azure Firewall or VNet NSG rules so compromised workloads cannot exfiltrate student data.
