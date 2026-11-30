import WebView from 'react-native-webview';

export type BlobDownloadSession = {
  fileName: string;
  mimeType: string;
  expectedBytes: number;
  writtenBytes: number;
  nextChunk: number;
};

export type BlobMessage = {
  type: string;
  id: string;
  fileName?: string;
  mimeType?: string;
  expectedBytes?: number;
  index?: number;
  data?: string;
  error?: string;
};

export type DownloadNotificationModuleType = {
  showProgress: (
    id: string,
    fileName: string,
    progress: number,
  ) => Promise<boolean>;
  showComplete: (id: string, fileName: string) => Promise<boolean>;
  showFailed: (
    id: string,
    fileName: string,
    reason: string,
  ) => Promise<boolean>;
  startDownload: (
    id: string,
    fileName: string,
    mimeType: string,
    expectedBytes: number,
  ) => Promise<boolean>;
  appendChunk: (id: string, index: number, base64: string) => Promise<boolean>;
  finishDownload: (id: string) => Promise<string>;
  cancelDownload: (id: string) => Promise<boolean>;
  downloadFromUrl: (
    url: string,
    fileName: string,
    mimeType: string,
  ) => Promise<string>;
};

export type FileDownloadEvent = {
  nativeEvent: {
    downloadUrl: string;
    mimeType?: string;
  };
};

export type WebViewProps = React.ComponentProps<typeof WebView>;
