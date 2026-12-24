# Azure AI Document Intelligence

The `documentintelligence` descriptor for API `2024-11-30` supports analyzing
documents using prebuilt models. This guide reads a one-page PDF with
`prebuilt-read`, then shows how to send the same document in JSON. Use
`prebuilt-layout` when you need layout information such as tables and
paragraphs. Custom model administration, classification, and batch analysis
are not covered.

## Connect with Microsoft Entra ID

Create a Document Intelligence resource and assign **Cognitive Services
User** on it to your principal. Sign in with `az login`. Use the resource's
custom subdomain as the endpoint, without a trailing slash or
`/documentintelligence`: the descriptor adds that path. The credential
requests a token for `https://cognitiveservices.azure.com/.default`.

Run these examples from the repository root, or replace `sample-path` with
the path to a local PDF.

```clojure
(require '[cloazure.client :as az]
         '[cloazure.core.future :as future]
         '[cloazure.descriptor :as descriptor]
         '[cloazure.identity :as identity]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def documents
  (az/client {:descriptor (descriptor/load-descriptor {:service "documentintelligence"
                                                        :api-version "2024-11-30"})
              :client :document-intelligence-client
              :endpoint "https://my-document-account.cognitiveservices.azure.com"
              :credential (identity/azure-cli-credential)
              :opts {:timeout-ms 30000}}))

(def sample-path "services/document-intelligence/fixtures/sample.pdf")
(def sample-bytes (java.nio.file.Files/readAllBytes (.toPath (io/file sample-path))))
```

## Upload a PDF and read its text

Use the stream operation to send bytes without JSON. `:content-type` is
required for this operation. Use `:pages` to limit the analyzed pages,
`:locale` to hint at the language, and `:string-index-type` to choose how
the service measures offsets and lengths.

```clojure
(def poller
  (az/begin documents {:op :analyze-document-from-stream
                       :request {:model-id "prebuilt-read"
                                 :content-type "application/pdf"
                                 :input sample-bytes
                                 :pages "1"
                                 :locale "en-US"
                                 :string-index-type "unicodeCodePoint"}}))

(def result (az/wait poller {:timeout-ms 120000}))

(str/includes? (:content result) "Cloazure document sample")
;; => true

(mapv :page-number (:pages result))
;; => [1]
```

`az/begin` sends the submission once. `az/wait` follows the service's
`Operation-Location`, honoring `Retry-After`, and returns the decoded
`analyzeResult` directly, not the surrounding status response. For large
documents, use `:pages` to limit the result: the client decodes the final
response as a Clojure map, not a stream of pages.

## Send JSON instead

Use `:analyze-document` with either `:base64-source` (give the SDK raw bytes;
the codec encodes them) or `:url-source` (give Azure a URL it can fetch). Do
not send both. The JSON operation sets `Content-Type` automatically.
Supported options include `:features` as a vector (for example
`["languages"]`) and `:output-content-format` as `"text"` or `"markdown"`
where supported by the model.

This example uses `az/begin-async` and `az/wait-async`. Both return
`CompletableFuture`; block only where you need the result.

```clojure
(def analysis
  (future/then
   (az/begin-async documents {:op :analyze-document
                              :request {:model-id "prebuilt-read"
                                        :analyze-request {:base64-source sample-bytes}}})
   #(az/wait-async % {:timeout-ms 120000})))

(str/includes? (:content (future/deref-unwrapped analysis)) "Cloazure document sample")
;; => true
```

To analyze a URL, use the same operation with this request:

```edn
{:model-id "prebuilt-read"
 :analyze-request {:url-source "https://example.com/your-document.pdf"}}
```

## Handle errors

An HTTP rejection throws `ExceptionInfo` with the HTTP status and service
error code in `ex-data`. A failed analysis throws from `az/wait`. A wait
timeout is local: it does not cancel the analysis on Azure.
