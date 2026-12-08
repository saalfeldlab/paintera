package org.janelia.saalfeldlab.paintera.control.modes

import io.github.oshai.kotlinlogging.KotlinLogging
import javafx.animation.Animation.INDEFINITE
import javafx.animation.Interpolator.EASE_BOTH
import javafx.beans.property.SimpleBooleanProperty
import javafx.beans.property.SimpleDoubleProperty
import javafx.beans.property.SimpleObjectProperty
import javafx.collections.FXCollections
import kotlinx.coroutines.Job
import javafx.collections.ObservableList
import javafx.scene.input.KeyCode
import javafx.scene.input.KeyEvent.KEY_PRESSED
import javafx.scene.input.KeyEvent.KEY_RELEASED
import javafx.scene.input.ScrollEvent
import net.imglib2.realtransform.AffineTransform3D
import org.janelia.saalfeldlab.control.VPotControl.DisplayType
import org.janelia.saalfeldlab.fx.actions.*
import org.janelia.saalfeldlab.fx.extensions.LazyForeignMap
import org.janelia.saalfeldlab.fx.extensions.LazyForeignValue
import org.janelia.saalfeldlab.fx.extensions.invoke
import org.janelia.saalfeldlab.fx.extensions.nonnull
import org.janelia.saalfeldlab.fx.extensions.plus
import org.janelia.saalfeldlab.fx.midi.MidiActionSet
import org.janelia.saalfeldlab.fx.midi.MidiButtonEvent
import org.janelia.saalfeldlab.fx.midi.MidiPotentiometerEvent
import org.janelia.saalfeldlab.fx.util.InvokeOnJavaFXApplicationThread
import org.janelia.saalfeldlab.n5.universe.metadata.axes.Axis as MetadataAxis
import org.janelia.saalfeldlab.paintera.DeviceManager
import org.janelia.saalfeldlab.paintera.NavigationKeys
import org.janelia.saalfeldlab.paintera.NavigationKeys.*
import org.janelia.saalfeldlab.paintera.Style
import org.janelia.saalfeldlab.paintera.addStyleClass
import org.janelia.saalfeldlab.paintera.config.input.KeyAndMouseBindings
import org.janelia.saalfeldlab.paintera.control.ControlUtils
import org.janelia.saalfeldlab.paintera.control.actions.AllowedActions
import org.janelia.saalfeldlab.paintera.control.actions.NavigationActionType
import org.janelia.saalfeldlab.paintera.control.actions.navigation.GoToCoordinate
import org.janelia.saalfeldlab.paintera.control.navigation.*
import org.janelia.saalfeldlab.util.fx.Axis
import org.janelia.saalfeldlab.util.fx.Transforms
import org.janelia.saalfeldlab.paintera.data.XyzView
import org.janelia.saalfeldlab.paintera.control.tools.Tool
import org.janelia.saalfeldlab.paintera.control.tools.ViewerTool
import org.janelia.saalfeldlab.paintera.paintera
import org.janelia.saalfeldlab.paintera.properties
import org.janelia.saalfeldlab.util.TransformInterpolators
import org.janelia.saalfeldlab.paintera.control.navigation.NavigationAnimator
import org.janelia.saalfeldlab.paintera.state.ViewerPanelNavigation
import org.janelia.saalfeldlab.util.RelativeTransformInterpolator
import org.janelia.saalfeldlab.paintera.state.viewerSpaceToViewerPanelTransform
import org.janelia.saalfeldlab.paintera.state.SourceStateBackendN5
import org.janelia.saalfeldlab.paintera.state.SourceStateWithBackend
import org.janelia.saalfeldlab.paintera.state.ViewerSpaceNavigationState
import org.janelia.saalfeldlab.paintera.state.metadata.MetadataState
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.absoluteValue
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sign
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import org.janelia.saalfeldlab.paintera.state.metadata.transform

private const val KEY_STEPS_PER_SECOND = 30.0
private const val MAX_KEY_ROTATION_DEGREES_PER_SECOND = 450.0

object NavigationControlMode : AbstractToolMode() {

	/**
	 * Intentianally empty. [NavigationControlMode] has only one tool, which contains all the Navigation actions.
	 * It will always be active when [NavigationControlMode] is the active mode.
	 */
	override val activeViewerActions = emptyList<ActionSet>()

	override val allowedActions = AllowedActions.NAVIGATION

