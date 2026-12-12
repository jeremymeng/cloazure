// Golden overlay in the cloazure-descriptors layout (ADR 0014): the compile entrypoint.
import "../.specs/specification/appconfiguration/data-plane/AppConfiguration/client.tsp";
import "@azure-tools/typespec-client-generator-core";

using Azure.ClientGenerator.Core;
using AzureAppConfiguration;

namespace CloazureCustomizations;

// "application/json" and "application/*+json" both kebab-case to "application-json".
// Same fix as the spec's Go customization, scoped to clojure.
union PutKeyValueRequestContentTypeClojure {
  "application/vnd.microsoft.appconfig.kv+json",
  "application/vnd.microsoft.appconfig.kvset+json",
  "application/json",
  "text/json",

  @clientName("applicationAnyJson", "clojure")
  "application/*+json",

  "application/json-patch+json",
}
@@clientName(PutKeyValueRequestContentTypeClojure, "PutKeyValueRequestContentType", "clojure");
@@alternateType(PutKeyValueRequestContentType.contentType, PutKeyValueRequestContentTypeClojure, "clojure");
@@scope(PutKeyValueRequestContentTypeClojure, "clojure");

// AzureAppConfiguration.Error and Azure.Core.Foundations.Error share the TCGC name "Error";
// Java and Python rename the core one to CommonError.
@@clientName(Azure.Core.Foundations.Error, "CommonError", "clojure");
