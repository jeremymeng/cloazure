# services

One directory per service, for example `services/keyvault-secrets/`:

- `test-resources.bicep`: Azure resources for live tests;
- `live-coverage.edn`: the in-scope operations that must have `^:live` tests;
- live and recorded tests;
- `test/.../guide_test.clj`: a `^:live` test that runs the service's usage
  guide in [`docs/services/`](../docs/services/);
- `recordings/`: test-proxy recordings, produced only from live runs.

Descriptors are not stored here; they live in `jeremymeng/cloazure-descriptors`.
See [`docs/architecture.md`](../docs/architecture.md) §3 and §10. The pilot
directories are added by work items W5.2–W5.4 in [`docs/plan.md`](../docs/plan.md).
