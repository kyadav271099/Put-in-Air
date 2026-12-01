package com.putair.putair

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.ui.unit.IntSize
import java.util.Locale

object MotionSpecs {
    val EmphasizedEasing = CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)
    const val NAV_DURATION_MS = 260

    val navEnterTransition: EnterTransition =
        fadeIn(tween(NAV_DURATION_MS, easing = EmphasizedEasing)) +
            slideInHorizontally(tween(NAV_DURATION_MS, easing = EmphasizedEasing)) { it / 18 }

    val navExitTransition: ExitTransition =
        fadeOut(tween(NAV_DURATION_MS / 2, easing = EmphasizedEasing)) +
            slideOutHorizontally(tween(NAV_DURATION_MS, easing = EmphasizedEasing)) { -it / 24 }

    val progressBarSpring = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow
    )

    val expandableLogSpring = spring<IntSize>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow
    )

    fun statusPillTransform(): ContentTransform =
        (fadeIn(tween(200, easing = EmphasizedEasing)) + scaleIn(initialScale = 0.94f)) togetherWith
            fadeOut(tween(140, easing = EmphasizedEasing))
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / 1024.0)
}

fun formatSpeed(bps: Long): String {
    if (bps <= 0L) return "0 B/s"
    if (bps < 1024L) return "$bps B/s"
    val kbps = bps / 1024.0
    if (kbps < 1024.0) return String.format(Locale.US, "%.1f KB/s", kbps)
    return String.format(Locale.US, "%.2f MB/s", kbps / 1024.0)
}

fun formatEta(seconds: Long): String {
    if (seconds <= 0L) return "—"
    val mins = seconds / 60
    val secs = seconds % 60
    return if (mins >= 60) "${mins / 60}h ${mins % 60}m"
    else if (mins > 0) "${mins}m ${secs}s"
    else "${secs}s"
}
