package eu.kanade.tachiyomi.extension.es.capibarahub

import android.webkit.WebResourceResponse
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.WebViewTimeoutException
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.runWebView
import keiyoushi.utils.stringOrNull
import keiyoushi.utils.toJsonElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.IOException
import java.text.Collator
import java.util.Locale

// Formatos de URL (no cambiarlos: la biblioteca y las descargas dependen de ellos)
// Serie:    {serie}/{scan}/{id}            o  {serie}/joint/{id}
// Capítulo: {serie}/{scan}/{id}/{número}   o  {serie}/joint/{id}/{número}
@Source
abstract class CapibaraHub :
    KeiSource(),
    ConfigurableSource {

    private val baseUrlHost get() = baseUrl.toHttpUrl().host

    private val preferences by getPreferencesLazy()

    private val nsfwMode get() = preferences.getString(NSFW_PREF, NSFW_HIDE)!!

    override fun OkHttpClient.Builder.configureClient() = apply {
        rateLimit(3) { it.host == baseUrlHost }
        addInterceptor(::authorizationInterceptor)
    }

    // Usa la sesión iniciada en el WebView
    private fun authorizationInterceptor(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val token = sessionToken

        if (token == null || request.url.host != baseUrlHost) return chain.proceed(request)

        return chain.proceed(
            request.newBuilder()
                .header("Authorization", "Bearer $token")
                .build(),
        )
    }

    private val sessionToken
        get() = client.cookieJar.loadForRequest(baseUrl.toHttpUrl())
            .firstOrNull { it.name == "token" }
            ?.value

    private fun scanHeaders(scan: String): Headers = if (scan == JOINT) {
        headers
    } else {
        headersBuilder().set("x-organization", scan).build()
    }

    // Catálogo

    override suspend fun getPopularMangaList(page: Int): MangasPage = parseMangaList(mangaListUrl(page).addQueryParameter("order", "popular").build(), page, headers)

    override suspend fun getLatestMangaList(page: Int): MangasPage = parseMangaList(mangaListUrl(page).addQueryParameter("order", "latest").build(), page, headers)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = mangaListUrl(page)
        val headers = headersBuilder()

        filters.forEach { filter ->
            when (filter) {
                is QueryFilter -> filter.selected?.let { url.setQueryParameter(filter.parameter, it) }
                is ScanlatorFilter -> filter.selected?.let { headers["x-organization"] = it }
                is GenreFilter -> {
                    if (filter.included.isNotEmpty()) url.addQueryParameter("genre", filter.included.joinToString(","))
                    if (filter.excluded.isNotEmpty()) url.addQueryParameter("excludeGenre", filter.excluded.joinToString(","))
                }
                else -> {}
            }
        }

        if (query.isNotBlank()) url.setQueryParameter("search", query)

        return parseMangaList(url.build(), page, headers.build())
    }

    private fun mangaListUrl(page: Int) = "$baseUrl/api/manga-custom".toHttpUrl().newBuilder()
        .addQueryParameter("page", page.toString())
        .addQueryParameter("limit", PAGE_LIMIT.toString())
        .addQueryParameter("type", COMIC_TYPE_CODES)
        .apply {
            when (nsfwMode) {
                NSFW_HIDE -> addQueryParameter("excludeGenre", "Hentai")
                NSFW_ONLY -> addQueryParameter("genre", "Hentai")
            }
        }

    private suspend fun parseMangaList(url: HttpUrl, page: Int, headers: Headers): MangasPage {
        val result = client.get(url, headers, Fetch.XHR).parseAs<Data<SeriesListDto>>()

        val mangas = result.data.items.map { it.toSManga() }

        return MangasPage(mangas, page < result.data.maxPage)
    }

    override val supportsRelatedMangas get() = true

    override suspend fun getRelatedMangaList(manga: SManga): List<SManga> {
        val ids = fetchSeries(manga).usersAlsoReadMangaCustomIds ?: return emptyList()
        val url = "$baseUrl/api/manga-custom".toHttpUrl().newBuilder()
            .addQueryParameter("ids", ids)
            .addQueryParameter("type", COMIC_TYPE_CODES)
            .apply {
                when (nsfwMode) {
                    NSFW_HIDE -> addQueryParameter("excludeGenre", "Hentai")
                    NSFW_ONLY -> addQueryParameter("genre", "Hentai")
                }
            }
            .build()

        return client.get(url, Fetch.XHR).parseAs<Data<SeriesListDto>>().data.items
            .map { it.toSManga() }
    }

    // Detalles y capítulos

    override fun getMangaUrl(manga: SManga): String {
        val (seriesSlug, scan) = manga.url.split("/")
        val jointSlug = manga.memo[MEMO_JOINT_SLUG]?.stringOrNull ?: seriesSlug.takeIf { scan == JOINT }

        return jointSlug?.let { "$baseUrl/joint/manga/$it" } ?: "$baseUrl/$scan/manga/$seriesSlug"
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val series = fetchSeries(manga)
        val details = series.toSManga(manga.url).apply {
            memo = JsonObject(manga.memo + memo)
        }
        val isLoggedIn = sessionToken != null

        return SMangaUpdate(details, series.toSChapters(manga.url, isLoggedIn))
    }

    private suspend fun fetchSeries(manga: SManga): SeriesDto {
        val (seriesSlug, scan) = manga.url.split("/")
        val path = if (scan == JOINT) "joint/$seriesSlug" else "manga-custom/$seriesSlug"

        return getApi<SeriesDto>(path, scanHeaders(scan)).data
    }

    // Páginas

    override fun getChapterUrl(chapter: SChapter): String {
        val (seriesSlug, scan, _, number) = chapter.url.split("/")

        return if (scan == JOINT) {
            "$baseUrl/joint/manga/${chapter.jointSlug()}/chapters/$number"
        } else {
            "$baseUrl/$scan/manga/$seriesSlug/chapters/$number"
        }
    }

    private fun SChapter.jointSlug() = memo[MEMO_JOINT_SLUG]?.stringOrNull ?: url.substringBefore("/")

    // El lector del sitio decodifica las páginas y quita las señuelo
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val (seriesSlug, scan, _, number) = chapter.url.split("/")
        val path = if (scan == JOINT) "joint/${chapter.jointSlug()}" else "manga-custom/$seriesSlug"

        // Detecta errores de sesión, bloqueos y capítulos vacíos
        val result = getApi<JsonArray>("$path/chapter/$number/pages", scanHeaders(scan))
        if (result.lock != null) throw Exception("Capítulo bloqueado")
        if (result.data.isEmpty()) return emptyList()

        val script = javaClass.getResource("/assets/page_list.js")!!.readText()
        val urls = try {
            runWebView<List<String>> {
                blockImages = true
                userAgent = headers["User-Agent"]!!
                // Bloquea la publicidad del sitio, pero no la verificación de Cloudflare
                interceptRequest { request ->
                    val host = request.url.host
                    if (host == null || host == baseUrlHost || host.endsWith(".$baseUrlHost") || host == "challenges.cloudflare.com") {
                        null
                    } else {
                        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    }
                }
                poll {
                    evaluateJs(script) { result ->
                        result.parseAs<List<String>?>()?.let(::resolve)
                    }
                }
                loadUrl(getChapterUrl(chapter))
            }
        } catch (_: WebViewTimeoutException) {
            throw Exception("No se pudo cargar el capítulo, ábrelo en WebView")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw IOException(e.message, e)
        }

        return urls.mapIndexed { index, url -> Page(index, imageUrl = url) }
    }

    // Filtros

    override val supportsFilterFetching get() = true

    override suspend fun fetchFilterData(): JsonElement = coroutineScope {
        val sfwScans = async { fetchAllScans("excludeGenre") }
        val hentaiScans = async { fetchAllScans("genre") }
        val genres = async { client.get("$baseUrl/api/genre", Fetch.XHR).parseAs<Data<List<NameDto>>>().data }
        val demographies = async { client.get("$baseUrl/api/demography", Fetch.XHR).parseAs<Data<List<FilterOptionDto>>>().data }

        val sfw = sfwScans.await()
        val hentai = hentaiScans.await()

        FilterData(
            scans = (sfw + hentai).distinctBy { it.second }.sortedBy { it.first },
            sfwScans = sfw.map { it.second },
            hentaiScans = hentai.map { it.second },
            genres = genres.await().map { it.name },
            demographies = demographies.await().map { it.name to it.slug },
        ).toJsonElement()
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        val all = "Todos" to null
        val filterData = data?.parseAs<FilterData>()
        val collator = Collator.getInstance(Locale.forLanguageTag("es"))

        return FilterList(
            listOfNotNull<Filter<*>>(
                filterData?.let { ScanlatorFilter("Scanlator", listOf(all) + visibleScans(it)) },
                QueryFilter("Tipo", "type", listOf(all) + COMIC_TYPES),
                filterData?.let {
                    GenreFilter(
                        "Géneros",
                        it.genres.sortedWith(collator).map { name -> GenreOption(name, name) },
                    )
                },
                QueryFilter(
                    "Estado",
                    "status",
                    listOf(
                        all,
                        "En emisión" to "ongoing",
                        "Finalizado" to "completed",
                        "En pausa" to "hiatus",
                        "Cancelado" to "cancelled",
                    ),
                ),
                filterData?.let { QueryFilter("Demografía", "demography", listOf(all) + it.demographies) },
            ),
        )
    }

    private fun visibleScans(data: FilterData): List<Pair<String, String>> {
        val adultScans = data.adultScans.toSet()

        return when (nsfwMode) {
            NSFW_HIDE -> data.sfwScans?.let { ids ->
                data.scans.filter { it.second in ids }
            } ?: data.scans.filterNot { it.second in adultScans }
            NSFW_ONLY -> data.hentaiScans?.let { ids ->
                data.scans.filter { it.second in ids }
            } ?: data.scans.filter { it.second in adultScans }
            else -> data.scans
        }
    }

    private suspend fun fetchAllScans(genreParameter: String): List<Pair<String, String>> {
        val scans = mutableListOf<Pair<String, String>>()
        var page = 1

        while (true) {
            val url = "$baseUrl/api/manga-custom".toHttpUrl().newBuilder()
                .addQueryParameter("page", page.toString())
                .addQueryParameter("limit", "100")
                .addQueryParameter("type", COMIC_TYPE_CODES)
                .addQueryParameter(genreParameter, "Hentai")
                .build()

            val response = client.get(url, Fetch.XHR).parseAs<Data<SeriesListDto>>().data
            scans += response.items.map { it.scanlator }

            if (page >= response.maxPage) break
            page++
        }

        return scans.distinctBy { it.second }
    }

    // Preferencias

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = NSFW_PREF
            title = "Contenido +18"
            summary = "%s"
            entries = arrayOf(
                "Ocultar contenido +18 (por defecto)",
                "Mostrar todo (SFW y +18)",
                "Mostrar solo contenido +18",
            )
            entryValues = arrayOf(NSFW_HIDE, NSFW_ALL, NSFW_ONLY)
            setDefaultValue(NSFW_HIDE)
        }.also(screen::addPreference)
    }

    // Los errores de la API, como el de sesión, traen su mensaje en el JSON
    private suspend inline fun <reified T> getApi(path: String, headers: Headers): Data<T> {
        val response = client.get("$baseUrl/api/$path", headers, Fetch.XHR, ensureSuccess = false)

        return response.use {
            if (!it.isSuccessful && it.body.contentType()?.subtype != "json") throw HttpException(it.code)
            it.parseAs()
        }
    }

    companion object {
        private const val PAGE_LIMIT = 36
        private const val NSFW_PREF = "nsfw_mode"
        private const val NSFW_HIDE = "hide"
        private const val NSFW_ALL = "show_all"
        private const val NSFW_ONLY = "only"
        private val COMIC_TYPES = listOf(
            "Manga" to "manga",
            "Manhwa" to "manhwa",
            "Manhua" to "manhua",
            "Cómic" to "comic",
            "Doujin" to "doujin",
        )
        private val COMIC_TYPE_CODES = COMIC_TYPES.joinToString(",") { it.second }
    }
}
