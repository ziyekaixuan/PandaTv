package app.panda.tv.data

import app.panda.tv.model.Json
import app.panda.tv.model.PersonInfo
import app.panda.tv.playback.PlaybackMatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder

data class CatalogueSeries(val title: String, val year: Int, val genres: List<String>, val cast: List<String>, val hostCount: Int = 0)
data class CatalogueCredit(val id: String, val name: String, val series: CatalogueSeries? = null)
data class ActorMatch(val person: PersonInfo, val workIds: Set<String>)
internal data class PersonProfile(val name: String, val photo: String?, val subject: String?)
internal data class CollectionEntry(val work: Any?, val roles: List<*>)
internal data class Filmography(
    val works: List<Normalized>,
    val actors: List<ActorMatch> = emptyList(),
    val incomplete: Boolean = false,
    val rejectedIds: Set<String> = emptySet(),
)

private val celebrityUrl = Regex("""^https://movie[.]douban[.]com/celebrity/([0-9]{1,16})/?(?:[?#]|$)""")
private val actingRole = Regex("""^(演员|配音|出演|主演|客串)(?:[ (（]|$)""")
private val subjectDigits = Regex("""^\d{1,16}$""")
private val yearPrefix = Regex("""^\d{4}$""")
private val spaces = Regex("""\s+""")

private fun idText(value: Any?): String? = Json.text(value) ?: (value as? Number)?.let {
    if (it.toDouble() == it.toLong().toDouble()) it.toLong().toString() else null
}

internal fun personProfile(value: Any?): PersonProfile {
    val source = Json.row(value)
    val name = Json.text(source["title"])
    if (name == null || name.length > 100) {
        throw DataError(DataErrorCode.INVALID_RESPONSE, "Missing name in person response")
    }
    val cover = Json.row(source["cover"])
    val photo = Normalize.portraitUrl(Json.row(cover["normal"])["url"])
        ?: Normalize.portraitUrl(Json.row(cover["large"])["url"])
    val id = idText(source["id"]).orEmpty()
    val subject = if (source["subtype"] == "person" && subjectDigits.matches(id)) id else null
    return PersonProfile(name, photo, subject)
}

internal suspend fun DoubanHttp.personProfile(id: String, ttl: Long): PersonProfile =
    json("https://m.douban.com/rexxar/api/v2/celebrity/$id", ttl, ::personProfile)

internal suspend fun DoubanHttp.suggestPeople(name: String, ttl: Long): List<PersonInfo> {
    val hints = json("https://movie.douban.com/j/subject_suggest?q=${URLEncoder.encode(name, "UTF-8")}", ttl, { Normalize.requiredArray(it) })
    return suggestedPeople(hints, name)
}

/** A person subject has its own ID and can include books and music alongside film credits. */
internal suspend fun DoubanHttp.personCollectionEntries(profile: PersonProfile, ttl: Long): List<CollectionEntry> {
    val subjectId = profile.subject ?: return emptyList()
    return json("https://m.douban.com/rexxar/api/v2/elessar/subject/$subjectId/", ttl, { value ->
        val subject = Json.row(value)
        if (subject["subtype"] != "person" || idText(subject["id"]) != subjectId || Json.text(subject["title"]) != profile.name) {
            throw DataError(DataErrorCode.INVALID_RESPONSE, "Mismatched person subject")
        }
        val module = Normalize.requiredArray(subject, "modules").map(Json::row)
            .firstOrNull { it["type"] == "work_collections" } ?: return@json emptyList()
        val collection = Normalize.requiredArray(module["payload"], "collections").map(Json::row)
            .firstOrNull { it["title"] == "影视" } ?: return@json emptyList()
        Normalize.requiredArray(collection, "works").mapNotNull { entry ->
            val row = Json.row(entry)
            val source = Json.row(row["subject"])
            val subtype = Json.text(source["subtype"])
            if (subtype != "movie" && subtype != "tv") return@mapNotNull null
            val extra = Json.row(source["extra"])
            val cover = Json.row(source["cover"])
            val work = mapOf(
                "id" to source["id"],
                "type" to subtype,
                "title" to source["title"],
                "genres" to source["genres"],
                "year" to extra["year"],
                "card_subtitle" to extra["short_info"],
                "rating" to Json.row(extra["rating_group"])["rating"],
                "pic" to mapOf(
                    "large" to Json.row(cover["large"])["url"],
                    "normal" to Json.row(cover["normal"])["url"],
                ),
            )
            CollectionEntry(work, Json.list(row["roles"]))
        }
    })
}

internal fun credits(entries: List<CollectionEntry>, actor: PersonInfo? = null): List<Normalized> =
    entries.mapNotNull { entry ->
        val record = Normalize.normalize(entry.work) ?: return@mapNotNull null
        if (actor == null) return@mapNotNull record
        val acting = if (entry.roles.isEmpty()) {
            record.item.cast.orEmpty().any { TitleSearchIndex.titleKey(it.name) == TitleSearchIndex.titleKey(actor.name) }
        } else {
            entry.roles.any { role -> role is String && actingRole.containsMatchIn(role.trim()) }
        }
        record.takeIf { acting }
    }

