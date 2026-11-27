package com.filesync.storage;

import com.filesync.common.exception.StorageException;
import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

import java.io.InputStream;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

@Slf4j
public class S3ChunkObjectStore implements ChunkObjectStore {

    private static final String CHECKSUM_HEADER = "x-amz-checksum-sha256";

    private final S3Client s3;
    private final S3Presigner presigner;
    private final String bucket;

    public S3ChunkObjectStore(S3Client s3, S3Presigner presigner, String bucket) {
        this.s3 = s3;
        this.presigner = presigner;
        this.bucket = bucket;
    }

    @Override
    public String keyFor(String chunkHash) {
        requireHash(chunkHash);
        return "chunks/" + chunkHash.substring(0, 2) + "/" + chunkHash;
    }

    @Override
    public PresignedUpload presignUpload(String chunkHash, long size, Duration ttl) {
        String checksum = toBase64(chunkHash);
        PutObjectRequest put = PutObjectRequest.builder()
                .bucket(bucket)
                .key(keyFor(chunkHash))
                .contentLength(size)
                .checksumSHA256(checksum)
                .build();
        var presigned = presigner.presignPutObject(PutObjectPresignRequest.builder()
                .signatureDuration(ttl)
                .putObjectRequest(put)
                .build());
        // Everything that was signed must be echoed by the client, except headers the browser sets itself.
        Map<String, String> headers = new LinkedHashMap<>();
        presigned.signedHeaders().forEach((name, values) -> {
            String lower = name.toLowerCase();
            if (!lower.equals("host") && !lower.equals("content-length")) {
                headers.put(lower, String.join(",", values));
            }
        });
        headers.putIfAbsent(CHECKSUM_HEADER, checksum);
        return new PresignedUpload(presigned.url().toString(), headers);
    }

    @Override
    public String presignDownload(String chunkHash, Duration ttl) {
        GetObjectRequest get = GetObjectRequest.builder().bucket(bucket).key(keyFor(chunkHash)).build();
        return presigner.presignGetObject(GetObjectPresignRequest.builder()
                .signatureDuration(ttl)
                .getObjectRequest(get)
                .build()).url().toString();
    }

    @Override
    public Optional<StoredObject> head(String chunkHash) {
        try {
            HeadObjectResponse r = s3.headObject(HeadObjectRequest.builder()
                    .bucket(bucket).key(keyFor(chunkHash)).checksumMode(ChecksumMode.ENABLED).build());
            String hex = null;
            if (r.checksumSHA256() != null) {
                hex = HexFormat.of().formatHex(Base64.getDecoder().decode(r.checksumSHA256()));
            }
            return Optional.of(new StoredObject(r.contentLength(), hex));
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return Optional.empty();
            }
            throw new StorageException("Failed to inspect chunk " + chunkHash, e);
        }
    }

    @Override
    public InputStream read(String chunkHash) {
        try {
            return s3.getObject(GetObjectRequest.builder().bucket(bucket).key(keyFor(chunkHash)).build());
        } catch (Exception e) {
            throw new StorageException("Failed to read chunk " + chunkHash, e);
        }
    }

    @Override
    public void delete(String chunkHash) {
        try {
            s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(keyFor(chunkHash)).build());
        } catch (Exception e) {
            throw new StorageException("Failed to delete chunk " + chunkHash, e);
        }
    }

    private static String toBase64(String hex) {
        requireHash(hex);
        return Base64.getEncoder().encodeToString(HexFormat.of().parseHex(hex));
    }

    private static void requireHash(String hash) {
        if (hash == null || !hash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("chunk hash must be 64 lowercase hex characters");
        }
    }
}
