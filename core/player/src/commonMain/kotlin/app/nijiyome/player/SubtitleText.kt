// SPDX-License-Identifier: AGPL-3.0-or-later
package app.nijiyome.player

// 0.4.0 (sub-translation worker): plain text of subtitle events, the same whatever produced them. The screen gets its live lines
// from mpv `sub-text` (one string with every active event, override tags stripped by mpv) or from Media3 cues (one per event), while
// look-ahead / pre-translation reads the events themselves (sidecar file, or the embedded track via [EmbeddedSubtitleExtractor]).
// All of them go through [SubtitleText.normalize] so the translation map has one key per event, and [SubtitleText.lookup] rebuilds a
// multi-event live string from the per-event translations. Pure, no Android.

object SubtitleText {
    private val DRAWING_TAG = Regex("""\\p(\d+)""")
    private val KARAOKE_TAG = Regex("""\\(?:k|K|kf|ko)\d""")
    private val SPACES = Regex("""[ \t\u00A0\u2007\u202F]+""")

    /** A line made only of ASS vector commands (`m 0 0 l 100 0 100 50`): what mpv / Media3 leave of a `{\p1}` drawing. */
    private val DRAWING_LINE = Regex("""^\s*[mn]\s+-?\d+(?:\.\d+)?\s+-?\d+(?:\.\d+)?(?:\s+(?:[mnlbspc]|-?\d+(?:\.\d+)?))*\s*$""")

    /** Trimmed lines, no blank ones, NBSP / runs of spaces folded to one space. The key of every translation. */
    fun normalize(text: String): String =
        text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            .map { it.replace(SPACES, " ").trim() }
            .filter { it.isNotEmpty() && !isDrawingLike(it) }
            .joinToString("\n")

    /**
     * Normalizes [text] and drops repeated lines while keeping order of first appearance (handles stacked ASS layers in mpv `sub-text`).
     */
    fun deduplicateLines(text: String): String =
        normalize(text).split('\n').filter { it.isNotEmpty() }.distinct().joinToString("\n")

    /**
     * Drops empty and duplicate subtitle blocks while keeping order of first appearance. Blocks that differ only in whitespace or
     * line-break placement compare equal.
     */
    fun deduplicateBlocks(blocks: List<String>): List<String> {
        val seen = HashSet<String>(blocks.size)
        val out = ArrayList<String>(blocks.size)
        for (block in blocks) {
            val norm = normalize(block)
            if (norm.isEmpty()) continue
            if (seen.add(norm.replace('\n', ' '))) out += norm
        }
        return out
    }

    /** Deduplicates repeated lines within each entry and repeated entries across [lines], dropping blank and drawing-only text. */
    fun deduplicate(lines: List<String>): List<String> =
        deduplicateBlocks(lines.map(::deduplicateLines))

    /** Leftover vector drawing commands (never translated, never drawn by the screen). */
    fun isDrawingLike(line: String): Boolean = line.length >= 7 && DRAWING_LINE.matches(line)

    /** What one ASS / SSA event's `Text` field turned into. */
    data class AssText(val plain: String, val karaoke: Boolean, val drawingOnly: Boolean)

