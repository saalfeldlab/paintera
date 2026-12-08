package org.janelia.saalfeldlab.bdv.fx.viewer.render

import javafx.scene.image.Image
import javafx.scene.image.PixelFormat
import net.imglib2.FinalInterval
import net.imglib2.FinalRealInterval
import net.imglib2.Interval
import net.imglib2.RealInterval
import org.janelia.saalfeldlab.paintera.util.IntervalHelpers.Companion.smallestContainingInterval
import org.janelia.saalfeldlab.util.intersect
import org.janelia.saalfeldlab.util.isEmpty

/**
 * DisplayImages are triple-buffered highest-screen-res writable images. They help separate the rendering
 * from the drawing of the actual image to the screen.
 *
 * The motivation is that previously, the double buffering in the render pipeline would provide the buffer to the
 * [PixelBufferWritableImage] as a zero-copy. This was fast but meant that if the renderer then tried to
 * re-render and the image hadn't fully drawn yet, the renderer would write into it again, and the resulting
 * buffer would be drawn with partial renders from multiple frames.
 * 
 * This adds another triple-buffer layer. when needed, an image is polled. if one is ready, it's provided, and
 * the buffers are rotated.
 * 
 * The [activeImage] is always able to be rendered, and may actively be rendered.
 * The [readyImage] is always available to be rendered next.
 * The [pendingImage] is always available to be written/rendered into.
 *
 */
class DisplayImages {
	
	/** don't modify under any circumstance, may be actively rendered */
	private var activeImage: PixelBufferWritableImage? = null
	/** next image ready to be rendered at any time */
	private var readyImage: PixelBufferWritableImage? = null
	/** volatile image data that can be modified (atomically) at any time */
	private var pendingImage: PixelBufferWritableImage? = null

	private var readyResult: RenderUnit.RenderResult? = null

	companion object {
		private infix fun Interval.fitsIn(image: Image): Boolean {
			return dimension(0).toInt() <= image.width.toInt() && dimension(1).toInt() <= image.height.toInt()
		}

		private fun newImageFromLargest(first: Interval, second: Image?): PixelBufferWritableImage {
			return PixelBufferWritableImage.newImage(
					first.dimension(0).toInt().coerceAtLeast(second?.width?.toInt() ?: 0),
					first.dimension(1).toInt().coerceAtLeast(second?.height?.toInt() ?: 0)
				)
		}
	}

	/**
	 * Provide an updated image to DisplayImages. This is safe to call asynchronously, at any time. It does not gaurantee the updated Image will
	 * be displayed immediately, or ever, if a a render unit never requests the image, or a new update replaces it before it is requested.
	 *
	 * @param newImg to update from
	 * @param screenInterval the screen interval the image is valid over
	 * @param renderTargetRealInterval the render target real interval that image should be placed at
	 */
	fun updateImage(newImg: PixelBufferWritableImage, screenInterval: Interval, renderTargetRealInterval: RealInterval) {

		val frameBounds = FinalInterval(newImg.width.toLong(), newImg.height.toLong())
		val patch = renderTargetRealInterval.smallestContainingInterval intersect frameBounds
		if (patch.isEmpty())
			return

		/* return pendingImage!! after resizing if necessary */
		val liveImage = ensurePendingImageSize(patch)

		liveImage.buffer.position(0)
		newImg.pixelReader.getPixels(
			patch.min(0).toInt(), patch.min(1).toInt(),
			patch.dimension(0).toInt(), patch.dimension(1).toInt(),
			PixelFormat.getIntArgbPreInstance(),
			liveImage.buffer,
			liveImage.width.toInt()
		)

		val patchRealInterval = FinalRealInterval(
			DoubleArray(patch.numDimensions()) { renderTargetRealInterval.realMin(it) - patch.min(it) },
			DoubleArray(patch.numDimensions()) { renderTargetRealInterval.realMax(it) - patch.min(it) }
		)
		updateReadyImage(screenInterval, patchRealInterval)
	}

	@Synchronized
	private fun updateReadyImage(
		screenInterval: Interval,
		renderTargetRealInterval: RealInterval,
	) {
		synchronized(this) {
			val previousReady = readyImage
			readyImage = pendingImage
			pendingImage = previousReady
			readyResult = RenderUnit.RenderResult(readyImage!!, screenInterval, renderTargetRealInterval)
		}
	}

	@Synchronized
	private fun ensurePendingImageSize(patch: Interval): PixelBufferWritableImage {
		val validSized = pendingImage?.takeIf { patch fitsIn it } ?: newImageFromLargest(patch, pendingImage)
		pendingImage = validSized
		return validSized
	}

	/**
	 * If a result is ready, return it and rotate the buffers. if none is ready, return null.
	 *
	 * @return the render result if available, otherwise null
	 */
	@Synchronized
	fun popReadyImage():RenderUnit.RenderResult? {

		val result = readyResult ?: return null
		readyResult = null
		val previousActive = activeImage
		activeImage = readyImage
		readyImage = previousActive
		(result.image as PixelBufferWritableImage).setPixelsDirty()
		return result
	}
}
