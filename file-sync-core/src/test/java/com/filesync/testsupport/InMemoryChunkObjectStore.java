package com.filesync.testsupport;

import com.filesync.common.exception.StorageException;
import com.filesync.common.util.HashUtil;
import com.filesync.storage.ChunkObjectStore;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stands in for S3. {@link #put} plays the part of the client's presigned PUT, including S3's
 * enforcement of the declared SHA-256 (a body that does not match is rejected and nothing is stored).
 */
@Component
@Primary
@Profile("test")
public class InMemoryChunkObjectStore implements ChunkObjectStore {

    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    private final AtomicInteger reads = new AtomicInteger();
    private volatile boolean reportChecksums = true;

    /** Simulates a store that does not report the checksum it enforced (the service then reads the object back). */
    public void setReportChecksums(boolean report) {
        this.reportChecksums = report;
    }

    @Override
    public String keyFor(String hash) {
        return "chunks/" + hash.substring(0, 2) + "/" + hash;
    }

    @Override
    public PresignedUpload presignUpload(String hash, long size, Duration ttl) {
        return new PresignedUpload("http://s3.test/" + keyFor(hash) + "?sig=x",
                Map.of("x-amz-checksum-sha256", hash));
    }

    @Override
    public String presignDownload(String hash, Duration ttl) {
        return "http://s3.test/" + keyFor(hash) + "?sig=get";
    }

    /** The client's presigned PUT. Rejected unless the body hashes to the hash that was presigned. */
    public void put(String presignedForHash, byte[] data) {
        if (!HashUtil.sha256Hex(data).equals(presignedForHash)) {
            throw new IllegalArgumentException("BadDigest: body does not match x-amz-checksum-sha256");
        }
        objects.put(presignedForHash, data.clone());
    }

    /** Test hook: store bytes under a hash regardless of content (simulates a corrupted/foreign object). */
    public void putUnchecked(String hash, byte[] data) {
        objects.put(hash, data.clone());
    }

    @Override
    public Optional<StoredObject> head(String hash) {
        byte[] d = objects.get(hash);
        return d == null ? Optional.empty()
                : Optional.of(new StoredObject(d.length, reportChecksums ? HashUtil.sha256Hex(d) : null));
    }

    @Override
    public InputStream read(String hash) {
        reads.incrementAndGet();
        byte[] d = objects.get(hash);
        if (d == null) throw new StorageException("Chunk not found: " + hash);
        return new ByteArrayInputStream(d);
    }

    @Override
    public void delete(String hash) {
        objects.remove(hash);
    }

    public boolean contains(String hash) {
        return objects.containsKey(hash);
    }

    public int readCount() {
        return reads.get();
    }

    public void clear() {
        objects.clear();
        reads.set(0);
        reportChecksums = true;
    }
}
