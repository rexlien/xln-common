package xln.common.storage;

import com.google.common.primitives.UnsignedBytes;
import com.google.protobuf.Any;
import com.google.protobuf.StringValue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.Options;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksIterator;
import org.rocksdb.WriteOptions;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import xln.common.service.ProtoLogService;
import xln.common.service.StorageService;
import xln.common.store.RocksDBStore;
import xln.common.proto.command.Command;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Embedded native storage contracts; all writable databases belong to the private test directory. */
@Timeout(15)
public class StorageCompatibilityTest {
    private static final Set<WriteOptions> WRITE_OPTIONS =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private static final Map<String, String> BASELINE_FILES = Map.of(
            "OPTIONS-000007", "3956f873523d176e884ed715d0b33bbe7da76cb75012a042ddc0bc2609f8a4a5",
            "IDENTITY", "dddabcd4d63b3ea8bdf65772c93b66a86a83658c9ff8152a8cc7c48dac52692d",
            "LOCK", "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            "CURRENT", "0861415cada612ea5834d56e2cf1055d3e63979b69eb71d32ae9ae394d8306cd",
            "MANIFEST-000004", "9c508041253a19e214098fa511d011d5d0a8591c8a812bdbc62c3edc61db8824",
            "000009.sst", "39248d9eb8113018cf3794e8409a908870d0209bdfe5a44e70ecc847d9dd555c");

    @TempDir
    Path temporaryDirectory;

    @BeforeAll
    static void loadNativeLibrary() {
        RocksDB.loadLibrary();
    }

    @AfterAll
    static void releaseAnyBaselineWriteOptionsLeak() {
        // The pre-fix implementation shares one static handle. Keep it alive until every case ends.
        for (WriteOptions options : WRITE_OPTIONS) {
            options.close();
        }
        WRITE_OPTIONS.clear();
    }

    @Test
    public void readsFrozenRocksDb6295DataFromExplicitPortableCopy() throws Exception {
        assertNull(getClass().getResource("/xln/common/storage/rocksdb-6-baseline/LOG"),
                "Local RocksDB diagnostic logs must not be packaged as test resources");
        Path databasePath = temporaryDirectory.resolve("old-database");
        Files.createDirectory(databasePath);
        for (Map.Entry<String, String> entry : BASELINE_FILES.entrySet()) {
            String resource = "/xln/common/storage/rocksdb-6-baseline/" + entry.getKey();
            try (InputStream input = getClass().getResourceAsStream(resource)) {
                assertNotNull(input, "Missing immutable baseline file: " + entry.getKey());
                byte[] bytes = input.readAllBytes();
                assertEquals(entry.getValue(), HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(bytes)), entry.getKey());
                Files.write(databasePath.resolve(entry.getKey()), bytes);
            }
        }
        // The flushed SST is the data source; diagnostic logs and the empty WAL are unnecessary.
        assertFalse(Files.exists(databasePath.resolve("LOG")));
        assertFalse(Files.exists(databasePath.resolve("000008.log")));

