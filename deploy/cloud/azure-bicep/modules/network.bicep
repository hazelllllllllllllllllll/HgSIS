// Hydrogen SIS — Multi-AZ Azure VNet, Private Subnets, NSGs & Private DNS Zones
// Blocks all public TCP 1433 ingress and isolates SQL Managed Instance, Container Apps, and Key Vault.

@description('Azure region for networking resources.')
param location string

@description('Resource naming prefix (e.g. hydrogen-prod).')
param namePrefix string

@description('VNet address space CIDR.')
param vnetAddressPrefix string = '10.40.0.0/16'

@description('Application Gateway WAF_v2 subnet CIDR. Pinned into hydrogen.proxy.trusted-cidrs.')
param gatewaySubnetPrefix string = '10.40.1.0/24'

@description('Private Container Apps environment subnet CIDR (delegated to Microsoft.App/environments).')
param appsSubnetPrefix string = '10.40.16.0/21'

@description('Isolated Azure SQL Managed Instance subnet CIDR (delegated to Microsoft.Sql/managedInstances).')
param sqlMiSubnetPrefix string = '10.40.32.0/24'

@description('Private Endpoints subnet CIDR for SQL MI and Key Vault.')
param privateEndpointsSubnetPrefix string = '10.40.48.0/24'

@description('Private DNS zone name for Key Vault Private Link.')
param keyVaultPrivateDnsZoneName string = 'privatelink.vaultcore.azure.net'

@description('Private DNS zone name for SQL Managed Instance Private Endpoint resolution.')
param sqlPrivateDnsZoneName string = 'sqlmi.hydrogen.internal'

@description('Resource tags applied to all networking resources.')
param tags object = {}

resource nsgGateway 'Microsoft.Network/networkSecurityGroups@2024-01-01' = {
  name: '${namePrefix}-nsg-appgw'
  location: location
  tags: tags
  properties: {
    securityRules: [
      {
        name: 'AllowHttpsInbound'
        properties: {
          priority: 100
          direction: 'Inbound'
          access: 'Allow'
          protocol: 'Tcp'
          sourcePortRange: '*'
          destinationPortRange: '443'
          sourceAddressPrefix: 'Internet'
          destinationAddressPrefix: '*'
        }
      }
      {
        name: 'AllowHttpRedirectInbound'
        properties: {
          priority: 110
          direction: 'Inbound'
          access: 'Allow'
          protocol: 'Tcp'
          sourcePortRange: '*'
          destinationPortRange: '80'
          sourceAddressPrefix: 'Internet'
          destinationAddressPrefix: '*'
        }
      }
      {
        name: 'AllowGatewayManager'
        properties: {
          priority: 120
          direction: 'Inbound'
          access: 'Allow'
          protocol: 'Tcp'
          sourcePortRange: '*'
          destinationPortRange: '65200-65535'
          sourceAddressPrefix: 'GatewayManager'
          destinationAddressPrefix: '*'
        }
      }
      {
        name: 'DenyPublicSql1433'
        properties: {
          priority: 4000
          direction: 'Inbound'
          access: 'Deny'
          protocol: 'Tcp'
          sourcePortRange: '*'
          destinationPortRange: '1433'
          sourceAddressPrefix: 'Internet'
          destinationAddressPrefix: '*'
        }
      }
    ]
  }
}

resource nsgApps 'Microsoft.Network/networkSecurityGroups@2024-01-01' = {
  name: '${namePrefix}-nsg-apps'
  location: location
  tags: tags
  properties: {
    securityRules: [
      {
        name: 'AllowAppGatewayToApps'
        properties: {
          priority: 100
          direction: 'Inbound'
          access: 'Allow'
          protocol: 'Tcp'
          sourcePortRange: '*'
          destinationPortRanges: [
            '80'
            '443'
            '8080'
            '8081'
          ]
          sourceAddressPrefix: gatewaySubnetPrefix
          destinationAddressPrefix: appsSubnetPrefix
        }
      }
      {
        name: 'DenyInternetInbound'
        properties: {
          priority: 4000
          direction: 'Inbound'
          access: 'Deny'
          protocol: '*'
          sourcePortRange: '*'
          destinationPortRange: '*'
          sourceAddressPrefix: 'Internet'
          destinationAddressPrefix: '*'
        }
      }
    ]
  }
}

