// SPDX-License-Identifier: AGPL-3.0-or-later
package app.nijiyome.extensions

import app.nijiyome.model.Container
import app.nijiyome.model.EMBED_CONTAINER_LABEL
import app.nijiyome.model.INITIAL_RELIABILITY
import app.nijiyome.model.Quality
import app.nijiyome.model.ReleaseTags
import app.nijiyome.model.SourceCandidate
import app.nijiyome.model.SourceKind
import app.nijiyome.model.SubtitleTrack
import app.nijiyome.model.TorrentInfo
import app.nijiyome.model.WebInfo
import app.nijiyome.release.langCodes
import app.nijiyome.release.parseRelease
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.roundToLong

// Port of apps/desktop-native/crates/tk-ext/src/candidates.rs (docs/redesign/10 §6, 12 §3.6 / §4 e): route bodies -> SourceCandidate.
// Every selector field is optional in the extension output; nothing here throws; an entry that cannot be listed at all (torrent
// without a hash, a web entry without URL) is skipped. parity wave B (16 §3.3, worker t): an `embed` page is listed as a web candidate
// with `WebInfo.embed = true` and `container = EMBED_CONTAINER_LABEL` (played through the EmbedSniffer). Torrent entries also accept Toko's field names (torrentTitle, magnetLink, releaseGroup, fileSize,
// isBest): the release name is parsed with :core:release parseRelease into SourceCandidate.tags.

object Candidates {
    /**
     * Routes `resolveCandidates` asks one enabled, runnable extension, in order, each only if `apiServer.routes` allows it: `torrent` for
     * `torrent` extensions; `stream` for `custom` / `onlinestream` ones, plus `torrent` when their manifest lists it explicitly in
     * `apiServer.routes` (the default list does not count) or their bundle exposes `torrentAll` ([exposesTorrentAll]).
     */
    fun candidateRoutes(m: ExtensionManifest, exposesTorrentAll: Boolean): List<String> {
        val gated = m.enabledAggregateRoutes
        if (m.type == ExtensionType.TORRENT) return if ("torrent" in gated) listOf("torrent") else emptyList()
        val api = m.apiServer
        val listsTorrent = api != null && api.routesExplicit && "torrent" in api.routes
        val out = ArrayList<String>(2)
        if ("stream" in gated) out += "stream"
        if ((listsTorrent || exposesTorrentAll) && "torrent" in gated) out += "torrent"
        return out
    }

    /** Order in which one extension's [candidateRoutes] run (they share one session): `torrent` first, as the desktop host does. */
    fun runOrder(routes: List<String>): List<String> = routes.filter { it == "torrent" } + routes.filter { it != "torrent" }

    /** Whether the bundle text mentions the identifier `torrentAll` (word-bounded; `$` counts as an identifier character). */
    fun exposesTorrentAll(bundle: String): Boolean {
        val kw = "torrentAll"
        fun ident(c: Char) = c.isAsciiLetterOrDigit() || c == '_' || c == '$'
        var from = 0
        while (true) {
            val i = bundle.indexOf(kw, from)
            if (i < 0) return false
            val end = i + kw.length
            if ((i == 0 || !ident(bundle[i - 1])) && (end >= bundle.length || !ident(bundle[end]))) return true
            from = end
        }
    }

    /**
     * Map one route body (`{ sources: SourceResultNormalized[] }`) of extension [extId] (display name [extName]). Order is kept; labels
     * repeated inside one body get the quality (or `#n`) appended so every candidate has its own `sourceKey`.
     */
    fun mapCandidates(extId: String, extName: String, body: JsonObject): List<SourceCandidate> {
        val list = body["sources"] as? JsonArray ?: return emptyList()
        val out = ArrayList<SourceCandidate>()
        for (el in list) {
            val s = el as? JsonObject ?: continue
            var c = mapOne(extId, extName, s) ?: continue
            // BUG-030 (port of desktop 9a490efa): the same release from two indexes (SubsPlease's feed and nyaa) is one row, merging the
            // richer metadata (seeders, size, magnet trackers, subs/dubs, release tags) from both entries.
            val t = c.torrent
            val dup = t?.let { out.indexOfFirst { o -> o.torrent?.infoHash == it.infoHash } } ?: -1
            if (t != null && dup >= 0) {
                out[dup] = SourceDedup.mergeTorrent(out[dup], c)
                continue
            }
            if (taken(out, c.kind, c.label)) {
                val q = c.quality.label()
                val withQ = "${c.label} $q"
                c = if (q.isNotEmpty() && !taken(out, c.kind, withQ)) {
                    c.copy(label = withQ)
                } else {
                    var n = 2
                    while (taken(out, c.kind, "${c.label} #$n")) n++
                    c.copy(label = "${c.label} #$n")
                }
            }
            out += c
        }
        return out
    }

    private fun taken(out: List<SourceCandidate>, kind: SourceKind, label: String) = out.any { it.kind == kind && it.label == label }

