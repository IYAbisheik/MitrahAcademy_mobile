package com.mitrahacademy

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class DownloadModule(
    private val appContext: ReactApplicationContext
) : ReactContextBaseJavaModule(appContext) {

    companion object {
        private const val CHANNEL_ID = "file_downloads"
        private const val CHANNEL_NAME = "File downloads"
        private const val MAX_DOWNLOAD_BYTES = 512L * 1024L * 1024L
    }

    private data class DownloadSession(
        val file: File,
        val fileName: String,
        val mimeType: String,
        val expectedBytes: Long,
        var writtenBytes: Long = 0L,
        var nextChunk: Int = 0
    )

    private val sessions = ConcurrentHashMap<String, DownloadSession>()

    private val downloadExecutor = Executors.newCachedThreadPool()

    override fun getName(): String = "DownloadModule"

    init {
        createNotificationChannel()
    }

    // ---------------------------------------------------------
    // NOTIFICATION CHANNEL
    // ---------------------------------------------------------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Download progress and completion"
                setShowBadge(false)
            }

            val manager = appContext.getSystemService(
                Context.NOTIFICATION_SERVICE
            ) as NotificationManager

            manager.createNotificationChannel(channel)
        }
    }

    private fun getNotificationId(id: String): Int {
        return (id.hashCode() and Int.MAX_VALUE).coerceAtLeast(1)
    }

    private fun postNotification(
        id: String,
        notification: Notification
    ) {
        try {
            if (
                Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }

            NotificationManagerCompat
                .from(appContext)
                .notify(getNotificationId(id), notification)

        } catch (error: Exception) {
            Log.e("DownloadModule", "Notification error", error)
        }
    }

    private fun showProgressInternal(
        id: String,
        fileName: String,
        progress: Int
    ) {
        val notification = NotificationCompat.Builder(
            appContext,
            CHANNEL_ID
        )
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading $fileName")
            .setContentText("$progress% complete")
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setProgress(100, progress.coerceIn(0, 100), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

        postNotification(id, notification)
    }

    private fun showCompleteInternal(
        id: String,
        fileName: String
    ) {
        val notification = NotificationCompat.Builder(
            appContext,
            CHANNEL_ID
        )
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentText("$fileName saved to Downloads")
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .build()

        postNotification(id, notification)
    }

    private fun showFailedInternal(
        id: String,
        fileName: String,
        reason: String
    ) {
        val notification = NotificationCompat.Builder(
            appContext,
            CHANNEL_ID
        )
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentText(
                reason.take(120).ifBlank {
                    "$fileName could not be downloaded"
                }
            )
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .build()

        postNotification(id, notification)
    }

    // ---------------------------------------------------------
    // PUBLIC NOTIFICATION METHODS
    // ---------------------------------------------------------

    @ReactMethod
    fun showProgress(
        id: String,
        fileName: String,
        progress: Int,
        promise: Promise
    ) {
        try {
            showProgressInternal(id, fileName, progress)
            promise.resolve(true)
        } catch (error: Exception) {
            promise.reject(
                "DOWNLOAD_NOTIFICATION_FAILED",
                error.message,
                error
            )
        }
    }

    @ReactMethod
    fun showComplete(
        id: String,
        fileName: String,
        promise: Promise
    ) {
        try {
            showCompleteInternal(id, fileName)
            promise.resolve(true)
        } catch (error: Exception) {
            promise.reject(
                "DOWNLOAD_NOTIFICATION_FAILED",
                error.message,
                error
            )
        }
    }

    @ReactMethod
    fun showFailed(
        id: String,
        fileName: String,
        reason: String,
        promise: Promise
    ) {
        try {
            showFailedInternal(id, fileName, reason)
            promise.resolve(true)
        } catch (error: Exception) {
            promise.reject(
                "DOWNLOAD_NOTIFICATION_FAILED",
                error.message,
                error
            )
        }
    }

    // ---------------------------------------------------------
    // BLOB DOWNLOAD - START
    // ---------------------------------------------------------

    @ReactMethod
    fun startDownload(
        id: String,
        fileName: String,
        mimeType: String,
        expectedBytes: Double,
        promise: Promise
    ) {
        try {
            // IDs are generated by the web app and may be UUIDs or use a
            // different prefix. They are only used as in-memory map keys and
            // notification identifiers, so validate the character set and
            // length without requiring a specific prefix.
            require(id.matches(Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$"))) {
                "Invalid download ID"
            }

            require(!sessions.containsKey(id)) {
                "This download is already active"
            }

            require(expectedBytes.isFinite()) {
                "Invalid file size"
            }

            require(expectedBytes >= 0 && expectedBytes % 1.0 == 0.0) {
                "Invalid file size"
            }

            require(expectedBytes <= MAX_DOWNLOAD_BYTES.toDouble()) {
                "File exceeds 512 MB"
            }

            val safeName = sanitizeFileName(fileName)

            val tempFile = File.createTempFile(
                "download_",
                ".tmp",
                appContext.cacheDir
            )

            val session = DownloadSession(
                file = tempFile,
                fileName = safeName,
                mimeType = mimeType.ifBlank {
                    "application/octet-stream"
                },
                expectedBytes = expectedBytes.toLong()
            )

            sessions[id] = session

            showProgressInternal(id, safeName, 0)

            promise.resolve(true)

        } catch (error: Exception) {
            promise.reject(
                "DOWNLOAD_START_FAILED",
                error.message,
                error
            )
        }
    }

    // ---------------------------------------------------------
    // BLOB DOWNLOAD - APPEND CHUNK
    // ---------------------------------------------------------

    @ReactMethod
    fun appendChunk(
        id: String,
        index: Int,
        base64: String,
        promise: Promise
    ) {
        val session = sessions[id]

        if (session == null) {
            promise.reject(
                "DOWNLOAD_SESSION_NOT_FOUND",
                "Download session not found"
            )
            return
        }

        try {
            synchronized(session) {
                require(index == session.nextChunk) {
                    "Unexpected chunk. Expected ${session.nextChunk}, received $index"
                }

                require(base64.isNotBlank()) {
                    "Empty Base64 chunk"
                }

                require(base64.length <= 400 * 1024) {
                    "Chunk exceeds maximum size"
                }

                require(base64.length % 4 == 0) {
                    "Invalid Base64 chunk length"
                }

                require(
                    base64.matches(Regex("^[A-Za-z0-9+/]*={0,2}$"))
                ) {
                    "Invalid Base64 data"
                }

                val bytes = Base64.decode(
                    base64,
                    Base64.DEFAULT
                )

                require(bytes.isNotEmpty()) {
                    "Empty decoded chunk"
                }

                require(
                    session.writtenBytes + bytes.size <=
                        session.expectedBytes
                ) {
                    "Received more bytes than expected"
                }

                require(
                    session.writtenBytes + bytes.size <=
                        MAX_DOWNLOAD_BYTES
                ) {
                    "File exceeds 512 MB"
                }

                FileOutputStream(session.file, true).use { output ->
                    output.write(bytes)
                    output.flush()
                }

                session.writtenBytes += bytes.size
                session.nextChunk += 1

                val progress = if (session.expectedBytes > 0) {
                    (
                        session.writtenBytes * 100 /
                            session.expectedBytes
                        ).toInt().coerceIn(0, 99)
                } else {
                    99
                }

                showProgressInternal(
                    id,
                    session.fileName,
                    progress
                )
            }

            promise.resolve(true)

        } catch (error: Exception) {
            promise.reject(
                "DOWNLOAD_CHUNK_FAILED",
                error.message,
                error
            )
        }
    }

    // ---------------------------------------------------------
    // SAVE FILE TO ANDROID DOWNLOADS
    // ---------------------------------------------------------

    private fun saveFileToDownloads(
        sourceFile: File,
        fileName: String,
        mimeType: String
    ): Uri {
        require(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "MediaStore Downloads requires Android 10 or later"
        }

        val values = ContentValues().apply {
            put(
                MediaStore.MediaColumns.DISPLAY_NAME,
                fileName
            )

            put(
                MediaStore.MediaColumns.MIME_TYPE,
                mimeType
            )

            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS
            )

            put(
                MediaStore.MediaColumns.IS_PENDING,
                1
            )
        }

        val resolver = appContext.contentResolver

        val uri = resolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            values
        ) ?: throw Exception("Unable to create Downloads file")

        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(output)
                }
            } ?: throw Exception("Unable to open Downloads file")

            val completedValues = ContentValues().apply {
                put(
                    MediaStore.MediaColumns.IS_PENDING,
                    0
                )
            }

            val updated = resolver.update(
                uri,
                completedValues,
                null,
                null
            )

            if (updated <= 0) {
                throw Exception("Unable to complete Downloads file")
            }

            return uri

        } catch (error: Exception) {
            resolver.delete(uri, null, null)
            throw error
        }
    }

    // ---------------------------------------------------------
    // BLOB DOWNLOAD - FINISH
    // ---------------------------------------------------------

    @ReactMethod
    fun finishDownload(
        id: String,
        promise: Promise
    ) {
        val session = sessions[id]

        if (session == null) {
            promise.reject(
                "DOWNLOAD_SESSION_NOT_FOUND",
                "Download session not found"
            )
            return
        }

        try {
            synchronized(session) {
                require(
                    session.writtenBytes == session.expectedBytes
                ) {
                    "File size mismatch. Expected ${session.expectedBytes}, received ${session.writtenBytes}"
                }

                require(session.file.exists()) {
                    "Temporary download file not found"
                }

                require(
                    session.file.length() == session.expectedBytes
                ) {
                    "Downloaded file verification failed"
                }

                val savedUri = saveFileToDownloads(
                    session.file,
                    session.fileName,
                    session.mimeType
                )

                showCompleteInternal(
                    id,
                    session.fileName
                )

                sessions.remove(id)
                session.file.delete()

                promise.resolve(savedUri.toString())
            }

        } catch (error: Exception) {
            showFailedInternal(
                id,
                session.fileName,
                error.message ?: "Download failed"
            )

            promise.reject(
                "DOWNLOAD_FINISH_FAILED",
                error.message,
                error
            )
        }
    }

    // ---------------------------------------------------------
    // CANCEL BLOB DOWNLOAD
    // ---------------------------------------------------------

    @ReactMethod
    fun cancelDownload(
        id: String,
        promise: Promise
    ) {
        try {
            val session = sessions.remove(id)

            session?.file?.delete()

            promise.resolve(true)

        } catch (error: Exception) {
            promise.reject(
                "DOWNLOAD_CANCEL_FAILED",
                error.message,
                error
            )
        }
    }

    // ---------------------------------------------------------
    // NORMAL HTTP / HTTPS URL DOWNLOAD
    // ---------------------------------------------------------

    @ReactMethod
    fun downloadFromUrl(
        url: String,
        fileName: String,
        mimeType: String,
        promise: Promise
    ) {
        downloadExecutor.execute {
            var connection: HttpURLConnection? = null
            var savedUri: Uri? = null

            val notificationId = "url-${System.nanoTime()}"

            try {
                require(
                    url.startsWith("https://", true) ||
                        url.startsWith("http://", true)
                ) {
                    "Only HTTP and HTTPS URLs are supported"
                }

                require(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    "Downloads require Android 10 or later"
                }

                val safeName = sanitizeFileName(fileName)

                val activeConnection = URL(url).openConnection() as HttpURLConnection
                connection = activeConnection

                activeConnection.connectTimeout = 30000
                activeConnection.readTimeout = 60000
                activeConnection.requestMethod = "GET"
                activeConnection.instanceFollowRedirects = true

                // Reuse WebView cookies for authenticated file URLs.
                val cookie = android.webkit.CookieManager
                    .getInstance()
                    .getCookie(url)

                if (!cookie.isNullOrBlank()) {
                    activeConnection.setRequestProperty("Cookie", cookie)
                }

                activeConnection.connect()

                val responseCode = activeConnection.responseCode

                require(responseCode in 200..299) {
                    "Server returned HTTP $responseCode"
                }

                val totalBytes = activeConnection.contentLengthLong

                require(
                    totalBytes <= MAX_DOWNLOAD_BYTES
                ) {
                    "File exceeds 512 MB"
                }

                val values = ContentValues().apply {
                    put(
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        safeName
                    )

                    put(
                        MediaStore.MediaColumns.MIME_TYPE,
                        mimeType.ifBlank {
                            activeConnection?.contentType
                                ?: "application/octet-stream"
                        }
                    )

                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS
                    )

                    put(
                        MediaStore.MediaColumns.IS_PENDING,
                        1
                    )
                }

                savedUri = appContext.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    values
                ) ?: throw Exception("Unable to create Downloads file")

                var downloadedBytes = 0L
                var lastProgress = -1

                activeConnection.inputStream.use { input ->
                    appContext.contentResolver
                        .openOutputStream(savedUri!!, "w")
                        ?.use { output ->

                            val buffer = ByteArray(16 * 1024)

                            while (true) {
                                val count = input.read(buffer)

                                if (count == -1) break

                                downloadedBytes += count

                                require(
                                    downloadedBytes <= MAX_DOWNLOAD_BYTES
                                ) {
                                    "File exceeds 512 MB"
                                }

                                output.write(buffer, 0, count)

                                if (totalBytes > 0) {
                                    val progress = (
                                        downloadedBytes * 100 / totalBytes
                                        ).toInt().coerceIn(0, 99)

                                    if (progress != lastProgress) {
                                        lastProgress = progress

                                        showProgressInternal(
                                            notificationId,
                                            safeName,
                                            progress
                                        )
                                    }
                                }
                            }
                        } ?: throw Exception(
                            "Unable to open Downloads output"
                        )
                }

                if (totalBytes > 0) {
                    require(downloadedBytes == totalBytes) {
                        "Downloaded file size does not match server content length"
                    }
                }

                val completedValues = ContentValues().apply {
                    put(
                        MediaStore.MediaColumns.IS_PENDING,
                        0
                    )
                }

                val updated = appContext.contentResolver.update(
                    savedUri!!,
                    completedValues,
                    null,
                    null
                )

                require(updated > 0) {
                    "Unable to complete Downloads file"
                }

                showCompleteInternal(
                    notificationId,
                    safeName
                )

                promise.resolve(savedUri.toString())

            } catch (error: Exception) {
                savedUri?.let {
                    appContext.contentResolver.delete(
                        it,
                        null,
                        null
                    )
                }

                showFailedInternal(
                    notificationId,
                    fileName,
                    error.message ?: "Download failed"
                )

                promise.reject(
                    "URL_DOWNLOAD_FAILED",
                    error.message,
                    error
                )

            } finally {
                connection?.disconnect()
            }
        }
    }

    // ---------------------------------------------------------
    // FILE NAME SANITIZATION
    // ---------------------------------------------------------

    private fun sanitizeFileName(value: String): String {
        val safeName = value
            .substringAfterLast("/")
            .substringAfterLast("\\")
            .replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_")
            .replace("..", "_")
            .trim()
            .take(180)

        return safeName.ifBlank {
            "download-${System.currentTimeMillis()}"
        }
    }

    // ---------------------------------------------------------
    // MODULE CLEANUP
    // ---------------------------------------------------------

    override fun invalidate() {
        sessions.values.forEach { session ->
            session.file.delete()
        }

        sessions.clear()
        downloadExecutor.shutdownNow()

        super.invalidate()
    }
}