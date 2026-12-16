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
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Brightness
import androidx.media3.effect.Contrast
import androidx.media3.effect.HslAdjustment
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

@UnstableApi
class MainActivity : ComponentActivity() {
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var statusView: TextView
    private lateinit var enhanceButton: Button

    private var selectedVideoUri: Uri? = null
    private var isAutoEnhanceEnabled = false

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
            isAutoEnhanceEnabled = false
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
            text = "PENINGKATAN OTOMATIS"
            textSize = 13f
            setTextColor(0xFF75D69C.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(description, matchWidthWrapHeight())

        enhanceButton = Button(this).apply {
            text = "AI AUTO ENHANCE"
            isEnabled = false
            setOnClickListener { toggleAutoEnhance() }
        }
        root.addView(
            enhanceButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        )

        val note = TextView(this).apply {
            text = "Satu ketukan untuk menerapkan peningkatan visual otomatis."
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
        enhanceButton.isEnabled = true
        enhanceButton.text = "AI AUTO ENHANCE"
        statusView.text = "Video siap • pilih Auto Enhance"
    }

    private fun toggleAutoEnhance() {
        val currentPlayer = player ?: return
        if (currentPlayer.currentMediaItem == null) return

        isAutoEnhanceEnabled = !isAutoEnhanceEnabled
        try {
            currentPlayer.setVideoEffects(
                if (isAutoEnhanceEnabled) createAutomaticGpuEffects() else emptyList()
            )
            enhanceButton.text = if (isAutoEnhanceEnabled) {
                "MATIKAN ENHANCEMENT"
            } else {
                "AI AUTO ENHANCE"
            }
            statusView.text = if (isAutoEnhanceEnabled) {
                "Preview peningkatan GPU aktif"
            } else {
                "Preview asli ditampilkan"
            }
        } catch (error: RuntimeException) {
            isAutoEnhanceEnabled = false
            currentPlayer.setVideoEffects(emptyList())
            enhanceButton.text = "AI AUTO ENHANCE"
            statusView.text = "Efek GPU gagal diterapkan: ${error.message ?: "error"}"
        }
    }

    /*
     * Automatic GPU baseline preset.
     * This is a fixed, non-interactive enhancement profile, not yet an
     * AI inference model. The mobile AI model will be integrated in the
     * next processing stage after the video export pipeline is ready.
     */
    private fun createAutomaticGpuEffects(): List<Effect> = listOf(
        Brightness(0.035f),
        Contrast(0.12f),
        HslAdjustment.Builder()
            .adjustSaturation(7f)
            .build()
    )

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
        super.onDestroy()
    }
}
