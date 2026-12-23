// Hydrogen SIS — Multi-AZ Azure Application Gateway WAF_v2
// Enforces WAF Prevention mode (OWASP 3.2), TLS 1.3 minimum / AppGwSslPolicy20220101S,
// Key Vault TLS certificates via Managed Identity, and /healthz backend health probes.

@description('Azure region for Application Gateway resources.')
param location string

@description('Resource naming prefix.')
param namePrefix string

@description('Application Gateway subnet ID.')
param gatewaySubnetId string

@description('User-Assigned Managed Identity resource ID for reading TLS certs from Key Vault.')
param gatewayIdentityId string

@description('Key Vault secret URI for the HTTPS TLS certificate.')
param tlsCertificateKeyVaultSecretId string

@description('Internal FQDN of the hydrogen-web Container App.')
param webBackendFqdn string

@description('Optional internal FQDN of the hydrogen-hub Container App.')
param hubBackendFqdn string = ''

@description('When true, enforces TLS 1.3 minimum via CustomV2; when false, applies AppGwSslPolicy20220101S.')
param enforceTls13Minimum bool = true

@description('Resource tags applied to gateway resources.')
param tags object = {}

var appGwName = '${namePrefix}-appgw'
var hasHub = !empty(hubBackendFqdn)

resource publicIp 'Microsoft.Network/publicIPAddresses@2024-01-01' = {
  name: '${namePrefix}-pip-appgw'
  location: location
  tags: tags
  sku: {
    name: 'Standard'
    tier: 'Regional'
  }
  zones: [
    '1'
    '2'
    '3'
  ]
  properties: {
    publicIPAllocationMethod: 'Static'
  }
}

resource wafPolicy 'Microsoft.Network/ApplicationGatewayWebApplicationFirewallPolicies@2024-01-01' = {
  name: '${namePrefix}-waf-policy'
  location: location
  tags: tags
  properties: {
    policySettings: {
      state: 'Enabled'
      mode: 'Prevention'
      requestBodyCheck: true
      maxRequestBodySizeInKb: 128
      fileUploadLimitInMb: 100
    }
    managedRules: {
      managedRuleSets: [
        {
          ruleSetType: 'OWASP'
          ruleSetVersion: '3.2'
        }
        {
          ruleSetType: 'Microsoft_BotManagerRuleSet'
          ruleSetVersion: '1.0'
        }
      ]
    }
  }
}

