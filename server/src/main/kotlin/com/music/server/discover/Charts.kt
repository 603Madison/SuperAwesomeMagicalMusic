package com.music.server.discover

import com.music.player.CoreLog
import com.music.player.model.SourceType
import com.music.player.net.fetchString
import com.music.server.music.ApiTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** A song on a year's chart, with what Deezer knows of it (when it knows it). */
data class ChartSong(
    val year: Int,
    val rank: Int,
    val title: String,
    val artist: String,
    val album: String? = null,
    val seconds: Int? = null,
    val deezerId: Long? = null,
    val cover: String? = null,
) {
    fun toTrack() = ApiTrack(
        source = SourceType.SIRIUSXM,
        sourceId = deezerId?.let(Deezer::songId) ?: "song:hit-$year-$rank",
        title = title,
        artist = artist,
        album = album,
        durationMs = seconds?.times(1000L),
        artworkUrl = cover?.let(Deezer::coverUrl),
    )

    fun toLine() = listOf(year, rank, title, artist, album.orEmpty(), seconds ?: "", deezerId ?: "", cover.orEmpty())
        .joinToString("\t") { it.toString().replace(Regex("[\\t\\r\\n]+"), " ") }

    companion object {
        fun parse(line: String): ChartSong? {
            val f = line.split('\t')
            if (f.size < 8) return null
            return ChartSong(
                f[0].toIntOrNull() ?: return null, f[1].toIntOrNull() ?: return null, f[2], f[3],
                f[4].ifEmpty { null }, f[5].toIntOrNull(), f[6].toLongOrNull(), f[7].ifEmpty { null },
            )
        }
    }
}

/** Reads the table of songs on Wikipedia's "Billboard Year-End Hot 100 singles of …" pages. */
object ChartPage {
    fun titlesFor(year: Int): List<String> =
        if (year >= 1956) listOf("Billboard Year-End Hot 100 singles of $year")
        else listOf("Billboard year-end top 30 singles of $year", "Billboard year-end top 50 singles of $year", "Billboard Year-End Hot 100 singles of $year")

    /** The page another page sends readers to, if that's all it does. */
    fun redirect(wikitext: String): String? = REDIRECT.find(wikitext.trimStart())?.groupValues?.get(1)?.trim()

    fun parse(year: Int, wikitext: String): List<ChartSong> =
        TABLE.findAll(wikitext).map { rows(year, it.value) }.maxByOrNull { it.size }.orEmpty()

