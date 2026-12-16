package com.deltaforce.videoenhancer

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.activity.result.IntentSenderRequest
import androidx.work.Constraints
import androidx.work.BackoffPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

@UnstableApi
class MainActivity : ComponentActivity() {
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var previewContainer: FrameLayout
    private lateinit var statusView: TextView
    private lateinit var cloudStatusView: TextView
    private lateinit var modelButton: Button
    private lateinit var presetButton: Button
    private lateinit var exportButton: Button
    private lateinit var cloudButton: Button
    private lateinit var cancelButton: Button
    private lateinit var playPauseButton: Button
    private lateinit var aiProgressBar: ProgressBar
    private lateinit var aiProgressLabel: TextView

    private var selectedVideoUri: Uri? = null

    private val cloudAuthorizationLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            try {
                val authorization = Identity.getAuthorizationClient(this)
                    .getAuthorizationResultFromIntent(result.data)
                if (authorization.accessToken.isNullOrBlank()) {
                    statusView.text = "Izin Google Drive tidak menghasilkan token akses"
                } else {
                    enqueueCloudUpload()
                }
            } catch (error: Exception) {
                statusView.text = "Otorisasi Drive gagal: ${error.message ?: "error"}"
            }
        } else {
            statusView.text = "Izin Google Drive belum diberikan"
        }
    }
    private var previewAspectRatio = 16f / 9f
    private var aiEngine: VdsrEngine? = null
    private var isModelLoading = false
    private var isExporting = false
    private var presetSelected = true
    private var activePipeline: MediaCodecVideoPipeline? = null
    private var lastExportUri: Uri? = null
    private val aiExecutor = Executors.newSingleThreadExecutor()
    private val cloudStatusExecutor = Executors.newSingleThreadExecutor()
    private val cloudStatusHandler = Handler(Looper.getMainLooper())
    private val cloudStatusCheckRunning = AtomicBoolean(false)
    private val cloudStatusPollIntervalMs = 30_000L
    private val cloudStatusRunnable = object : Runnable {
        override fun run() { checkCloudStatus() }
    }

    private val videoPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // Some document providers grant temporary access only.
            }
            selectedVideoUri = uri
            lastExportUri = null
            playVideo(uri)
            updateExportAvailability()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
        initializePlayer()
    }

    private fun buildScreen() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(14))
            setBackgroundColor(0xFF101216.toInt())
        }

        val title = TextView(this).apply {
            text = "VIDEO ENHANCER"
            textSize = 22f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
        }
        content.addView(title, matchWidthWrapHeight())

        cloudStatusView = TextView(this).apply {
            text = "⚪ CLOUD: MEMERIKSA STATUS..."
            textSize = 13f
            setTextColor(0xFFB8C0CC.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, dp(7))
        }
        content.addView(cloudStatusView, matchWidthWrapHeight())

        statusView = TextView(this).apply {
            text = "Pilih video untuk mulai"
            textSize = 13f
            setTextColor(0xFFB8C0CC.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        }
        content.addView(statusView, matchWidthWrapHeight())

        val chooseButton = Button(this).apply {
            text = "PILIH VIDEO"
            setOnClickListener { videoPicker.launch(arrayOf("video/*")) }
        }
        content.addView(chooseButton, matchWidthWrapHeight())

        previewContainer = FrameLayout(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            clipToPadding = true
            clipChildren = true
        }
        content.addView(
            previewContainer,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(202)
            ).apply {
                topMargin = dp(12)
                bottomMargin = dp(4)
            }
        )

        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            setShutterBackgroundColor(0xFF000000.toInt())
        }
        previewContainer.addView(
            playerView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        playPauseButton = Button(this).apply {
            text = "PUTAR"
            isEnabled = false
            setOnClickListener {
                val currentPlayer = player ?: return@setOnClickListener
                if (currentPlayer.isPlaying) {
                    currentPlayer.pause()
                } else {
                    if (currentPlayer.playbackState == Player.STATE_ENDED) {
                        currentPlayer.seekTo(0L)
                    }
                    currentPlayer.play()
                }
                updatePlayPauseButton(currentPlayer.isPlaying)
            }
        }
        content.addView(
            playPauseButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(2)
                bottomMargin = dp(8)
            }
        )

        val description = TextView(this).apply {
            text = "MODEL AI • TEXTURE & EDGE RECONSTRUCTION"
            textSize = 13f
            setTextColor(0xFF75D69C.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
        }
        content.addView(description, matchWidthWrapHeight())

        modelButton = Button(this).apply {
            text = "UJI MODEL AI GPU"
            isEnabled = false
            setOnClickListener { loadAndTestAiModel() }
        }
        content.addView(
            modelButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        )

        presetButton = Button(this).apply {
            text = "✓ AI TEXTURE & EDGE • VDSR"
            isAllCaps = false
            setOnClickListener {
                presetSelected = !presetSelected
                text = if (presetSelected) "✓ AI TEXTURE & EDGE • VDSR"
                    else "PILIH PRESET AI TEXTURE & EDGE"
                updateExportAvailability()
            }
        }
        content.addView(presetButton, matchWidthWrapHeight())

        exportButton = Button(this).apply {
            text = "3 • EXPORT MP4"
            isEnabled = false
            setOnClickListener { startExport() }
        }
        content.addView(exportButton, matchWidthWrapHeight())

        cloudButton = Button(this).apply {
            text = "KIRIM KE CLOUD AI"
            isAllCaps = false
            isEnabled = false
            setOnClickListener { requestDriveAuthorization() }
        }
        content.addView(
            cloudButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        )

        cancelButton = Button(this).apply {
            text = "BATALKAN EKSPOR"
            visibility = View.GONE
            setOnClickListener {
                activePipeline?.cancel()
                isEnabled = false
                text = "MEMBATALKAN..."
                statusView.text = "Permintaan pembatalan dikirim..."
            }
        }
        content.addView(cancelButton, matchWidthWrapHeight())

        aiProgressLabel = TextView(this).apply {
            text = "PROGRES PERSIAPAN MODEL AI"
            textSize = 11f
            setTextColor(0xFFB8C0CC.toInt())
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, dp(8), 0, dp(2))
        }
        content.addView(aiProgressLabel, matchWidthWrapHeight())

        aiProgressBar = ProgressBar(
            this,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        content.addView(
            aiProgressBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(6)
            ).apply {
                topMargin = dp(2)
                bottomMargin = dp(8)
            }
        )

        val note = TextView(this).apply {
            text = "VDSR • LiteRT FP16 • inferensi lokal di perangkat"
            textSize = 11f
            setTextColor(0xFF8993A2.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, 0)
        }
        content.addView(note, matchWidthWrapHeight())

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(
                content,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        setContentView(scroll)

        previewContainer.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = right - left
            if (width > 0) updatePreviewHeight(width)
        }
    }

    private fun initializePlayer() {
        player = ExoPlayer.Builder(this).build().also { exoPlayer ->
            playerView.player = exoPlayer
            exoPlayer.setVideoEffects(emptyList())
            exoPlayer.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width <= 0 || videoSize.height <= 0) return
                    val rawRatio = videoSize.width.toFloat() *
                        videoSize.pixelWidthHeightRatio / videoSize.height.toFloat()
                    val correctedRatio = if (
                        videoSize.unappliedRotationDegrees == 90 ||
                        videoSize.unappliedRotationDegrees == 270
                    ) {
                        1f / rawRatio
                    } else {
                        rawRatio
                    }
                    previewAspectRatio = correctedRatio.coerceIn(0.25f, 4f)
                    previewContainer.post { updatePreviewHeight(previewContainer.width) }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    updatePlayPauseButton(isPlaying)
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) {
                        updatePlayPauseButton(false)
                    }
                }
            })
        }
    }

    private fun updatePreviewHeight(width: Int) {
        if (width <= 0 || !::previewContainer.isInitialized) return
        val params = previewContainer.layoutParams
        val targetHeight = (width / previewAspectRatio).roundToInt().coerceAtLeast(dp(1))
        if (params.height != targetHeight) {
            params.height = targetHeight
            previewContainer.layoutParams = params
        }
    }

    private fun updatePlayPauseButton(isPlaying: Boolean) {
        if (!::playPauseButton.isInitialized) return
        playPauseButton.text = if (isPlaying) "JEDA" else "PUTAR"
    }

    private fun playVideo(uri: Uri) {
        val currentPlayer = player ?: return
        currentPlayer.pause()
        currentPlayer.setVideoEffects(emptyList())
        currentPlayer.setMediaItem(MediaItem.fromUri(uri))
        currentPlayer.prepare()
        currentPlayer.playWhenReady = false
        playPauseButton.isEnabled = true
        updatePlayPauseButton(false)
        modelButton.isEnabled = true
        statusView.text = if (aiEngine == null) "Video dipilih • aktifkan model AI" else "Video siap • VDSR GPU aktif"
        updateExportAvailability()
        cloudButton.isEnabled = true
    }

    private fun loadAndTestAiModel() {
        if (aiEngine != null) {
            statusView.text = "Model VDSR sudah aktif • GPU"
            return
        }
        if (isModelLoading) return

        isModelLoading = true
        modelButton.isEnabled = false
        modelButton.text = "MENYIAPKAN AI..."
        aiProgressLabel.visibility = View.VISIBLE
        aiProgressBar.visibility = View.VISIBLE
        aiProgressLabel.text = "1/2 • Memuat model dan menyiapkan runtime GPU"
        statusView.text = "Menyiapkan VDSR LiteRT..."

        aiExecutor.execute {
            var loadedEngine: VdsrEngine? = null
            try {
                loadedEngine = VdsrEngine.create(this)
                runOnUiThread {
                    aiProgressLabel.text = "2/2 • Menjalankan inferensi uji pada GPU"
                    statusView.text = "Model termuat • sedang menguji inferensi GPU..."
                }
                // Warm-up inference verifies model loading, tensor layout and GPU execution.
                val testInput = FloatArray(VdsrEngine.INPUT_COUNT) { 0.12f }
                val testOutput = loadedEngine.enhance(testInput)
                check(testOutput.size == VdsrEngine.INPUT_COUNT)
                check(testOutput.all { it.isFinite() }) {
                    "Model menghasilkan nilai tidak valid"
                }

                val readyEngine = loadedEngine
                runOnUiThread {
                    aiEngine = readyEngine
                    isModelLoading = false
                    modelButton.isEnabled = true
                    modelButton.text = "MODEL AI GPU SIAP"
                    aiProgressBar.visibility = View.GONE
                    aiProgressLabel.text = "SELESAI • Model siap digunakan"
                    aiProgressLabel.visibility = View.VISIBLE
                    statusView.text = "VDSR aktif • pilih preset AI lalu ekspor MP4"
                    updateExportAvailability()
                }
            } catch (error: Exception) {
                loadedEngine?.close()
                runOnUiThread {
                    isModelLoading = false
                    modelButton.isEnabled = true
                    modelButton.text = "COBA MUAT MODEL LAGI"
                    aiProgressBar.visibility = View.GONE
                    aiProgressLabel.text = "GAGAL • Persiapan model tidak selesai"
                    aiProgressLabel.visibility = View.VISIBLE
                    statusView.text =
                        "Model GPU tidak dapat dijalankan: ${error.message ?: "error"}"
                }
            }
        }
    }


    private fun startCloudStatusPolling() {
        if (!::cloudStatusView.isInitialized) return
        cloudStatusHandler.removeCallbacks(cloudStatusRunnable)
        cloudStatusView.text = "⚪ CLOUD: MEMERIKSA..."
        cloudStatusHandler.post(cloudStatusRunnable)
    }

    private fun stopCloudStatusPolling() {
        cloudStatusHandler.removeCallbacks(cloudStatusRunnable)
    }

    private fun checkCloudStatus() {
        if (!cloudStatusCheckRunning.compareAndSet(false, true)) {
            cloudStatusHandler.postDelayed(cloudStatusRunnable, cloudStatusPollIntervalMs)
            return
        }
        cloudStatusExecutor.execute {
            val result = try {
                readCloudWorkerStatus()
            } catch (error: Exception) {
                if (error.message.orEmpty().contains("OTORISASI_DRIVE_REQUIRED")) {
                    "🔐 CLOUD: IZIN GOOGLE DRIVE DIPERLUKAN" to 0xFFFFC857.toInt()
                } else {
                    "⚪ CLOUD: TIDAK DAPAT DIPERIKSA" to 0xFFB8C0CC.toInt()
                }
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::cloudStatusView.isInitialized) {
                    cloudStatusView.text = result.first
                    cloudStatusView.setTextColor(result.second)
                    cloudStatusCheckRunning.set(false)
                    cloudStatusHandler.postDelayed(cloudStatusRunnable, cloudStatusPollIntervalMs)
                } else {
                    cloudStatusCheckRunning.set(false)
                }
            }
        }
    }

    private fun readCloudWorkerStatus(): Pair<String, Int> {
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope("https://www.googleapis.com/auth/drive")))
            .build()
        val authorization = Tasks.await(Identity.getAuthorizationClient(this).authorize(request))
        if (authorization.hasResolution()) throw IOException("OTORISASI_DRIVE_REQUIRED")
        val token = authorization.accessToken?.takeIf { it.isNotBlank() }
            ?: throw IOException("Token Google Drive tidak tersedia")

        val rootQuery = "name='VideoEnhancer' and mimeType='application/vnd.google-apps.folder' and 'root' in parents and trashed=false"
        val rootUrl = "https://www.googleapis.com/drive/v3/files?q=" +
            URLEncoder.encode(rootQuery, "UTF-8") + "&fields=files(id)&pageSize=1"
        val rootFiles = JSONObject(driveStatusRequest(rootUrl, token)).optJSONArray("files")
        if (rootFiles == null || rootFiles.length() == 0) {
            return "🔴 CLOUD: FOLDER DRIVE TIDAK DITEMUKAN" to 0xFFFF6B6B.toInt()
        }
        val folderId = rootFiles.getJSONObject(0).getString("id")
        val statusQuery = "name='worker_status.json' and '" + folderId + "' in parents and trashed=false"
        val statusUrl = "https://www.googleapis.com/drive/v3/files?q=" +
            URLEncoder.encode(statusQuery, "UTF-8") + "&fields=files(id)&pageSize=1"
        val statusFiles = JSONObject(driveStatusRequest(statusUrl, token)).optJSONArray("files")
        if (statusFiles == null || statusFiles.length() == 0) {
            return "🔴 CLOUD: WORKER BELUM AKTIF" to 0xFFFF6B6B.toInt()
        }
        val fileId = statusFiles.getJSONObject(0).getString("id")
        val payload = JSONObject(driveStatusRequest(
            "https://www.googleapis.com/drive/v3/files/" + fileId + "?alt=media", token
        ))
        val updatedAt = payload.optLong("updated_at", 0L)
        val age = (System.currentTimeMillis() / 1000L - updatedAt).coerceAtLeast(0L)
        if (updatedAt <= 0L || age > 90L || payload.optString("status") != "ACTIVE") {
            return "🔴 CLOUD: TERPUTUS • heartbeat " + age + "s lalu" to 0xFFFF6B6B.toInt()
        }
        val gpu = payload.optString("gpu", "GPU")
        if (payload.optString("mode") == "PROCESSING") {
            val name = payload.optString("current_file")
            val done = payload.optInt("processed_frames", 0)
            val total = payload.optInt("total_frames", 0)
            val progress = if (total > 0) " • " + (done * 100 / total).coerceIn(0, 100) + "%" else ""
            val fileLine = if (name.isNotBlank()) "\n" + name else ""
            return ("🟡 CLOUD MEMPROSES" + progress + " • " + gpu + fileLine) to 0xFFFFC857.toInt()
        }
        return "🟢 CLOUD AKTIF • MENUNGGU VIDEO • " + gpu to 0xFF75D69C.toInt()
    }

    private fun driveStatusRequest(address: String, token: String): String {
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 25_000
        connection.setRequestProperty("Authorization", "Bearer " + token)
        val code = connection.responseCode
        val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        connection.disconnect()
        if (code !in 200..299) throw IOException("Google Drive API " + code + ": " + body.take(200))
        return body
    }
    private fun requestDriveAuthorization() {
        val uri = selectedVideoUri ?: run {
            statusView.text = "Pilih video terlebih dahulu"
            return
        }
        cloudButton.isEnabled = false
        statusView.text = "Meminta izin akses Google Drive..."
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(
                listOf(Scope("https://www.googleapis.com/auth/drive"))
            )
            .build()

        Identity.getAuthorizationClient(this)
            .authorize(request)
            .addOnSuccessListener { authorization ->
                if (authorization.hasResolution()) {
                    val pendingIntent = authorization.pendingIntent
                    if (pendingIntent == null) {
                        cloudButton.isEnabled = true
                        statusView.text = "Google tidak memberikan dialog otorisasi"
                    } else {
                        cloudAuthorizationLauncher.launch(
                            IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                        )
                    }
                } else if (!authorization.accessToken.isNullOrBlank()) {
                    enqueueCloudUpload()
                } else {
                    cloudButton.isEnabled = true
                    statusView.text = "Token Google Drive tidak tersedia"
                }
            }
            .addOnFailureListener { error ->
                cloudButton.isEnabled = true
                statusView.text = "Gagal meminta izin Drive: ${error.message ?: "error"}"
            }
    }

    private fun enqueueCloudUpload() {
        val uri = selectedVideoUri ?: return
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<DriveUploadWorker>()
            .setInputData(workDataOf(DriveUploadWorker.KEY_VIDEO_URI to uri.toString()))
            .setConstraints(constraints)
            .addTag("video-enhancer-cloud-upload")
            .build()

        WorkManager.getInstance(this).enqueue(request)
        cloudButton.isEnabled = false
        cloudButton.text = "MENGIRIM KE GOOGLE DRIVE..."
        statusView.text = "Upload cloud dijadwalkan • aplikasi boleh berjalan di latar belakang"

        WorkManager.getInstance(this)
            .getWorkInfoByIdLiveData(request.id)
            .observe(this) { info ->
                if (info == null) return@observe
                when (info.state) {
                    WorkInfo.State.RUNNING -> {
                        val progress = info.progress.getInt(DriveUploadWorker.KEY_PROGRESS, 0)
                        statusView.text = "Upload ke Drive: $progress%"
                    }
                    WorkInfo.State.SUCCEEDED -> {
                        val uploadedName = info.outputData.getString("drive_file_name")
                        if (uploadedName.isNullOrBlank()) {
                            cloudButton.isEnabled = true
                            cloudButton.text = "KIRIM KE CLOUD AI"
                            statusView.text = "Upload selesai, tetapi nama file tidak terbaca"
                        } else {
                            statusView.text = "Upload selesai • menunggu hasil AI dari Colab..."
                            enqueueCloudOutputCheck(uploadedName)
                        }
                    }
                    WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> {
                        cloudButton.isEnabled = true
                        cloudButton.text = "COBA KIRIM ULANG KE CLOUD"
                        val reason = info.outputData.getString(DriveUploadWorker.KEY_ERROR)
                        statusView.text = "Upload gagal: ${reason ?: "periksa koneksi dan izin Drive"}"
                    }
                    else -> Unit
                }
            }
    }

    private fun enqueueCloudOutputCheck(originalName: String) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<DriveOutputWorker>()
            .setInputData(workDataOf(DriveOutputWorker.KEY_ORIGINAL_NAME to originalName))
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .addTag("video-enhancer-cloud-output")
            .build()

        WorkManager.getInstance(this).enqueue(request)
        cloudButton.isEnabled = false
        cloudButton.text = "MENUNGGU HASIL CLOUD AI..."
        WorkManager.getInstance(this)
            .getWorkInfoByIdLiveData(request.id)
            .observe(this) { info ->
                if (info == null) return@observe
                when (info.state) {
                    WorkInfo.State.ENQUEUED -> statusView.text =
                        "Menunggu hasil AI di Google Drive • pemeriksaan otomatis"
                    WorkInfo.State.RUNNING -> {
                        val phase = info.progress.getString(DriveOutputWorker.KEY_STATUS)
                            ?: "Memeriksa folder output..."
                        statusView.text = phase
                    }
                    WorkInfo.State.SUCCEEDED -> {
                        cloudButton.isEnabled = true
                        cloudButton.text = "KIRIM KE CLOUD AI"
                        statusView.text = "SELESAI • Video AI tersimpan di Movies/VideoEnhancer"
                    }
                    WorkInfo.State.FAILED -> {
                        cloudButton.isEnabled = true
                        cloudButton.text = "CEK HASIL CLOUD LAGI"
                        cloudButton.setOnClickListener {
                            enqueueCloudOutputCheck(originalName)
                        }
                        val reason = info.outputData.getString(DriveOutputWorker.KEY_ERROR)
                        statusView.text = "Pemeriksaan hasil berhenti: ${reason ?: "coba cek lagi"}"
                    }
                    WorkInfo.State.CANCELLED -> {
                        cloudButton.isEnabled = true
                        cloudButton.text = "KIRIM KE CLOUD AI"
                        statusView.text = "Pemeriksaan hasil dibatalkan"
                    }
                    else -> Unit
                }
            }
    }

    private fun updateExportAvailability() {
        if (!::exportButton.isInitialized || isExporting) return
        exportButton.isEnabled = selectedVideoUri != null && aiEngine != null && presetSelected
    }

    private fun startExport() {
        val inputUri = selectedVideoUri ?: return
        val engine = aiEngine ?: return
        if (!presetSelected || isExporting || isModelLoading) return

        isExporting = true
        exportButton.isEnabled = false
        exportButton.text = "SEDANG MEMPROSES VIDEO..."
        modelButton.isEnabled = false
        presetButton.isEnabled = false
        cancelButton.visibility = View.VISIBLE
        cancelButton.isEnabled = true
        aiProgressLabel.visibility = View.VISIBLE
        aiProgressLabel.text = "Menyiapkan decoder, AI GPU, dan encoder..."
        aiProgressBar.visibility = View.VISIBLE
        aiProgressBar.isIndeterminate = true
        statusView.text = "Ekspor AI dimulai • proses berjalan di latar belakang"

        aiExecutor.execute {
            var outputFile: File? = null
            var outputUri: Uri? = null
            var failure: Exception? = null
            val pipeline = MediaCodecVideoPipeline(this, engine)
            activePipeline = pipeline
            try {
                val completedFile = pipeline.export(inputUri) { progress ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            aiProgressBar.isIndeterminate = false
                            aiProgressBar.progress = progress.percent
                            aiProgressLabel.text = "Memproses ${progress.processedFrames} frame • ${progress.percent}%"
                            statusView.text = "AI sedang memperbaiki tekstur dan garis tepi..."
                        }
                    }
                }
                outputFile = completedFile
                outputUri = publishVideo(completedFile)
            } catch (error: Exception) {
                failure = error
            } finally {
                activePipeline = null
            }

            runOnUiThread {
                isExporting = false
                modelButton.isEnabled = true
                presetButton.isEnabled = true
                cancelButton.visibility = View.GONE
                cancelButton.isEnabled = true
                aiProgressBar.visibility = View.GONE
                if (failure == null && outputUri != null) {
                    lastExportUri = outputUri
                    exportButton.text = "BUKA HASIL VIDEO"
                    exportButton.isEnabled = true
                    exportButton.setOnClickListener { openExportedVideo() }
                    aiProgressLabel.text = "SELESAI • MP4 tersimpan di Movies/VideoEnhancer"
                    statusView.text = "Video berhasil diproses dengan VDSR"
                } else {
                    exportButton.text = "3 • COBA EXPORT LAGI"
                    exportButton.setOnClickListener { startExport() }
                    updateExportAvailability()
                    val message = failure?.message ?: "Gagal menyimpan MP4"
                    aiProgressLabel.text = if (message.contains("dibatalkan", true)) "EKSPOR DIBATALKAN" else "EKSPOR GAGAL"
                    statusView.text = message
                    outputFile?.delete()
                }
                aiProgressLabel.visibility = View.VISIBLE
            }
        }
    }

    private fun publishVideo(source: File): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "AI_Enhanced_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/VideoEnhancer")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val destination = contentResolver.insert(collection, values)
            ?: error("Tidak dapat membuat file di galeri")
        try {
            val stream = contentResolver.openOutputStream(destination, "w")
                ?: error("Tidak dapat membuka file hasil di galeri")
            stream.use { output ->
                FileInputStream(source).use { input -> input.copyTo(output) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val ready = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                contentResolver.update(destination, ready, null, null)
            }
            source.delete()
            return destination
        } catch (error: Exception) {
            contentResolver.delete(destination, null, null)
            throw error
        }
    }

    private fun openExportedVideo() {
        val uri = lastExportUri ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (_: Exception) {
            statusView.text = "Hasil sudah tersimpan di galeri"
        }
    }

    private fun matchWidthWrapHeight() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        startCloudStatusPolling()
    }

    override fun onPause() {
        stopCloudStatusPolling()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        activePipeline?.cancel()
        playerView.player = null
        player?.release()
        player = null
        aiEngine?.close()
        aiEngine = null
        aiExecutor.shutdown()
        cloudStatusExecutor.shutdownNow()
        super.onDestroy()
    }
}
