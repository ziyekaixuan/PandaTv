package app.panda.tv.state

import app.panda.tv.data.Taxonomy
import app.panda.tv.model.ChannelQuery
import app.panda.tv.model.Json
import app.panda.tv.model.MediaType
import app.panda.tv.storage.writeAtomic
import java.io.File

class ChannelFilterStore(private val file: File) {
    private val lock = Any()
    private val saved = LinkedHashMap<MediaType, ChannelQuery>()

    init {
        if (file.exists()) {
            runCatching { parse(file.readText(Charsets.UTF_8)) }.getOrNull()?.let { saved.putAll(it) }
        }
    }

    fun load(type: MediaType): ChannelQuery = synchronized(lock) {
        saved[type] ?: ChannelQuery()
    }

    fun save(type: MediaType, query: ChannelQuery) {
        val normalized = normalize(type, query)
        synchronized(lock) {
            val current = saved[type] ?: ChannelQuery()
            if (current == normalized) return
            if (normalized == ChannelQuery()) saved.remove(type) else saved[type] = normalized
            runCatching {
                writeAtomic(file, serialize(saved).toByteArray(Charsets.UTF_8))
            }
        }
    }

    companion object {
        private val VALID_SORTS = setOf("hot", "new", "score")

        private fun normalize(type: MediaType, query: ChannelQuery): ChannelQuery {
            val sort = if (query.sort in VALID_SORTS) query.sort else "hot"
            val allowedGenres = Taxonomy.GENRES[type].orEmpty().toSet()
            val allowedRegions = Taxonomy.REGIONS[type].orEmpty().toSet()
            val genres = query.genres.filterTo(LinkedHashSet()) { it in allowedGenres }
            val regions = query.regions.filterTo(LinkedHashSet()) { it in allowedRegions }
            val years = query.years.filterTo(LinkedHashSet()) { Taxonomy.yearSpan(it) != null }
            return ChannelQuery(sort = sort, genres = genres, regions = regions, years = years)
        }

        private fun parse(text: String): Map<MediaType, ChannelQuery> {
            val root = Json.parseObject(text)
            val out = LinkedHashMap<MediaType, ChannelQuery>()
            for (type in MediaType.entries) {
                val entry = root[type.wire] as? Map<*, *> ?: continue
                val sort = (entry["sort"] as? String) ?: "hot"
                val genres = Json.list(entry["genres"]).filterIsInstance<String>().toSet()
                val regions = Json.list(entry["regions"]).filterIsInstance<String>().toSet()
                val years = Json.list(entry["years"]).filterIsInstance<String>().toSet()
                val query = normalize(type, ChannelQuery(sort, genres, regions, years))
                if (query != ChannelQuery()) out[type] = query
            }
            return out
        }

        private fun serialize(entries: Map<MediaType, ChannelQuery>): String {
            val root = linkedMapOf<String, Any?>()
            for ((type, query) in entries) {
                root[type.wire] = linkedMapOf(
                    "sort" to query.sort,
                    "genres" to query.genres.sorted(),
                    "regions" to query.regions.sorted(),
                    "years" to query.years.sortedDescending(),
                )
            }
            return Json.stringify(root)
        }
    }
}
