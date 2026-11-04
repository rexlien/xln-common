package xln.common.storage;

import org.rocksdb.FlushOptions;
import org.rocksdb.Options;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksIterator;
import org.rocksdb.WriteOptions;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Standalone producer and verifier for the RocksDB JNI 6.29.5 compatibility fixture.
 * Compile and run in an isolated JVM with only the published rocksdbjni jar on the classpath.
 */
public final class RocksDb6295Baseline {
    private static final byte[] EMPTY_KEY = "boot4-baseline/empty".getBytes(StandardCharsets.UTF_8);
    private static final byte[] STRING_KEY = "boot4-baseline/string".getBytes(StandardCharsets.UTF_8);
    private static final byte[] EMPTY_VALUE = new byte[0];
    // google.protobuf.StringValue: field 1, length 12, UTF-8 "legacy-value".
    private static final byte[] STRING_VALUE = {
            0x0a, 0x0c, 0x6c, 0x65, 0x67, 0x61, 0x63,
            0x79, 0x2d, 0x76, 0x61, 0x6c, 0x75, 0x65
    };

    private RocksDb6295Baseline() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Expected: produce|verify <database-path>");
        }

        RocksDB.loadLibrary();
        Path databasePath = Path.of(args[1]).toAbsolutePath();
        if ("produce".equals(args[0])) {
            produce(databasePath);
        } else if ("verify".equals(args[0])) {
            verify(databasePath);
        } else {
            throw new IllegalArgumentException("Expected operation produce or verify");
        }
    }

    private static void produce(Path databasePath) throws Exception {
        if (Files.exists(databasePath)) {
            throw new IllegalStateException("Producer requires a new private database path");
        }
        Path parent = databasePath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        Options options = null;
        WriteOptions writeOptions = null;
        FlushOptions flushOptions = null;
        RocksDB database = null;
        try {
            options = new Options().setCreateIfMissing(true);
            database = RocksDB.open(options, databasePath.toString());
            writeOptions = new WriteOptions().setSync(true);
            database.put(writeOptions, EMPTY_KEY, EMPTY_VALUE);
            database.put(writeOptions, STRING_KEY, STRING_VALUE);
            assertContents(database);

            flushOptions = new FlushOptions().setWaitForFlush(true);
            database.flush(flushOptions);
        } finally {
            if (flushOptions != null) {
                flushOptions.close();
            }
            if (writeOptions != null) {
                writeOptions.close();
            }
            if (database != null) {
                database.close();
            }
            if (options != null) {
                options.close();
            }
        }
    }

    private static void verify(Path databasePath) throws Exception {
        if (!Files.isDirectory(databasePath)) {
            throw new IllegalStateException("Database path does not exist");
        }

        Options options = null;
        RocksDB database = null;
        try {
            options = new Options().setCreateIfMissing(false);
            database = RocksDB.openReadOnly(options, databasePath.toString());
            assertContents(database);
        } finally {
            if (database != null) {
                database.close();
            }
            if (options != null) {
                options.close();
            }
        }
    }

    private static void assertContents(RocksDB database) throws Exception {
        assertBytes("empty-key value", EMPTY_VALUE, database.get(EMPTY_KEY));
        assertBytes("string-key value", STRING_VALUE, database.get(STRING_KEY));

        try (RocksIterator iterator = database.newIterator()) {
            iterator.seekToFirst();
            assertIteratorEntry(iterator, EMPTY_KEY, EMPTY_VALUE);
            iterator.next();
            assertIteratorEntry(iterator, STRING_KEY, STRING_VALUE);
            iterator.next();
            if (iterator.isValid()) {
                throw new AssertionError("Expected exactly two keys");
            }
            iterator.status();
        }
    }

    private static void assertIteratorEntry(RocksIterator iterator, byte[] expectedKey, byte[] expectedValue) {
        if (!iterator.isValid()) {
            throw new AssertionError("Missing expected iterator entry");
        }
        assertBytes("iterator key", expectedKey, iterator.key());
        assertBytes("iterator value", expectedValue, iterator.value());
    }

    private static void assertBytes(String label, byte[] expected, byte[] actual) {
        if (actual == null || !Arrays.equals(expected, actual)) {
            throw new AssertionError(label + " did not match expected bytes");
        }
    }
}
