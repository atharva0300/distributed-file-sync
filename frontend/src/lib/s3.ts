import axios from 'axios';
import { sha256 } from '@noble/hashes/sha2.js';
import { bytesToHex } from '@noble/hashes/utils.js';

/** A presigned PUT issued by the API. Chunk bytes go straight to S3; the API never sees them. */
export interface UploadTarget {
  alreadyStored: boolean;
  url?: string;
  headers?: Record<string, string>;
}

// A bare axios instance: presigned URLs must not carry the API's Authorization header.
const s3 = axios.create();

/** PUTs a chunk to S3. S3 itself rejects the request if the body does not match the signed SHA-256/size. */
export async function putChunk(target: UploadTarget, data: Blob): Promise<void> {
  if (!target.url) throw new Error('No upload URL');
  await s3.put(target.url, data, { headers: target.headers ?? {}, transformRequest: [(d) => d] });
}

export interface PlannedChunk {
  index: number;
  hash: string;
  size: number;
  url: string;
}

/** Downloads one chunk from its presigned URL and verifies size and SHA-256 before returning it. */
export async function fetchVerifiedChunk(
  chunk: PlannedChunk,
  get: (url: string) => Promise<ArrayBuffer> = async (url) =>
    (await s3.get<ArrayBuffer>(url, { responseType: 'arraybuffer' })).data,
): Promise<Uint8Array> {
  const bytes = new Uint8Array(await get(chunk.url));
  if (bytes.length !== chunk.size) {
    throw new Error(`Chunk ${chunk.index} has the wrong size (expected ${chunk.size}, got ${bytes.length})`);
  }
  if (bytesToHex(sha256(bytes)) !== chunk.hash) {
    throw new Error(`Chunk ${chunk.index} failed SHA-256 verification`);
  }
  return bytes;
}
