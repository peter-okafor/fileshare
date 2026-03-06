package com.fileshare.server

import android.content.Context
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.webkit.MimeTypeMap
import com.fileshare.utils.NotificationHelper
import com.fileshare.utils.TransferManager
import com.google.gson.Gson
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class FileServer(
    private val context: Context,
    port: Int = 8080
) : NanoHTTPD(port) {

    private val gson = Gson()
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val mainHandler = Handler(Looper.getMainLooper())

    data class FileItem(
        val name: String,
        val path: String,
        val isDirectory: Boolean,
        val size: Long,
        val modified: String,
        val mimeType: String?
    )

    data class ApiResponse<T>(
        val success: Boolean,
        val data: T? = null,
        val error: String? = null
    )

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val method = session.method

        return try {
            when {
                uri == "/" || uri == "/index.html" -> serveWebUI("index.html")
                uri == "/style.css" -> serveWebUI("style.css")
                uri == "/app.js" -> serveWebUI("app.js")
                uri.startsWith("/api/") -> handleApi(uri, method, session)
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not Found")
            }
        } catch (e: Exception) {
            e.printStackTrace()
            newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                "application/json",
                gson.toJson(ApiResponse<Any>(false, error = e.message))
            )
        }
    }

    private fun serveWebUI(filename: String): Response {
        val mimeType = when {
            filename.endsWith(".html") -> "text/html"
            filename.endsWith(".css") -> "text/css"
            filename.endsWith(".js") -> "application/javascript"
            else -> "text/plain"
        }

        return try {
            val resourceName = filename.replace(".", "_")
            val resourceId = context.resources.getIdentifier(resourceName, "raw", context.packageName)
            if (resourceId != 0) {
                val inputStream = context.resources.openRawResource(resourceId)
                val content = inputStream.bufferedReader().use { it.readText() }
                newFixedLengthResponse(Response.Status.OK, mimeType, content)
            } else {
                newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Resource not found: $filename")
            }
        } catch (e: Exception) {
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Error: ${e.message}")
        }
    }

    private fun handleApi(uri: String, method: Method, session: IHTTPSession): Response {
        return when {
            uri == "/api/info" && method == Method.GET -> handleInfo()
            uri == "/api/files" && method == Method.GET -> handleListFiles(session)
            uri == "/api/download" && method == Method.GET -> handleDownload(session)
            uri == "/api/upload" && method == Method.POST -> handleUpload(session)
            uri == "/api/delete" && method == Method.POST -> handleDelete(session)
            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "API not found")
        }
    }

    private fun handleInfo(): Response {
        val info = mapOf(
            "deviceName" to android.os.Build.MODEL,
            "appVersion" to "1.0",
            "serverPort" to listeningPort
        )
        return jsonResponse(ApiResponse(true, info))
    }

    private fun handleListFiles(session: IHTTPSession): Response {
        val params = session.parameters
        val pathParam = params["path"]?.firstOrNull() ?: ""

        val baseDir = Environment.getExternalStorageDirectory()
        val targetDir = if (pathParam.isEmpty()) {
            baseDir
        } else {
            File(baseDir, pathParam)
        }

        if (!targetDir.exists() || !targetDir.isDirectory) {
            return jsonResponse(ApiResponse<List<FileItem>>(false, error = "Directory not found"))
        }

        // Security check: prevent path traversal
        if (!targetDir.canonicalPath.startsWith(baseDir.canonicalPath)) {
            return jsonResponse(ApiResponse<List<FileItem>>(false, error = "Access denied"))
        }

        val files = targetDir.listFiles()?.map { file ->
            FileItem(
                name = file.name,
                path = file.absolutePath.removePrefix(baseDir.absolutePath).removePrefix("/"),
                isDirectory = file.isDirectory,
                size = if (file.isFile) file.length() else 0,
                modified = dateFormat.format(Date(file.lastModified())),
                mimeType = if (file.isFile) getMimeType(file.name) else null
            )
        }?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) ?: emptyList()

        return jsonResponse(ApiResponse(true, files))
    }

    private fun handleDownload(session: IHTTPSession): Response {
        val params = session.parameters
        val pathParam = params["path"]?.firstOrNull()
            ?: return jsonResponse(ApiResponse<Any>(false, error = "Path required"))

        val baseDir = Environment.getExternalStorageDirectory()
        val file = File(baseDir, pathParam)

        // Security check
        if (!file.canonicalPath.startsWith(baseDir.canonicalPath)) {
            return jsonResponse(ApiResponse<Any>(false, error = "Access denied"))
        }

        if (!file.exists() || !file.isFile) {
            return jsonResponse(ApiResponse<Any>(false, error = "File not found"))
        }

        val transferId = UUID.randomUUID().toString()
        val fileSize = file.length()
        val fileName = file.name

        // Start tracking download (file leaving device)
        TransferManager.startTransfer(transferId, fileName, fileSize, isUpload = false)

        val mimeType = getMimeType(file.name) ?: "application/octet-stream"
        val trackingInputStream = TrackingInputStream(
            FileInputStream(file),
            fileSize,
            onProgress = { transferred ->
                TransferManager.updateProgress(transferId, transferred)
            },
            onComplete = {
                TransferManager.completeTransfer(transferId)
                mainHandler.post {
                    NotificationHelper.showDownloadCompleteNotification(context, fileName)
                }
            }
        )

        val response = newFixedLengthResponse(
            Response.Status.OK,
            mimeType,
            trackingInputStream,
            fileSize
        )
        response.addHeader("Content-Disposition", "attachment; filename=\"${file.name}\"")
        return response
    }

    private fun handleUpload(session: IHTTPSession): Response {
        val files = HashMap<String, String>()
        session.parseBody(files)

        val params = session.parameters
        val pathParam = params["path"]?.firstOrNull() ?: ""

        val baseDir = Environment.getExternalStorageDirectory()
        val targetDir = if (pathParam.isEmpty()) {
            File(baseDir, "Download")
        } else {
            File(baseDir, pathParam)
        }

        // Ensure target directory exists
        if (!targetDir.exists()) {
            targetDir.mkdirs()
        }

        // Security check
        if (!targetDir.canonicalPath.startsWith(baseDir.canonicalPath)) {
            return jsonResponse(ApiResponse<Any>(false, error = "Access denied"))
        }

        val uploadedFiles = mutableListOf<String>()

        files.forEach { (paramName, tempFilePath) ->
            if (paramName.startsWith("file")) {
                val originalName = params[paramName]?.firstOrNull() ?: "uploaded_file"
                val tempFile = File(tempFilePath)
                val destFile = File(targetDir, originalName)
                val fileSize = tempFile.length()
                val transferId = UUID.randomUUID().toString()

                // Start tracking upload (file coming to device)
                TransferManager.startTransfer(transferId, originalName, fileSize, isUpload = true)

                var transferred = 0L
                tempFile.inputStream().use { input ->
                    FileOutputStream(destFile).use { output ->
                        val buffer = ByteArray(8192)
                        var bytesRead: Int
                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            output.write(buffer, 0, bytesRead)
                            transferred += bytesRead
                            TransferManager.updateProgress(transferId, transferred)
                        }
                    }
                }
                tempFile.delete()
                uploadedFiles.add(originalName)

                // Complete transfer
                TransferManager.completeTransfer(transferId)
            }
        }

        // Send notification for completed uploads
        if (uploadedFiles.isNotEmpty()) {
            mainHandler.post {
                if (uploadedFiles.size == 1) {
                    NotificationHelper.showUploadCompleteNotification(context, uploadedFiles.first())
                } else {
                    NotificationHelper.showMultipleUploadsCompleteNotification(context, uploadedFiles.size)
                }
            }
        }

        return jsonResponse(ApiResponse(true, mapOf("uploaded" to uploadedFiles)))
    }

    private fun handleDelete(session: IHTTPSession): Response {
        val files = HashMap<String, String>()
        session.parseBody(files)

        val params = session.parameters
        val pathParam = params["path"]?.firstOrNull()
            ?: return jsonResponse(ApiResponse<Any>(false, error = "Path required"))

        val baseDir = Environment.getExternalStorageDirectory()
        val file = File(baseDir, pathParam)

        // Security check
        if (!file.canonicalPath.startsWith(baseDir.canonicalPath)) {
            return jsonResponse(ApiResponse<Any>(false, error = "Access denied"))
        }

        if (!file.exists()) {
            return jsonResponse(ApiResponse<Any>(false, error = "File not found"))
        }

        val deleted = if (file.isDirectory) {
            file.deleteRecursively()
        } else {
            file.delete()
        }

        return jsonResponse(ApiResponse(true, mapOf("deleted" to deleted)))
    }

    private fun getMimeType(filename: String): String? {
        val extension = MimeTypeMap.getFileExtensionFromUrl(filename)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
    }

    private fun <T> jsonResponse(response: ApiResponse<T>): Response {
        return newFixedLengthResponse(
            Response.Status.OK,
            "application/json",
            gson.toJson(response)
        )
    }

    /**
     * InputStream wrapper that tracks read progress
     */
    private class TrackingInputStream(
        private val inputStream: FileInputStream,
        private val totalSize: Long,
        private val onProgress: (Long) -> Unit,
        private val onComplete: () -> Unit
    ) : java.io.InputStream() {

        private var transferred: Long = 0
        private var lastReportedProgress: Long = 0
        private val reportThreshold = totalSize / 100 // Report every 1%

        override fun read(): Int {
            val byte = inputStream.read()
            if (byte != -1) {
                transferred++
                reportProgress()
            } else {
                onComplete()
            }
            return byte
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val bytesRead = inputStream.read(b, off, len)
            if (bytesRead > 0) {
                transferred += bytesRead
                reportProgress()
            } else if (bytesRead == -1) {
                onComplete()
            }
            return bytesRead
        }

        private fun reportProgress() {
            if (transferred - lastReportedProgress >= reportThreshold || transferred == totalSize) {
                lastReportedProgress = transferred
                onProgress(transferred)
            }
        }

        override fun close() {
            inputStream.close()
        }

        override fun available(): Int = inputStream.available()
    }
}
