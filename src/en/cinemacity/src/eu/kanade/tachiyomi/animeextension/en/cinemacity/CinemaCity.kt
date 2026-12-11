package eu.kanade.tachiyomi.animeextension.en.cinemacity

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.cloudflareinterceptor.CloudflareInterceptor
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@Source
abstract class CinemaCity :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(CloudflareInterceptor(network.client))

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = browse("sort=news_read/order=desc", page)

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browse("sort=date/order=desc", page)

    private suspend fun browse(sort: String, page: Int): AnimesPage {
        val url = if (page > 1) "$baseUrl/f/$sort/page/$page/" else "$baseUrl/f/$sort/"
        return client.get(url).use { it.asJsoup().toAnimesPage(page) }
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isNotBlank()) {
            val body = FormBody.Builder()
                .add("do", "search")
                .add("subaction", "search")
                .add("search_start", page.toString())
                .add("story", query)
                .build()
            return client.post("$baseUrl/index.php?do=search", body).use { it.asJsoup().toAnimesPage(page) }
        }

        val type = filters.firstInstanceOrNull<TypeFilter>()?.selected ?: "movies"
        val sort = filters.firstInstanceOrNull<SortFilter>()?.selected.orEmpty()
        val quality = filters.firstInstanceOrNull<QualityFilter>()?.selected.orEmpty()
        val status = filters.firstInstanceOrNull<StatusFilter>()?.selected.orEmpty()
        val year = filters.firstInstanceOrNull<YearFilter>()?.state?.filter { it.isDigit() }.orEmpty()
        val genres = filters.firstInstanceOrNull<GenreGroup>()?.state.orEmpty()
            .filter { it.state }
            .joinToString(",") { it.slug }

        val url = if (listOf(sort, quality, status, year, genres).all { it.isEmpty() }) {
            if (page > 1) "$baseUrl/$type/page/$page/" else "$baseUrl/$type/"
        } else {
            buildString {
                append("$baseUrl/f/cat=${if (type == "tv-series") "2" else "1"}/")
                if (genres.isNotEmpty()) append("genre=$genres/")
                if (year.isNotEmpty()) append("year=$year/")
                if (sort.isNotEmpty()) append("$sort/")
                if (quality.isNotEmpty()) append("quality=$quality/")
                if (status.isNotEmpty()) append("status=$status/")
                if (page > 1) append("page/$page/")
            }
        }
        return client.get(url).use { it.asJsoup().toAnimesPage(page) }
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        TypeFilter(),
        SortFilter(),
        YearFilter(),
        QualityFilter(),
        StatusFilter(),
        GenreGroup(),
    )

    private fun Document.toAnimesPage(page: Int): AnimesPage {
        val content = selectFirst("#dle-content, .dle-content") ?: this
        val items = content.select(ITEM_SELECTOR).ifEmpty { content.select(LINK_SELECTOR) }

        val animes = items.mapNotNull { element ->
            val link = if (element.tagName() == "a") element else element.selectFirst(LINK_SELECTOR)
            val href = link?.absUrl("href")?.takeIf { it.endsWith(".html") } ?: return@mapNotNull null
            val image = element.selectFirst("img") ?: element.parent()?.selectFirst("img")
            val title = link.text().ifEmpty { image?.attr("alt").orEmpty() }
            if (title.isEmpty()) return@mapNotNull null

            SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title
                thumbnail_url = image?.imageUrl()
            }
        }.distinctBy { it.url }

        val next = page + 1
        val hasNextPage = selectFirst("a[href*=\"/page/$next/\"], a[onclick*=\"list_submit($next)\"]") != null ||
            select(".navigation a, .pagination a").any { it.text() == ">" || it.text().contains("Next", ignoreCase = true) }

        return AnimesPage(animes, hasNextPage)
    }

    private fun Element.imageUrl(): String? = absUrl("data-src").ifEmpty { absUrl("src") }.ifEmpty { null }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        // Not cached: the page changes once the user signs in
        val document = client.get(baseUrl + anime.url, CacheControl.FORCE_NETWORK).use { it.asJsoup() }
        return SAnimeUpdate(
            anime = if (fetchDetails) document.toDetails(anime) else anime,
            episodes = if (fetchEpisodes) document.requirePlayerItems().toEpisodes(anime) else episodes,
        )
    }

    private fun Document.toDetails(anime: SAnime): SAnime = SAnime.create().apply {
        url = anime.url
        title = anime.title
        thumbnail_url = anime.thumbnail_url
            ?: selectFirst("meta[property=og:image]")?.absUrl("content")?.ifEmpty { null }
        description = selectFirst("#about .ta-full_text1")?.text()?.ifEmpty { null }
            ?: selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifEmpty { null }
        genre = select("#about a[href*=\"/genre/\"]").joinToString { it.text() }.ifEmpty { null }
        author = select("#persons a[href*=\"/director/\"]").joinToString { it.text() }.ifEmpty { null }
        status = when (selectFirst("#about a[href*=\"/status/\"]")?.text()?.lowercase()) {
            "ongoing" -> SAnime.ONGOING
            "ended" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        initialized = true
    }

    // ============================== Episodes ==============================

    private fun List<PlayerItem>.toEpisodes(anime: SAnime): List<SEpisode> {
        var number = 0
        return flatMapIndexed { position, item ->
            val folder = item.folder
            when {
                folder != null -> folder.mapIndexed { index, episode ->
                    SEpisode.create().apply {
                        url = "${anime.url}#${episodeKey(item, position, index + 1)}"
                        name = "${item.title} ${episode.title.ifEmpty { "Episode ${index + 1}" }}".trim()
                        episode_number = (++number).toFloat()
                    }
                }

                !item.file.isNullOrBlank() -> listOf(
                    SEpisode.create().apply {
                        url = "${anime.url}#$MOVIE_KEY"
                        name = anime.title
                        episode_number = 1F
                    },
                )

                else -> emptyList()
            }
        }.distinctBy { it.url }.reversed()
    }

    /** The site only fills in the player for signed-in users. */
    private fun Document.requirePlayerItems(): List<PlayerItem> = playerItems().ifEmpty {
        if (selectFirst(".cc-player-login-overlay") != null) {
            throw Exception("Sign in to CinemaCity in WebView to watch")
        }
        emptyList()
    }

    /** Decodes the Playerjs setups that the page hides in `eval(atob("…"))` scripts. */
    private fun Document.playerItems(): List<PlayerItem> {
        val html = outerHtml()
        val items = ATOB_REGEX.findAll(html).flatMap { match ->
            val script = runCatching { String(Base64.decode(match.groupValues[1], Base64.DEFAULT)) }.getOrNull()
            val file = script?.playerFile()
            when {
                script == null || file == null -> emptyList()
                file.startsWith("[") -> runCatching { file.parseAs<List<PlayerItem>>() }.getOrDefault(emptyList())
                ".m3u8" in file -> listOf(PlayerItem(file = file, subtitle = SUBTITLE_REGEX.find(script)?.groupValues?.get(1)))
                else -> emptyList()
            }
        }.toList()

        return items.ifEmpty {
            // Serialising the page escapes the `&` of urls in attributes
            listOfNotNull(M3U8_REGEX.find(html)?.value?.let { PlayerItem(file = it.replace("&amp;", "&")) })
        }
    }

    /** The `file` value of a Playerjs setup: a playlist as JSON, or a single stream url. */
    private fun String.playerFile(): String? {
        val rest = substringAfter("file:", "").trimStart()
        val quote = rest.firstOrNull()?.takeIf { it == '\'' || it == '"' } ?: return null
        val content = rest.substring(1)
        val end = FILE_END_KEYS.map { content.indexOf("$quote, $it:") }.filter { it >= 0 }.minOrNull() ?: return null
        return content.substring(0, end).ifEmpty { null }
    }

    /** Seasons are keyed by title, which survives reordering, or by position when they have none. */
    private fun episodeKey(season: PlayerItem, position: Int, episode: Int): String {
        val seasonKey = season.title.filterNot { it.isWhitespace() }.ifEmpty { "${position + 1}" }
        return "$seasonKey-$episode"
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val key = episode.url.substringAfter('#', "")
        val document = client.get(baseUrl + episode.url.substringBefore('#'), CacheControl.FORCE_NETWORK).use { it.asJsoup() }
        val items = document.requirePlayerItems()

        val sources = if (key == MOVIE_KEY) {
            items.filter { it.folder == null }
        } else {
            items.flatMapIndexed { position, season ->
                season.folder.orEmpty().filterIndexed { index, _ -> episodeKey(season, position, index + 1) == key }
                    .map { PlayerItem(file = it.file, subtitle = it.subtitle ?: season.subtitle) }
            }
        }

        val base = baseUrl.toHttpUrl()
        return sources.mapNotNull { item ->
            val file = item.file?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Hoster(
                hosterUrl = base.resolve(file)?.toString() ?: return@mapNotNull null,
                hosterName = item.title.ifEmpty { name },
                internalData = item.subtitle.orEmpty(),
            )
        }.distinctBy { it.hosterUrl }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val subtitles = parseSubtitles(hoster.internalData)
        if (".m3u8" !in hoster.hosterUrl) {
            return listOf(
                Video(
                    videoUrl = hoster.hosterUrl,
                    videoTitle = hoster.hosterName,
                    headers = headers,
                    subtitleTracks = subtitles,
                ),
            )
        }
        return playlistUtils.extractFromHls(
            playlistUrl = hoster.hosterUrl,
            referer = "$baseUrl/",
            masterHeaders = headers,
            videoHeaders = headers,
            videoNameGen = { quality -> "${hoster.hosterName} - $quality" },
            subtitleList = subtitles,
        )
    }

    /** Parses a Playerjs subtitle list: `[Label]url,[Label]url`. */
    private fun parseSubtitles(raw: String): List<Track> {
        if (raw.isBlank()) return emptyList()
        // The non-playlist setup keeps the JavaScript escapes, which JSON shares
        val text = runCatching { "\"$raw\"".parseAs<String>() }.getOrDefault(raw)
        val base = baseUrl.toHttpUrl()
        return text.split(',').mapNotNull { part ->
            val entry = part.trim()
            val labelled = entry.startsWith('[')
            val label = if (labelled) entry.substringBefore(']').removePrefix("[").trim() else ""
            val path = if (labelled) entry.substringAfter(']').trim() else entry
            if (path.isEmpty()) return@mapNotNull null
            val url = base.resolve(path)?.toString() ?: return@mapNotNull null
            Track(url, label.ifEmpty { "Subtitle" })
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality, ignoreCase = true) }
                .thenByDescending { it.resolution },
        )
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
    }

    companion object {
        private const val ITEM_SELECTOR = "div[class*=\"dar-short_item\"], div[class*=\"short-story\"], div[class*=\"_item\"]"
        private const val LINK_SELECTOR = "a[href*=\"/movies/\"], a[href*=\"/tv-series/\"]"

        private const val MOVIE_KEY = "movie"
        private val FILE_END_KEYS = listOf("poster", "default_quality", "preload")

        private val ATOB_REGEX = Regex("""eval\(atob\("([^"]+)"\)\)""")
        private val M3U8_REGEX = Regex("""https?://[^"'\s]+\.m3u8[^"'\s]*""")
        private val SUBTITLE_REGEX = Regex("""["']?subtitle["']?\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val QUALITIES = listOf("1080p", "720p", "480p", "360p")
    }
}
