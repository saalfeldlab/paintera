package org.janelia.saalfeldlab.paintera.control.modes

import io.github.oshai.kotlinlogging.KotlinLogging
import javafx.beans.property.SimpleObjectProperty
import javafx.beans.value.ChangeListener
import javafx.collections.FXCollections
import javafx.collections.ObservableList
import javafx.event.Event
import javafx.scene.input.KeyCode
import javafx.scene.input.KeyEvent.KEY_PRESSED
import javafx.scene.input.KeyEvent.KEY_RELEASED
import javafx.util.Subscription
import kotlinx.coroutines.*
import net.imglib2.Interval
import net.imglib2.algorithm.labeling.ConnectedComponents
import net.imglib2.algorithm.morphology.distance.DistanceTransform
import net.imglib2.img.array.ArrayImgs
import net.imglib2.realtransform.AffineTransform3D
import net.imglib2.realtransform.Translation3D
import net.imglib2.type.logic.BoolType
import net.imglib2.type.numeric.IntegerType
import net.imglib2.type.numeric.integer.UnsignedLongType
import net.imglib2.util.Intervals
import net.imglib2.view.IntervalView
import net.imglib2.view.Views
import org.controlsfx.control.Notifications
import org.janelia.saalfeldlab.bdv.fx.viewer.SourceUtils
import org.janelia.saalfeldlab.bdv.fx.viewer.render.RenderUnitState
import org.janelia.saalfeldlab.control.mcu.MCUButtonControl
import org.janelia.saalfeldlab.fx.actions.*
import org.janelia.saalfeldlab.fx.midi.MidiButtonEvent
import org.janelia.saalfeldlab.fx.midi.MidiToggleEvent
import org.janelia.saalfeldlab.fx.midi.ToggleAction
import org.janelia.saalfeldlab.fx.ortho.OrthogonalViews
import org.janelia.saalfeldlab.fx.util.InvokeOnJavaFXApplicationThread
import org.janelia.saalfeldlab.labels.Label
import org.janelia.saalfeldlab.paintera.*
import org.janelia.saalfeldlab.paintera.LabelSourceStateKeys.*
import org.janelia.saalfeldlab.paintera.ai.EncodePriority
import org.janelia.saalfeldlab.paintera.ai.ImageRenderer.calculateTargetScreenScaleFactor
import org.janelia.saalfeldlab.paintera.ai.SamEncoder
import org.janelia.saalfeldlab.paintera.ai.sam.MultipleChoicePrompt
import org.janelia.saalfeldlab.paintera.control.ShapeInterpolationController
import org.janelia.saalfeldlab.paintera.control.ShapeInterpolationController.ControllerState
import org.janelia.saalfeldlab.paintera.control.ShapeInterpolationController.SliceInfo
import org.janelia.saalfeldlab.paintera.control.actions.AllowedActions
import org.janelia.saalfeldlab.paintera.control.actions.NavigationActionType
import org.janelia.saalfeldlab.paintera.state.ViewerSpaceNavigation
import org.janelia.saalfeldlab.util.AbsoluteTransformInterpolator
import org.janelia.saalfeldlab.paintera.control.actions.PaintActionType
import org.janelia.saalfeldlab.paintera.control.modes.PromptFromInterpolant.*
import org.janelia.saalfeldlab.paintera.control.modes.ShapeInterpolationMode.SamAutoInterpolantStyle
import org.janelia.saalfeldlab.paintera.control.paint.LabelMaskSetting
import org.janelia.saalfeldlab.paintera.control.paint.ViewerMask
import org.janelia.saalfeldlab.paintera.control.paint.ViewerMask.Companion.createViewerMask
import org.janelia.saalfeldlab.paintera.control.tools.Tool
import org.janelia.saalfeldlab.paintera.control.tools.paint.Fill2DTool
import org.janelia.saalfeldlab.paintera.control.tools.paint.PaintBrushTool
import org.janelia.saalfeldlab.paintera.control.tools.paint.SamTool
import org.janelia.saalfeldlab.paintera.control.tools.shapeinterpolation.ShapeInterpolationFillTool
import org.janelia.saalfeldlab.paintera.control.tools.shapeinterpolation.ShapeInterpolationPaintBrushTool
import org.janelia.saalfeldlab.paintera.control.tools.shapeinterpolation.ShapeInterpolationSAMTool
import org.janelia.saalfeldlab.paintera.control.tools.shapeinterpolation.ShapeInterpolationTool
import org.janelia.saalfeldlab.paintera.data.mask.MaskInfo
import org.janelia.saalfeldlab.paintera.data.mask.MaskedSource
import org.janelia.saalfeldlab.paintera.control.navigation.NavigationAnimator
import org.janelia.saalfeldlab.samlink.decode.SamPointLabel
import org.janelia.saalfeldlab.samlink.decode.SamPrompt
import org.janelia.saalfeldlab.util.*
import org.janelia.saalfeldlab.util.math.HashableTransform.Companion.hashable
import org.kordamp.ikonli.Ikon
import org.kordamp.ikonli.fontawesome6.FontAwesomeRegular
import org.kordamp.ikonli.fontawesome6.FontAwesomeSolid
import java.util.concurrent.CancellationException
import kotlin.math.ceil
import kotlin.time.Duration.Companion.milliseconds

private val LOG = KotlinLogging.logger { }

class ShapeInterpolationMode<D : IntegerType<D>>(val controller: ShapeInterpolationController<D>, private val previousMode: ControlMode) : AbstractToolMode() {

	internal val samSliceCache = SamSliceCache()

	override val modeSettings: ObservableList<ModeSetting> by lazy {
		FXCollections.observableArrayList(
			LabelMaskSetting.forObservableSourceState(activeSourceStateProperty)
		)
	}

