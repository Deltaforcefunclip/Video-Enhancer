package com.deltaforce.videoenhancer

import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.util.concurrent.Executors

@UnstableApi
class MainActivity : ComponentActivity() {
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var statusView: TextView
    private lateinit var modelButton: Button

    private var selectedVideoUri: Uri? = null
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
        val root = LinearLayout(this).apply {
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
        root.addView(title, matchWidthWrapHeight())

        statusView = TextView(this).apply {
            text = "Pilih video untuk mulai"
            textSize = 13f
            setTextColor(0xFFB8C0CC.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(statusView, matchWidthWrapHeight())

        val chooseButton = Button(this).apply {
            text = "PILIH VIDEO"
            setOnClickListener { videoPicker.launch(arrayOf("video/*")) }
        }
        root.addView(chooseButton, matchWidthWrapHeight())

        playerView = PlayerView(this).apply {
            useController = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
        }
        root.addView(
            playerView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
        )

        val description = TextView(this).apply {
            text = "MODEL AI • LOW-LIGHT ENHANCEMENT"
            textSize = 13f
            setTextColor(0xFF75D69C.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(description, matchWidthWrapHeight())

        modelButton = Button(this).apply {
            text = "UJI MODEL AI GPU"
            isEnabled = false
            setOnClickListener { loadAndTestAiModel() }
        }
        root.addView(
            modelButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        )

        val note = TextView(this).apply {
            text = "CPGA-Net • LiteRT FP16 • inferensi lokal di perangkat"
            textSize = 11f
            setTextColor(0xFF8993A2.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, 0)
        }
        root.addView(note, matchWidthWrapHeight())

        setContentView(root)
    }

    private fun initializePlayer() {
        player = ExoPlayer.Builder(this).build().also { exoPlayer ->
            playerView.player = exoPlayer
            exoPlayer.setVideoEffects(emptyList())
        }
    }

    private fun playVideo(uri: Uri) {
        val currentPlayer = player ?: return
        currentPlayer.pause()
        currentPlayer.setVideoEffects(emptyList())
        currentPlayer.setMediaItem(MediaItem.fromUri(uri))
        currentPlayer.prepare()
        currentPlayer.playWhenReady = false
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
        modelButton.text = "MEMUAT MODEL AI..."

        aiExecutor.execute {
            var loadedEngine: CpgaNetEngine? = null
            try {
                loadedEngine = CpgaNetEngine.create(this)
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
                    statusView.text =
                        "Inferensi CPGA-Net berhasil • GPU aktif • video belum diproses"
                }
            } catch (error: Exception) {
                loadedEngine?.close()
                runOnUiThread {
                    isModelLoading = false
                    modelButton.isEnabled = true
                    modelButton.text = "COBA MUAT MODEL LAGI"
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
