package org.janelia.saalfeldlab.paintera.control.navigation

import net.imglib2.realtransform.AffineTransform3D
import org.janelia.saalfeldlab.util.fx.Axis
import org.janelia.saalfeldlab.paintera.FxToolkit
import org.janelia.saalfeldlab.paintera.state.GlobalTransformManager
import org.janelia.saalfeldlab.paintera.state.ViewerPanelNavigation
import org.janelia.saalfeldlab.paintera.state.ViewerSpaceNavigationState
import org.janelia.saalfeldlab.fx.ObservablePosition
import org.janelia.saalfeldlab.util.TransformInterpolators
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Test
import kotlin.time.Duration

@FxToolkit
class NavigationControllerTest {

	private val x = 37.0
	private val y = -12.0

	private val viewerSpaceToViewerPanelTransform = AffineTransform3D().apply {
		val displayTransform = AffineTransform3D().apply {
			set(
				1.5, 0.0, 0.0, 10.0,
				0.0, 1.5, 0.0, 20.0,
				0.0, 0.0, 1.5, 0.0
			)
		}
		val axisPermutation = AffineTransform3D().apply {
			set(
				1.0, 0.0, 0.0, 0.0,
				0.0, 0.0, -1.0, 0.0,
				0.0, 1.0, 0.0, 0.0
			)
		}
		set(displayTransform)
		concatenate(axisPermutation)
	}

	private fun initialGlobalToViewerSpaceTransform() = AffineTransform3D().apply {
		rotate(2, Math.toRadians(30.0))
		rotate(0, Math.toRadians(-20.0))
		scale(0.7)
		translate(5.0, -3.0, 11.0)
	}

	private fun globalToViewerPanelTransform(globalToViewerSpaceTransform: AffineTransform3D) =
		viewerSpaceToViewerPanelTransform.copy().concatenate(globalToViewerSpaceTransform)

	private fun assertSameTransform(expected: AffineTransform3D, actual: AffineTransform3D) =
		assertArrayEquals(expected.rowPackedCopy, actual.rowPackedCopy, 1e-9)

	private fun newPanel(): ViewerPanelNavigation {
		val manager = GlobalTransformManager(initialGlobalToViewerSpaceTransform())
		return ViewerPanelNavigation(
			ViewerSpaceNavigationState(manager),
			{ viewerSpaceToViewerPanelTransform.copy() },
			ObservablePosition(x, y)
		)
	}

	/* reference implementation of rotating about an axis */
	private fun referenceRotate(axis: Axis, radians: Double): AffineTransform3D {
		val globalToViewerSpaceTransform = initialGlobalToViewerSpaceTransform()
		val globalToViewerPanelTransform = globalToViewerPanelTransform(globalToViewerSpaceTransform)

		val rotatedViewerTransform = globalToViewerPanelTransform.copy()
		rotatedViewerTransform.translate(-x, -y, 0.0)
		rotatedViewerTransform.rotate(axis.ordinal, radians)
		rotatedViewerTransform.translate(x, y, 0.0)

		return globalToViewerPanelTransform.copy()
			.concatenate(globalToViewerSpaceTransform.inverse())
			.inverse()
			.concatenate(rotatedViewerTransform)
	}

	/* reference implementation of a drag rotation */
	private fun referenceDragRotate(rotationX: Double, rotationY: Double, startX: Double, startY: Double): AffineTransform3D {
		val globalToViewerSpaceTransform = initialGlobalToViewerSpaceTransform()
		val globalToViewerPanelTransform = globalToViewerPanelTransform(globalToViewerSpaceTransform)

		val rotatedViewerTransform = globalToViewerPanelTransform.copy()
			.concatenate(globalToViewerSpaceTransform.inverse())
			.concatenate(globalToViewerSpaceTransform)
		rotatedViewerTransform.translate(-startX, -startY, 0.0)
		rotatedViewerTransform.rotate(0, rotationX)
		rotatedViewerTransform.rotate(1, rotationY)
		rotatedViewerTransform.rotate(2, 0.0)
		rotatedViewerTransform.translate(startX, startY, 0.0)

		return globalToViewerPanelTransform.copy()
			.concatenate(globalToViewerSpaceTransform.inverse())
			.inverse()
			.concatenate(rotatedViewerTransform)
	}