	private val paintBrushTool by lazy { ShapeInterpolationPaintBrushTool(activeSourceStateProperty, this) }
	private val fill2DTool by lazy { ShapeInterpolationFillTool(controller, activeSourceStateProperty, this) }
	private val samTool by lazy { ShapeInterpolationSAMTool(controller, activeSourceStateProperty, this@ShapeInterpolationMode) }
	private val shapeInterpolationTool by lazy { ShapeInterpolationTool(controller, previousMode, this@ShapeInterpolationMode, this@ShapeInterpolationMode.fill2DTool) }

	override val defaultTool: Tool? by lazy { shapeInterpolationTool }
	override val activeViewerActions by lazy { modeActions() }

	override val allowedActions = AllowedActions.AllowedActionsBuilder()
		.add(PaintActionType.ShapeInterpolation, PaintActionType.Paint, PaintActionType.Erase, PaintActionType.SetBrushSize, PaintActionType.Fill, PaintActionType.SegmentAnything)
		.add(NavigationActionType.Pan, NavigationActionType.Slice, NavigationActionType.Zoom)
		.create()

	private val samNavigationRequestListener = ChangeListener<OrthogonalViews.ViewerAndTransforms?> { _, _, curViewer ->
        SamEncoder.cache.stopNavigationBasedRequests()
		curViewer?.let {
            SamEncoder.cache.startNavigationBasedRequests(curViewer)
		}
	}

	override val tools: ObservableList<Tool> by lazy {
		FXCollections.observableArrayList(
			shapeInterpolationTool,
			paintBrushTool,
			fill2DTool,
			samTool
		)
	}

	fun reset(reason: String? = null) {
		reason?.let { LOG.error { it } }
		paintera.baseView.changeMode(previousMode)
	}

	override fun enter() {
		paintera.baseView.disabledPropertyBindings[controller] = controller.isBusyProperty
		super.enter()
		/* unbind the activeViewerProperty, since we disabled other viewers during ShapeInterpolation mode*/
		activeViewerProperty.unbind()
		/* Try to initialize the tool, if state is valid. If not, change back to previous mode. */
		val viewerAndTransforms = activeViewerProperty.get() ?: return reset("No Active Viewer")
		/* disable non-active viewers */
		disableViewersExcept(viewerAndTransforms.viewer())
        SamEncoder.cache.startNavigationBasedRequests(viewerAndTransforms)
		controller.apply {
			if (!isControllerActive && source.currentMask == null && source.isApplyingMaskProperty.not().get()) {
				modifyFragmentAlpha()
				enterShapeInterpolation(viewerAndTransforms.viewer())
			}
		}
	}

	override fun exit() {
		super.exit()

        SamEncoder.cache.stopNavigationBasedRequests()
        SamEncoder.cache.invalidateAll()
		paintera.baseView.disabledPropertyBindings.remove(controller)
		controller.resetFragmentAlpha()
		activeViewerProperty.removeListener(samNavigationRequestListener)
		synchronized(samSliceCache) {
			samSliceCache.clear()
		}
		enableAllViewers()
	}

	private var savedActiveFragmentAlpha: Int? = null
	private fun ShapeInterpolationController<*>.modifyFragmentAlpha() {
		/* set the converter fragment alpha to be the same as the segment. We do this so we can use the fragment alpha for the
		* selected objects during shape interpolation flood fill. This needs to be un-done in the #deactivate */
		converter.activeFragmentAlphaProperty().apply {
			savedActiveFragmentAlpha = get()
			activeSelectionAlpha = get().toDouble() / 255.0
			set(converter.activeSegmentAlphaProperty().get())
		}
	}

	private fun ShapeInterpolationController<*>.resetFragmentAlpha() {
		/* Add the activeFragmentAlpha back when we are done */
		savedActiveFragmentAlpha?.let { converter.activeFragmentAlphaProperty().set(it) }
		savedActiveFragmentAlpha = null
	}

	internal enum class SamAutoInterpolantStyle {
		/** Box around interpolant*/
		BOX,
		/** Foreground Point at inner-most distance per connected component  */
		DISTANCE_POINTS,
		/** Best IoU over each SamAutoInterpolantStyle */
		AUTO
	}

	internal val samAutoInterpolantStyleProperty = SimpleObjectProperty(SamAutoInterpolantStyle.AUTO)

