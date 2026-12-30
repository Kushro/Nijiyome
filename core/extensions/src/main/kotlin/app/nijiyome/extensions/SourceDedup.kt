// SPDX-License-Identifier: AGPL-3.0-or-later
package app.nijiyome.extensions

import app.nijiyome.model.SourceCandidate
import app.nijiyome.model.SourceKind
import java.util.Locale

/**
 * BUG-086: with the same extension installed on the phone and on the linked PC, every source came twice ("Toko · anizone" and
 * "Toko · sala · anizone", the same SubsPlease torrent twice). A PC source that duplicates a local one is dropped: the local one does
 * not depend on the PC being reachable. Torrents match by info-hash; web sources by extension name (the PC's "Toko · sala" is "Toko"),
 * server label, quality and audio / subtitle languages (their URLs differ: the PC's go through its media proxy). Pure, JVM-tested.
 */
object SourceDedup {
    fun withoutRemoteDuplicates(local: List<SourceCandidate>, remote: List<SourceCandidate>): List<SourceCandidate> {
        val mergedLocal = mergeDuplicateTorrents(local)
        if (remote.isEmpty()) return mergedLocal
        val indexByKey = HashMap<String, Int>(mergedLocal.size * 2)
        mergedLocal.forEachIndexed { idx, c -> indexByKey.putIfAbsent(key(c), idx) }
        val keptRemote = ArrayList<SourceCandidate>(remote.size)
        val remoteTorrentByKey = HashMap<String, Int>()
        for (r in remote) {
            val k = key(r)
            val idx = indexByKey[k]
            if (idx != null) {
                if (mergedLocal[idx].kind == SourceKind.TORRENT && r.kind == SourceKind.TORRENT) {
                    mergedLocal[idx] = mergeTorrent(mergedLocal[idx], r)
                }
                continue
            }
            if (r.kind == SourceKind.TORRENT && r.torrent != null) {
                val rIdx = remoteTorrentByKey[k]
                if (rIdx != null) {
                    keptRemote[rIdx] = mergeTorrent(keptRemote[rIdx], r)
                    continue
                }
                remoteTorrentByKey[k] = keptRemote.size
            }
            keptRemote += r
        }
        return mergedLocal + keptRemote
    }

    private fun mergeDuplicateTorrents(list: List<SourceCandidate>): MutableList<SourceCandidate> {
        val out = ArrayList<SourceCandidate>(list.size)
        val torrentIdxByKey = HashMap<String, Int>()
        for (c in list) {
            if (c.kind == SourceKind.TORRENT && c.torrent != null) {
                val k = key(c)
                val prevIdx = torrentIdxByKey[k]
                if (prevIdx != null) {
                    out[prevIdx] = mergeTorrent(out[prevIdx], c)
                    continue
                }
                torrentIdxByKey[k] = out.size
            }
            out += c
        }
        return out
    }

    /**
     * Merges metadata from [extra] (same torrent info-hash from another index or remote provider) into [primary], keeping [primary]'s
     * identity (`extId`, `extName`, `label`) while taking known seeders, richer magnet trackers, quality, language hints and release tags.
     */
    fun mergeTorrent(primary: SourceCandidate, extra: SourceCandidate): SourceCandidate {
        val p = primary.torrent ?: return primary
        val t = extra.torrent ?: return primary
        val mergedMagnet = pickMagnet(p.magnet, t.magnet)
        val mergedTags = primary.tags.copy(
            group = primary.tags.group ?: extra.tags.group,
            title = primary.tags.title ?: extra.tags.title,
            season = primary.tags.season ?: extra.tags.season,
            episodes = primary.tags.episodes ?: extra.tags.episodes,
            source = primary.tags.source ?: extra.tags.source,
            resolution = if (primary.tags.resolution.rank() >= extra.tags.resolution.rank()) primary.tags.resolution else extra.tags.resolution,
            codec = primary.tags.codec ?: extra.tags.codec,
            bitDepth = primary.tags.bitDepth ?: extra.tags.bitDepth,
            dualAudio = primary.tags.dualAudio || extra.tags.dualAudio,
            multiSub = primary.tags.multiSub || extra.tags.multiSub,
            batch = primary.tags.batch || extra.tags.batch,
            seadexBest = primary.tags.seadexBest || extra.tags.seadexBest,
        )
        return primary.copy(
            quality = if (primary.quality.rank() >= extra.quality.rank()) primary.quality else extra.quality,
            container = primary.container ?: extra.container,
            subs = (primary.subs + extra.subs).distinct(),
            dubs = (primary.dubs + extra.dubs).distinct(),
            note = primary.note ?: extra.note,
            torrent = p.copy(
                seeders = listOfNotNull(p.seeders, t.seeders).maxOrNull(),
                leechers = maxOf(p.leechers, t.leechers),
                sizeBytes = p.sizeBytes ?: t.sizeBytes,
                magnet = mergedMagnet,
            ),
            tags = mergedTags,
        )
    }

    private fun pickMagnet(a: String?, b: String?): String? {
        if (a.isNullOrBlank()) return b
        if (b.isNullOrBlank()) return a
        val aTrackers = a.split("&tr=").size - 1
        val bTrackers = b.split("&tr=").size - 1
        return if (bTrackers > aTrackers) b else a
    }

    internal fun key(c: SourceCandidate): String = when (c.kind) {
        SourceKind.TORRENT -> "t|" + (c.torrent?.infoHash?.lowercase(Locale.ROOT) ?: "${norm(c.extName)}|${norm(c.label)}")
        SourceKind.WEB -> listOf(
            "w",
            norm(baseName(c.extName)),
            norm(c.label),
            c.quality.name,
            c.dubs.map { it.lowercase(Locale.ROOT) }.sorted().joinToString(","),
            c.subs.map { it.lowercase(Locale.ROOT) }.sorted().joinToString(","),
            c.web?.embed == true,
        ).joinToString("|")
    }

    /** "Toko · sala" (a PC server's name for its copy) -> "Toko". */
    private fun baseName(extName: String): String = extName.substringBefore(" · ")

    private fun norm(s: String): String = s.trim().lowercase(Locale.ROOT)
}
