// Key Vault for cloazure live tests (docs/architecture.md section 10).
// The pilot deploys this into a dedicated cloazure-test-kvsecrets-<id> group,
// deletes the group afterwards and purges the soft-deleted vault.

@description('Object ID of the principal that runs the live tests; granted secret permissions through an access policy.')
param testPrincipalId string

@description('Tenant of the test principal.')
param tenantId string = subscription().tenantId

@description('Vault name prefix; a hash of the resource group id makes it unique.')
param baseName string = 'cloazurekv'

@description('Known before deployment so the pilot can also clean up a partially deployed vault.')
param vaultName string = take('${baseName}${uniqueString(resourceGroup().id)}', 24)

param location string = resourceGroup().location

resource vault 'Microsoft.KeyVault/vaults@2023-07-01' = {
  name: vaultName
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
