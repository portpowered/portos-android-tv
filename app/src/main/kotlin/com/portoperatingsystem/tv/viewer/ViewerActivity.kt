package com.portoperatingsystem.tv.viewer

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import com.portoperatingsystem.tv.PortOsApplication
import com.portoperatingsystem.tv.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

/**
 * The full-screen live view of an `rtc-viewer` session: the remote video drawn by a [SurfaceViewRenderer] on the
 * engine's EGL context, the title over it for [TITLE_MILLIS] when the view has one, and the screen kept awake. Media
 * lives only while the screen is started: Back and Home end the view (`STOPPED_BY_USER`), and the screen closes
 * itself when the view ends for any other reason.
 */
internal class ViewerActivity : ComponentActivity() {
    private val graph get() = (application as PortOsApplication).graph
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var renderer: SurfaceViewRenderer
    private lateinit var title: TextView
    private var shown: Pair<String?, String?>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val viewer = graph.viewer
        renderer = SurfaceViewRenderer(this).apply {
            init(graph.viewerEngine.egl.eglBaseContext, null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            setEnableHardwareScaler(true)
        }
        title = titleView()
        setContentView(
            FrameLayout(this).apply {
                addView(renderer)
                addView(title, titleLayout())
            }
        )
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    viewer.userLeft()
                    finish()
                }
            }
        )
        scope.launch { viewer.status.collect(::show) }
    }

    override fun onStart() {
        super.onStart()
        graph.viewerEngine.sink.target = renderer
    }

    override fun onStop() {
        graph.viewerEngine.sink.target = null
        // Home (or anything else covering the screen) ends the view; a screen that is closing already did.
        if (!isFinishing) graph.viewer.userLeft()
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        main.removeCallbacksAndMessages(null)
        renderer.release()
        super.onDestroy()
    }

    private fun show(status: ViewerStatus) {
        if (status.state == ViewerState.IDLE) {
            finish()
            return
        }
        val view = status.viewId to status.title
        if (view == shown) return
        shown = view
        main.removeCallbacksAndMessages(null)
        val text = status.title
        title.visibility = if (text == null) TextView.GONE else TextView.VISIBLE
        if (text != null) {
            title.text = text
            main.postDelayed({ title.visibility = TextView.GONE }, TITLE_MILLIS)
        }
    }

    private fun titleView() = TextView(this).apply {
        visibility = TextView.GONE
        setTextColor(getColor(R.color.text))
        setBackgroundColor(getColor(R.color.overlay_dim))
        setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.viewer_title_text_size))
        val padding = resources.getDimensionPixelSize(R.dimen.viewer_title_padding)
        setPadding(padding, padding, padding, padding)
    }

    private fun titleLayout() = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.WRAP_CONTENT,
        FrameLayout.LayoutParams.WRAP_CONTENT,
        Gravity.BOTTOM or Gravity.START
    ).apply {
        val margin = resources.getDimensionPixelSize(R.dimen.viewer_title_margin)
        setMargins(margin, margin, margin, margin)
    }

    companion object {
        private const val TITLE_MILLIS = 3_000L

        /** The intent that brings the viewer to the foreground from the background. */
        fun intent(context: Context): Intent = Intent(context, ViewerActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
