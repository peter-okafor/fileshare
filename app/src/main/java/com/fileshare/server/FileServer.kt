package com.fileshare.server

import android.content.Context
import android.os.Environment
import android.webkit.MimeTypeMap
import com.google.gson.Gson
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class FileServer(
    private val context: Context,
    port: Int = 8080
) : NanoHTTPD(port) {

    private val gson = Gson()
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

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

        val mimeType = getMimeType(file.name) ?: "application/octet-stream"
        val fis = FileInputStream(file)

        val response = newFixedLengthResponse(
            Response.Status.OK,
            mimeType,
            fis,
            file.length()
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

                tempFile.inputStream().use { input ->
                    FileOutputStream(destFile).use { output ->
                        input.copyTo(output)
                    }
                }
                tempFile.delete()
                uploadedFiles.add(originalName)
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
}
