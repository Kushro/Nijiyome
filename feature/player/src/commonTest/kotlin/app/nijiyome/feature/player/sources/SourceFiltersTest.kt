// SPDX-License-Identifier: AGPL-3.0-or-later
package app.nijiyome.feature.player.sources

import app.nijiyome.model.EpisodeRange
import app.nijiyome.model.Quality
import app.nijiyome.model.RankedSource
import app.nijiyome.model.ReleaseSource
import app.nijiyome.model.ReleaseTags
import app.nijiyome.model.SourceCandidate
import app.nijiyome.model.SourceKind
import app.nijiyome.model.TorrentInfo
import app.nijiyome.model.VideoCodec
import app.nijiyome.model.WebInfo
import app.nijiyome.player.CodecCaps
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Ported from the desktop tests of tk-ui/src/components/sources.rs.
class SourceFiltersTest {
    private fun vm(label: String, kind: SourceKind, quality: Quality, reliability: Float, tags: ReleaseTags) = RankedSource(
        candidate = SourceCandidate(
            extId = "ext",
            extName = "Ext",
            kind = kind,
            label = label,
            quality = quality,
            reliability = reliability,
            web = if (kind == SourceKind.WEB) WebInfo("https://cdn.example/$label") else null,
            torrent = if (kind == SourceKind.TORRENT) TorrentInfo("b".repeat(40)) else null,
            tags = tags,
        ),
        score = 0f,
    )

    private fun sample() = listOf(
        vm(
            "Judas", SourceKind.TORRENT, Quality.P1080, 0.95f,
            ReleaseTags(
                group = "Judas", source = ReleaseSource.BD, resolution = Quality.P1080, codec = VideoCodec.HEVC, bitDepth = 10,
                dualAudio = true, multiSub = true, batch = true, episodes = EpisodeRange(1, 12), seadexBest = true,
            ),
        ),
        vm("Alpha", SourceKind.WEB, Quality.P1080, 0.8f, ReleaseTags()),
        vm("SubsPlease", SourceKind.TORRENT, Quality.P720, 0.5f, ReleaseTags(group = "SubsPlease", source = ReleaseSource.WEB, resolution = Quality.P720)),
    )

    private fun labels(list: List<RankedSource>) = list.map { it.candidate.label }

    @Test
    fun defaultFiltersKeepEverythingInOrder() {
        val f = SourceFilters()
        assertEquals(listOf("Judas", "Alpha", "SubsPlease"), labels(f.apply(sample())))
        assertEquals(0, f.active())
    }

    @Test
    fun filtersCombineAndNeverReorder() {
        val list = sample()
        var f = SourceFilters(kind = SourceKind.TORRENT)
        assertEquals(listOf("Judas", "SubsPlease"), labels(f.apply(list)))
        f = f.copy(sources = f.sources.toggled(ReleaseSource.WEB).toggled(ReleaseSource.BD))
        assertEquals(listOf("Judas", "SubsPlease"), labels(f.apply(list)))
        f = f.copy(sources = f.sources.toggled(ReleaseSource.WEB))
        assertEquals(listOf("Judas"), labels(f.apply(list)))
        assertEquals(1, f.active())
        f = SourceFilters(resolutions = setOf(Quality.P1080))
        assertEquals(listOf("Judas", "Alpha"), labels(f.apply(list)))
        f = f.copy(tenBit = true)
        assertEquals(listOf("Judas"), labels(f.apply(list)))
        f = SourceFilters(batch = true, seadexBest = true, dualAudio = true, multiSub = true)
        assertEquals(listOf("Judas"), labels(f.apply(list)))
        assertEquals(4, f.active())
        assertTrue(SourceFilters(codecs = setOf(VideoCodec.AV1)).apply(list).isEmpty())
    }

    @Test
    fun reliabilityFloorToggles() {
        val list = sample()
        var f = SourceFilters().toggleFloor(RelFloor.MID)
        assertEquals(listOf("Judas", "Alpha"), labels(f.apply(list)))
        f = f.toggleFloor(RelFloor.HIGH)
        assertEquals(listOf("Judas"), labels(f.apply(list)))
        f = f.toggleFloor(RelFloor.HIGH)
        assertEquals(null, f.minReliability)
        assertEquals(3, f.apply(list).size)
    }

