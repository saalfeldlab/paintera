package org.janelia.saalfeldlab.paintera.data.n5

import bdv.cache.SharedQueue
import com.google.gson.GsonBuilder
import gnu.trove.map.TLongObjectMap
import gnu.trove.map.hash.TLongObjectHashMap
import gnu.trove.set.TLongSet
import gnu.trove.set.hash.TLongHashSet
import io.github.oshai.kotlinlogging.KotlinLogging
import net.imglib2.Interval
import net.imglib2.RandomAccessibleInterval
import net.imglib2.algorithm.util.Grids
import net.imglib2.cache.img.*
import net.imglib2.img.array.ArrayImgs
import net.imglib2.img.cell.CellGrid
import net.imglib2.type.label.Label
import net.imglib2.type.label.LabelMultisetType
import net.imglib2.type.numeric.integer.UnsignedLongType
import net.imglib2.type.volatiles.VolatileUnsignedLongType
import net.imglib2.util.IntervalIndexer
import net.imglib2.util.Intervals
import net.imglib2.view.Views
import org.janelia.saalfeldlab.labels.blocks.LabelBlockLookup
import org.janelia.saalfeldlab.labels.blocks.LabelBlockLookupAdapter
import org.janelia.saalfeldlab.labels.blocks.LabelBlockLookupKey
import org.janelia.saalfeldlab.labels.blocks.n5.LabelBlockLookupFromN5Relative
import org.janelia.saalfeldlab.labels.downsample.WinnerTakesAll
import org.janelia.saalfeldlab.n5.*
import org.janelia.saalfeldlab.n5.imglib2.N5LabelMultisets
import org.janelia.saalfeldlab.n5.imglib2.N5Utils
import org.janelia.saalfeldlab.n5.universe.StorageFormat
import org.janelia.saalfeldlab.paintera.Paintera
import net.imglib2.FinalInterval
import org.janelia.saalfeldlab.paintera.data.mask.MaskInfo
import org.janelia.saalfeldlab.paintera.data.mask.MaskedSource
import org.janelia.saalfeldlab.paintera.data.mask.Masks
import org.janelia.saalfeldlab.paintera.data.toXyzBlocks
import org.janelia.saalfeldlab.paintera.data.xyzViewOrNull
import org.janelia.saalfeldlab.paintera.state.metadata.MetadataState
import org.janelia.saalfeldlab.paintera.state.metadata.MetadataUtils.Companion.createMetadataState
import org.janelia.saalfeldlab.paintera.state.metadata.MultiScaleMetadataState
import org.janelia.saalfeldlab.paintera.state.metadata.N5ContainerState
import org.janelia.saalfeldlab.paintera.testdata.TestData
import org.janelia.saalfeldlab.paintera.testdata.TestData.DataType
import org.janelia.saalfeldlab.paintera.testdata.TestData.TestCase
import org.janelia.saalfeldlab.util.n5.N5Helpers
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.janelia.saalfeldlab.n5.universe.metadata.axes.Axis
import org.janelia.saalfeldlab.util.n5.N5Data
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.FieldSource
import java.nio.file.Path
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.stream.IntStream
import java.util.stream.Stream
import kotlin.io.path.absolutePathString

@TestInstance(PER_CLASS)
class CommitCanvasN5Test {

	/* label multisets and the paintera-data label format are N5-only at the moment */
	val labelMultisetCommitCases = TestData.n5LabelMultiset.filter { it.numDimensions == 3 }

	/* committing needs a writable label dataset; these standard 3D cases exercise the (now unified) native commit over
	 * every storage layout, including sharded zarr3 (verified passing since 8bc2ab47f). >3D is covered by testNDNative* */
	val scalarCommitCases = TestData.allCases.filter { it.dataType == DataType.UINT64 && it.numDimensions == 3 }
	val n5ScalarCommitCases = scalarCommitCases.filter { it.format == StorageFormat.N5 }

	/* ensure the label block lookup and unique labels are consistent and valid after a commit */
	val commitDiffConsistencyCases = (TestData.n5LabelMultiset + n5ScalarCommitCases).filter {
		it.numDimensions == 3 && it.scalePyramid == TestData.ScalePyramid.Single && it.metadata == TestData.Metadata.NONE
	}

	/* commit to zarr3 at every dimensionality, sharded + unsharded (uint64, NONE metadata). ScalePyramid is
	 * irrelevant here because the test helpers build the dataset structure directly, so we pin it to Single to
	 * avoid duplicate cases. */
	val zarr3AllDimCommitCases = TestData.allCases.filter {
		it.format == StorageFormat.ZARR3 && it.dataType == DataType.UINT64 &&
			it.metadata == TestData.Metadata.NONE && it.scalePyramid == TestData.ScalePyramid.Single
	}

	/* a real canvas is always 3D (the source is sliced to 3D); the full-canvas helpers only model that for 3D data */
	val zarr3ThreeDimCommitCases = zarr3AllDimCommitCases.filter { it.numDimensions == 3 }

	/* the >3D subset, for the nD full-canvas commit (and the realistic open-then-commit flow) */
	val zarr3HighDimCommitCases = zarr3AllDimCommitCases.filter { it.numDimensions > 3 }

	/* the realistic flow: open a sharded label, mask it, commit. the masked source sizes its canvas from the carried
	 * grid, which for sharded data must be the shard block size the commit expects (not the inner chunk) */
	val shardedMaskedCommitCases = zarr3AllDimCommitCases.filter { it.sharded && it.numDimensions in 3..4 }

	/* >3D single-scale label-multiset (N5-only) for the native nD commit path */
	val ndMultisetCommitCases = TestData.n5LabelMultiset.filter {
		it.numDimensions > 3 && it.scalePyramid == TestData.ScalePyramid.Single && it.metadata == TestData.Metadata.NONE
	}

	/* >3D multi-scale uint64 for the native nD commit path (per-slice spatial downsample) */
	val ndMultiscaleCommitCases = TestData.n5Scalar.filter {
		it.dataType == DataType.UINT64 && it.numDimensions > 3 && it.scalePyramid == TestData.ScalePyramid.Multi
	}

	private val queue = SharedQueue(1)
	/* multi-threaded: propagateMask submits downsample sub-tasks to this same executor and waits, so a single thread deadlocks */
	private val executor = Executors.newFixedThreadPool(4)

	private data class CanvasAndContainer(val canvas: CachedCellImg<UnsignedLongType, *>, val container: N5ContainerState, val testCase: TestCase)

	@BeforeAll
	fun setupN5Factory() {

		val builder = GsonBuilder()
		builder.registerTypeHierarchyAdapter(LabelBlockLookup::class.java, LabelBlockLookupAdapter.getJsonAdapter());
		Paintera.n5Factory.gsonBuilder(builder)
	}

	@ParameterizedTest
	@FieldSource("labelMultisetCommitCases")
	fun testSingleScaleLabelMultisetCommit(testCase: TestCase, @TempDir tmp: Path) = testSingleScale(
		getCanvasAndContainer(tmp, testCase),
		"single-scale-label-multisets",
		{ n5, dataset -> N5LabelMultisets.openLabelMultiset(n5, dataset) },
		{ c: UnsignedLongType, l: LabelMultisetType -> assertMultisetType(c, l) },
		MULTISET_ATTRIBUTE
	)

	@ParameterizedTest
	@FieldSource("labelMultisetCommitCases")
	fun testMultiScaleLabelMultisetCommit(testCase: TestCase, @TempDir tmp: Path) = testMultiScale(
		getCanvasAndContainer(tmp, testCase),
		"multi-scale-label-multisets",
		{ n5, dataset -> N5LabelMultisets.openLabelMultiset(n5, dataset) },
		{ c: UnsignedLongType, l: LabelMultisetType -> assertMultisetType(c, l) },
		MULTISET_ATTRIBUTE
	)

	@ParameterizedTest
	@FieldSource("labelMultisetCommitCases")
	fun testPainteraLabelMultisetCommit(testCase: TestCase, @TempDir tmp: Path) = testPainteraData(
		getCanvasAndContainer(tmp, testCase),
		"paintera-label-multisets",
		{ n5, dataset -> N5LabelMultisets.openLabelMultiset(n5, dataset) },
		{ c: UnsignedLongType, l: LabelMultisetType -> assertMultisetType(c, l) },
		MULTISET_ATTRIBUTE,
		intArrayOf(2, 2, 3)
	)

	@ParameterizedTest
	@FieldSource("scalarCommitCases")
	fun testSingleScaleUint64Commit(testCase: TestCase, @TempDir tmp: Path) = testSingleScale(
		getCanvasAndContainer(tmp, testCase),
		"single-scale-uint64",
		{ n5, dataset -> N5Utils.open(n5, dataset) },
		{ c: UnsignedLongType, l: UnsignedLongType -> assertEquals(if (isInvalid(c)) 0 else c.integerLong, l.integerLong) }
	)

	@ParameterizedTest
	@FieldSource("scalarCommitCases")
	fun testMultiScaleUint64Commit(testCase: TestCase, @TempDir tmp: Path) = testMultiScale(
		getCanvasAndContainer(tmp, testCase),
		"multi-scale-uint64",
		{ n5, dataset -> N5Utils.open(n5, dataset) },
		{ c: UnsignedLongType, l: UnsignedLongType -> assertEquals(if (isInvalid(c)) 0 else c.integerLong, l.integerLong) }
	)

