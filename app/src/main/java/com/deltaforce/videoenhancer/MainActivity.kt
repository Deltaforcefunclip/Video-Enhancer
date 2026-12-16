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
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

class MainActivity : ComponentActivity() {
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var statusView: TextView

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
                // Some document providers do not grant persistable permissions.
            }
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
            setPadding(20, 28, 20, 20)
            gravity = Gravity.CENTER_HORIZONTAL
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
            textSize = 14f
            setTextColor(0xFFB8C0CC.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 16)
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
        val playerParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        ).apply {
            topMargin = 18
            bottomMargin = 18
        }
        root.addView(playerView, playerParams)

        val processButton = Button(this).apply {
            text = "TINGKATKAN KUALITAS"
            isEnabled = false
            contentDescription = "Fitur pemrosesan GPU sedang disiapkan"
        }
        root.addView(processButton, matchWidthWrapHeight())

        setContentView(root)
    }

    private fun matchWidthWrapHeight() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun initializePlayer() {
        player = ExoPlayer.Builder(this).build().also {
            playerView.player = it
        }
    }

    private fun playVideo(uri: Uri) {
        val currentPlayer = player ?: return
        currentPlayer.setMediaItem(MediaItem.fromUri(uri))
        currentPlayer.prepare()
        currentPlayer.playWhenReady = false
        statusView.text = "Video siap diproses"
    }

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
