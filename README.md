# Distributed File Synchronization Service

A Dropbox-style file synchronization system built from two services: an API service that owns authentication, file metadata, conflict detection and notifications, and a background worker service that runs the sync job queue and garbage collection. A React and TypeScript client splits files into chunks using content-defined chunking, so only changed chunks are uploaded and identical chunks are stored once. File data never passes through the services: the client sends chunks straight to Amazon S3 and reads them back with short-lived presigned URLs.

Chunks are identified and verified by their SHA-256 hash, enforced by S3 on upload and checked again before a chunk is trusted, and the services authenticate each other with HMAC-signed requests. Uploads are committed through a database-backed job queue, concurrent edits are detected with optimistic concurrency control, and clients are notified of changes over Server-Sent Events. It runs on AWS (EC2, RDS PostgreSQL, S3 and IAM).

## Architecture

```
                         Internet
                            │
         ┌──────────────────┴───────────────────┐
         │ metadata, presign, SSE                │ chunk bytes (presigned PUT / GET)
         ▼                                       │
  Nginx (Port 80 / 443)                          │
         │ reverse proxy (/api/*)                │
         ▼                                       │
  ┌─────────────────────┐                        │
  │  file-sync-service  │                        │
  │  API  :8080         │                        │
  └──────┬───────┬──────┘                        │
         │       ▲ internal HTTP (HMAC-signed)   │
         ▼       │                               ▼
   PostgreSQL ◄──┴── sync-worker-service ───►  Amazon S3
  (Amazon RDS)       Worker :8081             (chunk objects)
```
