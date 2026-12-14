// Azure AI Content Safety account for the cloazure API-key live test (issue #109).
// The pilot deploys this into a dedicated cloazure-test-contentsafety-<id> group,
// deletes the group afterwards and purges the soft-deleted account.

@description('Account name; also the custom subdomain of its endpoint. Known before deployment so a partial deployment can be cleaned up.')
param accountName string

@description('F0 (free) by default. Override with CLOAZURE_CONTENT_SAFETY_SKU=S0 when the subscription already has its free account.')
@allowed([
  'F0'
  'S0'
])
param skuName string = 'F0'

param location string = resourceGroup().location

resource account 'Microsoft.CognitiveServices/accounts@2024-10-01' = {
  name: accountName
  location: location
  kind: 'ContentSafety'
  tags: {
    purpose: 'cloazure-live-test'
  }
  sku: {
    name: skuName
  }
  properties: {
    customSubDomainName: accountName
    publicNetworkAccess: 'Enabled'
    // The live test authenticates with an account key, so local auth stays on.
    disableLocalAuth: false
  }
}

// Keys are read with `az cognitiveservices account keys list` in the test
// process, never as deployment outputs (which persist in deployment history).
output endpoint string = account.properties.endpoint
