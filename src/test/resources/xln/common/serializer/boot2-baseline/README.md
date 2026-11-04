# Immutable Boot 2 serializer baseline

These twelve files contain exact UTF-8 bytes emitted by the unchanged owned
production serializers on 2026-11-02. They contain only synthetic values created
by `GenericJacksonRedisSerializerTest`; no application context, socket, database
or production payload was used. Files intentionally have no trailing newline.

Producer source: xln-common `7de92a7105e4e6f08abe5dfd976eaaf49511a3a8`;
active buildSrc `79260bc4d998605a1397abd8b8b51dd3fb0c2863`.
The new characterization class was uncommitted at capture. Production serializers,
build scripts and dependency declarations were unchanged. Toolchain: Java
17.0.16, Gradle 7.3, Boot plugin 2.4.8.

The selected test JVM reported these **actual loaded versions**, using Jackson's
`version()` API and package implementation versions, rather than declared pins:

| Loaded component | Version |
| --- | --- |
| Jackson core, databind, annotations, Kotlin module, Scala module | 2.11.4 each |
| Spring Data Redis | 2.4.8 |
| Spring context (`NullValue`) | 5.3.8 |

Run from `gu-common/xln-common`:

```sh
./gradlew test --tests xln.common.serializer.GenericJacksonRedisSerializerTest --console=plain --no-daemon
```

The initial capture run passed 10 tests, zero failures/errors/skips. Its selected
test XML contained `SERIALIZER_FIXTURE <filename> <base64>` lines from the old
serializers. Those Base64 values were decoded once into these files without
adding a newline. The final suite compares current serialized bytes with the
frozen resources and independently reads those resources. It logs the current
runtime versions and Base64 bytes for reproducibility, but has no fixture writer.
Inspect `build/test-results/test/TEST-xln.common.serializer.GenericJacksonRedisSerializerTest.xml`
for positive counts and selected identities. Never regenerate these files with
an upgraded mapper. Reproducing historical bytes requires the recorded unchanged
production source/build and the recorded resolved versions; preserve the exact
DTO binary names and property order from the test class.

Observed baseline contracts:

- V1 default DTO output carries `@class`; generic and typed DTO reads work.
- V2 default concrete DTO output has no root type id. A typed DTO read works;
  generic `Object` read fails with `SerializationException` caused by
  `InvalidTypeIdException`. This is recorded baseline behavior, not repaired here.
- Both variants support `java_class` for the tested non-final DTO and tolerate
  an extra unknown property. The tests append that synthetic property to frozen
  DTO bytes in memory; the fixture files remain untouched.
- V1 nested list/map output includes container and DTO type metadata. V2 default
  output omits it and the nested sample is read with an explicit concrete type.
- Both emit type metadata for Spring `NullValue`, including a custom type key.
  Deserialization is asserted by type, not singleton identity.
- Both encode a String as a JSON string and encode Java null as empty bytes;
  null bytes, empty bytes and JSON `null` read as null.

Limits: these Java DTOs cover a representative nested list/map, not arbitrary
Scala collections, Kotlin defaults/nullability, protobuf, malicious input,
cross-version writers, actual Redis operations or production database versions.
Those contracts remain with later checkpoints. These fixtures preserve existing
behavior and do not establish security remediation for the old dependencies.

| File | Bytes | SHA-256 |
| --- | ---: | --- |
| v1-default-dto.json | 110 | c1e4ba7b70936cf6bf1c33cda43c5341fe286c71f358da6570b0da797c7f1d3d |
| v2-default-dto.json | 31 | b100941d7c18de4de303b1de36eb88d53f6bb1ecf1973743eaf9b150e1331cc3 |
| v1-custom-dto.json | 114 | d0351995437e21709b426e5424ba420d10dbd053ab7c4d61d0d63f4589fe4e01 |
| v2-custom-dto.json | 114 | d0351995437e21709b426e5424ba420d10dbd053ab7c4d61d0d63f4589fe4e01 |
| v1-nested.json | 392 | 7e87ab5a8a38ae96085fd275fb05afa814adc3e60eaac363b2a689ccb5dcd49b |
| v2-nested.json | 96 | 43089ded99d0b33f33001599b12b3445827cfc47cb46650beaf8515dcbe45c4b |
| v1-default-null-value.json | 56 | 98678cb54926b6a2fbc7a89f12d96edf5e145380f8c280ae2fe7ed7d1c7f2843 |
| v2-default-null-value.json | 56 | 98678cb54926b6a2fbc7a89f12d96edf5e145380f8c280ae2fe7ed7d1c7f2843 |
| v1-custom-null-value.json | 60 | 4ae89e897a0224f06bba0ec1317f24af4f8465fd91ac7ec76ab5a1242813ec60 |
| v2-custom-null-value.json | 60 | 4ae89e897a0224f06bba0ec1317f24af4f8465fd91ac7ec76ab5a1242813ec60 |
| v1-string.json | 17 | 42d92fe4e6927dec78ac967b2c07a9a6a9cf5565e6aa69224d90427f50406ced |
| v2-string.json | 17 | 42d92fe4e6927dec78ac967b2c07a9a6a9cf5565e6aa69224d90427f50406ced |
