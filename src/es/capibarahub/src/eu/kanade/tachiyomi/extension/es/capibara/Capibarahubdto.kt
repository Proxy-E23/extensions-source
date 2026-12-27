package eu.kanade.tachiyomi.extension.es.capibarahub

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.comicTypeLanguage
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Instant

const val JOINT = "joint"
const val MEMO_JOINT_SLUG = "jointSlug"

private fun jointMemo(jointSlug: String?) = buildJsonObject {
    jointSlug?.let { put(MEMO_JOINT_SLUG, it) }
}

@Serializable
class Data<T>(
    @SerialName("data") private val _data: T?,
    private val status: Boolean = true,
    private val message: String?,
    @SerialName("bloqueo") val lock: JsonElement?,
) {
    val data get() = if (status) _data!! else throw Exception(message)
}

@Serializable
class SeriesListDto(
    val items: List<SeriesListItemDto>,
    val maxPage: Int,
)

@Serializable
class SeriesListItemDto(
    private val id: JsonPrimitive,
    private val manga: MangaSlugDto,
    private val imageUrl: String?,
    private val title: String,
    private val organization: OrganizationDto,
    private val organizationId: Int,
    @SerialName("_jointSlug") private val jointSlug: String?,
    private val isNSFW: Boolean = false,
) {
    val isAdult get() = isNSFW || organization.isNSFW
    val scanlator get() = organization.name to organizationId.toString()

    fun toSManga() = SManga(
        url = "${manga.slug}/${organization.slug}/${id.content}",
        title = title,
        thumbnailUrl = imageUrl,
        memo = jointMemo(jointSlug),
    )
}

@Serializable
class SeriesDto(
    private val id: JsonPrimitive,
    private val manga: MangaInfoDto,
    private val imageUrl: String?,
    private val bannerUrl: String?,
    private val title: String,
    private val status: String?,
    private val description: String?,
    private val shortDescription: String?,
    private val alternativeTitle: String?,
    private val genres: List<NameDto>?,
    private val mal: MalDto?,
    private val malAnimeUrl: String?,
    private val hasAnime: Boolean = false,
    private val isOneShot: Boolean = false,
    private val isNSFW: Boolean = false,
    private val requireLogin: Boolean = false,
    private val views: Long?,
    private val reviewStats: ReviewStatsDto?,
    val usersAlsoReadMangaCustomIds: String?,
    private val chapters: List<ChapterDto>?,
    private val organization: OrganizationDto?,
    private val jointSlug: String?,
) {
    fun toSManga(mangaUrl: String) = SManga(
        url = mangaUrl,
        title = title,
        altTitles = listOfNotNull(alternativeTitle, manga.title),
        thumbnailUrl = imageUrl,
        banner = bannerUrl,
        author = manga.authors?.joinToString { it.name },
        status = parseStatus(),
        originalLanguage = comicTypeLanguage(manga.bookType?.code),
        contentRating = if (isNSFW) SManga.ContentRating.Adults else null,
        rating = SManga.Rating.of(reviewStats?.average, 5, reviewStats?.count),
        description = MarkdownDescription.Builder().description(
            listOf(description, shortDescription, manga.description).firstOrNull { !it.isNullOrBlank() },
        ).build(),
        genres = listOfNotNull(
            manga.bookType?.name,
            manga.demography?.name,
            "Oneshot".takeIf { isOneShot },
        ).plus(genres.orEmpty().map { it.name }),
        externalLinks = listOf(
            SManga.ExternalLink("AniList", manga.anilistId?.let { "https://anilist.co/manga/$it" }),
            SManga.ExternalLink("MyAnimeList", manga.malMangaId?.let { "https://myanimelist.net/manga/$it" }),
            SManga.ExternalLink("MyAnimeList (anime)", malAnimeUrl),
        ),
        extraInfo = listOf(
            SManga.ExtraInfo("MyAnimeList", mal?.score?.let { "★ $it" }),
            SManga.ExtraInfo("Anime", if (hasAnime) "Sí" else null),
        ),
        trackers = SManga.Trackers(
            aniList = manga.anilistId?.toString(),
            myAnimeList = manga.malMangaId?.toString(),
        ),
        stats = SManga.Stats(views = views),
        readingMode = if (manga.bookType?.readType == "cascade") SManga.ReadingMode.LongStrip else null,
        memo = jointMemo(jointSlug),
    ).apply {
        artist = organization?.name
    }

    fun toSChapters(mangaUrl: String, isLoggedIn: Boolean): List<SChapter> {
        val (seriesSlug, scan) = mangaUrl.split("/")
        val isJoint = scan == JOINT || jointSlug != null
        val prefix = "$seriesSlug/${if (isJoint) JOINT else scan}/${id.content}"
        val memoSlug = if (isJoint) jointSlug ?: seriesSlug else null

        return chapters.orEmpty()
            .filter { it.isAvailable }
            .map { it.toSChapter(prefix, memoSlug, requireLogin && !isLoggedIn) }
    }

    private fun parseStatus() = when (status?.lowercase()) {
        "ongoing" -> SManga.Status.ONGOING
        "hiatus" -> SManga.Status.ON_HIATUS
        "finished", "completed" -> SManga.Status.COMPLETED
        "cancelled" -> SManga.Status.CANCELLED
        else -> SManga.Status.UNKNOWN
    }
}

