targetScope = 'resourceGroup'

// Two inexpensive, unprivileged resources force a continuation at $top=1.
resource identities 'Microsoft.ManagedIdentity/userAssignedIdentities@2023-01-31' = [for name in ['alpha', 'beta']: {
  name: 'cloazure-pilot-${name}'
  location: resourceGroup().location
  tags: {
    cloazurePilotItem: name
  }
}]
