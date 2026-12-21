@description('Object ID of the principal running the Azure Files pilot.')
param testPrincipalId string
param accountName string
param location string = resourceGroup().location

var privilegedContributorRoleId = '69566ab7-960f-475b-8e7c-b3118f30c6bd'
var readerRoleId = 'acdd72a7-3385-48ef-bd42-f606fba81ae7'

resource account 'Microsoft.Storage/storageAccounts@2023-05-01' = {
  name: accountName
  location: location
  kind: 'StorageV2'
  sku: {
    name: 'Standard_LRS'
  }
  properties: {
    allowSharedKeyAccess: false
    allowBlobPublicAccess: false
    supportsHttpsTrafficOnly: true
    minimumTlsVersion: 'TLS1_2'
    publicNetworkAccess: 'Enabled'
  }
}

resource fileService 'Microsoft.Storage/storageAccounts/fileServices@2023-05-01' existing = {
  parent: account
  name: 'default'
}

resource share 'Microsoft.Storage/storageAccounts/fileServices/shares@2023-05-01' = {
  parent: fileService
  name: 'pilot-share'
  properties: {
    enabledProtocols: 'SMB'
    shareQuota: 1
    metadata: {
      purpose: 'pilot'
    }
  }
}

resource privilegedContributor 'Microsoft.Authorization/roleAssignments@2022-04-01' = {
  name: guid(account.id, testPrincipalId, privilegedContributorRoleId)
  scope: account
  properties: {
    principalId: testPrincipalId
    roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', privilegedContributorRoleId)
  }
}

resource shareReader 'Microsoft.Authorization/roleAssignments@2022-04-01' = {
  name: guid(account.id, testPrincipalId, readerRoleId)
  scope: account
  properties: {
    principalId: testPrincipalId
    roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', readerRoleId)
  }
}

output endpoint string = account.properties.primaryEndpoints.file