    private fun rows(year: Int, table: String): List<ChartSong> {
        val songs = mutableListOf<ChartSong>()
        // Cells that span several rows, by column: how many more rows, and what's in them.
        val spans = HashMap<Int, Pair<Int, String>>()
        val clean = table.replace(COMMENT, "").replace(REF, "")
        for (row in clean.split(ROW).drop(1)) {
            val own = ArrayDeque(cells(row))
            if (own.isEmpty()) continue
            val line = mutableListOf<String>()
            var column = 0
            while (own.isNotEmpty() || spans[column] != null) {
                val spanned = spans[column]
                if (spanned != null) {
                    line += spanned.second
                    if (spanned.first <= 1) spans.remove(column) else spans[column] = spanned.first - 1 to spanned.second
                } else {
                    val (attributes, text) = own.removeFirst()
                    ROWSPAN.find(attributes)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 1 }?.let { spans[column] = it - 1 to text }
                    line += text
                }
                column++
            }
            if (line.size < 3) continue
            val rank = plain(line[0]).trim('.', ' ').toIntOrNull() ?: continue
            val title = title(line[1])
            val artist = plain(line[2])
            if (title.isNotEmpty() && artist.isNotEmpty() && rank in 1..100) songs += ChartSong(year, rank, title, artist)
        }
        return songs
    }

    /** A row's cells, each with its attributes: one to a line, or several on one ("|1 || … || …"). */
    private fun cells(row: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        for (raw in row.lines().map { it.trim() }) {
            if (raw.startsWith("|}")) break
            if (!raw.startsWith("|") && !raw.startsWith("!")) continue
            for (cell in raw.drop(1).split(if (raw.startsWith("!")) HEADER_CELLS else CELLS)) {
                val match = ATTRIBUTES.find(cell)
                out += if (match != null) match.groupValues[1] to cell.substring(match.range.last + 1) else "" to cell
            }
        }
        return out
    }

    /** A song's name: the first side, of a single with two. */
    private fun title(cell: String): String {
        val text = plain(cell)
        val quoted = QUOTED.find(text)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
        return (quoted ?: text).split(" / ").first().trim().trim('"').trim()
    }

    /** Wikitext as it reads: links as their words, no markup. */
    fun plain(wikitext: String): String {
        var text = wikitext.replace(NAMED) { m -> m.groupValues[1].split('|').filter { '=' !in it }.take(2).joinToString(" ") { it.trim() } }
        text = text.replace(WRAPPED) { it.groupValues[1] }
        repeat(3) { text = text.replace(TEMPLATE, "") }
        return text.replace(LINK) { it.groupValues[1] }
            .replace("'''", "").replace("''", "")
            .replace(TAG, " ")
            .replace("&amp;", "&").replace("&nbsp;", " ").replace("&quot;", "\"").replace("&#39;", "'").replace("&ndash;", "–")
            .replace('“', '"').replace('”', '"').replace('’', '\'')
            .replace(Regex("\\s+"), " ").trim()
    }

    private val REDIRECT = Regex("^#REDIRECT\\s*\\[\\[([^\\]|#]+)", RegexOption.IGNORE_CASE)
    private val TABLE = Regex("\\{\\|.*?\\n\\|\\}", RegexOption.DOT_MATCHES_ALL)
    private val ROW = Regex("\\n\\|-[^\\n]*")
    private val CELLS = Regex("\\|\\|")
    private val HEADER_CELLS = Regex("!!|\\|\\|")
    private val ATTRIBUTES = Regex("^((?:\\s*[a-z-]+\\s*=\\s*(?:\"[^\"]*\"|[^\\s|\"]+))+)\\s*\\|(?!\\|)", RegexOption.IGNORE_CASE)
    private val ROWSPAN = Regex("rowspan\\s*=\\s*\"?(\\d+)", RegexOption.IGNORE_CASE)
    private val COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
    private val REF = Regex("<ref[^>]*/>|<ref.*?</ref>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val NAMED = Regex("\\{\\{\\s*sortname\\s*\\|([^{}]*)\\}\\}", RegexOption.IGNORE_CASE)
    private val WRAPPED = Regex("\\{\\{\\s*(?:nowrap|sort\\s*\\|[^{}|]*|abbr|small)\\s*\\|([^{}|]*)(?:\\|[^{}]*)?\\}\\}", RegexOption.IGNORE_CASE)
    private val TEMPLATE = Regex("\\{\\{[^{}]*\\}\\}")
    private val LINK = Regex("\\[\\[(?:[^\\[\\]|]*\\|)?([^\\[\\]|]*)\\]\\]")
    private val TAG = Regex("<[^>]+>")
    private val QUOTED = Regex("\"([^\"]+)\"")
}

/**
 * Each year's biggest songs since 1950, from Billboard's year-end charts as Wikipedia lists them.
 * They come with the server; a year that ends after it was made is fetched from Wikipedia once
 * its chart is out (looked for once a day), and kept in [folder].
 */
