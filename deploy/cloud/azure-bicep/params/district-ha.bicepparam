// Hydrogen SIS — District Multi-AZ High-Availability Parameter File
// Supply secret values strictly via environment variables or Key Vault references; never commit plaintext credentials.

using '../main.bicep'

param location = 'eastus2'
param namePrefix = 'hydrogen-district-ha'
param sqlAdminLogin = 'hydrogen_sqladmin'
param sqlAdminPassword = readEnvironmentVariable('HYDROGEN_SQL_ADMIN_PASSWORD')
param appContainerImage = 'registry.example.edu/hydrogen/hydrogen-sis:v080'
param hubContainerImage = 'registry.example.edu/hydrogen/hydrogen-hub:v080'
param enableHub = false
param tlsCertificateKeyVaultSecretId = readEnvironmentVariable('HYDROGEN_TLS_CERT_KV_SECRET_ID')
param enforceTls13Minimum = true
param enableSqlFailoverGroup = false
param partnerManagedInstanceId = ''
param sqlVCores = 8
param sqlStorageSizeInGB = 512
param tags = {
  application: 'hydrogen-sis'
  environment: 'production'
  resilience: 'multi-az'
  managedBy: 'bicep'
}