resource appGateway 'Microsoft.Network/applicationGateways@2024-01-01' = {
  name: appGwName
  location: location
  tags: tags
  zones: [
    '1'
    '2'
    '3'
  ]
  identity: {
    type: 'UserAssigned'
    userAssignedIdentities: {
      '${gatewayIdentityId}': {}
    }
  }
  properties: {
    sku: {
      name: 'WAF_v2'
      tier: 'WAF_v2'
    }
    autoscaleConfiguration: {
      minCapacity: 2
      maxCapacity: 10
    }
    firewallPolicy: {
      id: wafPolicy.id
    }
    sslPolicy: enforceTls13Minimum
      ? {
          policyType: 'CustomV2'
          minProtocolVersion: 'TLSv1_3'
        }
      : {
          policyType: 'Predefined'
          policyName: 'AppGwSslPolicy20220101S'
        }
    sslCertificates: [
      {
        name: 'hydrogen-tls-cert'
        properties: {
          keyVaultSecretId: tlsCertificateKeyVaultSecretId
        }
      }
    ]
    gatewayIPConfigurations: [
      {
        name: 'appgw-ip-config'
        properties: {
          subnet: {
            id: gatewaySubnetId
          }
        }
      }
    ]
    frontendIPConfigurations: [
      {
        name: 'appgw-frontend-ip'
        properties: {
          publicIPAddress: {
            id: publicIp.id
          }
        }
      }
    ]
    frontendPorts: [
      {
        name: 'port-80'
        properties: {
          port: 80
        }
      }
      {
        name: 'port-443'
        properties: {
          port: 443
        }
      }
    ]
    probes: [
      {
        name: 'probe-healthz'
        properties: {
          protocol: 'Http'
          path: '/healthz'
          interval: 15
          timeout: 5
          unhealthyThreshold: 3
          pickHostNameFromBackendHttpSettings: true
          match: {
            statusCodes: [
              '200'
            ]
          }
        }
      }
    ]
    backendAddressPools: concat(
      [
        {
          name: 'pool-hydrogen-web'
          properties: {
            backendAddresses: [
              {
                fqdn: webBackendFqdn
              }
            ]
          }
        }
      ],
      hasHub
        ? [
            {
              name: 'pool-hydrogen-hub'
              properties: {
                backendAddresses: [
                  {
                    fqdn: hubBackendFqdn
                  }
                ]
              }
            }
          ]
        : []
    )
    backendHttpSettingsCollection: [
      {
        name: 'bhs-hydrogen-web'
        properties: {
          port: 80
          protocol: 'Http'
          cookieBasedAffinity: 'Disabled'
          requestTimeout: 60
          pickHostNameFromBackendAddress: true
          probe: {
            id: resourceId('Microsoft.Network/applicationGateways/probes', appGwName, 'probe-healthz')
          }
        }
      }
    ]
    httpListeners: [
      {
        name: 'listener-http'
        properties: {
          frontendIPConfiguration: {
            id: resourceId('Microsoft.Network/applicationGateways/frontendIPConfigurations', appGwName, 'appgw-frontend-ip')
          }
          frontendPort: {
            id: resourceId('Microsoft.Network/applicationGateways/frontendPorts', appGwName, 'port-80')
          }
          protocol: 'Http'
        }
      }
      {
        name: 'listener-https'
        properties: {
          frontendIPConfiguration: {
            id: resourceId('Microsoft.Network/applicationGateways/frontendIPConfigurations', appGwName, 'appgw-frontend-ip')
          }
          frontendPort: {
            id: resourceId('Microsoft.Network/applicationGateways/frontendPorts', appGwName, 'port-443')
          }
          protocol: 'Https'
          sslCertificate: {
            id: resourceId('Microsoft.Network/applicationGateways/sslCertificates', appGwName, 'hydrogen-tls-cert')
          }
        }
      }
    ]
    redirectConfigurations: [
      {
        name: 'redirect-http-to-https'
        properties: {
          redirectType: 'Permanent'
          targetListener: {
            id: resourceId('Microsoft.Network/applicationGateways/httpListeners', appGwName, 'listener-https')
          }
          includePath: true
          includeQueryString: true
        }
      }
    ]
    requestRoutingRules: [
      {
        name: 'rule-https-web'
        properties: {
          priority: 100
          ruleType: 'Basic'
          httpListener: {
            id: resourceId('Microsoft.Network/applicationGateways/httpListeners', appGwName, 'listener-https')
          }
          backendAddressPool: {
            id: resourceId('Microsoft.Network/applicationGateways/backendAddressPools', appGwName, 'pool-hydrogen-web')
          }
          backendHttpSettings: {
            id: resourceId('Microsoft.Network/applicationGateways/backendHttpSettingsCollection', appGwName, 'bhs-hydrogen-web')
          }
        }
      }
      {
        name: 'rule-http-redirect'
        properties: {
          priority: 200
          ruleType: 'Basic'
          httpListener: {
            id: resourceId('Microsoft.Network/applicationGateways/httpListeners', appGwName, 'listener-http')
          }
          redirectConfiguration: {
            id: resourceId('Microsoft.Network/applicationGateways/redirectConfigurations', appGwName, 'redirect-http-to-https')
          }
        }
      }
    ]
  }
}

output applicationGatewayId string = appGateway.id
output publicIpAddress string = publicIp.properties.ipAddress
output wafPolicyId string = wafPolicy.id