	override val tools: ObservableList<Tool> = FXCollections.observableArrayList(NavigationTool)

}

object NavigationTool : ViewerTool() {

	private val LOG = KotlinLogging.logger {  }

	internal val NAVIGATION_TOOL_STYLE = Style.FONT_ICON + "navigation-tool"

	private const val DEFAULT = 1.0
	private const val FAST = 10.0
	private const val SLOW = 0.1

	internal val keyAndMouseBindings = KeyAndMouseBindings(NavigationKeys.namedCombinationsCopy())

	private val globalTransformManager by LazyForeignValue({ paintera }) {
		paintera.baseView.manager()
	}

	private val viewerSpaceNavigationState by LazyForeignValue({ globalTransformManager }) {
		ViewerSpaceNavigationState(globalTransformManager)
	}

	val allowRotationsProperty = SimpleBooleanProperty(true)

	private val buttonRotationSpeedConfig = ButtonRotationSpeedConfig()

	private val speedProperty = SimpleDoubleProperty(buttonRotationSpeedConfig.regular.value)

	private val speed: Double by speedProperty.nonnull()

	private val navigationAnimator by LazyForeignValue({ viewerSpaceNavigationState }) { NavigationAnimator() }

	override fun activate() {
		with(properties.navigationConfig) {
			allowRotationsProperty.bind(allowRotations)
			buttonRotationSpeedConfig.regular.bind(buttonRotationSpeeds.regular)
			buttonRotationSpeedConfig.slow.bind(buttonRotationSpeeds.slow)
			buttonRotationSpeedConfig.fast.bind(buttonRotationSpeeds.fast)
		}

		val firstTimeOnly = AtomicBoolean(true)

		subscriptions += sub@{
			if (!firstTimeOnly.getAndSet(false)) {
				LOG.debug { "Tool deactivate ($this) called multiple times" }
				return@sub
			}
			val properties = listOf(allowRotationsProperty, buttonRotationSpeedConfig.regular, buttonRotationSpeedConfig.slow, buttonRotationSpeedConfig.fast)
			for (property in properties) {
				if (property.isBound)
					property.unbind()
			}
		}
		subscriptions += activeViewerProperty.subscribe { _, _ -> navigationAnimator.cancelAnimation() }
		super.activate()
	}

	override fun deactivate() {
		super.deactivate()
		navigationAnimator.cancelAnimation()
		allowRotationsProperty.unbind()
		buttonRotationSpeedConfig.apply {
			regular.unbind()
			slow.unbind()
			fast.unbind()
		}
	}

	override fun newToolBarControl()  = super.newToolBarControl().also { item ->
		item.addStyleClass(NAVIGATION_TOOL_STYLE)
	}

	override val name: String = "Navigation"
	override val keyTrigger = null /* This is typically the default, so no binding to actively switch to it. */

	val keyRotationAxis by LazyForeignValue({ activeViewerAndTransforms }) {
		SimpleObjectProperty(Axis.Z)
	}

	val targetPositionObservable by LazyForeignValue({ activeViewerAndTransforms }) {
		it?.viewer()?.createMousePositionOrCenterBinding()
	}

	val viewerPanelNavigation by LazyForeignValue({ activeViewerAndTransforms }) { activeVaT ->
		activeVaT?.let {
			ViewerPanelNavigation(
				viewerSpaceNavigationState,
				{ it.viewerSpaceToViewerPanelTransform() },
				targetPositionObservable!!
			)
		}
	}

	override val actionSets by LazyForeignMap({ activeViewerAndTransforms }) { viewerAndTransforms ->
		viewerAndTransforms?.run {
			val actionSets = mutableListOf<ActionSet?>()
			actionSets += speedModifierActions()
			//TODO: probably can aggregate to a `viewerPanelNavigationActions`
			actionSets += translateAlongNormalActions(viewerPanelNavigation!!)
			actionSets += translateInPlaneActions(viewerPanelNavigation!!)
			actionSets += zoomActions(viewerPanelNavigation!!)
			actionSets += rotationActions(viewerPanelNavigation!!, keyRotationAxis)
			actionSets += goToPositionAction()
			actionSets += sliceDimensionActions()
			actionSets += nonSpatialSliceActions()
			actionSets.filterNotNull().toMutableList()
		} ?: mutableListOf()
	}

