// Hydrogen SIS — Premium HSM Key Vault for hydrogen-dr Envelope KEK & Runtime Secret References
// Enforces RBAC authorization, soft delete, purge protection, Private Endpoint access, and Managed Identity.

@description('Azure region for Key Vault resources.')
param location string

@description('Resource naming prefix.')
param namePrefix string

@description('Private Endpoints subnet resource ID.')
param privateEndpointsSubnetId string

@description('Key Vault Private DNS zone resource ID.')
param keyVaultPrivateDnsZoneId string

@description('Optional principal ID for SQL Managed Instance system identity to unwrap TDE CMK.')
param sqlMiPrincipalId string = ''

@description('Resource tags applied to Key Vault resources.')
param tags object = {}

var vaultName = take(replace('${namePrefix}-kv-${uniqueString(resourceGroup().id)}', '_', '-'), 24)
var kvSecretsUserRoleId = '4633458b-17de-408a-b874-0445c86b69e6'
var kvCryptoUserRoleId = '12338af0-0e69-4776-bea7-57ae8d297424'
var kvCryptoEncryptionUserRoleId = 'e147488a-f6f5-4113-8e2d-b22465e65bf6'

resource appIdentity 'Microsoft.ManagedIdentity/userAssignedIdentities@2023-01-31' = {
  name: '${namePrefix}-app-uami'
  location: location
  tags: tags
}

resource gatewayIdentity 'Microsoft.ManagedIdentity/userAssignedIdentities@2023-01-31' = {
  name: '${namePrefix}-appgw-uami'
  location: location
  tags: tags
}

resource keyVault 'Microsoft.KeyVault/vaults@2023-07-01' = {
  name: vaultName
  location: location
  tags: tags
  properties: {
    tenantId: subscription().tenantId
    sku: {
      family: 'A'
      name: 'premium'
    }
    enableRbacAuthorization: true
    enableSoftDelete: true
    softDeleteRetentionInDays: 90
    enablePurgeProtection: true
    publicNetworkAccess: 'Disabled'
    networkAcls: {
      defaultAction: 'Deny'
      bypass: 'AzureServices'
    }
  }
}

resource drEnvelopeKek 'Microsoft.KeyVault/vaults/keys@2023-07-01' = {
  parent: keyVault
  name: 'hydrogen-dr-envelope-kek'
  properties: {
    kty: 'RSA-HSM'
    keySize: 4096
    keyOps: [
      'wrapKey'
      'unwrapKey'
      'encrypt'
      'decrypt'
    ]
    rotationPolicy: {
      attributes: {
        expiryTime: 'P365D'
      }
      lifetimeActions: [
        {
          trigger: {
            timeBeforeExpiry: 'P30D'
          }
          action: {
            type: 'Rotate'
          }
        }
        {
          trigger: {
            timeBeforeExpiry: 'P45D'
          }
          action: {
            type: 'Notify'
          }
        }
      ]
    }
  }
}

resource sqlTdeKek 'Microsoft.KeyVault/vaults/keys@2023-07-01' = {
  parent: keyVault
  name: 'hydrogen-sql-tde-kek'
  properties: {
    kty: 'RSA-HSM'
    keySize: 4096
    keyOps: [
      'wrapKey'
      'unwrapKey'
    ]
  }
}

resource appSecretsUserRole 'Microsoft.Authorization/roleAssignments@2022-04-01' = {
  scope: keyVault
  name: guid(keyVault.id, appIdentity.id, kvSecretsUserRoleId)
  properties: {
    roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', kvSecretsUserRoleId)
    principalId: appIdentity.properties.principalId
    principalType: 'ServicePrincipal'
  }
}

resource appCryptoUserRole 'Microsoft.Authorization/roleAssignments@2022-04-01' = {
  scope: keyVault
  name: guid(keyVault.id, appIdentity.id, kvCryptoUserRoleId)
  properties: {
    roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', kvCryptoUserRoleId)
    principalId: appIdentity.properties.principalId
    principalType: 'ServicePrincipal'
  }
}

resource gatewaySecretsUserRole 'Microsoft.Authorization/roleAssignments@2022-04-01' = {
  scope: keyVault
  name: guid(keyVault.id, gatewayIdentity.id, kvSecretsUserRoleId)
  properties: {
    roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', kvSecretsUserRoleId)
    principalId: gatewayIdentity.properties.principalId
    principalType: 'ServicePrincipal'
  }
}

resource sqlMiCryptoRole 'Microsoft.Authorization/roleAssignments@2022-04-01' = if (!empty(sqlMiPrincipalId)) {
  scope: keyVault
  name: guid(keyVault.id, sqlMiPrincipalId, kvCryptoEncryptionUserRoleId)
  properties: {
    roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', kvCryptoEncryptionUserRoleId)
    principalId: sqlMiPrincipalId
    principalType: 'ServicePrincipal'
  }
}

resource kvPrivateEndpoint 'Microsoft.Network/privateEndpoints@2024-01-01' = {
  name: '${namePrefix}-pe-kv'
  location: location
  tags: tags
  properties: {
    subnet: {
      id: privateEndpointsSubnetId
    }
    privateLinkServiceConnections: [
      {
        name: '${namePrefix}-plsc-kv'
        properties: {
          privateLinkServiceId: keyVault.id
          groupIds: [
            'vault'
          ]
        }
      }
    ]
  }
}

resource kvPrivateDnsGroup 'Microsoft.Network/privateEndpoints/privateDnsZoneGroups@2024-01-01' = {
  parent: kvPrivateEndpoint
  name: 'default'
  properties: {
    privateDnsZoneConfigs: [
      {
        name: 'privatelink-vaultcore'
        properties: {
          privateDnsZoneId: keyVaultPrivateDnsZoneId
        }
      }
    ]
  }
}

output keyVaultId string = keyVault.id
output keyVaultName string = keyVault.name
output keyVaultUri string = keyVault.properties.vaultUri
output drEnvelopeKekUri string = drEnvelopeKek.properties.keyUriWithVersion
output sqlTdeKekUri string = sqlTdeKek.properties.keyUriWithVersion
output appIdentityId string = appIdentity.id
output appIdentityClientId string = appIdentity.properties.clientId
output gatewayIdentityId string = gatewayIdentity.id
