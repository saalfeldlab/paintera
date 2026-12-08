package org.janelia.saalfeldlab.paintera.control.navigation

import javafx.animation.Animation
import javafx.animation.Animation.INDEFINITE
import javafx.animation.Interpolator
import javafx.animation.Interpolator.LINEAR
import javafx.animation.Transition
import kotlinx.coroutines.Deferred
import net.imglib2.realtransform.AffineTransform3D
import org.janelia.saalfeldlab.paintera.state.ViewerSpaceNavigation
import org.janelia.saalfeldlab.util.AbsoluteTransformInterpolator
import org.janelia.saalfeldlab.util.fx.AnimationDeferred
import org.janelia.saalfeldlab.util.RelativeTransformInterpolator
import org.janelia.saalfeldlab.util.TransformInterpolator
import org.janelia.saalfeldlab.util.fx.asDeferred
import kotlin.time.Duration
import kotlin.time.DurationUnit


/** number of cycles for an immediate transition */
private const val IMMEDIATE_CYCLE_COUNT = 1

/** duration of a single cycle of an indefinite relative transform */
private val RELATIVE_INDEFINITE_CYCLE = javafx.util.Duration.seconds(1.0)

/** more is likely not perceivable */
private const val MAX_ANIMATION_FRAMERATE = 240.0

/** Smallest cycle that will ensure the animation is triggered on the next pulse.
 * Used for "Immediate" transitions */
private val SMALLEST_CYCLE = javafx.util.Duration.millis(1.0 / 6.0)

private fun Duration.toJavaFxDuration(): javafx.util.Duration {
	return javafx.util.Duration.millis(toDouble(DurationUnit.MILLISECONDS))
}

class NavigationAnimator {

	fun cancelAnimation() = activeAnimation?.cancel()

	/**
	 * Animate a navigation with the given ViewerSpaceNavigation
	 *
	 * @param navigation
	 * @param transformInterpolation the transform interpolation interpolate from one transform to another
	 * @param durationPerCycle the duration per cycle how long a cycle takes to animate
	 * @param cycleCount number of cycle to repeat the animation. -1 ([Animation.INDEFINITE]) for repeated animation. otherwise, <= 0 is a no-op
	 * @param animationInterpolation the interpolation function for the animation progress. default to EASE_BOTH
	 * @return a [Deferred] that resolves to [AffineTransform3D]
	 */
	fun animate(
		navigation: ViewerSpaceNavigation,
		transformInterpolation: TransformInterpolator,
		durationPerCycle: Duration = Duration.ZERO,
		cycleCount: Int = 1,
		animationInterpolation: Interpolator = Interpolator.EASE_BOTH,
		autoStart: Boolean = true
	): Deferred<AffineTransform3D> {

		require(durationPerCycle.isFinite())
		require(cycleCount >= INDEFINITE)

		activeAnimation?.cancel()

		val javafxDuration = durationPerCycle.toJavaFxDuration()

		/* this is just to reduce boilerplate, the defaults are just the most frequently used, not any particular meaningful combination */
		fun getTransition(
			interpolator: Interpolator = LINEAR,
			count: Int = INDEFINITE,
			duration: javafx.util.Duration = javafxDuration
		) = ViewerSpaceTransition(navigation, transformInterpolation, interpolator, duration, count)

		val transition = when {

			cycleCount == INDEFINITE && transformInterpolation is RelativeTransformInterpolator ->
				getTransition(duration = RELATIVE_INDEFINITE_CYCLE)

			cycleCount == INDEFINITE ->
				getTransition(interpolator = animationInterpolation)

			durationPerCycle == Duration.ZERO ->
				getTransition(count = IMMEDIATE_CYCLE_COUNT)

			else ->
				getTransition(animationInterpolation, cycleCount, javafxDuration)
		}

		return transition.asDeferred().also {
			activeAnimation = it
			if (autoStart) {
				it.start()
			}
		}
	}

	/**
	 * Transition animation over a [TransformInterpolator] applied to a given [ViewerSpaceNavigation].
	 *
	 * Some differences over a typical Javafx [Transition].
	 * 1. if the duration is smaller than [SMALLEST_CYCLE], `interpolate(1.0)` will be called immediately on `play()`
	 * 2. exposed to kotlin via `asDeferred` which returns the last applied transform when the transition is finished
	 */
	class ViewerSpaceTransition(
		val navigation: ViewerSpaceNavigation,
		val transformInterpolator: TransformInterpolator,
		animationInterpolator: Interpolator,
		duration: javafx.util.Duration,
		count: Int = 1,
		targetFramerate: Double = MAX_ANIMATION_FRAMERATE
	) : Transition(targetFramerate) {

		private var previousFraction = 0.0

		private val immediate = duration.lessThan(SMALLEST_CYCLE)

		private var immediateApplied = false

		init {
			cycleDuration = if (immediate) SMALLEST_CYCLE else duration
			cycleCount = count
			interpolator = animationInterpolator
		}

		override fun play() {
			if (immediate) {
				immediateApplied = false
				interpolate(1.0)
				immediateApplied = true
			}
			super.play()
		}

		private var latestTransform: AffineTransform3D? = null

		override fun interpolate(frac: Double) {

			if (immediate && immediateApplied)
				return

			val transform = when (transformInterpolator) {
				is AbsoluteTransformInterpolator -> transformInterpolator.getAt(frac)

				is RelativeTransformInterpolator -> {
					val elapsedCycles = (frac - previousFraction).let { if (it < 0.0) it + 1.0 else it }
					val frameInterpolator = RelativeTransformInterpolator { transformInterpolator.getAt(elapsedCycles) }
					navigation.getAsAbsoluteInterpolator(frameInterpolator).end()
				}
			}
			previousFraction = frac
			navigation.state.globalToViewerSpaceTransform = transform
			latestTransform = transform
		}

		private val deferred = asDeferred { latestTransform?.copy() }

		fun asDeferred(): AnimationDeferred<AffineTransform3D> = deferred
	}

	private companion object {
		/** Currently a global; not sure I lke it, but it's useful since this is a "ViewerSpaceTransition" global, and we only support one of those at a time currently. */
		var activeAnimation: AnimationDeferred<AffineTransform3D>? = null


	}
}
