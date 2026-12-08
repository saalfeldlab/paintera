package org.janelia.saalfeldlab.paintera.control.actions

import bdv.cache.SharedQueue
import kotlinx.coroutines.runBlocking
import net.imglib2.FinalInterval
import net.imglib2.Interval
import net.imglib2.img.cell.CellGrid
import org.janelia.saalfeldlab.labels.blocks.LabelBlockLookup
import org.janelia.saalfeldlab.labels.blocks.LabelBlockLookupKey
import org.janelia.saalfeldlab.labels.blocks.n5.LabelBlockLookupFromN5Relative
import net.imglib2.RandomAccessibleInterval
import net.imglib2.img.array.ArrayImgs
import net.imglib2.type.label.Label
import net.imglib2.type.label.LabelMultisetType
import net.imglib2.type.numeric.integer.AbstractIntegerType
import net.imglib2.type.numeric.integer.UnsignedLongType
import net.imglib2.type.volatiles.VolatileUnsignedLongType
import org.janelia.saalfeldlab.n5.DataType
import org.janelia.saalfeldlab.n5.universe.metadata.axes.Axis
import org.janelia.saalfeldlab.n5.N5Writer
import org.janelia.saalfeldlab.n5.imglib2.N5Utils
import org.janelia.saalfeldlab.n5.universe.StorageFormat
import org.janelia.saalfeldlab.paintera.Paintera
import org.janelia.saalfeldlab.paintera.data.mask.MaskedSource
import org.janelia.saalfeldlab.paintera.data.mask.Masks
import org.janelia.saalfeldlab.paintera.data.n5.CommitCanvasN5
import org.janelia.saalfeldlab.paintera.data.n5.N5DataSource
import org.janelia.saalfeldlab.paintera.state.label.n5.N5BackendLabel
import org.janelia.saalfeldlab.paintera.state.label.n5.N5BackendPainteraDataset
import org.janelia.saalfeldlab.paintera.state.metadata.MetadataUtils
import org.janelia.saalfeldlab.paintera.state.metadata.MultiScaleMetadataState
import org.janelia.saalfeldlab.paintera.state.metadata.N5ContainerState
import org.janelia.saalfeldlab.paintera.state.metadata.PainteraDataMultiscaleMetadataState
import org.janelia.saalfeldlab.paintera.state.metadata.resolution
import org.janelia.saalfeldlab.paintera.state.metadata.translation
import net.imglib2.realtransform.AffineTransform3D
import org.janelia.saalfeldlab.n5.universe.metadata.ome.ngff.NgffSingleScaleAxesMetadata
import org.janelia.saalfeldlab.paintera.testdata.TestData
import org.janelia.saalfeldlab.paintera.testdata.TestData.TestCase
import org.janelia.saalfeldlab.util.n5.metadata.N5PainteraLabelMultiscaleGroup
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.FieldSource
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.Executors
import kotlin.io.path.absolutePathString


class ExportSourceStateTest {

	companion object {

		private val EXPORT_TEST_RESOURCES = Paths.get(ExportSourceStateTest::class.java.getResource("/export_tests")!!.toURI()).toAbsolutePath()

		private val EXPORT_TEST_N5 = "$EXPORT_TEST_RESOURCES/export_test.n5"
		private val EXPORT_TEST_ZARR = "$EXPORT_TEST_RESOURCES/export_test.zarr"
		private val TEMP_TEST_N5 = "$EXPORT_TEST_RESOURCES/tmp.n5"
		private val TEMP_TEST_ZARR = "$EXPORT_TEST_RESOURCES/tmp.zarr"
		private val TEMP_TEST_ZARR3 = "$EXPORT_TEST_RESOURCES/tmp_zarr3.zarr"
		private const val LABEL_MULTISET_DATASET = "paintera_labels"

		/* one representative case per exportable target format (N5, ZARR2, ZARR3); export OME flavor is chosen from the format */
		@JvmField
		val exportFormatCases = TestData.allCases
			.filter { it.format in setOf(StorageFormat.N5, StorageFormat.ZARR2, StorageFormat.ZARR3) }
			.distinctBy { it.format }

		@JvmField
		val zarrExportCases = exportFormatCases.filter { it.format != StorageFormat.N5 }

		/* the source of a >3D dataset renders a 3D slice of it; the export must match the backing dataset instead */
		@JvmField
		val slicedExportCases = TestData.writeableLabelSourceCases
			.filter { it.numDimensions == 5 && it.dataType == TestData.DataType.UINT64 }
			.distinctBy { it.format to it.metadata }

		/* 3D labels over N5, zarr2 and zarr3, single and two scale; the crop test reads every voxel back */
		@JvmField
		val croppedExportCases = TestData.writeableLabelSourceCases
			.filter { it.numDimensions == 3 && it.dataType == TestData.DataType.UINT64 && it.metadata == TestData.Metadata.NONE }
			.distinctBy { Triple(it.format, it.scalePyramid, it.shape.sharded) }

		lateinit var tmpN5: N5Writer
		lateinit var tmpZarr2: N5Writer
		lateinit var tmpZarr3: N5Writer

		@BeforeAll
		@JvmStatic
		fun setup() {
			tmpN5 = Paintera.n5Factory.newWriter(StorageFormat.N5,TEMP_TEST_N5)
			tmpZarr2 = Paintera.n5Factory.newWriter(StorageFormat.ZARR2, TEMP_TEST_ZARR)
			tmpZarr3 = Paintera.n5Factory.newWriter(StorageFormat.ZARR3, TEMP_TEST_ZARR3)
		}

		@AfterAll
		@JvmStatic
		fun cleanup() {
			tmpN5.remove("")
			tmpZarr2.remove("")
			tmpZarr3.remove("")
		}
	}

