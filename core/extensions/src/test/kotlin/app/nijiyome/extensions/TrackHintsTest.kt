// SPDX-License-Identifier: AGPL-3.0-or-later
package app.nijiyome.extensions

import kotlin.test.Test
import kotlin.test.assertTrue

class TrackHintsTest {
    @Test
    fun parsesNyaaDualAudioMultiSubAndDubTags() {
        val trix = Candidates.parseTrackHints(
            releaseName = "[Trix] The Laid-Off Cheat-Granting Mage Enjoys a Second Lease on Life S01E08 [WEBRip 1080p AV1 Opus] (Dual Audio, Multi-Subs)",
            note = null,
            label = "Trix",
            existingSubs = emptyList(),
            existingDubs = listOf("ja"),
            explicitDualAudio = false,
            explicitIsDub = false,
        )
        assertTrue(trix.dualAudio)
        assertTrue(trix.multiSub)
        assertTrue("ja" in trix.dubs && "en" in trix.dubs)

        val yameii = Candidates.parseTrackHints(
            releaseName = "[Yameii] The Laid-Off Cheat-Granting Mage Enjoys a Second Lease on Life - S01E08 [English Dub] [CR WEB-DL 1080p H264]",
            note = null,
            label = "Yameii",
            existingSubs = emptyList(),
            existingDubs = emptyList(),
            explicitDualAudio = false,
            explicitIsDub = false,
        )
        assertTrue("en" in yameii.dubs)

        val multiDub = Candidates.parseTrackHints(
            releaseName = "[Group] Show S01E01 [Multi-Dub] [JA+EN+ES] [EN/ES/PT/FR]",
            note = null,
            label = "Group",
            existingSubs = emptyList(),
            existingDubs = emptyList(),
            explicitDualAudio = false,
            explicitIsDub = false,
        )
        assertTrue(multiDub.dualAudio)
        assertTrue(multiDub.multiSub)
        assertTrue(multiDub.dubs.containsAll(listOf("ja", "en", "es")))
        assertTrue(multiDub.subs.containsAll(listOf("en", "es", "pt", "fr")))

        val lat = Candidates.parseTrackHints(
            releaseName = null,
            note = "Audio Latino · Sub Esp",
            label = "Server 1",
            existingSubs = emptyList(),
            existingDubs = emptyList(),
            explicitDualAudio = false,
            explicitIsDub = false,
        )
        assertTrue("es-419" in lat.dubs)
        assertTrue("es" in lat.subs)
    }

    @Test
    fun parsesEraiRawsMultipleSubtitleAndSeparateBracketLanguageTags() {
        val ngnl = Candidates.parseTrackHints(
            releaseName = "[Erai-raws] No Game No Life - 01 ~ 12 [1080p][Multiple Subtitle]",
            note = null,
            label = "Erai-raws",
            existingSubs = emptyList(),
            existingDubs = listOf("ja"),
            explicitDualAudio = false,
            explicitIsDub = false,
        )
        assertTrue(ngnl.multiSub)
        assertTrue("ja" in ngnl.dubs)

        val eraiBrackets = Candidates.parseTrackHints(
            releaseName = "[Erai-raws] Kimetsu no Yaiba - 03 [1080p CR WEB-DL AVC AAC][MultiSub][ENG][POR-BR][SPA-LA][SPA][ARA][FRE][GER][ITA][RUS]",
            note = null,
            label = "Erai-raws",
            existingSubs = emptyList(),
            existingDubs = listOf("ja"),
            explicitDualAudio = false,
            explicitIsDub = false,
        )
        assertTrue(eraiBrackets.multiSub)
        assertTrue(eraiBrackets.subs.containsAll(listOf("en", "pt-br", "es-419", "es", "ar", "fr", "de", "it", "ru")))
        assertTrue("es-419" !in eraiBrackets.dubs)
    }

