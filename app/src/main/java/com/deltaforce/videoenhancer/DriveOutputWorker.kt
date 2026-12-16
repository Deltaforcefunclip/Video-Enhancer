package com.deltaforce.videoenhancer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class DriveOutputWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        const val KEY_ORIGINAL_NAME = "original_name"
        const val KEY_STATUS = "status"
        const val KEY_ERROR = "error"
        private const val DRIVE_API = "https://www.googleapis.com/drive/v3"
        private const val OUTPUT_DIR = "Movies/VideoEnhancer"
    }

    override suspend fun doWork(): Result {
        val originalName = inputData.getString(KEY_ORIGINAL_NAME)
            ?: return failure("Nama video sumber tidak ditemukan")
        return try {
            setProgress(Data.Builder().putString(KEY_STATUS, "Menghubungkan ke Google Drive...").build())
            val token = accessToken()
            val rootId = findFolder(token, "VideoEnhancer", "root")
                ?: throw IOException("Folder VideoEnhancer tidak ditemukan")
            val outputId = findFolder(token, "output", rootId)
                ?: throw IOException("Folder output belum dibuat di Google Drive")

            val outputName = "AI_Enhanced_$originalName"
            setProgress(Data.Builder().putString(KEY_STATUS, "Mencari $outputName di folder output...").build())
            val file = findOutputFile(token, outputId, outputName)
                ?: return Result.retry()

            val fileId = file.getString("id")
            val fileName = file.optString("name", outputName)
            setProgress(Data.Builder().putString(KEY_STATUS, "Mengunduh hasil AI: $fileName...").build())
            val savedUri = downloadToGallery(token, fileId, fileName)
            Result.success(
                Data.Builder()
                    .putString("saved_uri", savedUri.toString())
                    .putString("saved_name", fileName)
                    .build()
            )
        } catch (error: Exception) {
            if (runAttemptCount < 9 && (error is IOException)) {
                Result.retry()
            } else {
                failure(error.message ?: error.javaClass.simpleName)
            }
        }
    }

    private fun accessToken(): String {
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope("https://www.googleapis.com/auth/drive")))
            .build()
        val result = Tasks.await(
            Identity.getAuthorizationClient(applicationContext).authorize(request)
        )
        if (result.hasResolution()) {
            throw IOException("Izin Drive perlu diperbarui. Buka aplikasi lalu tekan CEK HASIL CLOUD LAGI.")
        }
        return result.accessToken?.takeIf { it.isNotBlank() }
            ?: throw IOException("Token Google Drive tidak tersedia")
    }

    private fun findFolder(token: String, name: String, parentId: String): String? {
        val escaped = name.replace("\\", "\\\\").replace("'", "\\'")
        val q = "name='$escaped' and mimeType='application/vnd.google-apps.folder' and '$parentId' in parents and trashed=false"
        val address = "$DRIVE_API/files?q=${URLEncoder.encode(q, "UTF-8")}&fields=files(id)&pageSize=5"
        val json = JSONObject(apiRequest("GET", address, token))
        val files = json.optJSONArray("files") ?: return null
        return if (files.length() > 0) files.getJSONObject(0).optString("id").takeIf { it.isNotBlank() } else null
    }

    private fun findOutputFile(token: String, parentId: String, name: String): JSONObject? {
        val escaped = name.replace("\\", "\\\\").replace("'", "\\'")
        val q = "name='$escaped' and '$parentId' in parents and trashed=false"
        val address = "$DRIVE_API/files?q=${URLEncoder.encode(q, "UTF-8")}&fields=files(id,name,mimeType,size)&pageSize=10"
        val files = JSONObject(apiRequest("GET", address, token)).optJSONArray("files")
            ?: return null
        for (i in 0 until files.length()) {
            val item = files.getJSONObject(i)
            if (item.optString("mimeType") == "video/mp4") return item
        }
        return null
    }

    private fun downloadToGallery(token: String, fileId: String, fileName: String): Uri {
        val safeName = fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .ifBlank { "AI_Enhanced_${System.currentTimeMillis()}.mp4" }
            .let { if (it.endsWith(".mp4", true)) it else "$it.mp4" }
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, safeName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, OUTPUT_DIR)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val destination = applicationContext.contentResolver.insert(collection, values)
            ?: throw IOException("Tidak dapat membuat file hasil di Galeri")
        try {
            val connection = URL("$DRIVE_API/files/$fileId?alt=media").openConnection() as HttpURLConnection
            connection.connectTimeout = 30_000
            connection.readTimeout = 120_000
            connection.setRequestProperty("Authorization", "Bearer $token")
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                connection.disconnect()
                throw IOException("Download Drive gagal ($code): ${detail.take(300)}")
            }
            val output = applicationContext.contentResolver.openOutputStream(destination, "w")
                ?: throw IOException("Tidak dapat membuka file tujuan")
            connection.inputStream.use { input ->
                output.use { target -> input.copyTo(target, 1024 * 1024) }
            }
            connection.disconnect()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val ready = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                applicationContext.contentResolver.update(destination, ready, null, null)
            }
            return destination
        } catch (error: Exception) {
            applicationContext.contentResolver.delete(destination, null, null)
            throw error
        }
    }

    private fun apiRequest(method: String, address: String, token: String): String {
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        connection.setRequestProperty("Authorization", "Bearer $token")
        val code = connection.responseCode
        val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        connection.disconnect()
        if (code !in 200..299) throw IOException("Drive API error $code: ${body.take(300)}")
        return body
    }

    private fun failure(message: String): Result =
        Result.failure(Data.Builder().putString(KEY_ERROR, message.take(500)).build())
}
