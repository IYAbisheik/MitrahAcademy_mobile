import React, { useCallback, useEffect, useRef } from 'react';
import { BackHandler, Linking, Platform, StatusBar } from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';
import { WebView, WebViewMessageEvent } from 'react-native-webview';
import {
  getDecodedBase64Size,
  getDownloadModule,
  getFileNameFromUrl,
  MAX_BASE64_CHUNK_LENGTH,
  MAX_BLOB_DOWNLOAD_BYTES,
  safelyNotify,
  sanitizeFileName,
} from './src/utils/downloadUtils';
import type {
  BlobDownloadSession,
  BlobMessage,
  FileDownloadEvent,
} from './src/types/download';
import appConfig from './config/appConfig';
import CustomAlertModal from './src/components/CustomAlertModal';

const App = () => {
  const webViewRef = useRef<any>(null);
  const canGoBackRef = useRef(false);
  const sessionsRef = useRef<Map<string, BlobDownloadSession>>(new Map());

  const [modalVisible, setModalVisible] = React.useState(false);
  const [modalData, setModalData] = React.useState({
    title: '',
    message: '',
  });
  const showCustomModal = useCallback((title: string, message: string) => {
    setModalData({ title, message });
    setModalVisible(true);
  }, []);

  const acknowledgeBlobMessage = useCallback(
    (id: string, index: number, error?: string) => {
      const script = `
        window.__nativeBlobDownloadAck?.(
          ${JSON.stringify(id)},
          ${index},
          ${JSON.stringify(error ?? null)}
        );
        true;
      `;
      webViewRef.current?.injectJavaScript(script);
    },
    [],
  );

  const openExternalApp = async (url: string) => {
    try {
      if (
        url.startsWith('https://wa.me/') ||
        url.startsWith('https://api.whatsapp.com/')
      ) {
        await Linking.openURL(url);
      }
    } catch (error) {
      console.error('Failed to open WhatsApp:', error);
    }
  };

  const handleMailTo = async (url: string) => {
    try {
      await Linking.openURL(url);
    } catch (error) {
      console.log('Email opening error:', error);
      showCustomModal(
        'Unable to Open Email',
        'No email application is available on this device.',
      );
    }
  };

  const cleanupSession = useCallback(async (id: string) => {
    const session = sessionsRef.current.get(id);
    sessionsRef.current.delete(id);
    if (!session) {
      return;
    }
    try {
      await getDownloadModule().cancelDownload(id);
    } catch (error) {
      console.log('Download session cleanup error:', error);
    }
  }, []);

  const startBlobDownload = useCallback(
    async (message: BlobMessage) => {
      const { id } = message;
      if (sessionsRef.current.has(id)) {
        throw new Error('This download is already active.');
      }
      const expectedBytes = Number(message.expectedBytes);
      if (
        !Number.isSafeInteger(expectedBytes) ||
        expectedBytes < 0 ||
        expectedBytes > MAX_BLOB_DOWNLOAD_BYTES
      ) {
        throw new Error('Invalid file size or file exceeds 512 MB.');
      }
      const fileName = sanitizeFileName(
        message.fileName || `download-${Date.now()}`,
      );
      const mimeType = message.mimeType || 'application/octet-stream';
      await getDownloadModule().startDownload(
        id,
        fileName,
        mimeType,
        expectedBytes,
      );
      sessionsRef.current.set(id, {
        fileName,
        mimeType,
        expectedBytes,
        writtenBytes: 0,
        nextChunk: 0,
      });
      acknowledgeBlobMessage(id, -1);
      console.log('Blob download started:', {
        id,
        fileName,
        expectedBytes,
        mimeType,
      });
    },
    [acknowledgeBlobMessage],
  );

  const appendBlobChunk = useCallback(
    async (message: BlobMessage) => {
      const { id } = message;
      const session = sessionsRef.current.get(id);
      if (!session) {
        throw new Error('Download session not found.');
      }
      const index = Number(message.index);
      const data = message.data || '';
      if (!Number.isInteger(index) || index !== session.nextChunk) {
        throw new Error(
          `Unexpected chunk. Expected ${session.nextChunk}, received ${index}.`,
        );
      }
      if (
        !data ||
        data.length > MAX_BASE64_CHUNK_LENGTH ||
        data.length % 4 !== 0 ||
        !/^[A-Za-z0-9+/]*={0,2}$/.test(data)
      ) {
        throw new Error('Invalid Base64 chunk.');
      }
      const chunkBytes = getDecodedBase64Size(data);
      if (
        chunkBytes <= 0 ||
        session.writtenBytes + chunkBytes > session.expectedBytes
      ) {
        throw new Error('Invalid chunk size.');
      }
      await getDownloadModule().appendChunk(id, index, data);
      session.writtenBytes += chunkBytes;
      session.nextChunk += 1;
      acknowledgeBlobMessage(id, index);
    },
    [acknowledgeBlobMessage],
  );

  const finishBlobDownload = useCallback(
    async (message: BlobMessage) => {
      const { id } = message;
      const session = sessionsRef.current.get(id);
      if (!session) {
        throw new Error('Download session not found.');
      }
      if (session.writtenBytes !== session.expectedBytes) {
        throw new Error(
          `File size mismatch. Expected ${session.expectedBytes}, received ${session.writtenBytes}.`,
        );
      }
      if (Platform.OS !== 'android') {
        throw new Error('Downloads are currently configured for Android.');
      }
      const savedUri = await getDownloadModule().finishDownload(id);
      sessionsRef.current.delete(id);
      acknowledgeBlobMessage(id, -2);
      console.log('Blob download completed:', {
        fileName: session.fileName,
        savedUri,
      });
    },
    [acknowledgeBlobMessage],
  );

  const handleBlobMessage = useCallback(
    async (message: BlobMessage) => {
      const { id, type } = message;
      const ackIndex =
        type === 'BLOB_DOWNLOAD_START'
          ? -1
          : type === 'BLOB_DOWNLOAD_FINISH'
          ? -2
          : Number(message.index ?? -1);
      try {
        switch (type) {
          case 'BLOB_DOWNLOAD_START':
            await startBlobDownload(message);
            break;
          case 'BLOB_DOWNLOAD_CHUNK':
            await appendBlobChunk(message);
            break;
          case 'BLOB_DOWNLOAD_FINISH':
            await finishBlobDownload(message);
            break;
          case 'BLOB_DOWNLOAD_ABORT': {
            const session = sessionsRef.current.get(id);
            await safelyNotify(
              getDownloadModule().showFailed(
                id,
                session?.fileName || message.fileName || 'Download',
                message.error || 'Download cancelled',
              ),
            );
            await cleanupSession(id);
            acknowledgeBlobMessage(id, -2);
            console.log('Blob download aborted:', message.error);
            break;
          }
          default:
            console.log('Unknown WebView message:', type);
        }
      } catch (error) {
        const errorMessage =
          error instanceof Error ? error.message : 'Native download failed.';
        console.log('Blob download error:', errorMessage);
        const session = sessionsRef.current.get(id);
        await safelyNotify(
          getDownloadModule().showFailed(
            id,
            session?.fileName || message.fileName || 'Download',
            errorMessage,
          ),
        );
        await cleanupSession(id);
        acknowledgeBlobMessage(id, ackIndex, errorMessage);
        showCustomModal('Download failed', errorMessage);
      }
    },
    [
      acknowledgeBlobMessage,
      appendBlobChunk,
      cleanupSession,
      finishBlobDownload,
      startBlobDownload,
    ],
  );

  const handleWebViewMessage = useCallback(
    (event: WebViewMessageEvent) => {
      try {
        const message = JSON.parse(event.nativeEvent.data) as BlobMessage;
        console.log('WebView message received:', message.type);
        if (
          message.type === 'BLOB_DOWNLOAD_START' ||
          message.type === 'BLOB_DOWNLOAD_CHUNK' ||
          message.type === 'BLOB_DOWNLOAD_FINISH' ||
          message.type === 'BLOB_DOWNLOAD_ABORT'
        ) {
          void handleBlobMessage(message);
        }
      } catch (error) {
        console.log('WebView message parsing error:', error);
      }
    },
    [handleBlobMessage],
  );

  const downloadFile = useCallback(async (url: string, mimeType?: string) => {
    if (Platform.OS !== 'android') {
      showCustomModal(
        'Download',
        'Direct file downloads are currently configured for Android.',
      );
      return;
    }
    if (!url.startsWith('http://') && !url.startsWith('https://')) {
      return;
    }
    try {
      const fileName = getFileNameFromUrl(url);
      const savedUri = await getDownloadModule().downloadFromUrl(
        url,
        fileName,
        mimeType || 'application/octet-stream',
      );
      console.log('URL download completed:', {
        fileName,
        savedUri,
      });
    } catch (error) {
      console.log('Direct download error:', error);
      showCustomModal(
        'Download failed',
        error instanceof Error
          ? error.message
          : 'Unable to download this file.',
      );
    }
  }, []);

  const handleFileDownload = useCallback(
    (event: FileDownloadEvent) => {
      const { downloadUrl, mimeType } = event.nativeEvent;
      if (
        downloadUrl.startsWith('http://') ||
        downloadUrl.startsWith('https://')
      ) {
        void downloadFile(downloadUrl, mimeType);
      }
    },
    [downloadFile],
  );

  useEffect(() => {
    const backHandler = BackHandler.addEventListener(
      'hardwareBackPress',
      () => {
        if (canGoBackRef.current) {
          webViewRef.current?.goBack();
          return true;
        }
        return false;
      },
    );
    return () => {
      backHandler.remove();
    };
  }, []);

  useEffect(() => {
    return () => {
      const activeIds = Array.from(sessionsRef.current.keys());
      activeIds.forEach(id => {
        void getDownloadModule()
          .cancelDownload(id)
          .catch(error => {
            console.log('Download cleanup error:', error);
          });
      });
      sessionsRef.current.clear();
    };
  }, []);

  return (
    <SafeAreaView style={{ flex: 1, backgroundColor: '#ffffff' }}>
      <StatusBar barStyle="dark-content" />
      <WebView
        ref={webViewRef}
        source={{ uri: appConfig.websiteUrl }}
        style={{ flex: 1 }}
        javaScriptEnabled
        domStorageEnabled
        sharedCookiesEnabled
        thirdPartyCookiesEnabled
        originWhitelist={['*']}
        onMessage={handleWebViewMessage}
        onFileDownload={handleFileDownload}
        onNavigationStateChange={navigationState => {
          canGoBackRef.current = navigationState.canGoBack;
        }}
        onError={event => {
          console.log('WebView loading error:', event.nativeEvent);
        }}
        onHttpError={event => {
          console.log('WebView HTTP error:', event.nativeEvent);
        }}
        onRenderProcessGone={() => {
          console.log('WebView render process terminated.');
        }}
        onShouldStartLoadWithRequest={request => {
          const url = request.url;
          if (
            url.startsWith('https://wa.me/') ||
            url.startsWith('https://api.whatsapp.com/')
          ) {
            openExternalApp(url);
            return false;
          }
          if (url.toLowerCase().startsWith('mailto:')) {
            void handleMailTo(url);
            return false;
          }
          return true;
        }}
        onOpenWindow={event => {
          const url = event.nativeEvent.targetUrl;
          if (
            url.startsWith('https://wa.me/') ||
            url.startsWith('https://api.whatsapp.com/')
          ) {
            openExternalApp(url);
          }
        }}
        setSupportMultipleWindows={false}
        allowsBackForwardNavigationGestures
      />
      <CustomAlertModal
        visible={modalVisible}
        title={modalData.title}
        message={modalData.message}
        onClose={() => setModalVisible(false)}
      />
    </SafeAreaView>
  );
};

export default App;