	@ParameterizedTest
	@FieldSource("scalarCommitCases")
	fun testMultiScaleDownsampleUint64Commit(testCase: TestCase, @TempDir tmp: Path) = testMultiScaleDownsample(
		getCanvasAndContainer(tmp, testCase),
		"multi-scale-downsample-uint64",
		intArrayOf(2, 2, 2)
	)

	@ParameterizedTest
	@FieldSource("zarr3ThreeDimCommitCases")
	fun testZarr3SingleScaleCommit3D(testCase: TestCase, @TempDir tmp: Path) = testSingleScale(
		getCanvasAndContainer(tmp, testCase),
		"zarr3-single-uint64",
		{ n5, dataset -> N5Utils.open(n5, dataset) },
		{ c: UnsignedLongType, l: UnsignedLongType -> assertEquals(if (isInvalid(c)) 0 else c.integerLong, l.integerLong) }
	)

	@ParameterizedTest
	@FieldSource("zarr3ThreeDimCommitCases")
	fun testZarr3MultiScaleCommit3D(testCase: TestCase, @TempDir tmp: Path) = testMultiScale(
		getCanvasAndContainer(tmp, testCase),
		"zarr3-multi-uint64",
		{ n5, dataset -> N5Utils.open(n5, dataset) },
		{ c: UnsignedLongType, l: UnsignedLongType -> assertEquals(if (isInvalid(c)) 0 else c.integerLong, l.integerLong) }
	)

	/**
	 * End-to-end of the exact flow a user hits: open a sharded label through the real source path, wrap it as a
	 * masked source, and commit. The masked source sizes its canvas from {@code source.getGrid} (the carried grid);
	 * for sharded data that must be the shard block size the commit derives from the dataset attributes, not the inner
	 * chunk the volatile cell image reports - otherwise the commit's grid-compatibility check rejects the canvas.
	 */
	@ParameterizedTest
	@FieldSource("shardedMaskedCommitCases")
	fun testOpenShardedLabelMaskAndCommit(testCase: TestCase, @TempDir tmp: Path) {
		val writer = TestData.newWriter(testCase, tmp)
		val container = N5ContainerState(writer)
		val datasetDimensions = TestData.defaultDimensions(testCase)
		val dataset = TestData.createRaw(writer, testCase, "sharded-label", datasetDimensions)

		val groundTruth = knownData(datasetDimensions)
		N5Utils.saveBlock(groundTruth, writer, dataset, writer.getDatasetAttributes(dataset))

		val metadataState = createMetadataState(container, dataset)!!.also { it.isLabel = true }
		val dataSource = N5DataSource<UnsignedLongType, VolatileUnsignedLongType>(metadataState, "sharded-label", queue, 0)
		val canvasDir = tmp.resolve("canvas").absolutePathString()
		val masked = Masks.maskedSource(dataSource, queue, canvasDir, { canvasDir }, CommitCanvasN5(metadataState), executor)
		assertTrue(masked is MaskedSource<*, *>) { "sharded label should be masked for $testCase" }

		/* the masked source's carried grid must report the shard block size (not the inner chunk the volatile cell
		 * image reports), so its nD canvas matches the dataset grid the commit checks against */
		val attributes = writer.getDatasetAttributes(dataset)
		val carriedSpatialCells = IntArray(masked.getGrid(0).numDimensions()).also { masked.getGrid(0).cellDimensions(it) }
		assertTrue(attributes.blockSize.copyOf(3).contentEquals(carriedSpatialCells)) { "carried grid must use the shard block size for $testCase" }

		/* the masked source's canvas mirrors the full dataset (nD) grid; commit it all at once */
		val canvas = newWritableTestCanvas(tmp, attributes.dimensions, attributes.blockSize)
		val numBlocks = Intervals.numElements(*canvas.cellGrid.gridDimensions).toInt()
		val blocks = LongArray(numBlocks) { it.toLong() }

		val expected = expectedAfterNDCommit(groundTruth, canvas, datasetDimensions)
		CommitCanvasN5(metadataState).persistCanvas(canvas, blocks)
		assertDatasetMatches(writer, dataset, expected)
	}

	/**
	 * Commit an nD canvas (matching the dataset grid) all at once: the canvas holds painted and INVALID voxels across
	 * every (channel, time) slice, and the whole annotation layer is persisted block-for-block - painted voxels
	 * overwrite, unpainted keep the background, even for blocks that span several non-spatial positions. This is the
	 * commit half of the nD MaskedSource design (the canvas is nD rather than a 3D slice).
	 */
	@ParameterizedTest
	@FieldSource("zarr3HighDimCommitCases")
	fun testNDNativeCommitPersistsWholeCanvas(testCase: TestCase, @TempDir tmp: Path) {
		val writer = TestData.newWriter(testCase, tmp)
		val container = N5ContainerState(writer)
		val dimensions = TestData.defaultDimensions(testCase)
		val dataset = TestData.createRaw(writer, testCase, "nd-label", dimensions)

		val groundTruth = knownData(dimensions)
		N5Utils.saveBlock(groundTruth, writer, dataset, writer.getDatasetAttributes(dataset))

		val metadataState = createMetadataState(container, dataset)!!.also { it.isLabel = true }
		val attributes = writer.getDatasetAttributes(dataset)
		/* the canvas mirrors the full dataset grid and paints/INVALIDs across every slice (writable so it stays stable) */
		val canvas = newWritableTestCanvas(tmp, attributes.dimensions, attributes.blockSize)
		val numBlocks = Intervals.numElements(*canvas.cellGrid.gridDimensions).toInt()
		val blocks = LongArray(numBlocks) { it.toLong() }

		val expected = expectedAfterNDCommit(groundTruth, canvas, dimensions)
		CommitCanvasN5(metadataState).persistCanvas(canvas, blocks)
		assertDatasetMatches(writer, dataset, expected)
	}

	/** The label-multiset counterpart of [testNDNativeCommitPersistsWholeCanvas]: an nD canvas commits into a >3D multiset dataset. */
	@ParameterizedTest
	@FieldSource("ndMultisetCommitCases")
	fun testNDNativeMultisetCommitPersistsWholeCanvas(testCase: TestCase, @TempDir tmp: Path) {
		val writer = TestData.newWriter(testCase, tmp)
		val container = N5ContainerState(writer)
		val dimensions = TestData.defaultDimensions(testCase)
		val dataset = TestData.createScalarLabel(writer, testCase, "nd-multiset", dimensions)

		val metadataState = createMetadataState(container, dataset)!!.also { it.isLabel = true }
		val attributes = writer.getDatasetAttributes(dataset)
		val canvas = newWritableTestCanvas(tmp, attributes.dimensions, attributes.blockSize)
		val numBlocks = Intervals.numElements(*canvas.cellGrid.gridDimensions).toInt()

		CommitCanvasN5(metadataState).persistCanvas(canvas, LongArray(numBlocks) { it.toLong() })

		/* empty background, so every painted voxel becomes a single-entry multiset of its label, INVALID stays 0 */
		val committed: RandomAccessibleInterval<LabelMultisetType> = N5LabelMultisets.openLabelMultiset(writer, dataset)
		for (pair in Views.interval(Views.pair(canvas, committed), committed))
			assertMultisetType(pair.a, pair.b)
	}

	/**
	 * Native nD commit into a multi-scale source: s0 gets the whole-canvas merge, and every lower scale is the
	 * per-slice spatial winner-takes-all downsample of the committed s0 (non-spatial axes untouched).
	 */
	@ParameterizedTest
	@FieldSource("ndMultiscaleCommitCases")
	fun testNDNativeMultiscaleCommit(testCase: TestCase, @TempDir tmp: Path) {
		val writer = TestData.newWriter(testCase, tmp)
		val container = N5ContainerState(writer)
		val s0Dimensions = TestData.defaultDimensions(testCase)
		val group = TestData.createScalarLabel(writer, testCase, "nd-multi", s0Dimensions)

		val metadataState = createMetadataState(container, group)!!.also { it.isLabel = true } as MultiScaleMetadataState
		val scalePaths = metadataState.metadata.paths
		val s0 = scalePaths[0]
		val s1 = scalePaths[1]

		val groundTruth = knownData(s0Dimensions)
		N5Utils.saveBlock(groundTruth, writer, s0, writer.getDatasetAttributes(s0))

		val s0Attributes = writer.getDatasetAttributes(s0)
		val canvas = newWritableTestCanvas(tmp, s0Attributes.dimensions, s0Attributes.blockSize)
		val numBlocks = Intervals.numElements(*canvas.cellGrid.gridDimensions).toInt()
		CommitCanvasN5(metadataState).persistCanvas(canvas, LongArray(numBlocks) { it.toLong() })

		/* s0: the whole canvas merged over the background */
		val committedS0 = expectedAfterNDCommit(groundTruth, canvas, s0Dimensions)
		assertDatasetMatches(writer, s0, committedS0)

		/* s1: each non-spatial slice spatially downsampled from the committed s0 */
		val s1Dimensions = writer.getDatasetAttributes(s1).dimensions
		val expectedS1 = expectedNDDownsample(committedS0, s0Dimensions, s1Dimensions, intArrayOf(2, 2, 2))
		assertDatasetMatches(writer, s1, expectedS1)
	}

