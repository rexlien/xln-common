# Build configuration checks

From xln-common with Java 17, run:

```sh
./gradlew verifyToolchainConfiguration --init-script src/test/build/toolchain-configuration.gradle --console=plain --no-daemon
```

The xln library imports the canonical Boot BOM and approved security exceptions through the shared [dependency policy](../../../buildSrc/common-gradle/dependency-management.md); it does not request or apply the Boot Gradle plugin. The shared application `boot.gradle` applies the same policy after Boot's automatic BOM import. Generator lookups wait for both the final policy and common repository setup, then complete before protobuf finalizes its tools. This check verifies the configured Gradle/plugin versions, Java toolchain and Java/Kotlin/Scala targets, Java UTF-8 and Java/Kotlin parameter metadata, Boot/Kotlin managed-version agreement, independently expected Jackson/codec management and final generator versions, absence of Boot application tasks, and the enabled plain unclassified library JAR. It has no dependency on source compilation, tests, containers, runtime resolution or archive creation. A pass does not qualify production compilation, dependency alignment or the contents of the eventual JAR; those remain later migration checks.

The dependency boundary checks are opt-in init-script tasks:

```sh
python3 src/test/build/run-gradle.py verifyDependencyDeclarations --init-script src/test/build/dependency-boundary.gradle --console=plain --no-daemon
python3 src/test/build/run-gradle.py verifyResolvedDependencyBoundary --init-script src/test/build/dependency-boundary.gradle --console=plain --no-daemon
```

The first check is configuration only and rejects runtime build plugins, independently pinned managed families, obsolete modules and production inclusion of buildSrc sources. It also requires Scala 2.13.18, coherent `_2.13` modules and exactly upstream Spark 4.2.1 core/sql/kubernetes declarations in compileOnly. The second independently resolves nine scopes: `compileClasspath`, `compileProtoPath`, unit/integration compile classpaths, all three runtime classpaths, the Gradle build classpath and the isolated `r2dbcExecutableLoader` fixture configuration. It fails on unresolved edges, managed version mismatches, mixed Scala binaries, custom Spark versions or competing LZ4 providers, then writes sorted components and dependency edges to `src/test/build/dependency-inventory.json` (or `-PdependencyInventoryOutput=<path>`). The loader scope must contain only the versionless Boot-managed published loader; application graphs reject that fixture-only dependency, and the build graph rejects the Boot plugin, marker, buildpack platform and loader-tools. Runtime graphs also reject Spark and build implementation code. Compile-only Spark transitives may legitimately contain Groovy; that does not grant runtime permission. buildSrc's implicit Gradle Groovy helper remains compiled by Gradle for build use; it is not a production source root. The runner watches direct stdout/stderr, terminates after 30 seconds of silence and redacts suspicious credential assignments before display. Stop on any unexpected verification failure.

The runner records launcher descendants by PID and process start identity while
they are attached, including daemons and workers that start separate process
groups. Normal completion and interruption both clean up the captured owned
processes with bounded TERM/KILL waits and verify they have ceased. Preexisting
daemons outside that ancestry are excluded. Silence retains exit 124; a TERM
request retains exit 143. Process-inspection or cleanup failures remain errors.
Only actual Gradle stdout/stderr resets the silence deadline.

Run the controlled cleanup regression separately from the JUnit manifests:

```sh
python3 src/test/build/run-gradle-cleanup-test.py
```

It copies the runner into a private temporary fixture and launches a fake wrapper
with an actual detached daemon and detached worker. After a readiness handshake,
it sends TERM to the runner, requires exit 143 and complete owned-process cleanup,
and verifies that an unrelated control process remains alive. The detached
children ignore TERM to exercise the KILL fallback. The test's `finally` block
removes its own process leaks and temporary directory even when the assertion
fails. No Gradle, Docker or network operation runs; Java 17 discovery uses the
runner's existing macOS `java_home` command. This manual harness does not change
the unit or integration identity counts.

Checkpoint 2.3 separately verifies real protobuf include artifact extraction without compiling application sources:

```sh
python3 src/test/build/run-gradle.py extractIncludeProto --console=plain --no-daemon --info
```

The security policy aligns Jackson 2 modules to 2.21.8, Jackson 3 modules to 3.1.8 and their shared annotations to 2.21, using the two published BOMs. It manages `at.yawk.lz4:lz4-java:1.11.4`, `zstd-jni:1.5.7-14` and `snappy-java:1.1.10.10`; Kafka stays Boot-managed at 4.2.2. Declaration checks still reject independent pins, including pins matching these fixes. Resolved checks independently assert every present Jackson/codec component in all nine graphs, require the Jackson families in all application scopes and the codecs in runtime and Spark/protobuf compile scopes, and retain every other platform, Scala/Spark, loader and competing-provider check. The R2DBC executable fixture also requires the fixed JARs in its actual nested archive.

