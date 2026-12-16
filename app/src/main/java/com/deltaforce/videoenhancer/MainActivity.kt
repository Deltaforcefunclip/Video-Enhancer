package com.deltaforce.videoenhancer

import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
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

    private var brightness = 0
    private var contrast = 0
    private var saturation = 0
    private var selectedVideoUri: Uri? = null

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
                // The provider may grant only temporary access.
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
            setPadding(16, 20, 16, 14)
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
            setPadding(0, 8, 0, 8)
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
                topMargin = 10
                bottomMargin = 8
            }
        )

        val controlsTitle = TextView(this).apply {
            text = "PENINGKATAN GPU • PREVIEW LANGSUNG"
            textSize = 12f
            setTextColor(0xFF75D69C.toInt())
            gravity = Gravity.CENTER_VERTICAL
            setPadding(2, 4, 2, 2)
        }
        root.addView(controlsTitle, matchWidthWrapHeight())

        addAdjustmentControl(root, "Pencahayaan", brightness) {
            brightness = it
            applyEffectsIfReady()
        }
        addAdjustmentControl(root, "Kontras", contrast) {
            contrast = it
            applyEffectsIfReady()
        }
        addAdjustmentControl(root, "Saturasi", saturation) {
            saturation = it
            applyEffectsIfReady()
        }

        val resetButton = Button(this).apply {
            text = "RESET PENYESUAIAN"
            setOnClickListener { resetAdjustments() }
        }
        root.addView(
            resetButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 2 }
        )

        setContentView(root)
    }

    private fun addAdjustmentControl(
        parent: LinearLayout,
        label: String,
        initial: Int,
        onChanged: (Int) -> Unit
    ) {
        val min = -30
        val max = 30
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val valueView = TextView(this).apply {
            text = "$label  ${formatValue(initial)}"
            textSize = 12f
            setTextColor(0xFFE7EAF0.toInt())
            minWidth = dp(112)
        }
        row.addView(valueView)

        val seekBar = SeekBar(this).apply {
            this.max = max - min
            progress = initial - min
            contentDescription = label
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                private var pendingValue = initial

                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    pendingValue = progress + min
                    valueView.text = "$label  ${formatValue(pendingValue)}"
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    onChanged(pendingValue)
                }
            })
        }
        row.addView(seekBar, LinearLayout.LayoutParams(0, dp(34), 1f))
        parent.addView(row, matchWidthWrapHeight())
    }

    private fun formatValue(value: Int): String =
        if (value > 0) "+$value" else value.toString()

    private fun resetAdjustments() {
        brightness = 0
        contrast = 0
        saturation = 0
        playerView.player = null
        buildScreen()
        playerView.player = player
        selectedVideoUri?.let {
            statusView.text = "Video siap • penyesuaian direset"
            applyEffectsIfReady()
        }
    }

    private fun initializePlayer() {
        player = ExoPlayer.Builder(this).build().also { exoPlayer ->
            playerView.player = exoPlayer
            // Configure the GL effect pipeline before the first media item is prepared.
            exoPlayer.setVideoEffects(emptyList())
        }
    }

    private fun playVideo(uri: Uri) {
        val currentPlayer = player ?: return
        currentPlayer.pause()
        currentPlayer.setVideoEffects(createGpuEffects())
        currentPlayer.setMediaItem(MediaItem.fromUri(uri))
        currentPlayer.prepare()
        currentPlayer.playWhenReady = false
        statusView.text = "Video siap • efek GPU aktif"
    }

    private fun createGpuEffects(): List<Effect> {
        val effects = ArrayList<Effect>(3)

        if (brightness != 0) {
            effects += Brightness(brightness / 100f)
        }
        if (contrast != 0) {
            effects += Contrast(contrast / 100f)
        }
        if (saturation != 0) {
            effects += HslAdjustment.Builder()
                .adjustSaturation(saturation.toFloat())
                .build()
        }
        return effects
    }

    private fun applyEffectsIfReady() {
        val currentPlayer = player ?: return
        if (currentPlayer.currentMediaItem == null) return

        try {
            currentPlayer.setVideoEffects(createGpuEffects())
            statusView.text = if (
                brightness == 0 && contrast == 0 && saturation == 0
            ) {
                "Video siap • efek GPU netral"
            } else {
                "Preview GPU diperbarui"
            }
        } catch (error: RuntimeException) {
            statusView.text = "Gagal memperbarui efek: ${error.message ?: "GPU"}"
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
        super.onDestroy()
    }
}
