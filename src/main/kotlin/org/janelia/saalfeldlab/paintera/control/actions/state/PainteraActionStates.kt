package org.janelia.saalfeldlab.paintera.control.actions.state

import javafx.event.Event
import net.imglib2.RealPoint
import net.imglib2.Volatile
import net.imglib2.realtransform.AffineTransform3D
import net.imglib2.type.numeric.IntegerType
import net.imglib2.type.numeric.RealType
import org.janelia.saalfeldlab.fx.actions.Action
import org.janelia.saalfeldlab.fx.actions.VerifiablePropertyActionState
import org.janelia.saalfeldlab.paintera.control.navigation.NavigationAnimator
import org.janelia.saalfeldlab.paintera.state.ViewerPanelNavigation
import org.janelia.saalfeldlab.paintera.state.ViewerSpaceNavigationState
import org.janelia.saalfeldlab.paintera.state.viewerSpaceToViewerPanelTransform
import org.janelia.saalfeldlab.util.TransformInterpolators
import kotlin.time.Duration.Companion.milliseconds
import org.janelia.saalfeldlab.paintera.paintera
import org.janelia.saalfeldlab.paintera.state.SourceState
import org.janelia.saalfeldlab.paintera.state.label.ConnectomicsLabelState


/**
 * Error to indicate that a class implementing an interface intentionally doesn't implement a property or method.
 * This is useful when wanted to use a delegate to provide a base implementation of an interface, but want to avoid
 * running into multiple inheritance issues.
 */
class PartialDelegationError() : Error("Property or Method should be override, but was not")

/**
 * Base Paintera Action State to provide verifiable state to Paintera Actions.
 *
 * @property invalidIfDisabled
 *
 * @param delegates whose actionState can be combined with this actionState for validation
 */
open class PainteraActionState(vararg delegates : Any, var invalidIfDisabled : Boolean = true) : VerifiablePropertyActionState(*delegates) {

	override fun <E : Event> verifyState(action: Action<E>) {
		super.verifyState(action)

		if (this@PainteraActionState.invalidIfDisabled)
			action.verify("Paintera is not disabled") { !paintera.baseView.isDisabledProperty.get() }
	}
}


/**
 * ActionState that ensures valid Viewer and SourceState prior to triggering an action
 *
 * @param S the type of SourceState
 *
 * @param viewerActionState implementation of ViewerActionState
 * @param sourceStateActionState implementation of SourceActionState
 * @param additionalDelegates additional delegates to add if desired.
 */
open class ViewerAndSourceActionState<S : SourceState<*,*>>(
	viewerActionState : ViewerActionState = ViewerActionState.MostRecentFocus(),
	sourceStateActionState : SourceStateActionState<S> = SourceStateActionState.FromActiveSource(),
	vararg additionalDelegates : Any
) :
	PainteraActionState(viewerActionState, sourceStateActionState, *additionalDelegates),
	ViewerActionState by viewerActionState,
	SourceStateActionState<S> by sourceStateActionState

/**
 * ActionState useful for validating common state needed for paint operations.
 * Currently wraps a PaintContextActionState, but may combine later.
 *
 * @param S the paintable label state type
 * @param D data type of the label state
 * @param T volatile data type of the label state
 *
 * @param paintContextActionState paint context state, by default [FromCurrentMode]
 * @param additionalDelegates
 */
open class PaintableSourceActionState<S : ConnectomicsLabelState<D, T>, D, T>(
	paintContextActionState: PaintContextActionState<S, D, T> = PaintContextActionState.FromCurrentMode(),
	vararg additionalDelegates : Any
) :
	PainteraActionState(paintContextActionState, *additionalDelegates),
	PaintContextActionState<S, D, T> by paintContextActionState
where D : IntegerType<D>, T : RealType<T>, T : Volatile<D>

/**
 * Viewer and paintable source action state
 *
 * @param S the paintable label state
 * @param D the data type of the label state
 * @param T the volatile data type of the label state
 *
 * @param viewerActionState viewer action state, by default [MostRecentFocus]
 * @param paintContextActionState paint context state, by default [FromCurrentMode]
 * @param additionalDelegates
 */
open class ViewerAndPaintableSourceActionState<S : ConnectomicsLabelState<D, T>, D, T>(
	viewerActionState : ViewerActionState = ViewerActionState.MostRecentFocus(),
	paintContextActionState: PaintContextActionState<S, D, T> = PaintContextActionState.FromCurrentMode(),
	vararg additionalDelegates : Any
) :
	PaintableSourceActionState<S, D, T>(paintContextActionState, viewerActionState, *additionalDelegates),
	ViewerActionState by viewerActionState
where D : IntegerType<D>, T : RealType<T>, T : Volatile<D>

/**
 * ActionState for verifying state used for navigation a source state
 *
 * @param S the source state to navigate
 *
 * @param viewerActionState viewer action state, by default [MostRecentFocus]
 * @param sourceState source state action state, by default [FromActiveSource]
 * @param additionalDelegates
 */
open class NavigationActionState<S : SourceState<*, *>>(
	viewerActionState : ViewerActionState = ViewerActionState.MostRecentFocus(),
	sourceState : SourceStateActionState<S> = SourceStateActionState.FromActiveSource(),
	vararg additionalDelegates : Any
) : ViewerAndSourceActionState<S>(viewerActionState, sourceState, *additionalDelegates) {

	fun translateToCoordinate( x: Double? = null, y: Double? = null, z: Double? = null) {
		val source = sourceState.dataSource
		val sourceToGlobalTransform = AffineTransform3D().also { source.getSourceTransform(viewer.state.timepoint, 0, it) }
		val currentSourceCoordinate = RealPoint(3).also {
			viewer.displayToSourceCoordinates(viewer.width / 2.0, viewer.height / 2.0, sourceToGlobalTransform, it)
		}

		val sourceDeltaX = x?.let { it - currentSourceCoordinate.getDoublePosition(0) } ?: 0.0
		val sourceDeltaY = y?.let { it - currentSourceCoordinate.getDoublePosition(1) } ?: 0.0
		val sourceDeltaZ = z?.let { it - currentSourceCoordinate.getDoublePosition(2) } ?: 0.0

		val viewerCenterInSource = RealPoint(3)
		viewer.displayToSourceCoordinates(viewer.width / 2.0, viewer.height / 2.0, sourceToGlobalTransform, viewerCenterInSource)

		val newViewerCenter = RealPoint(3)
		viewer.sourceToDisplayCoordinates(
			viewerCenterInSource.getDoublePosition(0) + sourceDeltaX,
			viewerCenterInSource.getDoublePosition(1) + sourceDeltaY,
			viewerCenterInSource.getDoublePosition(2) + sourceDeltaZ,
			sourceToGlobalTransform,
			newViewerCenter
		)

		val deltaX = viewer.width / 2.0 - newViewerCenter.getDoublePosition(0)
		val deltaY = viewer.height / 2.0 - newViewerCenter.getDoublePosition(1)
		val deltaZ = 0 - newViewerCenter.getDoublePosition(2)

		val navigation = ViewerPanelNavigation(
			ViewerSpaceNavigationState(paintera.baseView.manager()),
			{ viewerAndTransforms.viewerSpaceToViewerPanelTransform() },
			viewer.createMousePositionOrCenterBinding()
		)
		NavigationAnimator().animate(navigation, TransformInterpolators.translate(deltaX, deltaY, deltaZ), 300.milliseconds)
	}
}