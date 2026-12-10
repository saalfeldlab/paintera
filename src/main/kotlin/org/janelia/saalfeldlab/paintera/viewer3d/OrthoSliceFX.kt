package org.janelia.saalfeldlab.paintera.viewer3d

import com.sun.javafx.image.PixelUtils
import javafx.beans.property.BooleanProperty
import javafx.beans.property.DoubleProperty
import javafx.beans.property.SimpleBooleanProperty
import javafx.beans.property.SimpleDoubleProperty
import javafx.beans.property.SimpleObjectProperty
import javafx.geometry.Rectangle2D
import javafx.scene.image.PixelFormat
import javafx.scene.transform.Affine
import javafx.util.Subscription
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.javafx.JavaFx
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import net.imglib2.FinalInterval
import net.imglib2.Interval
import net.imglib2.RealPoint
import net.imglib2.realtransform.AffineTransform3D
import net.imglib2.type.numeric.ARGBType
import net.imglib2.util.Util
import net.imglib2.view.Views
import org.janelia.saalfeldlab.bdv.fx.viewer.ViewerPanelFX
import org.janelia.saalfeldlab.bdv.fx.viewer.render.PixelBufferWritableImage
import org.janelia.saalfeldlab.bdv.fx.viewer.render.RenderUnit
import org.janelia.saalfeldlab.fx.ObservableWithListenersList
import org.janelia.saalfeldlab.paintera.util.IntervalHelpers.Companion.scale
import org.janelia.saalfeldlab.paintera.util.IntervalHelpers.Companion.smallestContainingInterval
import org.janelia.saalfeldlab.util.intersect
import org.janelia.saalfeldlab.util.isEmpty
import org.janelia.saalfeldlab.util.union
import org.janelia.saalfeldlab.util.contains
import org.janelia.saalfeldlab.util.fx.Transforms.toTransformFX
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

class OrthoSliceFX(private val viewer: ViewerPanelFX) : ObservableWithListenersList() {

	private class Texture(val bounds: Interval) {
		private val width = bounds.dimension(0).toInt()
		private val height = bounds.dimension(1).toInt()
		val originalImage = PixelBufferWritableImage.newImage(width, height)
		val selfIlluminationMapImage = PixelBufferWritableImage.newImage(width, height)
		val diffuseMapImage = PixelBufferWritableImage.newImage(width, height)
	}

	val worldTransform = AffineTransform3D()
	private val worldTransformFX = Affine()
	private val orthoslicesMesh = SimpleObjectProperty<OrthoSliceMeshFX>()
	private val dirtySignal = Channel<Unit>(Channel.CONFLATED)
	private val textureUpdateScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

	@OptIn(ExperimentalCoroutinesApi::class)
	private val shadingDispatcher = Dispatchers.Default.limitedParallelism(2)

	private var renderSubscription: Subscription? = null

	@Volatile
	private var texture: Texture? = null
	private var textureScale = 1.0
	private var textureScaleIndex = -1
	private val updateInterval = AtomicReference<Interval?>(null)

	var dimensions: LongArray = longArrayOf(0, 0)
		private set

	val isVisibleProperty: BooleanProperty = SimpleBooleanProperty(false)
	private val opacity: DoubleProperty = SimpleDoubleProperty(1.0)
	private val shading: DoubleProperty = SimpleDoubleProperty(0.1)

	val mesh: OrthoSliceMeshFX?
		get() = orthoslicesMesh.get()

	init {
		textureUpdateScope.launch {
			for (signal in dirtySignal) {
				applyDirtyTexture()
				delay(TEXTURE_UPDATE_DELAY_MILLIS.milliseconds)
			}
		}

		viewer.addTransformListener { displayTransform ->
			worldTransform.set(displayTransform.inverse())
			worldTransformFX.setToTransform(worldTransform.toTransformFX())
			stateChanged()
		}

		viewer.renderUnit.addUpdateListener { initializeMeshes() }

		orthoslicesMesh.subscribe { _, _ -> stateChanged() }
		isVisibleProperty.subscribe { _, _ -> stateChanged() }
		isVisibleProperty.subscribe { visible ->
			renderSubscription?.unsubscribe()
			renderSubscription = null
			if (visible) {
				renderSubscription = viewer.subscribe { result -> updateTexture(result) }
				viewer.requestRepaint()
			}
		}

		opacity.subscribe { _, _ -> updateTextureColors() }
		shading.subscribe { _, _ -> updateTextureColors() }
	}

	fun opacityProperty(): DoubleProperty = opacity

	fun shadingProperty(): DoubleProperty = shading

	private fun updateTextureColors() {
		dirtySignal.tryReceive()
		val currentTexture = texture ?: return
		setTextureOpacityAndShading(currentTexture, currentTexture.bounds)
	}

	private fun reset() {
		dirtySignal.tryReceive()
		texture = null
		textureScaleIndex = -1
		updateInterval.set(null)
	}