	private fun modeActions(): List<ActionSet> {
		return mutableListOf(
			painteraActionSet(CANCEL, ignoreDisable = true) {
				with(controller) {
					verifyAll(KEY_PRESSED, "Shape Interpolation Controller is Active ") { isControllerActive }
					verifyAll(Event.ANY, "Shape Interpolation Tool is Active") { activeTool is ShapeInterpolationTool }
					val exitMode = { _: Event? ->
						exitShapeInterpolation(false)
						paintera.baseView.changeMode(previousMode)
					}
					KEY_PRESSED(CANCEL) {
						createToolNode = { apply { addStyleClass(Style.FONT_ICON + "reject" + "reject-shape-interpolation") } }
						onAction(exitMode)
					}
					KEY_PRESSED(SHAPE_INTERPOLATION__TOGGLE_MODE) {
						onAction(exitMode)
					}
				}
			},
			painteraActionSet("paint return tool triggers", PaintActionType.Paint, ignoreDisable = true) {

				val removeSliceKeys = listOf(SHAPE_INTERPOLATION__REMOVE_SLICE_1, SHAPE_INTERPOLATION__REMOVE_SLICE_2)

				removeSliceKeys.forEach { removeSliceKeyBind ->
					KEY_RELEASED(removeSliceKeyBind) {
						name = "exit active tool instead of delete slice"
						filter = true
						verify(" Active Tool is not ShapeInterpolationTool") { activeTool !is ShapeInterpolationTool }
						onAction {
							switchTool(defaultTool)
						}
					}
				}


				KEY_RELEASED(paintBrushTool.keyTrigger) {
					name = "switch back to shape interpolation tool from paint brush"
					filter = true
					verify("PaintBrushTool is active") { activeTool is PaintBrushTool }
					onAction { switchTool(shapeInterpolationTool) }
				}
				KEY_RELEASED(fill2DTool.keyTrigger) {
					name = "switch to shape interpolation tool from fill2d"
					filter = true
					verify("Fill2DTool is active") { activeTool is Fill2DTool }
					onAction {
						val switchBack = { switchTool(shapeInterpolationTool) }
						fill2DTool.fillJob?.invokeOnCompletion { switchBack() } ?: switchBack()
					}
				}
			},
			painteraActionSet("paint during shape interpolation", PaintActionType.Paint) {
				KEY_PRESSED(paintBrushTool.keyTrigger) {
					name = "switch to paint tool"
					verify("Active source is MaskedSource") { activeSourceStateProperty.get()?.dataSource is MaskedSource<*, *> }
					onAction { switchTool(paintBrushTool) }
				}
				KEY_PRESSED(fill2DTool.keyTrigger) {
					name = "switch to fill2d tool"
					verify("Active source is MaskedSource") { activeSourceStateProperty.get()?.dataSource is MaskedSource<*, *> }
					onAction { switchTool(fill2DTool) }
				}
				KEY_PRESSED(samTool.keyTrigger) {
					name = "toggle SAM tool"
					verify("Active source is MaskedSource") { activeSourceStateProperty.get()?.dataSource is MaskedSource<*, *> }
					onAction {
						val nextTool = if (activeTool != samTool) samTool else shapeInterpolationTool
						switchTool(nextTool)
					}
				}
			},
			painteraActionSet("key slice navigation") {
				keyPressEditSelectionAction(EditSelectionChoice.First, SHAPE_INTERPOLATION__SELECT_FIRST_SLICE)
				keyPressEditSelectionAction(EditSelectionChoice.Last, SHAPE_INTERPOLATION__SELECT_LAST_SLICE)
				keyPressEditSelectionAction(EditSelectionChoice.Previous, SHAPE_INTERPOLATION__SELECT_PREVIOUS_SLICE)
				keyPressEditSelectionAction(EditSelectionChoice.Next, SHAPE_INTERPOLATION__SELECT_NEXT_SLICE)
				//FIXME Caleb: There is a bug when navigating slices quickly that occasionally the correct action above will not
				//  trigger. When the arrows keys are the expected trigger, this then triggers the parent/sibling nodes focuse traversal
				//  and causes the focus to escape the active orthoslice. When this happens it appears that shape interpolation
				//  no longer is working, since the arrow keys do nothing. you can manually re-focuse the orthoslice, but you need to
				//  know to do this.
				//  The following is a hack for now until the cause of the issues can be resolved. For future notes, it appears to be when
				//  asking the KeyTracker if the trigger key matches the current key state, and it erroneously returns false, even when
                //  the KeyEvent.code matches.
                KEY_PRESSED {
                    verify { event ->
                        val triggers = listOf(
                            SHAPE_INTERPOLATION__SELECT_FIRST_SLICE,
                            SHAPE_INTERPOLATION__SELECT_LAST_SLICE,
                            SHAPE_INTERPOLATION__SELECT_PREVIOUS_SLICE,
                            SHAPE_INTERPOLATION__SELECT_NEXT_SLICE
                        )
                        triggers.any { it.primaryCombination.match(event) }
                    }
                }
			},
			painteraDragActionSet("drag activate SAM mode with box", PaintActionType.Paint, ignoreDisable = true, consumeMouseClicked = true) {
				dragDetectedAction.apply {
					verify("primary click drag only ") { it != null && it.isPrimaryButtonDown && !it.isSecondaryButtonDown && !it.isMiddleButtonDown }
					verify("can't trigger box prompt with active tool") { activeTool in listOf(NavigationTool, shapeInterpolationTool, samTool) }
				}
				onDragDetected {
					switchTool(samTool)
				}
				onDrag {
					(activeTool as? SamTool)?.apply {
						requestBoxPromptPrediction(it)
					}
				}
			},
			painteraActionSet("change auto sam style") {
				KEY_PRESSED(KeyCode.B) {
					onAction {
						val newStyle = samAutoInterpolantStyleProperty.get().let {
							val nextIdx = (SamAutoInterpolantStyle.entries.indexOf(it) + 1) % SamAutoInterpolantStyle.entries.size
							val nextStyle = SamAutoInterpolantStyle.entries[nextIdx]
							samAutoInterpolantStyleProperty.set(nextStyle)
							nextStyle
						}

						data class SamStyleToggle(val icon: Ikon, val title: String, val text: String)
						val (toggle, title, text) = when (newStyle) {
							SamAutoInterpolantStyle.BOX -> SamStyleToggle(FontAwesomeRegular.SQUARE, "Toggle Sam Style", "Style: Interpolant Interval")
							SamAutoInterpolantStyle.DISTANCE_POINTS -> SamStyleToggle(FontAwesomeSolid.RULER, "Toggle Sam Style", "Style: Interpolant Distance Point")
							SamAutoInterpolantStyle.AUTO -> SamStyleToggle(FontAwesomeSolid.BOLT, "Toggle Sam Style", "Style: Auto")
						}

						InvokeOnJavaFXApplicationThread {
							val notification = Notifications.create()
								.graphic(FontIconPatched(toggle))
								.title(title)
								.text(text)
								.owner(paintera.baseView.node)
							notification
								.threshold(1, notification)
								.show()
						}
					}
				}
			},
			DeviceManager.xTouchMini?.let { device ->
				activeViewerProperty.get()?.viewer()?.let { viewer ->
					painteraMidiActionSet("midi paint tool switch actions", device, viewer, PaintActionType.Paint) {
						val toggleToolActionMap = mutableMapOf<Tool, ToggleAction>()
						activeToolProperty.addListener { _, old, new ->
							toggleToolActionMap[old]?.updateControlSilently(MCUButtonControl.TOGGLE_OFF)
							toggleToolActionMap[new]?.updateControlSilently(MCUButtonControl.TOGGLE_ON)
						}
						toggleToolActionMap[shapeInterpolationTool] = MidiToggleEvent.BUTTON_TOGGLE(0) {
							name = "midi switch back to shape interpolation tool"
							filter = true
							onAction {
								InvokeOnJavaFXApplicationThread {
									if (activeTool != shapeInterpolationTool)
										switchTool(shapeInterpolationTool)
									/* If triggered, ensure toggle is on. Only can be off when switching to another tool */
									updateControlSilently(MCUButtonControl.TOGGLE_ON)
								}
							}
						}
						toggleToolActionMap[paintBrushTool] = MidiToggleEvent.BUTTON_TOGGLE(1) {
							name = "midi switch to paint tool"
							verify { activeSourceStateProperty.get()?.dataSource is MaskedSource<*, *> }
							onAction {
								InvokeOnJavaFXApplicationThread {
									if (activeTool == paintBrushTool) {
										switchTool(shapeInterpolationTool)
									} else {
										switchTool(paintBrushTool)
										paintBrushTool.enteredWithoutKeyTrigger = true
									}
								}
							}
						}
						toggleToolActionMap[fill2DTool] = MidiToggleEvent.BUTTON_TOGGLE(2) {
							name = "midi switch to fill2d tool"
							verify { activeSourceStateProperty.get()?.dataSource is MaskedSource<*, *> }
							onAction {
								InvokeOnJavaFXApplicationThread {
									if (activeTool == fill2DTool) {
										switchTool(shapeInterpolationTool)
									} else {
										switchTool(fill2DTool)
										fill2DTool.enteredWithoutKeyTrigger = true
									}
								}
							}
						}
						toggleToolActionMap[samTool] = MidiToggleEvent.BUTTON_TOGGLE(3) {
							name = "midi switch to sam tool"
							verify { activeSourceStateProperty.get()?.dataSource is MaskedSource<*, *> }
							onAction {
								InvokeOnJavaFXApplicationThread {
									if (activeTool == samTool) {
										switchTool(shapeInterpolationTool)
									} else {
										switchTool(samTool)
										samTool.enteredWithoutKeyTrigger = true
									}
								}
							}
						}
						with(controller) {
                            MidiButtonEvent.BUTTON_PRESSED(9) {
								name = "midi go to first slice"
								verify { activeTool !is SamTool }
								onAction { editSelection(EditSelectionChoice.First.orFlipped()) }

							}
							MidiButtonEvent.BUTTON_PRESSED(10) {
								name = "midi go to previous slice"
								verify { activeTool !is SamTool }
								onAction { editSelection(EditSelectionChoice.Previous.orFlipped()) }

							}
							MidiButtonEvent.BUTTON_PRESSED(11) {
								name = "midi go to next slice"
								verify { activeTool !is SamTool }
								onAction { editSelection(EditSelectionChoice.Next.orFlipped()) }

							}
							MidiButtonEvent.BUTTON_PRESSED(12) {
								name = "midi go to last slice"
								verify { activeTool !is SamTool }
								onAction { editSelection(EditSelectionChoice.Last.orFlipped()) }
							}
						}
					}
				}
			}
		).filterNotNull()
	}