class Charts(
    private val http: OkHttpClient,
    private val deezer: Deezer,
    private val folder: File?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val page: suspend (title: String) -> String? = { title -> wikipedia(http, title) },
) {
    @Volatile
    private var byYear: Map<Int, List<ChartSong>> = emptyMap()

    @Volatile
    private var loaded = false

    /** The years there's a chart for, oldest first. */
    val years: List<Int> get() = all().keys.sorted()

    fun year(year: Int): List<ChartSong> = all()[year].orEmpty()

    /** A decade's biggest songs ([from]: 1980, say): each year's best first, all the years taking turns. */
    fun decade(from: Int, count: Int = DECADE_SONGS): List<ChartSong> {
        val lists = (from until from + 10).map(::year).filter { it.isNotEmpty() }
        val longest = lists.maxOfOrNull { it.size } ?: 0
        val seen = HashSet<String>()
        return (0 until longest).asSequence().flatMap { rank -> lists.asSequence().mapNotNull { it.getOrNull(rank) } }
            .filter { seen.add("${it.title.lowercase()}|${it.artist.lowercase()}") }
            .take(count).toList()
    }

    private fun all(): Map<Int, List<ChartSong>> {
        if (!loaded) synchronized(this) {
            if (!loaded) {
                val bundled = Charts::class.java.getResourceAsStream(RESOURCE)?.bufferedReader()?.useLines { read(it) }.orEmpty()
                val fetched = folder?.listFiles { f -> f.name.matches(FILE) }.orEmpty().flatMap { f -> f.useLines { read(it) } }
                byYear = (fetched + bundled).groupBy { it.year }.mapValues { (_, songs) -> songs.distinctBy { it.rank }.sortedBy { it.rank } }
                loaded = true
            }
        }
        return byYear
    }

    private fun read(lines: Sequence<String>) = lines.filter { !it.startsWith("#") }.mapNotNull(ChartSong::parse).toList()

    fun start(scope: CoroutineScope) = scope.launch {
        delay(FIRST_LOOK_MS)
        while (true) {
            runCatching { refresh() }.onFailure { CoreLog.w(TAG, "Couldn't look for a new year's chart: ${it.message}") }
            delay(DAY_MS)
        }
    }

    /** Fetches the charts of years that have ended (or nearly: they come out in December) since the last one kept. */
    suspend fun refresh() {
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(clock()), ZoneOffset.UTC)
        val latest = if (today.monthValue == 12) today.year else today.year - 1
        for (year in ((years.lastOrNull() ?: return) + 1)..latest) {
            val songs = fetch(year)
            if (songs.isEmpty()) return
            folder?.let {
                it.mkdirs()
                val file = File(it, "charts-$year.tsv")
                val part = File(it, "charts-$year.part")
                part.writeText(songs.joinToString("\n") { s -> s.toLine() })
                part.renameTo(file)
            }
            synchronized(this) { byYear = byYear + (year to songs) }
            CoreLog.i(TAG, "$year's top hits are in: ${songs.size} songs")
        }
    }

    /** [year]'s chart from Wikipedia, with what Deezer knows of each song; empty when it isn't there yet. */
    suspend fun fetch(year: Int): List<ChartSong> {
        val songs = ChartPage.titlesFor(year).firstNotNullOfOrNull { title ->
            var text = page(title) ?: return@firstNotNullOfOrNull null
            ChartPage.redirect(text)?.let { text = page(it) ?: return@firstNotNullOfOrNull null }
            // A page started before the chart is out has no table yet, or a few rows of one.
            ChartPage.parse(year, text).takeIf { it.size >= LEAST_SONGS }
        }.orEmpty()
        return songs.map(::tidy).map { song ->
            val found = try {
                deezer.find(song.title, song.artist)
            } catch (e: IOException) {
                null
            }
            if (found == null) song
            else song.copy(album = found.album, seconds = found.durationMs?.let { (it / 1000).toInt() }, deezerId = found.id, cover = found.cover)
        }
    }

    private fun tidy(song: ChartSong) = song.copy(artist = song.artist.replace(Regex("\\bfeaturing\\b", RegexOption.IGNORE_CASE), "feat."))

    companion object {
        private const val TAG = "Charts"
        const val RESOURCE = "/discover/charts.tsv"
        const val DECADE_SONGS = 100
        private const val LEAST_SONGS = 20
        private const val FIRST_LOOK_MS = 2L * 60 * 1000
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private val FILE = Regex("charts-\\d{4}\\.tsv")

        /** A Wikipedia page's wikitext, or null when there's no such page. */
        suspend fun wikipedia(http: OkHttpClient, title: String): String? = try {
            val url = "https://en.wikipedia.org/w/index.php".toHttpUrl().newBuilder()
                .addQueryParameter("title", title).addQueryParameter("action", "raw").build()
            http.fetchString(Request.Builder().url(url).build())
        } catch (e: com.music.player.net.HttpException) {
            if (e.code == 404) null else throw e
        }

        /** Makes the charts that come with the server (`samm-server make-charts <file>`), from [from] to [to]. */
        suspend fun make(http: OkHttpClient, file: File, from: Int, to: Int) {
            val pages = File(file.absoluteFile.parentFile, "chart-pages").also { it.mkdirs() }
            // Pages fetched before are kept, so it can carry on where it stopped.
            val charts = Charts(http, Deezer(http), null, page = { title ->
                val kept = File(pages, title.replace(' ', '_'))
                if (kept.exists()) kept.readText().ifEmpty { null } else wikipedia(http, title).also { kept.writeText(it.orEmpty()); delay(800) }
            })
            for (year in from..to) {
                val part = File(pages, "$year.tsv")
                if (part.exists()) continue
                val songs = charts.fetch(year)
                println("$year: ${songs.size} songs, ${songs.count { it.deezerId == null }} without details")
                if (songs.isNotEmpty()) part.writeText(songs.joinToString("\n", postfix = "\n") { it.toLine() })
            }
            val notice = "# Year-end charts, from Wikipedia's \"Billboard Year-End Hot 100 singles\" pages (text CC BY-SA 4.0);\n" +
                "# albums, lengths and covers from Deezer. Made with `samm-server make-charts`.\n" +
                "# year\trank\ttitle\tartist\talbum\tseconds\tDeezer id\tcover\n"
            file.writeText(notice + (from..to).map { File(pages, "$it.tsv") }.filter { it.exists() }.joinToString("") { it.readText() })
        }
    }
}