	private fun speedModifierActions() = painteraActionSet("speed-modifier", ignoreDisable = true) {
		mapOf(
			KEY_MODIFIER_FAST to buttonRotationSpeedConfig.fast,
			KEY_MODIFIER_SLOW to buttonRotationSpeedConfig.slow
		).forEach { (namedKey, speed) ->
			KEY_PRESSED(namedKey, keysExclusive = false) {
				consume = false
				onAction {
					speedProperty.unbind()
					speedProperty.bind(speed)
				}
			}
			KEY_RELEASED(namedKey, keysExclusive = false) {
				consume = false
				onAction {
					speedProperty.unbind()
					speedProperty.bind(buttonRotationSpeedConfig.regular)
				}
			}
		}
	}


	private fun translateAlongNormalActions(navigation: ViewerPanelNavigation): List<ActionSet?> {

		fun scrollActions(navigation: ViewerPanelNavigation): ActionSet {
			data class ScrollSpeedStruct(val name: String, val speed: Double, val keysInit: Action<ScrollEvent>.() -> Unit)
			return painteraActionSet("scroll-translate-along-normal", NavigationActionType.Slice) {
				listOf(
					ScrollSpeedStruct("default", DEFAULT) { keysDown() },
					ScrollSpeedStruct("fast", FAST) { keysDown(KeyCode.SHIFT) },
					ScrollSpeedStruct("slow", SLOW) { keysDown(KeyCode.CONTROL) }
				).map { (actionName, speed, keysInit) ->
					ScrollEvent.SCROLL {
						name = "${this@painteraActionSet.name}.$actionName"
						onAction {
							val delta = -ControlUtils.getBiggestScroll(it).sign * speed
							val translation = TransformInterpolators.translate(0.0, 0.0, delta)
							navigationAnimator.animate( navigation, translation, Duration.ZERO )
						}
						this.keysInit()
					}
				}
			}
		}

		fun keyActions(): ActionSet {
			data class TranslateNormalStruct(val step: Double, val speedKeys: List<Pair<Double, NamedKeyBinding>>)
			return painteraActionSet("key translate along normal", NavigationActionType.Slice) {
				listOf(
					TranslateNormalStruct(
						1.0, listOf(
							DEFAULT to BUTTON_TRANSLATE_ALONG_NORMAL_BACKWARD,
							FAST to BUTTON_TRANSLATE_ALONG_NORMAL_BACKWARD_FAST,
							SLOW to BUTTON_TRANSLATE_ALONG_NORMAL_BACKWARD_SLOW
						)
					),
					TranslateNormalStruct(
						-1.0, listOf(
							DEFAULT to BUTTON_TRANSLATE_ALONG_NORMAL_FORWARD,
							FAST to BUTTON_TRANSLATE_ALONG_NORMAL_FORWARD_FAST,
							SLOW to BUTTON_TRANSLATE_ALONG_NORMAL_FORWARD_SLOW
						)
					)
				).forEach { (step, speedKeys) ->
					var stepsPerSecond: Double
					var translationHold: Job? = null

					speedKeys.forEach { (speed, namedKey) ->
						KEY_PRESSED(namedKey) {
							onAction {
								stepsPerSecond = speed * KEY_STEPS_PER_SECOND
								if (translationHold?.isActive != true) {
									val translation = RelativeTransformInterpolator { elapsedSeconds ->
										Transforms.translation(0.0, 0.0, step * stepsPerSecond * elapsedSeconds)
									}
									translationHold = navigationAnimator.animate(navigation, translation, cycleCount = INDEFINITE)
								}
							}
						}
						KEY_RELEASED(namedKey, keysExclusive = false) {
							consume = false
							onAction { translationHold?.cancel() }
						}
					}
				}
			}
		}



		return listOf(
			scrollActions(navigation),
			keyActions(),
			midiSliceActions()
		)
	}

	fun midiSliceActions() =
		activeViewer?.let { target ->
			DeviceManager.xTouchMini?.let { device ->
				viewerPanelNavigation?.let { navigation ->
					painteraMidiActionSet("midi translate along normal", device, target, NavigationActionType.Slice) {
						MidiPotentiometerEvent.POTENTIOMETER_RELATIVE(2) {
							name = "midi_normal"
							displayType = DisplayType.TRIM
							verifyEventNotNull()
							onAction {
								InvokeOnJavaFXApplicationThread {
									val translation = TransformInterpolators.translate(0.0, 0.0, it!!.value.toInt().sign * FAST)
									navigationAnimator.animate(
										navigation = navigation,
										transformInterpolation = translation,
										durationPerCycle = Duration.ZERO,
										animationInterpolation = EASE_BOTH,
									)
								}
							}
						}
					}
				}
			}
		}

