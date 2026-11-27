package com.filesync.file.dto;

import java.util.List;

/** Ordered chunks of a file, each with a presigned URL the client can GET directly from S3. */
public record DownloadPlan(String fileName, long fileSize, List<Chunk> chunks) {
    public record Chunk(int index, String hash, long size, String url) {}
}