	@Suppress("AssignedValueIsNeverRead")
	internal fun applyShapeInterpolationAndExitMode() {
		with(controller) {
			var applyMaskTriggered = false
			var selfReference: Subscription? = null
			val subscription = source.isApplyingMaskProperty.subscribe { applyingMask ->
				if (applyMaskTriggered && !applyingMask) {
					selfReference?.unsubscribe()
					InvokeOnJavaFXApplicationThread {
						paintera.baseView.changeMode(previousMode)
					}
				}

			}
			selfReference = subscription
			applyMaskTriggered = true
			if (!applyMask())
				subscription?.unsubscribe()
		}
	}

	fun switchAndApplyShapeInterpolationActions(toolActions: ActionSet) {
		with(toolActions) {
			KEY_PRESSED(CANCEL) {
				name = "cancel_to_shape_interpolation_tool"
				onAction {
					runBlocking { switchTool(shapeInterpolationTool)?.join() }
					controller.setMaskOverlay(replaceExistingInterpolants = true)
				}
				handleException {
					paintera.baseView.changeMode(previousMode)
				}
			}
			KEY_PRESSED(SHAPE_INTERPOLATION__ACCEPT_INTERPOLATION) {
				onAction {
					runBlocking { switchTool(shapeInterpolationTool)?.join() }
					applyShapeInterpolationAndExitMode()
				}
				handleException {
					LOG.error(it) {}
					paintera.baseView.changeMode(previousMode)
				}
			}
		}
	}