	/**
	 * paint two timepoints of an nD masked source, scrub the slice position between them, and
	 * confirm the canvas keeps both slice's edits.
	 */
	@Test
	fun testNDMaskedCanvasRetainsEditsAcrossTimepoints(@TempDir tmp: Path) {
		val writer = Paintera.n5Factory.newWriter(StorageFormat.N5, tmp.resolve("ndCanvas.n5").toString())
		val dimensions = longArrayOf(16, 16, 16, 2)
		val blockSize = intArrayOf(8, 8, 8, 1)
		val dataset = "label"
		writer.createDataset(dataset, dimensions, blockSize, org.janelia.saalfeldlab.n5.DataType.UINT64, GzipCompression())

		val metadataState = createMetadataState(N5ContainerState(writer), dataset)!!.also { it.isLabel = true }
		val dataSource = N5DataSource<UnsignedLongType, VolatileUnsignedLongType>(metadataState, dataset, queue, 0)
		val canvasDir = tmp.resolve("canvas").absolutePathString()
		val masked = Masks.maskedSource(dataSource, queue, canvasDir, { canvasDir }, CommitCanvasN5(metadataState), executor)
				as MaskedSource<UnsignedLongType, VolatileUnsignedLongType>

		paintBoxAtTimepoint(masked, metadataState, timepoint = 0L, label = 222L)
		paintBoxAtTimepoint(masked, metadataState, timepoint = 1L, label = 111L)

		/* both timepoints survive in the nD canvas - painting t=1 did not clobber t=0 */
		assertEquals(222L, canvasValueAtTimepoint(masked, metadataState, timepoint = 0L)) { "timepoint 0 edit must be retained" }
		assertEquals(111L, canvasValueAtTimepoint(masked, metadataState, timepoint = 1L)) { "timepoint 1 edit must be retained" }
	}

	/**
	 * Per-label canvas block tracking must carry the slice, not just x/y/z, at any rank: the block recorded for a
	 * paint at non-spatial position `p` is the canvas block *containing* `p`, i.e. grid position
	 * `p[axis] / nonSpatialBlockSize` per axis. Whether neighbouring slices share a block is a property of the block
	 * size, not something to enforce, so both layouts are exercised at 4D, 5D and 6D. Tracked in the 3D grid every
	 * slice collapses to one index, and "which blocks hold this label" silently answers for the visible slice only.
	 */
	@ParameterizedTest(name = "{0}D, non-spatial block size {1}")
	@CsvSource("4, 1", "4, 2", "5, 1", "5, 2", "6, 2")
	fun testNDModifiedBlocksCarrySlicePositions(numDimensions: Int, nonSpatialBlockSize: Int, @TempDir tmp: Path) {
		val writer = Paintera.n5Factory.newWriter(StorageFormat.N5, tmp.resolve("ndBlocks.n5").toString())
		/* extent 4 per non-spatial axis, so even the shared-block layout spans more than one block */
		val nonSpatialExtent = 4L
		val numNonSpatial = numDimensions - 3
		val dimensions = LongArray(numDimensions) { if (it < 3) 16L else nonSpatialExtent }
		val blockSize = IntArray(numDimensions) { if (it < 3) 8 else nonSpatialBlockSize }
		val dataset = "label"
		writer.createDataset(dataset, dimensions, blockSize, org.janelia.saalfeldlab.n5.DataType.UINT64, GzipCompression())

		val metadataState = createMetadataState(N5ContainerState(writer), dataset)!!.also { it.isLabel = true }
		val dataSource = N5DataSource<UnsignedLongType, VolatileUnsignedLongType>(metadataState, dataset, queue, 0)
		val canvasDir = tmp.resolve("canvas").absolutePathString()
		val masked = Masks.maskedSource(dataSource, queue, canvasDir, { canvasDir }, CommitCanvasN5(metadataState), executor)
				as MaskedSource<UnsignedLongType, VolatileUnsignedLongType>

		/* the origin, each non-spatial axis stepped to the far end alone, then all of them together */
		val paintedSlices = buildList {
			add(LongArray(numNonSpatial))
			for (axis in 0 until numNonSpatial)
				add(LongArray(numNonSpatial).also { it[axis] = nonSpatialExtent - 1 })
			if (numNonSpatial > 1)
				add(LongArray(numNonSpatial) { nonSpatialExtent - 1 })
		}

		/* the same label at the same xy, once per slice */
		val label = 777L
		for (slice in paintedSlices)
			paintBoxAtSlice(masked, metadataState, LongArray(3) + slice, label)

		val grid = masked.getCanvasGrid(0)
		assertEquals(numDimensions, grid.numDimensions()) { "the canvas grid must stay nD" }

		val positions = masked.getModifiedBlocks(0, label).toArray().map { block ->
			LongArray(grid.numDimensions()).also { grid.getCellGridPositionFlat(block, it) }
		}

		/* every paint hit the same spatial block; only the non-spatial indices can differ */
		positions.forEach {
			assertArrayEquals(longArrayOf(0, 0, 0), it.copyOf(3)) { "the paint must stay in the same spatial block" }
		}
		val expected = paintedSlices.map { slice -> slice.map { it / nonSpatialBlockSize } }.toSet()
		assertEquals(expected, positions.map { it.drop(3) }.toSet()) { "each paint must land in the block containing its slice" }
		assertEquals(expected.size, positions.size) { "no block may be recorded twice" }
	}

	/**
	 * A commit must write the downsampled block the paint belongs to, at any non-spatial block size. The block
	 * position of a slice is `p / nonSpatialBlockSize`; using the voxel position `p` instead only coincides when the
	 * block size is 1, which is what every other nD fixture uses.
	 */
	@ParameterizedTest(name = "non-spatial block size {0}")
	@CsvSource("1", "2")
	fun testCommitWritesTheBlockContainingThePaintedSlice(nonSpatialBlockSize: Int, @TempDir tmp: Path) {
		val writer = Paintera.n5Factory.newWriter(StorageFormat.N5, tmp.resolve("ndCommit.n5").toString())
		val timepoints = 4L
		val dimensions = longArrayOf(16, 16, 16, timepoints)
		val blockSize = intArrayOf(8, 8, 8, nonSpatialBlockSize)
		val group = "labels"
		for ((level, scale) in listOf(1L, 2L).withIndex()) {
			val scaled = longArrayOf(16 / scale, 16 / scale, 16 / scale, timepoints)
			writer.createDataset("$group/s$level", scaled, blockSize, org.janelia.saalfeldlab.n5.DataType.UINT64, GzipCompression())
			writer.setAttribute("$group/s$level", "downsamplingFactors", doubleArrayOf(scale.toDouble(), scale.toDouble(), scale.toDouble(), 1.0))
		}
		writer.setAttribute(group, "multiScale", true)

		val metadataState = createMetadataState(N5ContainerState(writer), group)!!.also { it.isLabel = true }

		/* the canvas mirrors the s0 grid; paint the last timepoint, whose block index (t / blockSize) differs from its
		 * voxel index whenever blockSize > 1, and leave every other voxel INVALID */
		val paintedTimepoint = timepoints - 1
		val canvas = newWritableTestCanvas(tmp, dimensions, blockSize)
		Views.flatIterable(canvas).forEach { it.set(Label.INVALID) }
		Views.interval(
				Views.hyperSlice(canvas, 3, paintedTimepoint),
				FinalInterval(longArrayOf(0, 0, 0), longArrayOf(7, 7, 7))
		).forEach { it.set(111L) }

		val paintedBlock = canvas.cellGrid.let { grid ->
			IntervalIndexer.positionToIndex(longArrayOf(0, 0, 0, paintedTimepoint / nonSpatialBlockSize), grid.gridDimensions)
		}
		CommitCanvasN5(metadataState).persistCanvas(canvas, longArrayOf(paintedBlock))

		/* s1 must hold the downsampled paint at the painted timepoint, and nowhere else */
		val s1 = N5Utils.open<UnsignedLongType>(writer, "$group/s1")
		for (timepoint in 0 until timepoints) {
			val slice = Views.hyperSlice(s1, 3, timepoint)
			var painted = 0
			Views.flatIterable(slice).forEach { if (it.get() == 111L) painted++ }
			if (timepoint == paintedTimepoint)
				assertTrue(painted > 0) { "s1 t=$timepoint must hold the downsampled paint" }
			else
				assertEquals(0, painted) { "s1 t=$timepoint must stay empty" }
		}
	}

