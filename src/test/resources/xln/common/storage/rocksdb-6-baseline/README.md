# RocksDB JNI 6.29.5 persisted baseline

This directory is a synthetic RocksDB database produced and reopened with the
original published `org.rocksdb:rocksdbjni:6.29.5` artifact. The standalone
producer is `src/test/fixtures/xln/common/storage/RocksDb6295Baseline.java`.
Do not regenerate this expected fixture with the candidate RocksDB runtime.

The database contains exactly these entries, in RocksDB bytewise iteration
order:

| Key | Key bytes (hex) | Value bytes (hex) | Meaning |
| --- | --- | --- | --- |
| `boot4-baseline/empty` | `626f6f74342d626173656c696e652f656d707479` | empty | Empty byte array |
| `boot4-baseline/string` | `626f6f74342d626173656c696e652f737472696e67` | `0a0c6c65676163792d76616c7565` | Raw protobuf `StringValue("legacy-value")` |

Producer provenance: Maven Central URL
`https://repo.maven.apache.org/maven2/org/rocksdb/rocksdbjni/6.29.5/rocksdbjni-6.29.5.jar`,
SHA-256 `1661d654fe89e7c52d37d3b7ea63dd62045bf4f5a6ea8cd20618003663614bda`.
It ran on Darwin 24.6.0 arm64 with OpenJDK 17.0.16; the artifact contains
`librocksdbjni-osx-arm64.jnilib`. `RocksDB.loadLibrary()` succeeded.

SHA-256 manifest for the retained closed database files:

| File | SHA-256 |
| --- | --- |
| `OPTIONS-000007` | `3956f873523d176e884ed715d0b33bbe7da76cb75012a042ddc0bc2609f8a4a5` |
| `IDENTITY` | `dddabcd4d63b3ea8bdf65772c93b66a86a83658c9ff8152a8cc7c48dac52692d` |
| `LOCK` | `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855` |
| `CURRENT` | `0861415cada612ea5834d56e2cf1055d3e63979b69eb71d32ae9ae394d8306cd` |
| `MANIFEST-000004` | `9c508041253a19e214098fa511d011d5d0a8591c8a812bdbc62c3edc61db8824` |
| `000009.sst` | `39248d9eb8113018cf3794e8409a908870d0209bdfe5a44e70ecc847d9dd555c` |

The standalone verifier reopened the produced database read-only in a second
6.29.5 JVM and checked both exact values and the complete iterator sequence.
The compatibility test verifies each retained file's checksum, copies only these
files into a temporary database, and checks both values and the complete iterator
sequence with the current runtime. Diagnostic `LOG`/`LOG.old.*` files are excluded
from Git and test resources because they contain machine-specific metadata. The
empty write-ahead log is unnecessary: the expected entries are in the flushed SST.
The retained database files are unchanged from the original producer.

The fixture alone does not establish old-reader reads of new writes or
application CRUD, reopen, and native-resource behavior; those require their own
compatibility tests.
