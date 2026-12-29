// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.ui

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import org.lineageos.pccastreceiver.R
import org.lineageos.pccastreceiver.dlna.PlayerView

/**
 * The window of what a phone app plays here (DLNA): the video with its aspect ratio kept, the photo,
 * or the title of the music. The phone controls it; Space pauses or resumes, Escape or Back closes it,
 * and closing it stops playback.
 */
class PlayerActivity : Activity() {
    private lateinit var root: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var imageView: ImageView
    private lateinit var titleView: TextView
    private lateinit var progress: ProgressBar
    private val onChanged: () -> Unit = { render() }

    private val keyActions: Map<Int, () -> Unit> =
        mapOf(
            KeyEvent.KEYCODE_SPACE to { PlayerView.togglePause() },
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to { PlayerView.togglePause() },
            KeyEvent.KEYCODE_ESCAPE to { finish() },
        )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildViews()
        setContentView(root)
        PlayerView.addListener(onChanged)
        render()
    }

    override fun onDestroy() {
        PlayerView.removeListener(onChanged)
        PlayerView.attachSurface(null)
        if (isFinishing) PlayerView.stop()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val action = keyActions[keyCode] ?: return super.onKeyDown(keyCode, event)
        action()
        return true
    }

    private fun buildViews() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(
            object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) = PlayerView.attachSurface(holder)

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

                override fun surfaceDestroyed(holder: SurfaceHolder) = PlayerView.attachSurface(null)
            }
        )
        imageView = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        titleView =
            TextView(this).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                gravity = Gravity.CENTER
                val padding = (24 * resources.displayMetrics.density).toInt()
                setPadding(padding, padding, padding, padding)
            }
        progress = ProgressBar(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        root.addView(imageView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(titleView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(progress, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitVideo() }
    }

    private fun render() {
        val frame = PlayerView.read()
        if (frame.isEmpty) {
            finish()
            return
        }
        title = frame.title ?: getString(R.string.player_title)
        surfaceView.visibility = visibleWhen(frame.isVideo)
        imageView.visibility = visibleWhen(frame.bitmap != null)
        imageView.setImageBitmap(frame.bitmap)
        titleView.visibility = visibleWhen(frame.isAudio)
        titleView.text = frame.title ?: getString(R.string.dlna_audio_untitled)
        progress.visibility = visibleWhen(frame.isLoading)
        keepScreenOn(frame.isPlaying && !frame.isAudio)
        fitVideo()
    }

    /** The video keeps its aspect ratio, centered in the window. */
    private fun fitVideo() {
        val frame = PlayerView.read()
        val width = root.width
        val height = root.height
        if (frame.videoWidth <= 0 || frame.videoHeight <= 0 || width <= 0 || height <= 0) return
        val scale = minOf(width.toFloat() / frame.videoWidth, height.toFloat() / frame.videoHeight)
        val fitWidth = (frame.videoWidth * scale).toInt()
        val fitHeight = (frame.videoHeight * scale).toInt()
        val params = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (params.width == fitWidth && params.height == fitHeight) return
        surfaceView.layoutParams = FrameLayout.LayoutParams(fitWidth, fitHeight, Gravity.CENTER)
    }

    private fun keepScreenOn(isOn: Boolean) {
        if (isOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            return
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun visibleWhen(isVisible: Boolean): Int = if (isVisible) View.VISIBLE else View.GONE
}