	/**
	 * A pyramid may downsample a non-spatial axis as readily as z. The downsample factors must come from the scale
	 * metadata rather than from an assumption that only x, y, z shrink between levels.
	 */
	@Test
	fun testCommitHonoursANonSpatialDownsampleFactor(@TempDir tmp: Path) {
		val writer = Paintera.n5Factory.newWriter(StorageFormat.N5, tmp.resolve("timeDownsampled.n5").toString())
		val timepoints = 4L
		val dimensions = longArrayOf(16, 16, 16, timepoints)
		val blockSize = intArrayOf(8, 8, 8, 1)
		val group = "labels"
		val timeAxis = Axis("time", "t", "s")
		/* s1 halves time as well, so s0 t=3 belongs to s1 t=1 */
		N5Data.createPainteraLabelDataset(
			writer, group, dimensions, blockSize,
			doubleArrayOf(1.0, 1.0, 1.0, 1.0), doubleArrayOf(0.0, 0.0, 0.0, 0.0),
			arrayOf(doubleArrayOf(2.0, 2.0, 2.0, 2.0)),
			labelMultisetType = false,
			axes = arrayOf(Axis("space", "x", "pixel"), Axis("space", "y", "pixel"), Axis("space", "z", "pixel"), timeAxis)
		)

		val metadataState = createMetadataState(N5ContainerState(writer), group)!!.also { it.isLabel = true }

		val paintedTimepoint = timepoints - 1
		val canvas = newWritableTestCanvas(tmp, dimensions, blockSize)
		Views.flatIterable(canvas).forEach { it.set(Label.INVALID) }
		Views.interval(
			Views.hyperSlice(canvas, 3, paintedTimepoint),
			FinalInterval(longArrayOf(0, 0, 0), longArrayOf(7, 7, 7))
		).forEach { it.set(111L) }

		val paintedBlock = canvas.cellGrid.let { grid ->
			IntervalIndexer.positionToIndex(longArrayOf(0, 0, 0, paintedTimepoint), grid.gridDimensions)
		}
		CommitCanvasN5(metadataState).persistCanvas(canvas, longArrayOf(paintedBlock))

		val s1 = N5Utils.open<UnsignedLongType>(writer, "$group/data/s1")
		assertEquals(2L, s1.dimension(3)) { "s1 must have half the timepoints" }
		/* assuming a factor of 1 over time would write this to s1 t=3, which does not exist */
		val downsampledTimepoint = paintedTimepoint / 2
		for (timepoint in 0 until s1.dimension(3)) {
			var painted = 0
			Views.flatIterable(Views.hyperSlice(s1, 3, timepoint)).forEach { if (it.get() == 111L) painted++ }
			if (timepoint == downsampledTimepoint)
				assertTrue(painted > 0) { "s1 t=$timepoint must hold the downsampled paint" }
			else
				assertEquals(0, painted) { "s1 t=$timepoint must stay empty" }
		}
	}

	private fun paintBoxAtTimepoint(masked: MaskedSource<UnsignedLongType, VolatileUnsignedLongType>, metadataState: MetadataState, timepoint: Long, label: Long) =
		paintBoxAtSlice(masked, metadataState, longArrayOf(0, 0, 0, timepoint), label)

	private fun paintBoxAtSlice(masked: MaskedSource<UnsignedLongType, VolatileUnsignedLongType>, metadataState: MetadataState, slicePositions: LongArray, label: Long) {
		metadataState.sliceAt(slicePositions)
		val mask = masked.generateMask(MaskInfo(0, 0), MaskedSource.VALID_LABEL_CHECK)
		val region = FinalInterval(longArrayOf(2, 2, 2), longArrayOf(5, 5, 5))
		Views.interval(mask.rai, region).forEach { it.set(label) }
		masked.applyMask(mask, region, MaskedSource.VALID_LABEL_CHECK)
		/* applyMask paints on a background thread; the mask stays "in use" until it finishes */
		var waited = 0
		while (masked.isMaskInUseBinding.get() && waited < 10_000) {
			Thread.sleep(20); waited += 20
		}
	}

	private fun canvasValueAtTimepoint(masked: MaskedSource<UnsignedLongType, VolatileUnsignedLongType>, metadataState: MetadataState, timepoint: Long): Long {
		metadataState.sliceAt(longArrayOf(0, 0, 0, timepoint))
		return masked.getReadOnlyDataCanvas(0, 0).randomAccess().setPositionAndGet(3L, 3L, 3L).get()
	}

	/**
	 * Phase B multiscale propagation: painting a timepoint of a multi-scale nD source must propagate to the lower
	 * canvas scales for that timepoint (so zoomed-out LODs show the edit before commit), without touching other slices.
	 */
	@Test
	fun testNDMaskedCanvasPropagatesToLowerScalesPerTimepoint(@TempDir tmp: Path) {
		val testCase = TestData.n5Scalar.first {
			it.dataType == DataType.UINT64 && it.numDimensions == 4 && it.scalePyramid == TestData.ScalePyramid.Multi
		}
		val writer = TestData.newWriter(testCase, tmp)
		val container = N5ContainerState(writer)
		val dimensions = TestData.defaultDimensions(testCase)
		val group = TestData.createScalarLabel(writer, testCase, "label", dimensions)

		val metadataState = createMetadataState(container, group)!!.also { it.isLabel = true }
		val dataSource = N5DataSource<UnsignedLongType, VolatileUnsignedLongType>(metadataState, group, queue, 0)
		val canvasDir = tmp.resolve("canvas").absolutePathString()
		val masked = Masks.maskedSource(dataSource, queue, canvasDir, { canvasDir }, CommitCanvasN5(metadataState), executor)
				as MaskedSource<UnsignedLongType, VolatileUnsignedLongType>
		assertTrue(masked.numMipmapLevels > 1) { "this test needs a multi-scale source" }

		paintBoxAtTimepoint(masked, metadataState, timepoint = 1L, label = 111L)

		/* the box painted at s0/t=1 propagated to s1/t=1, but no other (level, timepoint) slice was touched */
		assertTrue(paintedCountAtTimepointAndLevel(masked, metadataState, timepoint = 1L, level = 0) > 0) { "s0 t=1 should hold the painted box" }
		assertTrue(paintedCountAtTimepointAndLevel(masked, metadataState, timepoint = 1L, level = 1) > 0) { "s1 t=1 should show the downsampled edit" }
		assertEquals(0, paintedCountAtTimepointAndLevel(masked, metadataState, timepoint = 0L, level = 1)) { "s1 t=0 must stay empty" }
		assertEquals(0, paintedCountAtTimepointAndLevel(masked, metadataState, timepoint = 0L, level = 0)) { "s0 t=0 must stay empty" }
	}

	/**
	 * The label actions run over the 3D slice the source presents, so a block list must be 3D and hold only the
	 * blocks at that slice. The lookup and the canvas grid are both nD.
	 */
	@Test
	fun testNDBlockListsProjectToTheCurrentSlice(@TempDir tmp: Path) {
		val writer = Paintera.n5Factory.newWriter(StorageFormat.N5, tmp.resolve("ndBlockLists.n5").toString())
		val dimensions = longArrayOf(16, 16, 16, 4)
		val blockSize = intArrayOf(8, 8, 8, 1)
		val dataset = "label"
		writer.createDataset(dataset, dimensions, blockSize, org.janelia.saalfeldlab.n5.DataType.UINT64, GzipCompression())

		val metadataState = createMetadataState(N5ContainerState(writer), dataset)!!.also { it.isLabel = true }
		val dataSource = N5DataSource<UnsignedLongType, VolatileUnsignedLongType>(metadataState, dataset, queue, 0)
		val canvasDir = tmp.resolve("canvas").absolutePathString()
		val masked = Masks.maskedSource(dataSource, queue, canvasDir, { canvasDir }, CommitCanvasN5(metadataState), executor)
				as MaskedSource<UnsignedLongType, VolatileUnsignedLongType>

		val label = 42L
		paintBoxAtTimepoint(masked, metadataState, timepoint = 0L, label = label)
		paintBoxAtTimepoint(masked, metadataState, timepoint = 3L, label = label)

		/* the canvas half of a block list, as the actions decode it */
		val grid = masked.getCanvasGrid(0)
		val cellIntervals = grid.cellIntervals().randomAccess()
		val cellPos = LongArray(grid.numDimensions())
		val canvasBlocks = masked.getModifiedBlocks(0, label).toArray().map { block ->
			grid.getCellGridPositionFlat(block, cellPos)
			FinalInterval(cellIntervals.setPositionAndGet(*cellPos))
		}
		assertEquals(2, canvasBlocks.size) { "one nD block per painted timepoint" }
		canvasBlocks.forEach { assertEquals(4, it.numDimensions()) { "the canvas grid is nD" } }

		metadataState.sliceAt(longArrayOf(0, 0, 0, 3))
		val atT3 = canvasBlocks.toXyzBlocks(masked)
		assertEquals(1, atT3.size) { "only the block painted at t=3 belongs to the t=3 slice" }
		assertEquals(3, atT3.single().numDimensions()) { "the block must be 3D for the 3D source" }
		assertTrue(Intervals.contains(masked.getDataSource(0, 0), atT3.single())) { "the block must lie in the presented source" }

		metadataState.sliceAt(longArrayOf(0, 0, 0, 1))
		assertTrue(canvasBlocks.toXyzBlocks(masked).isEmpty()) { "nothing was painted at t=1" }
	}

