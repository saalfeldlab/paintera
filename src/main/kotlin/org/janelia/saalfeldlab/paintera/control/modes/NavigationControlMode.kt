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

		fun keyActions(translationController: TranslationController): ActionSet {
			data class TranslateNormalStruct(val step: Double, val speed: Double, val keyName: NamedKeyBinding)
			return painteraActionSet("key translate along normal", NavigationActionType.Slice) {
				listOf(
					TranslateNormalStruct(1.0, DEFAULT, NavigationKeys.BUTTON_TRANSLATE_ALONG_NORMAL_BACKWARD),
					TranslateNormalStruct(1.0, FAST, NavigationKeys.BUTTON_TRANSLATE_ALONG_NORMAL_BACKWARD_FAST),
					TranslateNormalStruct(1.0, SLOW, NavigationKeys.BUTTON_TRANSLATE_ALONG_NORMAL_BACKWARD_SLOW),
					TranslateNormalStruct(-1.0, DEFAULT, NavigationKeys.BUTTON_TRANSLATE_ALONG_NORMAL_FORWARD),
					TranslateNormalStruct(-1.0, FAST, NavigationKeys.BUTTON_TRANSLATE_ALONG_NORMAL_FORWARD_FAST),
					TranslateNormalStruct(-1.0, SLOW, NavigationKeys.BUTTON_TRANSLATE_ALONG_NORMAL_FORWARD_SLOW)
				).map { (step, speed, namedKey) ->
					KEY_PRESSED(namedKey) {
						onAction {
							translationController.translate(0.0, 0.0, step * speed)
						}
					}
				}
			}
		}



		return listOf(
			scrollActions(translationController),
			keyActions(translationController),
			midiSliceActions()
		)
	}

	fun midiSliceActions() =
		activeViewer?.let { target ->
			DeviceManager.xTouchMini?.let { device ->
				translationController?.let { translator ->
					painteraMidiActionSet("midi translate along normal", device, target, NavigationActionType.Slice) {
						MidiPotentiometerEvent.POTENTIOMETER_RELATIVE(2) {
							name = "midi_normal"
							displayType = DisplayType.TRIM
							verifyEventNotNull()
							onAction {
								InvokeOnJavaFXApplicationThread {
									translator.translate(0.0, 0.0, it!!.value.toInt().sign * FAST)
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
	private fun sliceDimensionActions(translationController: TranslationController): ActionSet =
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

	private fun translateInPlaneActions(translateXYController: TranslationController): List<ActionSet?> {

		fun dragAction(translateXYController: TranslationController) =
			painteraDragActionSet("drag translate xy", NavigationActionType.Pan) {
				relative = true
				verify { it.isSecondaryButtonDown }
				onDrag {  translateXYController.translate(it.x - startX, it.y - startY) }
			}

		return listOf(
			dragAction(translateXYController),
			midiPanActions(),
		)

	}

	fun midiPanActions() = activeViewer?.let { target ->
		DeviceManager.xTouchMini?.let { device ->
			translationController?.let { translator ->
				painteraMidiActionSet("midi translate xy", device, target, NavigationActionType.Pan) {
					MidiPotentiometerEvent.POTENTIOMETER_RELATIVE(0) {
						name = "midi translate x"
						displayType = DisplayType.TRIM
						verifyEventNotNull()
						onAction {
							InvokeOnJavaFXApplicationThread {
								translator.translate(it!!.value.toDouble(), 0.0)
							}
						}
					}
					MidiPotentiometerEvent.POTENTIOMETER_RELATIVE(1) {
						name = "midi translate y"
						displayType = DisplayType.TRIM
						verifyEventNotNull()
						onAction {
							InvokeOnJavaFXApplicationThread {
								translator.translate(0.0, it!!.value.toDouble())
							}
						}
					}
				}
			}
		}
	}

	private fun zoomActions(zoomController: Zoom, targetPositionObservable: ObservablePosition): List<ActionSet?> {


		fun scrollActions(zoomController: Zoom): ActionSet {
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
							zoomController.zoomCenteredAt(scale, it.x, it.y)
						}
					}
				}
			}
		}

		fun keyActions(zoomController: Zoom, targetPositionObservable: ObservablePosition): ActionSet {
			return painteraActionSet("zoom", NavigationActionType.Zoom) {
				listOf(
					1.0 to NavigationKeys.BUTTON_ZOOM_OUT,
					1.0 to NavigationKeys.BUTTON_ZOOM_OUT2,
					-1.0 to NavigationKeys.BUTTON_ZOOM_IN,
					-1.0 to NavigationKeys.BUTTON_ZOOM_IN2
				).map { (direction, namedKey) ->
					KEY_PRESSED(namedKey) {
						onAction {
							val delta = speed / 100
							val scale = 1 - direction * delta
							zoomController.zoomCenteredAt(scale, targetPositionObservable.x, targetPositionObservable.y)
						}
					}
				}
			}
		}

		return listOf(
			scrollActions(zoomController),
			midiZoomActions(),
			keyActions(zoomController, targetPositionObservable)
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
							zoomController.zoomCenteredAt(scale, x, y)
						}
					}
				}
			}
		}
	}

	private fun rotationActions(
		targetPositionObservable: ObservablePosition,
		keyRotationAxis: SimpleObjectProperty<Axis>,
		resetRotationController: RemoveRotation
	): List<ActionSet?> {

		val removeRotationActions = let {
			val removeRotation = { resetRotationController.removeRotationCenteredAt(targetPositionObservable.x, targetPositionObservable.y) }
			listOf(
				painteraActionSet(NavigationKeys.REMOVE_ROTATION, NavigationActionType.Rotate) {
					KEY_PRESSED(NavigationKeys.REMOVE_ROTATION) {
						onAction { removeRotation() }
					}
				},
				midiResetRotationAction()
			)
		}

		val setRotationAxis = painteraActionSet("set rotation axis", NavigationActionType.Rotate) {
			KEY_PRESSED(SET_ROTATION_AXIS_X) { onAction { keyRotationAxis.set(Axis.X) } }
			KEY_PRESSED(SET_ROTATION_AXIS_Y) { onAction { keyRotationAxis.set(Axis.Y) } }
			KEY_PRESSED(SET_ROTATION_AXIS_Z) { onAction { keyRotationAxis.set(Axis.Z) } }
		}

		val mouseRotation = painteraDragActionSet("mouse-drag-rotate", NavigationActionType.Rotate) {
			verify { it.isPrimaryButtonDown }
			dragDetectedAction.verify { allowRotationsProperty() }
			onDragDetected {
				rotationController.initialize(targetPositionObservable.x, targetPositionObservable.y)
			}
			onDrag {
				rotationController.setSpeed(speed / buttonRotationSpeedConfig.regular.value)
				rotationController.rotate3D(it.x, it.y, startX, startY)
			}
		}


		val keyRotation = painteraActionSet("key-rotate", NavigationActionType.Rotate) {
			mapOf(-1 to KEY_ROTATE_LEFT, 1 to KEY_ROTATE_RIGHT).forEach { (direction, key) ->

				KEY_PRESSED(key, keysExclusive = false) {
					verify { allowRotationsProperty() }
					onAction {
						rotationController.setSpeed(direction * speed)
						rotationController.rotateAroundAxis(targetPositionObservable.x, targetPositionObservable.y, keyRotationAxis.get())
					}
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
				targetPositionObservable?.let { targetPos ->
					painteraMidiActionSet(NavigationKeys.REMOVE_ROTATION.name, device, target, NavigationActionType.Rotate) {
						MidiButtonEvent.BUTTON_PRESSED(18) {
							name = "midi_remove_rotation"
							verifyEventNotNull()
							onAction { InvokeOnJavaFXApplicationThread { resetRotationController.removeRotationCenteredAt(targetPos.x, targetPos.y) } }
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
									val direction = it!!.value.toInt().sign
									rotationController.setSpeed(direction * speed)
									rotationController.rotateAroundAxis(targetPosition.x, targetPosition.y, axis)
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
