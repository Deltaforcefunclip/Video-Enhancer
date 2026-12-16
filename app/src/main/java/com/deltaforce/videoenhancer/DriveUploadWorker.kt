package com.deltaforce.videoenhancer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.Data
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

class DriveUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        const val KEY_VIDEO_URI = "video_uri"
        const val KEY_PROGRESS = "progress"
        const val KEY_ERROR = "error"
        private const val DRIVE_API = "https://www.googleapis.com/drive/v3"
        private const val UPLOAD_API = "https://www.googleapis.com/upload/drive/v3"
        private const val CHUNK_SIZE = 8 * 1024 * 1024
    }

    override suspend fun doWork(): Result {
        val uriText = inputData.getString(KEY_VIDEO_URI)
            ?: return failure("URI video tidak ditemukan")
        return try {
            val uri = Uri.parse(uriText)
            val token = obtainAccessToken()
            val length = applicationContext.contentResolver
                .openAssetFileDescriptor(uri, "r")?.use { it.length }
                ?: -1L
            if (length <= 0L) throw IOException("Ukuran video tidak dapat dibaca")

            val displayName = queryDisplayName(uri)
            val inputFolderId = ensureFolder(token, "VideoEnhancer", "root")
                .let { ensureFolder(token, "input", it) }
            uploadResumable(token, uri, displayName, inputFolderId, length)
            Result.success(
                Data.Builder()
                    .putString("drive_file_name", displayName)
                    .putLong("drive_file_size", length)
                    .build()
            )
        } catch (error: Exception) {
            failure(error.message ?: error.javaClass.simpleName)
        }
    }

    private fun obtainAccessToken(): String {
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(
                listOf(Scope("https://www.googleapis.com/auth/drive"))
            )
            .build()
        val result = Tasks.await(
            Identity.getAuthorizationClient(applicationContext).authorize(request)
        )
        if (result.hasResolution()) {
            throw IOException("Izin Drive perlu dibuka ulang. Tekan tombol Cloud AI lagi.")
        }
        return result.accessToken?.takeIf { it.isNotBlank() }
            ?: throw IOException("Token akses Google Drive kosong")
    }

    private fun queryDisplayName(uri: Uri): String {
        var name = "video_${System.currentTimeMillis()}.mp4"
        applicationContext.contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) name = cursor.getString(index) ?: name
            }
        }
        return name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .ifBlank { "video_${System.currentTimeMillis()}.mp4" }
    }

    private fun ensureFolder(token: String, name: String, parentId: String): String {
        val escaped = name.replace("\\", "\\\\").replace("'", "\\'")
        val query = "name='$escaped' and mimeType='application/vnd.google-apps.folder' " +
            "and '$parentId' in parents and trashed=false"
        val encoded = URLEncoder.encode(query, "UTF-8")
        val response = request(
            "GET",
            "$DRIVE_API/files?q=$encoded&fields=files(id,name)&pageSize=10",
            token
        )
        val files = JSONObject(response).optJSONArray("files")
        if (files != null && files.length() > 0) {
            return files.getJSONObject(0).getString("id")
        }

        val metadata = JSONObject()
            .put("name", name)
            .put("mimeType", "application/vnd.google-apps.folder")
            .put("parents", org.json.JSONArray().put(parentId))
        val created = request(
            "POST",
            "$DRIVE_API/files?fields=id",
            token,
            "application/json",
            metadata.toString().toByteArray(Charsets.UTF_8)
        )
        return JSONObject(created).getString("id")
    }

    private suspend fun uploadResumable(
        token: String,
        uri: Uri,
        fileName: String,
        parentId: String,
        totalBytes: Long
    ) {
        val metadata = JSONObject()
            .put("name", fileName)
            .put("mimeType", "video/mp4")
            .put("parents", org.json.JSONArray().put(parentId))

        val init = URL("$UPLOAD_API/files?uploadType=resumable&fields=id,name,size")
            .openConnection() as HttpURLConnection
        init.requestMethod = "POST"
        init.connectTimeout = 30_000
        init.readTimeout = 30_000
        init.doOutput = true
        init.setRequestProperty("Authorization", "Bearer $token")
        init.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        init.setRequestProperty("X-Upload-Content-Type", "video/mp4")
        init.setRequestProperty("X-Upload-Content-Length", totalBytes.toString())
        init.outputStream.use { it.write(metadata.toString().toByteArray(Charsets.UTF_8)) }
        val initCode = init.responseCode
        if (initCode !in 200..299) {
            val detail = readResponse(init)
            init.disconnect()
            throw IOException("Drive menolak sesi upload ($initCode): $detail")
        }
        val sessionUrl = init.getHeaderField("Location")
            ?: run {
                init.disconnect()
                throw IOException("Drive tidak mengembalikan URL sesi upload")
            }
        init.disconnect()

        val input = applicationContext.contentResolver.openInputStream(uri)
            ?: throw IOException("Tidak dapat membaca video sumber")
        input.use { stream ->
            var offset = 0L
            val buffer = ByteArray(CHUNK_SIZE)
            while (offset < totalBytes) {
                if (isStopped) throw IOException("Upload dihentikan")
                var count = 0
                val wanted = minOf(buffer.size.toLong(), totalBytes - offset).toInt()
                while (count < wanted) {
                    val read = stream.read(buffer, count, wanted - count)
                    if (read < 0) break
                    count += read
                }
                if (count <= 0) throw IOException("Video sumber terputus saat dibaca")

                val end = offset + count - 1
                val connection = URL(sessionUrl).openConnection() as HttpURLConnection
                connection.requestMethod = "PUT"
                connection.connectTimeout = 30_000
                connection.readTimeout = 120_000
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(count)
                connection.setRequestProperty("Content-Type", "video/mp4")
                connection.setRequestProperty("Content-Length", count.toString())
                connection.setRequestProperty(
                    "Content-Range", "bytes $offset-$end/$totalBytes"
                )
                connection.outputStream.use { out -> out.write(buffer, 0, count) }
                val code = connection.responseCode
                if (code == 200 || code == 201) {
                    setProgress(
                        Data.Builder().putInt(KEY_PROGRESS, 100).build()
                    )
                    connection.disconnect()
                    return
                }
                if (code != 308) {
                    val detail = readResponse(connection)
                    connection.disconnect()
                    throw IOException("Upload Drive gagal ($code): $detail")
                }
                val range = connection.getHeaderField("Range")
                connection.disconnect()
                offset = if (range != null && range.contains("-")) {
                    range.substringAfterLast("-").toLong() + 1L
                } else {
                    end + 1L
                }
                val percent = ((offset * 100L) / totalBytes).toInt().coerceIn(0, 99)
                setProgress(Data.Builder().putInt(KEY_PROGRESS, percent).build())
            }
        }
        throw IOException("Sesi upload berakhir tanpa konfirmasi file selesai")
    }

    private fun request(
        method: String,
        address: String,
        token: String,
        contentType: String? = null,
        body: ByteArray? = null
    ): String {
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        connection.setRequestProperty("Authorization", "Bearer $token")
        if (contentType != null) connection.setRequestProperty("Content-Type", contentType)
        if (body != null) {
            connection.doOutput = true
            connection.outputStream.use { it.write(body) }
        }
        val code = connection.responseCode
        val response = readResponse(connection)
        connection.disconnect()
        if (code !in 200..299) throw IOException("Drive API error $code: $response")
        return response
    }

    private fun readResponse(connection: HttpURLConnection): String {
        val stream = if (connection.responseCode in 200..299 || connection.responseCode == 308) {
            connection.inputStream
        } else {
            connection.errorStream
        } ?: return ""
        return stream.bufferedReader().use { it.readText() }.take(1000)
    }

    private fun failure(message: String): Result =
        Result.failure(Data.Builder().putString(KEY_ERROR, message.take(500)).build())
}