	/**
	 * A read-only nD label source is a plain [N5DataSource], not a [MaskedSource]; its lookup blocks must still be
	 * projected to the slice it presents, or they reach the 3D renderer grid unprojected.
	 */
	@Test
	fun testReadOnlyNDSourceProjectsLookupBlocks(@TempDir tmp: Path) {
		val writer = Paintera.n5Factory.newWriter(StorageFormat.N5, tmp.resolve("readOnlyNd.n5").toString())
		val dimensions = longArrayOf(16, 16, 16, 4)
		val blockSize = intArrayOf(8, 8, 8, 1)
		val dataset = "label"
		writer.createDataset(dataset, dimensions, blockSize, org.janelia.saalfeldlab.n5.DataType.UINT64, GzipCompression())

		val metadataState = createMetadataState(N5ContainerState(writer), dataset)!!.also { it.isLabel = true }
		val dataSource = N5DataSource<UnsignedLongType, VolatileUnsignedLongType>(metadataState, dataset, queue, 0)
		assertTrue(dataSource.xyzViewOrNull != null) { "an nD source must expose the view it presents through" }

		/* two lookup blocks, as an nD lookup stores them: the same spatial block at t=1 and at t=3 */
		val atT1 = FinalInterval(longArrayOf(0, 0, 0, 1), longArrayOf(7, 7, 7, 1))
		val atT3 = FinalInterval(longArrayOf(8, 0, 0, 3), longArrayOf(15, 7, 7, 3))

		metadataState.sliceAt(longArrayOf(0, 0, 0, 3))
		val projected = listOf(atT1, atT3).toXyzBlocks(dataSource)
		assertEquals(1, projected.size) { "only the block at t=3 belongs to the t=3 slice" }
		assertEquals(3, projected.single().numDimensions())
		assertEquals(8L, projected.single().min(0))
	}

	/**
	 * Slicing must not lose paint: each slice keeps its own slab of the nD canvas, and one commit writes every
	 * painted slab and no other.
	 */
	@Test
	fun testNDCommitWritesEveryPaintedSlice(@TempDir tmp: Path) {
		val writer = Paintera.n5Factory.newWriter(StorageFormat.N5, tmp.resolve("ndSlices.n5").toString())
		val dimensions = longArrayOf(16, 16, 16, 4)
		val blockSize = intArrayOf(8, 8, 8, 1)
		val dataset = "label"
		writer.createDataset(dataset, dimensions, blockSize, org.janelia.saalfeldlab.n5.DataType.UINT64, GzipCompression())

		val metadataState = createMetadataState(N5ContainerState(writer), dataset)!!.also { it.isLabel = true }
		val dataSource = N5DataSource<UnsignedLongType, VolatileUnsignedLongType>(metadataState, dataset, queue, 0)
		val canvasDir = tmp.resolve("canvas").absolutePathString()
		val masked = Masks.maskedSource(dataSource, queue, canvasDir, { canvasDir }, CommitCanvasN5(metadataState), executor)
				as MaskedSource<UnsignedLongType, VolatileUnsignedLongType>

		val labelAtT0 = 10L
		val labelAtT3 = 30L
		paintBoxAtTimepoint(masked, metadataState, timepoint = 0L, label = labelAtT0)
		paintBoxAtTimepoint(masked, metadataState, timepoint = 3L, label = labelAtT3)

		/* both slabs are still on the canvas after slicing back and forth */
		assertEquals(labelAtT0, canvasValueAtTimepoint(masked, metadataState, 0L))
		assertEquals(labelAtT3, canvasValueAtTimepoint(masked, metadataState, 3L))
		assertEquals(Label.INVALID, canvasValueAtTimepoint(masked, metadataState, 1L))

		val canvasField = MaskedSource::class.java.getDeclaredField("dataCanvases").apply { isAccessible = true }
		@Suppress("UNCHECKED_CAST")
		val canvas = (canvasField.get(masked) as Array<Any?>)[0] as CachedCellImg<UnsignedLongType, *>
		CommitCanvasN5(metadataState).persistCanvas(canvas, masked.affectedBlocks)

		val committed: RandomAccessibleInterval<UnsignedLongType> = N5Utils.open(writer, dataset)
		val access = committed.randomAccess()
		assertEquals(labelAtT0, access.setPositionAndGet(3L, 3L, 3L, 0L).get()) { "the paint at t=0 must be committed" }
		assertEquals(labelAtT3, access.setPositionAndGet(3L, 3L, 3L, 3L).get()) { "the paint at t=3 must be committed" }
		assertEquals(0L, access.setPositionAndGet(3L, 3L, 3L, 1L).get()) { "an unpainted timepoint must stay empty" }
		assertEquals(0L, access.setPositionAndGet(3L, 3L, 3L, 2L).get()) { "an unpainted timepoint must stay empty" }
	}

	/**
	 * Propagation to the other scale levels runs after the paint, on another thread. Moving the view to another
	 * timepoint in between must not send the downsampled paint to that timepoint.
	 */
	@Test
	fun testPropagationWritesToThePaintedSliceWhenTheViewMoves(@TempDir tmp: Path) {
		val testCase = TestData.n5Scalar.first {
			it.dataType == DataType.UINT64 && it.numDimensions == 4 && it.scalePyramid == TestData.ScalePyramid.Multi
		}
		val writer = TestData.newWriter(testCase, tmp)
		val group = TestData.createScalarLabel(writer, testCase, "label", TestData.defaultDimensions(testCase))
		val metadataState = createMetadataState(N5ContainerState(writer), group)!!.also { it.isLabel = true }
		val dataSource = N5DataSource<UnsignedLongType, VolatileUnsignedLongType>(metadataState, group, queue, 0)
		val canvasDir = tmp.resolve("canvas").absolutePathString()

		/* the first task handed to the propagation pool is the propagation itself; hold it at a gate so the view can
		 * move before it runs. The pool needs more than one thread: the propagation submits its own block tasks to it */
		val gate = CountDownLatch(1)
		val reachedGate = CountDownLatch(1)
		val gateNext = AtomicBoolean(true)
		val propagation = object : ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) {
			override fun execute(command: Runnable) {
				if (gateNext.compareAndSet(true, false))
					super.execute { reachedGate.countDown(); gate.await(); command.run() }
				else
					super.execute(command)
			}
		}
		val masked = Masks.maskedSource(dataSource, queue, canvasDir, { canvasDir }, CommitCanvasN5(metadataState), propagation)
				as MaskedSource<UnsignedLongType, VolatileUnsignedLongType>
		assertTrue(masked.numMipmapLevels > 1) { "this test needs a multi-scale source" }

		val paintedTimepoint = 1L
		val otherTimepoint = 0L
		metadataState.sliceAt(longArrayOf(0, 0, 0, paintedTimepoint))
		val mask = masked.generateMask(MaskInfo(0, 0), MaskedSource.VALID_LABEL_CHECK)
		val region = FinalInterval(longArrayOf(2, 2, 2), longArrayOf(5, 5, 5))
		Views.interval(mask.rai, region).forEach { it.set(111L) }
		masked.applyMask(mask, region, MaskedSource.VALID_LABEL_CHECK)

		/* the s0 paint is done once the propagation reaches the gate */
		assertTrue(reachedGate.await(10, TimeUnit.SECONDS)) { "the propagation must reach the gate" }

		metadataState.sliceAt(longArrayOf(0, 0, 0, otherTimepoint))
		gate.countDown()
		var waited = 0
		while (masked.isMaskInUseBinding.get() && waited < 10_000) {
			Thread.sleep(20); waited += 20
		}
		propagation.shutdown()

