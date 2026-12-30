// SPDX-License-Identifier: AGPL-3.0-or-later
package app.nijiyome.extensions

import app.nijiyome.model.Quality
import app.nijiyome.model.SourceCandidate
import app.nijiyome.model.SourceKind
import app.nijiyome.model.TorrentInfo
import app.nijiyome.model.WebInfo
import kotlin.test.Test
import kotlin.test.assertEquals

/** BUG-086: OG5 listed 94 sources, each local Toko / Latino source again as "… · sala · …" from the PC. */
class SourceDedupTest {
    private fun web(ext: String, name: String, label: String, url: String, q: Quality = Quality.P1080, dubs: List<String> = emptyList()) =
        SourceCandidate(ext, name, SourceKind.WEB, label, quality = q, dubs = dubs, web = WebInfo(url))

    private fun torrent(ext: String, name: String, hash: String) =
        SourceCandidate(ext, name, SourceKind.TORRENT, "SubsPlease", torrent = TorrentInfo(hash))

    @Test
    fun pcCopiesOfLocalSourcesAreDropped() {
        val local = listOf(
            web("nijiyome.extension.toko", "Toko", "anizone", "https://cdn.example/a.m3u8"),
            torrent("nijiyome.extension.toko", "Toko", "57e72d46a0c1ba4c4b3dbd0e9af87d45cd0a3fcb"),
        )
        val remote = listOf(
            web("server:pc/toko", "Toko · sala", "anizone", "http://192.168.1.43:8099/api/server/v1/media/x"),
            torrent("server:pc/toko", "Toko · sala", "57E72D46A0C1BA4C4B3DBD0E9AF87D45CD0A3FCB"),
            web("server:pc/toko", "Toko · sala", "anizone", "http://192.168.1.43:8099/api/server/v1/media/y", q = Quality.P720),
            web("server:pc/toko", "Toko · sala", "anizone", "http://192.168.1.43:8099/api/server/v1/media/z", dubs = listOf("es")),
            web("server:pc/hdb", "HentaiDB · sala", "x", "http://192.168.1.43:8099/api/server/v1/media/w"),
        )
        val out = SourceDedup.withoutRemoteDuplicates(local, remote)
        assertEquals(local + remote.drop(2), out, "only exact duplicates go; other qualities, dubs and PC-only sources stay")
    }

    @Test
    fun withoutLocalSourcesThePcListIsKept() {
        val remote = listOf(web("server:pc/toko", "Toko · sala", "anizone", "http://pc/x"))
        assertEquals(remote, SourceDedup.withoutRemoteDuplicates(emptyList(), remote))
    }

    @Test
    fun duplicateRemoteTorrentEnrichesLocalMetadata() {
        val hash = "57e72d46a0c1ba4c4b3dbd0e9af87d45cd0a3fcb"
        val local = listOf(
            SourceCandidate(
                extId = "toko", extName = "Toko", kind = SourceKind.TORRENT, label = "Erai-raws",
                quality = Quality.UNKNOWN, torrent = TorrentInfo(hash),
            ),
        )
        val remote = listOf(
            SourceCandidate(
                extId = "stremio:torrentio", extName = "Torrentio", kind = SourceKind.TORRENT, label = "Erai-raws",
                quality = Quality.P1080, subs = listOf("es-419", "en"), dubs = listOf("ja"),
                torrent = TorrentInfo(hash, sizeBytes = 15_000_000_000L, seeders = 140, leechers = 9),
                tags = app.nijiyome.model.ReleaseTags(multiSub = true, batch = true),
            ),
        )
        val out = SourceDedup.withoutRemoteDuplicates(local, remote)
        assertEquals(1, out.size)
        val merged = out.single()
        assertEquals("toko", merged.extId)
        assertEquals(Quality.P1080, merged.quality)
        assertEquals(listOf("es-419", "en"), merged.subs)
        assertEquals(listOf("ja"), merged.dubs)
        assertEquals(140, merged.torrent!!.seeders)
        assertEquals(true, merged.tags.multiSub)
        assertEquals(true, merged.tags.batch)
    }

    @Test
    fun duplicateRemoteTorrentsAcrossExternalSourcesAreMerged() {
        val hash = "a1b2c3d4e5f60718293a4b5c6d7e8f9012345678"
        val fromServer = SourceCandidate(
            extId = "server:pc/toko", extName = "Toko · pc", kind = SourceKind.TORRENT, label = "Erai-raws",
            quality = Quality.P1080, torrent = TorrentInfo(hash, seeders = 120),
            tags = app.nijiyome.model.ReleaseTags(batch = true),
        )
        val fromStremio = SourceCandidate(
            extId = "stremio:torrentio", extName = "Torrentio", kind = SourceKind.TORRENT, label = "Erai-raws",
            quality = Quality.P1080, subs = listOf("es-419", "en"),
            torrent = TorrentInfo(hash, seeders = 90, sizeBytes = 15_000_000_000L),
            tags = app.nijiyome.model.ReleaseTags(multiSub = true),
        )
        val out = SourceDedup.withoutRemoteDuplicates(emptyList(), listOf(fromServer, fromStremio))
        assertEquals(1, out.size)
        val merged = out.single()
        assertEquals(120, merged.torrent!!.seeders)
        assertEquals(15_000_000_000L, merged.torrent!!.sizeBytes)
        assertEquals(listOf("es-419", "en"), merged.subs)
        assertEquals(true, merged.tags.multiSub)
        assertEquals(true, merged.tags.batch)
    }
}