	/** Export target wiring (location, writer to read back from, storage format) for [format]. */
	private data class ExportTarget(val exportLocation: String, val writer: N5Writer, val storageFormat: StorageFormat?)

	private fun exportTargetFor(format: StorageFormat): ExportTarget = when (format) {
		StorageFormat.N5 -> ExportTarget(TEMP_TEST_N5, tmpN5, null)
		StorageFormat.ZARR2 -> ExportTarget(TEMP_TEST_ZARR, tmpZarr2, StorageFormat.ZARR)
		StorageFormat.ZARR3 -> ExportTarget(TEMP_TEST_ZARR3, tmpZarr3, StorageFormat.ZARR3)
		else -> throw IllegalArgumentException("unsupported export format $format")
	}

	val metadataState = MetadataUtils.createMetadataState(EXPORT_TEST_N5, LABEL_MULTISET_DATASET)!! as PainteraDataMultiscaleMetadataState
	val metadata = metadataState.metadata as N5PainteraLabelMultiscaleGroup
	val labelBackend = N5BackendLabel.createFrom<Nothing, Nothing>(metadataState, Executors.newSingleThreadExecutor()) as N5BackendPainteraDataset

	val source = let {
		val queue = SharedQueue(1)
		val dataSource = N5DataSource<Nothing, Nothing>(metadataState, "export_test", queue, 1)
		val canvasPath = "$TEMP_TEST_N5/cache"
		Masks.maskedSource(dataSource, queue, canvasPath, { canvasPath }, CommitCanvasN5(metadataState), Executors.newSingleThreadExecutor()) as MaskedSource
	}

	fun regenerateExpectedScalarData() = runBlocking {
		listOf(EXPORT_TEST_N5, EXPORT_TEST_ZARR).forEach {
			listOf("s0", "s2").forEach { scaleLevel ->
				newExportState("scalar_export_$scaleLevel", 0).apply {
					exportLocationProperty.value = it
				}.exportSource()!!.join()
			}
		}
	}

	private fun newExportState(dataset: String, scaleLevel: Int, storageFormat: StorageFormat? = null): ExportSourceState {
		val exportState = ExportSourceState().apply {

			backendProperty.set(labelBackend)
			maxIdProperty.set(metadata.maxId!!)
			sourceProperty.set(source)
			scaleLevelProperty.set(scaleLevel)
			dataTypeProperty.set(DataType.UINT8)
			exportLocationProperty.set(TEMP_TEST_N5)
			datasetProperty.set(dataset)
			storageFormatProperty.set(storageFormat)
		}
		return exportState
	}

	private fun regressionTestAtScaleLevel(scaleLevel: Int, exportPath: String, exportWriter: N5Writer, storageFormat: StorageFormat? = null) = runBlocking {
		val expectedImg = N5Utils.open(labelBackend.container, "scalar_export_s$scaleLevel/s$scaleLevel") as RandomAccessibleInterval<AbstractIntegerType<*>>

		newExportState("actual_s$scaleLevel", scaleLevel, storageFormat).apply {
			exportLocationProperty.value = exportPath
		}.exportSource()!!.join()

		val actualImg = N5Utils.open(exportWriter, "actual_s$scaleLevel/s$scaleLevel") as RandomAccessibleInterval<AbstractIntegerType<*>>
		val actualIter = actualImg.view().cursor()
		val expectedIter = expectedImg.view().cursor()
		for (expected in expectedIter) {
			assertEquals(expected.integerLong, actualIter.next().integerLong)
		}
		assertFalse({ actualIter.hasNext() }) { " export source regression failed for s$scaleLevel " }
	}

