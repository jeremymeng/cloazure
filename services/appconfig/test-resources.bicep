// App Configuration store for cloazure live tests (docs/architecture.md section 10).
// The pilot deploys this into a dedicated cloazure-test-appconfig-<id> group,
// deletes the group afterwards and purges the soft-deleted store.

@description('Object ID of the principal that runs the live tests; granted App Configuration Data Owner on the store.')
param testPrincipalId string

@description('Store name prefix; a hash of the resource group id makes it unique.')
param baseName string = 'cloazureac'

@description('Known before deployment so the pilot can also clean up a partially deployed store.')
param storeName string = take('${baseName}${uniqueString(resourceGroup().id)}', 50)

param location string = resourceGroup().location

// App Configuration Data Owner (built-in role).
var dataOwnerRoleId = '5ae67dd6-50cb-40e7-96ff-dc2bfa4b606b'

resource store 'Microsoft.AppConfiguration/configurationStores@2024-05-01' = {
  name: storeName
  location: location
  tags: {
    purpose: 'cloazure-live-test'
  }
  sku: {
    name: 'standard'
  }
  properties: {
    // Entra ID only: access keys and connection strings are disabled.
    disableLocalAuth: true
    enablePurgeProtection: false
    softDeleteRetentionInDays: 1
    publicNetworkAccess: 'Enabled'
  }
}

resource dataOwner 'Microsoft.Authorization/roleAssignments@2022-04-01' = {
  scope: store
  name: guid(store.id, testPrincipalId, dataOwnerRoleId)
  properties: {
    roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', dataOwnerRoleId)
    principalId: testPrincipalId
  }
}

output endpoint string = store.properties.endpoint
output storeName string = store.name