The shared policy also manages Spark's provided transitives: Vert.x 4.5.36,
Ivy 2.6.0, Parquet 1.18.1, XMLSchema 2.3.3 and ZooKeeper/jute 3.9.6. Graph checks
require the affected components in the Spark/protobuf compile graphs and verify
aligned siblings whenever present. Spark remains compile-only at 4.2.1, and Boot
retains Netty ownership. Run the Spark API consumer check as well as `check` and
an unfiltered Snyk scan; a runtime-only scan cannot qualify this provided graph.

The shared application convention has an isolated regression check, independent
of deferred consumer migrations. Stage a new temporary directory, then run each
order through the same monitored runner:

```sh
python3 src/test/build/prepare-application-conventions.py /tmp/xln-application-conventions
python3 src/test/build/run-gradle.py --project-dir /tmp/xln-application-conventions/common-first verifySharedApplicationConvention --console=plain --no-daemon
python3 src/test/build/run-gradle.py --project-dir /tmp/xln-application-conventions/boot-first verifySharedApplicationConvention --console=plain --no-daemon
```

The helper stages only the four required shared scripts/properties and the
existing Gradle dependency helper class; it never copies `gradle.properties`,
consumer source or credentials, and refuses to overwrite an existing staging
directory. The checks use the actual shared scripts in both `common.gradle`
before `boot.gradle` and the reverse order. They verify Boot's automatic BOM
import, the final managed generator values, real Java/gRPC/Kotlin generation from
a tiny protocol, selected Jackson/codec/Kafka versions in real compile/runtime
graphs and generated Maven dependency management. Gradle imports Boot then the
Jackson 2 and Jackson 3 BOMs; the publishing plugin reverses these for Maven's
first-import precedence, so the published POM must contain Jackson 3, Jackson 2,
then exactly one Boot import. No generated or application source compiles,
container starts or application launches. This does not qualify consumer
migration or application-plugin transitive tooling security.

Checkpoint 3.1 additionally checks the actual inferred Scala compiler classpath and a separately compiled downstream consumer:

```sh
python3 src/test/build/run-gradle.py verifySparkPublicApiCompatibility --init-script src/test/build/spark-compatibility.gradle --console=plain --no-daemon --info
```

This requires real production compilation first. It checks Scala compiler/library/reflect 2.13.18, calls the public `SparkConfig.build` returning upstream `SparkConf`, and implements and invokes `SparkRunner.run(ConfigurableApplicationContext)` from Scala 2.13. Spark is provided only on this verification classpath; no Spark cluster or Spring application starts, and the normal library runtime remains Spark-free. A compiler failure is not a passing linkage result.

The R2DBC integration suite also prepares a separate executable fixture through
[`r2dbc-compatibility.gradle`](r2dbc-compatibility.gradle). It compiles the
[`R2DBC executable consumer`](../fixtures/xln/common/r2dbc/R2dbcExecutableCompatibility.java),
uses Gradle's core `Jar` task with the isolated, published
`org.springframework.boot:spring-boot-loader` artifact to assemble a Boot
executable archive, and passes its location to `integrationTest`. Loader classes
and license/notice resources remain at the archive root, actual main/fixture
classes go under `BOOT-INF/classes`, and the complete normal runtime JARs remain
untouched and stored without compression under `BOOT-INF/lib`. The manifest
selects Boot's `JarLauncher` and the existing executable consumer. Archive checks
verify this layout and runtime dependency inventory. The owning
MySQL test launches it against its isolated container and requires successful
provider discovery and an actual query through Boot's nested dependency
classloader. Application resources and profiles are excluded from this fixture.
The loader configuration is a separate ninth graph for inventory and security
scanning; it is absent from application runtime graphs and the production plain
JAR. No Boot Gradle plugin or loader-tools is used to package this fixture. Neither fixture
packaging nor unit option assertions alone qualify MySQL/TLS behavior.

```sh
python3 src/test/build/run-gradle.py integrationTest -PxlnIntegrationTests='xln.common.r2dbc.*' --console=plain --no-daemon --info
```

The native driver replacement must remain versionless under Boot management;
declaration and resolved-graph guards reject retained jasync components and
independently pinned asyncer versions. Existing synchronous JDBC interfaces and
dependencies remain outside this reactive-driver replacement.

After source migration restores compilation, checkpoint 6 must run the real archive check:

```sh
python3 src/test/build/run-gradle.py verifyLibraryArchive --init-script src/test/build/dependency-boundary.gradle --console=plain --no-daemon
```

This depends on the actual `jar` task and resolved graph check, requires real production classes, opens that JAR and rejects build implementation/executable packaging entries. Do not substitute an old or synthetic JAR, exclude production sources to make it pass, or claim that the declaration check inspected an archive. No production compilation, tests or archive task is authorized in checkpoint 2.2. Dependency resolution is not security or behavior qualification; fresh unfiltered scans and relevant behavior checks must qualify the security policy.
