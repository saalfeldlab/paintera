package org.janelia.saalfeldlab.util

import net.imglib2.realtransform.AffineTransform3D
import org.janelia.saalfeldlab.util.fx.Axis
import org.janelia.saalfeldlab.util.fx.Transforms
import kotlin.math.pow

object TransformInterpolators {

	fun rotate(axis: Axis, radians: Double, x: Double, y: Double) = RelativeTransformInterpolator {
		Transforms.rotation(axis, radians * it, x, y)
	}

	fun rotateXY(radiansAroundX: Double, radiansAroundY: Double, x: Double, y: Double) = RelativeTransformInterpolator.preConcatenate(
		rotate(Axis.X, radiansAroundX, x, y),
		rotate(Axis.Y, radiansAroundY, x, y)
	)

	fun translate(dX: Double, dY: Double, dZ: Double = 0.0) = RelativeTransformInterpolator {
		Transforms.translation(dX * it, dY * it, dZ * it)
	}

	fun zoom(scaleFactor: Double, x: Double, y: Double) = RelativeTransformInterpolator {
		Transforms.zoom(scaleFactor.pow(it), x, y)
	}
}


sealed interface TransformInterpolator {

	fun getAt(progress: Double): AffineTransform3D
	fun start() = getAt(0.0)
	fun end() = getAt(1.0)
}


fun interface RelativeTransformInterpolator : TransformInterpolator {

	override fun getAt(progress: Double): AffineTransform3D

	companion object {
		fun preConcatenate(vararg interpolators: RelativeTransformInterpolator): RelativeTransformInterpolator =
			RelativeTransformInterpolator { progress ->
				interpolators.fold(AffineTransform3D()) { transform, interpolator ->
					transform.preConcatenate(interpolator.getAt(progress))
				}
			}
	}
}


fun interface AbsoluteTransformInterpolator : TransformInterpolator {

	override fun getAt(progress: Double): AffineTransform3D

	companion object {
		fun between(start: AffineTransform3D, end: AffineTransform3D): AbsoluteTransformInterpolator {
			val similarityInterpolator = SimilarityTransformInterpolator(start.copy(), end.copy())
			return AbsoluteTransformInterpolator { progress -> similarityInterpolator[progress] }
		}
	}
}
