package org.janelia.saalfeldlab.paintera.state

import bdv.viewer.TransformListener
import javafx.util.Subscription
import net.imglib2.realtransform.AffineTransform3D
import org.janelia.saalfeldlab.fx.ObservablePosition
import org.janelia.saalfeldlab.fx.ortho.OrthogonalViews.ViewerAndTransforms
import org.janelia.saalfeldlab.util.AbsoluteTransformInterpolator
import org.janelia.saalfeldlab.util.RelativeTransformInterpolator
import org.janelia.saalfeldlab.util.TransformInterpolator
import org.janelia.saalfeldlab.util.fx.Transforms.conjugateBy
import org.janelia.saalfeldlab.util.fx.Transforms.scales

interface ViewerSpaceNavigationState {

	var globalToViewerSpaceTransform: AffineTransform3D

	fun subscribe(onChange: (AffineTransform3D) -> Unit): Subscription

	companion object {

		operator fun invoke(manager: GlobalTransformManager): ViewerSpaceNavigationState = FromGlobalTransformManager(manager)

	}

	private class FromGlobalTransformManager(private val manager: GlobalTransformManager) : ViewerSpaceNavigationState {

		override fun subscribe(onChange: (AffineTransform3D) -> Unit): Subscription {
			var initialized = false
			val listener = TransformListener<AffineTransform3D> { if (initialized) onChange(it) }
			manager.addListener(listener)
			initialized = true
			return Subscription { manager.removeListener(listener) }
		}

		override var globalToViewerSpaceTransform: AffineTransform3D
			get() = manager.transform
			set(value) = manager.setTransform(value)
	}
}


/**
 * Navigation from a specific [org.janelia.saalfeldlab.bdv.fx.viewer.ViewerPanelFX] perspective.
 *
 * The `ViewerSpaceTransform` is the shared transform from global to viewer space.
 * However, the ViewerSpaceTransform then has an additional transformation per panel, which mostly
 * just adds a 90 degree rotation but in theory could be an arbitrary transform.
 *
 * Since the events that trigger navigation are relative to the interactions with a given
 * ViewerPanelFx, It's intuitive to define navigation operations in that context. This
 * class helps bridge the gap between the intuitive ViewerPanel event driven navigation,
 * and the underlying shared viewer space changes, and ultimately the global transform changes.
 *
 * @property state navigation state to navigate in viewer space
 * @property viewerSpaceToViewerPanelTransform the viewer space to viewer panel transform
 * @property targetPanelPosition the target position to navigate to in the panels space i.e. (0,0) top-left and panel (w,h) bottom right.
 */
class ViewerPanelNavigation(
	state: ViewerSpaceNavigationState,
	private val viewerSpaceToViewerPanelTransform: () -> AffineTransform3D,
	val targetPanelPosition: ObservablePosition
) : ViewerSpaceNavigation(state) {

	override fun viewerSpaceToNavigationSpace() = viewerSpaceToViewerPanelTransform()

	/**
	 * Interpolates from the current transform to the same transform without rotation, anchored on ([x], [y])
	 */
	fun removeRotation(x: Double = targetPanelPosition.x, y: Double = targetPanelPosition.y): AbsoluteTransformInterpolator {

		val globalToViewerSpaceTransform = state.globalToViewerSpaceTransform
		val pivotInViewerSpace = doubleArrayOf(x, y, 0.0)
		viewerSpaceToViewerPanelTransform().applyInverse(pivotInViewerSpace, pivotInViewerSpace)
		val pivotInGlobal = pivotInViewerSpace.copyOf()
		globalToViewerSpaceTransform.applyInverse(pivotInGlobal, pivotInGlobal)

		val scales = globalToViewerSpaceTransform.scales()
		val globalToViewerUnrotated = AffineTransform3D()
		for (i in 0..2) {
			globalToViewerUnrotated.set(scales[i], i, i)

			val translation = pivotInViewerSpace[i] - pivotInGlobal[i] * scales[i]
			globalToViewerUnrotated.set(translation, i, 3)
		}
		return AbsoluteTransformInterpolator.between(globalToViewerSpaceTransform, globalToViewerUnrotated)
	}
}

open class ViewerSpaceNavigation(val state: ViewerSpaceNavigationState) {

	constructor(manager: GlobalTransformManager) : this(ViewerSpaceNavigationState(manager))

	protected open fun viewerSpaceToNavigationSpace() = AffineTransform3D()

	/**
	 * Returns an [AbsoluteTransformInterpolator] for the given [interpolator]. If [interpolator] is already absolute, return it.
	 * If the [interpolator] is relative, it will be converted to absolute, starting at [from].
	 *
	 * @param interpolator to get as absolute
	 * @param from starting transform
	 */
	fun getAsAbsoluteInterpolator(interpolator: TransformInterpolator, from: AffineTransform3D = state.globalToViewerSpaceTransform) = when (interpolator) {
		is RelativeTransformInterpolator -> relativeToAbsolute(interpolator, from )
		is AbsoluteTransformInterpolator -> interpolator
	}

	private fun relativeToAbsolute(relative: RelativeTransformInterpolator, init: AffineTransform3D = state.globalToViewerSpaceTransform): AbsoluteTransformInterpolator {
		val start = init.copy()
		val viewerSpaceToNavigationSpace = viewerSpaceToNavigationSpace()
		return AbsoluteTransformInterpolator { progress ->
			val viewerSpaceTransform = viewerSpaceToNavigationSpace.copy().conjugateBy(relative.getAt(progress))
			start.copy().preConcatenate(viewerSpaceTransform)
		}
	}
}


fun ViewerAndTransforms.viewerSpaceToViewerPanelTransform(): AffineTransform3D {
	val viewerSpaceToViewerPanelTransform = displayTransform.transformCopy
	viewerSpaceToViewerPanelTransform.concatenate(viewerSpaceToViewerTransform.transformCopy)
	return viewerSpaceToViewerPanelTransform
}
