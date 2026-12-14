// Azure Load Testing resource and data-plane role assignment for cloazure live
// tests (docs/architecture.md section 10). Deployed by test-resources.bicep into
// the dedicated group it creates. Load Testing resources have no soft delete.

@description('Object ID of the principal that runs the live tests; granted Load Test Contributor on the resource.')
param testPrincipalId string

@description('Known before deployment so the pilot can name it in diagnostics.')
param resourceName string

param location string = resourceGroup().location

// Load Test Contributor (built-in role): create, update and delete tests.
var contributorRoleId = '749a398d-560b-491b-bb21-08924219302e'

resource loadTest 'Microsoft.LoadTestService/loadTests@2022-12-01' = {
  name: resourceName
  location: location
  tags: {
    purpose: 'cloazure-live-test'
  }
  properties: {
    description: 'cloazure live test resource'
  }
}

resource contributor 'Microsoft.Authorization/roleAssignments@2022-04-01' = {
  scope: loadTest
  name: guid(loadTest.id, testPrincipalId, contributorRoleId)
  properties: {
    roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', contributorRoleId)
    principalId: testPrincipalId
  }
}

output dataPlaneUri string = loadTest.properties.dataPlaneURI
