# Distributed File Synchronization Service

A Dropbox-style file synchronization system built from two services: a Spring Boot service that owns metadata, the sync job queue and conflict detection, and a storage service that holds file chunks on Amazon S3 or local disk. A React and TypeScript client splits files into chunks using content-defined chunking, so only changed chunks are uploaded and identical chunks are stored once.

Chunks are identified and verified by their SHA-256 hash, and the two services authenticate each other with HMAC-signed requests. Uploads are committed through a database-backed job queue, concurrent edits are detected with optimistic concurrency control, and clients are notified of changes over Server-Sent Events. It runs on AWS (EC2, RDS PostgreSQL, S3 and IAM).

## Architecture

```
                         Internet
                            │
                            ▼
                          Nginx (Port 80 / 443)
                            │
                            │ reverse proxy (/api/*, incl. /api/sync/events for SSE)
                            ▼
                  ┌─────────────────────┐
                  │  file-sync-service  │
                  │  Spring Boot :8080  │
                  └──────────┬──────────┘
                             │
                  ┌──────────┴──────────┐
                  │                     │ internal HTTP (HMAC-signed)
                  ▼                     ▼
             PostgreSQL          storage-service
            (Amazon RDS)        Spring Boot :8081
                                        │
                                        ▼
                                Amazon S3 / local disk
```