    private fun mapOne(extId: String, extName: String, s: JsonObject): SourceCandidate? {
        val url = s.string("url") ?: ""
        val ty = s.string("type") ?: s.string("sourceType") ?: ""
        val provider = text(s["providerName"]) ?: extId
        val quality = when (val q = s["quality"]) {
            is JsonPrimitive -> if (q.isString || q.doubleOrNull != null) Quality.parse(q.content) else Quality.UNKNOWN
            else -> Quality.UNKNOWN
        }
        val subtitles = subtitlesOf(s)
        val audioLang = s.string("audioLanguage")
        val explicitSubList = stringListOf(s["subs"])
            ?: stringListOf(s["subLanguages"])
            ?: stringListOf(s["subtitleLanguages"])
            ?: listOfNotNull(s.string("subtitleLanguage"), s.string("subLanguage")).takeIf { it.isNotEmpty() }
        val nonAudioLanguage = s.string("language")?.takeIf { lang ->
            s.bool("isDub") != true &&
                audioLang == null &&
                !lang.equals("ja", ignoreCase = true) &&
                !lang.equals("jpn", ignoreCase = true)
        }
        val rawSubs = explicitSubList?.let { langCodes(it) }
            ?: langCodes(subtitles.map { it.lang } + listOfNotNull(nonAudioLanguage))
        val explicitDubList = stringListOf(s["dubs"])
            ?: stringListOf(s["audioLanguages"])
            ?: stringListOf(s["dubLanguages"])
        val rawDubs = explicitDubList?.let { langCodes(it) }
            ?: langCodes(listOfNotNull(audioLang, s.string("dubLanguage"), s.string("language")?.takeIf { s.bool("isDub") == true }))
        val note = text(s["note"])
        val explicitMultiSubFlag = s.bool("multiSub") == true || s.bool("isMultiSub") == true
        if (ty == "torrent" || (s["isTorrent"] as? JsonPrimitive)?.booleanOrNull == true) {
            fun isMagnet(u: String) = u.asciiLower().startsWith("magnet:")
            val magnet = url.takeIf(::isMagnet)
                ?: text(s["magnetLink"])?.takeIf(::isMagnet)
                ?: text(s["magnet"])?.takeIf(::isMagnet)
            val infoHash = (text(s["infoHash"]) ?: text(s["hash"]) ?: magnet?.let(::btih))?.let(::hexInfoHash) ?: return null
            val releaseName = text(s["torrentTitle"]) ?: text(s["title"]) ?: text(s["name"]) ?: text(s["releaseName"])
                ?: text(s["fileName"]) ?: magnet?.let(::magnetName)
            var tags = releaseName?.let(::parseRelease) ?: ReleaseTags()
            if (tags.resolution == Quality.UNKNOWN) tags = tags.copy(resolution = quality)
            val hints = parseTrackHints(
                releaseName = releaseName,
                note = note,
                label = text(s["server"]),
                existingSubs = rawSubs,
                existingDubs = rawDubs,
                explicitDualAudio = s.bool("dualAudio") == true || tags.dualAudio,
                explicitIsDub = s.bool("isDub") == true,
                explicitMultiSub = explicitMultiSubFlag || tags.multiSub,
            )
            if (hints.dualAudio) tags = tags.copy(dualAudio = true)
            if (hints.multiSub) tags = tags.copy(multiSub = true)
            if (s.bool("isBatch") == true || s.bool("batch") == true) tags = tags.copy(batch = true)
            val explicitBest = listOf("seadexBest", "isBest", "best").firstNotNullOfOrNull { s.bool(it) }
            val fromSeadex = listOf("providerName", "source", "providerKey").any { s.string(it)?.equals("seadex", ignoreCase = true) == true }
            tags = tags.copy(seadexBest = explicitBest ?: fromSeadex)
            val finalQuality = if (quality == Quality.UNKNOWN) tags.resolution else quality
            val label = text(s["group"]) ?: text(s["releaseGroup"]) ?: tags.group ?: text(s["server"]) ?: provider
            val torrent = TorrentInfo(
                infoHash = infoHash,
                sizeBytes = sizeOf(s["sizeBytes"]) ?: sizeOf(s["fileSize"]) ?: sizeOf(s["size"]),
                seeders = s["seeders"]?.takeIf { it is JsonPrimitive && it !is JsonNull }?.let(::count), // absent / null = unknown (BUG-030)
                leechers = count(s["leechers"]),
                magnet = magnet,
            )
            return SourceCandidate(
                extId = extId,
                extName = extName,
                kind = SourceKind.TORRENT,
                label = label,
                quality = finalQuality,
                container = text(s["codec"]) ?: text(s["container"]),
                subs = hints.subs,
                dubs = hints.dubs,
                reliability = INITIAL_RELIABILITY,
                note = note,
                web = null,
                torrent = torrent,
                tags = tags,
            )
        }
        if (url.isEmpty()) return null
        val embed = isEmbedEntry(s, url)
        val container = if (embed) null else (webContainer(s, url) ?: return null)
        val label = text(s["server"]) ?: provider
        val webHints = parseTrackHints(
            releaseName = null,
            note = note,
            label = label,
            existingSubs = rawSubs,
            existingDubs = rawDubs,
            explicitDualAudio = s.bool("dualAudio") == true,
            explicitIsDub = s.bool("isDub") == true,
            explicitMultiSub = explicitMultiSubFlag,
        )
        return SourceCandidate(
            extId = extId,
            extName = extName,
            kind = SourceKind.WEB,
            label = label,
            quality = quality,
            container = container?.let(::containerLabel) ?: EMBED_CONTAINER_LABEL,
            subs = webHints.subs,
            dubs = webHints.dubs,
            reliability = INITIAL_RELIABILITY,
            note = note,
            web = WebInfo(
                url = url,
                headers = headersOf(s),
                latencyMs = (s["latencyMs"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
                    ?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt(),
                subtitles = subtitles,
                embed = embed,
            ),
            torrent = null,
            tags = ReleaseTags(dualAudio = webHints.dualAudio, multiSub = webHints.multiSub),
        )
    }

    /** `type` / `sourceType` == `embed` (or `isEmbed: true`) with an http(s) page URL: needs the sniffer before it can play. */
    internal fun isEmbedEntry(s: JsonObject, url: String): Boolean {
        val declared = (s.string("type") ?: s.string("sourceType") ?: "").asciiLower()
        val flagged = declared == "embed" || (declared.isEmpty() && s.bool("isEmbed") == true)
        val lower = url.asciiLower()
        return flagged && (lower.startsWith("https://") || lower.startsWith("http://"))
    }

    data class TrackHints(
        val subs: List<String>,
        val dubs: List<String>,
        val dualAudio: Boolean,
        val multiSub: Boolean,
    )

    private val DUAL_AUDIO_RE = Regex(
        "\\b(dual[\\s._-]?audios?|multi[\\s._-]?audios?|tri[\\s._-]?audios?|quad[\\s._-]?audios?|dual[\\s._-]?dubs?|2[\\s._-]?audios?)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val AUDIO_PAIR_RE = Regex(
        "\\b(eng|en|jpn|jap|ja|jp|es|esp|spa|lat|latino|castellano|pt|por|pt-br|fr|fre|fra|de|ger|deu|it|ita|ru|rus)\\s*\\+\\s*(eng|en|jpn|jap|ja|jp|es|esp|spa|lat|latino|castellano|pt|por|pt-br|fr|fre|fra|de|ger|deu|it|ita|ru|rus)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val MULTI_DUB_RE = Regex("\\b(multi[\\s._-]?dubs?|tri[\\s._-]?audios?|quad[\\s._-]?audios?|3\\+?\\s*audios?)\\b", RegexOption.IGNORE_CASE)
    private val MULTI_SUB_RE = Regex(
        "\\b(multi[\\s._-]?subs?|multi[\\s._-]?subtitles?|multi[\\s._-]?subbed|multiple[\\s._-]?subs?|multiple[\\s._-]?subtitles?|multilenguaje|m[\\s._-]?subs?)\\b",
        RegexOption.IGNORE_CASE,
    )

    // Explicit subtitle patterns are matched first and removed before scanning for dub keywords so `[Sub Latino]` or `[Ger Sub]`
    // is never misclassified as a dub track.
    private val SUB_ES_LAT_RE = Regex(
        "\\b(?:sub(?:s|titulado|titulos|títulos)?[\\s._-]*(?:lat(?:ino)?|es[\\s._-]?(?:419|la|lat|mx)|spa[\\s._-]?la)|(?:lat(?:ino)?|es[\\s._-]?(?:419|la|lat|mx)|spa[\\s._-]?la)[\\s._-]*subs?)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val SUB_ES_CAST_RE = Regex(
        "\\b(?:sub(?:s|titulado|titulos|títulos)?[\\s._-]*(?:castellano|es[\\s._-]?es|spa[\\s._-]?es)|(?:castellano|es[\\s._-]?es|spa[\\s._-]?es)[\\s._-]*subs?)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val SUB_ES_RE = Regex(
        "\\b(?:sub(?:s|titulado|titulos|títulos)?[\\s._-]*(?:esp|es|español|espanol|spa|spanish)|(?:esp|es|español|espanol|spa|spanish)[\\s._-]*subs?|subesp|subtitulado)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val SUB_EN_RE = Regex(
        "\\b(?:eng(?:lish)?[\\s._-]*subs?|sub(?:s|titled)?[\\s._-]*eng(?:lish)?|subeng)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val SUB_PT_BR_RE = Regex(
        "\\b(?:(?:pt|por)[\\s._-]?br[\\s._-]*subs?|sub(?:s)?[\\s._-]*(?:pt|por)[\\s._-]?br|legendado(?:[\\s._-]*pt(?:[\\s._-]?br)?)?|leg[\\s._-]*pt(?:[\\s._-]?br)?)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val SUB_PT_RE = Regex(
        "\\b(?:(?:pt|por|portuguese)[\\s._-]*subs?|sub(?:s)?[\\s._-]*(?:pt|por|portuguese))\\b",
        RegexOption.IGNORE_CASE,
    )
    private val VOSTFR_RE = Regex("\\bvostfr\\b", RegexOption.IGNORE_CASE)
    private val SUB_FR_RE = Regex(
        "\\b(?:(?:fr|fre|fra|french|français|francais)[\\s._-]*subs?|sub(?:s)?[\\s._-]*(?:fr|fre|fra|french|français|francais))\\b",
        RegexOption.IGNORE_CASE,
    )
    private val SUB_DE_RE = Regex(
        "\\b(?:(?:ger|german|deutsch|de)[\\s._-]*subs?|sub(?:s)?[\\s._-]*(?:ger|german|deutsch|de))\\b",
        RegexOption.IGNORE_CASE,
    )
    private val SUB_IT_RE = Regex(
        "\\b(?:(?:ita|italian|italiano)[\\s._-]*subs?|sub(?:s)?[\\s._-]*(?:ita|italian|italiano)|subita)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val SUB_RU_RE = Regex(
        "\\b(?:(?:rus|russian)[\\s._-]*subs?|sub(?:s)?[\\s._-]*(?:rus|russian))\\b",
        RegexOption.IGNORE_CASE,
    )
    private val SUB_AR_RE = Regex(
        "\\b(?:(?:ara|arabic)[\\s._-]*subs?|sub(?:s)?[\\s._-]*(?:ara|arabic))\\b",
        RegexOption.IGNORE_CASE,
    )

    private val EXPLICIT_SUB_PATTERNS = listOf(
        SUB_ES_LAT_RE, SUB_ES_CAST_RE, SUB_ES_RE, SUB_EN_RE, SUB_PT_BR_RE, SUB_PT_RE,
        VOSTFR_RE, SUB_FR_RE, SUB_DE_RE, SUB_IT_RE, SUB_RU_RE, SUB_AR_RE,
    )

    private val ENG_DUB_RE = Regex("\\b(english[\\s._-]?dub|eng[\\s._-]?dub|dub[\\s._-]?eng|dubbed|dub)\\b", RegexOption.IGNORE_CASE)
    private val LAT_DUB_RE = Regex(
        "\\b((?:audio|doblaje|dob|dub)[\\s._-]*(?:latino|lat|es[\\s._-]?(?:419|la|lat|mx))|(?:latino|lat|es[\\s._-]?(?:419|la|lat|mx))[\\s._-]*(?:audio|dub|doblaje)|latino|es[\\s._-]?419|es[\\s._-]?lat)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val CAST_DUB_RE = Regex(
        "\\b((?:audio|doblaje|dob|dub)[\\s._-]*(?:castellano|es[\\s._-]?es)|(?:castellano|es[\\s._-]?es)[\\s._-]*(?:audio|dub|doblaje)|castellano|es[\\s._-]?es)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val SPA_DUB_RE = Regex(
        "\\b((?:audio|doblaje|dob|dub)[\\s._-]*(?:esp|español|espanol|spanish|spa)|(?:esp|español|espanol|spanish|spa)[\\s._-]*(?:audio|dub|doblaje)|doblado)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val FR_DUB_RE = Regex("\\b(vf|vff|vfq|french[\\s._-]?dub|fr[\\s._-]?dub|audio[\\s._-]?fr)\\b", RegexOption.IGNORE_CASE)
    private val DE_DUB_RE = Regex("\\b(ger[\\s._-]?dub|german[\\s._-]?dub|audio[\\s._-]?ger|deutsch)\\b", RegexOption.IGNORE_CASE)
    private val PT_DUB_RE = Regex("\\b((?:pt|por)[\\s._-]?br[\\s._-]?dub|dublado|portuguese[\\s._-]?dub|audio[\\s._-]?pt(?:[\\s._-]?br)?)\\b", RegexOption.IGNORE_CASE)
    private val IT_DUB_RE = Regex("\\b(ita[\\s._-]?dub|italian[\\s._-]?dub|audio[\\s._-]?ita)\\b", RegexOption.IGNORE_CASE)
    private val RU_DUB_RE = Regex("\\b(rus[\\s._-]?dub|russian[\\s._-]?dub|audio[\\s._-]?rus)\\b", RegexOption.IGNORE_CASE)
    private val BRACKET_LANGS_RE = Regex("[\\[\\(【]([^\\]\\)】]{2,64})[\\]\\)】]")

    private val LANG_TOKEN_MAP = mapOf(
        "en" to "en", "eng" to "en", "english" to "en", "en-us" to "en", "en-gb" to "en",
        "ja" to "ja", "jp" to "ja", "jpn" to "ja", "jap" to "ja", "japanese" to "ja",
        "es" to "es", "esp" to "es", "spa" to "es", "spanish" to "es", "español" to "es", "espanol" to "es",
        "lat" to "es-419", "latino" to "es-419", "es-419" to "es-419", "es-lat" to "es-419", "es-la" to "es-419",
        "es-mx" to "es-419", "spa-la" to "es-419",
        "castellano" to "es-es", "es-es" to "es-es", "spa-es" to "es-es",
        "pt" to "pt", "por" to "pt", "pt-br" to "pt-br", "ptbr" to "pt-br", "por-br" to "pt-br",
        "pt-pt" to "pt-pt", "por-pt" to "pt-pt", "portuguese" to "pt",
        "fr" to "fr", "fre" to "fr", "fra" to "fr", "french" to "fr",
        "de" to "de", "ger" to "de", "deu" to "de", "german" to "de", "deutsch" to "de",
        "it" to "it", "ita" to "it", "italian" to "it",
        "ru" to "ru", "rus" to "ru", "russian" to "ru",
        "ar" to "ar", "ara" to "ar", "arabic" to "ar",
        "zh" to "zh", "chi" to "zh", "zho" to "zh", "chs" to "zh", "cht" to "zh", "zh-hans" to "zh", "zh-hant" to "zh",
        "ko" to "ko", "kor" to "ko", "korean" to "ko",
        "id" to "id", "ind" to "id", "vi" to "vi", "vie" to "vi", "th" to "th", "tha" to "th",
        "pl" to "pl", "pol" to "pl", "tr" to "tr", "tur" to "tr", "hi" to "hi", "hin" to "hi",
        "uk" to "uk", "ukr" to "uk", "ms" to "ms", "msa" to "ms", "may" to "ms",
        "nl" to "nl", "dut" to "nl", "nld" to "nl", "sv" to "sv", "swe" to "sv",
        "fi" to "fi", "fin" to "fi", "no" to "no", "nor" to "no", "da" to "da", "dan" to "da",
        "he" to "he", "heb" to "he", "el" to "el", "gre" to "el", "ell" to "el",
        "cs" to "cs", "cze" to "cs", "ces" to "cs", "hu" to "hu", "hun" to "hu",
        "ro" to "ro", "rum" to "ro", "ron" to "ro",
    )

    /** Unambiguous single-bracket subtitle codes (e.g. Erai-raws `[ENG][POR-BR][SPA-LA][SPA][ARA][FRE][GER][ITA][RUS]`). */
    private val SINGLE_BRACKET_SUB_TOKENS = setOf(
        "eng", "spa", "spa-la", "spa-es", "es-la", "es-419", "es-es", "es-mx", "es-lat",
        "por", "por-br", "por-pt", "pt-br", "pt-pt",
        "fre", "fra", "ger", "deu", "ita", "rus", "ara", "chi", "zho", "chs", "cht", "zh-hans", "zh-hant",
        "kor", "pol", "tur", "ind", "vie", "tha", "hin", "ukr", "msa", "may", "dut", "nld",
        "swe", "fin", "nor", "dan", "heb", "gre", "ell", "cze", "ces", "hun", "rum", "ron",
        "english", "spanish", "español", "espanol", "portuguese", "french", "german", "italian", "russian", "arabic",
    )

    private val PACK_QUALIFIER_TOKENS = setOf("sub", "subs", "subtitle", "subtitles", "audio", "audios", "dub", "dubs")

    private val FLAG_LANG_MAP = listOf(
        "🇪🇸" to "es-es",
        "🇲🇽" to "es-419", "🇦🇷" to "es-419", "🇨🇴" to "es-419", "🇨🇱" to "es-419", "🇵🇪" to "es-419",
        "🇬🇧" to "en", "🇺🇸" to "en",
        "🇯🇵" to "ja",
        "🇧🇷" to "pt-br", "🇵🇹" to "pt-pt",
        "🇫🇷" to "fr",
        "🇩🇪" to "de",
        "🇮🇹" to "it",
        "🇷🇺" to "ru",
        "🇰🇷" to "ko",
        "🇨🇳" to "zh", "🇹🇼" to "zh",
        "🇸🇦" to "ar",
    )

    /**
     * Strips the parsed anime title from [releaseName] (outside brackets) when [releaseName] carries structured release metadata,
     * preventing words inside a show's title from triggering false-positive subtitle/dub matches.
     */
    private fun metadataTextOf(releaseName: String?): String? {
        if (releaseName.isNullOrBlank()) return null
        val tags = parseRelease(releaseName)
        val title = tags.title?.takeIf { it.length >= 3 } ?: return releaseName
        val hasStructure = tags.episodes != null || tags.season != null || tags.resolution != Quality.UNKNOWN ||
            releaseName.contains('[') || releaseName.contains('(') || releaseName.contains('【')
        if (!hasStructure || title.length >= releaseName.trim().length) return releaseName
        val idx = releaseName.indexOf(title)
        if (idx < 0) return releaseName
        return releaseName.substring(0, idx) + " " + releaseName.substring(idx + title.length)
    }

    /**
     * Extracts audio/dub/subtitle language hints from torrent release titles and webstream notes/labels
     * without changing [ReleaseTags] contract JSON.
     */
    fun parseTrackHints(
        releaseName: String?,
        note: String?,
        label: String?,
        existingSubs: List<String>,
        existingDubs: List<String>,
        explicitDualAudio: Boolean,
        explicitIsDub: Boolean,
        explicitMultiSub: Boolean = false,
    ): TrackHints {
        val releaseMeta = metadataTextOf(releaseName)
        val text = listOfNotNull(releaseMeta, note, label).joinToString(" ")
        val subs = LinkedHashSet<String>(existingSubs.map { it.lowercase() })
        val dubs = LinkedHashSet<String>(existingDubs.map { it.lowercase() })

        val multiDub = MULTI_DUB_RE.containsMatchIn(text)
        var dualAudio = explicitDualAudio || DUAL_AUDIO_RE.containsMatchIn(text) || multiDub
        var multiSub = explicitMultiSub || MULTI_SUB_RE.containsMatchIn(text)

        // 1. Explicit `X+Y` audio pairs (e.g. `ENG+JPN`, `JAP+ESP`, `LAT+JPN`).
        for (m in AUDIO_PAIR_RE.findAll(text)) {
            val a = LANG_TOKEN_MAP[m.groupValues[1].lowercase()]
            val b = LANG_TOKEN_MAP[m.groupValues[2].lowercase()]
            if (a != null && b != null && a != b) {
                dubs += a
                dubs += b
                dualAudio = true
            }
        }

        // 2. Explicit subtitle phrases (checked before dub patterns so `[Sub Latino]` / `[Ger Sub]` are never treated as dubs).
        if (SUB_ES_LAT_RE.containsMatchIn(text)) subs += "es-419"
        if (SUB_ES_CAST_RE.containsMatchIn(text)) subs += "es-es"
        if (SUB_ES_RE.containsMatchIn(text)) subs += "es"
        if (SUB_EN_RE.containsMatchIn(text)) subs += "en"
        if (SUB_PT_BR_RE.containsMatchIn(text)) subs += "pt-br"
        if (SUB_PT_RE.containsMatchIn(text) && "pt-br" !in subs) subs += "pt"
        if (VOSTFR_RE.containsMatchIn(text)) {
            dubs += "ja"
            subs += "fr"
        }
        if (SUB_FR_RE.containsMatchIn(text)) subs += "fr"
        if (SUB_DE_RE.containsMatchIn(text)) subs += "de"
        if (SUB_IT_RE.containsMatchIn(text)) subs += "it"
        if (SUB_RU_RE.containsMatchIn(text)) subs += "ru"
        if (SUB_AR_RE.containsMatchIn(text)) subs += "ar"

        // 3. Dub / audio language phrases on the text with explicit subtitle phrases stripped out.
        var dubText = text
        for (re in EXPLICIT_SUB_PATTERNS) dubText = re.replace(dubText, " ")
        if (LAT_DUB_RE.containsMatchIn(dubText)) dubs += "es-419"
        if (CAST_DUB_RE.containsMatchIn(dubText)) dubs += "es-es"
        if (SPA_DUB_RE.containsMatchIn(dubText) && "es-419" !in dubs && "es-es" !in dubs) dubs += "es"
        if (FR_DUB_RE.containsMatchIn(dubText)) dubs += "fr"
        if (DE_DUB_RE.containsMatchIn(dubText)) dubs += "de"
        if (PT_DUB_RE.containsMatchIn(dubText)) dubs += "pt-br"
        if (IT_DUB_RE.containsMatchIn(dubText)) dubs += "it"
        if (RU_DUB_RE.containsMatchIn(dubText)) dubs += "ru"
        if (ENG_DUB_RE.containsMatchIn(dubText) || explicitIsDub) {
            if (dubs.none { it != "ja" }) dubs += "en"
        }

        // 4. Scan bracketed language packs (`[JA+EN+ES]`, `[EN/ES/PT/FR]`, `(Eng, Spa, Por)`) AND
        //    separate single-token brackets (`[ENG][POR-BR][SPA-LA][SPA][ARA][FRE][GER][ITA][RUS]`).
        val bracketSources = listOfNotNull(releaseName, note)
        for (src in bracketSources) {
            val trimmedStart = src.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
            val singleBracketLangs = LinkedHashSet<String>()
            val ambiguousShortBrackets = LinkedHashSet<String>()
            for (m in BRACKET_LANGS_RE.findAll(src)) {
                val inner = m.groupValues[1].trim()
                val rawTokens = inner.split(Regex("[+,/|\\s]+")).map { it.lowercase() }.filter { it.isNotEmpty() }
                if (rawTokens.isEmpty()) continue
                val lowerInner = inner.lowercase()
                val hasAudioHint = inner.contains('+') || "audio" in lowerInner || "dub" in lowerInner
                val hasSubHint = "sub" in lowerInner
                val langTokens = rawTokens.filterNot { it in PACK_QUALIFIER_TOKENS }
                if (langTokens.size >= 2) {
                    val mapped = langTokens.mapNotNull { LANG_TOKEN_MAP[it] }.distinct()
                    if (mapped.size == langTokens.size && mapped.size >= 2) {
                        if (hasAudioHint && !hasSubHint) {
                            dubs += mapped
                            dualAudio = true
                        } else {
                            subs += mapped
                            multiSub = true
                        }
                    }
                } else if (rawTokens.size == 1) {
                    // Never mistake a leading `[Group]` tag at the start of a release name for a language bracket.
                    val isLeadingGroup = src === releaseName && m.range.first == trimmedStart
                    if (isLeadingGroup) continue
                    val tok = rawTokens[0]
                    if (tok in SINGLE_BRACKET_SUB_TOKENS) {
                        LANG_TOKEN_MAP[tok]?.let { singleBracketLangs += it }
                    } else if (tok.length == 2 && tok in LANG_TOKEN_MAP && tok != "ja" && tok != "jp") {
                        LANG_TOKEN_MAP[tok]?.let { ambiguousShortBrackets += it }
                    }
                }
            }
            if (singleBracketLangs.isNotEmpty()) {
                subs += singleBracketLangs
                if (ambiguousShortBrackets.isNotEmpty()) subs += ambiguousShortBrackets
            } else if (ambiguousShortBrackets.size >= 2) {
                subs += ambiguousShortBrackets
            }
        }

        // 5. Emoji flags (common in Stremio / Torrentio stream descriptions, e.g. `🇬🇧 / 🇪🇸 / 🇲🇽`).
        val rawCombined = listOfNotNull(releaseName, note, label).joinToString("\n")
        for (line in rawCombined.lineSequence()) {
            val flags = FLAG_LANG_MAP.filter { (flag, _) -> flag in line }.map { it.second }.distinct()
            if (flags.isEmpty()) continue
            val lineLower = line.lowercase()
            val lineIsAudio = "multi audio" in lineLower || "dual audio" in lineLower || "multi-dub" in lineLower || "dub" in lineLower
            val lineIsSub = "sub" in lineLower
            if (lineIsAudio && !lineIsSub) {
                dubs += flags
                if (flags.size >= 2) dualAudio = true
            } else {
                subs += flags
                if (flags.size >= 2) multiSub = true
            }
        }

        if (dualAudio) {
            dubs += "ja"
            if (dubs.size < 2) dubs += "en"
        }
        if (multiDub && dubs.size < 3) {
            dubs += "ja"
            dubs += "en"
            dubs += "es"
        }
        if (subs.size >= 2) multiSub = true
        if (dubs.size >= 2) dualAudio = true

        return TrackHints(
            subs = subs.toList(),
            dubs = dubs.toList(),
            dualAudio = dualAudio,
            multiSub = multiSub,
        )
    }

    // ---- field helpers (desktop candidates.rs / host.rs) -----------------------------------------------------------------------

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

    /** Non-empty trimmed string (only JSON strings). */
    private fun text(v: JsonElement?): String? = (v as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    /** `["es","en"]`, or a single `"es"` / `"es, en"`; null when the field is absent or of another type. */
    private fun stringListOf(v: JsonElement?): List<String>? = when {
        v is JsonArray -> v.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        v is JsonPrimitive && v.isString -> v.content.split(',', ' ').filter { it.isNotEmpty() }
        else -> null
    }

    internal fun count(v: JsonElement?): Int {
        val p = v as? JsonPrimitive ?: return 0
        if (p.isString) return p.content.trim().toLongOrNull()?.takeIf { it >= 0 }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0
        p.longOrNull?.let { return if (it < 0) 0 else it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
        val d = p.doubleOrNull ?: return 0
        return if (d > 0.0) d.coerceAtMost(Int.MAX_VALUE.toDouble()).toInt() else 0
    }

    /** Bytes from a number or a display string (`"1.38 GB"`, `"700 MiB"`); decimal units are 1000-based. */
    fun sizeOf(v: JsonElement?): Long? {
        val p = v as? JsonPrimitive ?: return null
        if (!p.isString) {
            p.longOrNull?.let { return if (it >= 0) it else null }
            return p.doubleOrNull?.takeIf { it >= 0.0 }?.toLong()
        }
        val s = p.content.trim()
        val split = s.indexOfFirst { !(it in '0'..'9' || it == '.' || it == ',') }.let { if (it < 0) s.length else it }
        val num = s.substring(0, split).replace(',', '.').toDoubleOrNull() ?: return null
        val mult = when (s.substring(split).trim().asciiLower()) {
            "", "b" -> 1.0
            "kb" -> 1e3
            "mb" -> 1e6
            "gb" -> 1e9
            "tb" -> 1e12
            "kib" -> 1024.0
            "mib" -> 1024.0 * 1024.0
            "gib" -> 1024.0 * 1024.0 * 1024.0
            "tib" -> 1024.0 * 1024.0 * 1024.0 * 1024.0
            else -> return null
        }
        return (num * mult).roundToLong()
    }

    /** `dn=<name>` of a magnet link, percent-decoded (`+` is a space). */
    internal fun magnetName(magnet: String): String? {
        val q = magnet.indexOf('?')
        if (q < 0) return null
        val raw = magnet.substring(q + 1).split('&').firstNotNullOfOrNull { kv -> kv.takeIf { it.startsWith("dn=") }?.substring(3) }
            ?: return null
        val bytes = raw.toByteArray(Charsets.UTF_8)
        val out = java.io.ByteArrayOutputStream(bytes.size)
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i]
            when {
                b == '+'.code.toByte() -> out.write(' '.code)
                b == '%'.code.toByte() && i + 2 < bytes.size -> {
                    val hi = Character.digit(bytes[i + 1].toInt().toChar(), 16)
                    val lo = Character.digit(bytes[i + 2].toInt().toChar(), 16)
                    if (hi >= 0 && lo >= 0 && bytes[i + 1] >= 0 && bytes[i + 2] >= 0) {
                        out.write(hi * 16 + lo)
                        i += 2
                    } else {
                        out.write('%'.code)
                    }
                }
                else -> out.write(b.toInt())
            }
            i++
        }
        return out.toByteArray().toString(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
    }

    /** A v1 info-hash as 40 lowercase hex chars: hex is kept, base32 (32 chars, RFC 4648) is converted; anything else is null. */
    fun hexInfoHash(h: String): String? {
        val t = h.trim()
        if (t.length == 40 && t.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return t.asciiLower()
        if (t.length != 32) return null
        var bits = 0L
        var nbits = 0
        val out = StringBuilder(40)
        for (ch in t) {
            val c = if (ch in 'a'..'z') ch - 32 else ch
            val v = when (c) {
                in 'A'..'Z' -> c - 'A'
                in '2'..'7' -> c - '2' + 26
                else -> return null
            }
            bits = (bits shl 5) or v.toLong()
            nbits += 5
            while (nbits >= 8) {
                nbits -= 8
                out.append(String.format(java.util.Locale.ROOT, "%02x", (bits shr nbits) and 0xff))
            }
            bits = bits and ((1L shl nbits) - 1)
        }
        return out.toString().takeIf { it.length == 40 }
    }

    /** `xt=urn:btih:<hash>` of a magnet link. */
    internal fun btih(magnet: String): String? {
        val key = "xt=urn:btih:"
        val start = magnet.asciiLower().indexOf(key).takeIf { it >= 0 }?.plus(key.length) ?: return null
        val rest = magnet.substring(start)
        val end = rest.indexOf('&').let { if (it < 0) rest.length else it }
        return rest.substring(0, end).takeIf { it.isNotEmpty() }
    }

    /** Playable container of a normalized source (`type` / `sourceType`); null for embed / custom / torrent. */
    internal fun webContainer(s: JsonObject, url: String): Container? =
        when (s.string("type") ?: s.string("sourceType") ?: "") {
            "hls" -> Container.HLS
            "mp4" -> Container.MP4
            "dash" -> if (url.split('?', '#').first().endsWith(".mpd")) Container.DASH else null
            else -> null
        }

    /** Display label of a web container (desktop `container_label`). */
    internal fun containerLabel(c: Container): String = when (c) {
        Container.HLS -> "HLS"
        Container.MP4 -> "MP4"
        Container.DASH -> "DASH"
        Container.PROGRESSIVE -> "MP4"
    }

    internal fun headersOf(s: JsonObject): Map<String, String> =
        (s["headers"] as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { k to it } }
            ?.toMap().orEmpty()

    internal fun subtitlesOf(s: JsonObject): List<SubtitleTrack> =
        (s["subtitles"] as? JsonArray).orEmpty().mapNotNull { t ->
            val o = t as? JsonObject ?: return@mapNotNull null
            val u = o.string("url")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            SubtitleTrack(
                url = u,
                lang = o.string("language") ?: o.string("lang") ?: "und",
                label = o.string("label") ?: "",
                format = subtitleFormat(u),
            )
        }

    private fun subtitleFormat(url: String): String {
        val path = url.split('?', '#').first().asciiLower()
        return when {
            path.endsWith(".srt") -> "srt"
            path.endsWith(".ass") || path.endsWith(".ssa") -> "ass"
            else -> "vtt"
        }
    }

    private fun Char.isAsciiLetterOrDigit() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
}