	private fun activeMetadataState(): MetadataState? {
		val state = paintera.baseView.sourceInfo().currentState().get() ?: return null
		return ((state as? SourceStateWithBackend<*, *>)?.backend as? SourceStateBackendN5<*, *>)?.metadataState
	}

	/** Move the view one source-voxel along the active source's canonical [axis]. */
	private fun translateAlongSourceAxis(axis: Int, voxelStep: Double) {
		val metadataState = activeMetadataState() ?: return
		val sourceToWorld = metadataState.transform
		val worldShift = doubleArrayOf(sourceToWorld[0, axis] * voxelStep, sourceToWorld[1, axis] * voxelStep, sourceToWorld[2, axis] * voxelStep)
		synchronized(globalTransformManager) {
			val global = AffineTransform3D()
			globalTransformManager.getTransform(global)
			global.concatenate(AffineTransform3D().apply { setTranslation(*worldShift) })
			globalTransformManager.setTransform(global)
		}
	}

	/** The active source's view and its non-spatial axis of [axisType */
	private fun nonSpatialAxis(axisType: String): Pair<XyzView, Int>? {
		val metadataState = activeMetadataState() ?: return null
		val xyzView = metadataState.xyzView
		val candidates = xyzView.nonSpatialAxes
		val axis = candidates.firstOrNull { metadataState.axes[it].type == axisType }
			?: candidates.firstOrNull { metadataState.axes[it].name?.lowercase()?.firstOrNull() == axisType.first() }
			?: return null
		return xyzView to axis
	}

	private fun stepNonSpatialSlice(axisType: String, step: Long) {
		val (xyzView, axis) = nonSpatialAxis(axisType) ?: return
		xyzView.sliceAt(axis, xyzView.slicePosition(axis) + step)
	}

	/** Slice at the first (`step < 0`) or the last position of the axis */
	private fun sliceNonSpatialToEnd(axisType: String, step: Long) {
		val (xyzView, axis) = nonSpatialAxis(axisType) ?: return
		xyzView.sliceAt(axis, if (step < 0) xyzView.fullInterval.min(axis) else xyzView.fullInterval.max(axis))
	}

	/** Hold X/Y/Z and scroll to slice through that dimension of the active source, regardless of which viewer is focused. */
	private fun sliceDimensionActions(): ActionSet =
		painteraActionSet("scroll-slice-dimension", NavigationActionType.Slice) {
			listOf(KeyCode.X to 0, KeyCode.Y to 1, KeyCode.Z to 2).forEach { (key, slot) ->
				ScrollEvent.SCROLL {
					name = "scroll-slice-source-${key.getName().lowercase()}"
					keysDown(key)
					onAction { translateAlongSourceAxis(slot, -ControlUtils.getBiggestScroll(it).sign) }
				}
			}
		}

	/**
	 * Step the time axis of the active source: T + scroll, T + `,` / `.` for one timepoint, Shift + T + `,` / `.` for
	 * the first / last. Its own permission, so a mode can keep XYZ slicing and refuse this
	 */
	private fun nonSpatialSliceActions(): ActionSet =
		painteraActionSet("non-spatial-slice", NavigationActionType.NonSpatialSlice) {
			ScrollEvent.SCROLL {
				name = "scroll-slice-source-t"
				keysDown(KeyCode.T)
				onAction { stepNonSpatialSlice(MetadataAxis.TIME,-ControlUtils.getBiggestScroll(it).sign.toLong()) }
			}
			/* a KeyCombination cannot hold T and a second key, so these stay hard-coded; requiring exactly the key set keeps the plain and Shift variants apart */
			listOf(KeyCode.COMMA to -1L, KeyCode.PERIOD to 1L).forEach { (key, step) ->
				KEY_PRESSED(KeyCode.T, key) {
					name = "key-slice-source-t-${key.getName().lowercase()}"
					keysExclusive = true
					verify { it?.code == key }
					onAction { stepNonSpatialSlice(MetadataAxis.TIME,step) }
				}
				KEY_PRESSED(KeyCode.SHIFT, KeyCode.T, key) {
					name = "key-slice-source-t-${key.getName().lowercase()}-end"
					keysExclusive = true
					verify { it?.code == key }
					onAction { sliceNonSpatialToEnd(MetadataAxis.TIME, step) }
				}
			}
		}