    @Test
    fun deviceFilterHidesWhatTheDecodersCannotPlay() {
        val noHevc10 = CodecCaps(hevc = true, hevcMain10 = false, av1 = true, av1Main10 = true)
        val f = SourceFilters(deviceCompatible = true)
        assertEquals(listOf("Alpha", "SubsPlease"), labels(f.apply(sample(), noHevc10)))
        assertEquals(3, f.apply(sample(), CodecCaps.ALL).size)
        assertTrue(FilterOptions.of(sample(), noHevc10).deviceIncompatible)
    }

    @Test
    fun optionsOnlyOfferWhatTheListHas() {
        val o = FilterOptions.of(sample())
        assertEquals(listOf(ReleaseSource.BD, ReleaseSource.WEB), o.sources)
        assertEquals(listOf(Quality.P1080, Quality.P720), o.resolutions)
        assertEquals(listOf(VideoCodec.HEVC), o.codecs)
        assertTrue(o.tenBit && o.dualAudio && o.multiSub && o.batch && o.seadexBest && o.anyFeature)
        assertEquals(FilterOptions(), FilterOptions.of(emptyList()))
    }

    @Test
    fun tagChipsFollowTheTags() {
        val list = sample()
        val chips = tagChips(list[0])
        // SeaDex best, (group == label: no chip), BD, 1080p, HEVC, 10-bit, dual audio, multi-sub, batch
        assertEquals(
            listOf(
                TagChip.SeadexBest, TagChip.Code("BD"), TagChip.Code("1080p"), TagChip.Code("HEVC"), TagChip.BitDepth(10),
                TagChip.DualAudio, TagChip.MultiSub, TagChip.Batch(1, 12),
            ),
            chips,
        )
        val other = list[2].copy(candidate = list[2].candidate.copy(label = "SubsPlease 720p"))
        assertEquals(TagChip.Group("SubsPlease"), tagChips(other)[0])
        assertTrue(tagChips(list[1]).isEmpty(), "web rows without tags get no chips")
    }

    @Test
    fun saveableEncodingRoundTrips() {
        val f = SourceFilters(
            kind = SourceKind.WEB, sources = setOf(ReleaseSource.BD), resolutions = setOf(Quality.P720), codecs = setOf(VideoCodec.HEVC),
            tenBit = true, batch = true, minReliability = RelFloor.HIGH, deviceCompatible = true,
            debridOnly = true, audioModes = setOf(AudioFilter.DUB, AudioFilter.MULTI_DUB),
            audioLangs = setOf("ES-419", "JA"), subLangs = setOf("ES", "EN"),
        )
        assertEquals(f, SourceFilters.decode(f.encode()))
        assertEquals(SourceFilters(), SourceFilters.decode(SourceFilters().encode()))
        assertEquals(SourceFilters(kind = SourceKind.WEB), f.cleared())
    }

    @Test
    fun debridAudioModesAndLanguageFiltersWork() {
        val cachedDual = RankedSource(
            candidate = app.nijiyome.model.SourceCandidate(
                extId = "toko", extName = "Toko", kind = SourceKind.TORRENT, label = "Trix",
                quality = Quality.P1080, subs = listOf("es-419", "en", "pt-br"), dubs = listOf("ja", "en"),
                tags = ReleaseTags(dualAudio = true, multiSub = true),
                debrid = app.nijiyome.model.torrent.DebridStatus(app.nijiyome.model.torrent.DebridService.TORBOX, cached = true),
            ),
            score = 0.9f, extEnabled = true, recommended = true, picked = false,
        )
        val multiDub = RankedSource(
            candidate = app.nijiyome.model.SourceCandidate(
                extId = "toko", extName = "Toko", kind = SourceKind.TORRENT, label = "Multi",
                quality = Quality.P1080, subs = listOf("en"), dubs = listOf("ja", "en", "es-419"),
                tags = ReleaseTags(dualAudio = true),
            ),
            score = 0.8f, extEnabled = true, recommended = false, picked = false,
        )
        val subOnly = RankedSource(
            candidate = app.nijiyome.model.SourceCandidate(
                extId = "toko", extName = "Toko", kind = SourceKind.WEB, label = "SubOnly",
                quality = Quality.P720, subs = listOf("fr"), dubs = listOf("ja"),
            ),
            score = 0.7f, extEnabled = true, recommended = false, picked = false,
        )
        val all = listOf(cachedDual, multiDub, subOnly)
        val opts = FilterOptions.of(all)
        assertTrue(opts.debridCached)
        assertTrue(AudioFilter.MULTI_DUB in opts.audioModes)
        assertTrue(AudioFilter.DUB in opts.audioModes)
        assertTrue("ES-419" in opts.audioLangs)
        assertTrue("FR" in opts.subLangs)

        assertEquals(listOf("Trix"), SourceFilters(debridOnly = true).apply(all).map { it.candidate.label })
        assertEquals(listOf("Multi"), SourceFilters(audioModes = setOf(AudioFilter.MULTI_DUB)).apply(all).map { it.candidate.label })
        assertEquals(listOf("Multi"), SourceFilters(audioLangs = setOf("ES")).apply(all).map { it.candidate.label })
        assertEquals(listOf("Trix"), SourceFilters(subLangs = setOf("ES")).apply(all).map { it.candidate.label })
        assertEquals(listOf("SubOnly"), SourceFilters(subLangs = setOf("FR")).apply(all).map { it.candidate.label })
    }