	@Test
	fun `export equals LabelMultisetType argMax`() {

		runBlocking {
			newExportState("argMaxComparisonTest", 2).exportSource()!!.join()
		}

		val exportedImg = N5Utils.open(tmpN5, "argMaxComparisonTest/s2") as RandomAccessibleInterval<AbstractIntegerType<*>>
		val lmtImg = N5Utils.open<LabelMultisetType>(labelBackend.container, "${labelBackend.dataset}/data/s2")
		val exportIter = exportedImg.view().cursor()
		val lmtIter = lmtImg.view().cursor()
		for (lmt in lmtIter) {
			assertEquals(lmt.argMax().takeUnless { it == Label.INVALID }?: 0L, exportIter.next().integerLong)
		}
		assertFalse { exportIter.hasNext() }
	}

	@ParameterizedTest
	@FieldSource("exportFormatCases")
	fun `export regression at s0 and s2`(testCase: TestCase) {
		val target = exportTargetFor(testCase.format)
		listOf(0, 2).forEach { scaleLevel ->
			regressionTestAtScaleLevel(scaleLevel, target.exportLocation, target.writer, target.storageFormat)
		}
	}

	@ParameterizedTest
	@FieldSource("slicedExportCases")
	fun `export of a sliced source matches the backing dataset`(testCase: TestCase, @TempDir tmp: Path) {
		val writer = TestData.newWriter(testCase, tmp)
		val dimensions = TestData.defaultDimensions(testCase)
		val dataset = TestData.createRaw(writer, testCase, "labels", dimensions) { scaleDataset, scaleDimensions, scaleIndex ->
			if (scaleIndex == 0)
				fillWithLabels(writer, scaleDataset, scaleDimensions)
		}

		val metadataState = MetadataUtils.createMetadataState(N5ContainerState(writer), dataset)!!.also { it.isLabel = true }
		val queue = SharedQueue(1)
		val executor = Executors.newSingleThreadExecutor()
		val backend = N5BackendLabel.createFrom<UnsignedLongType, VolatileUnsignedLongType>(metadataState, executor)
		val dataSource = N5DataSource<UnsignedLongType, VolatileUnsignedLongType>(metadataState, "labels", queue, 0)
		val canvasDir = tmp.resolve("canvas").absolutePathString()
		val masked = Masks.maskedSource(dataSource, queue, canvasDir, { canvasDir }, CommitCanvasN5(metadataState), executor) as MaskedSource

		val exportLocation = tmp.resolve("export.n5").absolutePathString()
		val exportState = ExportSourceState().apply {
			backendProperty.set(backend)
			sourceProperty.set(masked)
			scaleLevelProperty.set(0)
			dataTypeProperty.set(DataType.UINT64)
			segmentFragmentMappingProperty.set(false)
			exportLocationProperty.set(exportLocation)
			datasetProperty.set("exported")
		}

		var exportFailure: Throwable? = null
		runBlocking {
			val job = exportState.exportSource()!!
			/* join() does not rethrow, and an unwritten export reads back as zeros, which would pass the comparison */
			job.invokeOnCompletion { cause -> exportFailure = cause }
			job.join()
		}
		assertNull(exportFailure) { "export failed for $testCase: $exportFailure" }

		val exportWriter = Paintera.n5Factory.newWriter(exportLocation)
		val exported = N5Utils.open<UnsignedLongType>(exportWriter, "exported/s0")
		val expected = N5Utils.open<UnsignedLongType>(writer, "$dataset/s0".takeIf { writer.datasetExists("$dataset/s0") } ?: dataset)

		assertArrayEquals(dimensions, exported.dimensionsAsLongArray()) { "export should keep every dimension for $testCase" }
		val exportedCursor = exported.view().cursor()
		for (expectedValue in expected.view().cursor().asSequence()) {
			assertEquals(expectedValue.integerLong, exportedCursor.next().integerLong) { "exported value for $testCase" }
		}

		val exportedMetadata = MetadataUtils.createMetadataState(N5ContainerState(exportWriter), "exported")
		assertNotNull(exportedMetadata) { "exported metadata should re-open for $testCase" }
		assertEquals(dimensions.size, exportedMetadata!!.datasetAttributes.numDimensions) { "exported metadata dimensions for $testCase" }
		exportWriter.remove("")
	}

