package com.theveloper.pixelplay.data.gdstudio

import com.theveloper.pixelplay.data.model.Song
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ScoredTrack(
    val track: Track,
    val score: Int
)

/**
 * Matches a local song against GD Studio search results.
 * A result below [MIN_SCORE] is treated as not found.
 */
@Singleton
class GdStudioMatcher @Inject constructor(
    private val repository: GdStudioRepository
) {
    suspend fun topMatches(song: Song): List<ScoredTrack> = withContext(Dispatchers.IO) {
        val title = song.title.trim()
        if (title.isBlank() || unknown(title)) return@withContext emptyList()
        val artist = song.displayArtist.trim().takeUnless { unknown(it) }.orEmpty()
        val pool = mutableListOf<Track>()
        pool += search("netease", title)
        var ranked = rank(song, pool)
        if ((ranked.firstOrNull()?.score ?: 0) < MIN_SCORE) {
            if (artist.isNotBlank()) pool += search("netease", "$title $artist")
            pool += search("joox", title)
            ranked = rank(song, pool)
        }
        ranked.filter { it.score >= MIN_SCORE }.take(5)
    }

    private suspend fun search(source: String, query: String): List<Track> {
        if (query.isBlank()) return emptyList()
        return runCatching {
            repository.search(source, query, count = 20)
        }.getOrDefault(emptyList())
    }

    private fun rank(song: Song, tracks: List<Track>): List<ScoredTrack> {
        return tracks
            .distinctBy { "${it.source}:${it.id}" }
            .map { track -> ScoredTrack(track, score(song, track)) }
            .sortedByDescending { it.score }
    }

    private fun score(song: Song, track: Track): Int {
        val titleRatio = ratio(song.title, track.name)
        val titlePoints = (titleRatio * 70).toInt()
        if (titleRatio < 0.55) return titlePoints.coerceAtMost(40)
        val artistRatio = artistRatio(song.displayArtist, track.artists)
        val artistPoints = when {
            unknown(song.displayArtist) -> 12
            else -> (artistRatio * 22).toInt()
        }
        val albumPoints = when {
            unknown(song.album) || track.album.isBlank() -> 4
            else -> (ratio(song.album, track.album) * 8).toInt()
        }
        return (titlePoints + artistPoints + albumPoints).coerceIn(0, 100)
    }

    private fun artistRatio(local: String, remote: List<String>): Double {
        val names = remote.filter { it.isNotBlank() }
        if (unknown(local) || names.isEmpty()) return 0.0
        return names.maxOf { ratio(local, it) }
    }

    private fun ratio(left: String, right: String): Double {
        val a = normalize(left)
        val b = normalize(right)
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        if (a.contains(b) || b.contains(a)) {
            val shorter = minOf(a.length, b.length).toDouble()
            val longer = maxOf(a.length, b.length).toDouble()
            return 0.72 + 0.28 * (shorter / longer)
        }
        val distance = levenshtein(a, b)
        return (1.0 - distance.toDouble() / maxOf(a.length, b.length)).coerceAtLeast(0.0)
    }

    private fun normalize(value: String): String {
        return value.lowercase()
            .replace(Regex("""[（(].*?[)）]"""), "")
            .replace(Regex("""[\s\p{Punct}·・,，.。/／\-—_]+"""), "")
            .take(48)
    }

    private fun unknown(value: String?): Boolean {
        val text = value.orEmpty().trim().lowercase()
        return text.isEmpty() || text == "未知歌手" || text == "未知专辑" || text == "未知歌曲" ||
            text == "<unknown>" || text == "unknown" || text == "unknown artist" ||
            text == "unknown album" || text == "unknown title"
    }

    private fun levenshtein(left: String, right: String): Int {
        val a = left.take(48)
        val b = right.take(48)
        val prev = IntArray(b.length + 1) { it }
        val next = IntArray(b.length + 1)
        for (i in a.indices) {
            next[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                next[j + 1] = minOf(next[j] + 1, prev[j + 1] + 1, prev[j] + cost)
            }
            for (j in next.indices) prev[j] = next[j]
        }
        return prev[b.length]
    }

    companion object {
        const val MIN_SCORE = 60
    }
}