    @Test
    fun reliabilityTonesAndLanguages() {
        assertEquals(RelTone.HIGH, reliabilityTone(0.9f))
        assertEquals(RelTone.MID, reliabilityTone(0.7f))
        assertEquals(RelTone.LOW, reliabilityTone(0.69f))
        assertEquals("ES · EN", langsLabel(listOf("es", "en")))
        assertEquals(null, langsLabel(emptyList()))
    }

    @Test
    fun trackNamesBecomeShortCodes() {
        // BUG-065: Crunchyroll-style names from nebula-megaplay took two lines in the phone's card.
        assertEquals("EN", langCode("ENGLISH (CR ENGLISH)"))
        assertEquals("PT-BR", langCode("PORTUGUESE (CR PORTUGUESE(BRAZIL))"))
        assertEquals("ES-419", langCode("SPANISH (CR SPANISH(LATIN AMERICA))"))
        assertEquals("ES-ES", langCode("SPANISH (SPAIN)"))
        assertEquals("ZH-HANT", langCode("CHINESE (CR CHINESE(TRADITIONAL))"))
        assertEquals("ES-419", langCode("es-419"))
        assertEquals("KLINGON", langCode("klingon"))
    }

    @Test
    fun longListsPutThePreferredFirstAndEndInPlusN() {
        val subs = listOf("ENGLISH (CR ENGLISH)", "ENGLISH (FORCED)", "PORTUGUESE (BRAZIL)", "SPANISH (LATIN AMERICA)", "SPANISH (SPAIN)",
            "ARABIC", "FRENCH", "GERMAN", "ITALIAN")
        assertEquals("ES-419 · ES-ES · EN · PT-BR · AR +3", langsShort(subs, "es"))
        assertEquals("JA", langsShort(listOf("ja", "JAPANESE"), "ja"))
        assertNull(langsShort(emptyList(), "es"))
    }

    @Test
    fun unenumeratedMultiSubMatchesCommonSubtitleLanguageFilterAndNormalizesIso3() {
        assertEquals("ES-419", langCode("spa-la"))
        assertEquals("PT-BR", langCode("por-br"))
        assertEquals("ES", langCode("esp"))
        assertEquals("EN", langCode("eng"))

        val eraiBatch = RankedSource(
            candidate = SourceCandidate(
                extId = "toko", extName = "Toko", kind = SourceKind.TORRENT, label = "Erai-raws",
                quality = Quality.P1080, subs = emptyList(), dubs = listOf("ja"),
                tags = ReleaseTags(group = "Erai-raws", multiSub = true, batch = true, episodes = EpisodeRange(1, 12)),
            ),
            score = 0.85f,
        )
        val engOnly = RankedSource(
            candidate = SourceCandidate(
                extId = "toko", extName = "Toko", kind = SourceKind.TORRENT, label = "SubsPlease",
                quality = Quality.P1080, subs = listOf("en"), dubs = listOf("ja"),
            ),
            score = 0.8f,
        )
        val filtered = SourceFilters(subLangs = setOf("ES")).apply(listOf(eraiBatch, engOnly))
        assertEquals(listOf("Erai-raws"), filtered.map { it.candidate.label })
    }
}