internal fun billedTitles(cards: List<*>, actor: PersonInfo, uniqueName: Boolean): List<Normalized> =
    cards.mapNotNull { card ->
        val wrapper = Json.row(card)
        val source = if (wrapper["target"] != null) Json.row(wrapper["target"]) else wrapper
        val cast = Json.list(source["actors"])
        if (cast.isNotEmpty()) {
            val found = cast.map(Json::row).any { person ->
                val personId = idText(person["id"])
                if (personId != null) personId == actor.id else uniqueName && Json.text(person["name"]) == actor.name
            }
            if (!found) return@mapNotNull null
        } else {
            val fields = Json.text(source["card_subtitle"])?.split("/")?.map { it.trim() }?.toMutableList() ?: mutableListOf()
            if (fields.isNotEmpty() && yearPrefix.matches(fields[0])) fields.removeAt(0)
            if (!uniqueName || fields.size != 4 || fields.any { it.isEmpty() } || actor.name !in fields[3].split(spaces)) {
                return@mapNotNull null
            }
        }
        Normalize.normalize(card)
    }

// The collection is a preview. Supplement it with billing, but let explicit roles win on conflicts.
internal fun mergeCredits(entries: List<CollectionEntry>, billed: List<Normalized>, actor: PersonInfo? = null): List<Normalized> {
    val listed = entries.mapNotNullTo(HashSet()) { entry ->
        idText(Json.row(entry.work)["id"])?.let { "db-$it" }
    }
    return (credits(entries, actor) + billed.filter { it.item.id !in listed }).distinctBy { it.item.id }
}

