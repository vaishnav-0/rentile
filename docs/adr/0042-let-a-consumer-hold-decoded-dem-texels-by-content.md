# Let a consumer hold decoded DEM texels by content

Repeated terrain acquisition reads and verifies the raw resource on every call, then decodes it
and copies its texels even when a renderer already holds those texels. Keeping decoded terrain
by tile id or URL alone is unsafe: a provider can replace the encoded content at the same URL.

`BasemapRasterizer.acquireTerrainTileContent` accepts the content digests whose decoded texels
the consumer holds. It preserves `acquireTerrainTiles` acquisition and absence semantics and
returns `DemTileContent` without encoded bytes, avoiding an unnecessary encoded-buffer copy.
After verifying the current bytes' digest, Rentile may omit texels only for a held digest whose
content this rasterizer has already decoded and validated with a retaining decode. A cache hit
still reads and hashes the stored bytes and checks the stored digest. Fetches still decode to
validate before storing; RELOAD, CACHE_ONLY, corrupt-entry removal and single flight retain their
existing meaning. The default interface implementation returns texels for every result.

Rentile keeps no pixel cache. The consumer owns the decoded-content lifetime and memory budget,
so retaining another decoded copy inside Rentile would duplicate that memory. Each acquirer
instead remembers only a digest and its validated width and height in a mutex-protected LRU
bounded to 4096 entries. Every successful retaining decode fills this record, including the
existing `acquireTerrainTiles` path. Skipped decodes still enforce raster limits and observe
payload dimensions, but do not emit a decoded-byte metric. Eviction or a fresh rasterizer makes
a later acquisition decode again, even if the consumer holds the digest.

A consumer must advertise only digests for which it actually holds usable texels throughout the
acquisition and consumption of its results. It adopts non-null texels, whose array is fresh and
owned by the caller, or resolves null texels from its own storage using the returned content
digest. It must accept non-null texels even for an advertised digest. It must use the returned
digest rather than a requested tile id or URL as the decoded-content key; changed bytes at the
same URL produce a different digest and decoded texels. The existing encoded DEM API remains
available. The additive class and default interface member are included in the ABI dumps.
