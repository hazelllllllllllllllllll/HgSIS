// Hydrogen SIS — Zone-Redundant Azure SQL Managed Instance (Business Critical)
// Private-only posture, automated encrypted backups, optional failover group, and Private Endpoint.

@description('Azure region for primary SQL Managed Instance.')
param location string

@description('Resource naming prefix.')
param namePrefix string

@description('Delegated subnet ID for SQL Managed Instance.')
param sqlMiSubnetId string

@description('Private Endpoints subnet ID.')
param privateEndpointsSubnetId string

@description('Private DNS zone ID for SQL MI Private Endpoint resolution.')
param sqlPrivateDnsZoneId string

@description('SQL Managed Instance administrator login name.')
param administratorLogin string

@description('SQL Managed Instance administrator password (supplied via Key Vault or CI secret; never hardcoded).')
@secure()
param administratorLoginPassword string

@description('Number of vCores for Business Critical Gen5 SKU.')
@minValue(4)
@maxValue(80)
param vCores int = 8

@description('Reserved storage size in GB.')
@minValue(32)
@maxValue(16384)
param storageSizeInGB int = 512

@description('Backup storage redundancy (Zone or GeoZone for encrypted multi-AZ/multi-region DR).')
@allowed([
  'Zone'
  'GeoZone'
])
param requestedBackupStorageRedundancy string = 'GeoZone'

@description('Enable optional cross-region Instance Failover Group when a secondary partner SQL MI ID is provided.')
param enableFailoverGroup bool = false

@description('Resource ID of the secondary region SQL Managed Instance for failover group pairing.')
param partnerManagedInstanceId string = ''

@description('Provision the optional hydrogen_county database for hydrogen-hub.')
param enableHubDatabase bool = false

@description('Resource tags applied to SQL MI resources.')
param tags object = {}

var sqlMiName = take('${namePrefix}-sqlmi-${uniqueString(resourceGroup().id)}', 40)

resource sqlManagedInstance 'Microsoft.Sql/managedInstances@2023-08-01-preview' = {
  name: sqlMiName
  location: location
  tags: tags
  identity: {
    type: 'SystemAssigned'
  }
  sku: {
    name: 'BC_Gen5'
    tier: 'BusinessCritical'
    family: 'Gen5'
    capacity: vCores
  }
  properties: {
    administratorLogin: administratorLogin
    administratorLoginPassword: administratorLoginPassword
    subnetId: sqlMiSubnetId
    storageSizeInGB: storageSizeInGB
    vCores: vCores
    zoneRedundant: true
    publicDataEndpointEnabled: false
    proxyOverride: 'Proxy'
    minimalTlsVersion: '1.2'
    requestedBackupStorageRedundancy: requestedBackupStorageRedundancy
    licenseType: 'LicenseIncluded'
  }
}

resource controlDatabase 'Microsoft.Sql/managedInstances/databases@2023-08-01-preview' = {
  parent: sqlManagedInstance
  name: 'hydrogen_control'
  location: location
  properties: {
    collation: 'SQL_Latin1_General_CP1_CI_AS'
  }
}

resource controlRetention 'Microsoft.Sql/managedInstances/databases/backupShortTermRetentionPolicies@2023-08-01-preview' = {
  parent: controlDatabase
  name: 'default'
  properties: {
    retentionDays: 35
  }
}

resource opsDatabase 'Microsoft.Sql/managedInstances/databases@2023-08-01-preview' = {
  parent: sqlManagedInstance
  name: 'hydrogen_ops'
  location: location
  properties: {
    collation: 'SQL_Latin1_General_CP1_CI_AS'
  }
}

resource opsRetention 'Microsoft.Sql/managedInstances/databases/backupShortTermRetentionPolicies@2023-08-01-preview' = {
  parent: opsDatabase
  name: 'default'
  properties: {
    retentionDays: 35
  }
}

resource countyDatabase 'Microsoft.Sql/managedInstances/databases@2023-08-01-preview' = if (enableHubDatabase) {
  parent: sqlManagedInstance
  name: 'hydrogen_county'
  location: location
  properties: {
    collation: 'SQL_Latin1_General_CP1_CI_AS'
  }
}

resource failoverGroup 'Microsoft.Sql/locations/instanceFailoverGroups@2023-08-01-preview' = if (enableFailoverGroup && !empty(partnerManagedInstanceId)) {
  name: '${location}/${namePrefix}-sqlmi-fog'
  properties: {
    readWriteEndpoint: {
      failoverPolicy: 'Automatic'
      failoverWithDataLossGracePeriodMinutes: 60
    }
    readOnlyEndpoint: {
      failoverPolicy: 'Enabled'
    }
    managedInstancePairs: [
      {
        primaryManagedInstanceId: sqlManagedInstance.id
        partnerManagedInstanceId: partnerManagedInstanceId
      }
    ]
  }
}

resource sqlMiPrivateEndpoint 'Microsoft.Network/privateEndpoints@2024-01-01' = {
  name: '${namePrefix}-pe-sqlmi'
  location: location
  tags: tags
  properties: {
    subnet: {
      id: privateEndpointsSubnetId
    }
    privateLinkServiceConnections: [
      {
        name: '${namePrefix}-plsc-sqlmi'
        properties: {
          privateLinkServiceId: sqlManagedInstance.id
          groupIds: [
            'managedInstance'
          ]
        }
      }
    ]
  }
}

resource sqlMiPrivateDnsGroup 'Microsoft.Network/privateEndpoints/privateDnsZoneGroups@2024-01-01' = {
  parent: sqlMiPrivateEndpoint
  name: 'default'
  properties: {
    privateDnsZoneConfigs: [
      {
        name: 'privatelink-sqlmi'
        properties: {
          privateDnsZoneId: sqlPrivateDnsZoneId
        }
      }
    ]
  }
}

output sqlManagedInstanceId string = sqlManagedInstance.id
output sqlManagedInstanceName string = sqlManagedInstance.name
output sqlManagedInstanceFqdn string = sqlManagedInstance.properties.fullyQualifiedDomainName
output sqlManagedInstancePrincipalId string = sqlManagedInstance.identity.principalId
output failoverGroupName string = enableFailoverGroup && !empty(partnerManagedInstanceId) ? failoverGroup.name : ''