    /**
     * ASS `Text` field -> plain text: override blocks dropped, the text of `{\p1}...{\p0}` drawings dropped, `\N` / `\n` line breaks,
     * `\h` hard space. [AssText.karaoke] = it has `\k` timing tags (song lyrics: shown as is, not translated).
     */
    fun fromAss(field: String): AssText {
        val out = StringBuilder(field.length)
        var drawing = false
        var karaoke = false
        var hadDrawing = false
        var i = 0
        while (i < field.length) {
            val c = field[i]
            if (c == '{') {
                val close = field.indexOf('}', i + 1)
                if (close < 0) {
                    // Unclosed block: libass shows it literally; keep it as text.
                    if (!drawing) out.append(field, i, field.length)
                    break
                }
                val block = field.substring(i + 1, close)
                DRAWING_TAG.findAll(block).lastOrNull()?.let { m ->
                    drawing = (m.groupValues[1].toIntOrNull() ?: 0) > 0
                    if (drawing) hadDrawing = true
                }
                if (KARAOKE_TAG.containsMatchIn(block)) karaoke = true
                i = close + 1
                continue
            }
            if (c == '\\' && i + 1 < field.length) {
                when (field[i + 1]) {
                    'N', 'n' -> {
                        if (!drawing) out.append('\n')
                        i += 2
                        continue
                    }
                    'h' -> {
                        if (!drawing) out.append(' ')
                        i += 2
                        continue
                    }
                }
            }
            if (!drawing) out.append(c)
            i++
        }
        val plain = normalize(out.toString())
        return AssText(plain, karaoke, drawingOnly = hadDrawing && plain.isEmpty())
    }

    /**
     * Translation of a live string: exact match (raw or deduplicated), else the string rebuilt from consecutive lines that are known
     * keys (mpv joins simultaneous events with '\n'; each event may itself span lines). Untranslated lines are omitted (unless in
     * [passthrough], e.g. karaoke lyrics that are never translated) so original text never flashes before its translation arrives;
     * duplicate blocks are shown once. Returns null when nothing is ready to show.
     */
    fun lookup(translated: Map<String, String>, text: String, passthrough: Set<String> = emptySet()): String? {
        if (translated.isEmpty() && passthrough.isEmpty()) return null
        val key = normalize(text)
        if (key.isEmpty()) return null
        val dedupKey = deduplicateLines(key)
        translated[key]?.let { return deduplicateLines(it).takeIf { s -> s.isNotEmpty() } }
        if (key in passthrough) return dedupKey
        if (dedupKey != key) {
            translated[dedupKey]?.let { return deduplicateLines(it).takeIf { s -> s.isNotEmpty() } }
            if (dedupKey in passthrough) return dedupKey
        }
        val lines = key.split('\n')
        if (lines.size < 2) return null
        val out = ArrayList<String>(lines.size)
        var i = 0
        while (i < lines.size) {
            var matched = false
            // Longest run first: a two-line event must win over its first line alone.
            for (j in lines.size downTo i + 1) {
                val run = lines.subList(i, j).joinToString("\n")
                val t = translated[run]
                if (t != null) {
                    val clean = deduplicateLines(t)
                    if (clean.isNotEmpty()) out += clean
                    i = j
                    matched = true
                    break
                }
                if (run in passthrough) {
                    out += deduplicateLines(run)
                    i = j
                    matched = true
                    break
                }
            }
            if (!matched) i++
        }
        val unique = deduplicateBlocks(out)
        return if (unique.isNotEmpty()) unique.joinToString("\n") else null
    }

    /** Lines of [text] (normalized) that [lookup] cannot cover: what still needs a request. Empty when fully known. */
    fun missingParts(translated: Map<String, String>, text: String, passthrough: Set<String> = emptySet()): List<String> {
        val key = normalize(text)
        if (key.isEmpty() || key in translated || key in passthrough) return emptyList()
        val dedupKey = deduplicateLines(key)
        if (dedupKey in translated || dedupKey in passthrough) return emptyList()
        val lines = key.split('\n')
        val out = ArrayList<String>()
        var i = 0
        var pending = ArrayList<String>()
        fun flushPending() {
            if (pending.isEmpty()) return
            val part = deduplicateLines(pending.joinToString("\n"))
            if (part.isNotEmpty() && part !in translated && part !in passthrough) out += part
            pending = ArrayList()
        }
        while (i < lines.size) {
            var matched = false
            for (j in lines.size downTo i + 1) {
                val run = lines.subList(i, j).joinToString("\n")
                if (run in translated || run in passthrough) {
                    flushPending()
                    i = j
                    matched = true
                    break
                }
            }
            if (!matched) {
                pending += lines[i]
                i++
            }
        }
        flushPending()
        return out.distinct()
    }
}
