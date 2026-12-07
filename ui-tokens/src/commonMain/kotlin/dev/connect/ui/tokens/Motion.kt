package dev.connect.ui.tokens

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable

/**
 * motion-theory.md — the three springs, used everywhere. Springs have no duration and retarget from their current
 * position and velocity, which is what makes every animation interruptible. **Never introduce a fourth without a
 * reason written down** (`checkMotion` fails the build if anyone does).
 */
object Motion {
    // Default. Most state changes. Settles crisply with no visible bounce.
    val standard: SpringSpec<Float> = spring(dampingRatio = 0.85f, stiffness = 380f)

    // Larger surfaces: Island expansion, panels. Slightly softer.
    val emphasis: SpringSpec<Float> = spring(dampingRatio = 0.80f, stiffness = 250f)

    // Direct manipulation: cursor crossing, drag release. Fast, no overshoot.
    val snappy: SpringSpec<Float> = spring(dampingRatio = 1.0f, stiffness = 700f)

    /** The OS asked for reduced motion: a 100 ms cross-fade instead of movement. The only tween in the codebase. */
    val reducedMotion: FiniteAnimationSpec<Float> = tween(durationMillis = 100)

    /**
     * Progress is the one thing that is NOT springy (visual-language-and-tokens.md: ProgressPill "linear, never
     * springy"): a bar that overshoots claims bytes that have not arrived. [ProgressPill] interpolates linearly over
     * this window by hand, frame by frame — no animation spec involved.
     */
    const val PROGRESS_LINEAR_MILLIS = 250

    /** The same three springs for any animated type (Dp, Color, Offset…) — copies, not new parameterisations. */
    fun <T> standardOf(): SpringSpec<T> = SpringSpec(standard.dampingRatio, standard.stiffness)
    fun <T> emphasisOf(): SpringSpec<T> = SpringSpec(emphasis.dampingRatio, emphasis.stiffness)
    fun <T> snappyOf(): SpringSpec<T> = SpringSpec(snappy.dampingRatio, snappy.stiffness)
}

enum class MotionRole { STANDARD, EMPHASIS, SNAPPY }

/** The spec to use right now: the role's spring, or the reduced-motion fade when the OS asks for it. */
@Composable
fun motionSpec(role: MotionRole = MotionRole.STANDARD): FiniteAnimationSpec<Float> =
    if (LocalReducedMotion.current) Motion.reducedMotion else when (role) {
        MotionRole.STANDARD -> Motion.standard
        MotionRole.EMPHASIS -> Motion.emphasis
        MotionRole.SNAPPY -> Motion.snappy
    }

@Composable
fun <T> motionSpecOf(role: MotionRole = MotionRole.STANDARD): FiniteAnimationSpec<T> =
    if (LocalReducedMotion.current) Motion.reducedOf() else when (role) {
        MotionRole.STANDARD -> Motion.standardOf()
        MotionRole.EMPHASIS -> Motion.emphasisOf()
        MotionRole.SNAPPY -> Motion.snappyOf()
    }

/**
 * Reduced motion for non-alpha values: no movement at all — position/size jump while the content cross-fades with
 * [Motion.reducedMotion]. "Fall back to a 100 ms cross-fade" means nothing travels.
 */
fun <T> Motion.reducedOf(): FiniteAnimationSpec<T> = snap()