	private fun translateInPlaneActions(navigation: ViewerPanelNavigation): List<ActionSet?> {

		fun dragAction(navigation: ViewerPanelNavigation) =
			painteraDragActionSet("drag translate xy", NavigationActionType.Pan) {
				relative = true
				verify { it.isSecondaryButtonDown }
				onDrag {
					val translation = TransformInterpolators.translate((it.x - startX), (it.y - startY), 0.0)
					navigationAnimator.animate(
						navigation = navigation,
						transformInterpolation = translation,
						durationPerCycle = Duration.ZERO,
						animationInterpolation = EASE_BOTH,
					)
				}
			}

		return listOf(
			dragAction(navigation),
			midiPanActions(),
		)

	}

	fun midiPanActions() = activeViewer?.let { target ->
		DeviceManager.xTouchMini?.let { device ->
			viewerPanelNavigation?.let { navigation ->
				painteraMidiActionSet("midi translate xy", device, target, NavigationActionType.Pan) {
					MidiPotentiometerEvent.POTENTIOMETER_RELATIVE(0) {
						name = "midi translate x"
						displayType = DisplayType.TRIM
						verifyEventNotNull()
						onAction {
							InvokeOnJavaFXApplicationThread {
								val translation = TransformInterpolators.translate(it!!.value.toDouble(), 0.0, 0.0)
								navigationAnimator.animate(
									navigation = navigation,
									transformInterpolation = translation,
									durationPerCycle = Duration.ZERO,
									animationInterpolation = EASE_BOTH,
								)
								Unit
							}
						}
					}
					MidiPotentiometerEvent.POTENTIOMETER_RELATIVE(1) {
						name = "midi translate y"
						displayType = DisplayType.TRIM
						verifyEventNotNull()
						onAction {
							InvokeOnJavaFXApplicationThread {
								val translation = TransformInterpolators.translate(0.0, it!!.value.toDouble(), 0.0)
								navigationAnimator.animate(
									navigation = navigation,
									transformInterpolation = translation,
									durationPerCycle = Duration.ZERO,
									animationInterpolation = EASE_BOTH,
								)
								Unit
							}
						}
					}
				}
			}
		}
	}

	private fun ViewerPanelNavigation.zoomCenteredAt(scaleFactor: Double, x: Double, y: Double) {
		if (scaleFactor == 0.0)
			return
		val duration = 100.milliseconds.takeIf { (1 - scaleFactor).absoluteValue > .2 } ?: Duration.ZERO
		navigationAnimator.animate(
			navigation = this,
			transformInterpolation = TransformInterpolators.zoom(scaleFactor, x, y),
			durationPerCycle = duration,
			animationInterpolation = EASE_BOTH,
		)
	}

	private fun zoomActions(navigation: ViewerPanelNavigation): List<ActionSet?> {


		fun scrollActions(navigation: ViewerPanelNavigation): ActionSet {
			return painteraActionSet("zoom", NavigationActionType.Zoom) {
				listOf(
					arrayOf(KeyCode.META),
					arrayOf(KeyCode.CONTROL, KeyCode.SHIFT)
				).map { keys ->
					ScrollEvent.SCROLL {
						verifyEventNotNull()
						verify("scroll size at least 1 pixel") { max(it!!.deltaX.absoluteValue, it.deltaY.absoluteValue) > 1.0 }
						keysDown(*keys)
						onAction {
							val scale = 1 + ControlUtils.getBiggestScroll(it!!) / 1_000
							navigation.zoomCenteredAt(scale, it.x, it.y)
						}
					}
				}
			}
		}

		fun keyActions(): ActionSet {
			data class ZoomKeyStruct(val direction: Double, val namedKey: NamedKeyBinding)
			return painteraActionSet("zoom", NavigationActionType.Zoom) {
				listOf(
					ZoomKeyStruct(1.0, BUTTON_ZOOM_OUT),
					ZoomKeyStruct(1.0, BUTTON_ZOOM_OUT2),
					ZoomKeyStruct(-1.0, BUTTON_ZOOM_IN),
					ZoomKeyStruct(-1.0, BUTTON_ZOOM_IN2)
				).forEach { (direction, namedKey) ->
					var zoomHold: Job? = null
					KEY_PRESSED(namedKey) {
						onAction {
							if (zoomHold?.isActive != true) {
								val zoom = RelativeTransformInterpolator { elapsedSeconds ->
									val (x, y) = navigation.targetPanelPosition.let { it.x to it.y }
									val scaleFactorPerSecond = (1 - direction * speed / 100).pow(KEY_STEPS_PER_SECOND)
									Transforms.zoom(scaleFactorPerSecond.pow(elapsedSeconds), x, y)
								}
								zoomHold = navigationAnimator.animate(navigation, zoom, cycleCount = INDEFINITE)
							}
						}
					}
					KEY_RELEASED(namedKey, keysExclusive = false) {
						consume = false
						onAction { zoomHold?.cancel() }
					}
				}
			}
		}

		return listOf(
			scrollActions(navigation),
			midiZoomActions(),
			keyActions()
		)
	}


