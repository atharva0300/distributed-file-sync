import api from '../api/client';
import { withRetry } from './retry';
import { fetchVerifiedChunk, type PlannedChunk } from './s3';

interface DownloadPlan {
  fileName: string;
  fileSize: number;
  chunks: PlannedChunk[];
}

/**
 * Downloads a file straight from S3. The API only returns the ordered chunk list with short-lived
 * presigned URLs; each chunk is fetched directly, verified against its SHA-256, and written in order.
 * With the File System Access API (Chromium) chunks are written to disk as they arrive, so memory use
 * is bounded by one chunk. Elsewhere the verified chunks are collected into a Blob.
 */
export async function downloadFile(fileId: number, fileName: string): Promise<void> {
  const plan = (await api.get<{ data: DownloadPlan }>(`/files/${fileId}/download`)).data.data;

  const picker = (window as unknown as {
    showSaveFilePicker?: (o: { suggestedName: string }) => Promise<{ createWritable(): Promise<WritableStream<Uint8Array>> }>;
  }).showSaveFilePicker;

  if (picker) {
    const handle = await picker({ suggestedName: fileName });
    const writer = (await handle.createWritable()).getWriter();
    try {
      for (const chunk of plan.chunks) {
        await writer.write(await withRetry(() => fetchVerifiedChunk(chunk)));
      }
      await writer.close();
    } catch (e) {
      await writer.abort(e);
      throw e;
    }
    return;
  }

  const parts: Uint8Array[] = [];
  for (const chunk of plan.chunks) {
    parts.push(await withRetry(() => fetchVerifiedChunk(chunk)));
  }
  const url = URL.createObjectURL(new Blob(parts as BlobPart[]));
  const a = document.createElement('a');
  a.href = url;
  a.download = fileName;
  a.click();
  URL.revokeObjectURL(url);
}
