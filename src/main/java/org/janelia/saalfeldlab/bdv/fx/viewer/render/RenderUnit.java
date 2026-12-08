package org.janelia.saalfeldlab.bdv.fx.viewer.render;

import bdv.cache.CacheControl;
import bdv.viewer.Interpolation;
import bdv.viewer.Source;
import bdv.viewer.render.AccumulateProjectorFactory;
import javafx.animation.AnimationTimer;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.scene.image.Image;
import net.imglib2.FinalInterval;
import net.imglib2.Interval;
import net.imglib2.RealInterval;
import net.imglib2.parallel.TaskExecutor;
import net.imglib2.realtransform.AffineTransform3D;
import net.imglib2.type.numeric.ARGBType;
import net.imglib2.util.Intervals;
import org.janelia.saalfeldlab.paintera.config.ScreenScalesConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

public abstract class RenderUnit implements PainterThreadFx.Paintable {
	private static Logger LOG = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());
	protected final ObjectProperty<RenderResult> renderResultProperty = new SimpleObjectProperty<>();
	protected final DisplayImages displayImages = new DisplayImages();
	private final AnimationTimer displayTimer = new DisplayImagesPollTimer(displayImages, renderResultProperty);
	private final ObjectProperty<double[]> screenScalesProperty = new SimpleObjectProperty<>(ScreenScalesConfig.defaultScreenScalesCopy());
	protected final ThreadGroup threadGroup;
	protected final Function<Source<?>, Interpolation> interpolation;
	protected final AccumulateProjectorFactory<ARGBType> accumulateProjectorFactory;
	protected final CacheControl cacheControl;
	protected final long targetRenderNanos;
	protected final TaskExecutor renderingTaskExecutor;
	private final long[] dimensions = {0, 0};
	private final List<Runnable> updateListeners = new ArrayList<>();
	protected MultiResolutionRendererFX renderer;
	protected TransformAwareBufferedImageOverlayRendererFX renderTarget;
	protected PainterThreadFx painterThread;
	protected boolean useVolatileIfAvailable = true;

	public RenderUnit(
			final ThreadGroup threadGroup,
			final Function<Source<?>, Interpolation> interpolation,
			final AccumulateProjectorFactory<ARGBType> accumulateProjectorFactory,
			final CacheControl cacheControl,
			final long targetRenderNanos,
			final TaskExecutor renderingTaskExecutor,
			final boolean useVolatileIfAvailable
			) {

		this.threadGroup = threadGroup;
		this.interpolation = interpolation;
		this.accumulateProjectorFactory = accumulateProjectorFactory;
		this.cacheControl = cacheControl;
		this.targetRenderNanos = targetRenderNanos;
		this.renderingTaskExecutor = renderingTaskExecutor;
		this.useVolatileIfAvailable = useVolatileIfAvailable;
		displayTimer.start();
	}

    /// DisplayImages has a multi-buffer setup, and
	private static class DisplayImagesPollTimer extends AnimationTimer {

        private final DisplayImages displayImages;
        private final ObjectProperty<RenderResult> resultProperty;

        DisplayImagesPollTimer(DisplayImages displayImages, ObjectProperty<RenderResult> renderResultProperty) {
			this.displayImages = displayImages;
            resultProperty = renderResultProperty;
        }

		@Override
		public void handle(final long now) {

			final RenderResult result = displayImages.popReadyImage();
			if (result != null)
				resultProperty.set(result);
		}
	}

	public void stopRendering() {
		var render = renderer;
		if (render != null) {
			render.animation.stop();
			render.cancelRepaints();
		}
		painterThread.stopRendering();
		displayTimer.stop();
	}

	/**
	 * Set size of total screen to be rendered
	 *
	 * @param dimX width of screen
	 * @param dimY height of screen
	 */
	public void setDimensions(final long dimX, final long dimY) {

		dimensions[0] = Math.max(dimX, 0);
		dimensions[1] = Math.max(dimY, 0);
		update();
	}

	/**
	 * set the screen-scales used for rendering
	 *
	 * @param screenScales subject to following constraints:
	 *                     1. {@code 0 < sceenScales[i] <= 1} for all {@code i}
	 *                     2. {@code screenScales[i] < screenScales[i - 1]} for all {@code i > 0}
	 */
	public synchronized void setScreenScales(final double[] screenScales) {

		this.screenScalesProperty.set(screenScales.clone());
		if (renderer != null)
			renderer.setScreenScales(screenScales);
	}

	public synchronized ObjectProperty<double[]> getScreenScalesProperty() {

		return screenScalesProperty;
	}

	/**
	 * Set {@code screenScaleTransform} to a screen scale transform at a given {@code screenScaleIndex}.
	 *
	 * @param screenScaleIndex
	 * @param screenScaleTransform
	 */
	public synchronized void getScreenScaleTransform(final int screenScaleIndex, final AffineTransform3D screenScaleTransform) {

		renderer.getScreenScaleTransform(screenScaleIndex, screenScaleTransform);
	}

	/**
	 * Request repaint of the whole screen
	 *
	 * @param screenScaleIndex request repaint at this target scale
	 * @return see {@link #requestRepaint()}
	 */
	public synchronized CompletableFuture<Void> requestRepaint(final int screenScaleIndex) {

		if (renderer == null)
			return CompletableFuture.completedFuture(null);
		return renderer.requestRepaint(new FinalInterval(dimensions), screenScaleIndex);
	}

	/**
	 * Request repaint of the whole screen at highest possible resolution
	 *
	 * @return completes when the requested interval is painted at the highest resolution.
	 */
	public synchronized CompletableFuture<Void> requestRepaint() {

		if (renderer == null)
			return CompletableFuture.completedFuture(null);
		return renderer.requestRepaint(new FinalInterval(dimensions));
	}

	/**
	 * Request repaint of specified interval
	 *
	 * @param screenScaleIndex request repaint at this target scale
	 * @param min              top left corner of interval
	 * @param max              bottom right corner of interval
	 * @return see {@link #requestRepaint()}
	 */
	public synchronized CompletableFuture<Void> requestRepaint(final int screenScaleIndex, final long[] min, final long[] max) {

		if (renderer == null)
			return CompletableFuture.completedFuture(null);
		return renderer.requestRepaint(clampRepaintInterval(new FinalInterval(min, max)), screenScaleIndex);
	}

	/**
	 * Request repaint of specified interval at highest possible resolution
	 *
	 * @param min top left corner of interval
	 * @param max bottom right corner of interval
	 * @return see {@link #requestRepaint()}
	 */
	public synchronized CompletableFuture<Void> requestRepaint(final long[] min, final long[] max) {

		if (renderer == null)
			return CompletableFuture.completedFuture(null);
		return renderer.requestRepaint(clampRepaintInterval(new FinalInterval(min, max)));
	}

	private Interval clampRepaintInterval(final Interval interval) {

		return Intervals.intersect(interval, new FinalInterval(dimensions));
	}

	protected synchronized void update() {

		LOG.debug("Updating render unit");
		if (renderer != null) {
			renderer.animation.stop();
			renderer.cancelRepaints();
		}

		renderTarget = new TransformAwareBufferedImageOverlayRendererFX();
		renderTarget.setCanvasSize((int)dimensions[0], (int)dimensions[1]);

		if (painterThread == null || !painterThread.isAlive()) {
			painterThread = new PainterThreadFx(threadGroup, "painter-thread", this);
			painterThread.start();
		}

		renderer = new MultiResolutionRendererFX(
				renderTarget,
				painterThread,
				screenScalesProperty.get(),
				targetRenderNanos,
				true,
				renderingTaskExecutor,
				useVolatileIfAvailable,
				accumulateProjectorFactory,
				cacheControl
		);

		notifyUpdated();
	}

	public synchronized ReadOnlyObjectProperty<RenderResult> getRenderedImageProperty() {

		return renderResultProperty;
	}


	public synchronized long[] getDimensions() {

		return dimensions;
	}

	/**
	 * Add listener to updates of {@link RenderUnit}, specifically on calls to {@link RenderUnit#setDimensions(long, long)} and}
	 *
	 * @param listener {@link Runnable#run()} is called on updates and when listener is added.
	 */
	public void addUpdateListener(final Runnable listener) {

		this.updateListeners.add(listener);
		listener.run();
	}

	protected void notifyUpdated() {

		this.updateListeners.forEach(Runnable::run);
	}

	/**
	 * Utility class for representing render results.
	 */
	public static class RenderResult {

		private final Image image;
		private final Interval screenInterval;
		private final RealInterval renderTargetRealInterval;

		public RenderResult(
				final Image image,
				final Interval screenInterval,
				final RealInterval renderTargetRealInterval) {

			this.image = image;
			this.screenInterval = screenInterval;
			this.renderTargetRealInterval = renderTargetRealInterval;
		}

		public Image getImage() {

			return image;
		}

		public Interval getScreenInterval() {

			return screenInterval;
		}

		public RealInterval getRenderTargetRealInterval() {

			return renderTargetRealInterval;
		}

		public double getScreenScaleFactor() {

			final long size = screenInterval.max(0) - screenInterval.min(0);
			return (renderTargetRealInterval.realMax(0) - renderTargetRealInterval.realMin(0)) / size;
		}
	}
}