	@ParameterizedTest
	@FieldSource("croppedExportCases")
	fun `export of a cropped source is the crop with its offset`(testCase: TestCase, @TempDir tmp: Path) {
		val writer = TestData.newWriter(testCase, tmp)
		val dimensions = TestData.defaultDimensions(testCase)
		val dataset = TestData.createRaw(writer, testCase, "labels", dimensions, resolution = doubleArrayOf(4.0, 4.0, 40.0), offset = doubleArrayOf(100.0, 200.0, 300.0)) { scaleDataset, scaleDimensions, scaleIndex ->
			if (scaleIndex == 0)
				fillWithLabels(writer, scaleDataset, scaleDimensions)
		}
		val s0 = "$dataset/s0".takeIf { writer.datasetExists("$dataset/s0") } ?: dataset

		/* not block aligned on either side */
		val crop = FinalInterval(longArrayOf(13, 7, 21), longArrayOf(70, 61, 55))
		val metadataState = MetadataUtils.createMetadataState(N5ContainerState(writer), dataset)!!.also {
			it.isLabel = true
			it.xyzView.setCropInterval(crop)
		}
		val sourceResolution = metadataState.resolution
		val sourceTranslation = metadataState.translation
		val queue = SharedQueue(1)
		val executor = Executors.newSingleThreadExecutor()
		val backend = N5BackendLabel.createFrom<UnsignedLongType, VolatileUnsignedLongType>(metadataState, executor)
		val dataSource = N5DataSource<UnsignedLongType, VolatileUnsignedLongType>(metadataState, "labels", queue, 0)
		val canvasDir = tmp.resolve("canvas").absolutePathString()
		val masked = Masks.maskedSource(dataSource, queue, canvasDir, { canvasDir }, CommitCanvasN5(metadataState), executor) as MaskedSource

		val exportLocation = tmp.resolve("export.n5").absolutePathString()
		val exportState = ExportSourceState().apply {
			backendProperty.set(backend)
			sourceProperty.set(masked)
			scaleLevelProperty.set(0)
			dataTypeProperty.set(DataType.UINT64)
			segmentFragmentMappingProperty.set(false)
			exportLocationProperty.set(exportLocation)
			datasetProperty.set("exported")
		}
		var exportFailure: Throwable? = null
		runBlocking {
			val job = exportState.exportSource()!!
			job.invokeOnCompletion { cause -> exportFailure = cause }
			job.join()
		}
		assertNull(exportFailure) { "export failed for $testCase: $exportFailure" }

		val exportWriter = Paintera.n5Factory.newWriter(exportLocation)
		val exported = N5Utils.open<UnsignedLongType>(exportWriter, "exported/s0")
		val expected = N5Utils.open<UnsignedLongType>(writer, s0)
		assertArrayEquals(crop.dimensionsAsLongArray(), exported.dimensionsAsLongArray()) { "the export is the crop's size for $testCase" }

		val expectedAccess = expected.randomAccess()
		val cursor = exported.localizingCursor()
		val position = LongArray(3)
		while (cursor.hasNext()) {
			val value = cursor.next()
			cursor.localize(position)
			for (d in 0 until 3)
				position[d] += crop.min(d)
			expectedAccess.setPosition(position)
			assertEquals(expectedAccess.get().integerLong, value.integerLong) { "exported voxel at ${position.toList()} for $testCase" }
		}

		val exportedMetadata = MetadataUtils.createMetadataState(N5ContainerState(exportWriter), "exported")!!
		assertArrayEquals(sourceResolution, exportedMetadata.resolution, 1e-9) { "resolution for $testCase" }
		val expectedTranslation = DoubleArray(3) { sourceTranslation[it] + crop.min(it) * sourceResolution[it] }
		assertArrayEquals(expectedTranslation, exportedMetadata.translation, 1e-9) { "translation moves to the crop's min for $testCase" }
		exportWriter.remove("")

		/* with the toggle off the crop is ignored: the whole source, its own translation */
		exportState.exportCropProperty.set(false)
		runBlocking { exportState.exportSource()!!.join() }
		val wholeWriter = Paintera.n5Factory.newWriter(exportLocation)
		assertArrayEquals(dimensions, N5Utils.open<UnsignedLongType>(wholeWriter, "exported/s0").dimensionsAsLongArray()) { "the whole source for $testCase" }
		assertArrayEquals(sourceTranslation, MetadataUtils.createMetadataState(N5ContainerState(wholeWriter), "exported")!!.translation, 1e-9) { "the source translation for $testCase" }
		wholeWriter.remove("")
	}

