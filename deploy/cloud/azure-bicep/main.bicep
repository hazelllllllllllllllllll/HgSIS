// Hydrogen SIS — Multi-AZ Azure High-Availability Blueprint (Root Bicep Orchestrator)
// Composes VNet/NSGs, Zone-Redundant SQL Managed Instance, Premium HSM Key Vault,
// Role-Split Container Apps (web, worker, reporting, optional hub), and WAF_v2 Gateway.

targetScope = 'resourceGroup'

@description('Azure region supporting Availability Zones (e.g. eastus2, centralus).')
param location string = resourceGroup().location

@description('Resource naming prefix (lowercase letters, digits, hyphens).')
param namePrefix string = 'hydrogen-prod'

@description('SQL Managed Instance administrator login.')
param sqlAdminLogin string = 'hydrogen_sqladmin'

@description('SQL Managed Instance administrator password (never hardcoded; pass via Key Vault or CI env).')
@secure()
param sqlAdminPassword string

@description('OCI container image for hydrogen-app (built from Dockerfile).')
param appContainerImage string

@description('Optional OCI container image for hydrogen-hub (built from Dockerfile.hub).')
param hubContainerImage string = ''

@description('Deploy the optional hydrogen-hub service and hydrogen_county database.')
param enableHub bool = false

@description('Key Vault secret URI containing the TLS certificate for Application Gateway HTTPS.')
param tlsCertificateKeyVaultSecretId string

@description('Enforce TLS 1.3 minimum via CustomV2 (true) or AppGwSslPolicy20220101S (false).')
param enforceTls13Minimum bool = true

@description('Enable optional cross-region SQL MI failover group when partnerManagedInstanceId is supplied.')
param enableSqlFailoverGroup bool = false

@description('Secondary SQL Managed Instance resource ID for failover group pairing.')
param partnerManagedInstanceId string = ''

@description('SQL MI Business Critical vCores.')
param sqlVCores int = 8

@description('SQL MI storage in GB.')
param sqlStorageSizeInGB int = 512

@description('Resource tags applied across the deployment.')
param tags object = {
  application: 'hydrogen-sis'
  tier: 'production-ha'
  managedBy: 'bicep'
}

module network 'modules/network.bicep' = {
  name: '${namePrefix}-network'
  params: {
    location: location
    namePrefix: namePrefix
    tags: tags
  }
}

module sqlMi 'modules/sql-mi.bicep' = {
  name: '${namePrefix}-sqlmi'
  params: {
    location: location
    namePrefix: namePrefix
    sqlMiSubnetId: network.outputs.sqlMiSubnetId
    privateEndpointsSubnetId: network.outputs.privateEndpointsSubnetId
    sqlPrivateDnsZoneId: network.outputs.sqlPrivateDnsZoneId
    administratorLogin: sqlAdminLogin
    administratorLoginPassword: sqlAdminPassword
    vCores: sqlVCores
    storageSizeInGB: sqlStorageSizeInGB
    enableFailoverGroup: enableSqlFailoverGroup
    partnerManagedInstanceId: partnerManagedInstanceId
    enableHubDatabase: enableHub
    tags: tags
  }
}

module keyVault 'modules/keyvault.bicep' = {
  name: '${namePrefix}-keyvault'
  params: {
    location: location
    namePrefix: namePrefix
    privateEndpointsSubnetId: network.outputs.privateEndpointsSubnetId
    keyVaultPrivateDnsZoneId: network.outputs.keyVaultPrivateDnsZoneId
    sqlMiPrincipalId: sqlMi.outputs.sqlManagedInstancePrincipalId
    tags: tags
  }
}

module compute 'modules/compute-roles.bicep' = {
  name: '${namePrefix}-compute'
  params: {
    location: location
    namePrefix: namePrefix
    appsSubnetId: network.outputs.appsSubnetId
    gatewaySubnetCidr: network.outputs.gatewaySubnetCidr
    sqlMiFqdn: sqlMi.outputs.sqlManagedInstanceFqdn
    keyVaultUri: keyVault.outputs.keyVaultUri
    drEnvelopeKekUri: keyVault.outputs.drEnvelopeKekUri
    appIdentityId: keyVault.outputs.appIdentityId
    appIdentityClientId: keyVault.outputs.appIdentityClientId
    appContainerImage: appContainerImage
    hubContainerImage: hubContainerImage
    enableHub: enableHub
    tags: tags
  }
}

module wafGateway 'modules/waf-gateway.bicep' = {
  name: '${namePrefix}-waf-gateway'
  params: {
    location: location
    namePrefix: namePrefix
    gatewaySubnetId: network.outputs.gatewaySubnetId
    gatewayIdentityId: keyVault.outputs.gatewayIdentityId
    tlsCertificateKeyVaultSecretId: tlsCertificateKeyVaultSecretId
    webBackendFqdn: compute.outputs.webAppFqdn
    hubBackendFqdn: compute.outputs.hubAppFqdn
    enforceTls13Minimum: enforceTls13Minimum
    tags: tags
  }
}

output gatewayPublicIp string = wafGateway.outputs.publicIpAddress
output gatewaySubnetCidr string = network.outputs.gatewaySubnetCidr
output sqlManagedInstanceFqdn string = sqlMi.outputs.sqlManagedInstanceFqdn
output keyVaultUri string = keyVault.outputs.keyVaultUri
output drEnvelopeKekUri string = keyVault.outputs.drEnvelopeKekUri
output webInternalFqdn string = compute.outputs.webAppFqdn
output migrateStatusJobName string = compute.outputs.migrateStatusJobName
