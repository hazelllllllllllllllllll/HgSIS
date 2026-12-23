// Hydrogen SIS — Role-Split Multi-AZ Azure Container Apps (web, worker, reporting, optional hub)
// Enforces /healthz readiness & liveness probes, hydrogen.proxy.trusted-cidrs pinned to gateway subnet,
// Key Vault secret references via Managed Identity, zero-downtime rolling revisions, and db-migrate-status job.

@description('Azure region for compute resources.')
param location string

@description('Resource naming prefix.')
param namePrefix string

@description('Delegated Container Apps subnet ID.')
param appsSubnetId string

@description('Application Gateway subnet CIDR pinned into HYDROGEN_PROXY_TRUSTED_CIDRS (hydrogen.proxy.trusted-cidrs).')
param gatewaySubnetCidr string

@description('Private FQDN of the Azure SQL Managed Instance.')
param sqlMiFqdn string

@description('Key Vault URI hosting runtime database credentials and DR KEK.')
param keyVaultUri string

@description('Key Vault HSM URI for the hydrogen-dr envelope KEK.')
param drEnvelopeKekUri string

@description('User-Assigned Managed Identity resource ID for Container Apps.')
param appIdentityId string

@description('User-Assigned Managed Identity client ID.')
param appIdentityClientId string

@description('OCI image reference for hydrogen-app (Dockerfile).')
param appContainerImage string

@description('OCI image reference for optional hydrogen-hub (Dockerfile.hub).')
param hubContainerImage string = ''

@description('Deploy the optional hydrogen-hub service (HYDROGEN_ROLES=hub on port 8081).')
param enableHub bool = false

@description('SQL login for hydrogen_control database.')
param controlDbUsername string = 'hydrogen_control'

@description('SQL login for hydrogen_ops database.')
param opsDbUsername string = 'hydrogen_ops'

@description('SQL login for pre-deploy db-migrate-status job.')
param migratorDbUsername string = 'hydrogen_migrator'

@description('SQL login for optional hydrogen_county database.')
param hubDbUsername string = 'hydrogen_hub'

@description('Resource tags applied to compute resources.')
param tags object = {}

var controlJdbcUrl = 'jdbc:sqlserver://${sqlMiFqdn}:1433;databaseName=hydrogen_control;encrypt=true;trustServerCertificate=false'
var opsJdbcUrl = 'jdbc:sqlserver://${sqlMiFqdn}:1433;databaseName=hydrogen_ops;encrypt=true;trustServerCertificate=false'
var countyJdbcUrl = 'jdbc:sqlserver://${sqlMiFqdn}:1433;databaseName=hydrogen_county;encrypt=true;trustServerCertificate=false'

var commonSecrets = [
  {
    name: 'control-db-password'
    keyVaultUrl: '${keyVaultUri}secrets/hydrogen-control-db-password'
    identity: appIdentityId
  }
  {
    name: 'ops-db-password'
    keyVaultUrl: '${keyVaultUri}secrets/hydrogen-ops-db-password'
    identity: appIdentityId
  }
]

var commonEnv = [
  {
    name: 'SERVER_PORT'
    value: '8080'
  }
  {
    name: 'AZURE_CLIENT_ID'
    value: appIdentityClientId
  }
  {
    name: 'HYDROGEN_TENANCY_MODE'
    value: 'multi'
  }
  {
    name: 'HYDROGEN_SQL_URL'
    value: controlJdbcUrl
  }
  {
    name: 'HYDROGEN_PROXY_TRUSTED_CIDRS'
    value: gatewaySubnetCidr
  }
  {
    name: 'HYDROGEN_TENANCY_MULTI_CONTROL_JDBC_URL'
    value: controlJdbcUrl
  }
  {
    name: 'HYDROGEN_TENANCY_MULTI_CONTROL_USERNAME'
    value: controlDbUsername
  }
  {
    name: 'HYDROGEN_TENANCY_MULTI_CONTROL_PASSWORD'
    secretRef: 'control-db-password'
  }
  {
    name: 'HYDROGEN_TENANCY_MULTI_OPS_JDBC_URL'
    value: opsJdbcUrl
  }
  {
    name: 'HYDROGEN_TENANCY_MULTI_OPS_USERNAME'
    value: opsDbUsername
  }
  {
    name: 'HYDROGEN_TENANCY_MULTI_OPS_PASSWORD'
    secretRef: 'ops-db-password'
  }
  {
    name: 'HYDROGEN_DR_KEK_URI'
    value: drEnvelopeKekUri
  }
]

resource logAnalytics 'Microsoft.OperationalInsights/workspaces@2023-09-01' = {
  name: '${namePrefix}-law'
  location: location
  tags: tags
  properties: {
    sku: {
      name: 'PerGB2018'
    }
    retentionInDays: 90
  }
}