private suspend fun <T> optional(read: suspend () -> List<T>): List<T>? = try {
    read()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

internal fun suggestedPeople(hints: List<*>, name: String): List<PersonInfo> {
    val key = TitleSearchIndex.titleKey(name)
    if (key.isEmpty()) return emptyList()
    return hints.mapNotNull { hint ->
        val row = Json.row(hint)
        val title = Json.text(row["title"]) ?: return@mapNotNull null
        if (row["type"] != "celebrity" || title.length > 100) return@mapNotNull null
        if (TitleSearchIndex.titleKey(title) != key && TitleSearchIndex.titleKey(Json.text(row["sub_title"]).orEmpty()) != key) return@mapNotNull null
        val id = celebrityUrl.find(Json.text(row["url"]).orEmpty())?.groupValues?.get(1) ?: return@mapNotNull null
        if (row["id"] != null && row["id"].toString() != id) return@mapNotNull null
        PersonInfo(id, title)
    }.distinctBy { it.id }.take(2)
}

internal fun Throwable?.missingMetadata() = this is DataError && (status == 403 || status == 404)

internal data class SeriesCheck(val record: Normalized? = null, val rejectedId: String? = null)

internal suspend fun DoubanHttp.checkSeries(
    id: String, credits: List<CatalogueCredit>, query: String, ttl: Long, missingTvDetail: Boolean = false,
): SeriesCheck {
    val wanted = PlaybackMatchers.normalizedTitle(query)
    val listings = credits.filter { it.id == id }.mapNotNull { it.series }.filter { PlaybackMatchers.normalizedTitle(it.title) == wanted }
    val series = listings.minWithOrNull(compareByDescending<CatalogueSeries> { it.hostCount }.thenBy { it.year }) ?: return SeriesCheck()
    val local = Normalize.isCatalogueId(id)
    val rawId = id.removePrefix("db-")
    fun listing() = Normalize.normalize(mapOf(
        "id" to rawId, "type" to "tv", "title" to series.title, "year" to series.year,
        "genres" to series.genres, "actors" to series.cast.map { mapOf("name" to it) },
    ), allowCatalogue = local)
    fun fallback(): SeriesCheck {
        val record = listing() ?: return SeriesCheck(rejectedId = id)
        return SeriesCheck(if (local) record else record.copy(item = record.item.copy(catalogueFallback = true)))
    }
    if (local || missingTvDetail) return fallback()
    return try {
        val record = json("https://m.douban.com/rexxar/api/v2/tv/$rawId", ttl, { value ->
            Normalize.normalize(value, "tv")?.takeIf { it.item.id == id }
                ?: throw DataError(DataErrorCode.NOT_FOUND, "Douban subject not found")
        })
        if (record.kind == "tv" && (record.item.year == null || listings.any { it.year == record.item.year }) &&
            PlaybackMatchers.normalizedTitle(record.item.title) == wanted) SeriesCheck(record)
        else SeriesCheck(rejectedId = id)
    } catch (e: DataError) {
        // A filtered detail payload has no HTTP status and must stay filtered.
        when {
            e.missingMetadata() -> fallback()
            e.code == DataErrorCode.NOT_FOUND -> SeriesCheck(rejectedId = id)
            else -> SeriesCheck()
        }
    }
}

internal suspend fun DoubanHttp.filmography(
    query: String,
    ttl: Long,
    titles: List<Normalized>,
    findCredits: (suspend (String) -> List<CatalogueCredit>)?,
    knownPeople: List<PersonInfo>?,
    cards: List<Any?> = emptyList(),
    seenIds: Set<String> = emptySet(),
    warning: Throwable? = null,
    allowLocal: Boolean = false,
    recheck: Set<String> = emptySet(),
    searchMore: (suspend (String) -> List<Any?>)? = null,
): Filmography? {
    data class ActorWorks(val rows: List<Normalized>, val incomplete: Boolean = false)

    suspend fun people(name: String): List<PersonInfo> = optional { suggestPeople(name, ttl) }.orEmpty()

    suspend fun works(person: PersonInfo, uniqueName: Boolean? = null): ActorWorks? {
        val entries = optional {
            val url = "https://m.douban.com/rexxar/api/v2/celebrity/${person.id}/works?start=0&count=30"
            json(url, ttl, { Normalize.requiredArray(it, "works") }).take(30).map { entry ->
                val row = Json.row(entry)
                CollectionEntry(row["work"], Json.list(row["roles"]))
            }
        } ?: return null
        if (entries.isNotEmpty()) return ActorWorks(credits(entries, person).distinctBy { it.item.id })
        val expanded = if (uniqueName == true && searchMore != null) optional { searchMore(person.name) } else null
        val billed = if (uniqueName == null) emptyList() else billedTitles(expanded ?: cards, person, uniqueName)
        return try {
            val profile = personProfile(person.id, ttl)
            if (profile.name != person.name) {
                throw DataError(DataErrorCode.INVALID_RESPONSE, "Mismatched celebrity name")
            }
            val films = personCollectionEntries(profile, ttl)
            ActorWorks(mergeCredits(films, billed, person))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ActorWorks(billed.distinctBy { it.item.id }, incomplete = true)
        }
    }

    val key = TitleSearchIndex.titleKey(query)
    if (key.length < 2) return null
    val hasTitles = titles.isNotEmpty()
    val plain = TitleSearchIndex.titleKey(PlaybackMatchers.normalizedTitle(query)).ifEmpty { key }
    val exact = titles.filter {
        val name = TitleSearchIndex.titleKey(it.item.title)
        name == key || name == plain
    }
    return withTimeoutOrNull(5000L) {
        val matches = knownPeople ?: withTimeoutOrNull(if (hasTitles) 1200L else 1800L) { people(query) }.orEmpty()
        if (matches.isNotEmpty()) {
            // Keep the other actor's results if one page exceeds its share of the deadline.
            val groups = matches.map { person -> async {
                withTimeoutOrNull(3100L) { works(person, matches.size == 1) }?.let { person to it }
            } }.mapNotNull { it.await() }
            Filmography(
                works = groups.flatMap { it.second.rows },
                actors = groups.map { (person, result) -> ActorMatch(person, result.rows.mapTo(HashSet()) { it.item.id }) },
                incomplete = groups.size < matches.size || groups.any { it.second.incomplete },
            )
        } else if (findCredits != null && (warning == null || warning.missingMetadata()) &&
            (exact.singleOrNull()?.kind != "tv" || recheck.isNotEmpty()) &&
            (!hasTitles || TitleSearchIndex.initialQuery(query) == null)) {
            val seen = titles.mapTo(seenIds.toMutableSet()) { it.item.id } - recheck
            val found = withTimeoutOrNull(3400L) { optional { findCredits(query) } }.orEmpty()
            val confirmed = exact.filter { entry -> entry.kind == "tv" && entry.item.id !in recheck && found.any { credit ->
                credit.series != null && credit.id == entry.item.id &&
                    (entry.item.year == null || entry.item.year == credit.series.year)
            } }
            if (confirmed.isNotEmpty()) return@withTimeoutOrNull Filmography(confirmed)
            val credits = found.filterNot { it.id in seen || (!allowLocal && Normalize.isCatalogueId(it.id)) }
            val series = credits.filter { it.series != null }.groupBy { it.id }.entries.take(2)
            if (series.isNotEmpty()) {
                val checked = series.map { (id, group) -> async { checkSeries(id, group, query, ttl) } }.map { it.await() }
                return@withTimeoutOrNull Filmography(checked.mapNotNull { it.record },
                    rejectedIds = checked.mapNotNullTo(HashSet()) { it.rejectedId })
            }
            if (hasTitles || warning != null) return@withTimeoutOrNull null
            val verified = coroutineScope {
                credits.groupBy { it.name }.entries.take(2).map { (name, hints) -> async {
                    for (person in people(name)) {
                        val found = works(person)?.rows.orEmpty().filter { work ->
                            val title = TitleSearchIndex.titleKey(work.item.title)
                            (title == key || title == plain) && hints.any { it.id == work.item.id }
                        }
                        if (found.isNotEmpty()) return@async found
                    }
                    emptyList()
                } }.flatMap { it.await() }
            }
            Filmography(verified)
        } else null
    }
}
