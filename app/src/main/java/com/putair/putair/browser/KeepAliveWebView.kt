package com.putair.putair.browser

import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.webkit.WebView

/**
 * Lightweight Chromium [WebView] subclass that prevents Chromium's renderer, JS event
 * loop, and WebWorkers (e.g., encrypted chunk uploaders on Proton Drive or spacebyte.in)
 * from freezing when the user presses Home, switches apps, or turns off/locks the screen
 * during an active upload.
 *
 * When [keepAliveActive] is `true`, all four lifecycle/visibility hooks:
 * - [onScreenStateChanged]
 * - [onWindowVisibilityChanged]
 * - [onWindowFocusChanged]
 * - [onVisibilityChanged]
 * report an active, visible, screen-on state to Chromium and pin renderer priority to
 * [WebView.RENDERER_PRIORITY_IMPORTANT]. The instant all uploads finish or are cancelled,
 * [keepAliveActive] resets to `false` and real screen/window/focus states plus normal
 * renderer priority are restored immediately so the device sleeps normally when idle.
 */
class KeepAliveWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.webViewStyle
) : WebView(context, attrs, defStyleAttr) {

    @Volatile
    private var _keepAliveActive: Boolean = false

    @Volatile
    private var lastRealScreenState: Int = View.SCREEN_STATE_ON

    @Volatile
    private var lastRealWindowFocus: Boolean = true

    var keepAliveActive: Boolean
        get() = _keepAliveActive
        set(value) {
            val previous = _keepAliveActive
            _keepAliveActive = value
            if (value) {
                applyRendererPriority(important = true)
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
                // Immediately restore real OS visibility, focus, screen state, and normal priority
                // when idle so Android power management and Doze sleep normally.
                applyRendererPriority(important = false)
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
        applyRendererPriority(important = false)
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
     * Re-asserts important renderer priority, screen-on / visible / focused state, active
     * JS timers, and triggers `window.__putairScreenPulse()` so Chromium's event loop and
     * WebWorkers keep pumping chunks continuously while locked or backgrounded.
     */
    fun pulseKeepAlive() {
        if (!keepAliveActive) {
            keepAliveActive = true
        } else {
            applyRendererPriority(important = true)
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

    private fun applyRendererPriority(important: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                if (important) {
                    setRendererPriorityPolicy(RENDERER_PRIORITY_IMPORTANT, false)
                } else {
                    setRendererPriorityPolicy(RENDERER_PRIORITY_BOUND, true)
                }
            }
        }
    }
}