resource containerEnv 'Microsoft.App/managedEnvironments@2024-03-01' = {
  name: '${namePrefix}-cae'
  location: location
  tags: tags
  properties: {
    zoneRedundant: true
    vnetConfiguration: {
      infrastructureSubnetId: appsSubnetId
      internal: true
    }
    appLogsConfiguration: {
      destination: 'log-analytics'
      logAnalyticsConfiguration: {
        customerId: logAnalytics.properties.customerId
        sharedKey: logAnalytics.listKeys().primarySharedKey
      }
    }
  }
}

resource appWeb 'Microsoft.App/containerApps@2024-03-01' = {
  name: '${namePrefix}-web'
  location: location
  tags: tags
  identity: {
    type: 'UserAssigned'
    userAssignedIdentities: {
      '${appIdentityId}': {}
    }
  }
  properties: {
    managedEnvironmentId: containerEnv.id
    configuration: {
      activeRevisionsMode: 'Multiple'
      secrets: commonSecrets
      ingress: {
        external: false
        targetPort: 8080
        transport: 'http'
        allowInsecure: true
        traffic: [
          {
            latestRevision: true
            weight: 100
          }
        ]
      }
    }
    template: {
      terminationGracePeriodSeconds: 30
      containers: [
        {
          name: 'hydrogen-web'
          image: appContainerImage
          resources: {
            cpu: json('1.0')
            memory: '2Gi'
          }
          env: concat(commonEnv, [
            {
              name: 'HYDROGEN_ROLES'
              value: 'web'
            }
          ])
          probes: [
            {
              type: 'Startup'
              httpGet: {
                path: '/healthz'
                port: 8080
                scheme: 'HTTP'
              }
              initialDelaySeconds: 15
              periodSeconds: 10
              failureThreshold: 12
            }
            {
              type: 'Readiness'
              httpGet: {
                path: '/healthz'
                port: 8080
                scheme: 'HTTP'
              }
              periodSeconds: 10
              timeoutSeconds: 5
              failureThreshold: 3
            }
            {
              type: 'Liveness'
              httpGet: {
                path: '/healthz'
                port: 8080
                scheme: 'HTTP'
              }
              periodSeconds: 30
              timeoutSeconds: 5
              failureThreshold: 3
            }
          ]
        }
      ]
      scale: {
        minReplicas: 2
        maxReplicas: 10
        rules: [
          {
            name: 'http-concurrency'
            http: {
              metadata: {
                concurrentRequests: '50'
              }
            }
          }
        ]
      }
    }
  }
}

resource appWorker 'Microsoft.App/containerApps@2024-03-01' = {
  name: '${namePrefix}-worker'
  location: location
  tags: tags
  identity: {
    type: 'UserAssigned'
    userAssignedIdentities: {
      '${appIdentityId}': {}
    }
  }
  properties: {
    managedEnvironmentId: containerEnv.id
    configuration: {
      activeRevisionsMode: 'Multiple'
      secrets: commonSecrets
    }
    template: {
      terminationGracePeriodSeconds: 60
      containers: [
        {
          name: 'hydrogen-worker'
          image: appContainerImage
          resources: {
            cpu: json('1.0')
            memory: '2Gi'
          }
          env: concat(commonEnv, [
            {
              name: 'HYDROGEN_ROLES'
              value: 'worker'
            }
          ])
          probes: [
            {
              type: 'Readiness'
              httpGet: {
                path: '/healthz'
                port: 8080
                scheme: 'HTTP'
              }
              periodSeconds: 15
              timeoutSeconds: 5
              failureThreshold: 3
            }
            {
              type: 'Liveness'
              httpGet: {
                path: '/healthz'
                port: 8080
                scheme: 'HTTP'
              }
              periodSeconds: 30
              timeoutSeconds: 5
              failureThreshold: 3
            }
          ]
        }
      ]
      scale: {
        minReplicas: 2
        maxReplicas: 6
      }
    }
  }
}

resource appReporting 'Microsoft.App/containerApps@2024-03-01' = {
  name: '${namePrefix}-reporting'
  location: location
  tags: tags
  identity: {
    type: 'UserAssigned'
    userAssignedIdentities: {
      '${appIdentityId}': {}
    }
  }
  properties: {
    managedEnvironmentId: containerEnv.id
    configuration: {
      activeRevisionsMode: 'Multiple'
      secrets: commonSecrets
      ingress: {
        external: false
        targetPort: 8080
        transport: 'http'
        allowInsecure: true
        traffic: [
          {
            latestRevision: true
            weight: 100
          }
        ]
      }
    }
    template: {
      terminationGracePeriodSeconds: 60
      containers: [
        {
          name: 'hydrogen-reporting'
          image: appContainerImage
          resources: {
            cpu: json('2.0')
            memory: '4Gi'
          }
          env: concat(commonEnv, [
            {
              name: 'HYDROGEN_ROLES'
              value: 'reporting'
            }
          ])
          probes: [
            {
              type: 'Readiness'
              httpGet: {
                path: '/healthz'
                port: 8080
                scheme: 'HTTP'
              }
              periodSeconds: 15
              timeoutSeconds: 5
              failureThreshold: 3
            }
            {
              type: 'Liveness'
              httpGet: {
                path: '/healthz'
                port: 8080
                scheme: 'HTTP'
              }
              periodSeconds: 30
              timeoutSeconds: 5
              failureThreshold: 3
            }
          ]
        }
      ]
      scale: {
        minReplicas: 2
        maxReplicas: 6
      }
    }
  }
}

