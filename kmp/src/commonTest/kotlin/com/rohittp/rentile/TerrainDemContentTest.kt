package com.rohittp.rentile

import com.rohittp.rentile.internal.sha256Hex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TerrainDemContentTest {
    @Test
    fun emptyHeldSetReturnsTheSameTexelsAsLegacyAcquisitionAndDecodesOnce() = runTest {
        val png = demPng()
        val expected = withPreparedRasterizer(rasterizerFor(png)) { rasterizer, style ->
            rasterizer.acquireTerrainTiles(style, listOf(TILE)).single()
        }
        val decodes = mutableListOf<RentileMetric>()
        withPreparedRasterizer(rasterizerFor(png, decodeSink(decodes))) { rasterizer, style ->
            val content = rasterizer.acquireTerrainTileContent(style, listOf(TILE), emptySet()).single()

            assertEquals(expected.requestedTile, content.requestedTile)
            assertEquals(expected.sourceTile, content.sourceTile)
            assertEquals(expected.sourceId, content.sourceId)
            assertEquals(expected.encoding, content.encoding)
            assertEquals(expected.contentDigest, content.contentDigest)
            assertEquals(expected.texels, content.texels)
            assertTexels(assertNotNull(content.texels))
            assertEquals(1, decodes.size)
            assertEquals(ResourceClass.DEM_TILE, decodes.single().resourceClass)
            assertEquals(WIDTH.toLong() * HEIGHT * 4, decodes.single().value)
        }
    }

    @Test
    fun heldVerifiedContentOmitsTexelsWithoutAnotherDecode() = runTest {
        val decodes = mutableListOf<RentileMetric>()
        withPreparedRasterizer(rasterizerFor(demPng(), decodeSink(decodes))) { rasterizer, style ->
            val first = rasterizer.acquireTerrainTileContent(style, listOf(TILE), emptySet()).single()
            assertNotNull(first.texels)
            assertEquals(1, decodes.size)

            val second = rasterizer.acquireTerrainTileContent(
                style, listOf(TILE), setOf(first.contentDigest),
            ).single()

            assertNull(second.texels)
            assertEquals(1, decodes.size, "a held, previously validated digest must skip the decode")
            assertEquals(first.contentDigest, second.contentDigest)
            assertEquals(first.requestedTile, second.requestedTile)
            assertEquals(first.sourceTile, second.sourceTile)
            assertEquals(first.sourceId, second.sourceId)
            assertEquals(first.encoding, second.encoding)
        }
    }

    @Test
    fun legacyAcquisitionAlsoEstablishesValidationForHeldContent() = runTest {
        val decodes = mutableListOf<RentileMetric>()
        withPreparedRasterizer(rasterizerFor(demPng(), decodeSink(decodes))) { rasterizer, style ->
            val first = rasterizer.acquireTerrainTiles(style, listOf(TILE)).single()
            val held = rasterizer.acquireTerrainTileContent(
                style, listOf(TILE), setOf(first.contentDigest), ResourceAccessMode.CACHE_ONLY,
            ).single()

            assertNull(held.texels)
            assertEquals(first.contentDigest, held.contentDigest)
            assertEquals(1, decodes.size)
        }
    }

    @Test
    fun changedContentAtTheSameUrlReturnsNewDigestAndNewTexels() = runTest {
        val a = demPng()
        val b = demPng(redOffset = 17)
        var requests = 0
        val urls = mutableListOf<String>()
        val decodes = mutableListOf<RentileMetric>()
        val transport = ResourceTransport { request ->
            assertEquals(ResourceClass.DEM_TILE, request.resourceClass)
            urls += request.url
            TransportResponse(200, if (requests++ == 0) a else b)
        }
        withPreparedRasterizer(rasterizerFor(a, decodeSink(decodes), transport = transport)) { rasterizer, style ->
            val first = rasterizer.acquireTerrainTileContent(style, listOf(TILE), emptySet()).single()
            assertTexels(assertNotNull(first.texels))
            val changed = rasterizer.acquireTerrainTileContent(
                style, listOf(TILE), setOf(first.contentDigest), ResourceAccessMode.RELOAD,
            ).single()

            assertEquals(2, requests)
            assertEquals(urls[0], urls[1], "the fixture must replace content at the same URL")
            assertEquals(first.requestedTile, changed.requestedTile)
            assertEquals(first.sourceTile, changed.sourceTile)
            assertNotEquals(first.contentDigest, changed.contentDigest)
            assertTexels(assertNotNull(changed.texels), redOffset = 17)
            assertEquals(2, decodes.size)
        }
    }

    @Test
    fun heldDigestDoesNotBypassVerificationOfChangedStoredBytes() = runTest {
        val a = demPng()
        val b = demPng(redOffset = 17)
        val store = InMemoryRawResourceStore()
        val decodes = mutableListOf<RentileMetric>()
        var requests = 0
        lateinit var key: RawResourceKey
        val transport = ResourceTransport { request ->
            key = RawResourceKey(request.url.sha256Hex(), request.resourceClass)
            TransportResponse(200, if (requests++ == 0) a else b)
        }
        withPreparedRasterizer(rasterizerFor(a, decodeSink(decodes), store, transport)) { rasterizer, style ->
            val first = rasterizer.acquireTerrainTileContent(style, listOf(TILE), emptySet()).single()
            val cached = assertNotNull(store.read(key))
            // Change the bytes but leave A's digest: the held set must not bypass the integrity check.
            store.write(
                key,
                StoredRawResource(bytes = b, contentDigest = first.contentDigest, metadata = cached.metadata),
            )

            val content = rasterizer.acquireTerrainTileContent(
                style, listOf(TILE), setOf(first.contentDigest),
            ).single()

            assertEquals(2, requests, "corrupt stored bytes must be evicted and fetched again")
            assertNotEquals(first.contentDigest, content.contentDigest)
            assertTexels(assertNotNull(content.texels), redOffset = 17)
            assertEquals(2, decodes.size)
            val repaired = assertNotNull(store.read(key))
            assertEquals(content.contentDigest, repaired.contentDigest)
            assertTrue(repaired.bytes.contentEquals(b))
        }
    }

    @Test
    fun unrelatedHeldDigestStillReturnsDecodedTexels() = runTest {
        val decodes = mutableListOf<RentileMetric>()
        withPreparedRasterizer(rasterizerFor(demPng(), decodeSink(decodes))) { rasterizer, style ->
            val madeUpDigest = "0".repeat(64)
            val content = rasterizer.acquireTerrainTileContent(style, listOf(TILE), setOf(madeUpDigest)).single()

            assertNotEquals(madeUpDigest, content.contentDigest)
            assertTexels(assertNotNull(content.texels))
            assertEquals(1, decodes.size)
        }
    }

    @Test
    fun aNewRasterizerMustDecodeEvenWhenTheConsumerHoldsTheActualDigest() = runTest {
        val store = InMemoryRawResourceStore()
        val png = demPng()
        val first = withPreparedRasterizer(rasterizerFor(png, store = store)) { rasterizer, style ->
            rasterizer.acquireTerrainTileContent(style, listOf(TILE), emptySet()).single()
        }
        val decodes = mutableListOf<RentileMetric>()
        val noNetwork = ResourceTransport { error("the second rasterizer must use the shared raw store") }
        withPreparedRasterizer(
            rasterizerFor(png, decodeSink(decodes), store, noNetwork),
        ) { rasterizer, style ->
            val content = rasterizer.acquireTerrainTileContent(
                style, listOf(TILE), setOf(first.contentDigest), ResourceAccessMode.CACHE_ONLY,
            ).single()

            assertEquals(first.contentDigest, content.contentDigest)
            assertTexels(assertNotNull(content.texels))
            assertEquals(1, decodes.size, "another instance's validation is insufficient")
        }
    }

    @Test
    fun aNewRasterizerMustReturnTexelsWhenFetchingAnAlreadyHeldDigest() = runTest {
        val png = demPng()
        val digest = withPreparedRasterizer(rasterizerFor(png)) { rasterizer, style ->
            rasterizer.acquireTerrainTiles(style, listOf(TILE)).single().contentDigest
        }
        val decodes = mutableListOf<RentileMetric>()
        withPreparedRasterizer(rasterizerFor(png, decodeSink(decodes))) { rasterizer, style ->
            val content = rasterizer.acquireTerrainTileContent(style, listOf(TILE), setOf(digest)).single()

            assertEquals(digest, content.contentDigest)
            assertTexels(assertNotNull(content.texels))
            assertEquals(1, decodes.size)
        }
    }

    @Test
    fun texelsAreNotSharedBetweenTwoRequestedTilesBackedByOneSourceTile() = runTest {
        withPreparedRasterizer(rasterizerFor(demPng())) { rasterizer, style ->
            val tiles = rasterizer.acquireTerrainTileContent(
                style, listOf(TileId(3, 0, 0), TileId(3, 1, 0)), emptySet(),
            )

            assertEquals(2, tiles.size)
            assertEquals(tiles[0].sourceTile, tiles[1].sourceTile)
            val first = assertNotNull(tiles[0].texels)
            val second = assertNotNull(tiles[1].texels)
            assertEquals(first, second)
            assertTrue(first.rgba !== second.rgba)
            first.rgba[0] = 0
            assertTexels(second)
        }
    }

    @Test
    fun unheldContentIsDecodedAgainAndDoesNotRetainCallerMutations() = runTest {
        val decodes = mutableListOf<RentileMetric>()
        withPreparedRasterizer(rasterizerFor(demPng(), decodeSink(decodes))) { rasterizer, style ->
            val first = rasterizer.acquireTerrainTileContent(style, listOf(TILE), emptySet()).single()
            val original = assertNotNull(first.texels)
            original.rgba[0] = 0
            val second = rasterizer.acquireTerrainTileContent(style, listOf(TILE), emptySet()).single()

            assertEquals(first.contentDigest, second.contentDigest)
            val fresh = assertNotNull(second.texels)
            assertTrue(original.rgba !== fresh.rgba)
            assertTexels(fresh)
            assertEquals(2, decodes.size, "Rentile must not retain decoded texels")
        }
    }

    @Test
    fun defaultInterfaceBodyReturnsTexelsForEveryTileIncludingHeldDigests() = runTest {
        withPreparedRasterizer(rasterizerFor(demPng())) { rasterizer, style ->
            val requested = listOf(TileId(3, 0, 0), TileId(3, 1, 0))
            val digest = rasterizer.acquireTerrainTiles(style, requested).first().contentDigest
            val legacyImplementation = object : BasemapRasterizer by rasterizer {
                override suspend fun acquireTerrainTileContent(
                    style: PreparedStyle,
                    tiles: List<TileId>,
                    heldContentDigests: Set<String>,
                    resourceAccess: ResourceAccessMode,
                ): List<DemTileContent> = super<BasemapRasterizer>.acquireTerrainTileContent(
                    style, tiles, heldContentDigests, resourceAccess,
                )
            }

            val content = legacyImplementation.acquireTerrainTileContent(style, requested, setOf(digest))

            assertEquals(requested, content.map { it.requestedTile })
            for (tile in content) {
                assertEquals(digest, tile.contentDigest)
                assertTexels(assertNotNull(tile.texels))
            }
            assertTrue(assertNotNull(content[0].texels).rgba !== assertNotNull(content[1].texels).rgba)
        }
    }

    private fun decodeSink(decodes: MutableList<RentileMetric>): MetricsSink = MetricsSink { metric ->
        if (metric.name == MetricName.RESOURCE_DECODED_BYTES) decodes += metric
    }

    private fun rasterizerFor(
        png: ByteArray,
        metricsSink: MetricsSink = MetricsSink.None,
        store: InMemoryRawResourceStore = InMemoryRawResourceStore(),
        transport: ResourceTransport = ResourceTransport { request ->
            when (request.resourceClass) {
                ResourceClass.DEM_TILE -> TransportResponse(200, png)
                else -> error("Unexpected resource class ${request.resourceClass}")
            }
        },
    ): BasemapRasterizer = Rentile.create(
        RentileConfiguration(transport = transport, rawResourceStore = store, metricsSink = metricsSink),
    )

    private suspend fun <T> withPreparedRasterizer(
        rasterizer: BasemapRasterizer,
        block: suspend (BasemapRasterizer, PreparedStyle) -> T,
    ): T = try {
        block(rasterizer, rasterizer.prepare(StyleInput.InlineJson(TERRAIN_STYLE)))
    } finally {
        rasterizer.close()
        rasterizer.awaitClosed()
    }

    private fun assertTexels(texels: DemTexels, redOffset: Int = 0) {
        assertEquals(WIDTH, texels.width)
        assertEquals(HEIGHT, texels.height)
        for (y in 0 until HEIGHT) {
            for (x in 0 until WIDTH) {
                val offset = (y * WIDTH + x) * 4
                val expected = listOf(200 - y * 40 + redOffset, 10 + x * 20, 90 + x + y * 7, 128)
                assertEquals(expected, List(4) { texels.rgba[offset + it].toInt() and 0xff }, "texel at $x,$y")
            }
        }
    }

    // Hand-encoded PNG, as in TerrainDemTexelsTest: no encoder can premultiply the fixture.
    private fun demPng(redOffset: Int = 0): ByteArray {
        val raw = ByteArray(HEIGHT * (1 + WIDTH * 4))
        var cursor = 0
        for (y in 0 until HEIGHT) {
            raw[cursor++] = 0 // filter type 0: None
            for (x in 0 until WIDTH) {
                for (channel in listOf(200 - y * 40 + redOffset, 10 + x * 20, 90 + x + y * 7, 128)) {
                    raw[cursor++] = channel.toByte()
                }
            }
        }
        val header = be32(WIDTH) + be32(HEIGHT) + listOf(8, 6, 0, 0, 0).map(Int::toByte)
        return (
            listOf(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).map(Int::toByte) +
                chunk("IHDR", header) + chunk("IDAT", zlibStored(raw)) + chunk("IEND", emptyList())
            ).toByteArray()
    }

    private fun be32(value: Int): List<Byte> = listOf(
        (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte(),
    )

    private fun chunk(type: String, data: List<Byte>): List<Byte> {
        val typed = type.map { it.code.toByte() } + data
        return be32(data.size) + typed + be32(crc32(typed))
    }

    private fun zlibStored(raw: ByteArray): List<Byte> = buildList {
        val length = raw.size
        add(0x78.toByte())
        add(0x01.toByte())
        add(0x01.toByte())
        add(length.toByte())
        add((length ushr 8).toByte())
        add(length.inv().toByte())
        add((length.inv() ushr 8).toByte())
        addAll(raw.toList())
        addAll(be32(adler32(raw)))
    }

    private fun crc32(bytes: List<Byte>): Int {
        var crc = 0.inv()
        for (byte in bytes) {
            crc = crc xor (byte.toInt() and 0xff)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor -0x12477ce0 else crc ushr 1 }
        }
        return crc.inv()
    }

    private fun adler32(bytes: ByteArray): Int {
        var a = 1
        var b = 0
        for (byte in bytes) {
            a = (a + (byte.toInt() and 0xff)) % 65_521
            b = (b + a) % 65_521
        }
        return (b shl 16) or a
    }

    private companion object {
        const val WIDTH = 4
        const val HEIGHT = 3
        val TILE = TileId(3, 2, 1)
        const val TERRAIN_STYLE: String =
            """{"version":8,"sources":{"dem":{"type":"raster-dem","tiles":["https://tiles.example.test/{z}/{x}/{y}.png"],"tileSize":256,"maxzoom":2,"encoding":"terrarium"}},"terrain":{"source":"dem"},"layers":[]}"""
    }
}
