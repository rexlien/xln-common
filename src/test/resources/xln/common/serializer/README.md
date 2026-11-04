# Historical serializer compatibility fixtures

These frozen resources record synthetic persisted values produced with the
original Spring Boot 2 serializer stack. Regular regression tests read them
without regenerating the data or adding historical dependency overrides to the
library or buildSrc.

## Original sources and dependency provenance

The historical producer extracts an explicit source allowlist from xln-common
commit `7de92a7105e4e6f08abe5dfd976eaaf49511a3a8` and verifies source checksums.
The matching buildSrc baseline is
`79260bc4d998605a1397abd8b8b51dd3fb0c2863`.

The isolated reconstruction uses Jackson 2.11.4, Spring context 5.3.8,
Spring Data Redis 2.4.8, Kotlin 1.6.21, Scala 2.12.15, protobuf 3.25.1
and Lombok 1.18.22. The scalar/Gson suite also checks Gson 2.8.9.
Each resource directory records artifact hashes, loaded runtime versions,
producer provenance and original reader observations. Recorded observations
are distinct from reconstructed dependency selections.

## Frozen resource suites

Resources are under `src/test/resources/xln/common/serializer/`:

- `boot2-baseline`: the initial persisted serializer baseline.
- `boot2-extended-baseline`: Kotlin defaults/nullability and missing/unknown
  fields; Java immutable lists; Scala collections and custom metadata;
  protobuf JSON, registered Any descriptors, and binary Any values.
- `boot2-scalar-gson-baseline`: numeric values and their restored types,
  annotated model values, nested maps/lists, Unicode, explicit nulls,
  string coercion, arrays and malformed-input behavior.

All payload values are synthetic. Successful typed restoration, alternate map
or scalar representations, empty-string fallbacks and reader rejection are
recorded separately; a generic map result is not evidence of typed restoration.
String and byte APIs can have different Unicode escaping while preserving the
same value, so their references are checked separately.

The nested model binary names in the serializer tests intentionally match those
in the frozen metadata. Keep the model declarations and immutable payloads
consistent; do not regenerate fixtures with the candidate runtime to make a
compatibility failure pass.

## Running the current compatibility tests

From the xln-common checkout with Java 17 available:

```sh
python3 src/test/build/run-gradle.py test \
  -PxlnUnitTests='xln.common.serializer.*' --console=plain --no-daemon
```

The build uses the registered test identities and rejects missing or skipped
cases. These tests need the committed resource suites, not historical capture
logs or a workstation-specific evidence directory.

## Fixture provenance and scope

Each suite retains the original producer's source/artifact hashes and recorded
reader observations. Helper filenames in provenance identify the historical
capture inputs; fixture-generation tools and execution logs are not needed to
run the regression tests. The committed payloads remain immutable references.

Fixture and synthetic cross-version checks do not by themselves establish
compatibility of every application model or production database.