	fun midiZoomActions() = activeViewer?.let { target ->
		DeviceManager.xTouchMini?.let { device ->
			painteraMidiActionSet("zoom", device, target, NavigationActionType.Zoom) {
				MidiPotentiometerEvent.POTENTIOMETER_RELATIVE(3) {
					name = "midi_zoom"
					displayType = DisplayType.TRIM
					verifyEventNotNull()
					onAction {
						InvokeOnJavaFXApplicationThread {
							val delta = speed / 100
							val potVal = it!!.value.toDouble()
							val scale = 1 - delta * potVal
							val (x, y) = targetPositionObservable!!.let { it.x to it.y }
							viewerPanelNavigation!!.zoomCenteredAt(scale, x, y)
						}
					}
				}
			}
		}
	}

	private fun removeRotationCenteredAt(navigation: ViewerPanelNavigation) {
		navigationAnimator.animate(
			navigation = navigation,
			transformInterpolation = navigation.removeRotation(),
			durationPerCycle = 300.milliseconds
		)
	}

	private fun rotationActions(
		navigation: ViewerPanelNavigation,
		keyRotationAxis: SimpleObjectProperty<Axis>
	): List<ActionSet?> {

		val removeRotationActions = listOf(
			painteraActionSet(REMOVE_ROTATION, NavigationActionType.Rotate) {
				KEY_PRESSED(REMOVE_ROTATION) {
					onAction {
						removeRotationCenteredAt(navigation)
					}
				}
			},
			midiResetRotationAction()
		)

		val setRotationAxis = painteraActionSet("set rotation axis", NavigationActionType.Rotate) {
			KEY_PRESSED(SET_ROTATION_AXIS_X) { onAction { keyRotationAxis.set(Axis.X) } }
			KEY_PRESSED(SET_ROTATION_AXIS_Y) { onAction { keyRotationAxis.set(Axis.Y) } }
			KEY_PRESSED(SET_ROTATION_AXIS_Z) { onAction { keyRotationAxis.set(Axis.Z) } }
		}

		val mouseRotation = painteraDragActionSet("mouse-drag-rotate", NavigationActionType.Rotate) {
			var dragStartGlobalToViewerSpaceTransform = AffineTransform3D()
			verify { it.isPrimaryButtonDown }
			dragDetectedAction.verify { allowRotationsProperty() }
			onDragDetected {
				dragStartGlobalToViewerSpaceTransform = navigation.state.globalToViewerSpaceTransform
			}
			onDrag {
				val radiansPerPixel = Math.toRadians(speed / buttonRotationSpeedConfig.regular.value)
				val rotation = TransformInterpolators.rotateXY(
					(it.y - startY) * radiansPerPixel,
					-(it.x - startX) * radiansPerPixel,
					startX,
					startY
				)
				val dragRotation = navigation.getAsAbsoluteInterpolator(rotation, dragStartGlobalToViewerSpaceTransform)
				navigationAnimator.animate(navigation, dragRotation, Duration.ZERO)
			}
		}


		val keyRotation = painteraActionSet("key-rotate", NavigationActionType.Rotate) {
			mapOf(-1 to KEY_ROTATE_LEFT, 1 to KEY_ROTATE_RIGHT).forEach { (direction, key) ->

				var keyRotationHold: Job? = null

				KEY_PRESSED(key, keysExclusive = false) {
					verify { allowRotationsProperty() }
					onAction {
						if (keyRotationHold?.isActive != true) {
							val rotation = RelativeTransformInterpolator { elapsedSeconds ->
								val (x, y) = navigation.targetPanelPosition.let { it.x to it.y }
								val degreesPerSecond = direction * (speed * KEY_STEPS_PER_SECOND).coerceAtMost(MAX_KEY_ROTATION_DEGREES_PER_SECOND)
								Transforms.rotation(keyRotationAxis.get(), Math.toRadians(degreesPerSecond * elapsedSeconds), x, y)
							}
							keyRotationHold = navigationAnimator.animate(navigation, rotation, cycleCount = INDEFINITE)
						}
					}
				}
				KEY_RELEASED(key, keysExclusive = false) {
					consume = false
					onAction { keyRotationHold?.cancel() }
				}
			}
		}


		val rotationActions = mutableListOf<ActionSet?>()

		rotationActions += removeRotationActions
		rotationActions += setRotationAxis
		rotationActions += mouseRotation
		rotationActions += keyRotation
		midiRotationActions()?.let { rotationActions += it }

		return rotationActions.filterNotNull()
	}