	@ParameterizedTest
	@FieldSource("croppedExportCases")
	fun `an overridden resolution and translation reach the source, backend and export`(testCase: TestCase, @TempDir tmp: Path) {
		val writer = TestData.newWriter(testCase, tmp)
		val dimensions = TestData.defaultDimensions(testCase)
		val dataset = TestData.createRaw(writer, testCase, "labels", dimensions, resolution = doubleArrayOf(4.0, 4.0, 40.0), offset = doubleArrayOf(100.0, 200.0, 300.0)) { scaleDataset, scaleDimensions, scaleIndex ->
			if (scaleIndex == 0)
				fillWithLabels(writer, scaleDataset, scaleDimensions)
		}
		val metadataState = MetadataUtils.createMetadataState(N5ContainerState(writer), dataset)!!.also { it.isLabel = true }
		/* some test datasets ignore the requested resolution and offset, so override relative to what was read */
		val expectedResolution = metadataState.resolution.also { it[0] = 8.0; it[2] = 25.0 }
		val expectedTranslation = metadataState.translation.also { it[1] = -3.5 }
		metadataState.updateTransform(resolution = expectedResolution, translation = expectedTranslation)
		metadataState.axes = metadataState.axes.map { axis -> Axis(axis.type, axis.name, "micrometer", false) }.toTypedArray()
		assertArrayEquals(expectedResolution, metadataState.resolution, 1e-9) { "state resolution for $testCase" }
		assertArrayEquals(expectedTranslation, metadataState.translation, 1e-9) { "state translation for $testCase" }

		val queue = SharedQueue(1)
		val executor = Executors.newSingleThreadExecutor()
		val backend = N5BackendLabel.createFrom<UnsignedLongType, VolatileUnsignedLongType>(metadataState, executor)
		assertArrayEquals(expectedResolution, backend.resolution, 1e-9) { "backend resolution for $testCase" }
		assertArrayEquals(expectedTranslation, backend.translation, 1e-9) { "backend translation for $testCase" }

		val dataSource = N5DataSource<UnsignedLongType, VolatileUnsignedLongType>(metadataState, "labels", queue, 0)
		val s0ToGlobal = AffineTransform3D().also { dataSource.getSourceTransform(0, 0, it) }
		assertArrayEquals(expectedResolution, doubleArrayOf(s0ToGlobal.get(0, 0), s0ToGlobal.get(1, 1), s0ToGlobal.get(2, 2)), 1e-9) { "source scale for $testCase" }
		assertArrayEquals(expectedTranslation, s0ToGlobal.translation, 1e-9) { "source translation for $testCase" }

		val canvasDir = tmp.resolve("canvas").absolutePathString()
		val masked = Masks.maskedSource(dataSource, queue, canvasDir, { canvasDir }, CommitCanvasN5(metadataState), executor) as MaskedSource
		val exportLocation = tmp.resolve("export.n5").absolutePathString()
		val exportState = ExportSourceState().apply {
			backendProperty.set(backend)
			sourceProperty.set(masked)
			scaleLevelProperty.set(0)
			dataTypeProperty.set(DataType.UINT64)
			segmentFragmentMappingProperty.set(false)
			exportLocationProperty.set(exportLocation)
			datasetProperty.set("exported")
		}
		var exportFailure: Throwable? = null
		runBlocking {
			val job = exportState.exportSource()!!
			job.invokeOnCompletion { cause -> exportFailure = cause }
			job.join()
		}
		assertNull(exportFailure) { "export failed for $testCase: $exportFailure" }

		val exportWriter = Paintera.n5Factory.newWriter(exportLocation)
		val exportedMetadata = MetadataUtils.createMetadataState(N5ContainerState(exportWriter), "exported")!!
		assertArrayEquals(expectedResolution, exportedMetadata.resolution, 1e-9) { "exported resolution for $testCase" }
		assertArrayEquals(expectedTranslation, exportedMetadata.translation, 1e-9) { "exported translation for $testCase" }
		assertEquals(List(3) { "micrometer" }, exportedMetadata.axes.take(3).map { it.unit }) { "exported units for $testCase" }
		exportWriter.remove("")
	}

