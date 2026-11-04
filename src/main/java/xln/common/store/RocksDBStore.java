package xln.common.store;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import lombok.extern.slf4j.Slf4j;
import org.rocksdb.*;


@Slf4j
public class RocksDBStore {

    private WriteOptions safeWriteOps;

    private volatile Options options;
    private String path;
    private volatile RocksDB rocksDB;

    public RocksDBStore() {

    }

    public void openDB(String path, Options option) {

        this.path = path;
        this.options = option;

        RocksDB opened = null;
        WriteOptions writes = null;
        try  {
            opened = RocksDB.open(options, path);
            writes = new WriteOptions();
            writes.setSync(true);
            close();
            this.rocksDB = opened;
            this.safeWriteOps = writes;
            opened = null;
            writes = null;
        }catch (Exception ex) {
            log.error("", ex);
        } finally {
            if (opened != null) {
                opened.close();
            }
            if (writes != null) {
                writes.close();
            }
        }
    }

    public void close() {
        try {
            if (rocksDB != null) {
                rocksDB.close();
            }
        } finally {
            if (safeWriteOps != null) {
                safeWriteOps.close();
            }
        }
    }


    public boolean safePut(String key, Message obj) {

        try {
            rocksDB.put(safeWriteOps, key.getBytes(), obj.toByteArray());
        } catch (Exception ex) {
            log.error("", ex);
            return false;
        }

        return true;
    }

    public <T extends Message> T get(String key, Parser<T> parser) {

        try {

            T ret =  parser.parseFrom(rocksDB.get(key.getBytes()));
            return ret;

        } catch (Exception ex) {
            log.error("", ex);
            return null;
        }

    }

    public void deleteRange(String startKey, String endKey) {
        try {
            rocksDB.deleteRange(startKey.getBytes(), endKey.getBytes());
        }catch (Exception ex) {
            log.error("", ex);
        }
    }

    public void delete(String key) {

        try {
            rocksDB.delete(key.getBytes());
        }catch (Exception ex) {
            log.error("", ex);
        }
    }

    public long count() {
        try {
            return rocksDB.getLongProperty("rocksdb.estimate-num-keys");
        }catch (Exception ex) {
            return -1L;
        }
    }

    public RocksIterator iterator() {
        return rocksDB.newIterator();
    }

}