	private fun midiResetRotationAction(): MidiActionSet? {
		return activeViewer?.let { target ->
			DeviceManager.xTouchMini?.let { device ->
				viewerPanelNavigation?.let { navigation ->
					painteraMidiActionSet(NavigationKeys.REMOVE_ROTATION.name, device, target, NavigationActionType.Rotate) {
						MidiButtonEvent.BUTTON_PRESSED(18) {
							name = "midi_remove_rotation"
							verifyEventNotNull()
							onAction { InvokeOnJavaFXApplicationThread { removeRotationCenteredAt(navigation) } }
						}
					}
				}
			}
		}
	}

	fun midiRotationActions() = activeViewerAndTransforms?.let { vat ->
		DeviceManager.xTouchMini?.let { device ->
			targetPositionObservable?.let { targetPosition ->
				val target = vat.viewer()

				data class MidiRotationStruct(val handle: Int, val axis: Axis)
				listOf(
					MidiRotationStruct(5, Axis.X),
					MidiRotationStruct(6, Axis.Y),
					MidiRotationStruct(7, Axis.Z),
				).map { (handle, axis) ->
					painteraMidiActionSet("rotate", device, target, NavigationActionType.Rotate) {
						MidiPotentiometerEvent.POTENTIOMETER_RELATIVE(handle) {
							name = "midi_rotate_${axis.name.lowercase()}"
							displayType = DisplayType.TRIM
							verifyEventNotNull()
							verify { allowRotationsProperty() }
							onAction {
								InvokeOnJavaFXApplicationThread {
									val signedSpeed = it!!.value.toInt().sign * speed
									val magnitude = signedSpeed.absoluteValue
									val duration = if (magnitude > 1) (log10(magnitude) * 100).milliseconds else Duration.ZERO
									val rotation = TransformInterpolators.rotate(axis, Math.toRadians(signedSpeed), targetPosition.x, targetPosition.y)
									navigationAnimator.animate(
										navigation = viewerPanelNavigation!!,
										transformInterpolation = rotation,
										durationPerCycle = duration,
										animationInterpolation = EASE_BOTH,
									)
								}
							}
						}
					}
				}
			}

		}
	}

	fun midiNavigationActions(
		pan: Boolean = true,
		slice: Boolean = true,
		zoom: Boolean = true,
		rotation: Boolean = true,
		resetRotation: Boolean = true
	) = mutableListOf<MidiActionSet>().also {
		if (pan) midiPanActions()?.let { midiActions -> it.add(midiActions) }
		if (slice) midiSliceActions()?.let { midiActions -> it.add(midiActions) }
		if (zoom) midiZoomActions()?.let { midiActions -> it.add(midiActions) }
		if (rotation) midiRotationActions()?.let { midiActions -> it.addAll(midiActions) }
		if (resetRotation) midiResetRotationAction()?.let { midiActions -> it.add(midiActions) }
	}

	private fun goToPositionAction() =
		painteraActionSet("center on position", NavigationActionType.Pan) {
			KEY_PRESSED(GO_TO_COORDINATE) {
				onAction { GoToCoordinate(it) }
			}
		}
}