	@ParameterizedTest
	@FieldSource("croppedExportCases")
	fun `swapped axis roles are exported with the source order resolution and translation`(testCase: TestCase, @TempDir tmp: Path) {
		val writer = TestData.newWriter(testCase, tmp)
		val dimensions = TestData.defaultDimensions(testCase)
		val dataset = TestData.createRaw(writer, testCase, "labels", dimensions) { scaleDataset, scaleDimensions, scaleIndex ->
			if (scaleIndex == 0)
				fillWithLabels(writer, scaleDataset, scaleDimensions)
		}
		val metadataState = MetadataUtils.createMetadataState(N5ContainerState(writer), dataset)!!.also { it.isLabel = true }
		metadataState.updateTransform(resolution = doubleArrayOf(2.0, 3.0, 5.0), translation = doubleArrayOf(7.0, 11.0, 13.0))
		val unswappedResolution = metadataState.resolution

		/* x and z trade roles, so the same source values read as different canonical ones */
		val swappedAxes = metadataState.axes.map { axis ->
			val name = when (axis.name) {
				"x" -> "z"
				"z" -> "x"
				else -> axis.name
			}
			Axis(axis.type, name, axis.unit, false)
		}.toTypedArray()
		metadataState.axes = swappedAxes
		val expectedResolution = metadataState.resolution
		val expectedTranslation = metadataState.translation
		assertFalse(unswappedResolution.contentEquals(expectedResolution)) { "swapping x and z must change the canonical resolution for $testCase" }

		val queue = SharedQueue(1)
		val executor = Executors.newSingleThreadExecutor()
		val backend = N5BackendLabel.createFrom<UnsignedLongType, VolatileUnsignedLongType>(metadataState, executor)
		val dataSource = N5DataSource<UnsignedLongType, VolatileUnsignedLongType>(metadataState, "labels", queue, 0)
		val canvasDir = tmp.resolve("canvas").absolutePathString()
		val masked = Masks.maskedSource(dataSource, queue, canvasDir, { canvasDir }, CommitCanvasN5(metadataState), executor) as MaskedSource
		val exportLocation = tmp.resolve("export.n5").absolutePathString()
		val exportState = ExportSourceState().apply {
			backendProperty.set(backend)
			sourceProperty.set(masked)
			scaleLevelProperty.set(0)
			dataTypeProperty.set(DataType.UINT64)
			segmentFragmentMappingProperty.set(false)
			exportLocationProperty.set(exportLocation)
			datasetProperty.set("exported")
		}
		var exportFailure: Throwable? = null
		runBlocking {
			val job = exportState.exportSource()!!
			job.invokeOnCompletion { cause -> exportFailure = cause }
			job.join()
		}
		assertNull(exportFailure) { "export failed for $testCase: $exportFailure" }

		val exportWriter = Paintera.n5Factory.newWriter(exportLocation)
		val exportedMetadata = MetadataUtils.createMetadataState(N5ContainerState(exportWriter), "exported")!!
		assertEquals(swappedAxes.map { it.name }, exportedMetadata.axes.map { it.name }) { "exported axis roles for $testCase" }
		assertArrayEquals(expectedResolution, exportedMetadata.resolution, 1e-9) { "exported resolution for $testCase" }
		assertArrayEquals(expectedTranslation, exportedMetadata.translation, 1e-9) { "exported translation for $testCase" }
		exportWriter.remove("")
	}

