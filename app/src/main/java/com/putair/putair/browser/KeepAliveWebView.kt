package com.putair.putair.browser

import android.app.Activity
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.webkit.WebView

/**
 * Lightweight Chromium [WebView] subclass decoupled from any stopped `Activity` `ViewRootImpl`
 * via [MutableContextWrapper] (`applicationContext` baseline) so Chromium's renderer, JS event
 * loop, and WebWorkers (e.g., Proton Drive, `spacebyte.in`) continue running at full speed
 * after `wm_on_stop_called`, Home-screen minimization, app switching, or screen-off / lock.
 *
 * - Always constructed with a [MutableContextWrapper] anchored to `applicationContext`.
 * - Explicitly sets `setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)`
 *   (`waivedWhenNotVisible = false`) on every instance (foreground and parked) so Android 17
 *   never downgrades the child renderer binding to `W` (waived) and OOM-kills it when
 *   `MainActivity` becomes invisible.
 * - Call [attachActivityContext] in `MainActivity.onResume()` so `<input type="file">` pickers
 *   and window dialogs have a live Activity context, and [detachToApplicationContext] in
 *   `MainActivity.onStop()` without detaching or pausing the WebView while uploads run.
 * - When [keepAliveActive] is `true`, overrides [onScreenStateChanged],
 *   [onWindowVisibilityChanged], [onWindowFocusChanged], and [onVisibilityChanged] to report
 *   an active, visible, screen-on state. Resets screen/visibility/focus propagation immediately
 *   when idle so Android Doze sleeps normally.
 */
class KeepAliveWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.webViewStyle
) : WebView(
    context as? MutableContextWrapper ?: MutableContextWrapper(context.applicationContext),
    attrs,
    defStyleAttr
) {

    private val mutableContext: MutableContextWrapper =
        this.context as MutableContextWrapper

    @Volatile
    private var _keepAliveActive: Boolean = false

    @Volatile
    private var lastRealScreenState: Int = View.SCREEN_STATE_ON

    @Volatile
    private var lastRealWindowFocus: Boolean = true

    @Volatile
    private var importantPriorityApplied: Boolean = false

    var keepAliveActive: Boolean
        get() = _keepAliveActive
        set(value) {
            val previous = _keepAliveActive
            _keepAliveActive = value
            applyImportantRendererPriority()
            if (value) {
                if (!previous) {
                    runCatching {
                        super.onScreenStateChanged(View.SCREEN_STATE_ON)
                        super.onWindowVisibilityChanged(View.VISIBLE)
                        super.onWindowFocusChanged(true)
                        onResume()
                        resumeTimers()
                    }
                }
            } else if (previous) {
                // Immediately restore real OS visibility, focus, and screen state when idle
                // while keeping waivedWhenNotVisible = false to prevent background OOM kills.
                runCatching {
                    if (lastRealScreenState != View.SCREEN_STATE_ON) {
                        super.onScreenStateChanged(lastRealScreenState)
                    }
                    val realWindowVis = windowVisibility
                    if (realWindowVis != View.VISIBLE) {
                        super.onWindowVisibilityChanged(realWindowVis)
                    }
                    if (!lastRealWindowFocus) {
                        super.onWindowFocusChanged(false)
                    }
                }
            }
        }

    init {
        applyImportantRendererPriority()
    }

    /**
     * Binds the live resumed [Activity] as `baseContext` so file-chooser dialogs and
     * WebView popups work normally while the Activity is interactive.
     */
    fun attachActivityContext(activity: Activity) {
        if (!activity.isFinishing && !activity.isDestroyed && mutableContext.baseContext !== activity) {
            mutableContext.baseContext = activity
        }
    }

    /**
     * Swaps `baseContext` back to `applicationContext` on `MainActivity.onStop()` (or when
     * parking a WebView) so the WebView is completely decoupled from a stopped `Activity`
     * `ViewRootImpl` without detaching or pausing active JS/WebWorker chunk uploads.
     */
    fun detachToApplicationContext(appContext: Context) {
        val target = appContext.applicationContext
        if (mutableContext.baseContext !== target) {
            mutableContext.baseContext = target
        }
    }

    override fun onScreenStateChanged(screenState: Int) {
        lastRealScreenState = screenState
        if (screenState == View.SCREEN_STATE_OFF && keepAliveActive) {
            super.onScreenStateChanged(View.SCREEN_STATE_ON)
        } else {
            super.onScreenStateChanged(screenState)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (visibility != View.VISIBLE && keepAliveActive) {
            super.onWindowVisibilityChanged(View.VISIBLE)
        } else {
            super.onWindowVisibilityChanged(visibility)
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        lastRealWindowFocus = hasWindowFocus
        if (!hasWindowFocus && keepAliveActive) {
            super.onWindowFocusChanged(true)
        } else {
            super.onWindowFocusChanged(hasWindowFocus)
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        if (visibility != View.VISIBLE && keepAliveActive) {
            super.onVisibilityChanged(changedView, View.VISIBLE)
        } else {
            super.onVisibilityChanged(changedView, visibility)
        }
    }

    /**
     * Re-asserts important renderer priority (`waivedWhenNotVisible = false`), screen-on /
     * visible / focused state, active JS timers, and triggers `window.__putairScreenPulse()` so
     * Chromium's event loop and WebWorkers keep pumping chunks continuously even after
     * `wm_on_stop_called` or lock.
     */
    fun pulseKeepAlive() {
        if (!keepAliveActive) {
            keepAliveActive = true
        } else {
            applyImportantRendererPriority()
        }
        runCatching {
            if (visibility != View.VISIBLE) {
                visibility = View.VISIBLE
            }
            super.onScreenStateChanged(View.SCREEN_STATE_ON)
            super.onWindowVisibilityChanged(View.VISIBLE)
            super.onWindowFocusChanged(true)
            onResume()
            resumeTimers()
            evaluateJavascript("window.__putairScreenPulse && window.__putairScreenPulse()", null)
        }
    }

    fun applyImportantRendererPriority() {
        if (importantPriorityApplied) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                importantPriorityApplied = true
            }
        } else {
            importantPriorityApplied = true
        }
    }
}
