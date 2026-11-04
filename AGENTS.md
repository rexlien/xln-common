# Agent instructions

## Testing

Before changing or running tests, read [the testing guide](src/test/testing/README.md).
It describes suite selection, discovery guards and container requirements. Exact
eligible classes and methods are in the [discovery manifest](src/test/testing/discovery-manifest.json).

- Use Java 17 and the repository's Gradle wrapper.
- For routine feedback, run `./gradlew test`; it excludes the integration suite.
- For affected integration behavior, run `./gradlew integrationTest` with
  `-PxlnIntegrationTests='fully.qualified.ClassOrPackage.*'` selecting the relevant
  registered cases. Persistence, protocol, client configuration and lifecycle
  changes require relevant integration coverage.
- Run the full `./gradlew check` before accepting dependency/platform upgrades,
  checkpoints or releases. `./gradlew build` also runs both suites and packages
  the library. A focused pass is not full-suite validation.
- Use `-PxlnUnitTests=...` or `-PxlnIntegrationTests=...` for focused execution,
  rather than `--tests`, so discovery guards validate the selected identities.
- Run the cheapest relevant class first. Stop and report a failure or 30 seconds
  without stdout/stderr. Prefer the monitored runner:
  `python3 src/test/build/run-gradle.py <tasks-and-options>`.
- Use isolated Testcontainers for external dependencies; do not test against live
  services. Keep container startup, TLS and failover tests in `src/integrationTest`.
- Preserve registered identities and frozen compatibility fixtures. Do not bypass
  guards, disable cases or regenerate historical payloads to make failures pass.