	@ParameterizedTest
	@FieldSource("croppedExportCases")
	fun `export of selected labels writes only those labels through the block lookup`(testCase: TestCase, @TempDir tmp: Path) {
		val writer = TestData.newWriter(testCase, tmp)
		val dimensions = TestData.defaultDimensions(testCase)
		val dataset = TestData.createRaw(writer, testCase, "labels", dimensions)
		val s0 = "$dataset/s0".takeIf { writer.datasetExists("$dataset/s0") } ?: dataset
		val blockSize = writer.getDatasetAttributes(s0).blockSize
		val blockGrid = CellGrid(dimensions, blockSize)
		val numBlocks = blockGrid.gridDimensions.reduce { acc, dim -> acc * dim }

		val labelAt = { position: LongArray ->
			val blockPosition = LongArray(3) { position[it] / blockSize[it] }
			1L + 2 * blockGrid.getCellGridIndexFlat(blockPosition) + (position[0] % 2)
		}
		val labels = ArrayImgs.unsignedLongs(*dimensions)
		val labelsCursor = labels.localizingCursor()
		val position = LongArray(3)
		while (labelsCursor.hasNext()) {
			labelsCursor.fwd()
			labelsCursor.localize(position)
			labelsCursor.get().set(labelAt(position))
		}
		N5Utils.saveBlock(labels, writer, s0, writer.getDatasetAttributes(s0))

		val lookup = object : LabelBlockLookup {
			override fun getType() = "TEST"

			override fun read(key: LabelBlockLookupKey): Array<Interval> {
				val blockIndex = (key.id - 1) / 2
				if (key.id < 1 || blockIndex >= numBlocks)
					return emptyArray()
				val blockMin = LongArray(3)
				val blockMax = LongArray(3)
				blockGrid.getCellInterval(LongArray(3).also { blockGrid.getCellGridPositionFlat(blockIndex, it) }, blockMin, blockMax)
				return arrayOf(FinalInterval(blockMin, blockMax))
			}

			override fun write(key: LabelBlockLookupKey, vararg intervals: Interval) = Unit
		}

		val firstSelectedBlock = blockGrid.getCellGridIndexFlat(longArrayOf(1, 1, 1))
		val secondSelectedBlock = blockGrid.getCellGridIndexFlat(LongArray(3) { 2L.coerceAtMost(blockGrid.gridDimension(it) - 1) })
		val selectedLabels = longArrayOf(1L + 2 * firstSelectedBlock, 1L + 2 * secondSelectedBlock + 1)
		val selected = selectedLabels.toSet()

		val metadataState = MetadataUtils.createMetadataState(N5ContainerState(writer), dataset)!!.also { it.isLabel = true }
		val queue = SharedQueue(1)
		val executor = Executors.newSingleThreadExecutor()
		val backend = N5BackendLabel.createFrom<UnsignedLongType, VolatileUnsignedLongType>(metadataState, executor)
		val dataSource = N5DataSource<UnsignedLongType, VolatileUnsignedLongType>(metadataState, "labels", queue, 0)
		val canvasDir = tmp.resolve("canvas").absolutePathString()
		val masked = Masks.maskedSource(dataSource, queue, canvasDir, { canvasDir }, CommitCanvasN5(metadataState), executor) as MaskedSource

		val alignedCrop = FinalInterval(
			LongArray(3) { blockSize[it].toLong() },
			LongArray(3) { (3L * blockSize[it] - 1).coerceAtMost(dimensions[it] - 1) }
		)
		val unalignedCrop = FinalInterval(longArrayOf(13, 7, 21), longArrayOf(70, 61, 55))
		val exportLocation = tmp.resolve("export.n5").absolutePathString()

		listOf<Pair<String, Interval?>>("whole" to null, "aligned" to alignedCrop, "unaligned" to unalignedCrop).forEach { (name, crop) ->
			metadataState.xyzView.setCropInterval(crop)
			val exportState = ExportSourceState().apply {
				backendProperty.set(backend)
				sourceProperty.set(masked)
				labelBlockLookupProperty.set(lookup)
				scaleLevelProperty.set(0)
				dataTypeProperty.set(DataType.UINT64)
				segmentFragmentMappingProperty.set(false)
				exportCropProperty.set(crop != null)
				exportLabelsProperty.set(selectedLabels)
				exportLocationProperty.set(exportLocation)
				datasetProperty.set("exported_$name")
			}
			var exportFailure: Throwable? = null
			runBlocking {
				val job = exportState.exportSource()!!
				job.invokeOnCompletion { cause -> exportFailure = cause }
				job.join()
			}
			assertNull(exportFailure) { "$name export failed for $testCase: $exportFailure" }

			val exportWriter = Paintera.n5Factory.newWriter(exportLocation)
			val exported = N5Utils.open<UnsignedLongType>(exportWriter, "exported_$name/s0")
			val offset = LongArray(3) { crop?.min(it) ?: 0L }
			val cursor = exported.localizingCursor()
			val exportedPosition = LongArray(3)
			val sourcePosition = LongArray(3)
			var nonZero = 0
			while (cursor.hasNext()) {
				val value = cursor.next().integerLong
				cursor.localize(exportedPosition)
				for (d in 0 until 3)
					sourcePosition[d] = exportedPosition[d] + offset[d]
				val expected = labelAt(sourcePosition).takeIf { it in selected } ?: 0L
				assertEquals(expected, value) { "$name export voxel at ${sourcePosition.toList()} for $testCase" }
				if (value != 0L)
					nonZero++
			}
			assertTrue(nonZero > 0) { "the $name export contains the selected labels for $testCase" }
			exportWriter.remove("")
		}
	}

