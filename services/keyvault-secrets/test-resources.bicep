// Key Vault for cloazure live tests (docs/architecture.md section 10).
// cloazure.client-live-test deploys this into a dedicated resource group
// named cloazure-test-kvsecrets-<id>, deletes the group afterwards and purges
// the soft-deleted vault.

@description('Object ID of the principal that runs the live tests; granted secret permissions through an access policy.')
param testPrincipalId string

@description('Tenant of the test principal.')
param tenantId string = subscription().tenantId

@description('Vault name prefix; a hash of the resource group id makes it unique.')
param baseName string = 'cloazurekv'

param location string = resourceGroup().location

resource vault 'Microsoft.KeyVault/vaults@2023-07-01' = {
  name: take('${baseName}${uniqueString(resourceGroup().id)}', 24)
  location: location
  tags: {
    purpose: 'cloazure-live-test'
  }
  properties: {
    tenantId: tenantId
    sku: {
      family: 'A'
      name: 'standard'
    }
    // Access policies avoid needing role-assignment write permission and
    // apply immediately, unlike RBAC role assignments.
    enableRbacAuthorization: false
    enableSoftDelete: true
    softDeleteRetentionInDays: 7
    accessPolicies: [
      {
        tenantId: tenantId
        objectId: testPrincipalId
        permissions: {
          secrets: [
            'get'
            'list'
            'set'
            'delete'
            'recover'
            'backup'
            'restore'
            'purge'
          ]
        }
      }
    ]
  }
}

output keyvaultUrl string = vault.properties.vaultUri
output keyvaultName string = vault.name