resource nsgSqlMi 'Microsoft.Network/networkSecurityGroups@2024-01-01' = {
  name: '${namePrefix}-nsg-sqlmi'
  location: location
  tags: tags
  properties: {
    securityRules: [
      {
        name: 'AllowAppsSql1433'
        properties: {
          priority: 100
          direction: 'Inbound'
          access: 'Allow'
          protocol: 'Tcp'
          sourcePortRange: '*'
          destinationPortRange: '1433'
          sourceAddressPrefix: appsSubnetPrefix
          destinationAddressPrefix: sqlMiSubnetPrefix
        }
      }
      {
        name: 'AllowSqlMiRedirectFromApps'
        properties: {
          priority: 110
          direction: 'Inbound'
          access: 'Allow'
          protocol: 'Tcp'
          sourcePortRange: '*'
          destinationPortRange: '11000-11999'
          sourceAddressPrefix: appsSubnetPrefix
          destinationAddressPrefix: sqlMiSubnetPrefix
        }
      }
      {
        name: 'AllowSqlMiInternalCluster'
        properties: {
          priority: 120
          direction: 'Inbound'
          access: 'Allow'
          protocol: '*'
          sourcePortRange: '*'
          destinationPortRange: '*'
          sourceAddressPrefix: sqlMiSubnetPrefix
          destinationAddressPrefix: sqlMiSubnetPrefix
        }
      }
      {
        name: 'AllowAzureLoadBalancerProbe'
        properties: {
          priority: 130
          direction: 'Inbound'
          access: 'Allow'
          protocol: '*'
          sourcePortRange: '*'
          destinationPortRange: '*'
          sourceAddressPrefix: 'AzureLoadBalancer'
          destinationAddressPrefix: '*'
        }
      }
      {
        name: 'DenyPublicSql1433'
        properties: {
          priority: 4000
          direction: 'Inbound'
          access: 'Deny'
          protocol: 'Tcp'
          sourcePortRange: '*'
          destinationPortRange: '1433'
          sourceAddressPrefix: 'Internet'
          destinationAddressPrefix: '*'
        }
      }
      {
        name: 'DenyAllInternetSqlMi'
        properties: {
          priority: 4010
          direction: 'Inbound'
          access: 'Deny'
          protocol: '*'
          sourcePortRange: '*'
          destinationPortRange: '*'
          sourceAddressPrefix: 'Internet'
          destinationAddressPrefix: '*'
        }
      }
    ]
  }
}

resource nsgPrivateEndpoints 'Microsoft.Network/networkSecurityGroups@2024-01-01' = {
  name: '${namePrefix}-nsg-pe'
  location: location
  tags: tags
  properties: {
    securityRules: [
      {
        name: 'AllowAppsToPrivateEndpoints'
        properties: {
          priority: 100
          direction: 'Inbound'
          access: 'Allow'
          protocol: 'Tcp'
          sourcePortRange: '*'
          destinationPortRanges: [
            '443'
            '1433'
          ]
          sourceAddressPrefix: appsSubnetPrefix
          destinationAddressPrefix: privateEndpointsSubnetPrefix
        }
      }
      {
        name: 'AllowGatewayToKeyVaultPe'
        properties: {
          priority: 110
          direction: 'Inbound'
          access: 'Allow'
          protocol: 'Tcp'
          sourcePortRange: '*'
          destinationPortRange: '443'
          sourceAddressPrefix: gatewaySubnetPrefix
          destinationAddressPrefix: privateEndpointsSubnetPrefix
        }
      }
      {
        name: 'DenyPublicSql1433Pe'
        properties: {
          priority: 4000
          direction: 'Inbound'
          access: 'Deny'
          protocol: 'Tcp'
          sourcePortRange: '*'
          destinationPortRange: '1433'
          sourceAddressPrefix: 'Internet'
          destinationAddressPrefix: '*'
        }
      }
    ]
  }
}