	private fun ActionSet.keyPressEditSelectionAction(choice: EditSelectionChoice, namedKey: NamedKeyBinding) =
		with(controller) {
			KEY_PRESSED(namedKey) {
				createToolNode = { apply { addStyleClass(choice.style) } }
				verify { activeTool is ShapeInterpolationTool }
				onAction { editSelection(choice.orFlipped()) }
				handleException {
					exitShapeInterpolation(false)
					paintera.baseView.changeMode(previousMode)
				}
			}
		}

	private var currentMovementToTargetSlice: Pair<Job, SliceInfo>? = null

	enum class EditSelectionChoice(val style: StyleGroup) {
		First(Style.FONT_ICON + "interpolation-first-slice"),
		Previous(Style.FONT_ICON + "interpolation-previous-slice"),
		Next(Style.FONT_ICON + "interpolation-next-slice"),
		Last(Style.FONT_ICON + "interpolation-last-slice")
	}

	private fun ShapeInterpolationController<*>.editSelection(choice: EditSelectionChoice, slice: SliceInfo? = null) {

		val startSlice = currentMovementToTargetSlice?.let { (job, prevTargetSlice) ->
			job.cancel()
			prevTargetSlice
		} ?: slice

		val depth = startSlice?.globalTransform?.let { depthAt(it) } ?: currentDepth
		val (_, first) = adjacentSlices(-Double.MAX_VALUE)
		val (last, _) = adjacentSlices(Double.MAX_VALUE)
		val (prev, next) = adjacentSlices(depth)
		val targetSlice = when (choice) {
			EditSelectionChoice.First -> first /* move to first */
			EditSelectionChoice.Previous -> prev ?: first /* move to previous, or first if none */
			EditSelectionChoice.Next -> next ?: last /* move to next, or last if none */
			EditSelectionChoice.Last -> last /* move to last */
		} ?: return

		if (depthAt(targetSlice.globalTransform) == currentDepth)
			return


		val newMoveToJob = moveToSlice(targetSlice)
		newMoveToJob.invokeOnCompletion { cause ->

			if (currentMovementToTargetSlice?.first == newMoveToJob)
				currentMovementToTargetSlice = null
		}
		currentMovementToTargetSlice = newMoveToJob to targetSlice
	}

	fun ShapeInterpolationController<*>.moveTo(globalTransform: AffineTransform3D): Job {

		lateinit var job: Job
		job = CoroutineScope(Dispatchers.Main + SupervisorJob()).launch(start = CoroutineStart.LAZY) {
			val navigation = ViewerSpaceNavigation(paintera.baseView.manager())
			val animation = NavigationAnimator().animate(
				navigation = navigation,
				transformInterpolation = AbsoluteTransformInterpolator.between(navigation.state.globalToViewerSpaceTransform, globalTransform),
				durationPerCycle = 300.milliseconds,
			)
			job.invokeOnCompletion { cause ->
				when (cause) {
					null -> Unit
					is CancellationException -> animation.cancel()
					else -> LOG.error(cause) { "Error moving to slice $globalTransform" }
				}
			}
			animation.join()
			controllerState = ControllerState.Select
		}
		job.start()
		return job
	}

	private fun ShapeInterpolationController<*>.moveToSlice(sliceInfo: SliceInfo): Job {
		controllerState = ControllerState.Moving
		return moveTo(sliceInfo.globalTransform).apply {
			/* If we leave the tool, cleanup*/
			val stateSubscription = controllerStateProperty.subscribe { state ->
				if (state == ControllerState.Off)
					this.cancel()
			}
			invokeOnCompletion {
				stateSubscription.unsubscribe()
				controllerState = ControllerState.Select
			}
		}
	}

	private fun targetTransform(depth: Double, translate: Boolean): AffineTransform3D {
		with(controller) {
			val viewerAndTransforms = this@ShapeInterpolationMode.activeViewerProperty.value!!

			val globalToViewerTransform = when {
				translate -> calculateGlobalToViewerTransformAtDepth(depth)
				else -> AffineTransform3D().also { viewerAndTransforms.viewer().state.getViewerTransform(it) }
			}
			return globalToViewerTransform
		}
	}

	internal fun cacheLoadSamSliceInfo(
		depth: Double,
		translate: Boolean = depth != controller.currentDepth,
		provideGlobalToViewerTransform: AffineTransform3D? = null,
		priority: EncodePriority = EncodePriority.EAGER
	): SamSliceInfo {

		val globalToViewerTransform = (provideGlobalToViewerTransform ?: targetTransform(depth, translate)).copy()
		val viewerAndTransforms = activeViewerProperty.value!!
		val viewer = viewerAndTransforms.viewer()!!
		val width = viewer.width
		val height = viewer.height

        /* If no transform is provided, and `translate` is true, then we translate the target transform
         * to center on the interpolant at that depth. This needs to be done prior to checking the cached
         * transform, since a change to the adjacent slices may modify the center of the interpolant
         * at the target depth. */
		val centerOnInterpolant = translate && provideGlobalToViewerTransform == null
        val interpolantImg = controller.getInterpolationImg(globalToViewerTransform, fallbackToNearestSlice = true)
        val interpolantInViewer = when {
            interpolantImg == null -> null
            centerOnInterpolant -> alignTransformAndViewCenter(interpolantImg.interpolantSlice, globalToViewerTransform, width, height)
            else -> interpolantImg.interpolantSlice
        }

		val cachedSliceInfo = samSliceCache[depth]?.also { cached ->
            val transformsMatch = cached.globalToViewerTransform.hashable() == globalToViewerTransform.hashable()
            if (transformsMatch) {
                LOG.debug { "Returning cached slice info for depth $depth" }
                interpolantImg?.shutdown?.invoke()
                return cached
            }
		}

        LOG.debug { "Creating new slice info for depth $depth" }


		val newSliceInfo = with(controller) {
			val maskInfo = MaskInfo(0, currentBestMipMapLevel)
			val mask = source.createViewerMask(maskInfo, viewer, setMask = false, initialGlobalToViewerTransform = globalToViewerTransform)

			val activeSource = activeSourceStateProperty.value!!.sourceAndConverter!!.spimSource
			val sources = mask.viewer.state.sources
				.filter { it.spimSource !== activeSource }
				.map { sac -> SourceUtils.nonVolatileSourceAndConverter(sac) }
				.toList()

			val renderState = RenderUnitState(mask.initialGlobalToViewerTransform.copy(), mask.info.time, sources, width.toLong(), height.toLong())
			val interpolationPrompt = interpolantInViewer?.let {
				val promptStyle = samAutoInterpolantStyleProperty.get()
				it.getInterpolantPrompt(promptStyle, renderState = renderState)
			} ?: let {
				val (x, y) = renderState.viewerToRenderPoint(width / 2.0, height / 2.0)
				SamPrompt().addPoint(x, y, SamPointLabel.FOREGROUND)
			}

			/* the view changed, but the slice at this depth did not; carry its state over */
			SamSliceInfo(renderState, mask, interpolationPrompt, cachedSliceInfo?.sliceInfo, cachedSliceInfo?.locked ?: false).also {
				when (priority) {
					EncodePriority.IMMEDIATE -> SamEncoder.cache.request(renderState)
					EncodePriority.EAGER -> SamEncoder.cache.load(renderState)
				}
				samSliceCache[depth] = it
			}
		}
        interpolantImg?.shutdown?.invoke()
		return newSliceInfo
	}

