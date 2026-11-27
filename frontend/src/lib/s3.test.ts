import { describe, expect, it } from 'vitest';
import { createHash } from 'node:crypto';
import { fetchVerifiedChunk } from './s3';

const data = new TextEncoder().encode('hello chunk');
const hash = createHash('sha256').update(data).digest('hex');
const buf = () => data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength) as ArrayBuffer;

describe('fetchVerifiedChunk', () => {
  it('returns bytes whose size and SHA-256 match', async () => {
    const out = await fetchVerifiedChunk({ index: 0, hash, size: data.length, url: 'u' }, async () => buf());
    expect(Array.from(out)).toEqual(Array.from(data));
  });

  it('rejects corrupted content', async () => {
    const bad = new Uint8Array(data); bad[0] ^= 1;
    await expect(
      fetchVerifiedChunk({ index: 1, hash, size: data.length, url: 'u' }, async () => bad.buffer as ArrayBuffer),
    ).rejects.toThrow(/SHA-256/);
  });

  it('rejects a wrong size', async () => {
    await expect(
      fetchVerifiedChunk({ index: 2, hash, size: data.length + 1, url: 'u' }, async () => buf()),
    ).rejects.toThrow(/wrong size/);
  });
});
