// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import org.lineageos.pccastreceiver.R
import org.lineageos.pccastreceiver.miracast.MirrorSession
import org.lineageos.pccastreceiver.miracast.MirrorSessions

/**
 * The mirrored screen in a resizable window, the picture kept at its own shape with black bars. The surface
 * goes to the session while the window is shown (a minimized window has none, and the session waits for
 * the next key frame when it comes back). Closing the window ends the mirroring; Escape closes it.
 */
class MirrorActivity : Activity(), MirrorSession.View, SurfaceHolder.Callback {
    private lateinit var container: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var status: TextView
    private var session: MirrorSession? = null
    private var videoWidth = 0
    private var videoHeight = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val current = MirrorSessions.current?.takeUnless { it.isEnded }
        if (current == null) {
            finish()
            return
        }
        session = current
        title = current.peerName
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildViews(current)
        current.view = this
        current.videoSize?.let { (width, height) -> onVideoSize(width, height) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (MirrorSessions.current !== session) recreate()
    }

    override fun onDestroy() {
        session?.let {
            if (it.view === this) it.view = null
            if (isFinishing && !it.isEnded) it.stop()
        }
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode != KeyEvent.KEYCODE_ESCAPE) return super.onKeyDown(keyCode, event)
        finish()
        return true
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        session?.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        session?.detachSurface()
    }

    override fun onVideoSize(width: Int, height: Int) {
        runOnUiThread {
            videoWidth = width
            videoHeight = height
            status.visibility = View.GONE
            fitVideo()
        }
    }

    override fun onEnded() {
        runOnUiThread { finish() }
    }

    private fun buildViews(current: MirrorSession) {
        container = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surfaceView = SurfaceView(this)
        container.addView(surfaceView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        status =
            TextView(this).apply {
                setTextColor(Color.WHITE)
                textSize = STATUS_TEXT_SP
                text = getString(R.string.mirror_connecting, current.peerName)
            }
        container.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        setContentView(container)
        surfaceView.holder.addCallback(this)
        container.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitVideo() }
    }

    /** The largest size with the picture's shape that fits the window. */
    private fun fitVideo() {
        if (videoWidth <= 0 || videoHeight <= 0 || container.width <= 0 || container.height <= 0) return
        val scale = minOf(container.width.toFloat() / videoWidth, container.height.toFloat() / videoHeight)
        val width = (videoWidth * scale).toInt()
        val height = (videoHeight * scale).toInt()
        val params = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (params.width == width && params.height == height) return
        params.width = width
        params.height = height
        surfaceView.post { surfaceView.layoutParams = params }
    }

    private companion object {
        const val STATUS_TEXT_SP = 18f
    }
}