		assertTrue(paintedCountAtTimepointAndLevel(masked, metadataState, paintedTimepoint, level = 1) > 0) { "s1 must hold the paint at the painted timepoint" }
		assertEquals(0, paintedCountAtTimepointAndLevel(masked, metadataState, otherTimepoint, level = 1)) { "s1 must stay empty at the timepoint the view moved to" }
		assertEquals(0, paintedCountAtTimepointAndLevel(masked, metadataState, otherTimepoint, level = 0)) { "s0 must stay empty at the timepoint the view moved to" }
	}

	private fun paintedCountAtTimepointAndLevel(masked: MaskedSource<UnsignedLongType, VolatileUnsignedLongType>, metadataState: MetadataState, timepoint: Long, level: Int): Int {
		metadataState.sliceAt(longArrayOf(0, 0, 0, timepoint))
		var count = 0
		Views.flatIterable(masked.getReadOnlyDataCanvas(0, level)).forEach { if (it.get() != Label.INVALID) count++ }
		return count
	}

	/**
	 * The case that forced commit-all-at-once: the dataset block is `[8,8,8,2]`, so t=0 and t=1 live in the same
	 * block. Painting only t=1 must persist t=1 and leave t=0 (its block-mate) and the other timepoints untouched;
	 * a per-time-slice commit would read-modify-write the shared block and could clobber t=0.
	 */
	@Test
	fun testNDCommitPreservesUnpaintedTimepointsInSharedBlock(@TempDir tmp: Path) {
		val writer = Paintera.n5Factory.newWriter(StorageFormat.N5, tmp.resolve("multiTimepointBlock.n5").toString())
		val dimensions = longArrayOf(8, 8, 8, 4)
		val blockSize = intArrayOf(8, 8, 8, 2)
		val dataset = "label"
		writer.createDataset(dataset, dimensions, blockSize, org.janelia.saalfeldlab.n5.DataType.UINT64, GzipCompression())

		val groundTruth = knownData(dimensions)
		N5Utils.saveBlock(groundTruth, writer, dataset, writer.getDatasetAttributes(dataset))

		val metadataState = createMetadataState(N5ContainerState(writer), dataset)!!.also { it.isLabel = true }

		/* a writable nD canvas with only timepoint 1 painted (the rest INVALID) */
		val options = DiskCachedCellImgOptions.options().volatileAccesses(true).dirtyAccesses(true)
			.cacheDirectory(tmp.resolve("canvas")).cellDimensions(*blockSize)
		val canvas = DiskCachedCellImgFactory(UnsignedLongType(), options)
			.create(dimensions, CellLoader { img: SingleCellArrayImg<UnsignedLongType, *> -> img.forEach { it.set(Label.INVALID) } })
		val painted = 777L
		Views.flatIterable(Views.hyperSlice(canvas, 3, 1L)).forEach { it.set(painted) }

		val numBlocks = Intervals.numElements(*canvas.cellGrid.gridDimensions).toInt()
		CommitCanvasN5(metadataState).persistCanvas(canvas, LongArray(numBlocks) { it.toLong() })

		val reopened: RandomAccessibleInterval<UnsignedLongType> = N5Utils.open(writer, dataset)
		for (timepoint in 0 until dimensions[3]) {
			val committed = Views.hyperSlice(reopened, 3, timepoint)
			if (timepoint == 1L) {
				Views.flatIterable(committed).forEach { assertEquals(painted, it.get()) { "timepoint 1 must be the painted label" } }
			} else {
				val background = Views.hyperSlice(groundTruth, 3, timepoint)
				for (pair in Views.interval(Views.pair(background, committed), committed))
					assertEquals(pair.a.integerLong, pair.b.integerLong) { "timepoint $timepoint must be untouched (shares a block with t=1)" }
			}
		}
	}

	@ParameterizedTest
	@FieldSource("n5ScalarCommitCases")
	fun testPainteraUint64Commit(testCase: TestCase, @TempDir tmp: Path) = testPainteraData(
		getCanvasAndContainer(tmp, testCase),
		"paintera-uint64",
		{ n5, dataset -> N5Utils.open(n5, dataset) },
		{ c, l: UnsignedLongType -> assertEquals(if (isInvalid(c)) 0 else c.integerLong, l.integerLong) },
		HashMap(),
		intArrayOf(2, 2, 3)
	)

	@ParameterizedTest
	@FieldSource("commitDiffConsistencyCases")
	fun testCommitDiffMatchesBlocksBeforeAndAfterWrite(testCase: TestCase, @TempDir tmp: Path) {
		val isMultiset = testCase.dataType == DataType.LabelMultiset
		val writer = TestData.newWriter(testCase, tmp)
		val dims = TestData.defaultDimensions(testCase)
		val blockSize = testCase.shape.blockSize.map { it.toInt() }.toIntArray()
		val dataset = "paintera-diff-consistency"
		val s0 = createPainteraLabelDataset(writer, testCase, dataset, dims, if (isMultiset) MULTISET_ATTRIBUTE else emptyMap())
		val metadataState = createMetadataState(N5ContainerState(writer), dataset)!!

		val firstBlock = longArrayOf(0, 0, 0)
		val secondBlock = longArrayOf(1, 0, 0)
		val overwrittenId = 5L
		val overwritingId = 7L
		val newBlockId = 9L

		/* a single voxel in a block that does not exist yet */
		commit(metadataState, paintedCanvas(dims, blockSize, overwrittenId, firstBlock, fullBlock = false), blockIndex = 0)
		/* every voxel of the block that now exists, so its background is never read before it is overwritten */
		commit(metadataState, paintedCanvas(dims, blockSize, overwritingId, firstBlock, fullBlock = true), blockIndex = 0)
		/* every voxel of another block that does not exist yet */
		commit(metadataState, paintedCanvas(dims, blockSize, newBlockId, secondBlock, fullBlock = true), blockIndex = 1)

		val committedBlocks = setOf(firstBlock.toList(), secondBlock.toList())
		val blocksWithId = if (isMultiset)
			assertUniqueLabelsAndLookupMatchBlocks(writer, dataset, s0, dims, blockSize, committedBlocks, listOf(overwrittenId, overwritingId, newBlockId),
				{ n5, path -> N5LabelMultisets.openLabelMultiset(n5, path) }) { type: LabelMultisetType -> type.entrySet().map { it.element.id() } }
		else
			assertUniqueLabelsAndLookupMatchBlocks(writer, dataset, s0, dims, blockSize, committedBlocks, listOf(overwrittenId, overwritingId, newBlockId),
				{ n5, path -> N5Utils.open(n5, path) }) { type: UnsignedLongType -> listOf(type.integerLong) }

		assertEquals(emptySet<List<Long>>(), blocksWithId[overwrittenId].orEmpty())
		assertEquals(setOf(listOf(0L, 0L, 0L)), blocksWithId[overwritingId])
		assertEquals(setOf(listOf(blockSize[0].toLong(), 0L, 0L)), blocksWithId[newBlockId])
	}

	companion object {
		private val LOG = KotlinLogging.logger { }
		private val INVALID = UnsignedLongType(Label.INVALID)
		private val MULTISET_ATTRIBUTE: Map<String, Any> = mapOf(N5Helpers.IS_LABEL_MULTISET_KEY to true)
		private val PAINTERA_DATA_ATTRIBUTE: Map<String, Any> = mapOf("type" to "label")

		private fun isInvalid(pixel: UnsignedLongType): Boolean {
			val isInvalid = INVALID.valueEquals(pixel)
			LOG.trace { "$pixel is invalid? $isInvalid" }
			return isInvalid
		}

		/** Deterministic data that varies across every axis, so cross-slice / cross-inner-chunk corruption is detectable. */
		private fun knownData(dimensions: LongArray): RandomAccessibleInterval<UnsignedLongType> {
			val img = ArrayImgs.unsignedLongs(*dimensions)
			val cursor = img.localizingCursor()
			val position = LongArray(dimensions.size)
			while (cursor.hasNext()) {
				cursor.fwd()
				cursor.localize(position)
				var value = 1L
				for (coordinate in position) value = value * 31L + (coordinate + 1L)
				cursor.get().set(value and 0xFFFFFFL)
			}
			return img
		}

		private fun assertDatasetMatches(writer: N5Writer, dataset: String, expected: RandomAccessibleInterval<UnsignedLongType>) {
			val reopened: RandomAccessibleInterval<UnsignedLongType> = N5Utils.open(writer, dataset)
			assertArrayEquals(Intervals.dimensionsAsLongArray(expected), Intervals.dimensionsAsLongArray(reopened))
			for (pair in Views.interval(Views.pair(expected, reopened), reopened))
				assertEquals(pair.a.integerLong, pair.b.integerLong)
		}

		/**
		 * The volume a correct commit-all-at-once should produce: every painted (non-INVALID) [canvas] voxel
		 * overwrites the background, every other voxel keeps [groundTruth]. The whole nD annotation layer at once -
		 * no axis is pinned, so blocks spanning several timepoints/channels are merged in place.
		 */
		private fun expectedAfterNDCommit(
			groundTruth: RandomAccessibleInterval<UnsignedLongType>,
			canvas: RandomAccessibleInterval<UnsignedLongType>,
			dimensions: LongArray
		): RandomAccessibleInterval<UnsignedLongType> {
			val expected = ArrayImgs.unsignedLongs(*dimensions)
			val groundTruthCursor = Views.flatIterable(groundTruth).cursor()
			val canvasCursor = Views.flatIterable(canvas).cursor()
			val expectedCursor = Views.flatIterable(expected).cursor()
			while (expectedCursor.hasNext()) {
				val background = groundTruthCursor.next()
				val painted = canvasCursor.next()
				expectedCursor.next().set(if (isInvalid(painted)) background else painted)
			}
			return expected
		}

		/**
		 * The s1 volume a correct native nD downsample-on-commit should produce: every (channel, time, ...) slice of
		 * [committedS0] independently winner-takes-all downsampled by [scaleFactor] (spatial axes 0,1,2). Non-spatial
		 * axes are not downsampled, so each slice maps to the same slice one scale down.
		 */
		private fun expectedNDDownsample(
			committedS0: RandomAccessibleInterval<UnsignedLongType>,
			s0Dimensions: LongArray,
			s1Dimensions: LongArray,
			scaleFactor: IntArray
		): RandomAccessibleInterval<UnsignedLongType> {
			val expectedS1 = ArrayImgs.unsignedLongs(*s1Dimensions)
			val nonSpatialAxes = (3 until s0Dimensions.size).toList()

			fun downsampleSlice(axisIndex: Int, position: LongArray) {
				if (axisIndex == nonSpatialAxes.size) {
					var s0Slice: RandomAccessibleInterval<UnsignedLongType> = committedS0
					var s1Slice: RandomAccessibleInterval<UnsignedLongType> = expectedS1
					for (axis in nonSpatialAxes.reversed()) {
						s0Slice = Views.hyperSlice(s0Slice, axis, position[axis])
						s1Slice = Views.hyperSlice(s1Slice, axis, position[axis])
					}
					WinnerTakesAll.downsample(Views.extendMirrorDouble(s0Slice), s1Slice, scaleFactor[0], scaleFactor[1], scaleFactor[2])
					return
				}
				val axis = nonSpatialAxes[axisIndex]
				for (slice in 0 until s0Dimensions[axis]) {
					position[axis] = slice
					downsampleSlice(axisIndex + 1, position)
				}
			}
			downsampleSlice(0, LongArray(s0Dimensions.size))
			return expectedS1
		}

		/**
		 * A writable, disk-backed nD canvas (like the real masked-source canvas) filled with a stable random mix of
		 * INVALID and painted labels across every slice. Unlike [newTestCanvas]'s read-only image, dirty cells persist
		 * rather than reloading from the loader, so a larger nD volume stays stable across cache eviction.
		 */
		private fun newWritableTestCanvas(tmp: Path, dims: LongArray, blockSize: IntArray): DiskCachedCellImg<UnsignedLongType, *> {
			val options = DiskCachedCellImgOptions.options()
				.volatileAccesses(true)
				.dirtyAccesses(true)
				.cacheDirectory(tmp.resolve("nd-canvas"))
				.cellDimensions(*blockSize)
			val canvas = DiskCachedCellImgFactory(UnsignedLongType(), options)
				.create(dims, CellLoader { img: SingleCellArrayImg<UnsignedLongType, *> -> img.forEach { it.set(Label.INVALID) } })
			val rand = Random(100)
			canvas.forEach { it.long = Label.INVALID.takeUnless { rand.nextBoolean() } ?: rand.nextLong(10) }
			return canvas
		}

		private fun newTestCanvas(dims: LongArray, blockSize: IntArray): CachedCellImg<UnsignedLongType, *> {
			val loader = CellLoader { img: SingleCellArrayImg<UnsignedLongType, *> -> img.forEach { it.setOne() } }
			val factory = ReadOnlyCachedCellImgFactory(ReadOnlyCachedCellImgOptions.options().cellDimensions(*blockSize))
			val rand = Random(100)
			return factory.create(dims, UnsignedLongType(), loader).onEach {
				it.long = Label.INVALID.takeUnless { rand.nextBoolean() } ?: rand.nextLong(10)
			}
		}

		private fun getCanvasAndContainer(path: Path, testCase: TestCase): CanvasAndContainer {

			val blockSize = testCase.shape.blockSize.map { it.toInt() }.toIntArray()
			val dims = TestData.defaultDimensions(testCase)
			val canvas = newTestCanvas(dims, blockSize)

			val writer = TestData.newWriter(testCase, path)
			val container = N5ContainerState(writer)
			LOG.debug { "Created temporary ${testCase.format} container $writer" }


			return CanvasAndContainer(canvas, container, testCase)
		}

		private fun assertMultisetType(c: UnsignedLongType, l: LabelMultisetType) {
			assertEquals(1, l.entrySet().size)
			val entry = l.entrySet().iterator().next()
			assertEquals(1, entry.count)
			val isInvalid = isInvalid(c)
			if (isInvalid) {
				assertEquals(0, l.integerLong)
			} else {
				assertEquals(c.integerLong, entry.element.id())
			}
		}

		private fun commit(metadataState: MetadataState, canvas: CachedCellImg<UnsignedLongType, *>, blockIndex: Long) {
			val commitCanvas = CommitCanvasN5(metadataState)
			commitCanvas.updateLabelBlockLookup(commitCanvas.persistCanvas(canvas, longArrayOf(blockIndex)))
		}

		/** Paints [id] over every voxel of the block at [gridPosition], or only its first voxel if not [fullBlock]; everything else is invalid. */
		private fun paintedCanvas(dims: LongArray, blockSize: IntArray, id: Long, gridPosition: LongArray, fullBlock: Boolean): CachedCellImg<UnsignedLongType, *> {
			val loader = CellLoader { cell: SingleCellArrayImg<UnsignedLongType, *> ->
				val cursor = cell.localizingCursor()
				while (cursor.hasNext()) {
					val voxel = cursor.next()
					val inBlock = gridPosition.indices.all { cursor.getLongPosition(it) / blockSize[it] == gridPosition[it] }
					val isBlockOrigin = gridPosition.indices.all { cursor.getLongPosition(it) % blockSize[it] == 0L }
					voxel.set(if (inBlock && (fullBlock || isBlockOrigin)) id else Label.INVALID)
				}
			}
			return ReadOnlyCachedCellImgFactory(ReadOnlyCachedCellImgOptions.options().cellDimensions(*blockSize)).create(dims, UnsignedLongType(), loader)
		}

		/**
		 * Compares the committed data block by block against `unique-labels/s0` and the label block lookup: committed blocks
		 * list exactly the ids in their data, other blocks stay empty, and each id's lookup is exactly the blocks containing it.
		 * Returns the blocks (by min) containing each id in the data.
		 */
		private fun <T> assertUniqueLabelsAndLookupMatchBlocks(
			writer: N5Writer,
			dataset: String,
			s0: String,
			dims: LongArray,
			blockSize: IntArray,
			committedGridPositions: Set<List<Long>>,
			ids: List<Long>,
			openLabels: (N5Reader, String) -> RandomAccessibleInterval<T>,
			idsOf: (T) -> List<Long>
		): Map<Long, Set<List<Long>>> {
			val labels = openLabels(writer, s0)
			val uniqueLabelsPath = "$dataset/unique-labels/s0"
			val uniqueLabelsAttributes = writer.getDatasetAttributes(uniqueLabelsPath)
			val blocksWithId = mutableMapOf<Long, MutableSet<List<Long>>>()
			for (block in Grids.collectAllContainedIntervals(dims, blockSize)) {
				val blockMin = Intervals.minAsLongArray(block)
				val gridPosition = LongArray(blockMin.size) { blockMin[it] / blockSize[it] }
				val idsInData = mutableSetOf<Long>()
				Views.interval(labels, block).forEach { idsInData += idsOf(it) }
				val uniqueIds = writer.readBlock<LongArray>(uniqueLabelsPath, uniqueLabelsAttributes, *gridPosition).data.toSet()
				val expectedUniqueIds = if (gridPosition.toList() in committedGridPositions) idsInData else emptySet()
				assertEquals(expectedUniqueIds, uniqueIds, "unique-labels of block ${gridPosition.toList()}")
				idsInData.filter { it != 0L && it != Label.INVALID }.forEach { blocksWithId.getOrPut(it) { mutableSetOf() }.add(blockMin.toList()) }
			}

			val lookup = LabelBlockLookupFromN5Relative("label-to-block-mapping/s%d").also { it.setRelativeTo(writer, dataset) }
			for (id in ids) {
				val lookupBlocks = lookup.read(LabelBlockLookupKey(0, id)).map { it.minAsLongArray().toList() }.toSet()
				assertEquals(blocksWithId[id].orEmpty(), lookupBlocks, "label block lookup of id $id")
			}
			return blocksWithId
		}

		/** Creates an empty paintera label dataset (data and unique-labels, each with an empty block per grid cell) and returns the path of its s0 data. */
		private fun createPainteraLabelDataset(
			writer: N5Writer,
			case: TestCase,
			dataset: String,
			dims: LongArray,
			additionalAttributes: Map<String, Any>,
			vararg scaleFactors: IntArray
		): String {
			val attributes = TestData.datasetAttributes(case, dims)
			val uniqueAttributes = TestData.datasetAttributes(case, dims, DataType.UINT64)
			writer.createGroup(dataset)
			val dataGroup = "$dataset/data"
			val uniqueLabelsGroup = "$dataset/unique-labels"
			writer.createGroup(dataGroup)
			writer.createGroup(uniqueLabelsGroup)
			val s0 = "$dataGroup/s0"
			val u0 = "$uniqueLabelsGroup/s0"

			writer.createDataset(s0, attributes)
			writer.createDataset(u0, uniqueAttributes)
			additionalAttributes.forEach { (k, v) ->
				writer.setAttribute(dataGroup, k, v)
				writer.setAttribute(s0, k, v)
			}
			writer.setAttribute(dataset, "painteraData", PAINTERA_DATA_ATTRIBUTE)
			writer.setAttribute(dataGroup, N5Helpers.MULTI_SCALE_KEY, true)
			writer.setAttribute(uniqueLabelsGroup, N5Helpers.MULTI_SCALE_KEY, true)

			val blockSize = case.shape.blockSize
			val gridDimensions = LongArray(dims.size) { (dims[it] + blockSize[it] - 1) / blockSize[it] }
			Grids.forEachOffset(LongArray(dims.size), gridDimensions, IntArray(dims.size) { 1 }) {
				writer.writeBlock(u0, uniqueAttributes, LongArrayDataBlock(intArrayOf(1), it, longArrayOf()))
			}

			for ((idx, factors) in scaleFactors.withIndex()) {
				val scaleNum = idx + 1
				val scaleDims = dims / factors
				val scaleAttributes = TestData.datasetAttributes(case, scaleDims)
				val uniqueScaleAttributes = TestData.datasetAttributes(case, scaleDims, DataType.UINT64)
				val sN = "$dataGroup/s$scaleNum"
				val uN = "$uniqueLabelsGroup/s$scaleNum"
				LOG.debug { "Creating scale data set with scale factor $factors: $sN" }
				writer.createDataset(sN, scaleAttributes)
				writer.createDataset(uN, uniqueScaleAttributes)
				additionalAttributes.forEach { (k, v) -> writer.setAttribute(sN, k, v) }
				writer.setAttribute(sN, N5Helpers.DOWNSAMPLING_FACTORS_KEY, IntStream.of(*factors).asDoubleStream().toArray())
			}
			return s0
		}

		private fun <T> testPainteraData(
			canvasAndContainer: CanvasAndContainer,
			dataset: String,
			openLabels: (N5Reader, String) -> RandomAccessibleInterval<T>,
			asserts: (UnsignedLongType, T) -> Unit,
			additionalAttributes: Map<String, Any> = emptyMap(),
			vararg scaleFactors: IntArray
		) {
			val (canvas, container) = canvasAndContainer
			val case = canvasAndContainer.testCase
			val writer = container.writer!!
			val blockSize = canvas.cellGrid.blockSize
			val dims = canvas.cellGrid.imgDimensions
			val s0 = createPainteraLabelDataset(writer, case, dataset, dims, additionalAttributes, *scaleFactors)

			testCanvasPersistence(canvasAndContainer, dataset, s0, openLabels, asserts)

			// test highest level block lookups
			val uniqueBlock0Group = N5URI.normalizeGroupPath("$dataset/unique-labels/s0")
			val scaleMappingPattern = "label-to-block-mapping/s%d"
			val uniqueBlockAttributes = writer.getDatasetAttributes(uniqueBlock0Group)
			val blocks = Grids.collectAllContainedIntervals(dims, blockSize)
			val labelToBlockMapping: TLongObjectMap<TLongSet> = TLongObjectHashMap()
			for (block in blocks) {
				val labels: TLongSet = TLongHashSet()
				val blockMin = Intervals.minAsLongArray(block)
				val blockPos = LongArray(blockMin.size) {
					blockMin[it] / blockSize[it]
				}
				val blockIndex = IntervalIndexer.positionToIndex(blockPos, canvas.cellGrid.gridDimensions)
				Views.interval(canvas, block).forEach {
					// blocks are loaded with default value 0 if not present, thus 0 will be in the updated data
					val pxVal = if (isInvalid(it)) 0 else it.integerLong
					labels.add(pxVal)
					if (pxVal != 0L) {
						labelToBlockMapping.putIfAbsent(pxVal, TLongHashSet())
						labelToBlockMapping[pxVal].add(blockIndex)
					}
				}

				val uniqueBlock = writer.readBlock<LongArray>(uniqueBlock0Group, uniqueBlockAttributes, *blockPos)
				assertEquals(labels, TLongHashSet(uniqueBlock.data))
			}

			val lookup = LabelBlockLookupFromN5Relative(scaleMappingPattern)
			lookup.setRelativeTo(writer, dataset)

			labelToBlockMapping.forEachKey { id: Long ->
				val key = LabelBlockLookupKey(0, id)
				val lookupFor = lookup.read(key)
				LOG.trace { "Found mapping $lookupFor for id $id" }
				assertEquals(labelToBlockMapping[id].size().toLong(), lookupFor.size.toLong())
				val blockIndices = Stream
					.of(*lookupFor)
					.map { interval: Interval? -> Intervals.minAsLongArray(interval) }
					.mapToLong { m: LongArray -> toBlockIndex(m, canvas.cellGrid) }
					.toArray()
				LOG.trace { "Block indices for id $id: $blockIndices" }
				assertEquals(labelToBlockMapping[id], TLongHashSet(blockIndices))
				true
			}
		}

		private fun <T> testMultiScale(
			canvasAndContainer: CanvasAndContainer,
			dataset: String,
			openLabels: (N5Reader, String) -> RandomAccessibleInterval<T>,
			asserts: (UnsignedLongType, T) -> Unit,
			additionalAttributes: Map<String, Any> = emptyMap()
		) {
			val (canvas, container) = canvasAndContainer
			val s0 = container.writer!!.run {
				val attributes = TestData.datasetAttributes(canvasAndContainer.testCase, canvas.cellGrid.imgDimensions)
				createGroup(dataset)
				additionalAttributes.forEach { (k, v) -> setAttribute(dataset, k, v) }

				val s0 = "$dataset/s0"
				createDataset(s0, attributes)
				additionalAttributes.forEach { (k, v) -> setAttribute(s0, k, v) }

				setAttribute(s0, N5Helpers.MULTI_SCALE_KEY, true)
				s0
			}
			testCanvasPersistence(canvasAndContainer, dataset, s0, openLabels, asserts)
		}

		private fun <T> testSingleScale(
			canvasAndContainer: CanvasAndContainer,
			dataset: String,
			openLabels: (N5Reader, String) -> RandomAccessibleInterval<T>,
			asserts: (UnsignedLongType, T) -> Unit,
			additionalAttributes: Map<String, Any> = emptyMap()
		) {
			val (canvas, container) = canvasAndContainer
			container.writer!!.run {
				val attributes = TestData.datasetAttributes(canvasAndContainer.testCase, canvas.cellGrid.imgDimensions)
				createDataset(dataset, attributes)
				additionalAttributes.forEach { (key, value) -> setAttribute(dataset, key, value) }
			}
			testCanvasPersistence(canvasAndContainer, dataset, dataset, openLabels, asserts)
		}

		private fun testMultiScaleDownsample(
			canvasAndContainer: CanvasAndContainer,
			dataset: String,
			scaleFactor: IntArray
		) {
			val (canvas, container) = canvasAndContainer
			val case = canvasAndContainer.testCase
			val writer = container.writer!!
			val dims = canvas.cellGrid.imgDimensions

			TestData.createMultiscaleScalarLabels(writer, case, dataset, dims, arrayOf(scaleFactor), DataType.UINT64)

			val metadataState = createMetadataState(container, dataset)!!
			assertTrue(metadataState is MultiScaleMetadataState) { "expected multiscale metadata for $case but got ${metadataState::class.simpleName}" }

			writeAll(metadataState, canvas)

			val s0 = N5Utils.open<UnsignedLongType>(writer, "$dataset/s0")
			assertArrayEquals(Intervals.dimensionsAsLongArray(canvas), Intervals.dimensionsAsLongArray(s0))
			for (pair in Views.interval(Views.pair(canvas, s0), s0)) {
				assertEquals(if (isInvalid(pair.a)) 0 else pair.a.integerLong, pair.b.integerLong)
			}

			val scaleDims = LongArray(dims.size) { dims[it] / scaleFactor[it] }
			val expectedS1 = ArrayImgs.unsignedLongs(*scaleDims)
			WinnerTakesAll.downsample(Views.extendMirrorDouble(s0), expectedS1, *scaleFactor)
			val storedS1 = N5Utils.open<UnsignedLongType>(writer, "$dataset/s1")
			assertArrayEquals(scaleDims, Intervals.dimensionsAsLongArray(storedS1))
			for (pair in Views.interval(Views.pair(expectedS1, storedS1), storedS1)) {
				assertEquals(pair.a.integerLong, pair.b.integerLong)
			}
		}

		private fun <T> testCanvasPersistence(
			canvasAndContainer: CanvasAndContainer,
			dataset: String,
			labelsDataset: String,
			openLabels: (N5Reader, String) -> RandomAccessibleInterval<T>,
			assert: (UnsignedLongType, T) -> Unit
		) {

			val (canvas, container) = canvasAndContainer
			val metadataState = createMetadataState(container, dataset)!!

			writeAll(metadataState, canvas)

			val labels = openLabels(metadataState.writer!!, labelsDataset)
			assertArrayEquals(Intervals.dimensionsAsLongArray(canvas), Intervals.dimensionsAsLongArray(labels))

			for (pair in Views.interval(Views.pair(canvas, labels), labels)) {
				LOG.trace { "Comparing canvas ${pair.a} and background ${pair.b}" }
				assert(pair.a, pair.b)
			}
		}

		private fun writeAll(
			metadataState: MetadataState,
			canvas: CachedCellImg<UnsignedLongType, *>
		) {
			val numBlocks = Intervals.numElements(*canvas.cellGrid.gridDimensions)
			val blocks = LongArray(numBlocks.toInt()) { it.toLong() }

			val cc = CommitCanvasN5(metadataState)
			val blockDiffs = cc.persistCanvas(canvas, blocks)
			if (cc.supportsLabelBlockLookupUpdate()) cc.updateLabelBlockLookup(blockDiffs)
		}

		private val CellGrid.blockSize: IntArray
			get() = IntArray(numDimensions()).also { cellDimensions(it) }

		operator fun LongArray.div(divisor: IntArray) = LongArray(size) {
			(this[it] / divisor[it] + (if (this[it] % divisor[it] == 0L) 0 else 1)).coerceAtLeast(1)
		}

		private fun toBlockIndex(intervalMin: LongArray, grid: CellGrid): Long {
			grid.getCellPosition(intervalMin, intervalMin)
			return IntervalIndexer.positionToIndex(intervalMin, grid.gridDimensions)
		}
	}
}

/* park the view on every non-spatial axis at once, the way the old slicePositions array was assigned */
private fun MetadataState.sliceAt(positions: LongArray) = xyzView.nonSpatialAxes.forEach { xyzView.sliceAt(it, positions[it]) }
