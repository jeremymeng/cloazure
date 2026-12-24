@description('Object ID of the principal running the Key Vault Keys pilot.')
param testPrincipalId string
param vaultName string
param location string = resourceGroup().location

var cryptoOfficerRoleId = '14b46e9e-c2b7-41b4-b07b-48a6ebf60603'

resource vault 'Microsoft.KeyVault/vaults@2023-07-01' = {
  name: vaultName
  location: location
  tags: {
    purpose: 'cloazure-live-test'
  }
  properties: {
    tenantId: subscription().tenantId
    sku: {
      family: 'A'
      name: 'standard'
    }
    enableRbacAuthorization: true
    enableSoftDelete: true
    softDeleteRetentionInDays: 7
  }
}

resource cryptoOfficer 'Microsoft.Authorization/roleAssignments@2022-04-01' = {
  scope: vault
  name: guid(vault.id, testPrincipalId, cryptoOfficerRoleId)
  properties: {
    principalId: testPrincipalId
    roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', cryptoOfficerRoleId)
  }
}

output keyvaultUrl string = vault.properties.vaultUri