resource appHub 'Microsoft.App/containerApps@2024-03-01' = if (enableHub && !empty(hubContainerImage)) {
  name: '${namePrefix}-hub'
  location: location
  tags: tags
  identity: {
    type: 'UserAssigned'
    userAssignedIdentities: {
      '${appIdentityId}': {}
    }
  }
  properties: {
    managedEnvironmentId: containerEnv.id
    configuration: {
      activeRevisionsMode: 'Multiple'
      secrets: [
        {
          name: 'hub-db-password'
          keyVaultUrl: '${keyVaultUri}secrets/hydrogen-hub-db-password'
          identity: appIdentityId
        }
      ]
      ingress: {
        external: false
        targetPort: 8081
        transport: 'http'
        allowInsecure: true
        traffic: [
          {
            latestRevision: true
            weight: 100
          }
        ]
      }
    }
    template: {
      terminationGracePeriodSeconds: 30
      containers: [
        {
          name: 'hydrogen-hub'
          image: hubContainerImage
          resources: {
            cpu: json('0.5')
            memory: '1Gi'
          }
          env: [
            {
              name: 'SERVER_PORT'
              value: '8081'
            }
            {
              name: 'HYDROGEN_ROLES'
              value: 'hub'
            }
            {
              name: 'HYDROGEN_PROXY_TRUSTED_CIDRS'
              value: gatewaySubnetCidr
            }
            {
              name: 'HYDROGEN_HUB_DB_JDBC_URL'
              value: countyJdbcUrl
            }
            {
              name: 'HYDROGEN_HUB_DB_USERNAME'
              value: hubDbUsername
            }
            {
              name: 'HYDROGEN_HUB_DB_PASSWORD'
              secretRef: 'hub-db-password'
            }
          ]
          probes: [
            {
              type: 'Readiness'
              httpGet: {
                path: '/healthz'
                port: 8081
                scheme: 'HTTP'
              }
              periodSeconds: 15
              timeoutSeconds: 5
              failureThreshold: 3
            }
            {
              type: 'Liveness'
              httpGet: {
                path: '/healthz'
                port: 8081
                scheme: 'HTTP'
              }
              periodSeconds: 30
              timeoutSeconds: 5
              failureThreshold: 3
            }
          ]
        }
      ]
      scale: {
        minReplicas: 2
        maxReplicas: 4
      }
    }
  }
}

resource dbMigrateStatusJob 'Microsoft.App/jobs@2024-03-01' = {
  name: '${namePrefix}-db-migrate-status'
  location: location
  tags: tags
  identity: {
    type: 'UserAssigned'
    userAssignedIdentities: {
      '${appIdentityId}': {}
    }
  }
  properties: {
    environmentId: containerEnv.id
    configuration: {
      triggerType: 'Manual'
      replicaTimeout: 300
      replicaRetryLimit: 0
      secrets: [
        {
          name: 'migrator-db-password'
          keyVaultUrl: '${keyVaultUri}secrets/hydrogen-migrator-db-password'
          identity: appIdentityId
        }
      ]
    }
    template: {
      containers: [
        {
          name: 'db-migrate-status'
          image: appContainerImage
          command: [
            'java'
            '-jar'
            '/app/hydrogen-app.jar'
            'db-migrate-status'
            '--url'
            controlJdbcUrl
            '--user'
            migratorDbUsername
            '--password-env'
            'HYDROGEN_MIGRATOR_PASSWORD'
            '--json'
          ]
          resources: {
            cpu: json('0.5')
            memory: '1Gi'
          }
          env: [
            {
              name: 'HYDROGEN_SQL_URL'
              value: controlJdbcUrl
            }
            {
              name: 'HYDROGEN_MIGRATOR_PASSWORD'
              secretRef: 'migrator-db-password'
            }
          ]
        }
      ]
    }
  }
}

output containerEnvironmentId string = containerEnv.id
output webAppFqdn string = appWeb.properties.configuration.ingress.fqdn
output reportingAppFqdn string = appReporting.properties.configuration.ingress.fqdn
output hubAppFqdn string = enableHub && !empty(hubContainerImage) ? appHub.properties.configuration.ingress.fqdn : ''
output migrateStatusJobName string = dbMigrateStatusJob.name
