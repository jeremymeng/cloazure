# services

One directory per service, for example `services/keyvault-secrets/`:

- `test-resources.bicep`: Azure resources for live tests;
- `live-coverage.edn`: the in-scope operations that must have `^:live` tests;
- live and recorded tests;
- `test/.../guide_test.clj`: a `^:live` test that runs the service's usage
  guide in [`docs/services/`](../docs/services/);
- `recordings/`: test-proxy recordings, produced only from live runs.

See the [Queue Storage pilot](storage-queue/README.md),
[File Share Storage pilot](storage-fileshare/README.md),
[Blob Storage pilot](storage-blob/README.md), and
[Data Lake Storage pilot](storage-datalake/README.md) for Entra ID-only
Storage fixtures and recording workflows.

Descriptors are not stored here; they live in `jeremymeng/cloazure-descriptors`.
The one exception is `contentsafety/test-descriptor.json`, a hand-written,
test-only descriptor for the API-key live test (see its README).
See [`docs/architecture.md`](../docs/architecture.md) §3 and §10. The pilot
directories are added by work items W5.2–W5.4 in [`docs/plan.md`](../docs/plan.md).