    @Test
    fun disambiguatesSubtitlesFromDubsAndAvoidsTitleFalsePositives() {
        val subLatino = Candidates.parseTrackHints(
            releaseName = "[Fansub] Show - 01 [1080p][Sub Latino]",
            note = null,
            label = "Fansub",
            existingSubs = emptyList(),
            existingDubs = emptyList(),
            explicitDualAudio = false,
            explicitIsDub = false,
        )
        assertTrue("es-419" in subLatino.subs)
        assertTrue("es-419" !in subLatino.dubs)

        val subCast = Candidates.parseTrackHints(
            releaseName = "[Fansub] Show - 01 [1080p][Sub Castellano]",
            note = null,
            label = "Fansub",
            existingSubs = emptyList(),
            existingDubs = emptyList(),
            explicitDualAudio = false,
            explicitIsDub = false,
        )
        assertTrue("es-es" in subCast.subs)
        assertTrue("es-es" !in subCast.dubs)

        val gerSub = Candidates.parseTrackHints(
            releaseName = "[Fansub] Show - 01 [1080p][Deutsch Sub]",
            note = null,
            label = "Fansub",
            existingSubs = emptyList(),
            existingDubs = emptyList(),
            explicitDualAudio = false,
            explicitIsDub = false,
        )
        assertTrue("de" in gerSub.subs)
        assertTrue("de" !in gerSub.dubs)

        val spaDub = Candidates.parseTrackHints(
            releaseName = "[Group] Show - 01 [1080p][Spanish Dub]",
            note = null,
            label = "Group",
            existingSubs = emptyList(),
            existingDubs = emptyList(),
            explicitDualAudio = false,
            explicitIsDub = false,
        )
        assertTrue("es" in spaDub.dubs)
        assertTrue("en" !in spaDub.dubs)

        val japLat = Candidates.parseTrackHints(
            releaseName = "[Group] Show - 01 [1080p][JAP+LAT][SubEsp]",
            note = null,
            label = "Group",
            existingSubs = emptyList(),
            existingDubs = emptyList(),
            explicitDualAudio = false,
            explicitIsDub = false,
        )
        assertTrue(japLat.dualAudio)
        assertTrue(japLat.dubs.containsAll(listOf("ja", "es-419")))
        assertTrue("es" in japLat.subs)

        val titleGuard = Candidates.parseTrackHints(
            releaseName = "[Group] Latino Hero - 01 [1080p][ENG]",
            note = null,
            label = "Group",
            existingSubs = emptyList(),
            existingDubs = emptyList(),
            explicitDualAudio = false,
            explicitIsDub = false,
        )
        assertTrue("es-419" !in titleGuard.dubs)
        assertTrue("en" in titleGuard.subs)
    }

    @Test
    fun parsesEmojiFlagsInTorrentioStyleNotes() {
        val multiSubFlags = Candidates.parseTrackHints(
            releaseName = "[Erai-raws] No Game No Life - 01 ~ 12 [1080p][Multiple Subtitle]",
            note = "👤 120 💾 15.2 GB ⚙️ NyaaSi\n🇬🇧 / 🇪🇸 / 🇲🇽 / 🇧🇷",
            label = "Torrentio",
            existingSubs = emptyList(),
            existingDubs = emptyList(),
            explicitDualAudio = false,
            explicitIsDub = false,
        )
        assertTrue(multiSubFlags.multiSub)
        assertTrue(multiSubFlags.subs.containsAll(listOf("en", "es-es", "es-419", "pt-br")))

        val multiAudioFlags = Candidates.parseTrackHints(
            releaseName = "[Judas] Show S01 [BD 1080p]",
            note = "Multi Audio / 🇯🇵 / 🇬🇧 / 🇲🇽",
            label = "Torrentio",
            existingSubs = emptyList(),
            existingDubs = emptyList(),
            explicitDualAudio = false,
            explicitIsDub = false,
        )
        assertTrue(multiAudioFlags.dualAudio)
        assertTrue(multiAudioFlags.dubs.containsAll(listOf("ja", "en", "es-419")))
    }
}
