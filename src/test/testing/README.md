# Test discovery and isolation

The [discovery manifest](discovery-manifest.json) lists exact eligible class and
method identities for both safe tasks. The twelve serializer cases preserve the
checkpoint-1.1 identities and fixture bytes; only the JUnit annotation/assertion
API is translated to Jupiter. The separate integration smoke owns a single Redis
container and checks the harness with PING, not application Redis contracts.

All 12 legacy classes / 38 declarations have explicit method-level dispositions:
32 replaced, five characterized with stated limitations, and one retired empty
method. Exact replacement identities, reasons and qualifications are recorded in
`methodDispositions`; several old methods may share an owning replacement.
`legacyDispositionComplete` means every declaration is accounted for.
`legacyCoverageComplete` remains false because characterization does not prove
the original positive contract. Known limits include synchronous Redis cache and
prefix/eviction behavior, default Redis array-script decoding, direct invalid
protobuf producer rejection, the minimum-integer random offset, and controlled
DTask handling without real scheduler timing. These are not repaired by passing
characterization tests. All legacy source files remain in place.
Safe compiler roots are restricted to
the manifest's capability directories (the old Kotlin plugin also discovers
Kotlin files under Java roots and does not honor Java exclusions). Their directory
is excluded from safe Java/Kotlin compilation and discovery, and legacy application profiles/XML are
excluded from test resources. JUnit Platform enables only the Jupiter engine.
Broad `TestApplication` contexts and old profiles are never eligible for either
safe task. Future replacements must update the manifest with exact identities.

`verifyTestIsolation` checks exact legacy method maps, registered replacement
identities, legal retirement references and consistent completeness flags. It
also checks legacy declarations, every runnable source's
existence, and both source sets' complete Java/Kotlin compiler inputs and
resources. Separate dependency preflights check compiled classes and candidate
class selection even when a Test task would otherwise be `NO-SOURCE`. Each Test
task compares executed identities with the manifest and fails on missing, extra
or skipped cases. A finalizer requires verified execution in the current
invocation, including when the Test task is skipped; up-to-date/cache reuse is
disabled. Prior XML cannot satisfy this current-execution requirement.

Kotlin's source view may include registered Java inputs for joint compilation;
the guard checks Kotlin files against the Kotlin inventory and permits Java files
only when they are explicitly registered in the Java inventory.

Unfiltered execution requires the full manifest. Focused execution uses
`-PxlnUnitTests=...` or `-PxlnIntegrationTests=...`: comma-separated fully qualified
class or class.method selectors, with `*` as the only wildcard. These properties
configure both Gradle's public TestFilter and the guard's expected identities.
An empty/absent selection fails; missing, extra or skipped execution still fails.
`--tests` is not the focused-selection interface because Gradle's public
TestFilter does not expose command-line selectors. An additional `--tests` that
narrows the registered selection fails closed at the identity guard. Use
`verifyFocusedTestSelection` for configuration-only checks of selection behavior;
this does not prove actual test execution or production compilation.

## Choosing a test run

Gradle's standard `test` task runs the registered unit suite. This project's
separate `integrationTest` source set and task keep integration cases out of
routine `test` runs; an agent instruction file does not enforce that boundary.
`check` explicitly depends on both tasks, so `build` also runs both suites.

Choose the command by the validation needed:

| Purpose | Command from xln-common |
| --- | --- |
| Routine unit feedback | `./gradlew test` |
| Integration feedback for an affected capability | `./gradlew integrationTest -PxlnIntegrationTests='xln.common.redis.*'` (replace the selector with the affected capability) |
| Full checkpoint or release validation | `./gradlew check` (or `./gradlew build` when packaging is also needed) |

Run relevant integration cases when changing persistence, client configuration,
protocols or lifecycle behavior. Dependency/platform upgrades require the full
suite before checkpoint acceptance or release. A focused run proves only its
selected identities; do not report it as full-suite validation. Keep the full
integration task enabled rather than routinely bypassing it with `-x` or disabled
tests. Container startup, TLS and failover cases belong in the integration suite.

Run the cheapest selected class first:

```sh
./gradlew test -PxlnUnitTests=xln.common.serializer.GenericJacksonRedisSerializerTest --console=plain --no-daemon
./gradlew integrationTest -PxlnIntegrationTests=xln.common.testing.ContainerSmokeTest --console=plain --no-daemon
```

After the source/resource/identity audit, `test` and `integrationTest` contain only
the manifest's safe identities; `check` includes both. Stop and report if the
first smoke fails or stdout/stderr is silent for 30 seconds. Do not run the old
legacy contexts to measure discovery.

Container smoke: pinned `redis:8.2.2-alpine`, dynamically mapped port, 30-second
readiness timeout, 90-second test deadline, 2-second socket connect/read timeouts,
no shared keys or reusable container/network. The client closes before `stop()`;
`stop()` is in `finally`, including startup failure. Docker absence fails the test.
All Gradle Test tasks disable Ryuk for Rancher Desktop and do not inherit arbitrary
Gradle JVM system properties into tests. No production profile/configuration is
loaded. Historical checkpoint 1.2 retained Testcontainers core 1.17.6 for its
passing smoke. The upgraded stack uses Boot-managed Testcontainers 2.0.5;
isolated Mongo, MySQL/R2DBC, Redis, Kafka and etcd fixtures now exercise actual
owning boundaries. Images are pinned and endpoints dynamically allocated.
The two etcd reconnect cases keep a private loopback relay endpoint stable
across actual same-container process restart and backend host-port relocation;
they do not require Docker to preserve its published port. Their actual client
endpoint, channel and relay listener remain unchanged. These tests qualify the
listed synthetic scenarios, not production topology or final security remediation.
