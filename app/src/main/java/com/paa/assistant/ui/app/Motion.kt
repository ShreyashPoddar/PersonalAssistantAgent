package com.paa.assistant.ui.app

import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.navigation.NavBackStackEntry

/**
 * Motion rules (docs/UI_DESIGN.md §4): quick springs, nothing over ~250 ms, always interruptible.
 * Press = a small squeeze; release = a slight overshoot back.
 */
object Motion {
    /** Snappy spring for presses, toggles and indicators. */
    fun <T> snappy() = spring<T>(dampingRatio = 0.62f, stiffness = 1100f)
    /** Settled spring for things entering. */
    fun <T> settle() = spring<T>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow * 2)
    val slideSpec = spring<IntOffset>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 900f)

    // page transitions: sub-pages slide in a little from the right; tabs just cross-fade
    val pageIn: AnimatedContentTransitionScope<NavBackStackEntry>.() -> EnterTransition = {
        fadeIn(tween(180)) + slideInHorizontally(slideSpec) { it / 10 }
    }
    val pageOut: AnimatedContentTransitionScope<NavBackStackEntry>.() -> ExitTransition = { fadeOut(tween(120)) }
    val pagePopIn: AnimatedContentTransitionScope<NavBackStackEntry>.() -> EnterTransition = { fadeIn(tween(180)) }
    val pagePopOut: AnimatedContentTransitionScope<NavBackStackEntry>.() -> ExitTransition = {
        fadeOut(tween(120)) + slideOutHorizontally(slideSpec) { it / 10 }
    }
    val tabIn: AnimatedContentTransitionScope<NavBackStackEntry>.() -> EnterTransition = { fadeIn(tween(160)) + scaleIn(tween(160), initialScale = 0.985f) }
    val tabOut: AnimatedContentTransitionScope<NavBackStackEntry>.() -> ExitTransition = { fadeOut(tween(100)) }
}

/** Squeeze while pressed (scale [to]), spring back with a little overshoot. */
@Composable
fun Modifier.pressSqueeze(source: InteractionSource, to: Float = 0.96f): Modifier {
    val pressed by source.collectIsPressedAsState()
    val s by animateFloatAsState(if (pressed) to else 1f, Motion.snappy(), label = "press")
    return this.graphicsLayer { scaleX = s; scaleY = s }
}

/** Light haptic tick for taps and toggles; a firmer one for confirmations. */
@Composable
fun rememberHaptics(): Haptics {
    val view = LocalView.current
    return Haptics { strong ->
        val c = when {
            strong && Build.VERSION.SDK_INT >= 30 -> HapticFeedbackConstants.CONFIRM
            strong -> HapticFeedbackConstants.CONTEXT_CLICK
            else -> HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(c)
    }
}

fun interface Haptics { fun tick(strong: Boolean) }