	private fun updateTexture(newv: RenderUnit.RenderResult) {

		val image = newv.image ?: return
		val screenScale = newv.screenScaleFactor.takeUnless { it.isNaN() } ?: return
		val screenScaleIndex = viewer.screenScales.indices.minBy { abs(viewer.screenScales[it] - screenScale) }

		val screenSize = FinalInterval(*dimensions)
			.scale(screenScale, scaleMin = false)
			.smallestContainingInterval

		val currentTexture = texture
		val newTexture = currentTexture
			?.takeIf { screenSize in it.bounds }
			?: Texture(screenSize union currentTexture?.bounds).also { texture = it }

		/* texture reused and same scale level */
		val canPartialUpdate = newTexture === currentTexture && textureScaleIndex == screenScaleIndex

		val interval = newv.screenInterval.scale(screenScale).smallestContainingInterval intersect screenSize
		if (interval.isEmpty())
			return

		val imageOrigin = newv.renderTargetRealInterval.smallestContainingInterval

		val width = interval.dimension(0).toInt().coerceAtMost(image.width.toInt() - imageOrigin.min(0).toInt())
		val height = interval.dimension(1).toInt().coerceAtMost(image.height.toInt() - imageOrigin.min(1).toInt())
		if (width <= 0 || height <= 0)
			return
		val xOff = interval.min(0).toInt()
		val yOff = interval.min(1).toInt()

		/* read pixels into the texture buffer*/
		val textureWidth = newTexture.originalImage.width.toInt()
		newTexture.originalImage.pixelBuffer.buffer.position(yOff * textureWidth + xOff)
		image.pixelReader.getPixels(
			imageOrigin.min(0).toInt(), imageOrigin.min(1).toInt(),
			width, height,
			PixelFormat.getIntArgbPreInstance(),
			newTexture.originalImage.buffer,
			textureWidth
		)

		updateInterval.updateAndGet { if (canPartialUpdate) interval union it else interval }

		textureScale = screenScale
		textureScaleIndex = screenScaleIndex

		dirtySignal.trySend(Unit)
	}

	private suspend fun applyDirtyTexture() {

		val dirtyTexture = texture ?: return
		val dirtyInterval = updateInterval.getAndSet(null)?.intersect(dirtyTexture.bounds) ?: return

		shadeTexture(dirtyTexture, dirtyInterval)

		withContext(Dispatchers.JavaFx) {

			if (texture !== dirtyTexture)
				return@withContext

			markTextureDirty(dirtyTexture, dirtyInterval)
			val texCoordMin = RealPoint(2)
			val texCoordMax = RealPoint(2)
			for (dim in 0 until 2)
				texCoordMax.setPosition(dimensions[dim] * textureScale / dirtyTexture.bounds.dimension(dim), dim)

			mesh?.let { currentMesh ->
				currentMesh.material.selfIlluminationMap = dirtyTexture.selfIlluminationMapImage
				currentMesh.material.diffuseMap = dirtyTexture.diffuseMapImage
				currentMesh.setTexCoords(texCoordMin, texCoordMax)
			}
		}
	}

	private fun setTextureOpacityAndShading(texture: Texture, interval: Interval) {
		shadeTextureBlocking(texture, interval)
		markTextureDirty(texture, interval)
	}

	private fun markTextureDirty(texture: Texture, interval: Interval) {

		val dirtyRectangle = Rectangle2D(
			interval.min(0).toDouble(),
			interval.min(1).toDouble(),
			interval.dimension(0).toDouble(),
			interval.dimension(1).toDouble()
		)
		listOf(texture.selfIlluminationMapImage, texture.diffuseMapImage).forEach { image ->
			image.pixelBuffer.updateBuffer { _ -> dirtyRectangle }
		}
	}

	private fun shadeTextureBlocking(texture: Texture, interval: Interval) = runBlocking {
		shadeTexture(texture, interval)
	}

	private suspend fun shadeTexture(texture: Texture, interval: Interval) = coroutineScope {

		val alpha = opacity.get()
		val shadingAmount = shading.get()
		val targetImages = listOf(texture.selfIlluminationMapImage, texture.diffuseMapImage)
		val brightnessFactors = doubleArrayOf(1 - shadingAmount, shadingAmount)

		val src = Views.interval(texture.originalImage.asArrayImg(), interval)

		targetImages.mapIndexed { idx, targetImage ->
			async(shadingDispatcher) {
				val brightnessFactor = brightnessFactors[idx]
				val dst = Views.interval(targetImage.asArrayImg(), interval)
				val srcCursor = Views.flatIterable(src).cursor()
				val dstCursor = Views.flatIterable(dst).cursor()

				while (dstCursor.hasNext()) {
					val srcArgb = srcCursor.next().get()
					val dstArgb = ARGBType.rgba(
						Util.roundToInt(ARGBType.red(srcArgb) * brightnessFactor),
						Util.roundToInt(ARGBType.green(srcArgb) * brightnessFactor),
						Util.roundToInt(ARGBType.blue(srcArgb) * brightnessFactor),
						Util.roundToInt(alpha * 255)
					)
					dstCursor.next().set(PixelUtils.NonPretoPre(dstArgb))
				}
			}
		}.awaitAll()
	}

	private fun initializeMeshes() {

		reset()
		dimensions = viewer.renderUnit.dimensions.clone()
		val newMesh = OrthoSliceMeshFX(dimensions, worldTransformFX)
		newMesh.meshViews.forEach { it.visibleProperty().bind(isVisibleProperty) }
		orthoslicesMesh.set(newMesh)
	}

	private companion object {
		const val TEXTURE_UPDATE_DELAY_MILLIS = 50L
	}
}
