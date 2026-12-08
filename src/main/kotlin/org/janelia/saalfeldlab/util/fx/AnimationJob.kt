package org.janelia.saalfeldlab.util.fx

import javafx.animation.Animation
import javafx.animation.Animation.Status.STOPPED
import javafx.util.Duration.ZERO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import org.janelia.saalfeldlab.fx.util.InvokeOnJavaFXApplicationThread

class AnimationJob(
	animation: Animation
) : AnimationDeferred<Unit>(animation, CompletableDeferred(), { })


/**
 * [Deferred] behavior for [Animation]. Some subtleties:
 *
 * - [Animation] can be replayed, and can't distinguish between unstarted and finished.
 * this class tries to handle that gracefully, but some situations are likely ambiguous.
 *
 * - If the deferred is completed and the result is `null`, the deferred is canceled.
 *
 * @param T of the deferred result
 * @property animation to wrap as [Deferred]
 * @property deferred delegate
 * @param result to provide on completion
 */
open class AnimationDeferred<T : Any> protected constructor(
	val animation: Animation,
	private val deferred: CompletableDeferred<T>,
	result: () -> T?
) : Deferred<T> by deferred {

	constructor(animation: Animation, result: () -> T?) : this(animation, CompletableDeferred(), result)


	init {

		fun animationStopped() {
			result()?.let { deferred.complete(it) } ?: deferred.cancel()
		}

		val completedOnStopped = animation.statusProperty().subscribe { _, status ->
			if (status == STOPPED)
				animationStopped()
		}

		deferred.invokeOnCompletion { cause ->
			InvokeOnJavaFXApplicationThread {
				completedOnStopped.unsubscribe()
				if (cause is CancellationException)
					animation.stop()
			}
		}

		with(animation) {
			if (status == STOPPED && totalDuration.greaterThan(ZERO) && currentTime.greaterThanOrEqualTo(totalDuration))
				animationStopped()
		}
	}

	override fun start(): Boolean {
		if (!isActive)
			return false
		animation.play()
		return true
	}

	fun stop() = animation.stop()
}

fun Animation.asJob() = AnimationJob(this)

fun <T : Any> Animation.asDeferred(result: () -> T?) = AnimationDeferred(this, result)