@Serializable
class ChapterDto(
    private val title: String?,
    private val number: Float,
    private val releasedAt: String?,
    private val isUnreleased: Boolean = false,
    private val views: Long?,
    @SerialName("subs") private val subscription: SubscriptionDto?,
) {
    // Los bloqueados y programados no se muestran hasta que estén disponibles
    val isAvailable
        get() = !isUnreleased &&
            subscription?.isLocked != true &&
            releasedAt != null &&
            Instant.tryParse(releasedAt) <= System.currentTimeMillis()

    fun toSChapter(prefix: String, jointSlug: String?, needsLogin: Boolean): SChapter {
        val shownNumber = if (number == number.toLong().toFloat()) number.toLong().toString() else number.toString()

        return SChapter(
            url = "$prefix/$number",
            name = if (title.isNullOrBlank()) "Cap. $shownNumber" else "Cap. $shownNumber - $title",
            number = number.toString().toDouble(),
            dateUpload = Instant.tryParse(releasedAt),
            contentAccess = if (needsLogin) SChapter.ContentAccess.Locked else SChapter.ContentAccess.Open,
            stats = SChapter.Stats(views = views),
            memo = jointMemo(jointSlug),
        )
    }
}

@Serializable
class SubscriptionDto(
    @SerialName("bloqueado") val isLocked: Boolean = false,
)

@Serializable
class MangaSlugDto(
    val slug: String,
)

@Serializable
class OrganizationDto(
    val name: String,
    val slug: String,
    val isNSFW: Boolean = false,
)

@Serializable
class MangaInfoDto(
    val title: String?,
    val description: String?,
    val authors: List<NameDto>?,
    val anilistId: Int?,
    val malMangaId: Int?,
    val bookType: BookTypeDto?,
    val demography: NameDto?,
)

@Serializable
class BookTypeDto(
    val code: String,
    val name: String,
    @SerialName("default_read_type") val readType: String?,
)

@Serializable
class MalDto(
    val score: Float?,
)

@Serializable
class ReviewStatsDto(
    val average: Double?,
    val count: Int?,
)

@Serializable
class NameDto(
    val name: String,
)

@Serializable
class FilterOptionDto(
    val name: String,
    val slug: String,
)

@Serializable
class FilterData(
    val scans: List<Pair<String, String>>,
    val genres: List<String>,
    val demographies: List<Pair<String, String>>,
    val adultScans: List<String> = emptyList(),
    val sfwScans: List<String>? = null,
    val hentaiScans: List<String>? = null,
)

@Serializable
class ScanListDto(
    val items: List<ScanDto>,
    private val page: Int,
    private val maxPage: Int,
) {
    fun hasNextPage() = page < maxPage
}

@Serializable
class ScanDto(
    val id: String,
    val name: String,
)