        try (Options options = new Options().setCreateIfMissing(false)) {
            RocksDBStore store = openStore(databasePath, options);
            try {
                assertEquals(StringValue.getDefaultInstance(),
                        store.get("boot4-baseline/empty", StringValue.parser()));
                assertEquals(StringValue.of("legacy-value"),
                        store.get("boot4-baseline/string", StringValue.parser()));
                try (RocksIterator iterator = store.iterator()) {
                    iterator.seekToFirst();
                    assertEntry(iterator, "boot4-baseline/empty", new byte[0]);
                    iterator.next();
                    assertEntry(iterator, "boot4-baseline/string",
                            HexFormat.of().parseHex("0a0c6c65676163792d76616c7565"));
                    iterator.next();
                    assertFalse(iterator.isValid(), "The old producer wrote exactly two entries");
                    iterator.status();
                }
            } finally {
                store.close();
            }
        }
    }

    @Test
    public void storePersistsEmptyAndProtobufValuesAcrossCrudIterationAndReopen() throws Exception {
        Path databasePath = temporaryDirectory.resolve("crud");
        Any protobuf = Any.pack(StringValue.of("synthetic-value"));
        try (Options options = new Options().setCreateIfMissing(true)) {
            RocksDBStore store = openStore(databasePath, options);
            try {
                assertEquals(0, store.count());
                try (RocksIterator iterator = store.iterator()) {
                    iterator.seekToFirst();
                    assertFalse(iterator.isValid());
                    iterator.status();
                }
                assertTrue(store.safePut("a-empty", StringValue.getDefaultInstance()));
                assertTrue(store.safePut("b-protobuf", protobuf));
                assertTrue(store.safePut("c-delete", StringValue.of("first")));
                assertTrue(store.safePut("c-delete", StringValue.of("updated")));
                assertEquals(StringValue.of("updated"), store.get("c-delete", StringValue.parser()));
                store.delete("c-delete");
                assertNull(store.get("c-delete", StringValue.parser()));
                assertTrue(store.safePut("d-range", StringValue.of("range-start")));
                assertTrue(store.safePut("e-range-end", StringValue.of("range-end")));
                store.deleteRange("d-range", "e-range-end");
                assertNull(store.get("d-range", StringValue.parser()));
                assertEquals(StringValue.of("range-end"), store.get("e-range-end", StringValue.parser()));
                store.delete("e-range-end");
            } finally {
                store.close();
            }

            RocksDBStore reopened = openStore(databasePath, options);
            try {
                assertEquals(StringValue.getDefaultInstance(), reopened.get("a-empty", StringValue.parser()));
                assertEquals(protobuf, reopened.get("b-protobuf", Any.parser()));
                assertEquals(StringValue.of("synthetic-value"),
                        reopened.get("b-protobuf", Any.parser()).unpack(StringValue.class));
                try (RocksIterator iterator = reopened.iterator()) {
                    iterator.seekToFirst();
                    assertEntry(iterator, "a-empty", new byte[0]);
                    iterator.next();
                    assertEntry(iterator, "b-protobuf", protobuf.toByteArray());
                    iterator.next();
                    assertFalse(iterator.isValid());
                    iterator.status();
                }
            } finally {
                reopened.close();
            }
        }
    }

    @Test
    public void storeCloseReleasesDatabaseAndOwnedWriteOptions() throws Exception {
        try (Options options = new Options().setCreateIfMissing(true)) {
            RocksDBStore store = openStore(temporaryDirectory.resolve("close"), options);
            RocksDB database = field(store, "rocksDB", RocksDB.class);
            WriteOptions writes = field(store, "safeWriteOps", WriteOptions.class);
            try {
                assertTrue(database.isOwningHandle());
                assertTrue(writes.isOwningHandle());
                store.close();
                assertFalse(database.isOwningHandle(), "Store owns its database handle");
                assertFalse(writes.isOwningHandle(), "Store must release its synchronous write options");
                assertTrue(options.isOwningHandle(), "Caller owns the supplied shared Options");
                assertDoesNotThrow(store::close);
            } finally {
                store.close();
            }
        }
    }

    @Test
    public void storeCanReopenSameInstanceAfterClose() throws Exception {
        Path databasePath = temporaryDirectory.resolve("same-instance");
        try (Options options = new Options().setCreateIfMissing(true)) {
            RocksDBStore store = openStore(databasePath, options);
            try {
                assertTrue(store.safePut("before", StringValue.of("retained")));
                store.close();
                store.openDB(databasePath.toString(), options);
                trackWrites(store);
                assertEquals(StringValue.of("retained"), store.get("before", StringValue.parser()));
                assertTrue(store.safePut("after", StringValue.of("reopened")));
                assertEquals(StringValue.of("reopened"), store.get("after", StringValue.parser()));
            } finally {
                store.close();
            }
        }
    }

    @Test
    public void failedOpenReleasesOwnedResourcesAndCanBeClosed() throws Exception {
        Path ordinaryFile = temporaryDirectory.resolve("not-a-directory");
        Files.writeString(ordinaryFile, "synthetic-open-failure");
        try (Options options = new Options().setCreateIfMissing(true)) {
            RocksDBStore store = new RocksDBStore();
            try {
                assertDoesNotThrow(() -> store.openDB(ordinaryFile.toString(), options),
                        "Preserve the public logged open-failure contract");
                trackWrites(store);
                WriteOptions writes = field(store, "safeWriteOps", WriteOptions.class);
                assertNull(field(store, "rocksDB", RocksDB.class));
                assertAll(
                        () -> assertTrue(writes == null || !writes.isOwningHandle(),
                                "Failed open must not retain owned native write options"),
                        () -> assertDoesNotThrow(store::close));
                assertTrue(options.isOwningHandle(), "Failed open must not close caller-owned Options");
            } finally {
                RocksDB database = field(store, "rocksDB", RocksDB.class);
                if (database != null) {
                    store.close();
                }
            }
        }
    }

    @Test
    public void storageServiceClosesEveryDatabaseAndSharedOptionsOnDestroy() throws Exception {
        Options sharedOptions = null;
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(StorageService.class);
            context.refresh();
            StorageService service = context.getBean(StorageService.class);
            sharedOptions = field(service, "options", Options.class);
            String firstPath = temporaryDirectory.resolve("first").toString();
            String secondPath = temporaryDirectory.resolve("second").toString();
            RocksDBStore first = service.addRocksDB(firstPath);
            RocksDBStore second = service.addRocksDB(secondPath);
            trackWrites(first);
            trackWrites(second);
            assertSame(first, service.addRocksDB(firstPath));
            assertSame(first, service.getRocksDB(firstPath));
            assertTrue(first.safePut("key", StringValue.of("first")));
            assertTrue(second.safePut("key", StringValue.of("second")));
            RocksDB firstDatabase = field(first, "rocksDB", RocksDB.class);
            RocksDB secondDatabase = field(second, "rocksDB", RocksDB.class);
            context.close();
            assertFalse(firstDatabase.isOwningHandle());
            assertFalse(secondDatabase.isOwningHandle());
            assertFalse(sharedOptions.isOwningHandle(), "Service owns the shared database Options");
            assertDoesNotThrow(service::destroy);
            try (Options reopenOptions = new Options().setCreateIfMissing(false);
                 RocksDB firstReopened = RocksDB.open(reopenOptions, firstPath);
                 RocksDB secondReopened = RocksDB.open(reopenOptions, secondPath)) {
                assertArrayEquals(StringValue.of("first").toByteArray(), firstReopened.get(bytes("key")));
                assertArrayEquals(StringValue.of("second").toByteArray(), secondReopened.get(bytes("key")));
            }
        } finally {
            if (sharedOptions != null) {
                sharedOptions.close();
            }
        }
    }

    @Test
    public void protoLogIterationClosesNativeIteratorOnCompletionAndCallbackFailure() throws Exception {
        assertProtoLogIteratorLifecycle(false);
    }

    @Test
    public void protoLogRangeIterationClosesNativeIteratorOnCompletionAndCallbackFailure() throws Exception {
        assertProtoLogIteratorLifecycle(true);
    }

    @Test
    public void nestedRetryAndKafkaMessagesSurviveStoreAndProtoLogRoundTripsAndDelete() throws Exception {
        try (Options options = new Options().setCreateIfMissing(true)) {
            RocksDBStore cacheStore = new RocksDBStore();
            try {
                cacheStore.openDB(temporaryDirectory.resolve("nested-cache-task").toString(), options);
                trackWrites(cacheStore);
                Command.Retry expected = cacheRetry("cacheKey");
                assertTrue(cacheStore.safePut("direct-cache-task", expected));
                Command.Retry restored = cacheStore.get("direct-cache-task", Command.Retry.parser());
                assertEquals(expected, restored);
                assertCacheRetry(restored, "cacheKey");
            } finally {
                cacheStore.close();
            }
        }

        try (Options options = new Options().setCreateIfMissing(true)) {
            TrackingStore store = new TrackingStore();
            ProtoLogService log = null;
            Throwable primaryFailure = null;
            try {
                store.openDB(temporaryDirectory.resolve("nested-kafka-log").toString(), options);
                trackWrites(store);
                StorageService storage = mock(StorageService.class);
                when(storage.addRocksDB("./protoLog")).thenReturn(store);
                log = new ProtoLogService(storage);
                Command.TestKafkaPayLoad payload = Command.TestKafkaPayLoad.newBuilder()
                        .setPayload("hello").setPayload2("hello2").build();
                Command.KafkaMessage kafka = Command.KafkaMessage.newBuilder()
                        .setTopic("testKafkaMessage").setKey(StringValue.of("synthetic-kafka-key"))
                        .setPayload(Any.pack(payload)).build();
                Command.Retry retry = Command.Retry.newBuilder()
                        .setPath("kafka://kafka0").setObj(Any.pack(kafka)).build();
                log.log(Any.pack(kafka));
                log.log(Any.pack(retry));

                Map<String, Any> entries = new LinkedHashMap<>();
                log.iterateLog((key, value) -> assertNull(entries.put(key, value), "log keys must be distinct"));
                assertEquals(2, entries.size(), "both direct and retry entries are required");
                assertEquals(Set.of(Any.pack(kafka), Any.pack(retry)), new HashSet<>(entries.values()));
                Command.KafkaMessage direct = entries.values().stream()
                        .filter(value -> value.is(Command.KafkaMessage.class)).findFirst().orElseThrow()
                        .unpack(Command.KafkaMessage.class);
                Command.Retry restoredRetry = entries.values().stream()
                        .filter(value -> value.is(Command.Retry.class)).findFirst().orElseThrow()
                        .unpack(Command.Retry.class);
                assertEquals(retry, restoredRetry);
                assertEquals("kafka://kafka0", restoredRetry.getPath());
                assertTrue(restoredRetry.getObj().is(Command.KafkaMessage.class));
                for (Command.KafkaMessage restored : List.of(direct,
                        restoredRetry.getObj().unpack(Command.KafkaMessage.class))) {
                    assertEquals(kafka, restored);
                    assertEquals("testKafkaMessage", restored.getTopic());
                    assertEquals(StringValue.of("synthetic-kafka-key"), restored.getKey());
                    assertTrue(restored.getPayload().is(Command.TestKafkaPayLoad.class));
                    Command.TestKafkaPayLoad restoredPayload = restored.getPayload()
                            .unpack(Command.TestKafkaPayLoad.class);
                    assertEquals(payload, restoredPayload);
                    assertEquals("hello", restoredPayload.getPayload());
                    assertEquals("hello2", restoredPayload.getPayload2());
                }
                for (String key : entries.keySet()) {
                    log.deleteLog(key);
                }
                List<Any> remaining = new ArrayList<>();
                log.iterateLog((key, value) -> remaining.add(value));
                assertTrue(remaining.isEmpty(), "deleting both captured keys must leave the private log empty");
                assertEquals(2, store.iterators.size());
                assertTrue(store.iterators.stream().noneMatch(RocksIterator::isOwningHandle));
            } catch (Exception | Error failure) {
                primaryFailure = failure;
                throw failure;
            } finally {
                closeProtoLogResources(store, log, primaryFailure);
            }
        }
    }

    @Test
    public void protoLogRangeUsesInclusiveBoundsAndLegacyAsciiKeyOrder() throws Exception {
        assertTrue(Arrays.compare(bytes("1523:1"), bytes("1523:112")) < 0);
        assertTrue(Arrays.compare(bytes("1522"), bytes("1523:112")) < 0);
        assertTrue(Arrays.compare(bytes("1523:112"), bytes("1524")) < 0);
        var unsigned = UnsignedBytes.lexicographicalComparator();
        assertTrue(unsigned.compare(bytes("1523:1"), bytes("1523:112")) < 0);
        assertTrue(unsigned.compare(bytes("1522"), bytes("1523:112")) < 0);
        assertTrue(unsigned.compare(bytes("1523:112"), bytes("1524")) < 0);

        try (Options options = new Options().setCreateIfMissing(true)) {
            TrackingStore store = new TrackingStore();
            ProtoLogService log = null;
            Throwable primaryFailure = null;
            try {
                store.openDB(temporaryDirectory.resolve("fixed-range-log").toString(), options);
                trackWrites(store);
                StorageService storage = mock(StorageService.class);
                when(storage.addRocksDB("./protoLog")).thenReturn(store);
                log = new ProtoLogService(storage);
                List<String> keys = List.of("1522:9", "1523:1", "1523:112", "1524:5", "1525:0", "1525:2", "1526:0");
                Map<String, Any> seeded = new LinkedHashMap<>();
                for (String key : keys) {
                    Any value = Any.pack(cacheRetry(key));
                    seeded.put(key, value);
                    assertTrue(store.safePut(key, value));
                }
                Map<String, Any> all = new LinkedHashMap<>();
                log.iterateLog((key, value) -> assertNull(all.put(key, value)));
                assertEquals(keys, new ArrayList<>(all.keySet()), "native iteration must preserve the explicit ASCII order");
                assertEquals(seeded, all);

                Map<String, Any> ranged = new LinkedHashMap<>();
                log.iterateLog((key, value) -> assertNull(ranged.put(key, value)), 1523, 1525);
                List<String> expectedKeys = List.of("1523:1", "1523:112", "1524:5", "1525:0", "1525:2");
                assertEquals(expectedKeys, new ArrayList<>(ranged.keySet()),
                        "both endpoint timestamps and all entries at each bound must be included in order");
                assertEquals(expectedKeys.stream().map(seeded::get).toList(), new ArrayList<>(ranged.values()));
                assertFalse(ranged.containsKey("1522:9"));
                assertFalse(ranged.containsKey("1526:0"));
                for (String key : expectedKeys) {
                    assertTrue(ranged.get(key).is(Command.Retry.class));
                    assertCacheRetry(ranged.get(key).unpack(Command.Retry.class), key);
                }
                assertEquals(2, store.iterators.size());
                assertTrue(store.iterators.stream().noneMatch(RocksIterator::isOwningHandle));
            } catch (Exception | Error failure) {
                primaryFailure = failure;
                throw failure;
            } finally {
                closeProtoLogResources(store, log, primaryFailure);
            }
        }
    }

    private static Command.Retry cacheRetry(String key) {
        Command.CacheTask task = Command.CacheTask.newBuilder()
                .setCacheManagerName(StringValue.of("cacheMgr"))
                .setCacheName(StringValue.of("cacheName"))
                .setKey(StringValue.of(key)).build();
        return Command.Retry.newBuilder().setPath("kafka://kafka0").setObj(Any.pack(task)).build();
    }

    private static void assertCacheRetry(Command.Retry retry, String key) throws Exception {
        assertEquals("kafka://kafka0", retry.getPath());
        assertTrue(retry.getObj().is(Command.CacheTask.class));
        Command.CacheTask task = retry.getObj().unpack(Command.CacheTask.class);
        assertEquals(StringValue.of("cacheMgr"), task.getCacheManagerName());
        assertEquals(StringValue.of("cacheName"), task.getCacheName());
        assertEquals(StringValue.of(key), task.getKey());
        assertEquals(cacheRetry(key), retry);
    }

    private static void closeProtoLogResources(TrackingStore store, ProtoLogService log, Throwable primaryFailure) {
        try {
            assertAll("independent private protobuf log cleanup",
                    () -> assertAll(store.iterators.stream().map(iterator -> (Executable) iterator::close)),
                    () -> {
                        if (log != null) {
                            ExecutorService scheduler = field(log, "scheduler", ExecutorService.class);
                            scheduler.shutdownNow();
                            assertTrue(scheduler.awaitTermination(5, TimeUnit.SECONDS), "private ProtoLog executor must terminate");
                        }
                    },
                    store::close);
        } catch (RuntimeException | Error cleanupFailure) {
            if (primaryFailure == null) {
                throw cleanupFailure;
            }
            primaryFailure.addSuppressed(cleanupFailure);
        }
    }

    private void assertProtoLogIteratorLifecycle(boolean boundedRange) throws Exception {
        try (Options options = new Options().setCreateIfMissing(true)) {
            TrackingStore store = new TrackingStore();
            store.openDB(temporaryDirectory.resolve("protobuf-log").toString(), options);
            trackWrites(store);
            ExecutorService scheduler = null;
            try {
                StorageService storage = mock(StorageService.class);
                when(storage.addRocksDB("./protoLog")).thenReturn(store);
                ProtoLogService log = new ProtoLogService(storage);
                scheduler = field(log, "scheduler", ExecutorService.class);
                StringValue expected = StringValue.of("protobuf-log-value");
                long timestamp = log.log(expected);
                List<Any> values = new ArrayList<>();
                if (boundedRange) {
                    log.iterateLog((key, value) -> values.add(value), timestamp, timestamp);
                } else {
                    log.iterateLog((key, value) -> values.add(value));
                }
                assertEquals(List.of(Any.pack(expected)), values);
                assertFalse(store.iterators.get(0).isOwningHandle(), "Completed iteration must close the native iterator");

                IllegalStateException callbackFailure = new IllegalStateException("synthetic callback failure");
                IllegalStateException actual = assertThrows(IllegalStateException.class, () -> {
                    if (boundedRange) {
                        log.iterateLog((key, value) -> { throw callbackFailure; }, timestamp, timestamp);
                    } else {
                        log.iterateLog((key, value) -> { throw callbackFailure; });
                    }
                });
                assertSame(callbackFailure, actual);
                assertEquals(2, store.iterators.size());
                assertFalse(store.iterators.get(1).isOwningHandle(), "Failed callback must also close the native iterator");
            } finally {
                for (RocksIterator iterator : store.iterators) {
                    iterator.close();
                }
                if (scheduler != null) {
                    scheduler.shutdownNow();
                }
                store.close();
            }
        }
    }

    private static RocksDBStore openStore(Path path, Options options) throws Exception {
        RocksDBStore store = new RocksDBStore();
        store.openDB(path.toString(), options);
        trackWrites(store);
        return store;
    }

    private static void trackWrites(RocksDBStore store) throws Exception {
        WriteOptions writes = field(store, "safeWriteOps", WriteOptions.class);
        if (writes != null) {
            WRITE_OPTIONS.add(writes);
        }
    }

    private static void assertEntry(RocksIterator iterator, String key, byte[] value) {
        assertTrue(iterator.isValid(), "Missing key: " + key);
        assertArrayEquals(bytes(key), iterator.key());
        assertArrayEquals(value, iterator.value());
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static <T> T field(Object owner, String name, Class<T> type) throws Exception {
        Class<?> declaringClass = owner instanceof RocksDBStore ? RocksDBStore.class : owner.getClass();
        Field field = declaringClass.getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(owner));
    }

    private static class TrackingStore extends RocksDBStore {
        private final List<RocksIterator> iterators = new ArrayList<>();

        @Override
        public RocksIterator iterator() {
            RocksIterator iterator = super.iterator();
            iterators.add(iterator);
            return iterator;
        }
    }
}