	/* reference implementation of zooming about a point */
	private fun referenceZoom(scaleFactor: Double): AffineTransform3D {
		val global = initialGlobalToViewerSpaceTransform()
		val concatenated = globalToViewerPanelTransform(global)

		val location = doubleArrayOf(x, y, 0.0)
		concatenated.applyInverse(location, location)
		global.apply(location, location)
		for (d in 0..2)
			global.set(global.get(d, 3) - location[d], d, 3)
		global.scale(scaleFactor)
		for (d in 0..2)
			global.set(global.get(d, 3) + location[d], d, 3)
		return global
	}

	/* reference implementation of translating in viewer pixels */
	private fun referenceTranslate(dX: Double, dY: Double, dZ: Double): AffineTransform3D {
		val global = initialGlobalToViewerSpaceTransform()
		val globalToViewer = globalToViewerPanelTransform(global)
		val delta = doubleArrayOf(dX, dY, dZ)

		globalToViewer.concatenate(global.inverse())
		globalToViewer.setTranslation(0.0, 0.0, 0.0)
		globalToViewer.applyInverse(delta, delta)
		global.translate(*delta)
		return global
	}

	@Test
	fun `rotate about each axis matches the reference implementation`() {
		for (axis in listOf(Axis.X, Axis.Y, Axis.Z)) {
			for (degrees in listOf(1.0, -1.0, 15.0)) {
				val radians = Math.toRadians(degrees)
				val panel = newPanel()
				NavigationAnimator().animate(
					navigation = panel,
					transformInterpolation = TransformInterpolators.rotate(axis, radians, x, y),
					durationPerCycle = Duration.ZERO,
				)
				assertSameTransform(referenceRotate(axis, radians), panel.state.globalToViewerSpaceTransform)
			}
		}
	}

	@Test
	fun `drag rotation matches the reference implementation`() {
		val startX = 10.0
		val startY = 25.0
		val rotationX = Math.toRadians(0.4)
		val rotationY = Math.toRadians(-0.9)

		val panel = newPanel()
		val rotation = TransformInterpolators.rotateXY(rotationX, rotationY, startX, startY)
		NavigationAnimator().animate(
			navigation = panel,
			transformInterpolation = panel.getAsAbsoluteInterpolator(rotation, panel.state.globalToViewerSpaceTransform),
			durationPerCycle = Duration.ZERO,
		)

		assertSameTransform(referenceDragRotate(rotationX, rotationY, startX, startY), panel.state.globalToViewerSpaceTransform)
	}

	@Test
	fun `zoom matches the reference implementation`() {
		for (scaleFactor in listOf(0.9, 1.1, 1.3)) {
			val panel = newPanel()
			NavigationAnimator().animate(
				navigation = panel,
				transformInterpolation = TransformInterpolators.zoom(scaleFactor, x, y),
				durationPerCycle = Duration.ZERO,
			)
			assertSameTransform(referenceZoom(scaleFactor), panel.state.globalToViewerSpaceTransform)
		}
	}

	@Test
	fun `translate matches the reference implementation`() {
		for ((dX, dY, dZ) in listOf(Triple(3.0, -4.0, 0.0), Triple(0.0, 0.0, 1.0), Triple(-2.5, 6.0, -1.0))) {
			val panel = newPanel()
			NavigationAnimator().animate(
				navigation = panel,
				transformInterpolation = TransformInterpolators.translate(dX, dY, dZ),
				durationPerCycle = Duration.ZERO,
			)
			assertSameTransform(referenceTranslate(dX, dY, dZ), panel.state.globalToViewerSpaceTransform)
		}
	}
}