resource rtSqlMi 'Microsoft.Network/routeTables@2024-01-01' = {
  name: '${namePrefix}-rt-sqlmi'
  location: location
  tags: tags
  properties: {
    disableBgpRoutePropagation: false
    routes: []
  }
}

resource vnet 'Microsoft.Network/virtualNetworks@2024-01-01' = {
  name: '${namePrefix}-vnet'
  location: location
  tags: tags
  properties: {
    addressSpace: {
      addressPrefixes: [
        vnetAddressPrefix
      ]
    }
    subnets: [
      {
        name: 'snet-appgw'
        properties: {
          addressPrefix: gatewaySubnetPrefix
          networkSecurityGroup: {
            id: nsgGateway.id
          }
        }
      }
      {
        name: 'snet-apps'
        properties: {
          addressPrefix: appsSubnetPrefix
          networkSecurityGroup: {
            id: nsgApps.id
          }
          delegations: [
            {
              name: 'Microsoft.App.environments'
              properties: {
                serviceName: 'Microsoft.App/environments'
              }
            }
          ]
        }
      }
      {
        name: 'snet-sqlmi'
        properties: {
          addressPrefix: sqlMiSubnetPrefix
          networkSecurityGroup: {
            id: nsgSqlMi.id
          }
          routeTable: {
            id: rtSqlMi.id
          }
          delegations: [
            {
              name: 'Microsoft.Sql.managedInstances'
              properties: {
                serviceName: 'Microsoft.Sql/managedInstances'
              }
            }
          ]
        }
      }
      {
        name: 'snet-pe'
        properties: {
          addressPrefix: privateEndpointsSubnetPrefix
          networkSecurityGroup: {
            id: nsgPrivateEndpoints.id
          }
          privateEndpointNetworkPolicies: 'Disabled'
        }
      }
    ]
  }
}

resource kvPrivateDnsZone 'Microsoft.Network/privateDnsZones@2024-06-01' = {
  name: keyVaultPrivateDnsZoneName
  location: 'global'
  tags: tags
}

resource kvPrivateDnsLink 'Microsoft.Network/privateDnsZones/virtualNetworkLinks@2024-06-01' = {
  parent: kvPrivateDnsZone
  name: '${namePrefix}-kv-dns-link'
  location: 'global'
  properties: {
    registrationEnabled: false
    virtualNetwork: {
      id: vnet.id
    }
  }
}

resource sqlPrivateDnsZone 'Microsoft.Network/privateDnsZones@2024-06-01' = {
  name: sqlPrivateDnsZoneName
  location: 'global'
  tags: tags
}

resource sqlPrivateDnsLink 'Microsoft.Network/privateDnsZones/virtualNetworkLinks@2024-06-01' = {
  parent: sqlPrivateDnsZone
  name: '${namePrefix}-sql-dns-link'
  location: 'global'
  properties: {
    registrationEnabled: false
    virtualNetwork: {
      id: vnet.id
    }
  }
}

output vnetId string = vnet.id
output gatewaySubnetId string = vnet.properties.subnets[0].id
output gatewaySubnetCidr string = gatewaySubnetPrefix
output appsSubnetId string = vnet.properties.subnets[1].id
output sqlMiSubnetId string = vnet.properties.subnets[2].id
output privateEndpointsSubnetId string = vnet.properties.subnets[3].id
output keyVaultPrivateDnsZoneId string = kvPrivateDnsZone.id
output sqlPrivateDnsZoneId string = sqlPrivateDnsZone.id
