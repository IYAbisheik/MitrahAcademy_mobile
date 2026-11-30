import { NativeModules } from 'react-native';

import type { DownloadNotificationModuleType } from '../types/download';

export const MAX_BLOB_DOWNLOAD_BYTES = 512 * 1024 * 1024;
export const MAX_BASE64_CHUNK_LENGTH = 400 * 1024;

const downloadModule = NativeModules.DownloadModule as
  | DownloadNotificationModuleType
  | undefined;

export const getDownloadModule = (): DownloadNotificationModuleType => {
  if (!downloadModule) {
    throw new Error(
      'DownloadNotificationModule is not registered. Please check MainApplication.kt.',
    );
  }

  return downloadModule;
};

export const safelyNotify = async (notification?: Promise<boolean>) => {
  try {
    await notification;
  } catch (error) {
    console.log('Download notification error:', error);
  }
};

export const sanitizeFileName = (fileName: string) => {
  const safeName = fileName
    .split(/[\\/]/)
    .pop()
    ?.replace(/[<>:"|?*\x00-\x1F]/g, '_')
    .replace(/\.\./g, '_')
    .trim()
    .slice(0, 180);

  return safeName || `download-${Date.now()}`;
};

export const getFileNameFromUrl = (url: string) => {
  try {
    const pathname = new URL(url).pathname;
    const fileName = decodeURIComponent(pathname.split('/').pop() || '');

    return sanitizeFileName(fileName || `download-${Date.now()}`);
  } catch {
    return `download-${Date.now()}`;
  }
};

export const getDecodedBase64Size = (data: string) => {
  const padding = data.endsWith('==') ? 2 : data.endsWith('=') ? 1 : 0;

  return Math.floor((data.length * 3) / 4) - padding;
};