	@Test
	fun `export of selected labels through the real block lookup matches the filtered full export`() = runBlocking {
		val lookup = LabelBlockLookupFromN5Relative("label-to-block-mapping/s%d", 3).apply {
			setRelativeTo(metadataState.writer!!, LABEL_MULTISET_DATASET)
		}
		val exportWriter = tmpN5

		fun exportToDataset(dataset: String, labels: LongArray?, mapFragmentToSegment: Boolean) {
			ExportSourceState().apply {
				backendProperty.set(labelBackend)
				maxIdProperty.set(metadata.maxId!!)
				sourceProperty.set(source)
				labelBlockLookupProperty.set(lookup)
				scaleLevelProperty.set(0)
				dataTypeProperty.set(DataType.UINT64)
				segmentFragmentMappingProperty.set(mapFragmentToSegment)
				exportLabelsProperty.set(labels)
				exportLocationProperty.set(TEMP_TEST_N5)
				datasetProperty.set(dataset)
			}.exportSource()!!.let { runBlocking { it.join() } }
		}

		fun read(dataset: String): Map<List<Long>, Long> {
			val img = N5Utils.open<UnsignedLongType>(exportWriter, "$dataset/s0")
			val values = HashMap<List<Long>, Long>()
			val cursor = img.localizingCursor()
			val position = LongArray(img.numDimensions())
			while (cursor.hasNext()) {
				val value = cursor.next().integerLong
				cursor.localize(position)
				values[position.toList()] = value
			}
			return values
		}

		listOf(true, false).forEach { mapFragmentToSegment ->
			val suffix = if (mapFragmentToSegment) "segments" else "fragments"
			exportToDataset("full_$suffix", null, mapFragmentToSegment)
			val full = read("full_$suffix")
			val distinctLabels = full.values.filter { it != 0L }.distinct().sorted()
			assertTrue(distinctLabels.size > 1) { "the fixture has more than one label" }

			val selections = mapOf(
				"all labels" to distinctLabels,
				"every other label" to distinctLabels.filterIndexed { index, _ -> index % 2 == 0 },
				"a single label" to distinctLabels.take(1),
			)
			selections.forEach { (name, selection) ->
				val selected = selection.toSet()
				val subsetDataset = "subset_${suffix}_${name.replace(' ', '_')}"
				exportToDataset(subsetDataset, selection.toLongArray(), mapFragmentToSegment)
				val subset = read(subsetDataset)
				assertEquals(full.keys, subset.keys) { "$name ($suffix): subset covers the same voxels" }
				val missing = full.entries.count { (position, value) -> value in selected && subset[position] != value }
				val extra = subset.entries.count { (position, value) -> value != 0L && full[position] != value }
				assertEquals(0, missing) { "$name ($suffix): selected voxels missing from the subset export" }
				assertEquals(0, extra) { "$name ($suffix): voxels in the subset export that are not selected" }
				val unselectedWritten = subset.values.count { it != 0L && it !in selected }
				assertEquals(0, unselectedWritten) { "$name ($suffix): unselected labels written" }
			}
		}
	}

	/** Fill [dataset] with a repeating pattern of label ids, so the export has something to match. */
	private fun fillWithLabels(writer: N5Writer, dataset: String, dimensions: LongArray) {
		val labels = ArrayImgs.unsignedLongs(*dimensions)
		labels.view().flatIterable().cursor().let { cursor ->
			var index = 0L
			while (cursor.hasNext())
				cursor.next().set(index++ % 7)
		}
		N5Utils.saveBlock(labels, writer, dataset, writer.getDatasetAttributes(dataset))
	}

	@ParameterizedTest
	@FieldSource("zarrExportCases")
	fun `exports OME-NGFF metadata`(testCase: TestCase) {
		val target = exportTargetFor(testCase.format)
		runBlocking {
			newExportState("ngff_export", 0, target.storageFormat).apply {
				exportLocationProperty.value = target.exportLocation
			}.exportSource()!!.join()
		}

		val metadataState = MetadataUtils.createMetadataState(N5ContainerState(target.writer), "ngff_export")
		assertNotNull(metadataState) { "exported OME-NGFF metadata should re-open for ${testCase.format}" }
		assertTrue(metadataState is MultiScaleMetadataState) { "OME-NGFF export should re-open as multiscale for ${testCase.format}" }
		/* re-opening as *any* parseable metadata is not enough; verify it is genuinely OME-NGFF */
		val highestRes = (metadataState as MultiScaleMetadataState).highestResMetadata
		assertTrue(highestRes is NgffSingleScaleAxesMetadata) {
			"export should produce OME-NGFF metadata for ${testCase.format} but got ${highestRes::class.simpleName}"
		}
	}

}