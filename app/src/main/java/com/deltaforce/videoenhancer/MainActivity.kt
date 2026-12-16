package com.deltaforce.videoenhancer

import android.net.Uri
import android.os.Bundle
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
import java.util.concurrent.Executors
import kotlin.math.roundToInt

@UnstableApi
class MainActivity : ComponentActivity() {
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var previewContainer: FrameLayout
    private lateinit var statusView: TextView
    private lateinit var modelButton: Button
    private lateinit var playPauseButton: Button
    private lateinit var aiProgressBar: ProgressBar
    private lateinit var aiProgressLabel: TextView

    private var selectedVideoUri: Uri? = null
    private var previewAspectRatio = 16f / 9f
    private var aiEngine: CpgaNetEngine? = null
    private var isModelLoading = false
    private val aiExecutor = Executors.newSingleThreadExecutor()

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
            playVideo(uri)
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
            text = "MODEL AI • LOW-LIGHT ENHANCEMENT"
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
            text = "CPGA-Net • LiteRT FP16 • inferensi lokal di perangkat"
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
        statusView.text = if (aiEngine == null) {
            "Video siap • uji kesiapan model AI"
        } else {
            "Video siap • model AI GPU sudah dimuat"
        }
    }

    private fun loadAndTestAiModel() {
        if (aiEngine != null) {
            statusView.text = "Model CPGA-Net sudah aktif • GPU"
            return
        }
        if (isModelLoading) return

        isModelLoading = true
        modelButton.isEnabled = false
        modelButton.text = "MENYIAPKAN AI..."
        aiProgressLabel.visibility = View.VISIBLE
        aiProgressBar.visibility = View.VISIBLE
        aiProgressLabel.text = "1/2 • Memuat model dan menyiapkan runtime GPU"
        statusView.text = "Menyiapkan CPGA-Net LiteRT..."

        aiExecutor.execute {
            var loadedEngine: CpgaNetEngine? = null
            try {
                loadedEngine = CpgaNetEngine.create(this)
                runOnUiThread {
                    aiProgressLabel.text = "2/2 • Menjalankan inferensi uji pada GPU"
                    statusView.text = "Model termuat • sedang menguji inferensi GPU..."
                }
                // Warm-up inference verifies model loading, tensor layout and GPU execution.
                val testInput = FloatArray(CpgaNetEngine.INPUT_FLOAT_COUNT) { 0.12f }
                val testOutput = loadedEngine.enhance(testInput)
                check(testOutput.size == CpgaNetEngine.INPUT_FLOAT_COUNT)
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
                    statusView.text =
                        "CPGA-Net aktif • inferensi GPU berhasil • pemrosesan video belum tersedia"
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

    private fun matchWidthWrapHeight() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        playerView.player = null
        player?.release()
        player = null
        aiEngine?.close()
        aiEngine = null
        aiExecutor.shutdown()
        super.onDestroy()
    }
}