	/**
	 * Return a new global to viewer transform translated by [dz] relative to the [initialGlobalToViewerTransform]
     */
	private fun ShapeInterpolationController<*>.translateInitialViewerDepth(dz: Double): AffineTransform3D {
		val initialGlobalToViewer = initialGlobalToViewerTransform!!
		return initialGlobalToViewer.copy()
			.preConcatenate(Translation3D(0.0, 0.0, dz))
			.preConcatenate(initialGlobalToViewer.inverse())
	}

	private fun ShapeInterpolationController<*>.calculateGlobalToViewerTransformAtDepth(depth: Double): AffineTransform3D {
		return adjacentSlices(depth).let { (first, second) ->
			when {
				first != null && second != null -> {
					val firstDepth = depthAt(first.globalTransform)
					val secondDepth = depthAt(second.globalTransform)
					val distance = secondDepth - firstDepth
					if (distance == 0.0)
						return first.mask.initialGlobalToViewerTransform

					val depthPercent = (depth - firstDepth) / distance
					val firstMaskTransform = first.mask.initialGlobalToViewerTransform
					val secondMaskTransform = second.mask.initialGlobalToViewerTransform
					SimilarityTransformInterpolator(firstMaskTransform, secondMaskTransform).scaleInvariantGet(depthPercent)
				}

				first != null -> {
					first.mask.initialGlobalToViewerTransform.let {
						val prevDepth = depthAt(first.globalTransform)
						it.copy().concatenate(translateInitialViewerDepth(prevDepth - depth))
					}
				}

				second != null -> {
					second.mask.initialGlobalToViewerTransform.let {
						val nextDepth = depthAt(second.globalTransform)
						it.copy().concatenate(translateInitialViewerDepth(nextDepth - depth))
					}
				}

				else -> {
					initialGlobalToViewerTransform!!.let {
						it.copy().apply { translate(0.0, 0.0, -depth) }
					}
				}
			}
		}
	}


	/**
	 * Align transform and view center. Translate [globalToViewerTransform] to center on the center of [view].
	 * Return a new [IntervalView] translated by the same amount, so it is in the new [globalToViewerTransform] space
	 * that result from the translation.
	 *
	 * @param T type of the [view]
	 * @param view in initial [globalToViewerTransform] space
	 * @param globalToViewerTransform the transform, modified by translation
	 * @param width of the Viewer that [globalToViewerTransform] refers to
	 * @param height of the Viewer that [globalToViewerTransform] refers to
	 * @return an IntervalView resulting from translating [view] by the same amount that [globalToViewerTransform] was translated.
	 * */
	private fun <T> alignTransformAndViewCenter(view: IntervalView<T>, globalToViewerTransform: AffineTransform3D, width: Double, height: Double): IntervalView<T> {
		/* center on the interval */
		val (centerX, centerY) = view.center()
		val translation = longArrayOf(width.toLong() / 2 - centerX, height.toLong() / 2 - centerY, 0)
		globalToViewerTransform.translate(*translation.map { it.toDouble() }.toDoubleArray())
		return Views.translate(view, *translation)
	}

