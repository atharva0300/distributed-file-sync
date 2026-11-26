// API types matching backend DTOs

export interface AuthResponse {
  token: string;
  tokenType: string;
  userId: number;
  email: string;
}

export interface DeviceResponse {
  id: number;
  deviceName: string;
  deviceType: 'LAPTOP' | 'DESKTOP' | 'PHONE' | 'TABLET' | 'OTHER';
  deviceToken: string;
  status: 'ONLINE' | 'OFFLINE';
  lastSeenAt: string | null;
  createdAt: string;
}

export interface FileResponse {
  id: number;
  parentFolderId: number | null;
  name: string;
  path: string;
  currentVersion: number;
  fileHash: string | null;
  fileSize: number | null;
  isFolder: boolean;
  syncStatus: 'PENDING' | 'SYNCING' | 'SYNCED' | 'CONFLICT' | 'FAILED';
  uploadComplete: boolean;
  createdAt: string;
  updatedAt: string;
}

export interface ChunkRecord {
  chunkIndex: number;
  chunkHash: string;
  chunkSize: number;
  storagePath: string;
}

export interface SyncOperationResponse {
  id: number;
  deviceId: number;
  fileId: number | null;
  operation: string;
  status: 'PENDING' | 'PROCESSING' | 'COMPLETED' | 'CONFLICT' | 'FAILED';
  baseVersion: number | null;
  retryCount: number;
  errorMessage: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface ApiResponse<T> {
  success: boolean;
  message: string | null;
  data: T;
}

export interface DeltaResponse {
  fileId: number;
  serverVersion: number;
  missingChunkIndexes: number[];
  totalClientChunks: number;
}
