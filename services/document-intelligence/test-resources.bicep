@description('Globally unique account name, also used as the Entra ID endpoint subdomain.')
param accountName string

@description('Object ID of the signed-in test principal.')
param testPrincipalId string

param location string = resourceGroup().location

resource account 'Microsoft.CognitiveServices/accounts@2024-10-01' = {
  name: accountName
  location: location
  kind: 'FormRecognizer'
  tags: { purpose: 'cloazure-live-test' }
  sku: { name: 'S0' }
  properties: {
    customSubDomainName: accountName
    disableLocalAuth: true
    publicNetworkAccess: 'Enabled'
  }
}

var cognitiveServicesUser = subscriptionResourceId(
  'Microsoft.Authorization/roleDefinitions',
  'a97b65f3-24c7-4388-baec-2e87135dc908'
)

resource role 'Microsoft.Authorization/roleAssignments@2022-04-01' = {
  name: guid(account.id, testPrincipalId, cognitiveServicesUser)
  scope: account
  properties: {
    principalId: testPrincipalId
    roleDefinitionId: cognitiveServicesUser
  }
}

output endpoint string = account.properties.endpoint