	internal fun addSelection(
		selectionIntervalOverMask: Interval,
		viewerMask: ViewerMask = controller.currentViewerMask!!,
		globalTransform: AffineTransform3D = viewerMask.currentGlobalTransform,
		replaceExistingSlice: Boolean = false,
	): SamSliceInfo? {
		val globalToViewerTransform = viewerMask.initialGlobalToMaskTransform
		val sliceDepth = controller.depthAt(globalToViewerTransform)

		/* IF slice exists at depth AND transform is different THEN delete until first non-pregenerated slices */
		samSliceCache[sliceDepth]?.sliceInfo?.let {
			val diffTransform = it.mask.initialGlobalToViewerTransform.hashable() != viewerMask.initialGlobalToViewerTransform.hashable()
			val diffMask = it.maskBoundingBox != selectionIntervalOverMask
			if (diffTransform || diffMask) {
				val depths = samSliceCache.keys.toList().sorted()
				val depthIdx = depths.indexOf(sliceDepth.toFloat())
				val decreasingDepths = (depthIdx downTo 0).map { idx -> depths[idx] }
				val increasingDepths = (depthIdx + 1 until depths.size).map { idx -> depths[idx] }
				val depthsToRemove = listOf(decreasingDepths, increasingDepths)
					.flatMap { depthRange ->
						depthRange.takeWhile { depth -> samSliceCache[depth]?.preGenerated == true }
					}

				synchronized(samSliceCache) {
					depthsToRemove.forEach { depth -> samSliceCache.remove(depth) }
				}
			}
		}

		val slice = controller.addSelection(selectionIntervalOverMask, replaceExistingSlice, globalTransform, viewerMask) ?: return null
		val cachedTransform = samSliceCache[sliceDepth]?.globalToViewerTransform
		return cacheLoadSamSliceInfo(sliceDepth, provideGlobalToViewerTransform = cachedTransform).apply {
			sliceInfo = slice
		}
	}

	/** orFlipped refers to the need to map left/right to depth differently
	 * depending on the current viewerTransform. This ensures that `left/right` appears
	 * `left/right` regardless of the current view or rotation
	 */
	private fun EditSelectionChoice.orFlipped(): EditSelectionChoice {
		val flipped = depthAxisFlippedRelativeToGlobal()
		return if (!flipped) this
		else when (this) {
			EditSelectionChoice.First -> EditSelectionChoice.Last
			EditSelectionChoice.Previous -> EditSelectionChoice.Next
			EditSelectionChoice.Next -> EditSelectionChoice.Previous
			EditSelectionChoice.Last -> EditSelectionChoice.First
		}
	}

	/**
	 * Determine if the depth axis is flipped for this globalToViewer transform.
	 *
	 * This is useful for mapping Left/Right actions correctly to Previous/Next slices based
	 * on what visually is intuitive for the active viewer.
	 *
	 * @return true if we should swap left/right actions to match visual orientation
	 */
	internal fun depthAxisFlippedRelativeToGlobal(): Boolean {
		val viewer = activeViewerProperty.value ?: return false
		val viewerToGlobal = viewer.globalToViewerTransform.transformCopy.inverse()
		val origin = DoubleArray(3).also { viewerToGlobal.apply(it, it) }
		val depthEnd = DoubleArray(3).also { viewerToGlobal.apply(doubleArrayOf(0.0, 0.0, 1.0), it) }
		val dx = depthEnd[0] - origin[0]
		val dy = depthEnd[1] - origin[1]
		val dz = depthEnd[2] - origin[2]
		val absX = kotlin.math.abs(dx); val absY = kotlin.math.abs(dy); val absZ = kotlin.math.abs(dz)
		return when {
			absX >= absY && absX >= absZ -> dx < 0
			absY >= absZ -> dy < 0
			else -> dz < 0
		}
	}
}

internal fun RenderUnitState.viewerToRenderPoint(screenX: Double, screenY: Double): Pair<Float, Float> {
	val currentEncoderTargetSize = SamEncoder.cache.embeddingRequester.imageSize.toDouble()
	val screenScaleFactor = calculateTargetScreenScaleFactor(
		currentEncoderTargetSize,
		width.toDouble(),
		height.toDouble()
	)
	/* clamp to the rendered image, not the viewer */
	val renderWidth = ceil(width * screenScaleFactor).toFloat()
	val renderHeight = ceil(height * screenScaleFactor).toFloat()
	val x = (screenX * screenScaleFactor).toFloat().coerceIn(0f, renderWidth - 1)
	val y = (screenY * screenScaleFactor).toFloat().coerceIn(0f, renderHeight - 1)
	return x to y
}

enum class PromptFromInterpolant {
	/** A bounding box around the interpolant will be used to prompt the slice at this location */
	BOX,
	/** the interpolant will be converted to a mask to prompt the slice at this location */
	MASK,
	/** IN points will be generated over this interpolant to prompt the slice.
	 * There will be 1 point for each connected component, and the point will be at "center" of each component,
	 * via distance transform*/
	DISTANCE_POINTS
}

/**
 * Generate a SamPrompt from an IntervalView, given a renderState and sequence of prompt styles.
 * promptStyles will be deduplicate, and added in order. If promptStyles is empty or not supplied, BOX will be used.
 *
 * @param promptStyles any of BOX, MASK, POINT
 * @param renderState
 * @return
 */
private fun IntervalView<UnsignedLongType>.getInterpolantBasePrompt(vararg promptStyles: PromptFromInterpolant = arrayOf(BOX), renderState: RenderUnitState? = null): SamPrompt {
	val prompt = SamPrompt()
	val styles = promptStyles.takeUnless { it.isEmpty() } ?: arrayOf(BOX)
	for (style in styles) {
		when(style) {
			BOX -> {
				val (min, max) = getMinMaxIntervalPositions().let { (min, max) ->
					renderState?.run {
						val minInRenderSpace = viewerToRenderPoint(min[0], min[1])
						val maxInRenderSpace = viewerToRenderPoint(max[0], max[1])
						minInRenderSpace to maxInRenderSpace
					} ?: let {
						val minFloats = min[0].toFloat() to min[1].toFloat()
						val maxFloats = max[0].toFloat() to max[1].toFloat()
						minFloats to maxFloats
					}
				}
				val (x1, y1) = min
				val (x2, y2) = max

				prompt.addBox(x1, y1, x2, y2)
			}
			MASK -> LOG.warn { "MASK Prompt style selected, but not yet supported "}
			DISTANCE_POINTS -> {
				prompt.apply {
					getComponentMaxDistancePosition().forEach { (x, y) ->
						val (xFloat, yFloat) = renderState?.viewerToRenderPoint(x, y) ?: (x.toFloat() to y.toFloat())
						addPoint(xFloat, yFloat, SamPointLabel.FOREGROUND)
					}
				}
			}
		}
	}
	return prompt
}

