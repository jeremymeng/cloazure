// Disposable resources for the cloazure Load Testing live test
// (docs/architecture.md section 10). A subscription-scope deployment creates
// the dedicated cloazure-test-loadtesting-<id> group, then deploys the Load
// Testing resource and its role assignment into it. The pilot deletes the
// group and this deployment record afterwards.
targetScope = 'subscription'

@description('Name of the new resource group; the pilot refuses to reuse an existing group.')
param groupName string

@description('Object ID of the principal that runs the live tests; granted Load Test Contributor on the resource.')
param testPrincipalId string

@description('Known before deployment so the pilot can name it in diagnostics.')
param resourceName string

param location string = deployment().location

resource group 'Microsoft.Resources/resourceGroups@2024-03-01' = {
  name: groupName
  location: location
  tags: {
    purpose: 'cloazure-live-test'
  }
}

module loadTest 'load-test.bicep' = {
  name: 'cloazure-loadtesting'
  scope: group
  params: {
    testPrincipalId: testPrincipalId
    resourceName: resourceName
    location: location
  }
}

output dataPlaneUri string = loadTest.outputs.dataPlaneUri