/**
 * Get a SamPrompt for a given interpolant. If a specific [SamAutoInterpolantStyle] is provided,
 * it will be used. By default [SamAutoInterpolantStyle.AUTO] will be used, which aggregates
 * multiple prompts to later be decided during decoding.
 *
 * @param style to prefer for SamAutoInterpolation
 * @param renderState
 * @return
 */
internal fun IntervalView<UnsignedLongType>.getInterpolantPrompt(
	style: SamAutoInterpolantStyle,
	renderState: RenderUnitState
): SamPrompt {
	val prompt = when (style) {
		SamAutoInterpolantStyle.BOX -> getInterpolantBasePrompt(BOX, renderState = renderState)
		SamAutoInterpolantStyle.DISTANCE_POINTS -> getInterpolantBasePrompt(DISTANCE_POINTS, renderState = renderState)
		SamAutoInterpolantStyle.AUTO -> {
			val boxPrompt = getInterpolantBasePrompt(BOX, renderState = renderState)
			val distancePointsPrompt = getInterpolantBasePrompt(DISTANCE_POINTS, renderState = renderState)
			val boxAndDistPrompt = listOf( boxPrompt, distancePointsPrompt)
			MultipleChoicePrompt(boxAndDistPrompt)
		}
	}
	return prompt
}

internal fun IntervalView<UnsignedLongType>.getMinMaxIntervalPositions(): List<DoubleArray> {
	val interval = expand(.1)
	return listOf(
		interval.minAsDoubleArray(),
		interval.maxAsDoubleArray()
	)
}

internal fun IntervalView<UnsignedLongType>.getComponentMaxDistancePosition(): List<DoubleArray> {
	/* find the max point to initialize with */
	val invalidBorderRai = extendValue(Label.INVALID).interval(Intervals.expand(this, 1, 1, 0))
	val distances = ArrayImgs.doubles(*invalidBorderRai.dimensionsAsLongArray())
	val binaryImg = invalidBorderRai.convertRAI(BoolType()) { source, target ->
		target.set((source.get() != Label.INVALID && source.get() != Label.TRANSPARENT))
	}.zeroMin()
	val invertedBinaryImg = binaryImg.convertRAI(BoolType()) { source, target -> target.set(!source.get()) }

	val connectedComponents = ArrayImgs.unsignedInts(*binaryImg.dimensionsAsLongArray())
	ConnectedComponents.labelAllConnectedComponents(
		binaryImg,
		connectedComponents,
		ConnectedComponents.StructuringElement.FOUR_CONNECTED
	)

	DistanceTransform.binaryTransform(invertedBinaryImg, distances, DistanceTransform.DISTANCE_TYPE.EUCLIDIAN)

	val distancePerComponent = mutableMapOf<Int, Pair<Double, LongArray>>()

	var backgroundId = -1;

	val distancesCursor = distances.localizingCursor()
	val ccCursor = connectedComponents.cursor()

	while (distancesCursor.hasNext()) {
		val curDist = distancesCursor.next().get()
		val curPos = distancesCursor.positionAsLongArray()
		val component = ccCursor.next().integer

		val prevEntry = distancePerComponent[component]

		if (prevEntry == null) {
			if (backgroundId == -1 && !binaryImg.getAt(*curPos).get())
				backgroundId = component
			else if (component != backgroundId)
				distancePerComponent[component] = curDist to curPos
			continue
		}
		val (prevDist, _) = prevEntry
		if (curDist > prevDist)
			distancePerComponent[component] = curDist to curPos
	}

	val maxDistPerComponent = distancePerComponent.values.map { (_, position) ->
		DoubleArray(position.size) { idx ->
			position[idx].toDouble() + min(idx)
		}
	}.toList()
	return maxDistPerComponent
}

internal class SamSliceCache : HashMap<Float, SamSliceInfo>() {
	operator fun set(key: Double, value: SamSliceInfo) = put(key.toFloat(), value)
	operator fun get(key: Double) = get(key.toFloat())
	operator fun minusAssign(key: Double) {
		remove(key.toFloat())
	}

	operator fun minusAssign(key: Float) {
		remove(key)
	}

	/* a slice keeps its mask after its entry is replaced or removed; the controller shuts slice masks down */
	private fun SamSliceInfo.shutdownUnlessSliceMask() {
		if (sliceInfo?.mask !== mask)
			mask.shutdown?.run()
	}

	override fun clear() {
		values.forEach { it.shutdownUnlessSliceMask() }
		super.clear()
	}

	override fun remove(key: Float): SamSliceInfo? {
		return super.remove(key)?.also { it.shutdownUnlessSliceMask() }
	}

	override fun remove(key: Float, value: SamSliceInfo): Boolean {
		return if (super.remove(key, value)) {
			value.shutdownUnlessSliceMask()
			true
		} else false
	}

	override fun put(key: Float, value: SamSliceInfo): SamSliceInfo? {
		return super.put(key, value)?.also { it.shutdownUnlessSliceMask() }
	}
}

internal data class SamSliceInfo(val renderState: RenderUnitState, val mask: ViewerMask, var prompt: SamPrompt, var sliceInfo: SliceInfo?, var locked: Boolean = false) {
	val preGenerated get() = sliceInfo == null
	val globalToViewerTransform get() = renderState.transform

	fun updatePrompt(samPrompt: SamPrompt) {
		prompt = samPrompt
	}
}